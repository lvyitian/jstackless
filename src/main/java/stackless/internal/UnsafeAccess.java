package stackless.internal;

import stackless.StacklessException;

import io.github.karlatemp.unsafeaccessor.Root;
import io.github.karlatemp.unsafeaccessor.Unsafe;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Method;

/**
 * Every access sensitive operation of the transformer, routed through
 * <a href="https://github.com/Karlatemp/UnsafeAccessor">unsafe-accessor</a>.
 *
 * <p>The library hands out {@code MethodHandles.Lookup.IMPL_LOOKUP}, the lookup the JVM
 * itself uses, and flips the {@code override} flag of a reflected member with
 * {@code Unsafe} instead of {@link AccessibleObject#setAccessible(boolean)}. Neither path
 * consults module boundaries, package openness, {@code --add-opens} or a security manager,
 * so the generated machines can reach any member of any class on the class path, in a
 * named module, or inside the JDK itself.</p>
 *
 * <p>Nothing here falls back to the checked APIs: when unsafe-accessor cannot do something
 * the failure is reported as a {@link StacklessException} with the original cause.</p>
 */
public final class UnsafeAccess
{
    private UnsafeAccess()
    {
    }

    private static final MethodHandles.Lookup TRUSTED;

    static
    {
        try
        {
            TRUSTED = Root.getTrusted();
        }
        catch(Throwable e)
        {
            throw new ExceptionInInitializerError(new StacklessException(
                "cannot obtain the trusted lookup from unsafe-accessor; the library must be on the"
                    + " class path (io.github.karlatemp:unsafe-accessor:1.7.0 or newer)", e));
        }
    }

    /**
     * The JVM's own lookup: every mode, no access checks, for every class and module.
     * Its lookup class is {@code java.lang.Object}, so it can also resolve
     * {@code invokespecial} from an arbitrary caller class.
     */
    public static MethodHandles.Lookup trusted()
    {
        return TRUSTED;
    }

    /** The unsafe bridge, for the few operations that need raw memory access. */
    public static Unsafe unsafe()
    {
        try
        {
            return Root.getUnsafe();
        }
        catch(Throwable e)
        {
            throw new StacklessException("cannot obtain Unsafe from unsafe-accessor", e);
        }
    }

    /** Makes a reflected member accessible without asking the module system for permission. */
    public static <T extends AccessibleObject> T open(T member)
    {
        try
        {
            return Root.openAccess(member);
        }
        catch(Throwable e)
        {
            throw new StacklessException("cannot open " + member, e);
        }
    }

    /**
     * Defines {@code bytes} as a class of {@code neighbor}'s runtime package, module and
     * class loader, without any access or module check.
     *
     * @return the defined class, or {@code null} when this JVM offers no way to do it
     */
    public static Class<?> define(String internalName, byte[] bytes, Class<?> neighbor)
    {
        String dotName = internalName.replace('/', '.');
        ClassLoader loader = neighbor.getClassLoader();

        // Java 9+: a lookup in the neighbour's package defines the class in place
        try
        {
            MethodHandles.Lookup in = TRUSTED.in(neighbor);
            if(in.lookupClass() == neighbor)
            {
                Method defineClass = MethodHandles.Lookup.class.getMethod("defineClass", byte[].class);
                Class<?> c = (Class<?>) defineClass.invoke(in, (Object) bytes);
                if(dotName.equals(c.getName()) && c.getClassLoader() == loader)
                    return c;
            }
        }
        catch(Throwable ignored)
        {
        }

        // Java 8 (and any JVM without Lookup.defineClass): Unsafe defines into a loader
        try
        {
            Class<?> c = unsafe().defineClass(dotName, bytes, 0, bytes.length, loader, null);
            if(dotName.equals(c.getName()) && c.getClassLoader() == loader)
                return c;
        }
        catch(Throwable ignored)
        {
        }
        return null;
    }

    /** Allocates an instance without running a constructor and without an access check. */
    public static Object allocate(Class<?> clazz)
    {
        try
        {
            return Root.allocate(clazz);
        }
        catch(Throwable e)
        {
            throw new StacklessException("cannot allocate an instance of " + clazz.getName(), e);
        }
    }

    /**
     * A setter handle for a field the JVM refuses to hand out as a method handle: a static
     * final field on Java 9+, or the trusted final field of a record or a hidden class. The
     * handle writes the field through {@code Unsafe}, so {@code final} does not apply.
     *
     * <p>The type of the handle is {@code (owner, value)void} for an instance field and
     * {@code (value)void} for a static one.</p>
     */
    public static java.lang.invoke.MethodHandle unsafeSetter(java.lang.reflect.Field field)
    {
        try
        {
            Unsafe usf = unsafe();
            Class<?> type = field.getType();
            boolean isStatic = java.lang.reflect.Modifier.isStatic(field.getModifiers());
            long offset = isStatic ? usf.staticFieldOffset(field) : usf.objectFieldOffset(field);
            Object base = isStatic ? usf.staticFieldBase(field) : null;

            java.lang.invoke.MethodHandle h = trusted().unreflect(putMethod(type));
            h = java.lang.invoke.MethodHandles.insertArguments(h, 0, usf);
            if(isStatic)
            {
                h = java.lang.invoke.MethodHandles.insertArguments(h, 0, base);
                h = java.lang.invoke.MethodHandles.insertArguments(h, 0, Long.valueOf(offset));
                return h.asType(java.lang.invoke.MethodType.methodType(void.class, type));
            }
            h = java.lang.invoke.MethodHandles.insertArguments(h, 1, Long.valueOf(offset));
            return h.asType(
                java.lang.invoke.MethodType.methodType(void.class, field.getDeclaringClass(), type));
        }
        catch(Throwable e)
        {
            throw new StacklessException("cannot build an unchecked setter for " + field, e);
        }
    }

    private static Method putMethod(Class<?> type) throws NoSuchMethodException
    {
        if(type == boolean.class)
            return Unsafe.class.getMethod("putBoolean", Object.class, long.class, boolean.class);
        if(type == byte.class)
            return Unsafe.class.getMethod("putByte", Object.class, long.class, byte.class);
        if(type == char.class)
            return Unsafe.class.getMethod("putChar", Object.class, long.class, char.class);
        if(type == short.class)
            return Unsafe.class.getMethod("putShort", Object.class, long.class, short.class);
        if(type == int.class)
            return Unsafe.class.getMethod("putInt", Object.class, long.class, int.class);
        if(type == long.class)
            return Unsafe.class.getMethod("putLong", Object.class, long.class, long.class);
        if(type == float.class)
            return Unsafe.class.getMethod("putFloat", Object.class, long.class, float.class);
        if(type == double.class)
            return Unsafe.class.getMethod("putDouble", Object.class, long.class, double.class);
        return Unsafe.class.getMethod("putReference", Object.class, long.class, Object.class);
    }

    /** True when this JVM has a module system, so {@link #moduleOf} is meaningful. */
    public static boolean hasModules()
    {
        return unsafe().isJava9();
    }

    /** The module of {@code clazz} as an opaque object, or {@code null} on Java 8. */
    public static Object moduleOf(Class<?> clazz)
    {
        if(!hasModules())
            return null;
        try
        {
            return Root.getModuleAccess().getModule(clazz);
        }
        catch(Throwable e)
        {
            throw new StacklessException("cannot read the module of " + clazz.getName(), e);
        }
    }
}
