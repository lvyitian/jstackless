package stackless.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Small helpers shared by the reader, the transformer, the inliners and the writer. */
public final class Insns
{
    private Insns()
    {
    }

    /** Assigns {@link Insn#index} to every instruction and label of the list. */
    public static void assignIndices(List<Insn> insns)
    {
        for(int i = 0; i < insns.size(); i++)
            insns.get(i).index = i;
    }

    /** The position of {@code label} in {@code insns}, or -1. */
    public static int indexOf(List<Insn> insns, Label label)
    {
        for(int i = 0; i < insns.size(); i++)
            if(insns.get(i) == label)
                return i;
        return -1;
    }

    /** Every jump target of {@code in}: the default branch and the entries of a switch. */
    public static List<Label> targets(Insn in)
    {
        List<Label> out = new ArrayList<Label>(2);
        if(in.label != null)
            out.add(in.label);
        if(in.labels != null)
            for(Label l : in.labels)
                out.add(l);
        return out;
    }

    /** A deep enough copy of {@code in} to splice it into another instruction list. */
    public static Insn copy(Insn in)
    {
        Insn c = new Insn(in.opcode);
        c.index = in.index;
        c.offset = in.offset;
        c.var = in.var;
        c.incr = in.incr;
        c.label = in.label;
        c.labels = in.labels == null ? null : in.labels.clone();
        c.keys = in.keys == null ? null : in.keys.clone();
        c.min = in.min;
        c.max = in.max;
        c.constant = in.constant;
        c.owner = in.owner;
        c.name = in.name;
        c.desc = in.desc;
        c.itf = in.itf;
        c.dims = in.dims;
        c.atype = in.atype;
        c.bsm = in.bsm;
        return c;
    }

    /** Points the jump targets of {@code in} at their copies, when they have one. */
    public static void remap(Insn in, Map<Label, Label> labels)
    {
        if(in.label != null)
        {
            Label mapped = labels.get(in.label);
            if(mapped != null)
                in.label = mapped;
        }
        if(in.labels != null)
            for(int i = 0; i < in.labels.length; i++)
            {
                Label mapped = labels.get(in.labels[i]);
                if(mapped != null)
                    in.labels[i] = mapped;
            }
    }

    /** True for the six return opcodes. */
    public static boolean isReturn(int opcode)
    {
        switch(opcode)
        {
            case Opcodes.RETURN:
            case Opcodes.IRETURN:
            case Opcodes.LRETURN:
            case Opcodes.FRETURN:
            case Opcodes.DRETURN:
            case Opcodes.ARETURN:
                return true;
            default:
                return false;
        }
    }
}
