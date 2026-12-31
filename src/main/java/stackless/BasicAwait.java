package stackless;

/**
 * A marker for "something to wait for" that the {@link AsyncFunctionRunner} knows how to
 * schedule. The runner decides what a given await means: it may delay the coroutine, park
 * it on a queue, or hand a value to a generator.
 */
public interface BasicAwait
{
}
