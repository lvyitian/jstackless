package stackless.test.other;

/**
 * Final fields in another package. The JVM refuses a write from any class but the declaring
 * one, so every write from a generated machine has to go through an unchecked bridge.
 *
 * <p>The initializers are deliberately not compile time constants, so javac reads the fields
 * instead of inlining their value.</p>
 */
public class FinalFields
{
    public static final String STATIC_FINAL = new String("before");
    public final String INSTANCE_FINAL = new String("before");
    private final String PRIVATE_FINAL = new String("before");

    public static String readStatic()
    {
        return STATIC_FINAL;
    }

    public String readInstance()
    {
        return INSTANCE_FINAL;
    }

    public String readPrivate()
    {
        return PRIVATE_FINAL;
    }
}
