package stackless.test.other;

/**
 * A class in another package whose members are all unreachable from {@code stackless.test}.
 * Every bridge the transformer generates for it has to bypass an access check.
 */
public class Hidden
{
    private String secret;

    private Hidden(String secret)
    {
        this.secret = secret;
    }

    private String reveal(int n)
    {
        return secret + "-" + n;
    }

    /** The only ordinary way in: a public factory that runs the private constructor. */
    public static Hidden of(String secret)
    {
        return new Hidden(secret);
    }

    public String publicSecret()
    {
        return secret;
    }
}
