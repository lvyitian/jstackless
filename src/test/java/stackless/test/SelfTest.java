package stackless.test;

import stackless.AsyncFunction;
import stackless.AsyncFunctionRunner;
import stackless.BasicAwait;
import stackless.GeneratorFunction;
import stackless.Sleep;
import stackless.StacklessException;
import stackless.TaskQueue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** A dependency free test suite: run it with {@code java stackless.test.SelfTest}. */
public class SelfTest
{
    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Throwable
    {
        testNoAwait();
        testOrder();
        testRealSuspension();
        testLocals();
        testTryCatchFinally();
        testException();
        testLambdaAndMethodRef();
        testPrivateMembers();
        new SelfTest().testAnonymousCapture();
        testSuperCall();
        testSynchronized();
        testSwitchAndArrays();
        testLoopsAndContinue();
        testMultipleInstances();
        testConcurrency();
        testGenerator();
        testGeneratorEarlyStop();
        testGeneratorWithFinally();
        testGeneratorException();
        testGeneratorIllegalAwait();
        testRejectsAwaitInSynchronized();
        testRejectsSynchronizedMethodWithAwait();
        testFinalClass();
        testAlreadyStarted();

        System.out.println();
        System.out.println(checks + " checks, " + failures + " failures");
        if(failures > 0)
            System.exit(1);
        System.out.println("ALL TESTS PASSED");
    }

    // ------------------------------------------------------------------ helpers

    private static void eq(String name, Object expected, Object actual)
    {
        checks++;
        if(expected == null ? actual == null : expected.equals(actual))
            System.out.println("  ok   " + name);
        else
        {
            failures++;
            System.out.println("  FAIL " + name + ": expected " + expected + " but got " + actual);
        }
    }

    private static void ok(String name, boolean condition)
    {
        eq(name, Boolean.TRUE, Boolean.valueOf(condition));
    }

    private static void section(String name)
    {
        System.out.println("== " + name);
    }

    private static CompletableFuture<Void> done()
    {
        return CompletableFuture.completedFuture(null);
    }

    // ------------------------------------------------------------------ coroutines

    private static void testNoAwait()
    {
        section("a coroutine without await still runs on the runner");
        final List<Integer> order = new ArrayList<Integer>();
        TaskQueue queue = new TaskQueue();
        CompletableFuture<Void> future = new AsyncFunction<Void>()
        {
            @Override
            protected Void template()
            {
                order.add(Integer.valueOf(1));
                return null;
            }
        }.start(queue);
        queue.run();
        eq("order", Arrays.asList(Integer.valueOf(1)), order);
        ok("future completed", future.isDone() && !future.isCompletedExceptionally());
    }

    private static CompletableFuture<Void> append(final List<Integer> order, final int value, TaskQueue queue)
    {
        return new AsyncFunction<Void>()
        {
            @Override
            protected Void template()
            {
                order.add(Integer.valueOf(value));
                return null;
            }
        }.start(queue);
    }

    private static void testOrder()
    {
        section("nested coroutines and await0 keep the reference ordering");
        final List<Integer> order = new ArrayList<Integer>();
        final TaskQueue queue = new TaskQueue();
        new AsyncFunction<Void>()
        {
            @Override
            protected Void template()
            {
                order.add(Integer.valueOf(0));
                CompletableFuture<Void> f1 = append(order, 2, queue);
                CompletableFuture<Void> f2 = append(order, 3, queue);
                order.add(Integer.valueOf(1));
                await0(f1);
                await0(f2);
                order.add(Integer.valueOf(4));
                return null;
            }
        }.start(queue);
        queue.run();
        eq("order", Arrays.asList(0, 1, 2, 3, 4), order);
    }

    private static void testRealSuspension()
    {
        section("a coroutine really leaves the stack and comes back later");
        final List<String> log = new ArrayList<String>();
        final CompletableFuture<Void> gate = new CompletableFuture<Void>();
        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> future = new AsyncFunction<String>()
        {
            @Override
            protected String template()
            {
                log.add("1");
                await0(gate);
                log.add("2");
                return "done";
            }
        }.start(queue);
        queue.run();
        eq("suspended after the first statement", Arrays.asList("1"), log);
        ok("not finished", !future.isDone());
        gate.complete(null);
        eq("resumed", Arrays.asList("1", "2"), log);
        eq("result", "done", future.join());
    }

    private static void testLocals()
    {
        section("locals of every type survive a suspension");
        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> future = new AsyncFunction<String>()
        {
            @Override
            protected String template()
            {
                int i = 1;
                long l = 2L;
                double d = 3.5;
                float f = 4.5f;
                String s = "x";
                Object o = null;
                boolean b = true;
                char c = 'a';
                await0(done());
                i += 10;
                l += 20;
                d *= 2;
                f += 1;
                s += "y";
                o = "obj";
                b = !b;
                c++;
                await0(done());
                return i + "," + l + "," + d + "," + f + "," + s + "," + o + "," + b + "," + c;
            }
        }.start(queue);
        queue.run();
        eq("locals", "11,22,7.0,5.5,xy,obj,false,b", future.join());
    }

    private static void testTryCatchFinally()
    {
        section("try, catch and finally around await");
        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> future = new AsyncFunction<String>()
        {
            @Override
            protected String template()
            {
                StringBuilder sb = new StringBuilder();
                try
                {
                    sb.append("a");
                    await0(done());
                    sb.append("b");
                    throw new IllegalStateException("boom");
                }
                catch(IllegalStateException e)
                {
                    sb.append("c");
                    await0(done());
                    sb.append("d");
                }
                finally
                {
                    sb.append("f");
                }
                return sb.toString();
            }
        }.start(queue);
        queue.run();
        eq("try/catch/finally", "abcdf", future.join());
    }

    private static void testException()
    {
        section("an exception escaping template() fails the future");
        TaskQueue queue = new TaskQueue();
        CompletableFuture<Void> future = new AsyncFunction<Void>()
        {
            @Override
            protected Void template()
            {
                await0(done());
                throw new IllegalArgumentException("nope");
            }
        }.start(queue);
        queue.run();
        ok("completed exceptionally", future.isCompletedExceptionally());
        try
        {
            future.join();
            eq("join rethrows", "IllegalArgumentException", "nothing");
        }
        catch(CompletionException e)
        {
            eq("cause", "nope", e.getCause().getMessage());
        }
    }

    private static void testLambdaAndMethodRef()
    {
        section("lambdas and method references inside template()");
        final List<String> out = new ArrayList<String>();
        TaskQueue queue = new TaskQueue();
        new AsyncFunction<Void>()
        {
            @Override
            protected Void template()
            {
                List<Integer> xs = Arrays.asList(1, 2, 3);
                xs.forEach(x -> out.add("v" + x));
                await0(done());
                Runnable r = () -> out.add("r");
                r.run();
                java.util.function.Supplier<String> supplier = this::helper;
                out.add(supplier.get());
                return null;
            }

            private String helper()
            {
                return "h";
            }
        }.start(queue);
        queue.run();
        eq("lambda output", Arrays.asList("v1", "v2", "v3", "r", "h"), out);
    }

    private static class PrivateMembers extends AsyncFunction<String>
    {
        private int counter = 5;
        private String prefix = "p";
        private static final int STATIC_SECRET = 3;

        private String combine(String s)
        {
            return this.prefix + s + this.counter;
        }

        private static int twice(int x)
        {
            return x * STATIC_SECRET;
        }

        @Override
        protected String template()
        {
            await0(done());
            this.counter++;
            return combine("v") + twice(3);
        }
    }

    private static void testPrivateMembers()
    {
        section("private fields and methods of the coroutine class");
        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> future = new PrivateMembers().start(queue);
        queue.run();
        eq("bridged access", "pv69", future.join());
    }

    private int outerField = 3;

    private int outerPrivate()
    {
        return 4;
    }

    private void testAnonymousCapture()
    {
        section("an anonymous coroutine capturing a local and the enclosing instance");
        final int captured = 7;
        TaskQueue queue = new TaskQueue();
        CompletableFuture<Integer> future = new AsyncFunction<Integer>()
        {
            @Override
            protected Integer template()
            {
                await0(done());
                return captured + outerField + outerPrivate();
            }
        }.start(queue);
        queue.run();
        eq("captured", Integer.valueOf(14), future.join());
    }

    private static abstract class Base extends AsyncFunction<String>
    {
        protected String describe()
        {
            return "base";
        }
    }

    private static class Derived extends Base
    {
        @Override
        protected String template()
        {
            await0(done());
            return describeFromBase() + "+d";
        }

        // the state machine is not a subclass of the coroutine class, so a super call has to
        // live in a method of the coroutine class
        private String describeFromBase()
        {
            return super.describe();
        }
    }

    /** Overrides the super method and still calls it: the machine has to use invokespecial. */
    private static class Overriding extends Base
    {
        @Override
        protected String describe()
        {
            return "own";
        }

        @Override
        protected String template()
        {
            await0(done());
            return super.describe() + "+" + describe();
        }
    }

    private interface Greeter
    {
        default String greet()
        {
            return "hi";
        }
    }

    private static class GreeterCoroutine extends AsyncFunction<String> implements Greeter
    {
        @Override
        public String greet()
        {
            return "own";
        }

        @Override
        protected String template()
        {
            await0(done());
            return Greeter.super.greet() + "+" + greet();
        }
    }

    private static void testSuperCall()
    {
        section("super calls inside template()");
        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> throughWrapper = new Derived().start(queue);
        CompletableFuture<String> overridden = new Overriding().start(queue);
        CompletableFuture<String> iface = new GreeterCoroutine().start(queue);
        queue.run();
        eq("through a wrapper method", "base+d", throughWrapper.join());
        eq("overridden super call", "base+own", overridden.join());
        eq("interface super call", "hi+own", iface.join());
    }

    private static class SyncMethod extends AsyncFunction<String>
    {
        @Override
        protected synchronized String template()
        {
            return "sync-ok";
        }
    }

    private static void testSynchronized()
    {
        section("synchronized blocks and methods that do not span an await");
        TaskQueue queue = new TaskQueue();
        final Object lock = new Object();
        final List<String> log = new ArrayList<String>();
        CompletableFuture<String> block = new AsyncFunction<String>()
        {
            @Override
            protected String template()
            {
                await0(done());
                synchronized(lock)
                {
                    log.add("lock");
                }
                synchronized(this)
                {
                    log.add("self");
                }
                return "ok";
            }
        }.start(queue);
        CompletableFuture<String> method = new SyncMethod().start(queue);
        queue.run();
        eq("block result", "ok", block.join());
        eq("critical sections ran", Arrays.asList("lock", "self"), log);
        eq("synchronized method", "sync-ok", method.join());
    }

    private static void testSwitchAndArrays()
    {
        section("switch, arrays and enhanced for across await");
        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> future = new AsyncFunction<String>()
        {
            @Override
            protected String template()
            {
                int[] values = new int[3];
                values[0] = 1;
                values[1] = 2;
                values[2] = 3;
                await0(done());
                int sum = 0;
                for(int v : values)
                    sum += v;
                String[] names = {"a", "b"};
                switch(sum)
                {
                    case 6:
                        return names[0] + names[1] + sum;
                    default:
                        return "other";
                }
            }
        }.start(queue);
        queue.run();
        eq("switch", "ab6", future.join());
    }

    private static void testLoopsAndContinue()
    {
        section("while, continue and nested loops around await");
        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> future = new AsyncFunction<String>()
        {
            @Override
            protected String template()
            {
                StringBuilder sb = new StringBuilder();
                int i = 0;
                while(i < 5)
                {
                    i++;
                    if(i % 2 == 0)
                        continue;
                    await0(done());
                    sb.append(i);
                }
                for(int a = 0; a < 2; a++)
                    for(int b = 0; b < 2; b++)
                    {
                        await0(done());
                        sb.append(a).append(b);
                    }
                return sb.toString();
            }
        }.start(queue);
        queue.run();
        eq("loops", "13500011011", future.join());
    }

    private static class Doubler extends AsyncFunction<Integer>
    {
        private final int base;

        Doubler(int base)
        {
            this.base = base;
        }

        @Override
        protected Integer template()
        {
            int x = this.base;
            await0(done());
            return Integer.valueOf(x * 2);
        }
    }

    private static void testMultipleInstances()
    {
        section("two instances of the same coroutine class keep separate state");
        TaskQueue queue = new TaskQueue();
        CompletableFuture<Integer> a = new Doubler(2).start(queue);
        CompletableFuture<Integer> b = new Doubler(5).start(queue);
        queue.run();
        eq("first", Integer.valueOf(4), a.join());
        eq("second", Integer.valueOf(10), b.join());
    }

    private static CompletableFuture<Integer> sleepCoroutine(final int index, AsyncFunctionRunner runner)
    {
        return new AsyncFunction<Integer>()
        {
            @Override
            protected Integer template()
            {
                await(new Sleep(100));
                return Integer.valueOf(index);
            }
        }.start(runner);
    }

    private static void testConcurrency() throws Exception
    {
        section("100 sleeping coroutines finish concurrently, not one after another");
        ScheduledExecutorService service = Executors.newScheduledThreadPool(2);
        try
        {
            final AsyncFunctionRunner runner = AsyncFunctionRunner.scheduled(service);
            // warm up the transformer
            sleepCoroutine(-1, runner).join();
            long start = System.currentTimeMillis();
            CompletableFuture<Void> all = new AsyncFunction<Void>()
            {
                @Override
                protected Void template()
                {
                    List<CompletableFuture<Integer>> futures = new ArrayList<CompletableFuture<Integer>>();
                    for(int i = 0; i < 100; i++)
                        futures.add(sleepCoroutine(i, runner));
                    for(CompletableFuture<?> future : futures)
                        await0(future);
                    for(int i = 0; i < futures.size(); i++)
                        if(futures.get(i).join().intValue() != i)
                            throw new AssertionError("wrong result for " + i);
                    return null;
                }
            }.start(runner);
            all.get(10, TimeUnit.SECONDS);
            long elapsed = System.currentTimeMillis() - start;
            System.out.println("  (100 x 100ms sleeps took " + elapsed + "ms)");
            ok("finished in well under 10000ms", elapsed < 5000);
        }
        finally
        {
            service.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ generators

    private static void testGenerator()
    {
        section("a generator yields every value");
        List<Integer> expected = new ArrayList<Integer>();
        List<Integer> actual = new ArrayList<Integer>();
        for(int i = 0; i < 10; i++)
            expected.add(Integer.valueOf(i));
        expected.add(Integer.valueOf(114514));
        for(int i = 10; i < 20; i++)
            expected.add(Integer.valueOf(i));
        new GeneratorFunction<Integer>()
        {
            @Override
            protected Void template()
            {
                for(int i = 0; i < 10; i++)
                    await(emit(Integer.valueOf(i)));
                await(emit(Integer.valueOf(114514)));
                for(int i = 10; i < 20; i++)
                    await(emit(Integer.valueOf(i)));
                return null;
            }
        }.iterator().forEachRemaining(actual::add);
        eq("values", expected, actual);
    }

    private static void testGeneratorEarlyStop()
    {
        section("a generator that is abandoned early stays suspended");
        Iterator<Integer> it = new GeneratorFunction<Integer>()
        {
            @Override
            protected Void template()
            {
                for(int i = 0; i < 100; i++)
                    await(emit(Integer.valueOf(i)));
                return null;
            }
        }.iterator();
        List<Integer> actual = new ArrayList<Integer>();
        for(int i = 0; i < 5 && it.hasNext(); i++)
            actual.add(it.next());
        eq("first five", Arrays.asList(0, 1, 2, 3, 4), actual);
    }

    private static void testGeneratorWithFinally()
    {
        section("a generator runs finally when it completes");
        final boolean[] closed = new boolean[1];
        Iterator<String> it = new GeneratorFunction<String>()
        {
            @Override
            protected Void template()
            {
                try
                {
                    for(int i = 0; i < 3; i++)
                        await(emit("v" + i));
                }
                finally
                {
                    closed[0] = true;
                }
                return null;
            }
        }.iterator();
        List<String> values = new ArrayList<String>();
        while(it.hasNext())
            values.add(it.next());
        eq("values", Arrays.asList("v0", "v1", "v2"), values);
        ok("finally ran", closed[0]);
    }

    private static void testGeneratorException()
    {
        section("a generator propagates the exception of its body");
        Iterator<Integer> it = new GeneratorFunction<Integer>()
        {
            @Override
            protected Void template()
            {
                await(emit(Integer.valueOf(1)));
                throw new IllegalStateException("generator boom");
            }
        }.iterator();
        eq("first value", Integer.valueOf(1), it.next());
        try
        {
            it.hasNext();
            eq("hasNext rethrows", "IllegalStateException", "nothing");
        }
        catch(IllegalStateException e)
        {
            eq("message", "generator boom", e.getMessage());
        }
    }

    private static void testGeneratorIllegalAwait()
    {
        section("a generator may not await a future");
        Iterator<Integer> it = new GeneratorFunction<Integer>()
        {
            @Override
            protected Void template()
            {
                await(emit(Integer.valueOf(1)));
                await0(new CompletableFuture<Void>());
                return null;
            }
        }.iterator();
        eq("first value", Integer.valueOf(1), it.next());
        try
        {
            it.hasNext();
            eq("hasNext fails", "IllegalStateException", "nothing");
        }
        catch(IllegalStateException e)
        {
            ok("rejected", e.getMessage().contains("emit"));
        }
    }

    // ------------------------------------------------------------------ rejections

    private static void testRejectsAwaitInSynchronized()
    {
        section("an await inside a synchronized block is rejected");
        TaskQueue queue = new TaskQueue();
        try
        {
            new AsyncFunction<Void>()
            {
                @Override
                protected Void template()
                {
                    synchronized(this)
                    {
                        await0(done());
                    }
                    return null;
                }
            }.start(queue);
            eq("rejected", "StacklessException", "no exception");
        }
        catch(StacklessException e)
        {
            ok("rejected", e.getMessage().contains("synchronized"));
        }
    }

    private static void testRejectsSynchronizedMethodWithAwait()
    {
        section("a synchronized template() with an await is rejected");
        try
        {
            new AsyncFunction<Void>()
            {
                @Override
                protected synchronized Void template()
                {
                    await0(done());
                    return null;
                }
            }.start(new TaskQueue());
            eq("rejected", "StacklessException", "no exception");
        }
        catch(StacklessException e)
        {
            ok("rejected", e.getMessage().contains("synchronized"));
        }
    }

    private static final class FinalCoroutine extends AsyncFunction<String>
    {
        @Override
        protected String template()
        {
            await0(done());
            return "final-ok";
        }
    }

    private static void testFinalClass()
    {
        section("a final coroutine class works: the machine does not extend it");
        TaskQueue queue = new TaskQueue();
        CompletableFuture<String> future = new FinalCoroutine().start(queue);
        queue.run();
        eq("result", "final-ok", future.join());
    }

    private static void testAlreadyStarted()
    {
        section("starting a coroutine twice is rejected");
        TaskQueue queue = new TaskQueue();
        AsyncFunction<Void> coroutine = new AsyncFunction<Void>()
        {
            @Override
            protected Void template()
            {
                return null;
            }
        };
        coroutine.start(queue);
        try
        {
            coroutine.start(queue);
            eq("rejected", "IllegalStateException", "no exception");
        }
        catch(IllegalStateException e)
        {
            ok("rejected", e.getMessage().contains("already started"));
        }
    }

    // keeps the unused import warning away for BasicAwait in some tool chains
    @SuppressWarnings("unused")
    private static BasicAwait unusedAwait()
    {
        return new Sleep(1);
    }
}
