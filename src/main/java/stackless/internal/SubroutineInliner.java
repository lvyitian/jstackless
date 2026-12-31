package stackless.internal;

import stackless.StacklessException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns {@code jsr}/{@code ret} subroutines into inline code.
 *
 * <p>Only very old class files (version 49 and below, or 50 without a StackMapTable) still use
 * subroutines, and the JVM refuses them in anything newer, so a state machine cannot keep them.
 * The inliner copies the body of a subroutine to every one of its {@code jsr} sites, turns the
 * {@code ret} of each copy into a jump to the instruction after that site, and drops the return
 * address that used to be parked in a local variable. Exception table entries that lie entirely
 * inside the subroutine are copied along with it.
 *
 * <p>The subroutine with the smallest body is inlined first, so a subroutine nested inside
 * another one is already gone by the time the outer one is expanded.
 */
public final class SubroutineInliner
{
    private SubroutineInliner()
    {
    }

    /** Inlines every subroutine of {@code m} in place; returns true when anything changed. */
    public static boolean inline(ClassReader.MethodInfo m)
    {
        boolean changed = false;
        for(int guard = 0; guard < 4096; guard++)
        {
            Insns.assignIndices(m.insns);
            if(firstJsr(m.insns) < 0)
                return changed;

            Label entry = null;
            int[] best = null;
            for(Insn in : m.insns)
            {
                if(in.opcode != Opcodes.JSR && in.opcode != Opcodes.JSR_W)
                    continue;
                int[] range = bodyRange(m.insns, in.label);
                if(best == null || range[1] - range[0] < best[1] - best[0])
                {
                    entry = in.label;
                    best = range;
                }
            }
            inlineSubroutine(m, entry, best[0], best[1]);
            changed = true;
        }
        throw new StacklessException("template() contains jsr/ret that could not be inlined");
    }

    private static int firstJsr(List<Insn> insns)
    {
        for(int i = 0; i < insns.size(); i++)
        {
            int op = insns.get(i).opcode;
            if(op == Opcodes.JSR || op == Opcodes.JSR_W)
                return i;
        }
        return -1;
    }

    /** The instruction range of the subroutine that {@code entry} starts. */
    private static int[] bodyRange(List<Insn> insns, Label entry)
    {
        int start = indexOf(insns, entry);
        if(start < 0)
            throw new StacklessException("jsr jumps outside the method");
        int end = -1;
        for(int i = start; i < insns.size(); i++)
            if(insns.get(i).opcode == Opcodes.RET)
            {
                end = i;
                break;
            }
        if(end < 0)
            throw new StacklessException("jsr without a matching ret in template()");

        // a subroutine may jump forward over its own ret
        boolean grew = true;
        while(grew)
        {
            grew = false;
            for(int i = start; i <= end; i++)
                for(Label l : targets(insns.get(i)))
                {
                    int t = indexOf(insns, l);
                    if(t > end)
                    {
                        end = t;
                        grew = true;
                    }
                }
        }
        return new int[]{start, end};
    }

    private static void inlineSubroutine(ClassReader.MethodInfo m, Label entry, int start, int end)
    {
        List<Insn> insns = m.insns;

        int retVar = -1;
        for(int i = start; i <= end; i++)
        {
            Insn in = insns.get(i);
            if(in.opcode == Opcodes.RET)
            {
                if(retVar < 0)
                    retVar = in.var;
                else if(in.var != retVar)
                    throw new StacklessException(
                        "template() nests subroutines that share a return address slot, which cannot be inlined");
            }
            else if(in.opcode == Opcodes.JSR || in.opcode == Opcodes.JSR_W)
            {
                int t = indexOf(insns, in.label);
                if(t >= start && t <= end)
                    throw new StacklessException(
                        "template() uses a recursive subroutine, which cannot be inlined");
            }
        }

        // nothing may fall into the subroutine, and nothing but a jsr may jump into it
        int before = start - 1;
        while(before >= 0 && insns.get(before) instanceof Label)
            before--;
        if(before >= 0 && !endsControlFlow(insns.get(before)))
            throw new StacklessException(
                "template() uses a subroutine that can be entered by falling into it, which cannot be inlined");
        for(int i = 0; i < insns.size(); i++)
        {
            Insn in = insns.get(i);
            if(i >= start && i <= end)
                continue;
            boolean jsr = in.opcode == Opcodes.JSR || in.opcode == Opcodes.JSR_W;
            for(Label l : targets(in))
            {
                int t = indexOf(insns, l);
                if(t < start || t > end)
                    continue;
                if(jsr && l == entry)
                    continue;
                throw new StacklessException(
                    "template() jumps into a subroutine from outside, which cannot be inlined");
            }
        }

        // an exception table entry that straddles the boundary cannot be expressed afterwards
        for(TryCatch tc : m.tryCatches)
        {
            boolean s = inside(insns, tc.start, start, end);
            boolean e = inside(insns, tc.end, start, end);
            boolean h = inside(insns, tc.handler, start, end);
            if(s != e || s != h)
                throw new StacklessException(
                    "template() uses a subroutine that is partly covered by a try block, which cannot be inlined");
        }

        List<Insn> out = new ArrayList<Insn>(insns.size());
        List<Map<Label, Label>> sites = new ArrayList<Map<Label, Label>>();
        for(int i = 0; i < insns.size(); i++)
        {
            Insn in = insns.get(i);
            if(i >= start && i <= end)
                continue; // the original body is dropped: every call site now carries a copy
            if((in.opcode == Opcodes.JSR || in.opcode == Opcodes.JSR_W) && in.label == entry)
            {
                Label after = new Label();
                // the map is complete before the copy is emitted, so a jump forward inside the
                // subroutine reaches its own copy of the target
                Map<Label, Label> map = new HashMap<Label, Label>();
                for(int k = start; k <= end; k++)
                    if(insns.get(k) instanceof Label)
                        map.put((Label) insns.get(k), new Label());
                for(int k = start; k <= end; k++)
                {
                    Insn body = insns.get(k);
                    if(body instanceof Label)
                    {
                        out.add(map.get((Label) body));
                        continue;
                    }
                    if(body.opcode == Opcodes.ASTORE && body.var == retVar)
                        continue; // the return address that jsr used to push
                    if(body.opcode == Opcodes.ALOAD && body.var == retVar)
                        throw new StacklessException(
                            "template() uses a subroutine that reads its return address, which cannot be inlined");
                    Insn copy = copy(body);
                    if(copy.opcode == Opcodes.RET)
                        copy = Insn.jump(Opcodes.GOTO, after);
                    else
                        remap(copy, map);
                    out.add(copy);
                }
                out.add(after);
                sites.add(map);
                continue;
            }
            out.add(in);
        }

        List<TryCatch> catches = new ArrayList<TryCatch>();
        for(TryCatch tc : m.tryCatches)
        {
            if(inside(insns, tc.start, start, end))
            {
                for(Map<Label, Label> map : sites)
                    catches.add(new TryCatch(map.get(tc.start), map.get(tc.end), map.get(tc.handler), tc.type));
            }
            else
                catches.add(tc);
        }

        m.insns.clear();
        m.insns.addAll(out);
        m.tryCatches.clear();
        m.tryCatches.addAll(catches);
        Insns.assignIndices(m.insns);
    }

    private static boolean inside(List<Insn> insns, Label l, int start, int end)
    {
        int i = indexOf(insns, l);
        return i >= start && i <= end;
    }

    private static int indexOf(List<Insn> insns, Label label)
    {
        return Insns.indexOf(insns, label);
    }

    private static List<Label> targets(Insn in)
    {
        return Insns.targets(in);
    }

    private static boolean endsControlFlow(Insn in)
    {
        switch(in.opcode)
        {
            case Opcodes.GOTO:
            case Opcodes.GOTO_W:
            case Opcodes.RETURN:
            case Opcodes.IRETURN:
            case Opcodes.LRETURN:
            case Opcodes.FRETURN:
            case Opcodes.DRETURN:
            case Opcodes.ARETURN:
            case Opcodes.ATHROW:
            case Opcodes.RET:
            case Opcodes.TABLESWITCH:
            case Opcodes.LOOKUPSWITCH:
                return true;
            default:
                return false;
        }
    }

    private static void remap(Insn in, Map<Label, Label> labels)
    {
        Insns.remap(in, labels);
    }

    private static Insn copy(Insn in)
    {
        return Insns.copy(in);
    }
}
