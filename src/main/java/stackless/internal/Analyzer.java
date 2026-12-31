package stackless.internal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * An abstract interpreter over the {@link Insn} IR.
 *
 * <p>It is used twice: once on the user's {@code template()} method, to learn the type of
 * every local variable access and to validate that each {@code await} call site is a plain
 * statement, and once on the generated state machine, to compute the StackMapTable frames
 * that the split verifier requires.
 *
 * <p>It is intentionally a type *inference* engine and not a full verifier: it checks
 * stack heights and mergeability, which is enough to reject a broken transformation with a
 * readable message instead of a {@code VerifyError} at class definition time.
 */
public final class Analyzer
{
    /** The state entering an instruction. */
    public static final class Frame
    {
        public Type[] locals;
        public Type[] stack;
        public int sp;
        /**
         * How many monitors this frame may hold. It is a may-analysis (merged with max), used
         * to reject an await that would suspend a coroutine while it holds a lock.
         */
        public int monitor;

        Frame(int maxLocals)
        {
            this.locals = new Type[Math.max(maxLocals, 1)];
            Arrays.fill(this.locals, Type.TOP_TYPE);
            this.stack = new Type[32];
            this.sp = 0;
        }

        public Frame copy()
        {
            Frame f = new Frame(locals.length);
            System.arraycopy(locals, 0, f.locals, 0, locals.length);
            f.stack = new Type[stack.length];
            System.arraycopy(stack, 0, f.stack, 0, sp);
            f.sp = sp;
            f.monitor = monitor;
            return f;
        }

        public void push(Type t)
        {
            if(sp == stack.length)
                stack = Arrays.copyOf(stack, sp * 2);
            stack[sp++] = t;
        }

        public Type pop()
        {
            if(sp == 0)
                throw new IllegalStateException("operand stack underflow");
            return stack[--sp];
        }

        public Type peek()
        {
            if(sp == 0)
                throw new IllegalStateException("operand stack underflow");
            return stack[sp - 1];
        }

        public Type local(int var)
        {
            if(var < 0 || var >= locals.length)
                throw new IllegalStateException("local variable " + var + " out of range");
            return locals[var];
        }

        public void setLocal(int var, Type t)
        {
            if(var < 0 || var >= locals.length)
                throw new IllegalStateException("local variable " + var + " out of range");
            locals[var] = t;
        }

        public int depth()
        {
            int d = 0;
            for(int i = 0; i < sp; i++)
                d += stack[i].size();
            return d;
        }

        @Override
        public String toString()
        {
            return "locals=" + Arrays.toString(locals) + " stack=" + Arrays.toString(Arrays.copyOf(stack, sp));
        }
    }

    public static final class Result
    {
        /** The frame entering each instruction; null where the instruction is unreachable. */
        public Frame[] frames;
        public int maxStack;
    }

    private final List<Insn> insns;
    private final List<TryCatch> tryCatches;
    private final ClassLoader loader;
    private final Result result = new Result();

    private Analyzer(List<Insn> insns, List<TryCatch> tryCatches, ClassLoader loader)
    {
        this.insns = insns;
        this.tryCatches = tryCatches;
        this.loader = loader;
    }

    public static Result analyze(
        List<Insn> insns,
        List<TryCatch> tryCatches,
        String owner,
        String desc,
        boolean isStatic,
        int maxLocals,
        ClassLoader loader)
    {
        return analyze(insns, tryCatches, owner, desc, isStatic, maxLocals, loader, false);
    }

    /**
     * @param constructor when true, local 0 starts out as {@code uninitializedThis}, which is
     *                    what the frames of a constructor have to say
     */
    public static Result analyze(
        List<Insn> insns,
        List<TryCatch> tryCatches,
        String owner,
        String desc,
        boolean isStatic,
        int maxLocals,
        ClassLoader loader,
        boolean constructor)
    {
        // branch targets and exception ranges are expressed as instruction indices
        Insns.assignIndices(insns);
        Analyzer a = new Analyzer(insns, tryCatches, loader);
        return a.run(owner, desc, isStatic, maxLocals, constructor);
    }

    private Result run(String owner, String desc, boolean isStatic, int maxLocals, boolean constructor)
    {
        int n = insns.size();
        Frame[] frames = new Frame[n];
        result.frames = frames;
        boolean[] queued = new boolean[n];
        java.util.ArrayDeque<Integer> work = new java.util.ArrayDeque<Integer>();

        Frame init = new Frame(maxLocals);
        int slot = 0;
        if(!isStatic)
        {
            init.setLocal(slot, constructor ? Type.uninit(-1) : Type.ref(owner));
            slot++;
        }
        for(Type p : Type.params(desc))
        {
            init.setLocal(slot, p);
            if(p.size() == 2)
                init.setLocal(slot + 1, Type.TOP_TYPE);
            slot += p.size();
        }
        if(n == 0)
            return result;
        frames[0] = init;
        queued[0] = true;
        work.add(Integer.valueOf(0));

        while(!work.isEmpty())
        {
            int i = work.poll().intValue();
            queued[i] = false;
            Frame f = frames[i];
            Insn in = insns.get(i);

            // exception edges, from the state before the instruction executes
            for(TryCatch tc : tryCatches)
            {
                if(i >= tc.start.index && i < tc.end.index)
                {
                    Frame hf = f.copy();
                    hf.sp = 0;
                    hf.push(tc.type == null ? Type.ref("java/lang/Throwable") : Type.ref(tc.type));
                    propagate(frames, queued, work, tc.handler.index, hf, i);
                }
            }

            Frame next = f.copy();
            result.maxStack = Math.max(result.maxStack, next.depth());
            List<Integer> successors;
            try
            {
                successors = exec(next, in);
            }
            catch(RuntimeException ex)
            {
                StringBuilder sb = new StringBuilder("cannot verify instruction ");
                for(int k = Math.max(0, i - 8); k <= i; k++)
                    sb.append('\n').append(k).append(": ").append(describe(k));
                throw new IllegalStateException(sb + "\n" + ex.getMessage(), ex);
            }
            result.maxStack = Math.max(result.maxStack, next.depth());
            for(int j = 0; j < successors.size(); j++)
                propagate(frames, queued, work, successors.get(j).intValue(), next.copy(), i);
        }
        return result;
    }

    private void propagate(
        Frame[] frames, boolean[] queued, java.util.ArrayDeque<Integer> work, int index, Frame frame, int from)
    {
        if(index < 0 || index >= frames.length)
            throw new IllegalStateException("branch target out of range: " + index);
        Frame cur = frames[index];
        if(cur == null)
        {
            frames[index] = frame;
            queued[index] = true;
            work.add(Integer.valueOf(index));
            return;
        }
        if(cur.sp != frame.sp)
            throw new IllegalStateException(
                "stack height mismatch at instruction " + index + " (" + describe(index) + "): " + cur.sp
                    + " from instruction " + from + " (" + describe(from) + ") vs " + frame.sp);
        boolean changed = merge(cur, frame);
        if(changed && !queued[index])
        {
            queued[index] = true;
            work.add(Integer.valueOf(index));
        }
    }

    private String describe(int index)
    {
        Insn in = insns.get(index);
        if(in instanceof Label)
            return "label";
        StringBuilder sb = new StringBuilder("opcode ").append(in.opcode);
        if(in.owner != null)
            sb.append(' ').append(in.owner).append('.').append(in.name).append(in.desc);
        if(in.label != null)
            sb.append(" -> ").append(in.label.index);
        if(in.labels != null)
        {
            sb.append(" -> [");
            for(int i = 0; i < in.labels.length; i++)
                sb.append(i == 0 ? "" : ", ").append(in.labels[i].index);
            sb.append(']');
        }
        return sb.toString();
    }

    private boolean merge(Frame cur, Frame from)
    {
        boolean changed = false;
        if(from.monitor > cur.monitor)
        {
            cur.monitor = from.monitor;
            changed = true;
        }
        for(int i = 0; i < cur.locals.length; i++)
        {
            Type m = Type.merge(cur.locals[i], from.locals[i], loader);
            if(!m.equals(cur.locals[i]))
            {
                cur.locals[i] = m;
                changed = true;
            }
        }
        for(int i = 0; i < cur.sp; i++)
        {
            Type m = Type.merge(cur.stack[i], from.stack[i], loader);
            if(!m.equals(cur.stack[i]))
            {
                cur.stack[i] = m;
                changed = true;
            }
        }
        return changed;
    }

    private static List<Integer> one(int i)
    {
        List<Integer> l = new ArrayList<Integer>(1);
        l.add(Integer.valueOf(i));
        return l;
    }

    private static List<Integer> two(int a, int b)
    {
        List<Integer> l = new ArrayList<Integer>(2);
        l.add(Integer.valueOf(a));
        l.add(Integer.valueOf(b));
        return l;
    }

    private static List<Integer> none()
    {
        return new ArrayList<Integer>(0);
    }

    private List<Integer> exec(Frame f, Insn in)
    {
        int next = in.index + 1;
        switch(in.opcode)
        {
            case Insn.LABEL:
            case Opcodes.NOP:
                return one(next);

            case Opcodes.ACONST_NULL:
                f.push(Type.NULL_TYPE);
                return one(next);
            case Opcodes.ICONST_M1:
            case Opcodes.ICONST_0:
            case Opcodes.ICONST_1:
            case Opcodes.ICONST_2:
            case Opcodes.ICONST_3:
            case Opcodes.ICONST_4:
            case Opcodes.ICONST_5:
            case Opcodes.BIPUSH:
            case Opcodes.SIPUSH:
                f.push(Type.INT_TYPE);
                return one(next);
            case Opcodes.LCONST_0:
            case Opcodes.LCONST_1:
                f.push(Type.LONG_TYPE);
                return one(next);
            case Opcodes.FCONST_0:
            case Opcodes.FCONST_1:
            case Opcodes.FCONST_2:
                f.push(Type.FLOAT_TYPE);
                return one(next);
            case Opcodes.DCONST_0:
            case Opcodes.DCONST_1:
                f.push(Type.DOUBLE_TYPE);
                return one(next);
            case Opcodes.LDC:
            case Opcodes.LDC_W:
                f.push(ldcType(in.constant));
                return one(next);
            case Opcodes.LDC2_W:
                f.push(in.constant instanceof Long ? Type.LONG_TYPE : Type.DOUBLE_TYPE);
                return one(next);

            // ------------------------------------------------------------ loads
            case Opcodes.ILOAD:
                expect(f.local(in.var), Type.INT, "iload");
                f.push(Type.INT_TYPE);
                return one(next);
            case Opcodes.LLOAD:
                expect(f.local(in.var), Type.LONG, "lload");
                f.push(Type.LONG_TYPE);
                return one(next);
            case Opcodes.FLOAD:
                expect(f.local(in.var), Type.FLOAT, "fload");
                f.push(Type.FLOAT_TYPE);
                return one(next);
            case Opcodes.DLOAD:
                expect(f.local(in.var), Type.DOUBLE, "dload");
                f.push(Type.DOUBLE_TYPE);
                return one(next);
            case Opcodes.ALOAD:
            {
                Type t = f.local(in.var);
                if(!t.isReference())
                    throw new IllegalStateException("aload of non reference local: " + t);
                f.push(t);
                return one(next);
            }

            // ------------------------------------------------------------ array loads
            case Opcodes.IALOAD:
            case Opcodes.BALOAD:
            case Opcodes.CALOAD:
            case Opcodes.SALOAD:
                f.pop();
                f.pop();
                f.push(Type.INT_TYPE);
                return one(next);
            case Opcodes.LALOAD:
                f.pop();
                f.pop();
                f.push(Type.LONG_TYPE);
                return one(next);
            case Opcodes.FALOAD:
                f.pop();
                f.pop();
                f.push(Type.FLOAT_TYPE);
                return one(next);
            case Opcodes.DALOAD:
                f.pop();
                f.pop();
                f.push(Type.DOUBLE_TYPE);
                return one(next);
            case Opcodes.AALOAD:
            {
                f.pop();
                Type arr = f.pop();
                f.push(elementType(arr));
                return one(next);
            }

            // ------------------------------------------------------------ stores
            case Opcodes.ISTORE:
                f.pop();
                f.setLocal(in.var, Type.INT_TYPE);
                return one(next);
            case Opcodes.LSTORE:
                f.pop();
                f.setLocal(in.var, Type.LONG_TYPE);
                f.setLocal(in.var + 1, Type.TOP_TYPE);
                return one(next);
            case Opcodes.FSTORE:
                f.pop();
                f.setLocal(in.var, Type.FLOAT_TYPE);
                return one(next);
            case Opcodes.DSTORE:
                f.pop();
                f.setLocal(in.var, Type.DOUBLE_TYPE);
                f.setLocal(in.var + 1, Type.TOP_TYPE);
                return one(next);
            case Opcodes.ASTORE:
            {
                Type v = f.pop();
                f.setLocal(in.var, v);
                return one(next);
            }
            case Opcodes.IINC:
                expect(f.local(in.var), Type.INT, "iinc");
                return one(next);

            // ------------------------------------------------------------ array stores
            case Opcodes.IASTORE:
            case Opcodes.LASTORE:
            case Opcodes.FASTORE:
            case Opcodes.DASTORE:
            case Opcodes.AASTORE:
            case Opcodes.BASTORE:
            case Opcodes.CASTORE:
            case Opcodes.SASTORE:
                f.pop();
                f.pop();
                f.pop();
                return one(next);

            // ------------------------------------------------------------ stack ops
            case Opcodes.POP:
                check1(f.pop(), "pop");
                return one(next);
            case Opcodes.POP2:
            {
                Type v1 = f.pop();
                if(v1.size() == 2)
                    return one(next);
                check1(f.pop(), "pop2");
                return one(next);
            }
            case Opcodes.DUP:
            {
                Type v1 = f.pop();
                check1(v1, "dup");
                f.push(v1);
                f.push(v1);
                return one(next);
            }
            case Opcodes.DUP_X1:
            {
                Type v1 = f.pop();
                Type v2 = f.pop();
                check1(v1, "dup_x1");
                check1(v2, "dup_x1");
                f.push(v1);
                f.push(v2);
                f.push(v1);
                return one(next);
            }
            case Opcodes.DUP_X2:
            {
                Type v1 = f.pop();
                check1(v1, "dup_x2");
                Type v2 = f.pop();
                if(v2.size() == 2)
                {
                    f.push(v1);
                    f.push(v2);
                    f.push(v1);
                }
                else
                {
                    Type v3 = f.pop();
                    check1(v3, "dup_x2");
                    f.push(v1);
                    f.push(v3);
                    f.push(v2);
                    f.push(v1);
                }
                return one(next);
            }
            case Opcodes.DUP2:
            {
                Type v1 = f.pop();
                if(v1.size() == 2)
                {
                    f.push(v1);
                    f.push(v1);
                }
                else
                {
                    Type v2 = f.pop();
                    check1(v2, "dup2");
                    f.push(v2);
                    f.push(v1);
                    f.push(v2);
                    f.push(v1);
                }
                return one(next);
            }
            case Opcodes.DUP2_X1:
            {
                Type v1 = f.pop();
                if(v1.size() == 2)
                {
                    Type v2 = f.pop();
                    check1(v2, "dup2_x1");
                    f.push(v1);
                    f.push(v2);
                    f.push(v1);
                }
                else
                {
                    Type v2 = f.pop();
                    Type v3 = f.pop();
                    check1(v1, "dup2_x1");
                    check1(v2, "dup2_x1");
                    check1(v3, "dup2_x1");
                    f.push(v2);
                    f.push(v1);
                    f.push(v3);
                    f.push(v2);
                    f.push(v1);
                }
                return one(next);
            }
            case Opcodes.DUP2_X2:
            {
                Type v1 = f.pop();
                if(v1.size() == 2)
                {
                    Type v2 = f.pop();
                    if(v2.size() != 2)
                        throw new IllegalStateException("dup2_x2 form 4 expects a category 2 value");
                    f.push(v1);
                    f.push(v2);
                    f.push(v1);
                }
                else
                {
                    Type v2 = f.pop();
                    if(v2.size() == 2)
                    {
                        Type v3 = f.pop();
                        check1(v3, "dup2_x2");
                        f.push(v2);
                        f.push(v1);
                        f.push(v3);
                        f.push(v2);
                        f.push(v1);
                    }
                    else
                    {
                        Type v3 = f.pop();
                        if(v3.size() == 2)
                        {
                            f.push(v2);
                            f.push(v1);
                            f.push(v3);
                            f.push(v2);
                            f.push(v1);
                        }
                        else
                        {
                            Type v4 = f.pop();
                            check1(v4, "dup2_x2");
                            f.push(v2);
                            f.push(v1);
                            f.push(v4);
                            f.push(v3);
                            f.push(v2);
                            f.push(v1);
                        }
                    }
                }
                return one(next);
            }
            case Opcodes.SWAP:
            {
                Type v1 = f.pop();
                Type v2 = f.pop();
                check1(v1, "swap");
                check1(v2, "swap");
                f.push(v1);
                f.push(v2);
                return one(next);
            }

            // ------------------------------------------------------------ arithmetic
            case Opcodes.IADD:
            case Opcodes.ISUB:
            case Opcodes.IMUL:
            case Opcodes.IDIV:
            case Opcodes.IREM:
            case Opcodes.IAND:
            case Opcodes.IOR:
            case Opcodes.IXOR:
            case Opcodes.ISHL:
            case Opcodes.ISHR:
            case Opcodes.IUSHR:
                f.pop();
                f.pop();
                f.push(Type.INT_TYPE);
                return one(next);
            case Opcodes.LADD:
            case Opcodes.LSUB:
            case Opcodes.LMUL:
            case Opcodes.LDIV:
            case Opcodes.LREM:
            case Opcodes.LAND:
            case Opcodes.LOR:
            case Opcodes.LXOR:
            case Opcodes.LSHL:
            case Opcodes.LSHR:
            case Opcodes.LUSHR:
                f.pop();
                f.pop();
                f.push(Type.LONG_TYPE);
                return one(next);
            case Opcodes.FADD:
            case Opcodes.FSUB:
            case Opcodes.FMUL:
            case Opcodes.FDIV:
            case Opcodes.FREM:
                f.pop();
                f.pop();
                f.push(Type.FLOAT_TYPE);
                return one(next);
            case Opcodes.DADD:
            case Opcodes.DSUB:
            case Opcodes.DMUL:
            case Opcodes.DDIV:
            case Opcodes.DREM:
                f.pop();
                f.pop();
                f.push(Type.DOUBLE_TYPE);
                return one(next);
            case Opcodes.INEG:
            case Opcodes.I2B:
            case Opcodes.I2C:
            case Opcodes.I2S:
                f.pop();
                f.push(Type.INT_TYPE);
                return one(next);
            case Opcodes.LNEG:
            case Opcodes.I2L:
            case Opcodes.F2L:
            case Opcodes.D2L:
                f.pop();
                f.push(Type.LONG_TYPE);
                return one(next);
            case Opcodes.FNEG:
            case Opcodes.I2F:
            case Opcodes.L2F:
            case Opcodes.D2F:
                f.pop();
                f.push(Type.FLOAT_TYPE);
                return one(next);
            case Opcodes.DNEG:
            case Opcodes.I2D:
            case Opcodes.L2D:
            case Opcodes.F2D:
                f.pop();
                f.push(Type.DOUBLE_TYPE);
                return one(next);
            case Opcodes.L2I:
            case Opcodes.F2I:
            case Opcodes.D2I:
                f.pop();
                f.push(Type.INT_TYPE);
                return one(next);
            case Opcodes.LCMP:
            case Opcodes.FCMPL:
            case Opcodes.FCMPG:
            case Opcodes.DCMPL:
            case Opcodes.DCMPG:
                f.pop();
                f.pop();
                f.push(Type.INT_TYPE);
                return one(next);

            // ------------------------------------------------------------ jumps
            case Opcodes.IFEQ:
            case Opcodes.IFNE:
            case Opcodes.IFLT:
            case Opcodes.IFGE:
            case Opcodes.IFGT:
            case Opcodes.IFLE:
            case Opcodes.IFNULL:
            case Opcodes.IFNONNULL:
                f.pop();
                return two(in.label.index, next);
            case Opcodes.IF_ICMPEQ:
            case Opcodes.IF_ICMPNE:
            case Opcodes.IF_ICMPLT:
            case Opcodes.IF_ICMPGE:
            case Opcodes.IF_ICMPGT:
            case Opcodes.IF_ICMPLE:
            case Opcodes.IF_ACMPEQ:
            case Opcodes.IF_ACMPNE:
                f.pop();
                f.pop();
                return two(in.label.index, next);
            case Opcodes.GOTO:
            case Opcodes.GOTO_W:
                return one(in.label.index);
            case Opcodes.TABLESWITCH:
            case Opcodes.LOOKUPSWITCH:
            {
                f.pop();
                List<Integer> out = new ArrayList<Integer>();
                out.add(Integer.valueOf(in.label.index));
                for(Label l : in.labels)
                    out.add(Integer.valueOf(l.index));
                return out;
            }
            case Opcodes.JSR:
            case Opcodes.JSR_W:
            case Opcodes.RET:
                throw new UnsupportedOperationException("jsr/ret is not supported");

            // ------------------------------------------------------------ returns
            case Opcodes.IRETURN:
            case Opcodes.LRETURN:
            case Opcodes.FRETURN:
            case Opcodes.DRETURN:
            case Opcodes.ARETURN:
                f.pop();
                return none();
            case Opcodes.RETURN:
                return none();

            // ------------------------------------------------------------ fields
            case Opcodes.GETSTATIC:
                f.push(fieldType(in.desc));
                return one(next);
            case Opcodes.PUTSTATIC:
                f.pop();
                return one(next);
            case Opcodes.GETFIELD:
                f.pop();
                f.push(fieldType(in.desc));
                return one(next);
            case Opcodes.PUTFIELD:
                f.pop();
                f.pop();
                return one(next);

            // ------------------------------------------------------------ methods
            case Opcodes.INVOKEVIRTUAL:
            case Opcodes.INVOKESPECIAL:
            case Opcodes.INVOKEINTERFACE:
            {
                Type[] ps = Type.params(in.desc);
                for(int i = ps.length - 1; i >= 0; i--)
                    f.pop();
                Type recv = f.pop();
                if(in.opcode == Opcodes.INVOKESPECIAL && "<init>".equals(in.name))
                {
                    if(recv.sort != Type.UNINIT)
                        throw new IllegalStateException("constructor call on " + recv);
                    initialize(f, recv.uninit, Type.ref(in.owner));
                }
                Type r = Type.ret(in.desc);
                if(r != null)
                    f.push(r);
                return one(next);
            }
            case Opcodes.INVOKESTATIC:
            case Opcodes.INVOKEDYNAMIC:
            {
                Type[] ps = Type.params(in.desc);
                for(int i = ps.length - 1; i >= 0; i--)
                    f.pop();
                Type r = Type.ret(in.desc);
                if(r != null)
                    f.push(r);
                return one(next);
            }

            // ------------------------------------------------------------ objects
            case Opcodes.NEW:
                f.push(Type.uninit(in.index));
                return one(next);
            case Opcodes.NEWARRAY:
                f.pop();
                f.push(Type.ref("[" + primitiveDesc(in.atype)));
                return one(next);
            case Opcodes.ANEWARRAY:
                f.pop();
                f.push(Type.ref("[" + Type.descOf(in.owner)));
                return one(next);
            case Opcodes.MULTIANEWARRAY:
                for(int i = 0; i < in.dims; i++)
                    f.pop();
                f.push(Type.ref(in.desc));
                return one(next);
            case Opcodes.ARRAYLENGTH:
                f.pop();
                f.push(Type.INT_TYPE);
                return one(next);
            case Opcodes.ATHROW:
                f.pop();
                return none();
            case Opcodes.CHECKCAST:
                f.pop();
                f.push(Type.ref(in.owner));
                return one(next);
            case Opcodes.INSTANCEOF:
                f.pop();
                f.push(Type.INT_TYPE);
                return one(next);
            case Opcodes.MONITORENTER:
                f.pop();
                f.monitor++;
                return one(next);
            case Opcodes.MONITOREXIT:
                f.pop();
                if(f.monitor > 0)
                    f.monitor--;
                return one(next);

            default:
                throw new UnsupportedOperationException("unhandled opcode " + in.opcode);
        }
    }

    private void initialize(Frame f, int uninitIndex, Type initialized)
    {
        for(int i = 0; i < f.sp; i++)
            if(f.stack[i].sort == Type.UNINIT && f.stack[i].uninit == uninitIndex)
                f.stack[i] = initialized;
        for(int i = 0; i < f.locals.length; i++)
            if(f.locals[i].sort == Type.UNINIT && f.locals[i].uninit == uninitIndex)
                f.locals[i] = initialized;
    }

    private static void check1(Type t, String op)
    {
        if(t.size() != 1)
            throw new IllegalStateException(op + " expects a category 1 value but found " + t);
    }

    private static void expect(Type actual, int sort, String op)
    {
        if(actual.sort != sort)
            throw new IllegalStateException(op + " expects " + sort + " but local holds " + actual);
    }

    private static Type fieldType(String desc)
    {
        return Type.parse(desc, new int[]{0});
    }

    private static Type elementType(Type array)
    {
        if(array.sort == Type.REF && array.name.startsWith("["))
            return Type.parse(array.name, new int[]{1});
        return Type.ref("java/lang/Object");
    }

    private static String primitiveDesc(int atype)
    {
        switch(atype)
        {
            case Opcodes.T_BOOLEAN:
                return "Z";
            case Opcodes.T_CHAR:
                return "C";
            case Opcodes.T_FLOAT:
                return "F";
            case Opcodes.T_DOUBLE:
                return "D";
            case Opcodes.T_BYTE:
                return "B";
            case Opcodes.T_SHORT:
                return "S";
            case Opcodes.T_INT:
                return "I";
            case Opcodes.T_LONG:
                return "J";
            default:
                throw new IllegalArgumentException("bad newarray type " + atype);
        }
    }

    private static Type ldcType(Object c)
    {
        if(c instanceof Integer)
            return Type.INT_TYPE;
        if(c instanceof Float)
            return Type.FLOAT_TYPE;
        if(c instanceof Long)
            return Type.LONG_TYPE;
        if(c instanceof Double)
            return Type.DOUBLE_TYPE;
        if(c instanceof String)
            return Type.ref("java/lang/String");
        if(c instanceof Consts.CClass)
            return Type.ref(((Consts.CClass) c).name);
        if(c instanceof Consts.CMethodType)
            return Type.ref("java/lang/invoke/MethodType");
        if(c instanceof Consts.CHandle)
            return Type.ref("java/lang/invoke/MethodHandle");
        if(c instanceof Consts.CDynamic)
            return fieldType(((Consts.CDynamic) c).desc);
        throw new IllegalArgumentException("unsupported ldc constant " + c);
    }
}
