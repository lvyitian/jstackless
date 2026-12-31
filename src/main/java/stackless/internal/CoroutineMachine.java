package stackless.internal;

import stackless.AsyncFunctionRunner;

import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

/**
 * The generated state machine. The transformer emits one implementation per coroutine
 * class, named {@code <CoroutineClass>$$Stackless}.
 *
 * <p>The machine deliberately does <em>not</em> extend the coroutine class: javac marks
 * anonymous classes final, and an anonymous class is the most common way to write a
 * coroutine. Instead the machine keeps the user's instance in a field and drives it.
 */
public interface CoroutineMachine extends Runnable, BiConsumer<Object, Object>
{
    /** The coroutine object this machine runs. */
    Object self();

    /** The step the machine is parked at; 0 before the first suspension point. */
    int step();

    /** The future that completes with the coroutine's result. */
    CompletableFuture<Object> future();

    AsyncFunctionRunner runner();

    /** Wires a freshly allocated machine to its coroutine object, runner and future. */
    void init(Object self, AsyncFunctionRunner runner, CompletableFuture<Object> future);
}
