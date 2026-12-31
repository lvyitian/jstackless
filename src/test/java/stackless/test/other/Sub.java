package stackless.test.other;

/** Overrides both members of {@link Base}, so a virtual call would not reach the super one. */
public class Sub extends Base
{
    @Override
    public int over(int x)
    {
        return x + 100;
    }

    @Override
    public int prot(int x)
    {
        return x * 3;
    }
}
