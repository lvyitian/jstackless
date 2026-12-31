package stackless.internal;

/** One exception table entry; {@link #type} is null for a catch-all handler. */
public final class TryCatch
{
    public Label start, end, handler;
    public String type;

    public TryCatch()
    {
    }

    public TryCatch(Label start, Label end, Label handler, String type)
    {
        this.start = start;
        this.end = end;
        this.handler = handler;
        this.type = type;
    }

    @Override
    public String toString()
    {
        return start + ".." + end + " -> " + handler + (type == null ? " any" : " " + type);
    }
}
