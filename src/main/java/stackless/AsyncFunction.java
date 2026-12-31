package stackless;

import stackless.internal.CoroutineMachine;
import stackless.internal.CoroutineTransformer;
import stackless.internal.StacklessSupport;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * A stackless coroutine.
 *
 * <p>Write the body of the coroutine in {@link #template()} and use {@code await} wherever
 * you would block. The first call to {@link #start} turns {@code template()} into a state
 * machine at runtime: locals become fields, each {@code await} becomes "remember where I
 * am, hand myself back to the runner, return", and the generated {@code run()} jumps back
 * to the right place when the runner resumes it. Nothing is kept on a thread stack, so a
 * coroutine can be suspended on one thread and resumed on another, and a million of them
 * can be alive at once.
 *
 * <pre>{@code
 * class Fetch extends AsyncFunction<String> {
 *     protected String template() {
 *         await(new Sleep(100));          // does not block a thread
 *         return "done";
 *     }
 * }
 * String result = new Fetch().start(runner).join();
 * }</pre>
 *
 * <p>Notes:
 * <ul>
 *   <li>{@code await} must be used as a statement; it returns void.</li>
 *   <li>{@code synchronized} blocks and methods are fine as long as no {@code await} can
 *       run while the monitor is held; such a template is rejected, because a coroutine
 *       may resume on another thread.</li>
 *   <li>Do not block; {@code await} a {@link CompletableFuture} with {@link #await0} instead
 *       of calling {@code join()} on it.</li>
 *   <li>{@code template()} takes no arguments - pass parameters through the constructor or
 *       through fields.</li>
 *   <li>{@code super.m()} works: when nothing between the coroutine class and the target
 *       overrides the method it is a plain virtual call, otherwise a generated bridge
 *       resolves it with {@code MethodHandles.Lookup.findSpecial} on the trusted lookup.</li>
 * </ul>
 *
 * @param <R> the type the coroutine returns
 */
public abstract class AsyncFunction<R> implements Runnable
{
    private CoroutineMachine machine;

    /**
     * Implemented by the generated state machine. Calling it on a coroutine that was never
     * started is an error; use {@link #start}.
     */
    @Override
    public void run()
    {
        throw new UnsupportedOperationException(
            "run() is the generated state machine; call start() on the coroutine instead");
    }

    /**
     * The body of the coroutine. Implemented by the user; never called directly - its
     * bytecode is rewritten into the state machine on first use.
     */
    protected abstract R template() throws Throwable;

    /**
     * Suspends the coroutine and lets the runner decide when it continues.
     * Must be called as a statement from {@link #template()}.
     */
    public static void await(BasicAwait await)
    {
        throw new UnsupportedOperationException("await must be invoked by an async function");
    }

    /**
     * Suspends the coroutine until {@code future} completes. If it fails, the coroutine
     * fails with the same exception; otherwise the future is complete and reading it with
     * {@code get()} or {@code join()} does not block.
     */
    public static void await0(CompletableFuture<?> future)
    {
        throw new UnsupportedOperationException("await0 must be invoked by an async function");
    }

    /** Starts the coroutine on {@code runner} and returns its result. */
    public final CompletableFuture<R> start(AsyncFunctionRunner runner)
    {
        if(this.machine != null)
            throw new IllegalStateException("async function already started");
        if(runner == null)
            throw new NullPointerException("runner");
        Class<?> machineClass = CoroutineTransformer.machineClass(getClass());
        CoroutineMachine machine = (CoroutineMachine) StacklessSupport.allocate(machineClass);
        machine.init(this, runner, new CompletableFuture<Object>());
        this.machine = machine;
        runner.schedule(machine);
        return this.future();
    }

    /** Starts the coroutine on an {@link Executor}. */
    public final CompletableFuture<R> start(Executor executor)
    {
        return this.start(AsyncFunctionRunner.fromExecutor(executor));
    }

    public final boolean isStarted()
    {
        return this.machine != null;
    }

    /** The step the state machine is currently parked at; 0 before it starts. */
    public final int getStep()
    {
        return this.machine == null ? 0 : this.machine.step();
    }

    public final AsyncFunctionRunner getRunner()
    {
        if(this.machine == null)
            throw new IllegalStateException("async function not started");
        return this.machine.runner();
    }

    /** The future that completes with the result of the coroutine. */
    @SuppressWarnings("unchecked")
    public final CompletableFuture<R> future()
    {
        if(this.machine == null)
            throw new IllegalStateException("async function not started");
        return (CompletableFuture<R>) this.machine.future();
    }
}
