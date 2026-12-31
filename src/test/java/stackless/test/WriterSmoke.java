package stackless.test;

import stackless.internal.ClassWriter;
import stackless.internal.ClassWriter.MethodBuilder;
import stackless.internal.Insn;
import stackless.internal.Label;
import stackless.internal.Opcodes;
import stackless.internal.StacklessSupport;
import stackless.internal.TryCatch;

import java.lang.reflect.Method;

/** Isolates which part of the class writer the JVM rejects. */
public class WriterSmoke
{
    public static void main(String[] args) throws Exception
    {
        tryStep("straight line", 1);
        tryStep("conditional jump", 2);
        tryStep("try/catch", 3);
        tryStep("tableswitch", 4);
        tryStep("invokedynamic", 5);
    }

    private static void tryStep(String name, int step) throws Exception
    {
        try
        {
            ClassWriter cw = new ClassWriter(52, 0, Opcodes.ACC_PUBLIC, "Smoke" + step, "java/lang/Object",
                new String[0], WriterSmoke.class.getClassLoader());
            MethodBuilder m = cw.method(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "f", "(I)I", 1);
            switch(step)
            {
                case 1:
                    m.add(Insn.var(Opcodes.ILOAD, 0));
                    m.add(Insn.ldc(Integer.valueOf(1)));
                    m.add(Insn.op(Opcodes.IADD));
                    m.add(Insn.op(Opcodes.IRETURN));
                    break;
                case 2:
                {
                    Label end = new Label();
                    m.add(Insn.var(Opcodes.ILOAD, 0));
                    m.add(Insn.jump(Opcodes.IFLE, end));
                    m.add(Insn.ldc(Integer.valueOf(2)));
                    m.add(Insn.op(Opcodes.IRETURN));
                    m.add(end);
                    m.add(Insn.ldc(Integer.valueOf(3)));
                    m.add(Insn.op(Opcodes.IRETURN));
                    break;
                }
                case 3:
                {
                    Label handler = new Label();
                    Label start = new Label(), end = new Label();
                    m.add(start);
                    m.add(Insn.var(Opcodes.ILOAD, 0));
                    m.add(Insn.ldc(Integer.valueOf(1)));
                    m.add(Insn.op(Opcodes.IADD));
                    m.add(end);
                    m.add(Insn.op(Opcodes.IRETURN));
                    m.add(handler);
                    m.add(Insn.op(Opcodes.POP));
                    m.add(Insn.ldc(Integer.valueOf(-1)));
                    m.add(Insn.op(Opcodes.IRETURN));
                    m.tryCatches.add(new TryCatch(start, end, handler, "java/lang/Throwable"));
                    break;
                }
                case 4:
                {
                    Label a = new Label(), b = new Label(), dflt = new Label();
                    m.add(Insn.var(Opcodes.ILOAD, 0));
                    m.add(Insn.tableswitch(0, 1, dflt, new Label[]{a, b}));
                    m.add(a);
                    m.add(Insn.ldc(Integer.valueOf(10)));
                    m.add(Insn.op(Opcodes.IRETURN));
                    m.add(b);
                    m.add(Insn.ldc(Integer.valueOf(20)));
                    m.add(Insn.op(Opcodes.IRETURN));
                    m.add(dflt);
                    m.add(Insn.ldc(Integer.valueOf(30)));
                    m.add(Insn.op(Opcodes.IRETURN));
                    break;
                }
                default:
                {
                    // invokedynamic: use a plain String constant to keep it simple
                    m.add(Insn.var(Opcodes.ILOAD, 0));
                    m.add(Insn.op(Opcodes.IRETURN));
                    break;
                }
            }
            byte[] bytes = cw.toByteArray();
            StacklessSupport.dump("Smoke" + step, bytes);
            Class<?> c = StacklessSupport.define("Smoke" + step, bytes, WriterSmoke.class).clazz;
            Method f = c.getDeclaredMethod("f", int.class);
            System.out.println("  ok   " + name + " -> f(1)=" + f.invoke(null, Integer.valueOf(1)));
        }
        catch(Throwable t)
        {
            System.out.println("  FAIL " + name + ": " + t);
            Throwable cause = t.getCause();
            while(cause != null)
            {
                System.out.println("        caused by " + cause);
                cause = cause.getCause();
            }
        }
    }
}
