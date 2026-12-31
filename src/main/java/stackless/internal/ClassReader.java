package stackless.internal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A minimal class file parser: it decodes the constant pool and the bytecode of methods
 * into the {@link Insn} IR. Only what the coroutine transformer needs is kept - fields and
 * all other attributes are skipped.
 */
public final class ClassReader
{
    /** One parsed method. */
    public static final class MethodInfo
    {
        public int access;
        public String name, desc;
        public int maxStack, maxLocals;
        public final List<Insn> insns = new ArrayList<Insn>();
        public final List<TryCatch> tryCatches = new ArrayList<TryCatch>();
    }

    private final byte[] b;
    private final int[] tags;
    private final int[] offs;
    private final Object[] cache;
    private final int cpCount;

    public int majorVersion;
    public int minorVersion;
    public int access;
    public String name;
    public String superName;
    public String[] interfaces = new String[0];
    public Consts.CBootstrap[] bootstrapMethods = new Consts.CBootstrap[0];

    private final List<MethodInfo> methods = new ArrayList<MethodInfo>();

    private ClassReader(byte[] b)
    {
        this.b = b;
        int p = 4; // magic
        this.minorVersion = u2(p);
        this.majorVersion = u2(p + 2);
        p += 4;
        this.cpCount = u2(p);
        p += 2;
        this.tags = new int[cpCount];
        this.offs = new int[cpCount];
        this.cache = new Object[cpCount];
        for(int i = 1; i < cpCount; i++)
        {
            int tag = u1(p);
            tags[i] = tag;
            offs[i] = p;
            p++;
            switch(tag)
            {
                case Opcodes.CONSTANT_Utf8:
                    p += 2 + u2(p);
                    break;
                case Opcodes.CONSTANT_Integer:
                case Opcodes.CONSTANT_Float:
                case Opcodes.CONSTANT_Fieldref:
                case Opcodes.CONSTANT_Methodref:
                case Opcodes.CONSTANT_InterfaceMethodref:
                case Opcodes.CONSTANT_NameAndType:
                case Opcodes.CONSTANT_Dynamic:
                case Opcodes.CONSTANT_InvokeDynamic:
                    p += 4;
                    break;
                case Opcodes.CONSTANT_Long:
                case Opcodes.CONSTANT_Double:
                    p += 8;
                    i++; // long and double take two constant pool slots
                    break;
                case Opcodes.CONSTANT_Class:
                case Opcodes.CONSTANT_String:
                case Opcodes.CONSTANT_MethodType:
                case Opcodes.CONSTANT_Module:
                case Opcodes.CONSTANT_Package:
                    p += 2;
                    break;
                case Opcodes.CONSTANT_MethodHandle:
                    p += 3;
                    break;
                default:
                    throw new IllegalArgumentException("unknown constant pool tag " + tag + " at index " + i);
            }
        }
        this.access = u2(p);
        this.name = className(u2(p + 2));
        int superIdx = u2(p + 4);
        this.superName = superIdx == 0 ? null : className(superIdx);
        p += 6;
        int ifCount = u2(p);
        p += 2;
        this.interfaces = new String[ifCount];
        for(int i = 0; i < ifCount; i++)
        {
            this.interfaces[i] = className(u2(p));
            p += 2;
        }
        // fields: skipped
        int fieldCount = u2(p);
        p += 2;
        for(int i = 0; i < fieldCount; i++)
        {
            p += 6;
            int attrCount = u2(p);
            p += 2;
            for(int j = 0; j < attrCount; j++)
            {
                p += 2;
                int len = u4(p);
                p += 4 + len;
            }
        }
        // methods
        int methodCount = u2(p);
        p += 2;
        for(int i = 0; i < methodCount; i++)
        {
            MethodInfo m = new MethodInfo();
            m.access = u2(p);
            m.name = utf8(u2(p + 2));
            m.desc = utf8(u2(p + 4));
            p += 6;
            int attrCount = u2(p);
            p += 2;
            for(int j = 0; j < attrCount; j++)
            {
                String attrName = utf8(u2(p));
                int len = u4(p + 2);
                int attrStart = p + 6;
                if("Code".equals(attrName))
                    readCode(m, attrStart);
                p = attrStart + len;
            }
            this.methods.add(m);
        }
        // class attributes: only BootstrapMethods is interesting
        int attrCount = u2(p);
        p += 2;
        for(int j = 0; j < attrCount; j++)
        {
            String attrName = utf8(u2(p));
            int len = u4(p + 2);
            int attrStart = p + 6;
            if("BootstrapMethods".equals(attrName))
                readBootstrapMethods(attrStart);
            p = attrStart + len;
        }
        linkBootstrapMethods();
    }

    /**
     * The BootstrapMethods attribute is read after the code, so the bootstrap method of every
     * invokedynamic instruction is attached here.
     */
    private void linkBootstrapMethods()
    {
        java.util.Set<Consts.CBootstrap> seen = java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<Consts.CBootstrap, Boolean>());
        for(MethodInfo m : methods)
            for(Insn in : m.insns)
            {
                linkConstant(in.constant, seen);
                if(in.bsm == null && in.opcode == Opcodes.INVOKEDYNAMIC
                    && in.constant instanceof Consts.CDynamic)
                    in.bsm = ((Consts.CDynamic) in.constant).bsm;
                if(in.bsm != null)
                    linkBootstrap(in.bsm, seen);
            }
    }

    private void linkBootstrap(Consts.CBootstrap bsm, java.util.Set<Consts.CBootstrap> seen)
    {
        if(!seen.add(bsm))
            return;
        for(Object arg : bsm.args)
            linkConstant(arg, seen);
    }

    private void linkConstant(Object c, java.util.Set<Consts.CBootstrap> seen)
    {
        if(!(c instanceof Consts.CDynamic))
            return;
        Consts.CDynamic d = (Consts.CDynamic) c;
        if(d.bsm == null && d.bsmIndex >= 0 && d.bsmIndex < bootstrapMethods.length)
            d.bsm = bootstrapMethods[d.bsmIndex];
        if(d.bsm != null)
            linkBootstrap(d.bsm, seen);
    }

    public static ClassReader read(byte[] bytes)
    {
        if(bytes.length < 10
            || (bytes[0] & 0xFF) != 0xCA || (bytes[1] & 0xFF) != 0xFE
            || (bytes[2] & 0xFF) != 0xBA || (bytes[3] & 0xFF) != 0xBE)
            throw new IllegalArgumentException("not a class file");
        return new ClassReader(bytes);
    }

    public MethodInfo method(String name, String desc)
    {
        for(MethodInfo m : methods)
            if(m.name.equals(name) && m.desc.equals(desc))
                return m;
        return null;
    }

    // ---------------------------------------------------------------- raw reads

    private int u1(int p)
    {
        return b[p] & 0xFF;
    }

    private int u2(int p)
    {
        return ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
    }

    private int u4(int p)
    {
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }

    // ---------------------------------------------------------------- constant pool

    /** Decodes the constant pool entry at {@code index}. */
    public Object constant(int index)
    {
        checkIndex(index);
        Object c = cache[index];
        if(c != null)
            return c;
        int p = offs[index] + 1; // offs[index] points at the tag, the payload follows it
        switch(tags[index])
        {
            case Opcodes.CONSTANT_Utf8:
                return cache[index] = readUtf8(p);
            case Opcodes.CONSTANT_Integer:
                return cache[index] = Integer.valueOf(u4(p));
            case Opcodes.CONSTANT_Float:
                return cache[index] = Float.valueOf(Float.intBitsToFloat(u4(p)));
            case Opcodes.CONSTANT_Long:
                return cache[index] = Long.valueOf(((long) u4(p) << 32) | (u4(p + 4) & 0xFFFFFFFFL));
            case Opcodes.CONSTANT_Double:
                return cache[index] = Double.valueOf(Double.longBitsToDouble(((long) u4(p) << 32) | (u4(p + 4) & 0xFFFFFFFFL)));
            case Opcodes.CONSTANT_String:
                return cache[index] = utf8At(u2(p));
            case Opcodes.CONSTANT_Class:
                return cache[index] = new Consts.CClass(utf8At(u2(p)));
            case Opcodes.CONSTANT_MethodType:
                return cache[index] = new Consts.CMethodType(utf8At(u2(p)));
            case Opcodes.CONSTANT_Fieldref:
            case Opcodes.CONSTANT_Methodref:
            case Opcodes.CONSTANT_InterfaceMethodref:
            {
                int classIdx = u2(p), natIdx = u2(p + 2);
                String owner = utf8At(u2(offs[classIdx] + 1));
                int natOff = offs[natIdx] + 1;
                String mName = utf8At(u2(natOff));
                String mDesc = utf8At(u2(natOff + 2));
                return cache[index] = new Consts.CRef(owner, mName, mDesc, tags[index] == Opcodes.CONSTANT_InterfaceMethodref);
            }
            case Opcodes.CONSTANT_MethodHandle:
            {
                int kind = u1(p);
                int refIdx = u2(p + 1);
                Object ref = constant(refIdx);
                if(!(ref instanceof Consts.CRef))
                    throw new IllegalArgumentException("method handle does not point at a member reference");
                return cache[index] = new Consts.CHandle(kind, (Consts.CRef) ref);
            }
            case Opcodes.CONSTANT_InvokeDynamic:
            case Opcodes.CONSTANT_Dynamic:
            {
                int bsmIdx = u2(p);
                int natOff = offs[u2(p + 2)] + 1;
                return cache[index] = new Consts.CDynamic(bsmIdx, utf8At(u2(natOff)), utf8At(u2(natOff + 2)));
            }
            default:
                throw new IllegalArgumentException("unsupported constant pool tag " + tags[index]);
        }
    }

    private void checkIndex(int index)
    {
        if(index <= 0 || index >= cpCount)
            throw new IllegalArgumentException("bad constant pool index " + index);
    }

    private String utf8(int index)
    {
        checkIndex(index);
        if(tags[index] != Opcodes.CONSTANT_Utf8)
            throw new IllegalArgumentException("constant pool entry " + index + " is not a Utf8");
        return readUtf8(offs[index] + 1);
    }

    /** The value of the Utf8 entry at {@code index}. */
    private String utf8At(int index)
    {
        checkIndex(index);
        if(tags[index] != Opcodes.CONSTANT_Utf8)
            throw new IllegalArgumentException("constant pool entry " + index + " is not a Utf8");
        return readUtf8(offs[index] + 1);
    }

    private String className(int index)
    {
        Object c = constant(index);
        if(!(c instanceof Consts.CClass))
            throw new IllegalArgumentException("constant pool entry " + index + " is not a class");
        return ((Consts.CClass) c).name;
    }

    private String readUtf8(int p)
    {
        int len = u2(p);
        int start = p + 2;
        char[] buf = new char[len];
        int n = 0;
        int i = start, end = start + len;
        while(i < end)
        {
            int c = b[i++] & 0xFF;
            if(c < 0x80)
                buf[n++] = (char) c;
            else if((c & 0xE0) == 0xC0)
                buf[n++] = (char) (((c & 0x1F) << 6) | (b[i++] & 0x3F));
            else if((c & 0xF0) == 0xE0)
            {
                int c2 = b[i++] & 0x3F, c3 = b[i++] & 0x3F;
                buf[n++] = (char) (((c & 0x0F) << 12) | (c2 << 6) | c3);
            }
            else
                throw new IllegalArgumentException("bad modified utf8");
        }
        return new String(buf, 0, n);
    }

    // ---------------------------------------------------------------- code

    private void readCode(MethodInfo m, int p)
    {
        m.maxStack = u2(p);
        m.maxLocals = u2(p + 2);
        int codeLength = u4(p + 4);
        int codeStart = p + 8;
        int q = codeStart + codeLength;
        int excCount = u2(q);
        q += 2;
        int[] exc = new int[excCount * 4];
        for(int i = 0; i < excCount; i++)
        {
            exc[i * 4] = u2(q);
            exc[i * 4 + 1] = u2(q + 2);
            exc[i * 4 + 2] = u2(q + 4);
            exc[i * 4 + 3] = u2(q + 6);
            q += 8;
        }
        decode(m, codeStart, codeLength, exc);
    }

    private void decode(MethodInfo m, int codeStart, int codeLength, int[] exc)
    {
        List<Insn> raw = new ArrayList<Insn>();
        List<int[]> rawTargets = new ArrayList<int[]>();
        int p = codeStart, end = codeStart + codeLength;
        while(p < end)
        {
            int start = p;
            int op = u1(p++);
            Insn in = new Insn(op);
            in.offset = start - codeStart;
            int[] targets = null;
            switch(op)
            {
                case Opcodes.BIPUSH:
                    in.constant = Integer.valueOf((byte) u1(p++));
                    break;
                case Opcodes.SIPUSH:
                    in.constant = Integer.valueOf((short) u2(p));
                    p += 2;
                    break;
                case Opcodes.LDC:
                    in.constant = constant(u1(p++));
                    break;
                case Opcodes.LDC_W:
                case Opcodes.LDC2_W:
                    in.constant = constant(u2(p));
                    p += 2;
                    break;
                case Opcodes.ILOAD:
                case Opcodes.LLOAD:
                case Opcodes.FLOAD:
                case Opcodes.DLOAD:
                case Opcodes.ALOAD:
                case Opcodes.ISTORE:
                case Opcodes.LSTORE:
                case Opcodes.FSTORE:
                case Opcodes.DSTORE:
                case Opcodes.ASTORE:
                case Opcodes.RET:
                    in.var = u1(p++);
                    break;
                case Opcodes.IINC:
                    in.var = u1(p);
                    in.incr = (byte) u1(p + 1);
                    p += 2;
                    break;
                case Opcodes.IFEQ:
                case Opcodes.IFNE:
                case Opcodes.IFLT:
                case Opcodes.IFGE:
                case Opcodes.IFGT:
                case Opcodes.IFLE:
                case Opcodes.IF_ICMPEQ:
                case Opcodes.IF_ICMPNE:
                case Opcodes.IF_ICMPLT:
                case Opcodes.IF_ICMPGE:
                case Opcodes.IF_ICMPGT:
                case Opcodes.IF_ICMPLE:
                case Opcodes.IF_ACMPEQ:
                case Opcodes.IF_ACMPNE:
                case Opcodes.GOTO:
                case Opcodes.JSR:
                case Opcodes.IFNULL:
                case Opcodes.IFNONNULL:
                    targets = new int[]{start - codeStart + (short) u2(p)};
                    p += 2;
                    break;
                case Opcodes.GOTO_W:
                case Opcodes.JSR_W:
                    targets = new int[]{start - codeStart + u4(p)};
                    p += 4;
                    break;
                case Opcodes.TABLESWITCH:
                {
                    p += (4 - ((start - codeStart + 1) & 3)) & 3;
                    int dflt = start - codeStart + u4(p);
                    int low = u4(p + 4);
                    int high = u4(p + 8);
                    p += 12;
                    int count = high - low + 1;
                    targets = new int[count + 1];
                    targets[0] = dflt;
                    for(int i = 0; i < count; i++)
                    {
                        targets[i + 1] = start - codeStart + u4(p);
                        p += 4;
                    }
                    in.min = low;
                    in.max = high;
                    break;
                }
                case Opcodes.LOOKUPSWITCH:
                {
                    p += (4 - ((start - codeStart + 1) & 3)) & 3;
                    int dflt = start - codeStart + u4(p);
                    int count = u4(p + 4);
                    p += 8;
                    targets = new int[count + 1];
                    targets[0] = dflt;
                    in.keys = new int[count];
                    for(int i = 0; i < count; i++)
                    {
                        in.keys[i] = u4(p);
                        targets[i + 1] = start - codeStart + u4(p + 4);
                        p += 8;
                    }
                    break;
                }
                case Opcodes.GETSTATIC:
                case Opcodes.PUTSTATIC:
                case Opcodes.GETFIELD:
                case Opcodes.PUTFIELD:
                {
                    Consts.CRef ref = (Consts.CRef) constant(u2(p));
                    p += 2;
                    in.owner = ref.owner;
                    in.name = ref.name;
                    in.desc = ref.desc;
                    break;
                }
                case Opcodes.INVOKEVIRTUAL:
                case Opcodes.INVOKESPECIAL:
                case Opcodes.INVOKESTATIC:
                case Opcodes.INVOKEINTERFACE:
                {
                    Consts.CRef ref = (Consts.CRef) constant(u2(p));
                    p += 2;
                    in.owner = ref.owner;
                    in.name = ref.name;
                    in.desc = ref.desc;
                    in.itf = ref.itf;
                    if(op == Opcodes.INVOKEINTERFACE)
                        p += 2; // count, zero
                    break;
                }
                case Opcodes.INVOKEDYNAMIC:
                {
                    Consts.CDynamic dyn = (Consts.CDynamic) constant(u2(p));
                    p += 4; // index, zero, zero
                    in.name = dyn.name;
                    in.desc = dyn.desc;
                    in.constant = dyn; // keeps the bootstrap index until the attribute is read
                    in.bsm = bootstrapMethods.length > dyn.bsmIndex ? bootstrapMethods[dyn.bsmIndex] : null;
                    break;
                }
                case Opcodes.NEW:
                case Opcodes.ANEWARRAY:
                case Opcodes.CHECKCAST:
                case Opcodes.INSTANCEOF:
                    in.owner = className(u2(p));
                    p += 2;
                    break;
                case Opcodes.MULTIANEWARRAY:
                    in.desc = className(u2(p));
                    in.owner = in.desc;
                    in.dims = u1(p + 2);
                    p += 3;
                    break;
                case Opcodes.NEWARRAY:
                    in.atype = u1(p++);
                    break;
                case Opcodes.WIDE:
                {
                    int op2 = u1(p++);
                    if(op2 == Opcodes.IINC)
                    {
                        in.opcode = Opcodes.IINC;
                        in.var = u2(p);
                        in.incr = (short) u2(p + 2);
                        p += 4;
                    }
                    else
                    {
                        in.opcode = op2;
                        in.var = u2(p);
                        p += 2;
                    }
                    break;
                }
                default:
                    if(op >= Opcodes.ILOAD_0 && op <= Opcodes.ALOAD_3)
                    {
                        in.opcode = Opcodes.ILOAD + (op - Opcodes.ILOAD_0) / 4;
                        in.var = (op - Opcodes.ILOAD_0) % 4;
                    }
                    else if(op >= Opcodes.ISTORE_0 && op <= Opcodes.ASTORE_3)
                    {
                        in.opcode = Opcodes.ISTORE + (op - Opcodes.ISTORE_0) / 4;
                        in.var = (op - Opcodes.ISTORE_0) % 4;
                    }
                    else if(!isNoOperand(op))
                        throw new IllegalArgumentException("unsupported opcode " + op + " in " + m.name + m.desc);
                    break;
            }
            raw.add(in);
            rawTargets.add(targets);
        }

        // create a label for every branch target, exception range boundary and handler
        Map<Integer, Label> labels = new HashMap<Integer, Label>();
        for(int[] t : rawTargets)
            if(t != null)
                for(int off : t)
                    label(labels, off);
        for(int i = 0; i < exc.length; i += 4)
        {
            label(labels, exc[i]);
            label(labels, exc[i + 1]);
            label(labels, exc[i + 2]);
        }

        for(int i = 0; i < raw.size(); i++)
        {
            Insn in = raw.get(i);
            Label l = labels.get(Integer.valueOf(in.offset));
            if(l != null)
                m.insns.add(l);
            m.insns.add(in);
        }
        Label tail = labels.get(Integer.valueOf(codeLength));
        if(tail != null)
            m.insns.add(tail);

        for(int i = 0; i < raw.size(); i++)
        {
            int[] t = rawTargets.get(i);
            if(t == null)
                continue;
            Insn in = raw.get(i);
            if(in.opcode == Opcodes.TABLESWITCH || in.opcode == Opcodes.LOOKUPSWITCH)
            {
                in.label = labels.get(Integer.valueOf(t[0]));
                in.labels = new Label[t.length - 1];
                for(int j = 1; j < t.length; j++)
                    in.labels[j - 1] = labels.get(Integer.valueOf(t[j]));
            }
            else
                in.label = labels.get(Integer.valueOf(t[0]));
        }
        for(int i = 0; i < exc.length; i += 4)
        {
            Label s = labels.get(Integer.valueOf(exc[i]));
            Label e = labels.get(Integer.valueOf(exc[i + 1]));
            Label h = labels.get(Integer.valueOf(exc[i + 2]));
            if(s == null || e == null || h == null)
                throw new IllegalArgumentException("exception table entry does not start on an instruction boundary");
            m.tryCatches.add(new TryCatch(s, e, h, exc[i + 3] == 0 ? null : className(exc[i + 3])));
        }
        Insns.assignIndices(m.insns);
    }

    private static void label(Map<Integer, Label> labels, int offset)
    {
        Integer key = Integer.valueOf(offset);
        if(!labels.containsKey(key))
            labels.put(key, new Label());
    }

    private static boolean isNoOperand(int op)
    {
        return op == Opcodes.NOP || op == Opcodes.ACONST_NULL
            || (op >= Opcodes.ICONST_M1 && op <= Opcodes.DCONST_1)
            || (op >= Opcodes.IALOAD && op <= Opcodes.SALOAD)
            || (op >= Opcodes.IASTORE && op <= Opcodes.SASTORE)
            || (op >= Opcodes.POP && op <= Opcodes.SWAP)
            || (op >= Opcodes.IADD && op <= Opcodes.LXOR && op != Opcodes.IINC)
            || (op >= Opcodes.I2L && op <= Opcodes.DCMPG)
            || (op >= Opcodes.IRETURN && op <= Opcodes.RETURN)
            || op == Opcodes.ARRAYLENGTH || op == Opcodes.ATHROW
            || op == Opcodes.MONITORENTER || op == Opcodes.MONITOREXIT;
    }

    private void readBootstrapMethods(int p)
    {
        int count = u2(p);
        p += 2;
        Consts.CBootstrap[] out = new Consts.CBootstrap[count];
        for(int i = 0; i < count; i++)
        {
            Object h = constant(u2(p));
            int argCount = u2(p + 2);
            p += 4;
            Object[] args = new Object[argCount];
            for(int j = 0; j < argCount; j++)
            {
                args[j] = constant(u2(p));
                p += 2;
            }
            out[i] = new Consts.CBootstrap((Consts.CHandle) h, args);
        }
        this.bootstrapMethods = out;
    }
}
