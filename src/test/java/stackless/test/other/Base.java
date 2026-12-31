package stackless.test.other;

/** The super class of a coroutine in another package, for a cross package {@code super} call. */
public class Base
{
    public int over(int x)
    {
        return x + 1;
    }

    protected int prot(int x)
    {
        return x * 2;
    }
}
