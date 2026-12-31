package stackless.internal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Emits a class file from scratch, including the constant pool, the BootstrapMethods
 * attribute and the StackMapTable frames computed by {@link Analyzer}.
 *
 * <p>Instruction operands are always emitted in their wide form ({@code ldc_w},
 * {@code goto_w}) so that code generation is a single pass over fixed size instructions.
 */
public final class ClassWriter
{
    /** A method under construction. */
    public static final class MethodBuilder
    {
        public final int access;
        public final String name;
        public final String desc;
        public final List<Insn> insns = new ArrayList<Insn>();
        public final List<TryCatch> tryCatches = new ArrayList<TryCatch>();
        public int maxLocals;

        MethodBuilder(int access, String name, String desc, int maxLocals)
        {
            this.access = access;
            this.name = name;
            this.desc = desc;
            this.maxLocals = maxLocals;
        }

        public Label label()
        {
            Label l = new Label();
            insns.add(l);
            return l;
        }

        public void add(Insn in)
        {
            insns.add(in);
        }
    }

    private static final class FrameEntry
    {
        int offset;
        /** Pairs of (verification type tag, extra) - extra is a pool index or a code offset. */
        int[] encoded;
        int numLocals;
        int numStack;
    }

    private static final class Compiled
    {
        MethodBuilder method;
        int maxStack;
        int[] cpi;
        int[] offsets;
        int codeLength;
        List<FrameEntry> frames = new ArrayList<FrameEntry>();
    }

    private final int majorVersion;
    private final int minorVersion;
    private final int access;
    private final String name;
    private final String superName;
    private final String[] interfaces;
    private final ClassLoader loader;

    private final Pool pool = new Pool();
    private final List<int[]> fields = new ArrayList<int[]>();
    private final List<MethodBuilder> methods = new ArrayList<MethodBuilder>();
    private final List<Consts.CBootstrap> bootstraps = new ArrayList<Consts.CBootstrap>();
    /**
     * When false, no frames are computed or written and {@code max_stack} is a plain upper
     * bound. Only useful for pre Java 6 class files (version 49 and below), which the JVM
     * verifies with the old inference verifier and which may contain {@code jsr}/{@code ret}.
     */
    private boolean verify = true;

    public ClassWriter(
        int majorVersion, int minorVersion, int access, String name, String superName, String[] interfaces,
        ClassLoader loader)
    {
        this.majorVersion = majorVersion;
        this.minorVersion = minorVersion;
        this.access = access;
        this.name = name;
        this.superName = superName;
        this.interfaces = interfaces == null ? new String[0] : interfaces;
        this.loader = loader;
    }

    /** Turns frame computation off; see {@link #verify}. */
    public void setVerify(boolean verify)
    {
        this.verify = verify;
    }

    public void field(int access, String name, String desc)
    {
        fields.add(new int[]{access, pool.addUtf8(name), pool.addUtf8(desc)});
    }

    public MethodBuilder method(int access, String name, String desc, int maxLocals)
    {
        MethodBuilder m = new MethodBuilder(access, name, desc, maxLocals);
        methods.add(m);
        return m;
    }

    // ------------------------------------------------------------------ emit

    public byte[] toByteArray()
    {
        List<Compiled> compiled = new ArrayList<Compiled>();
        for(MethodBuilder m : methods)
            compiled.add(compile(m));

        int thisClass = pool.addClass(name);
        int superClass = superName == null ? 0 : pool.addClass(superName);
        int[] ifaceIdx = new int[interfaces.length];
        for(int i = 0; i < interfaces.length; i++)
            ifaceIdx[i] = pool.addClass(interfaces[i]);

        // a bootstrap argument may itself be a constant dynamic, which can register further
        // bootstrap methods, so this list has to grow while it is being built
        List<int[]> bsmList = new ArrayList<int[]>();
        for(int i = 0; i < bootstraps.size(); i++)
        {
            Consts.CBootstrap bsm = bootstraps.get(i);
            int[] data = new int[2 + bsm.args.length];
            data[0] = pool.addHandle(bsm.bsm);
            data[1] = bsm.args.length;
            for(int j = 0; j < bsm.args.length; j++)
                data[2 + j] = bootstrapArgIndex(bsm.args[j]);
            bsmList.add(data);
        }
        int[][] bsmData = bsmList.toArray(new int[bsmList.size()][]);

        // every name the method and exception tables need must be in the pool before it is written
        for(MethodBuilder m : methods)
        {
            pool.addUtf8(m.name);
            pool.addUtf8(m.desc);
            for(TryCatch tc : m.tryCatches)
                if(tc.type != null)
                    pool.addClass(tc.type);
        }

        int codeAttrName = pool.addUtf8("Code");
        int stackMapAttrName = pool.addUtf8("StackMapTable");
        int bootstrapAttrName = pool.addUtf8("BootstrapMethods");

        ByteOut out = new ByteOut();
        out.u4(0xCAFEBABE);
        out.u2(minorVersion);
        out.u2(majorVersion);
        out.u2(pool.count());
        for(Pool.Entry e : pool.entries())
            if(e != null)
                pool.write(out, e);

        out.u2(access);
        out.u2(thisClass);
        out.u2(superClass);
        out.u2(ifaceIdx.length);
        for(int idx : ifaceIdx)
            out.u2(idx);

        out.u2(fields.size());
        for(int[] f : fields)
        {
            out.u2(f[0]);
            out.u2(f[1]);
            out.u2(f[2]);
            out.u2(0);
        }

        out.u2(compiled.size());
        for(Compiled c : compiled)
        {
            MethodBuilder m = c.method;
            out.u2(m.access);
            out.u2(pool.addUtf8(m.name));
            out.u2(pool.addUtf8(m.desc));
            out.u2(1);

            ByteOut code = new ByteOut();
            for(int i = 0; i < m.insns.size(); i++)
                writeInsn(code, m.insns.get(i), c.offsets[i], c.cpi[i], c.offsets);
            if(code.size() != c.codeLength)
                throw new IllegalStateException("internal error: code length " + code.size() + " != " + c.codeLength);

            ByteOut attrs = new ByteOut();
            if(!c.frames.isEmpty())
            {
                ByteOut table = new ByteOut();
                table.u2(c.frames.size());
                int prev = -1;
                for(FrameEntry fe : c.frames)
                {
                    int delta = fe.offset - (prev + 1);
                    prev = fe.offset;
                    table.u1(255); // full_frame
                    table.u2(delta);
                    table.u2(fe.numLocals);
                    for(int i = 0; i < fe.numLocals * 2; i += 2)
                    {
                        table.u1(fe.encoded[i]);
                        if(fe.encoded[i] == 7 || fe.encoded[i] == 8)
                            table.u2(fe.encoded[i + 1]);
                    }
                    table.u2(fe.numStack);
                    for(int i = fe.numLocals * 2; i < (fe.numLocals + fe.numStack) * 2; i += 2)
                    {
                        table.u1(fe.encoded[i]);
                        if(fe.encoded[i] == 7 || fe.encoded[i] == 8)
                            table.u2(fe.encoded[i + 1]);
                    }
                }
                attrs.u2(stackMapAttrName);
                attrs.u4(table.size());
                attrs.append(table);
            }

            out.u2(codeAttrName);
            out.u4(2 + 2 + 4 + code.size() + 2 + m.tryCatches.size() * 8 + 2 + attrs.size());
            out.u2(c.maxStack);
            out.u2(m.maxLocals);
            out.u4(code.size());
            out.append(code);
            out.u2(m.tryCatches.size());
            for(TryCatch tc : m.tryCatches)
            {
                out.u2(c.offsets[tc.start.index]);
                out.u2(tc.end.index >= c.offsets.length ? c.codeLength : c.offsets[tc.end.index]);
                out.u2(c.offsets[tc.handler.index]);
                out.u2(tc.type == null ? 0 : pool.addClass(tc.type));
            }
            out.u2(attrs.size() == 0 ? 0 : 1);
            out.append(attrs);
        }

        if(bsmData.length == 0)
            out.u2(0);
        else
        {
            out.u2(1);
            int length = 2;
            for(int[] data : bsmData)
                length += 2 + 2 + data[1] * 2;
            out.u2(bootstrapAttrName);
            out.u4(length);
            out.u2(bsmData.length);
            for(int[] data : bsmData)
            {
                out.u2(data[0]);
                out.u2(data[1]);
                for(int j = 0; j < data[1]; j++)
                    out.u2(data[2 + j]);
            }
        }
        return out.toByteArray();
    }

    private Compiled compile(MethodBuilder m)
    {
        Insns.assignIndices(m.insns);
        Compiled c = new Compiled();
        c.method = m;
        boolean isStatic = (m.access & Opcodes.ACC_STATIC) != 0;
        Analyzer.Result ar = verify
            ? Analyzer.analyze(
                m.insns, m.tryCatches, name, m.desc, isStatic, m.maxLocals, loader, "<init>".equals(m.name))
            : null;
        c.maxStack = ar == null ? rawMaxStack(m) : Math.max(ar.maxStack, 1);

        c.cpi = new int[m.insns.size()];
        for(int i = 0; i < m.insns.size(); i++)
            c.cpi[i] = resolve(m.insns.get(i));

        c.offsets = new int[m.insns.size()];
        int off = 0;
        for(int i = 0; i < m.insns.size(); i++)
        {
            c.offsets[i] = off;
            off += size(m.insns.get(i), off);
        }
        c.codeLength = off;

        // which labels need a stack map frame
        Set<Label> targets = new HashSet<Label>();
        Map<Label, String> handlerTypes = new HashMap<Label, String>();
        for(TryCatch tc : m.tryCatches)
        {
            targets.add(tc.handler);
            handlerTypes.put(tc.handler, tc.type);
        }
        if(ar == null)
            return c;
        for(Insn in : m.insns)
        {
            if(ar.frames[in.index] == null)
                continue;
            if(in.label != null)
                targets.add(in.label);
            if(in.labels != null)
                targets.addAll(Arrays.asList(in.labels));
        }

        Analyzer.Frame entryFrame = new Analyzer.Frame(Math.max(m.maxLocals, 1));
        int slot = 0;
        if(!isStatic)
            entryFrame.setLocal(slot++, "<init>".equals(m.name) ? Type.uninit(-1) : Type.ref(name));
        for(Type p : Type.params(m.desc))
        {
            entryFrame.setLocal(slot, p);
            if(p.size() == 2)
                entryFrame.setLocal(slot + 1, Type.TOP_TYPE);
            slot += p.size();
        }

        for(int i = 0; i < m.insns.size(); i++)
        {
            Insn in = m.insns.get(i);
            if(!(in instanceof Label) || !targets.contains(in))
                continue;
            Analyzer.Frame f = ar.frames[i];
            if(f == null)
            {
                // unreachable code: still emit a plausible frame so the table stays well formed
                f = entryFrame.copy();
                if(in instanceof Label && handlerTypes.containsKey(in))
                {
                    String handlerType = handlerTypes.get(in);
                    f.sp = 0;
                    f.push(handlerType == null ? Type.ref("java/lang/Throwable") : Type.ref(handlerType));
                }
            }
            FrameEntry fe = encodeFrame(c.offsets[i], f, c.offsets);
            // Two labels in a row share one offset and the verifier wants a single frame there.
            // The analyzer propagates through labels, so the later one has merged both.
            if(!c.frames.isEmpty() && c.frames.get(c.frames.size() - 1).offset == fe.offset)
                c.frames.set(c.frames.size() - 1, fe);
            else
                c.frames.add(fe);
        }
        return c;
    }

    private FrameEntry encodeFrame(int offset, Analyzer.Frame f, int[] offsets)
    {
        int localCount = f.locals.length;
        while(localCount > 0 && f.locals[localCount - 1].sort == Type.TOP)
            localCount--;
        FrameEntry fe = new FrameEntry();
        fe.offset = offset;
        fe.numLocals = localCount;
        fe.numStack = f.sp;
        fe.encoded = new int[(localCount + f.sp) * 2];
        for(int i = 0; i < localCount; i++)
            encodeType(fe.encoded, i * 2, f.locals[i], offsets);
        for(int i = 0; i < f.sp; i++)
            encodeType(fe.encoded, (localCount + i) * 2, f.stack[i], offsets);
        return fe;
    }

    private void encodeType(int[] out, int at, Type t, int[] offsets)
    {
        switch(t.sort)
        {
            case Type.TOP:
                out[at] = 0;
                out[at + 1] = 0;
                break;
            case Type.INT:
                out[at] = 1;
                out[at + 1] = 0;
                break;
            case Type.FLOAT:
                out[at] = 2;
                out[at + 1] = 0;
                break;
            case Type.DOUBLE:
                out[at] = 3;
                out[at + 1] = 0;
                break;
            case Type.LONG:
                out[at] = 4;
                out[at + 1] = 0;
                break;
            case Type.NULL:
                out[at] = 5;
                out[at + 1] = 0;
                break;
            case Type.REF:
                out[at] = 7;
                out[at + 1] = pool.addClass(t.name);
                break;
            case Type.UNINIT:
                out[at] = 8;
                // uninitializedThis is encoded with offset 0
                out[at + 1] = t.uninit < 0 ? 0 : offsets[t.uninit];
                break;
            default:
                throw new IllegalStateException("cannot encode verification type " + t);
        }
    }

    private int resolve(Insn in)
    {
        switch(in.opcode)
        {
            case Opcodes.LDC:
            case Opcodes.LDC_W:
            case Opcodes.LDC2_W:
                if(in.constant instanceof Consts.CDynamic)
                {
                    Consts.CDynamic d = (Consts.CDynamic) in.constant;
                    if(d.bsm == null)
                        throw new IllegalStateException("constant dynamic without a bootstrap method");
                    return pool.addDynamic(bootstrapIndex(d.bsm), d.name, d.desc);
                }
                return pool.addLdc(in.constant);
            case Opcodes.GETSTATIC:
            case Opcodes.PUTSTATIC:
            case Opcodes.GETFIELD:
            case Opcodes.PUTFIELD:
                return pool.addRef(Opcodes.CONSTANT_Fieldref, in.owner, in.name, in.desc);
            case Opcodes.INVOKEVIRTUAL:
            case Opcodes.INVOKESPECIAL:
            case Opcodes.INVOKESTATIC:
            case Opcodes.INVOKEINTERFACE:
                return pool.addRef(
                    in.itf || in.opcode == Opcodes.INVOKEINTERFACE
                        ? Opcodes.CONSTANT_InterfaceMethodref : Opcodes.CONSTANT_Methodref,
                    in.owner, in.name, in.desc);
            case Opcodes.INVOKEDYNAMIC:
                if(in.bsm == null)
                    throw new IllegalStateException("invokedynamic without a bootstrap method");
                return pool.addIndy(bootstrapIndex(in.bsm), in.name, in.desc);
            case Opcodes.NEW:
            case Opcodes.ANEWARRAY:
            case Opcodes.CHECKCAST:
            case Opcodes.INSTANCEOF:
            case Opcodes.MULTIANEWARRAY:
                return pool.addClass(in.owner);
            default:
                return 0;
        }
    }

    private int bootstrapArgIndex(Object arg)
    {
        if(arg instanceof Consts.CDynamic)
        {
            Consts.CDynamic d = (Consts.CDynamic) arg;
            if(d.bsm == null)
                throw new IllegalStateException("constant dynamic without a bootstrap method");
            return pool.addDynamic(bootstrapIndex(d.bsm), d.name, d.desc);
        }
        return pool.addBootstrapArg(arg);
    }

    /** A conservative {@code max_stack} for code that is written without verification. */
    private static int rawMaxStack(MethodBuilder m)
    {
        int max = 8;
        for(Insn in : m.insns)
        {
            boolean call = in.opcode == Opcodes.INVOKEVIRTUAL || in.opcode == Opcodes.INVOKESPECIAL
                || in.opcode == Opcodes.INVOKESTATIC || in.opcode == Opcodes.INVOKEINTERFACE
                || in.opcode == Opcodes.INVOKEDYNAMIC;
            int slots = 2;
            if(call && in.desc != null)
            {
                for(Type p : Type.params(in.desc))
                    slots += p.size();
                Type r = Type.ret(in.desc);
                if(r != null)
                    slots += r.size();
            }
            max = Math.max(max, slots + 4);
        }
        return max;
    }

    private int bootstrapIndex(Consts.CBootstrap bsm)
    {
        int i = bootstraps.indexOf(bsm);
        if(i < 0)
        {
            i = bootstraps.size();
            bootstraps.add(bsm);
        }
        return i;
    }

    // ------------------------------------------------------------------ sizes

    private static int pad(int offset)
    {
        return (4 - ((offset + 1) & 3)) & 3;
    }

    private static boolean isShortJump(int opcode)
    {
        return (opcode >= Opcodes.IFEQ && opcode <= Opcodes.IF_ACMPNE)
            || opcode == Opcodes.IFNULL || opcode == Opcodes.IFNONNULL;
    }

    private static int size(Insn in, int offset)
    {
        switch(in.opcode)
        {
            case Insn.LABEL:
                return 0;
            case Opcodes.BIPUSH:
                return 2;
            case Opcodes.SIPUSH:
            case Opcodes.LDC:
            case Opcodes.LDC_W:
            case Opcodes.LDC2_W:
                return 3;
            case Opcodes.IINC:
                return in.var <= 255 && in.incr >= -128 && in.incr <= 127 ? 3 : 6;
            case Opcodes.TABLESWITCH:
                return 1 + pad(offset) + 12 + 4 * (in.max - in.min + 1);
            case Opcodes.LOOKUPSWITCH:
                return 1 + pad(offset) + 8 + 8 * in.keys.length;
            case Opcodes.GETSTATIC:
            case Opcodes.PUTSTATIC:
            case Opcodes.GETFIELD:
            case Opcodes.PUTFIELD:
            case Opcodes.INVOKEVIRTUAL:
            case Opcodes.INVOKESPECIAL:
            case Opcodes.INVOKESTATIC:
            case Opcodes.NEW:
            case Opcodes.ANEWARRAY:
            case Opcodes.CHECKCAST:
            case Opcodes.INSTANCEOF:
                return 3;
            case Opcodes.INVOKEINTERFACE:
            case Opcodes.INVOKEDYNAMIC:
                return 5;
            case Opcodes.NEWARRAY:
                return 2;
            case Opcodes.MULTIANEWARRAY:
                return 4;
            case Opcodes.GOTO:
            case Opcodes.GOTO_W:
                return 5;
            case Opcodes.JSR:
            case Opcodes.JSR_W:
                return 5;
            default:
                if(Opcodes.isVarOpcode(in.opcode))
                    return in.var <= 255 ? 2 : 4;
                if(isShortJump(in.opcode))
                    return 3;
                return 1;
        }
    }

    // ------------------------------------------------------------------ code emission

    private void writeInsn(ByteOut out, Insn in, int offset, int cpIndex, int[] offsets)
    {
        switch(in.opcode)
        {
            case Insn.LABEL:
                return;
            case Opcodes.BIPUSH:
                out.u1(Opcodes.BIPUSH);
                out.u1(((Integer) in.constant).intValue());
                return;
            case Opcodes.SIPUSH:
                out.u1(Opcodes.SIPUSH);
                out.u2(((Integer) in.constant).intValue());
                return;
            case Opcodes.LDC:
            case Opcodes.LDC_W:
                out.u1(Opcodes.LDC_W);
                out.u2(cpIndex);
                return;
            case Opcodes.LDC2_W:
                out.u1(Opcodes.LDC2_W);
                out.u2(cpIndex);
                return;
            case Opcodes.IINC:
                if(in.var <= 255 && in.incr >= -128 && in.incr <= 127)
                {
                    out.u1(Opcodes.IINC);
                    out.u1(in.var);
                    out.u1(in.incr);
                }
                else
                {
                    out.u1(Opcodes.WIDE);
                    out.u1(Opcodes.IINC);
                    out.u2(in.var);
                    out.u2(in.incr);
                }
                return;
            case Opcodes.GOTO:
            case Opcodes.GOTO_W:
                out.u1(Opcodes.GOTO_W);
                out.u4(offsets[in.label.index] - offset);
                return;
            case Opcodes.JSR:
            case Opcodes.JSR_W:
                out.u1(Opcodes.JSR_W);
                out.u4(offsets[in.label.index] - offset);
                return;
            case Opcodes.TABLESWITCH:
            {
                out.u1(Opcodes.TABLESWITCH);
                for(int i = 0; i < pad(offset); i++)
                    out.u1(0);
                out.u4(offsets[in.label.index] - offset);
                out.u4(in.min);
                out.u4(in.max);
                for(Label l : in.labels)
                    out.u4(offsets[l.index] - offset);
                return;
            }
            case Opcodes.LOOKUPSWITCH:
            {
                out.u1(Opcodes.LOOKUPSWITCH);
                for(int i = 0; i < pad(offset); i++)
                    out.u1(0);
                out.u4(offsets[in.label.index] - offset);
                out.u4(in.keys.length);
                for(int i = 0; i < in.keys.length; i++)
                {
                    out.u4(in.keys[i]);
                    out.u4(offsets[in.labels[i].index] - offset);
                }
                return;
            }
            case Opcodes.GETSTATIC:
            case Opcodes.PUTSTATIC:
            case Opcodes.GETFIELD:
            case Opcodes.PUTFIELD:
            case Opcodes.INVOKEVIRTUAL:
            case Opcodes.INVOKESPECIAL:
            case Opcodes.INVOKESTATIC:
            case Opcodes.NEW:
            case Opcodes.ANEWARRAY:
            case Opcodes.CHECKCAST:
            case Opcodes.INSTANCEOF:
                out.u1(in.opcode);
                out.u2(cpIndex);
                return;
            case Opcodes.INVOKEINTERFACE:
            {
                out.u1(Opcodes.INVOKEINTERFACE);
                out.u2(cpIndex);
                int slots = 1;
                for(Type p : Type.params(in.desc))
                    slots += p.size();
                out.u1(slots);
                out.u1(0);
                return;
            }
            case Opcodes.INVOKEDYNAMIC:
                out.u1(Opcodes.INVOKEDYNAMIC);
                out.u2(cpIndex);
                out.u1(0);
                out.u1(0);
                return;
            case Opcodes.NEWARRAY:
                out.u1(Opcodes.NEWARRAY);
                out.u1(in.atype);
                return;
            case Opcodes.MULTIANEWARRAY:
                out.u1(Opcodes.MULTIANEWARRAY);
                out.u2(cpIndex);
                out.u1(in.dims);
                return;
            default:
                if(Opcodes.isVarOpcode(in.opcode))
                {
                    if(in.var <= 255)
                    {
                        out.u1(in.opcode);
                        out.u1(in.var);
                    }
                    else
                    {
                        out.u1(Opcodes.WIDE);
                        out.u1(in.opcode);
                        out.u2(in.var);
                    }
                    return;
                }
                if(isShortJump(in.opcode))
                {
                    int rel = offsets[in.label.index] - offset;
                    if(rel < Short.MIN_VALUE || rel > Short.MAX_VALUE)
                        throw new IllegalStateException("conditional jump out of range: " + rel);
                    out.u1(in.opcode);
                    out.u2(rel);
                    return;
                }
                out.u1(in.opcode);
        }
    }

    // ------------------------------------------------------------------ constant pool

    private static final class Pool
    {
        static final class Entry
        {
            int tag;
            String s;
            Object v;
            int a, b;

            Entry(int tag, String s, Object v, int a, int b)
            {
                this.tag = tag;
                this.s = s;
                this.v = v;
                this.a = a;
                this.b = b;
            }
        }

        private final List<Entry> entries = new ArrayList<Entry>();
        private int count = 1;
        private final Map<String, Integer> utf8 = new HashMap<String, Integer>();
        private final Map<String, Integer> classes = new HashMap<String, Integer>();
        private final Map<String, Integer> strings = new HashMap<String, Integer>();
        private final Map<String, Integer> nats = new HashMap<String, Integer>();
        private final Map<String, Integer> refs = new HashMap<String, Integer>();
        private final Map<Object, Integer> numbers = new HashMap<Object, Integer>();
        private final Map<String, Integer> handles = new HashMap<String, Integer>();
        private final Map<String, Integer> methodTypes = new HashMap<String, Integer>();
        private final Map<String, Integer> dynamics = new HashMap<String, Integer>();
        private final Map<String, Integer> conds = new HashMap<String, Integer>();

        int count()
        {
            return count;
        }

        List<Entry> entries()
        {
            return entries;
        }

        private int add(Entry e, int slots)
        {
            entries.add(e);
            if(slots == 2)
                entries.add(null);
            int idx = count;
            count += slots;
            return idx;
        }

        int addUtf8(String s)
        {
            Integer i = utf8.get(s);
            if(i != null)
                return i.intValue();
            int idx = add(new Entry(Opcodes.CONSTANT_Utf8, s, null, 0, 0), 1);
            utf8.put(s, Integer.valueOf(idx));
            return idx;
        }

        int addClass(String internalName)
        {
            Integer i = classes.get(internalName);
            if(i != null)
                return i.intValue();
            int idx = add(new Entry(Opcodes.CONSTANT_Class, null, null, addUtf8(internalName), 0), 1);
            classes.put(internalName, Integer.valueOf(idx));
            return idx;
        }

        int addString(String s)
        {
            Integer i = strings.get(s);
            if(i != null)
                return i.intValue();
            int idx = add(new Entry(Opcodes.CONSTANT_String, null, null, addUtf8(s), 0), 1);
            strings.put(s, Integer.valueOf(idx));
            return idx;
        }

        int addNameAndType(String name, String desc)
        {
            String key = name + "|" + desc;
            Integer i = nats.get(key);
            if(i != null)
                return i.intValue();
            int idx = add(new Entry(Opcodes.CONSTANT_NameAndType, null, null, addUtf8(name), addUtf8(desc)), 1);
            nats.put(key, Integer.valueOf(idx));
            return idx;
        }

        int addRef(int tag, String owner, String name, String desc)
        {
            String key = tag + "|" + owner + "|" + name + "|" + desc;
            Integer i = refs.get(key);
            if(i != null)
                return i.intValue();
            int idx = add(new Entry(tag, null, null, addClass(owner), addNameAndType(name, desc)), 1);
            refs.put(key, Integer.valueOf(idx));
            return idx;
        }

        private int addNumber(int tag, Object v, int slots)
        {
            String key = tag + "|" + v;
            Integer i = numbers.get(key);
            if(i != null)
                return i.intValue();
            int idx = add(new Entry(tag, null, v, 0, 0), slots);
            numbers.put(key, Integer.valueOf(idx));
            return idx;
        }

        int addHandle(Consts.CHandle h)
        {
            String key = h.kind + "|" + h.ref.owner + "|" + h.ref.name + "|" + h.ref.desc + "|" + h.ref.itf;
            Integer i = handles.get(key);
            if(i != null)
                return i.intValue();
            boolean field = h.kind == Opcodes.H_GETFIELD || h.kind == Opcodes.H_PUTFIELD
                || h.kind == Opcodes.H_GETSTATIC || h.kind == Opcodes.H_PUTSTATIC;
            int refTag = field ? Opcodes.CONSTANT_Fieldref
                : (h.ref.itf ? Opcodes.CONSTANT_InterfaceMethodref : Opcodes.CONSTANT_Methodref);
            int refIdx = addRef(refTag, h.ref.owner, h.ref.name, h.ref.desc);
            int idx = add(new Entry(Opcodes.CONSTANT_MethodHandle, null, null, h.kind, refIdx), 1);
            handles.put(key, Integer.valueOf(idx));
            return idx;
        }

        int addMethodType(String desc)
        {
            Integer i = methodTypes.get(desc);
            if(i != null)
                return i.intValue();
            int idx = add(new Entry(Opcodes.CONSTANT_MethodType, null, null, addUtf8(desc), 0), 1);
            methodTypes.put(desc, Integer.valueOf(idx));
            return idx;
        }

        int addIndy(int bsmIndex, String name, String desc)
        {
            String key = bsmIndex + "|" + name + "|" + desc;
            Integer i = dynamics.get(key);
            if(i != null)
                return i.intValue();
            int idx = add(new Entry(Opcodes.CONSTANT_InvokeDynamic, null, null, bsmIndex, addNameAndType(name, desc)), 1);
            dynamics.put(key, Integer.valueOf(idx));
            return idx;
        }

        int addDynamic(int bsmIndex, String name, String desc)
        {
            String key = bsmIndex + "|" + name + "|" + desc;
            Integer i = conds.get(key);
            if(i != null)
                return i.intValue();
            int idx = add(new Entry(Opcodes.CONSTANT_Dynamic, null, null, bsmIndex, addNameAndType(name, desc)), 1);
            conds.put(key, Integer.valueOf(idx));
            return idx;
        }

        int addLdc(Object c)
        {
            if(c instanceof Integer)
                return addNumber(Opcodes.CONSTANT_Integer, c, 1);
            if(c instanceof Float)
                return addNumber(Opcodes.CONSTANT_Float, c, 1);
            if(c instanceof Long)
                return addNumber(Opcodes.CONSTANT_Long, c, 2);
            if(c instanceof Double)
                return addNumber(Opcodes.CONSTANT_Double, c, 2);
            if(c instanceof String)
                return addString((String) c);
            if(c instanceof Consts.CClass)
                return addClass(((Consts.CClass) c).name);
            if(c instanceof Consts.CMethodType)
                return addMethodType(((Consts.CMethodType) c).desc);
            if(c instanceof Consts.CHandle)
                return addHandle((Consts.CHandle) c);
            if(c instanceof Consts.CDynamic)
                throw new IllegalStateException("a constant dynamic needs its bootstrap method index");
            throw new IllegalArgumentException("unsupported constant " + c);
        }

        int addBootstrapArg(Object c)
        {
            return addLdc(c);
        }

        void write(ByteOut out, Entry e)
        {
            out.u1(e.tag);
            switch(e.tag)
            {
                case Opcodes.CONSTANT_Utf8:
                {
                    byte[] bytes = modifiedUtf8(e.s);
                    out.u2(bytes.length);
                    out.bytes(bytes);
                    return;
                }
                case Opcodes.CONSTANT_Integer:
                    out.u4(((Integer) e.v).intValue());
                    return;
                case Opcodes.CONSTANT_Float:
                    out.u4(Float.floatToRawIntBits(((Float) e.v).floatValue()));
                    return;
                case Opcodes.CONSTANT_Long:
                {
                    long l = ((Long) e.v).longValue();
                    out.u4((int) (l >>> 32));
                    out.u4((int) l);
                    return;
                }
                case Opcodes.CONSTANT_Double:
                {
                    long l = Double.doubleToRawLongBits(((Double) e.v).doubleValue());
                    out.u4((int) (l >>> 32));
                    out.u4((int) l);
                    return;
                }
                case Opcodes.CONSTANT_Class:
                case Opcodes.CONSTANT_String:
                case Opcodes.CONSTANT_MethodType:
                    out.u2(e.a);
                    return;
                case Opcodes.CONSTANT_Fieldref:
                case Opcodes.CONSTANT_Methodref:
                case Opcodes.CONSTANT_InterfaceMethodref:
                case Opcodes.CONSTANT_NameAndType:
                case Opcodes.CONSTANT_InvokeDynamic:
                case Opcodes.CONSTANT_Dynamic:
                    out.u2(e.a);
                    out.u2(e.b);
                    return;
                case Opcodes.CONSTANT_MethodHandle:
                    out.u1(e.a);
                    out.u2(e.b);
                    return;
                default:
                    throw new IllegalStateException("cannot write constant pool tag " + e.tag);
            }
        }

        private static byte[] modifiedUtf8(String s)
        {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(s.length() * 3);
            for(int i = 0; i < s.length(); i++)
            {
                char c = s.charAt(i);
                if(c >= 1 && c <= 0x7F)
                    o.write(c);
                else if(c <= 0x7FF)
                {
                    o.write(0xC0 | (c >> 6));
                    o.write(0x80 | (c & 0x3F));
                }
                else
                {
                    o.write(0xE0 | (c >> 12));
                    o.write(0x80 | ((c >> 6) & 0x3F));
                    o.write(0x80 | (c & 0x3F));
                }
            }
            return o.toByteArray();
        }
    }
}
