package stackless;

/**
 * Thrown when a coroutine class cannot be turned into a state machine, or when a state
 * machine cannot be defined or instantiated at runtime.
 */
public class StacklessException extends RuntimeException
{
    private static final long serialVersionUID = 1L;

    public StacklessException(String message)
    {
        super(message);
    }

    public StacklessException(String message, Throwable cause)
    {
        super(message, cause);
    }
}
