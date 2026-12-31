package stackless.internal;

import stackless.StacklessException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runtime services of the stackless transformer: reading class files, defining the
 * generated state machine next to the user's class, allocating it without running a
 * constructor, and the method handles used for members the generated class cannot reach
 * directly. Every operation that an access check could refuse goes through
 * {@link UnsafeAccess}.
 */
public final class StacklessSupport
{
    private StacklessSupport()
    {
    }

    private static final Map<String, Field> FIELDS = new ConcurrentHashMap<String, Field>();
    private static final Map<String, Method> METHODS = new ConcurrentHashMap<String, Method>();
    private static final Map<String, java.lang.invoke.MethodHandle> HANDLES =
        new ConcurrentHashMap<String, java.lang.invoke.MethodHandle>();
    private static final Map<String, Constructor<?>> CONSTRUCTORS =
        new ConcurrentHashMap<String, Constructor<?>>();
    /** Bytecode of classes this library defined itself, so they can be transformed again. */
    private static final Map<String, byte[]> BYTECODE = new ConcurrentHashMap<String, byte[]>();

    /** The outcome of {@link #define}. */
    public static final class Defined
    {
        public final Class<?> clazz;
        /** True when the class landed in the same class loader (and therefore runtime package). */
        public final boolean sameLoader;

        Defined(Class<?> clazz, boolean sameLoader)
        {
            this.clazz = clazz;
            this.sameLoader = sameLoader;
        }
    }

    // ------------------------------------------------------------------ class files

    /** Reads the class file of {@code clazz} from its own class loader. */
    public static byte[] bytecode(Class<?> clazz)
    {
        String resource = clazz.getName().replace('.', '/') + ".class";
        byte[] defined = BYTECODE.get(resource);
        if(defined != null)
            return defined.clone();
        InputStream in = clazz.getResourceAsStream("/" + resource);
        if(in == null && clazz.getClassLoader() != null)
            in = clazz.getClassLoader().getResourceAsStream(resource);
        if(in == null)
            throw new StacklessException("cannot read the bytecode of " + clazz.getName()
                + " (is it generated at runtime, or loaded from a non standard location?)");
        try
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while((n = in.read(buf)) > 0)
                out.write(buf, 0, n);
            return out.toByteArray();
        }
        catch(IOException e)
        {
            throw new StacklessException("cannot read the bytecode of " + clazz.getName(), e);
        }
        finally
        {
            try
            {
                in.close();
            }
            catch(IOException ignored)
            {
            }
        }
    }

    /**
     * Defines {@code bytes} as close to {@code neighbor} as the JVM allows: in the same
     * class loader and runtime package when possible, otherwise in a child loader.
     */
    public static Defined define(String internalName, byte[] bytes, Class<?> neighbor)
    {
        BYTECODE.put(internalName + ".class", bytes.clone());
        ClassLoader loader = neighbor.getClassLoader();
        // unsafe-accessor: the trusted lookup defines the class into the neighbour's own
        // package, module and loader, with no access check at all
        Class<?> bypassed = UnsafeAccess.define(internalName, bytes, neighbor);
        if(bypassed != null)
            return new Defined(bypassed, bypassed.getClassLoader() == loader);
        // Java 9+: a lookup in the neighbour's package can define the class in place
        try
        {
            Method privateLookupIn = MethodHandles.class.getMethod(
                "privateLookupIn", Class.class, MethodHandles.Lookup.class);
            Object lookup = privateLookupIn.invoke(null, neighbor, MethodHandles.lookup());
            Method define = lookup.getClass().getMethod("defineClass", byte[].class);
            Class<?> c = (Class<?>) define.invoke(lookup, (Object) bytes);
            return new Defined(c, c.getClassLoader() == loader);
        }
        catch(Throwable ignored)
        {
        }
        // Java 8: reach the protected ClassLoader.defineClass
        if(loader != null)
        {
            try
            {
                Method m = ClassLoader.class.getDeclaredMethod(
                    "defineClass", String.class, byte[].class, int.class, int.class);
                m.setAccessible(true);
                Class<?> c = (Class<?>) m.invoke(loader, internalName.replace('/', '.'), bytes, 0, bytes.length);
                return new Defined(c, true);
            }
            catch(Throwable ignored)
            {
            }
        }
        // last resort: a child loader, which cannot see package private members
        ChildLoader child = new ChildLoader(loader);
        Class<?> c = child.define(internalName.replace('/', '.'), bytes);
        return new Defined(c, c.getClassLoader() == loader);
    }

    private static final class ChildLoader extends ClassLoader
    {
        ChildLoader(ClassLoader parent)
        {
            super(parent);
        }

        Class<?> define(String name, byte[] bytes)
        {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    /** Allocates an instance without running any constructor. */
    public static Object allocate(Class<?> clazz)
    {
        // allocateInstance does not run the static initializer, and the generated machines keep
        // their method handles in static fields
        try
        {
            Class.forName(clazz.getName(), true, clazz.getClassLoader());
        }
        catch(Throwable ignored)
        {
        }
        try
        {
            return UnsafeAccess.allocate(clazz);
        }
        catch(Throwable ignored)
        {
        }
        try
        {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            Object unsafe = theUnsafe.get(null);
            Method allocate = unsafeClass.getMethod("allocateInstance", Class.class);
            return allocate.invoke(unsafe, clazz);
        }
        catch(Throwable first)
        {
            try
            {
                Class<?> factoryClass = Class.forName("sun.reflect.ReflectionFactory");
                Object factory = factoryClass.getMethod("getReflectionFactory").invoke(null);
                Method newConstructor = factoryClass.getMethod(
                    "newConstructorForSerialization", Class.class, Constructor.class);
                Constructor<?> ctor = (Constructor<?>) newConstructor.invoke(
                    factory, clazz, Object.class.getDeclaredConstructor());
                return ctor.newInstance();
            }
            catch(Throwable second)
            {
                throw new StacklessException("cannot allocate an instance of " + clazz.getName(), first);
            }
        }
    }

    /** Writes the generated class file out when {@code -Dstackless.dump=<dir>} is set. */
    public static void dump(String internalName, byte[] bytes)
    {
        String dir = System.getProperty("stackless.dump");
        if(dir == null)
            return;
        try
        {
            File d = new File(dir);
            d.mkdirs();
            FileOutputStream out = new FileOutputStream(new File(d, internalName.replace('/', '.') + ".class"));
            try
            {
                out.write(bytes);
            }
            finally
            {
                out.close();
            }
        }
        catch(IOException e)
        {
            throw new StacklessException("cannot dump " + internalName, e);
        }
    }

    // ------------------------------------------------------------------ reflective access

    // ------------------------------------------------------------------ method handles

    /**
     * A handle for a method the generated class cannot reach directly, adapted to exactly
     * {@code type} so the generated bridge can call it with {@code invokeExact}.
     */
    public static java.lang.invoke.MethodHandle methodHandle(
        Class<?> owner, String name, String desc, java.lang.invoke.MethodType type)
    {
        String key = "m|" + owner.getName() + "#" + name + desc + "|" + type;
        java.lang.invoke.MethodHandle h = HANDLES.get(key);
        if(h != null)
            return h;
        synchronized(HANDLES)
        {
            h = HANDLES.get(key);
            if(h != null)
                return h;
            try
            {
                h = UnsafeAccess.trusted().unreflect(method(owner, name, desc));
            }
            catch(IllegalAccessException e)
            {
                throw new StacklessException("cannot reach " + owner.getName() + "." + name + desc, e);
            }
            h = h.asType(type);
            HANDLES.put(key, h);
            return h;
        }
    }

    /** A handle for a super call: resolved as {@code invokespecial} from {@code specialCaller}. */
    public static java.lang.invoke.MethodHandle specialHandle(
        Class<?> owner, Class<?> specialCaller, String name, String desc,
        java.lang.invoke.MethodType type)
    {
        String key = "s|" + owner.getName() + "#" + name + desc + "|" + specialCaller.getName() + "|" + type;
        java.lang.invoke.MethodHandle h = HANDLES.get(key);
        if(h != null)
            return h;
        synchronized(HANDLES)
        {
            h = HANDLES.get(key);
            if(h != null)
                return h;
            try
            {
                java.lang.invoke.MethodType mt =
                    java.lang.invoke.MethodType.fromMethodDescriptorString(desc, owner.getClassLoader());
                h = UnsafeAccess.trusted().findSpecial(owner, name, mt, specialCaller);
            }
            catch(NoSuchMethodException e)
            {
                throw new StacklessException("no super method " + owner.getName() + "." + name + desc, e);
            }
            catch(IllegalAccessException e)
            {
                throw new StacklessException(
                    "cannot reach the super method " + owner.getName() + "." + name + desc
                        + " from " + specialCaller.getName(), e);
            }
            h = h.asType(type);
            HANDLES.put(key, h);
            return h;
        }
    }

    public static java.lang.invoke.MethodHandle fieldHandle(
        Class<?> owner, String name, String desc, int isRead, java.lang.invoke.MethodType type)
    {
        String key = "f|" + owner.getName() + "#" + name + ":" + desc + "|" + isRead + "|" + type;
        java.lang.invoke.MethodHandle h = HANDLES.get(key);
        if(h != null)
            return h;
        synchronized(HANDLES)
        {
            h = HANDLES.get(key);
            if(h != null)
                return h;
            Field f = field(owner, name, desc);
            if(isRead == 0 && java.lang.reflect.Modifier.isFinal(f.getModifiers()))
            {
                // a final field is written through Unsafe: on Java 9+ the JVM hands out no setter
                // handle for a static final field, nor for the trusted final field of a record
                h = UnsafeAccess.unsafeSetter(f);
            }
            else
            {
                try
                {
                    h = isRead != 0
                        ? UnsafeAccess.trusted().unreflectGetter(f)
                        : UnsafeAccess.trusted().unreflectSetter(f);
                }
                catch(IllegalAccessException e)
                {
                    if(isRead != 0)
                        throw new StacklessException("cannot reach " + owner.getName() + "." + name, e);
                    h = UnsafeAccess.unsafeSetter(f);
                }
            }
            h = h.asType(type);
            HANDLES.put(key, h);
            return h;
        }
    }

    public static java.lang.invoke.MethodHandle constructorHandle(
        Class<?> owner, String desc, java.lang.invoke.MethodType type)
    {
        String key = "c|" + owner.getName() + ".<init>" + desc + "|" + type;
        java.lang.invoke.MethodHandle h = HANDLES.get(key);
        if(h != null)
            return h;
        synchronized(HANDLES)
        {
            h = HANDLES.get(key);
            if(h != null)
                return h;
            try
            {
                h = UnsafeAccess.trusted()
                    .unreflectConstructor(constructor(owner, paramClasses(owner, desc)));
            }
            catch(IllegalAccessException e)
            {
                throw new StacklessException("cannot reach " + owner.getName() + ".<init>" + desc, e);
            }
            h = h.asType(type);
            HANDLES.put(key, h);
            return h;
        }
    }

    private static Constructor<?> constructor(Class<?> owner, Class<?>[] params)
    {
        StringBuilder key = new StringBuilder(owner.getName()).append(".<init>");
        for(Class<?> p : params)
            key.append('/').append(p.getName());
        Constructor<?> c = CONSTRUCTORS.get(key.toString());
        if(c != null)
            return c;
        try
        {
            c = owner.getDeclaredConstructor(params);
        }
        catch(NoSuchMethodException e)
        {
            throw new StacklessException("no constructor " + owner.getName() + "<init>" + key, e);
        }
        UnsafeAccess.open(c);
        CONSTRUCTORS.put(key.toString(), c);
        return c;
    }

    private static Field field(Class<?> owner, String name, String desc)
    {
        String key = owner.getName() + "#" + name + ":" + desc;
        Field f = FIELDS.get(key);
        if(f != null)
            return f;
        for(Class<?> c = owner; c != null; c = c.getSuperclass())
        {
            try
            {
                f = c.getDeclaredField(name);
                break;
            }
            catch(NoSuchFieldException ignored)
            {
            }
        }
        if(f == null)
            throw new StacklessException("no field " + owner.getName() + "." + name);
        UnsafeAccess.open(f);
        FIELDS.put(key, f);
        return f;
    }

    private static Method method(Class<?> owner, String name, String desc)
    {
        String key = owner.getName() + "#" + name + desc;
        Method m = METHODS.get(key);
        if(m != null)
            return m;
        Class<?>[] params = paramClasses(owner, desc);
        for(Class<?> c = owner; c != null; c = c.getSuperclass())
        {
            m = declared(c, name, params);
            if(m != null)
                break;
            for(Class<?> itf : c.getInterfaces())
            {
                m = declared(itf, name, params);
                if(m != null)
                    break;
            }
            if(m != null)
                break;
        }
        if(m == null)
            throw new StacklessException("no method " + owner.getName() + "." + name + desc);
        UnsafeAccess.open(m);
        METHODS.put(key, m);
        return m;
    }

    private static Method declared(Class<?> c, String name, Class<?>[] params)
    {
        try
        {
            return c.getDeclaredMethod(name, params);
        }
        catch(NoSuchMethodException e)
        {
            return null;
        }
    }

    static Class<?>[] paramClasses(Class<?> owner, String methodDesc)
    {
        ClassLoader loader = owner.getClassLoader();
        java.util.List<Class<?>> out = new java.util.ArrayList<Class<?>>();
        int[] pos = {1};
        while(methodDesc.charAt(pos[0]) != ')')
        {
            int start = pos[0];
            Type.parse(methodDesc, pos);
            out.add(classOf(methodDesc.substring(start, pos[0]), loader));
        }
        return out.toArray(new Class<?>[0]);
    }

    private static Class<?> classOf(String desc, ClassLoader loader)
    {
        switch(desc.charAt(0))
        {
            case 'Z':
                return boolean.class;
            case 'B':
                return byte.class;
            case 'C':
                return char.class;
            case 'S':
                return short.class;
            case 'I':
                return int.class;
            case 'J':
                return long.class;
            case 'F':
                return float.class;
            case 'D':
                return double.class;
            case 'V':
                return void.class;
            default:
                try
                {
                    String n = desc;
                    if(n.charAt(0) == 'L' && n.endsWith(";"))
                        n = n.substring(1, n.length() - 1);
                    return Class.forName(n.replace('/', '.'), false, loader);
                }
                catch(ClassNotFoundException e)
                {
                    throw new StacklessException("cannot resolve " + desc, e);
                }
        }
    }

    /** Rethrows any throwable without wrapping it. */
    public static RuntimeException sneakyThrow(Throwable t)
    {
        return StacklessSupport.<RuntimeException>sneaky(t);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T
    {
        throw (T) t;
    }

    /** The descriptor of a reflected method. */
    public static String descriptorOf(Method m)
    {
        StringBuilder sb = new StringBuilder("(");
        for(Class<?> p : m.getParameterTypes())
            sb.append(descriptorOf(p));
        return sb.append(')').append(descriptorOf(m.getReturnType())).toString();
    }

    public static String descriptorOf(Class<?> c)
    {
        if(c.isPrimitive())
        {
            if(c == void.class)
                return "V";
            if(c == boolean.class)
                return "Z";
            if(c == byte.class)
                return "B";
            if(c == char.class)
                return "C";
            if(c == short.class)
                return "S";
            if(c == int.class)
                return "I";
            if(c == long.class)
                return "J";
            if(c == float.class)
                return "F";
            return "D";
        }
        if(c.isArray())
            return "[" + descriptorOf(c.getComponentType());
        return "L" + c.getName().replace('.', '/') + ";";
    }
}
