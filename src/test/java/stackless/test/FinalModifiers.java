package stackless.test;

import stackless.AsyncFunction;
import stackless.TaskQueue;
import stackless.internal.ClassWriter;
import stackless.internal.Consts;
import stackless.internal.CoroutineTransformer;
import stackless.internal.Insn;
import stackless.internal.Opcodes;
import stackless.internal.StacklessSupport;
import stackless.test.other.FinalFields;

import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.CompletableFuture;

/**
 * Everything {@code final} used to get in the way of: a final coroutine class, a final
 * {@code run()}, a final {@code template()}, a final super method and - the one the JVM really
 * enforces - writes to final fields of another class.
 */
public class FinalModifiers
{
    private static final String FIELDS = "stackless/test/other/FinalFields";

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Throwable
    {
        testFinalCoroutineClass();
        testFinalSuperMethod();
        testPublicFinalFieldWrites();
        testPrivateFinalFieldWrite();
        testFinalFieldHandle();

        System.out.println();
        System.out.println(checks + " checks, " + failures + " failures");
        if(failures > 0)
            System.exit(1);
        System.out.println("ALL FINAL MODIFIER TESTS PASSED");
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

    // ------------------------------------------------------------------ final classes and methods

    /** A final class with a final run() and a final template(): the library used to reject it. */
    public static final class FinalCoroutine extends AsyncFunction<String>
    {
        private final String prefix;

        public FinalCoroutine(String prefix)
        {
            this.prefix = prefix;
        }

        @Override
        public final void run()
        {
            throw new UnsupportedOperationException("the library never calls run() on a coroutine");
        }

        @Override
        protected final String template() throws Throwable
        {
            await0(CompletableFuture.<Void>completedFuture(null));
            return prefix + ":final";
        }
    }

    private static void testFinalCoroutineClass() throws Exception
    {
        section("a final coroutine class with a final run() and a final template()");
        Class<?> machine = CoroutineTransformer.machineClass(FinalCoroutine.class);
        ok("a machine was generated", machine != null);

        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> future = new FinalCoroutine("p").start(queue);
        queue.run();
        eq("it runs", "p:final", future.join());
    }

    public static class FinalMethodBase extends AsyncFunction<String>
    {
        public final String tag()
        {
            return "base";
        }

        @Override
        protected String template() throws Throwable
        {
            return tag();
        }
    }

    public static class FinalMethodChild extends FinalMethodBase
    {
        @Override
        protected String template() throws Throwable
        {
            return "child:" + super.tag();
        }
    }

    private static void testFinalSuperMethod() throws Exception
    {
        section("a super call to a final method");
        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> future = new FinalMethodChild().start(queue);
        queue.run();
        eq("reaches the final super method", "child:base", future.join());
    }

    // ------------------------------------------------------------------ final fields

    private static void testPublicFinalFieldWrites() throws Exception
    {
        section("a coroutine writing public final fields of another class");
        String name = "stackless/test/GenFinalWrite";
        ClassWriter cw = new ClassWriter(52, 0, Opcodes.ACC_PUBLIC, name, "stackless/AsyncFunction", null,
            FinalModifiers.class.getClassLoader());
        addConstructor(cw);

        // FinalFields o = new FinalFields();
        // FinalFields.STATIC_FINAL = "after-static";
        // o.INSTANCE_FINAL = "after-instance";
        // return o.INSTANCE_FINAL;
        ClassWriter.MethodBuilder t = cw.method(Opcodes.ACC_PROTECTED, "template", "()Ljava/lang/Object;", 2);
        t.add(Insn.type(Opcodes.NEW, FIELDS));
        t.add(Insn.op(Opcodes.DUP));
        t.add(Insn.method(Opcodes.INVOKESPECIAL, FIELDS, "<init>", "()V", false));
        t.add(Insn.var(Opcodes.ASTORE, 1));
        t.add(Insn.ldc("after-static"));
        t.add(Insn.field(Opcodes.PUTSTATIC, FIELDS, "STATIC_FINAL", "Ljava/lang/String;"));
        t.add(Insn.var(Opcodes.ALOAD, 1));
        t.add(Insn.ldc("after-instance"));
        t.add(Insn.field(Opcodes.PUTFIELD, FIELDS, "INSTANCE_FINAL", "Ljava/lang/String;"));
        t.add(Insn.var(Opcodes.ALOAD, 1));
        t.add(Insn.field(Opcodes.GETFIELD, FIELDS, "INSTANCE_FINAL", "Ljava/lang/String;"));
        t.add(Insn.op(Opcodes.ARETURN));

        eq("instance final field written", "after-instance", run(define(name, cw), new TaskQueue()));
        eq("static final field written", "after-static",
            FinalFields.class.getDeclaredField("STATIC_FINAL").get(null));
    }

    private static void testPrivateFinalFieldWrite() throws Exception
    {
        section("a coroutine writing a private final field of another class");
        String name = "stackless/test/GenPrivateFinalWrite";
        ClassWriter cw = new ClassWriter(52, 0, Opcodes.ACC_PUBLIC, name, "stackless/AsyncFunction", null,
            FinalModifiers.class.getClassLoader());
        addConstructor(cw);

        // FinalFields o = new FinalFields();
        // o.PRIVATE_FINAL = "after-private";
        // return o.PRIVATE_FINAL;
        ClassWriter.MethodBuilder t = cw.method(Opcodes.ACC_PROTECTED, "template", "()Ljava/lang/Object;", 2);
        t.add(Insn.type(Opcodes.NEW, FIELDS));
        t.add(Insn.op(Opcodes.DUP));
        t.add(Insn.method(Opcodes.INVOKESPECIAL, FIELDS, "<init>", "()V", false));
        t.add(Insn.var(Opcodes.ASTORE, 1));
        t.add(Insn.var(Opcodes.ALOAD, 1));
        t.add(Insn.ldc("after-private"));
        t.add(Insn.field(Opcodes.PUTFIELD, FIELDS, "PRIVATE_FINAL", "Ljava/lang/String;"));
        t.add(Insn.var(Opcodes.ALOAD, 1));
        t.add(Insn.field(Opcodes.GETFIELD, FIELDS, "PRIVATE_FINAL", "Ljava/lang/String;"));
        t.add(Insn.op(Opcodes.ARETURN));

        eq("private final field written and read back", "after-private",
            run(define(name, cw), new TaskQueue()));
    }

    private static void testFinalFieldHandle() throws Exception
    {
        section("a bootstrap handle that writes a final field");
        String name = "stackless/test/GenFinalHandle";
        ClassWriter cw = new ClassWriter(52, 0, Opcodes.ACC_PUBLIC, name, "stackless/AsyncFunction", null,
            FinalModifiers.class.getClassLoader());
        addConstructor(cw);

        Consts.CHandle bsm = new Consts.CHandle(Opcodes.H_INVOKESTATIC, new Consts.CRef(
            "stackless/test/FinalModifiers", "finalFieldBootstrap",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                + "Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/CallSite;", false));
        Consts.CHandle setter = new Consts.CHandle(
            Opcodes.H_PUTFIELD, new Consts.CRef(FIELDS, "INSTANCE_FINAL", "Ljava/lang/String;", false));

        // FinalFields o = new FinalFields();
        // write(o, "after-handle");        // invokedynamic over a H_PUTFIELD handle
        // return o.INSTANCE_FINAL;
        ClassWriter.MethodBuilder t = cw.method(Opcodes.ACC_PROTECTED, "template", "()Ljava/lang/Object;", 2);
        t.add(Insn.type(Opcodes.NEW, FIELDS));
        t.add(Insn.op(Opcodes.DUP));
        t.add(Insn.method(Opcodes.INVOKESPECIAL, FIELDS, "<init>", "()V", false));
        t.add(Insn.var(Opcodes.ASTORE, 1));
        t.add(Insn.var(Opcodes.ALOAD, 1));
        t.add(Insn.ldc("after-handle"));
        t.add(Insn.indy("write", "(Ljava/lang/Object;Ljava/lang/Object;)V",
            new Consts.CBootstrap(bsm, new Object[]{setter})));
        t.add(Insn.var(Opcodes.ALOAD, 1));
        t.add(Insn.field(Opcodes.GETFIELD, FIELDS, "INSTANCE_FINAL", "Ljava/lang/String;"));
        t.add(Insn.op(Opcodes.ARETURN));

        eq("final field written through a bootstrap handle", "after-handle",
            run(define(name, cw), new TaskQueue()));
    }

    public static CallSite finalFieldBootstrap(
        MethodHandles.Lookup lookup, String name, MethodType type, MethodHandle setter)
    {
        return new ConstantCallSite(setter.asType(type));
    }
}
