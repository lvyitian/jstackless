package stackless.internal;

import java.util.Arrays;

/**
 * Decoded constant pool entries. The reader turns raw constant pool indices into these
 * immutable values so the transformer and the writer never have to look at raw indices.
 */
public final class Consts
{
    private Consts()
    {
    }

    /** A field, method or interface method reference. */
    public static final class CRef
    {
        public final String owner;
        public final String name;
        public final String desc;
        public final boolean itf;

        public CRef(String owner, String name, String desc, boolean itf)
        {
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.itf = itf;
        }

        @Override
        public boolean equals(Object o)
        {
            if(this == o)
                return true;
            if(!(o instanceof CRef))
                return false;
            CRef r = (CRef) o;
            return itf == r.itf && owner.equals(r.owner) && name.equals(r.name) && desc.equals(r.desc);
        }

        @Override
        public int hashCode()
        {
            return (owner.hashCode() * 31 + name.hashCode()) * 31 + desc.hashCode() + (itf ? 1 : 0);
        }

        @Override
        public String toString()
        {
            return owner + "." + name + desc;
        }
    }

    /** A CONSTANT_MethodHandle entry. */
    public static final class CHandle
    {
        public final int kind;
        public final CRef ref;

        public CHandle(int kind, CRef ref)
        {
            this.kind = kind;
            this.ref = ref;
        }

        /** True when the handle refers to a member of an instance rather than a static member. */
        public boolean isInstance()
        {
            return kind == Opcodes.H_GETFIELD || kind == Opcodes.H_PUTFIELD
                || kind == Opcodes.H_INVOKEVIRTUAL || kind == Opcodes.H_INVOKESPECIAL
                || kind == Opcodes.H_NEWINVOKESPECIAL || kind == Opcodes.H_INVOKEINTERFACE;
        }

        @Override
        public boolean equals(Object o)
        {
            return o instanceof CHandle && ((CHandle) o).kind == kind && ((CHandle) o).ref.equals(ref);
        }

        @Override
        public int hashCode()
        {
            return kind * 31 + ref.hashCode();
        }

        @Override
        public String toString()
        {
            return "handle[" + kind + "]" + ref;
        }
    }

    /** A CONSTANT_MethodType entry. */
    public static final class CMethodType
    {
        public final String desc;

        public CMethodType(String desc)
        {
            this.desc = desc;
        }

        @Override
        public boolean equals(Object o)
        {
            return o instanceof CMethodType && ((CMethodType) o).desc.equals(desc);
        }

        @Override
        public int hashCode()
        {
            return desc.hashCode();
        }

        @Override
        public String toString()
        {
            return "methodType" + desc;
        }
    }

    /** A CONSTANT_Class entry (internal name, or array descriptor). */
    public static final class CClass
    {
        public final String name;

        public CClass(String name)
        {
            this.name = name;
        }

        @Override
        public boolean equals(Object o)
        {
            return o instanceof CClass && ((CClass) o).name.equals(name);
        }

        @Override
        public int hashCode()
        {
            return name.hashCode();
        }

        @Override
        public String toString()
        {
            return name + ".class";
        }
    }

    /** A CONSTANT_InvokeDynamic / CONSTANT_Dynamic entry. */
    public static final class CDynamic
    {
        public final int bsmIndex;
        public final String name;
        public final String desc;
        /** Attached once the BootstrapMethods attribute has been read. */
        public CBootstrap bsm;

        public CDynamic(int bsmIndex, String name, String desc)
        {
            this.bsmIndex = bsmIndex;
            this.name = name;
            this.desc = desc;
        }

        public CDynamic(String name, String desc, CBootstrap bsm)
        {
            this.bsmIndex = -1;
            this.name = name;
            this.desc = desc;
            this.bsm = bsm;
        }

        @Override
        public String toString()
        {
            return "dynamic[" + bsmIndex + "]" + name + desc;
        }
    }

    /** One entry of the BootstrapMethods attribute. */
    public static final class CBootstrap
    {
        public final CHandle bsm;
        public final Object[] args;

        public CBootstrap(CHandle bsm, Object[] args)
        {
            this.bsm = bsm;
            this.args = args;
        }

        @Override
        public boolean equals(Object o)
        {
            if(!(o instanceof CBootstrap))
                return false;
            CBootstrap b = (CBootstrap) o;
            return bsm.equals(b.bsm) && Arrays.equals(args, b.args);
        }

        @Override
        public int hashCode()
        {
            return bsm.hashCode() * 31 + Arrays.hashCode(args);
        }

        @Override
        public String toString()
        {
            return bsm + " " + Arrays.toString(args);
        }
    }
}
