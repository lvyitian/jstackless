package stackless;

import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Decides where a coroutine runs and what an {@code await} means.
 *
 * <p>The transformer turns every {@code await} into a call to one of the two
 * {@code schedule} methods, so a runner is the only place that needs to know about
 * threads, timers or queues.
 */
public interface AsyncFunctionRunner extends Executor
{
    /** Run {@code function} as soon as possible. */
    void schedule(Runnable function);

    /** Run {@code function} once {@code await} is satisfied. */
    void schedule(Runnable function, BasicAwait await);

    @Override
    default void execute(Runnable command)
    {
        this.schedule(command);
    }

    /** Adapts a plain {@link Executor}; such a runner cannot handle a {@link BasicAwait}. */
    static AsyncFunctionRunner fromExecutor(Executor executor)
    {
        if(executor instanceof AsyncFunctionRunner)
            return (AsyncFunctionRunner) executor;
        return new AsyncFunctionRunner()
        {
            @Override
            public void schedule(Runnable function)
            {
                executor.execute(function);
            }

            @Override
            public void schedule(Runnable function, BasicAwait await)
            {
                throw new UnsupportedOperationException("this runner cannot handle " + await);
            }
        };
    }

    /** A runner that delays a coroutine by {@link Sleep} and runs everything else immediately. */
    static AsyncFunctionRunner scheduled(ScheduledExecutorService service)
    {
        return new AsyncFunctionRunner()
        {
            @Override
            public void schedule(Runnable function)
            {
                service.execute(function);
            }

            @Override
            public void schedule(Runnable function, BasicAwait await)
            {
                if(await instanceof Sleep)
                    service.schedule(function, ((Sleep) await).millis, TimeUnit.MILLISECONDS);
                else
                    throw new UnsupportedOperationException("this runner cannot handle " + await);
            }
        };
    }
}
