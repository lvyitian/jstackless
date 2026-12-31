package stackless.test;

import stackless.AsyncFunction;
import stackless.TaskQueue;
import stackless.internal.ClassWriter;
import stackless.internal.Consts;
import stackless.internal.Insn;
import stackless.internal.Label;
import stackless.internal.Opcodes;
import stackless.internal.StacklessSupport;

import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.CompletableFuture;

/**
 * Coroutines written directly in bytecode, for the shapes Java source cannot express:
 * an await with values on the operand stack, a jsr/ret subroutine, a constant dynamic and
 * bootstrap method handles to members the generated class cannot reach.
 */
public class GeneratedCoroutines
{
    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Throwable
    {
        testStackSpill();
        testJsrRet();
        testCondy();
        testFieldHandle();
        testConstructorHandle();

        System.out.println();
        System.out.println(checks + " checks, " + failures + " failures");
        if(failures > 0)
            System.exit(1);
        System.out.println("ALL GENERATED TESTS PASSED");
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
        StacklessSupport.Defined defined =
            StacklessSupport.define(internalName, cw.toByteArray(), AsyncFunction.class);
        return defined.clazz;
    }

    private static void addConstructor(ClassWriter cw, String internalName)
    {
        ClassWriter.MethodBuilder init = cw.method(Opcodes.ACC_PUBLIC, "<init>", "()V", 1);
        init.add(Insn.var(Opcodes.ALOAD, 0));
        init.add(Insn.method(Opcodes.INVOKESPECIAL, "stackless/AsyncFunction", "<init>", "()V", false));
        init.add(Insn.op(Opcodes.RETURN));
    }

    private static void addDone(ClassWriter cw, String internalName)
    {
        ClassWriter.MethodBuilder done =
            cw.method(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "done", "()Ljava/util/concurrent/CompletableFuture;", 0);
        done.add(Insn.op(Opcodes.ACONST_NULL));
        done.add(Insn.method(
            Opcodes.INVOKESTATIC, "java/util/concurrent/CompletableFuture", "completedFuture",
            "(Ljava/lang/Object;)Ljava/util/concurrent/CompletableFuture;", false));
        done.add(Insn.op(Opcodes.ARETURN));
    }

    private static Insn await0()
    {
        return Insn.method(
            Opcodes.INVOKESTATIC, "stackless/AsyncFunction", "await0",
            "(Ljava/util/concurrent/CompletableFuture;)V", false);
    }

    // ------------------------------------------------------------------ operand stack

    private static void testStackSpill() throws Exception
    {
        section("an await with values on the operand stack");
        String name = "stackless/test/GenStackSpill";
        ClassWriter cw = new ClassWriter(52, 0, Opcodes.ACC_PUBLIC, name, "stackless/AsyncFunction", null,
            GeneratedCoroutines.class.getClassLoader());
        addConstructor(cw, name);
        addDone(cw, name);

        // int v0 = 1; await0(done()); return Integer.valueOf(v0 + 2);
        ClassWriter.MethodBuilder t = cw.method(Opcodes.ACC_PROTECTED, "template", "()Ljava/lang/Object;", 1);
        t.add(Insn.op(Opcodes.ICONST_1));
        t.add(Insn.method(Opcodes.INVOKESTATIC, name, "done", "()Ljava/util/concurrent/CompletableFuture;", false));
        t.add(await0());
        t.add(Insn.op(Opcodes.ICONST_2));
        t.add(Insn.op(Opcodes.IADD));
        t.add(Insn.method(
            Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
        t.add(Insn.op(Opcodes.ARETURN));

        eq("value hoisted across the suspension", Integer.valueOf(3), run(define(name, cw), new TaskQueue()));
    }

    // ------------------------------------------------------------------ jsr/ret

    private static void testJsrRet() throws Exception
    {
        section("a jsr/ret subroutine is inlined");
        String name = "stackless/test/GenJsr";
        // version 49: the last version whose verifier accepts jsr/ret
        ClassWriter cw = new ClassWriter(49, 0, Opcodes.ACC_PUBLIC, name, "stackless/AsyncFunction", null,
            GeneratedCoroutines.class.getClassLoader());
        cw.setVerify(false);
        addConstructor(cw, name);
        addDone(cw, name);

        // int i = 1; jsr L; await0(done()); jsr L; return Integer.valueOf(i);
        // L: astore 2; iinc 1, 10; ret 2
        ClassWriter.MethodBuilder t = cw.method(Opcodes.ACC_PROTECTED, "template", "()Ljava/lang/Object;", 3);
        t.add(Insn.op(Opcodes.ICONST_1));
        t.add(Insn.var(Opcodes.ISTORE, 1));
        Label sub = t.label();
        t.add(Insn.jump(Opcodes.JSR, sub));
        t.add(Insn.method(Opcodes.INVOKESTATIC, name, "done", "()Ljava/util/concurrent/CompletableFuture;", false));
        t.add(await0());
        t.add(Insn.jump(Opcodes.JSR, sub));
        t.add(Insn.var(Opcodes.ILOAD, 1));
        t.add(Insn.method(
            Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
        t.add(Insn.op(Opcodes.ARETURN));
        t.add(sub);
        t.add(Insn.var(Opcodes.ASTORE, 2));
        t.add(Insn.iinc(1, 10));
        t.add(Insn.var(Opcodes.RET, 2));

        eq("subroutine inlined at both call sites", Integer.valueOf(21), run(define(name, cw), new TaskQueue()));
    }

    // ------------------------------------------------------------------ condy

    private static void testCondy() throws Exception
    {
        section("a constant dynamic in template()");
        String spec = System.getProperty("java.specification.version");
        if("1.8".equals(spec))
        {
            skip("constant dynamic", "needs Java 11 or newer");
            return;
        }
        String name = "stackless/test/GenCondy";
        ClassWriter cw = new ClassWriter(55, 0, Opcodes.ACC_PUBLIC, name, "stackless/AsyncFunction", null,
            GeneratedCoroutines.class.getClassLoader());
        addConstructor(cw, name);

        Consts.CHandle bsm = new Consts.CHandle(Opcodes.H_INVOKESTATIC, new Consts.CRef(
            "stackless/test/GeneratedCoroutines", "constantBootstrap",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/String;", false));

        ClassWriter.MethodBuilder t = cw.method(Opcodes.ACC_PROTECTED, "template", "()Ljava/lang/Object;", 1);
        t.add(Insn.ldc(new Consts.CDynamic("x", "Ljava/lang/String;", new Consts.CBootstrap(bsm, new Object[0]))));
        t.add(Insn.op(Opcodes.ARETURN));

        eq("constant resolved by its bootstrap", "condy-x", run(define(name, cw), new TaskQueue()));
    }

    /** Bootstrap method of the constant dynamic above. */
    public static String constantBootstrap(MethodHandles.Lookup lookup, String name, Class<?> type)
    {
        return "condy-" + name;
    }

    // ------------------------------------------------------------------ handles

    private static void testFieldHandle() throws Exception
    {
        section("a bootstrap handle to a private field");
        String name = "stackless/test/GenFieldHandle";
        ClassWriter cw = new ClassWriter(52, 0, Opcodes.ACC_PUBLIC, name, "stackless/AsyncFunction", null,
            GeneratedCoroutines.class.getClassLoader());
        cw.field(Opcodes.ACC_PRIVATE, "secret", "Ljava/lang/String;");

        ClassWriter.MethodBuilder init = cw.method(Opcodes.ACC_PUBLIC, "<init>", "()V", 1);
        init.add(Insn.var(Opcodes.ALOAD, 0));
        init.add(Insn.method(Opcodes.INVOKESPECIAL, "stackless/AsyncFunction", "<init>", "()V", false));
        init.add(Insn.var(Opcodes.ALOAD, 0));
        init.add(Insn.ldc("s3cret"));
        init.add(Insn.field(Opcodes.PUTFIELD, name, "secret", "Ljava/lang/String;"));
        init.add(Insn.op(Opcodes.RETURN));

        Consts.CHandle bsm = new Consts.CHandle(Opcodes.H_INVOKESTATIC, new Consts.CRef(
            "stackless/test/GeneratedCoroutines", "fieldBootstrap",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                + "Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/CallSite;", false));
        Consts.CHandle getter = new Consts.CHandle(
            Opcodes.H_GETFIELD, new Consts.CRef(name, "secret", "Ljava/lang/String;", false));

        ClassWriter.MethodBuilder t = cw.method(Opcodes.ACC_PROTECTED, "template", "()Ljava/lang/Object;", 1);
        t.add(Insn.var(Opcodes.ALOAD, 0));
        t.add(Insn.indy("read", "(Ljava/lang/Object;)Ljava/lang/Object;",
            new Consts.CBootstrap(bsm, new Object[]{getter})));
        t.add(Insn.type(Opcodes.CHECKCAST, "java/lang/String"));
        t.add(Insn.op(Opcodes.ARETURN));

        eq("private field read through a bridge", "s3cret", run(define(name, cw), new TaskQueue()));
    }

    public static CallSite fieldBootstrap(
        MethodHandles.Lookup lookup, String name, MethodType type, MethodHandle getter)
    {
        return new ConstantCallSite(getter.asType(type));
    }

    private static void testConstructorHandle() throws Exception
    {
        section("a bootstrap handle to a private constructor");
        String name = "stackless/test/GenCtorHandle";
        ClassWriter cw = new ClassWriter(52, 0, Opcodes.ACC_PUBLIC, name, "stackless/AsyncFunction", null,
            GeneratedCoroutines.class.getClassLoader());
        cw.field(Opcodes.ACC_PRIVATE, "secret", "Ljava/lang/String;");

        // public no-arg constructor: the value a plain new would produce
        ClassWriter.MethodBuilder init = cw.method(Opcodes.ACC_PUBLIC, "<init>", "()V", 1);
        init.add(Insn.var(Opcodes.ALOAD, 0));
        init.add(Insn.method(Opcodes.INVOKESPECIAL, "stackless/AsyncFunction", "<init>", "()V", false));
        init.add(Insn.var(Opcodes.ALOAD, 0));
        init.add(Insn.ldc("not-the-ctor"));
        init.add(Insn.field(Opcodes.PUTFIELD, name, "secret", "Ljava/lang/String;"));
        init.add(Insn.op(Opcodes.RETURN));

        // the private constructor the bootstrap handle points at
        ClassWriter.MethodBuilder priv = cw.method(Opcodes.ACC_PRIVATE, "<init>", "(Ljava/lang/String;)V", 2);
        priv.add(Insn.var(Opcodes.ALOAD, 0));
        priv.add(Insn.method(Opcodes.INVOKESPECIAL, "stackless/AsyncFunction", "<init>", "()V", false));
        priv.add(Insn.var(Opcodes.ALOAD, 0));
        priv.add(Insn.ldc("made-by-ctor"));
        priv.add(Insn.field(Opcodes.PUTFIELD, name, "secret", "Ljava/lang/String;"));
        priv.add(Insn.op(Opcodes.RETURN));

        Consts.CHandle bsm = new Consts.CHandle(Opcodes.H_INVOKESTATIC, new Consts.CRef(
            "stackless/test/GeneratedCoroutines", "constructorBootstrap",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                + "Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/CallSite;", false));
        Consts.CHandle ctor = new Consts.CHandle(
            Opcodes.H_NEWINVOKESPECIAL, new Consts.CRef(name, "<init>", "(Ljava/lang/String;)V", false));

        ClassWriter.MethodBuilder t = cw.method(Opcodes.ACC_PROTECTED, "template", "()Ljava/lang/Object;", 2);
        t.add(Insn.ldc("ignored"));
        t.add(Insn.indy("make", "(Ljava/lang/Object;)Ljava/lang/Object;",
            new Consts.CBootstrap(bsm, new Object[]{ctor})));
        t.add(Insn.type(Opcodes.CHECKCAST, name));
        t.add(Insn.var(Opcodes.ASTORE, 1));
        t.add(Insn.var(Opcodes.ALOAD, 1));
        t.add(Insn.field(Opcodes.GETFIELD, name, "secret", "Ljava/lang/String;"));
        t.add(Insn.op(Opcodes.ARETURN));

        eq("private constructor called through a bridge", "made-by-ctor",
            run(define(name, cw), new TaskQueue()));
    }

    public static CallSite constructorBootstrap(
        MethodHandles.Lookup lookup, String name, MethodType type, MethodHandle ctor)
    {
        return new ConstantCallSite(ctor.asType(type));
    }
}
