package stackless;

/** A {@link BasicAwait} meaning "resume me after this many milliseconds". */
public final class Sleep implements BasicAwait
{
    public final long millis;

    public Sleep(long millis)
    {
        this.millis = millis;
    }

    @Override
    public String toString()
    {
        return "Sleep(" + millis + "ms)";
    }
}
