package stackless.internal;

/**
 * JVM opcode, constant pool tag, method handle kind and access flag constants.
 * Only the subset needed by the stackless coroutine transformer is named, but every
 * opcode value is covered so the reader and the analyzer never meet an unknown byte.
 */
public final class Opcodes
{
    private Opcodes()
    {
    }

    public static final int NOP = 0, ACONST_NULL = 1;
    public static final int ICONST_M1 = 2, ICONST_0 = 3, ICONST_1 = 4, ICONST_2 = 5, ICONST_3 = 6, ICONST_4 = 7, ICONST_5 = 8;
    public static final int LCONST_0 = 9, LCONST_1 = 10;
    public static final int FCONST_0 = 11, FCONST_1 = 12, FCONST_2 = 13;
    public static final int DCONST_0 = 14, DCONST_1 = 15;
    public static final int BIPUSH = 16, SIPUSH = 17, LDC = 18, LDC_W = 19, LDC2_W = 20;
    public static final int ILOAD = 21, LLOAD = 22, FLOAD = 23, DLOAD = 24, ALOAD = 25;
    public static final int ILOAD_0 = 26, ILOAD_1 = 27, ILOAD_2 = 28, ILOAD_3 = 29;
    public static final int LLOAD_0 = 30, LLOAD_1 = 31, LLOAD_2 = 32, LLOAD_3 = 33;
    public static final int FLOAD_0 = 34, FLOAD_1 = 35, FLOAD_2 = 36, FLOAD_3 = 37;
    public static final int DLOAD_0 = 38, DLOAD_1 = 39, DLOAD_2 = 40, DLOAD_3 = 41;
    public static final int ALOAD_0 = 42, ALOAD_1 = 43, ALOAD_2 = 44, ALOAD_3 = 45;
    public static final int IALOAD = 46, LALOAD = 47, FALOAD = 48, DALOAD = 49, AALOAD = 50, BALOAD = 51, CALOAD = 52, SALOAD = 53;
    public static final int ISTORE = 54, LSTORE = 55, FSTORE = 56, DSTORE = 57, ASTORE = 58;
    public static final int ISTORE_0 = 59, ISTORE_1 = 60, ISTORE_2 = 61, ISTORE_3 = 62;
    public static final int LSTORE_0 = 63, LSTORE_1 = 64, LSTORE_2 = 65, LSTORE_3 = 66;
    public static final int FSTORE_0 = 67, FSTORE_1 = 68, FSTORE_2 = 69, FSTORE_3 = 70;
    public static final int DSTORE_0 = 71, DSTORE_1 = 72, DSTORE_2 = 73, DSTORE_3 = 74;
    public static final int ASTORE_0 = 75, ASTORE_1 = 76, ASTORE_2 = 77, ASTORE_3 = 78;
    public static final int IASTORE = 79, LASTORE = 80, FASTORE = 81, DASTORE = 82, AASTORE = 83, BASTORE = 84, CASTORE = 85, SASTORE = 86;
    public static final int POP = 87, POP2 = 88, DUP = 89, DUP_X1 = 90, DUP_X2 = 91, DUP2 = 92, DUP2_X1 = 93, DUP2_X2 = 94, SWAP = 95;
    public static final int IADD = 96, LADD = 97, FADD = 98, DADD = 99;
    public static final int ISUB = 100, LSUB = 101, FSUB = 102, DSUB = 103;
    public static final int IMUL = 104, LMUL = 105, FMUL = 106, DMUL = 107;
    public static final int IDIV = 108, LDIV = 109, FDIV = 110, DDIV = 111;
    public static final int IREM = 112, LREM = 113, FREM = 114, DREM = 115;
    public static final int INEG = 116, LNEG = 117, FNEG = 118, DNEG = 119;
    public static final int ISHL = 120, LSHL = 121, ISHR = 122, LSHR = 123, IUSHR = 124, LUSHR = 125;
    public static final int IAND = 126, LAND = 127, IOR = 128, LOR = 129, IXOR = 130, LXOR = 131, IINC = 132;
    public static final int I2L = 133, I2F = 134, I2D = 135, L2I = 136, L2F = 137, L2D = 138;
    public static final int F2I = 139, F2L = 140, F2D = 141, D2I = 142, D2L = 143, D2F = 144;
    public static final int I2B = 145, I2C = 146, I2S = 147;
    public static final int LCMP = 148, FCMPL = 149, FCMPG = 150, DCMPL = 151, DCMPG = 152;
    public static final int IFEQ = 153, IFNE = 154, IFLT = 155, IFGE = 156, IFGT = 157, IFLE = 158;
    public static final int IF_ICMPEQ = 159, IF_ICMPNE = 160, IF_ICMPLT = 161, IF_ICMPGE = 162, IF_ICMPGT = 163, IF_ICMPLE = 164;
    public static final int IF_ACMPEQ = 165, IF_ACMPNE = 166;
    public static final int GOTO = 167, JSR = 168, RET = 169, TABLESWITCH = 170, LOOKUPSWITCH = 171;
    public static final int IRETURN = 172, LRETURN = 173, FRETURN = 174, DRETURN = 175, ARETURN = 176, RETURN = 177;
    public static final int GETSTATIC = 178, PUTSTATIC = 179, GETFIELD = 180, PUTFIELD = 181;
    public static final int INVOKEVIRTUAL = 182, INVOKESPECIAL = 183, INVOKESTATIC = 184, INVOKEINTERFACE = 185, INVOKEDYNAMIC = 186;
    public static final int NEW = 187, NEWARRAY = 188, ANEWARRAY = 189, ARRAYLENGTH = 190, ATHROW = 191;
    public static final int CHECKCAST = 192, INSTANCEOF = 193, MONITORENTER = 194, MONITOREXIT = 195;
    public static final int WIDE = 196, MULTIANEWARRAY = 197, IFNULL = 198, IFNONNULL = 199, GOTO_W = 200, JSR_W = 201;

    // constant pool tags
    public static final int CONSTANT_Utf8 = 1, CONSTANT_Integer = 3, CONSTANT_Float = 4, CONSTANT_Long = 5, CONSTANT_Double = 6;
    public static final int CONSTANT_Class = 7, CONSTANT_String = 8, CONSTANT_Fieldref = 9, CONSTANT_Methodref = 10;
    public static final int CONSTANT_InterfaceMethodref = 11, CONSTANT_NameAndType = 12, CONSTANT_MethodHandle = 15;
    public static final int CONSTANT_MethodType = 16, CONSTANT_Dynamic = 17, CONSTANT_InvokeDynamic = 18;
    public static final int CONSTANT_Module = 19, CONSTANT_Package = 20;

    // method handle reference kinds
    public static final int H_GETFIELD = 1, H_GETSTATIC = 2, H_PUTFIELD = 3, H_PUTSTATIC = 4;
    public static final int H_INVOKEVIRTUAL = 5, H_INVOKESTATIC = 6, H_INVOKESPECIAL = 7, H_NEWINVOKESPECIAL = 8, H_INVOKEINTERFACE = 9;

    // newarray element types
    public static final int T_BOOLEAN = 4, T_CHAR = 5, T_FLOAT = 6, T_DOUBLE = 7, T_BYTE = 8, T_SHORT = 9, T_INT = 10, T_LONG = 11;

    // access flags
    public static final int ACC_PUBLIC = 0x0001, ACC_PRIVATE = 0x0002, ACC_PROTECTED = 0x0004, ACC_STATIC = 0x0008;
    public static final int ACC_FINAL = 0x0010, ACC_SUPER = 0x0020, ACC_SYNCHRONIZED = 0x0020, ACC_VOLATILE = 0x0040;
    public static final int ACC_BRIDGE = 0x0040, ACC_VARARGS = 0x0080, ACC_NATIVE = 0x0100, ACC_INTERFACE = 0x0200;
    public static final int ACC_ABSTRACT = 0x0400, ACC_STRICT = 0x0800, ACC_SYNTHETIC = 0x1000, ACC_ANNOTATION = 0x2000;
    public static final int ACC_ENUM = 0x4000;

    /** True for the opcodes that address a local variable slot (including IINC and RET). */
    public static boolean isVarOpcode(int opcode)
    {
        return (opcode >= ILOAD && opcode <= ALOAD) || (opcode >= ISTORE && opcode <= ASTORE) || opcode == IINC || opcode == RET;
    }
}
