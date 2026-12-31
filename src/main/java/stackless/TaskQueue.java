package stackless;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * A single threaded, first in first out runner. Useful for tests and for coroutines that
 * must stay on one thread: nothing runs until {@link #run()} or {@link #runOne()} is
 * called.
 */
public class TaskQueue implements AsyncFunctionRunner
{
    private final Deque<Runnable> queue = new ArrayDeque<Runnable>();

    @Override
    public void schedule(Runnable function)
    {
        this.queue.add(function);
    }

    @Override
    public void schedule(Runnable function, BasicAwait await)
    {
        throw new UnsupportedOperationException("TaskQueue cannot handle " + await);
    }

    /** Runs the next queued task; returns false when the queue was empty. */
    public boolean runOne()
    {
        Runnable task = this.queue.poll();
        if(task == null)
            return false;
        task.run();
        return true;
    }

    /** Runs queued tasks until the queue is empty. */
    public void run()
    {
        while(this.runOne())
        {
        }
    }

    public int size()
    {
        return this.queue.size();
    }

    public boolean isEmpty()
    {
        return this.queue.isEmpty();
    }
}
