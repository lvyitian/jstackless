package stackless.internal;

/**
 * A verification type: the type lattice used both to infer local variable types in the
 * user's {@code template()} method and to compute the StackMapTable frames of the
 * generated state machine.
 */
public final class Type
{
    public static final int TOP = 0, INT = 1, FLOAT = 2, DOUBLE = 3, LONG = 4, NULL = 5, REF = 6, UNINIT = 7;

    public static final Type TOP_TYPE = new Type(TOP, null, -1);
    public static final Type INT_TYPE = new Type(INT, null, -1);
    public static final Type FLOAT_TYPE = new Type(FLOAT, null, -1);
    public static final Type DOUBLE_TYPE = new Type(DOUBLE, null, -1);
    public static final Type LONG_TYPE = new Type(LONG, null, -1);
    public static final Type NULL_TYPE = new Type(NULL, null, -1);

    public final int sort;
    /** Internal name or array descriptor, for {@link #REF}. */
    public final String name;
    /** Index of the {@code new} instruction that produced this value, for {@link #UNINIT}. */
    public final int uninit;

    private Type(int sort, String name, int uninit)
    {
        this.sort = sort;
        this.name = name;
        this.uninit = uninit;
    }

    public static Type ref(String internalName)
    {
        return new Type(REF, internalName, -1);
    }

    public static Type uninit(int insnIndex)
    {
        return new Type(UNINIT, null, insnIndex);
    }

    public int size()
    {
        return sort == LONG || sort == DOUBLE ? 2 : 1;
    }

    public boolean isReference()
    {
        return sort == REF || sort == NULL || sort == UNINIT;
    }

    @Override
    public boolean equals(Object o)
    {
        if(this == o)
            return true;
        if(!(o instanceof Type))
            return false;
        Type t = (Type) o;
        if(sort != t.sort)
            return false;
        if(sort == REF)
            return name.equals(t.name);
        if(sort == UNINIT)
            return uninit == t.uninit;
        return true;
    }

    @Override
    public int hashCode()
    {
        return sort * 31 + (name == null ? 0 : name.hashCode()) + uninit;
    }

    @Override
    public String toString()
    {
        switch(sort)
        {
            case TOP:
                return "top";
            case INT:
                return "int";
            case FLOAT:
                return "float";
            case DOUBLE:
                return "double";
            case LONG:
                return "long";
            case NULL:
                return "null";
            case UNINIT:
                return "uninit@" + uninit;
            default:
                return name;
        }
    }

    // ---------------------------------------------------------------- descriptors

    /**
     * Parses one type at {@code pos[0]} of {@code desc} and advances {@code pos[0]}.
     * Returns null for {@code void}.
     */
    public static Type parse(String desc, int[] pos)
    {
        char c = desc.charAt(pos[0]++);
        switch(c)
        {
            case 'Z':
            case 'B':
            case 'C':
            case 'S':
            case 'I':
                return INT_TYPE;
            case 'F':
                return FLOAT_TYPE;
            case 'J':
                return LONG_TYPE;
            case 'D':
                return DOUBLE_TYPE;
            case 'V':
                return null;
            case 'L':
            {
                int end = desc.indexOf(';', pos[0]);
                String n = desc.substring(pos[0], end);
                pos[0] = end + 1;
                return ref(n);
            }
            case '[':
            {
                int start = pos[0] - 1;
                parse(desc, pos);
                return ref(desc.substring(start, pos[0]));
            }
            default:
                throw new IllegalArgumentException("bad descriptor: " + desc);
        }
    }

    public static Type[] params(String methodDesc)
    {
        int[] pos = {1};
        java.util.List<Type> out = new java.util.ArrayList<Type>();
        while(methodDesc.charAt(pos[0]) != ')')
            out.add(parse(methodDesc, pos));
        return out.toArray(new Type[0]);
    }

    public static Type ret(String methodDesc)
    {
        return parse(methodDesc, new int[]{methodDesc.indexOf(')') + 1});
    }

    /** The descriptor of a single type, e.g. {@code java/lang/String} -&gt; {@code Ljava/lang/String;}. */
    public static String descOf(String internalName)
    {
        return internalName.startsWith("[") ? internalName : "L" + internalName + ";";
    }

    /** The internal name of a field descriptor, e.g. {@code Ljava/lang/String;} -&gt; {@code java/lang/String}. */
    public static String internalNameOf(String fieldDesc)
    {
        if(fieldDesc.startsWith("["))
            return fieldDesc;
        if(fieldDesc.length() > 2 && fieldDesc.charAt(0) == 'L' && fieldDesc.endsWith(";"))
            return fieldDesc.substring(1, fieldDesc.length() - 1);
        return fieldDesc;
    }

    // ---------------------------------------------------------------- merging

    /** Merges two types as the JVM verifier would; throws when they are not mergeable. */
    public static Type merge(Type a, Type b, ClassLoader cl)
    {
        if(a.equals(b))
            return a;
        if(a.sort == TOP || b.sort == TOP)
            return TOP_TYPE;
        if(a.sort == NULL)
            return b;
        if(b.sort == NULL)
            return a;
        if(a.sort == REF && b.sort == REF)
            return ref(commonSuperName(a.name, b.name, cl));
        if(a.sort == UNINIT || b.sort == UNINIT)
            throw new IllegalStateException("cannot merge " + a + " with " + b);
        throw new IllegalStateException("cannot merge " + a + " with " + b);
    }

    private static String commonSuperName(String a, String b, ClassLoader cl)
    {
        if(a.equals(b))
            return a;
        if("java/lang/Object".equals(a) || "java/lang/Object".equals(b))
            return "java/lang/Object";
        Class<?> ca = load(a, cl), cb = load(b, cl);
        if(ca == null || cb == null)
            return "java/lang/Object";
        if(ca.isAssignableFrom(cb))
            return a;
        if(cb.isAssignableFrom(ca))
            return b;
        if(ca.isInterface() || cb.isInterface())
            return "java/lang/Object";
        do
        {
            ca = ca.getSuperclass();
        }
        while(ca != null && !ca.isAssignableFrom(cb));
        return ca == null ? "java/lang/Object" : ca.getName().replace('.', '/');
    }

    private static Class<?> load(String internalName, ClassLoader cl)
    {
        try
        {
            return Class.forName(internalName.replace('/', '.'), false, cl);
        }
        catch(Throwable e)
        {
            return null;
        }
    }
}
