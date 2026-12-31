package stackless.internal;

import stackless.StacklessException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Inlines {@code super.template()} into the template that calls it.
 *
 * <p>A state machine can only suspend inside the body it was generated from. A call to
 * {@code super.template()} used to be emitted as a bridge that runs the superclass body as an
 * ordinary method, so the first {@code await} inside it failed with
 * {@code UnsupportedOperationException: await0 must be invoked by an async function}. This pass
 * copies the superclass body to the call site instead, so its awaits become suspension points of
 * the caller's machine.</p>
 *
 * <p>Two things have to be arranged around the copy:</p>
 * <ul>
 *   <li>The receiver of the call is stored into a fresh local, which becomes local 0 of the
 *       copied body; every other local of the body is shifted by the same amount, so nothing
 *       collides with the caller's locals.</li>
 *   <li>Everything the caller already had on the operand stack is stored into fresh locals too.
 *       An exception that the superclass body catches and recovers from clears the JVM operand
 *       stack, so the caller's values would not survive it; locals do. Each {@code return} of the
 *       body stores its result into a local and jumps to the instruction after the copy, which
 *       then reloads the caller's values and the result.</li>
 * </ul>
 *
 * <p>The body's own exception table entries are copied in front of the caller's, so an inner
 * handler still wins, and because the copy sits exactly where the call used to be, the caller's
 * try ranges cover it automatically. A call to {@code super.template()} inside the copied body is
 * inlined as well, so a whole chain of templates becomes one state machine.</p>
 */
public final class SuperTemplateInliner
{
    private SuperTemplateInliner()
    {
    }

    /**
     * Inlines every {@code super.template()} call of {@code m} in place.
     *
     * @param m         the {@code template()} method of {@code declaring}
     * @param declaring the class that declares {@code m}
     * @param loader    the loader that resolves the owners of the super calls
     * @return true when anything was inlined
     */
    public static boolean inline(ClassReader.MethodInfo m, Class<?> declaring, ClassLoader loader)
    {
        String ownerName = declaring.getName().replace('.', '/');
        boolean changed = false;
        for(int guard = 0; guard < 256; guard++)
        {
            Insns.assignIndices(m.insns);
            int site = firstSuperTemplate(m, declaring, loader);
            if(site < 0)
                return changed;
            inlineAt(m, site, ownerName, loader);
            changed = true;
        }
        throw new StacklessException(
            "template() calls super.template() in a way that could not be inlined");
    }

    /** The first {@code invokespecial} to a no-argument template() of a strict supertype. */
    private static int firstSuperTemplate(ClassReader.MethodInfo m, Class<?> declaring, ClassLoader loader)
    {
        String self = declaring.getName().replace('.', '/');
        for(int i = 0; i < m.insns.size(); i++)
        {
            Insn in = m.insns.get(i);
            if(in.opcode != Opcodes.INVOKESPECIAL || !"template".equals(in.name))
                continue;
            if(in.desc == null || in.desc.length() < 2 || in.desc.charAt(0) != '('
                || in.desc.charAt(1) != ')')
                continue;
            if(self.equals(in.owner))
                continue;
            Class<?> owner = load(in.owner, loader);
            if(owner == null)
                throw new StacklessException(
                    "cannot resolve " + in.owner + ", which template() calls with invokespecial");
            if(owner == declaring || !owner.isAssignableFrom(declaring))
                continue; // not a super call: the transformer bridges it as usual
            return i;
        }
        return -1;
    }

    private static void inlineAt(ClassReader.MethodInfo m, int site, String ownerName, ClassLoader loader)
    {
        Insn call = m.insns.get(site);
        Class<?> owner = load(call.owner, loader);
        ClassReader.MethodInfo body = body(owner, call.name, call.desc);
        SubroutineInliner.inline(body);
        check(body, owner);

        // what the caller keeps on the operand stack below the receiver
        Analyzer.Result ar = Analyzer.analyze(
            m.insns, m.tryCatches, ownerName, m.desc, false, m.maxLocals, loader);
        Analyzer.Frame f = ar.frames[site];
        if(f == null || f.sp < 1)
            throw new StacklessException(
                "the super.template() call in " + ownerName + ".template() has no receiver");
        int depth = f.sp - 1;
        for(int k = 0; k < depth; k++)
            if(f.stack[k].sort == Type.UNINIT)
                throw new StacklessException(
                    "template() keeps an uninitialized object on the operand stack across"
                        + " super.template() in " + ownerName + ", which cannot be hoisted");

        Type ret = Type.ret(call.desc);
        int shift = m.maxLocals;
        int[] slots = new int[depth];
        int next = shift + body.maxLocals;
        for(int k = 0; k < depth; k++)
        {
            slots[k] = next;
            next += f.stack[k].size();
        }
        int result = next;
        next += ret == null ? 0 : ret.size();
        m.maxLocals = next;

        List<Insn> out = new ArrayList<Insn>(m.insns.size() + body.insns.size() + depth + 2);
        for(int i = 0; i < site; i++)
            out.add(m.insns.get(i));
        // the receiver becomes local 0 of the copied body, the caller's values are parked
        out.add(Insn.var(Opcodes.ASTORE, shift));
        for(int k = depth - 1; k >= 0; k--)
            out.add(Insn.var(storeOpcode(f.stack[k]), slots[k]));

        // The whole map is built before anything is emitted: a jump forward to a label that has not
        // been visited yet would otherwise keep the body's own label, which is not in the caller's
        // instruction list and still carries a stale index.
        Map<Label, Label> map = new HashMap<Label, Label>();
        for(Insn b : body.insns)
            if(b instanceof Label)
                map.put((Label) b, new Label());
        Label cont = new Label();
        for(Insn b : body.insns)
        {
            if(b instanceof Label)
            {
                out.add(map.get((Label) b));
                continue;
            }
            if(Insns.isReturn(b.opcode))
            {
                if(ret != null)
                    out.add(Insn.var(storeOpcode(ret), result));
                out.add(Insn.jump(Opcodes.GOTO, cont));
                continue;
            }
            Insn copy = Insns.copy(b);
            if(Opcodes.isVarOpcode(copy.opcode) || copy.opcode == Opcodes.RET)
                copy.var += shift;
            Insns.remap(copy, map);
            out.add(copy);
        }
        out.add(cont);
        for(int k = 0; k < depth; k++)
            out.add(Insn.var(loadOpcode(f.stack[k]), slots[k]));
        if(ret != null)
            out.add(Insn.var(loadOpcode(ret), result));
        for(int i = site + 1; i < m.insns.size(); i++)
            out.add(m.insns.get(i));

        // the body's handlers are the inner ones, so they come first
        List<TryCatch> catches = new ArrayList<TryCatch>(body.tryCatches.size() + m.tryCatches.size());
        for(TryCatch tc : body.tryCatches)
        {
            Label start = map.get(tc.start);
            Label end = map.get(tc.end);
            Label handler = map.get(tc.handler);
            if(start == null || end == null || handler == null)
                throw new StacklessException(
                    "super.template() in " + owner.getName()
                        + " has an exception table entry that points outside its own body,"
                        + " which cannot be inlined");
            catches.add(new TryCatch(start, end, handler, tc.type));
        }
        catches.addAll(m.tryCatches);

        m.insns.clear();
        m.insns.addAll(out);
        m.tryCatches.clear();
        m.tryCatches.addAll(catches);
        Insns.assignIndices(m.insns);
    }

    private static int storeOpcode(Type t)
    {
        switch(t.sort)
        {
            case Type.INT:
                return Opcodes.ISTORE;
            case Type.LONG:
                return Opcodes.LSTORE;
            case Type.FLOAT:
                return Opcodes.FSTORE;
            case Type.DOUBLE:
                return Opcodes.DSTORE;
            default:
                return Opcodes.ASTORE;
        }
    }

    private static int loadOpcode(Type t)
    {
        switch(t.sort)
        {
            case Type.INT:
                return Opcodes.ILOAD;
            case Type.LONG:
                return Opcodes.LLOAD;
            case Type.FLOAT:
                return Opcodes.FLOAD;
            case Type.DOUBLE:
                return Opcodes.DLOAD;
            default:
                return Opcodes.ALOAD;
        }
    }

    private static ClassReader.MethodInfo body(Class<?> owner, String name, String desc)
    {
        ClassReader cr;
        try
        {
            cr = ClassReader.read(StacklessSupport.bytecode(owner));
        }
        catch(Throwable e)
        {
            throw new StacklessException(
                "cannot read the bytecode of " + owner.getName() + ", which super.template() needs", e);
        }
        ClassReader.MethodInfo body = cr.method(name, desc);
        if(body == null)
            throw new StacklessException(
                "cannot find " + name + desc + " in " + owner.getName() + ", which super.template() calls");
        return body;
    }

    private static void check(ClassReader.MethodInfo body, Class<?> owner)
    {
        if((body.access & Opcodes.ACC_ABSTRACT) != 0)
            throw new StacklessException(
                owner.getName() + ".template() is abstract, so super.template() has no body to inline");
        if((body.access & Opcodes.ACC_NATIVE) != 0)
            throw new StacklessException(
                owner.getName() + ".template() is native, so super.template() cannot be inlined");
        if((body.access & Opcodes.ACC_STATIC) != 0)
            throw new StacklessException(
                owner.getName() + ".template() is static, so super.template() cannot be inlined");
        if((body.access & Opcodes.ACC_SYNCHRONIZED) != 0)
            throw new StacklessException(
                owner.getName() + ".template() is synchronized, so super.template() cannot be inlined:"
                    + " the monitor would be lost");
    }

    private static Class<?> load(String internalName, ClassLoader loader)
    {
        try
        {
            return Class.forName(internalName.replace('/', '.'), false, loader);
        }
        catch(Throwable e)
        {
            return null;
        }
    }
}
