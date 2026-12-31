package stackless.internal;

/** A jump target; it lives in the instruction list as a pseudo instruction. */
public final class Label extends Insn
{
    public Label()
    {
        super(LABEL);
    }

    @Override
    public String toString()
    {
        return "L" + index;
    }
}
