package stackless.internal;

/**
 * One instruction of the internal instruction list. Instructions are decoded from the
 * user's {@code template()} method, rewritten by the transformer and re-encoded by
 * {@link ClassWriter}, so this is a deliberately mutable, single-class IR.
 */
public class Insn
{
    /** Pseudo opcode of a {@link Label}. */
    public static final int LABEL = -1;

    public int opcode;
    /** Position in the instruction list; assigned by {@link Insns#assignIndices}. */
    public int index;
    /** Bytecode offset in the source method; only used while decoding. */
    public int offset;

    /** Local variable slot for ILOAD..ASTORE / IINC / RET. */
    public int var;
    /** Increment of IINC. */
    public int incr;

    /** Jump target for IF*, GOTO, GOTO_W and the default branch of a switch. */
    public Label label;
    /** Branch targets of TABLESWITCH / LOOKUPSWITCH. */
    public Label[] labels;
    /** Match values of LOOKUPSWITCH. */
    public int[] keys;
    public int min, max;

    /** Operand of LDC / LDC_W / LDC2_W. */
    public Object constant;

    /** Owner / name / descriptor of a field or method reference. */
    public String owner, name, desc;
    /** True for CONSTANT_InterfaceMethodref. */
    public boolean itf;

    /** Dimensions of MULTIANEWARRAY. */
    public int dims;
    /** Element type of NEWARRAY. */
    public int atype;

    /** Bootstrap method of INVOKEDYNAMIC. */
    public Consts.CBootstrap bsm;

    public Insn()
    {
    }

    public Insn(int opcode)
    {
        this.opcode = opcode;
    }

    // ---------------------------------------------------------------- factories

    public static Insn op(int opcode)
    {
        return new Insn(opcode);
    }

    public static Insn var(int opcode, int var)
    {
        Insn in = new Insn(opcode);
        in.var = var;
        return in;
    }

    public static Insn iinc(int var, int incr)
    {
        Insn in = new Insn(Opcodes.IINC);
        in.var = var;
        in.incr = incr;
        return in;
    }

    public static Insn jump(int opcode, Label target)
    {
        Insn in = new Insn(opcode);
        in.label = target;
        return in;
    }

    public static Insn ldc(Object constant)
    {
        Insn in = new Insn(Opcodes.LDC);
        in.constant = constant;
        return in;
    }

    public static Insn field(int opcode, String owner, String name, String desc)
    {
        Insn in = new Insn(opcode);
        in.owner = owner;
        in.name = name;
        in.desc = desc;
        return in;
    }

    public static Insn method(int opcode, String owner, String name, String desc, boolean itf)
    {
        Insn in = new Insn(opcode);
        in.owner = owner;
        in.name = name;
        in.desc = desc;
        in.itf = itf;
        return in;
    }

    public static Insn indy(String name, String desc, Consts.CBootstrap bsm)
    {
        Insn in = new Insn(Opcodes.INVOKEDYNAMIC);
        in.name = name;
        in.desc = desc;
        in.bsm = bsm;
        return in;
    }

    public static Insn type(int opcode, String internalName)
    {
        Insn in = new Insn(opcode);
        in.owner = internalName;
        return in;
    }

    public static Insn multianewarray(String desc, int dims)
    {
        Insn in = new Insn(Opcodes.MULTIANEWARRAY);
        in.owner = internalNameOf(desc);
        in.desc = desc;
        in.dims = dims;
        return in;
    }

    public static Insn newarray(int atype)
    {
        Insn in = new Insn(Opcodes.NEWARRAY);
        in.atype = atype;
        return in;
    }

    public static Insn tableswitch(int min, int max, Label dflt, Label[] labels)
    {
        Insn in = new Insn(Opcodes.TABLESWITCH);
        in.min = min;
        in.max = max;
        in.label = dflt;
        in.labels = labels;
        return in;
    }

    public static Insn lookupswitch(int[] keys, Label dflt, Label[] labels)
    {
        Insn in = new Insn(Opcodes.LOOKUPSWITCH);
        in.keys = keys;
        in.label = dflt;
        in.labels = labels;
        return in;
    }

    private static String internalNameOf(String desc)
    {
        return Type.internalNameOf(desc);
    }

    @Override
    public String toString()
    {
        StringBuilder sb = new StringBuilder();
        sb.append(index).append(':').append(opcode);
        if(owner != null)
            sb.append(' ').append(owner).append('.').append(name).append(desc);
        if(constant != null)
            sb.append(' ').append(constant);
        if(var != 0 || opcode == Opcodes.IINC)
            sb.append(" var=").append(var);
        return sb.toString();
    }
}
