package stackless.test;

import stackless.AsyncFunction;
import stackless.TaskQueue;
import stackless.internal.ClassWriter;
import stackless.internal.CoroutineTransformer;
import stackless.internal.Insn;
import stackless.internal.Opcodes;
import stackless.internal.StacklessSupport;
import stackless.internal.UnsafeAccess;
import stackless.test.other.Base;
import stackless.test.other.Hidden;
import stackless.test.other.OtherCoroutine;
import stackless.test.other.Sub;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.CompletableFuture;

/**
 * Proves that every access check the transformer used to trip over is gone.
 *
 * <p>None of this needs {@code --add-opens}, an open package, a security manager permission
 * or a same package neighbour: the bridges go through the trusted lookup of
 * unsafe-accessor, so a private member of {@code java.lang.String} is as reachable as a
 * public one of the coroutine itself.</p>
 */
public class AccessBypass
{
    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Throwable
    {
        testTrustedLookup();
        testJdkPrivateField();
        testJdkPrivateMethod();
        testJdkPrivateConstructor();
        testCrossPackageSuper();
        testCrossPackageMembers();
        testDefine();
        testAllocate();
        testMachinePlacement();
        testGeneratedJdkField();
        testGeneratedJdkMethod();

        System.out.println();
        System.out.println(checks + " checks, " + failures + " failures");
        if(failures > 0)
            System.exit(1);
        System.out.println("ALL ACCESS BYPASS TESTS PASSED");
    }

    // ------------------------------------------------------------------ helpers

    private static void eq(String name, Object expected, Object actual)
    {
        checks++;
        if(expected == null ? actual == null : expected.equals(actual))
            System.out.println("  ok   " + name);
        else
        {
            failures++;
            System.out.println("  FAIL " + name + ": expected " + expected + " but got " + actual);
        }
    }

    private static void ok(String name, boolean condition)
    {
        eq(name, Boolean.TRUE, Boolean.valueOf(condition));
    }

    private static void section(String name)
    {
        System.out.println("== " + name);
    }

    private static void skip(String name, String why)
    {
        System.out.println("  skip " + name + " (" + why + ")");
    }

    private static Object run(Class<?> clazz, TaskQueue queue) throws Exception
    {
        @SuppressWarnings("unchecked")
        AsyncFunction<Object> coroutine =
            (AsyncFunction<Object>) clazz.getDeclaredConstructor().newInstance();
        CompletableFuture<Object> future = coroutine.start(queue);
        queue.run();
        return future.join();
    }

    private static Class<?> define(String internalName, ClassWriter cw)
    {
        return StacklessSupport.define(internalName, cw.toByteArray(), AsyncFunction.class).clazz;
    }

    private static void addConstructor(ClassWriter cw)
    {
        ClassWriter.MethodBuilder init = cw.method(Opcodes.ACC_PUBLIC, "<init>", "()V", 1);
        init.add(Insn.var(Opcodes.ALOAD, 0));
        init.add(Insn.method(Opcodes.INVOKESPECIAL, "stackless/AsyncFunction", "<init>", "()V", false));
        init.add(Insn.op(Opcodes.RETURN));
    }

    private static Method firstPrivateMethod(Class<?> c)
    {
        for(Method m : c.getDeclaredMethods())
            if(Modifier.isPrivate(m.getModifiers()) && !m.isSynthetic())
                return m;
        return null;
    }

    // ------------------------------------------------------------------ the trusted lookup

    private static void testTrustedLookup() throws Throwable
    {
        section("the trusted lookup");
        MethodHandles.Lookup trusted = UnsafeAccess.trusted();
        ok("is not the public lookup", trusted != MethodHandles.publicLookup());
        ok("its lookup class is java.lang.Object", trusted.lookupClass() == Object.class);

        Field value = String.class.getDeclaredField("value");
        MethodHandle getter = trusted.findGetter(String.class, "value", value.getType());
        eq("reads a private field of java.lang.String without setAccessible",
            Integer.valueOf(3), Integer.valueOf(Array.getLength(getter.invoke("abc"))));
    }

    // ------------------------------------------------------------------ JDK internals

    private static void testJdkPrivateField() throws Throwable
    {
        section("a private field of a JDK class");
        Field value = String.class.getDeclaredField("value");
        MethodType type = MethodType.methodType(value.getType(), String.class);
        MethodHandle h = StacklessSupport.fieldHandle(
            String.class, "value", StacklessSupport.descriptorOf(value.getType()), 1, type);
        eq("java.lang.String.value read through a bridge",
            Integer.valueOf(3), Integer.valueOf(Array.getLength(h.invoke("abc"))));
    }

    private static void testJdkPrivateMethod() throws Throwable
    {
        section("a private method of a JDK class");
        Method target = firstPrivateMethod(String.class);
        if(target == null)
        {
            skip("private java.lang.String method", "this JDK has none");
            return;
        }
        MethodType type = MethodType.methodType(target.getReturnType(), target.getParameterTypes());
        if(!Modifier.isStatic(target.getModifiers()))
            type = type.insertParameterTypes(0, String.class);
        MethodHandle h = StacklessSupport.methodHandle(
            String.class, target.getName(), StacklessSupport.descriptorOf(target), type);
        ok("resolved java.lang.String." + target.getName() + " (private)", h != null);
    }

    private static void testJdkPrivateConstructor() throws Throwable
    {
        section("a private constructor of a JDK class");
        Class<?>[] candidates = {
            String.class, java.util.ArrayList.class, java.util.HashMap.class,
            Thread.class, Integer.class, Class.class
        };
        Constructor<?> target = null;
        for(Class<?> c : candidates)
        {
            for(Constructor<?> k : c.getDeclaredConstructors())
                if(Modifier.isPrivate(k.getModifiers()) && !k.isSynthetic())
                {
                    target = k;
                    break;
                }
            if(target != null)
                break;
        }
        if(target == null)
        {
            skip("private JDK constructor", "this JDK has none in the probed classes");
            return;
        }
        Class<?> owner = target.getDeclaringClass();
        StringBuilder desc = new StringBuilder("(");
        for(Class<?> p : target.getParameterTypes())
            desc.append(StacklessSupport.descriptorOf(p));
        desc.append(")V");
        MethodHandle h = StacklessSupport.constructorHandle(
            owner, desc.toString(), MethodType.methodType(owner, target.getParameterTypes()));
        ok("resolved a private constructor of " + owner.getName(), h != null);
    }

    // ------------------------------------------------------------------ another package

    private static void testCrossPackageSuper() throws Throwable
    {
        section("a super call into another package");
        Sub sub = new Sub();
        MethodHandle h = StacklessSupport.specialHandle(
            Base.class, Sub.class, "over", "(I)I", MethodType.methodType(int.class, Base.class, int.class));
        int viaSpecial = (int) h.invokeExact((Base) sub, 1);
        eq("findSpecial reaches the overridden super method", Integer.valueOf(2), Integer.valueOf(viaSpecial));
        eq("a virtual call would not", Integer.valueOf(101), Integer.valueOf(sub.over(1)));
    }

    private static void testCrossPackageMembers() throws Throwable
    {
        section("private members of another package");
        Hidden hidden = Hidden.of("s3cret");

        MethodHandle reveal = StacklessSupport.methodHandle(
            Hidden.class, "reveal", "(I)Ljava/lang/String;",
            MethodType.methodType(String.class, Hidden.class, int.class));
        eq("private method", "s3cret-7", (String) reveal.invokeExact(hidden, 7));

        MethodHandle getter = StacklessSupport.fieldHandle(
            Hidden.class, "secret", "Ljava/lang/String;", 1,
            MethodType.methodType(String.class, Hidden.class));
        eq("private field", "s3cret", (String) getter.invokeExact(hidden));

        MethodHandle ctor = StacklessSupport.constructorHandle(
            Hidden.class, "(Ljava/lang/String;)V", MethodType.methodType(Hidden.class, String.class));
        Hidden made = (Hidden) ctor.invokeExact("made");
        eq("private constructor", "made", made.publicSecret());

        MethodHandle prot = StacklessSupport.methodHandle(
            Base.class, "prot", "(I)I", MethodType.methodType(int.class, Base.class, int.class));
        eq("protected method of another package", Integer.valueOf(6),
            Integer.valueOf((int) prot.invokeExact((Base) new Sub(), 2)));
    }

    // ------------------------------------------------------------------ defining and allocating

    private static void testDefine() throws Throwable
    {
        section("defining a class next to its neighbour");
        String name = "stackless/test/other/GeneratedByTest";
        ClassWriter cw = new ClassWriter(52, 0, Opcodes.ACC_PUBLIC, name, "java/lang/Object", null,
            Hidden.class.getClassLoader());

        ClassWriter.MethodBuilder init = cw.method(Opcodes.ACC_PUBLIC, "<init>", "()V", 1);
        init.add(Insn.var(Opcodes.ALOAD, 0));
        init.add(Insn.method(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
        init.add(Insn.op(Opcodes.RETURN));

        ClassWriter.MethodBuilder hello =
            cw.method(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "hello", "()Ljava/lang/String;", 0);
        hello.add(Insn.ldc("defined"));
        hello.add(Insn.op(Opcodes.ARETURN));

        StacklessSupport.Defined defined = StacklessSupport.define(name, cw.toByteArray(), Hidden.class);
        ok("landed in the neighbour's class loader", defined.clazz.getClassLoader() == Hidden.class.getClassLoader());
        ok("landed in the neighbour's package", "stackless.test.other".equals(defined.clazz.getPackage().getName()));
        eq("and runs", "defined", defined.clazz.getMethod("hello").invoke(null));
    }

    private static void testAllocate() throws Throwable
    {
        section("allocating without a constructor");
        Object o = StacklessSupport.allocate(Hidden.class);
        ok("a class with only a private constructor", o != null && o.getClass() == Hidden.class);
    }

    // ------------------------------------------------------------------ end to end

    private static void testMachinePlacement() throws Throwable
    {
        section("the generated machine of a coroutine in another package");
        OtherCoroutine coroutine = new OtherCoroutine("p");
        Class<?> machine = CoroutineTransformer.machineClass(OtherCoroutine.class);
        ok("machine in the coroutine's package", machine.getName().startsWith("stackless.test.other."));
        ok("machine in the coroutine's class loader",
            machine.getClassLoader() == OtherCoroutine.class.getClassLoader());

        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> future = coroutine.start(queue);
        queue.run();
        eq("private method of the coroutine bridged", "p:body", future.join());
    }

    private static void testGeneratedJdkField() throws Throwable
    {
        section("a coroutine reading a private field of java.lang.String");
        Field value = String.class.getDeclaredField("value");
        String desc = StacklessSupport.descriptorOf(value.getType());

        String name = "stackless/test/GenJdkField";
        ClassWriter cw = new ClassWriter(52, 0, Opcodes.ACC_PUBLIC, name, "stackless/AsyncFunction", null,
            AccessBypass.class.getClassLoader());
        addConstructor(cw);

        // return Integer.valueOf(Array.getLength("abc".value));
        ClassWriter.MethodBuilder t = cw.method(Opcodes.ACC_PROTECTED, "template", "()Ljava/lang/Object;", 1);
        t.add(Insn.ldc("abc"));
        t.add(Insn.field(Opcodes.GETFIELD, "java/lang/String", "value", desc));
        t.add(Insn.method(
            Opcodes.INVOKESTATIC, "java/lang/reflect/Array", "getLength", "(Ljava/lang/Object;)I", false));
        t.add(Insn.method(
            Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
        t.add(Insn.op(Opcodes.ARETURN));

        eq("bridged into java.base", Integer.valueOf(3), run(define(name, cw), new TaskQueue()));
    }

    private static void testGeneratedJdkMethod() throws Throwable
    {
        section("a coroutine calling a private method of java.util.ArrayList");
        try
        {
            java.util.ArrayList.class.getDeclaredMethod("outOfBoundsMsg", int.class);
        }
        catch(NoSuchMethodException e)
        {
            skip("private java.util method", "this JDK has no ArrayList.outOfBoundsMsg(int)");
            return;
        }

        String name = "stackless/test/GenJdkMethod";
        ClassWriter cw = new ClassWriter(52, 0, Opcodes.ACC_PUBLIC, name, "stackless/AsyncFunction", null,
            AccessBypass.class.getClassLoader());
        addConstructor(cw);

        // return new ArrayList().outOfBoundsMsg(5);
        ClassWriter.MethodBuilder t = cw.method(Opcodes.ACC_PROTECTED, "template", "()Ljava/lang/Object;", 1);
        t.add(Insn.type(Opcodes.NEW, "java/util/ArrayList"));
        t.add(Insn.op(Opcodes.DUP));
        t.add(Insn.method(Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false));
        t.add(Insn.op(Opcodes.ICONST_5));
        t.add(Insn.method(
            Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "outOfBoundsMsg", "(I)Ljava/lang/String;", false));
        t.add(Insn.op(Opcodes.ARETURN));

        Object result = run(define(name, cw), new TaskQueue());
        ok("bridged into java.base: " + result, result instanceof String && ((String) result).contains("5"));
    }
}
