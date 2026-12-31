package stackless;

import stackless.internal.StacklessSupport;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * A generator built on the same state machine as {@link AsyncFunction}.
 *
 * <p>Write a normal method with loops and local variables and {@code await(emit(value))}
 * wherever a generator would yield. The coroutine is driven by an {@link Iterator}, so it
 * runs only while the consumer asks for the next element, and it never occupies a thread
 * while suspended.
 *
 * <pre>{@code
 * Iterator<Integer> it = new GeneratorFunction<Integer>() {
 *     protected Void template() {
 *         for (int i = 0; i < 10; i++)
 *             await(emit(i * i));
 *         return null;
 *     }
 * }.iterator();
 * }</pre>
 *
 * <p>A generator may only {@code await} its own {@code emit}: awaiting a
 * {@link CompletableFuture} would need a thread to resume it from, which an iterator
 * cannot provide, so it fails with an {@link IllegalStateException}.
 *
 * @param <T> the type of the produced values
 */
public abstract class GeneratorFunction<T> extends AsyncFunction<Void>
{
    /** Drives this generator and returns the iterator over its values. */
    public Iterator<T> iterator()
    {
        Runner runner = new Runner();
        this.start(runner);
        return runner;
    }

    /** The value to produce at this point; {@code await} it to yield. */
    public BasicAwait emit(T value)
    {
        return new Yield<T>(this, value);
    }

    /** The await handed to the runner by {@link #emit}. */
    public static class Yield<T> implements BasicAwait
    {
        private final GeneratorFunction<T> function;
        private final T value;

        Yield(GeneratorFunction<T> function, T value)
        {
            this.function = function;
            this.value = value;
        }

        public T getValue()
        {
            return this.value;
        }

        public GeneratorFunction<T> getFunction()
        {
            return this.function;
        }

        @Override
        public String toString()
        {
            return this.function + ".Yield(" + this.value + ")";
        }
    }

    private class Runner implements AsyncFunctionRunner, Iterator<T>
    {
        private T next;
        private boolean hasValue;
        private Runnable task;
        private boolean done;

        @Override
        public void schedule(Runnable function)
        {
            this.task = function;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void schedule(Runnable function, BasicAwait await)
        {
            if(!(await instanceof Yield) || ((Yield<?>) await).getFunction() != GeneratorFunction.this)
                throw new IllegalStateException("a generator can only await its own emit(...), not " + await);
            this.next = ((Yield<T>) await).getValue();
            this.hasValue = true;
            this.task = function;
        }

        @Override
        public boolean hasNext()
        {
            while(!this.hasValue && !this.done)
            {
                if(this.task == null)
                {
                    CompletableFuture<Void> future = GeneratorFunction.this.future();
                    if(!future.isDone())
                        throw new IllegalStateException("a generator can only await emit(...)");
                    this.done = true;
                    if(future.isCompletedExceptionally())
                    {
                        try
                        {
                            future.join();
                        }
                        catch(CompletionException e)
                        {
                            throw StacklessSupport.sneakyThrow(e.getCause() == null ? e : e.getCause());
                        }
                    }
                    break;
                }
                Runnable task = this.task;
                this.task = null;
                task.run();
            }
            return this.hasValue;
        }

        @Override
        public T next()
        {
            if(!this.hasNext())
                throw new NoSuchElementException();
            this.hasValue = false;
            T value = this.next;
            this.next = null;
            return value;
        }
    }
}
