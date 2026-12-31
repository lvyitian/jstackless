package stackless.test;

import stackless.AsyncFunction;
import stackless.GeneratorFunction;
import stackless.StacklessException;
import stackless.TaskQueue;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * A coroutine or generator subclass whose {@code template()} calls {@code super.template()}.
 *
 * <p>The superclass body has to become part of the subclass machine, otherwise its awaits run
 * as an ordinary method call and fail with "await0 must be invoked by an async function".</p>
 */
public class SubclassTemplates
{
    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Throwable
    {
        testFinalSubclass();
        testNonFinalSubclass();
        testThreeLevels();
        testLocalsDoNotCollide();
        testInnerHandlerWins();
        testCallerCatches();
        testRealSuspension();
        testGenerators();
        testRejectsSynchronizedSuper();

        System.out.println();
        System.out.println(checks + " checks, " + failures + " failures");
        if(failures > 0)
            System.exit(1);
        System.out.println("ALL SUBCLASS TEMPLATE TESTS PASSED");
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

    private static Object run(AsyncFunction<String> c) throws Exception
    {
        TaskQueue q = new TaskQueue();
        CompletableFuture<String> f = c.start(q);
        q.run();
        return f.join();
    }

    private static List<Integer> drain(Iterator<Integer> it)
    {
        List<Integer> out = new ArrayList<Integer>();
        while(it.hasNext())
            out.add(it.next());
        return out;
    }

    // ------------------------------------------------------------------ a final subclass

    public static class Base extends AsyncFunction<String>
    {
        final StringBuilder log = new StringBuilder();

        protected String step(String s)
        {
            log.append(s);
            return s;
        }

        @Override
        protected String template() throws Throwable
        {
            await0(done());
            String a = step("base1");
            await0(done());
            return a + step("base2");
        }
    }

    public static final class FinalChild extends Base
    {
        @Override
        protected String template() throws Throwable
        {
            String before = step("child0");
            return before + "|" + super.template();
        }
    }

    public static class NonFinalChild extends Base
    {
        @Override
        protected String template() throws Throwable
        {
            String before = step("child0");
            return before + "|" + super.template();
        }
    }

    private static void testFinalSubclass() throws Exception
    {
        section("a final subclass calling super.template()");
        FinalChild c = new FinalChild();
        eq("the super body ran inside the subclass machine", "child0|base1base2", run(c));
        eq("in order", "child0base1base2", c.log.toString());
    }

    private static void testNonFinalSubclass() throws Exception
    {
        section("a non final subclass calling super.template()");
        NonFinalChild c = new NonFinalChild();
        eq("the same", "child0|base1base2", run(c));
    }

    // ------------------------------------------------------------------ a chain

    public static class L1 extends AsyncFunction<String>
    {
        @Override
        protected String template() throws Throwable
        {
            await0(done());
            return "l1";
        }
    }

    public static class L2 extends L1
    {
        @Override
        protected String template() throws Throwable
        {
            await0(done());
            return "l2(" + super.template() + ")";
        }
    }

    public static final class L3 extends L2
    {
        @Override
        protected String template() throws Throwable
        {
            await0(done());
            return "l3(" + super.template() + ")";
        }
    }

    private static void testThreeLevels() throws Exception
    {
        section("three levels of super.template()");
        eq("the whole chain is one machine", "l3(l2(l1))", run(new L3()));
    }

    // ------------------------------------------------------------------ locals

    public static class LocalsBase extends AsyncFunction<String>
    {
        @Override
        protected String template() throws Throwable
        {
            int i = 10;
            String s = "base";
            await0(done());
            return s + i;
        }
    }

    public static final class LocalsChild extends LocalsBase
    {
        @Override
        protected String template() throws Throwable
        {
            int i = 20;
            String s = "child";
            String fromBase = super.template();
            return s + i + "|" + fromBase;
        }
    }

    private static void testLocalsDoNotCollide() throws Exception
    {
        section("locals of the caller and of the super body");
        eq("neither overwrote the other", "child20|base10", run(new LocalsChild()));
    }

    // ------------------------------------------------------------------ exception tables

    public static class CatchBase extends AsyncFunction<String>
    {
        @Override
        protected String template() throws Throwable
        {
            try
            {
                await0(done());
                throw new IllegalStateException("inner");
            }
            catch(IllegalStateException e)
            {
                return "inner-caught:" + e.getMessage();
            }
        }
    }

    public static final class CatchChild extends CatchBase
    {
        @Override
        protected String template() throws Throwable
        {
            try
            {
                return "child:" + super.template();
            }
            catch(RuntimeException e)
            {
                return "child-caught:" + e.getMessage();
            }
        }
    }

    private static void testInnerHandlerWins() throws Exception
    {
        section("the super body's own handler wins over the caller's");
        eq("the inner handler caught it", "child:inner-caught:inner", run(new CatchChild()));
    }

    public static class ThrowingBase extends AsyncFunction<String>
    {
        @Override
        protected String template() throws Throwable
        {
            await0(done());
            throw new IllegalArgumentException("boom");
        }
    }

    public static final class CatchingChild extends ThrowingBase
    {
        @Override
        protected String template() throws Throwable
        {
            try
            {
                return super.template();
            }
            catch(IllegalArgumentException e)
            {
                return "caller-caught:" + e.getMessage();
            }
        }
    }

    private static void testCallerCatches() throws Exception
    {
        section("the caller's try block covers the inlined super body");
        eq("the caller's handler caught it", "caller-caught:boom", run(new CatchingChild()));
    }

    // ------------------------------------------------------------------ a real suspension

    static final CompletableFuture<Void> GATE = new CompletableFuture<Void>();

    public static class GatedBase extends AsyncFunction<String>
    {
        @Override
        protected String template() throws Throwable
        {
            await0(GATE);
            return "after-gate";
        }
    }

    public static final class GatedChild extends GatedBase
    {
        @Override
        protected String template() throws Throwable
        {
            return "child:" + super.template();
        }
    }

    private static void testRealSuspension() throws Exception
    {
        section("a real suspension inside the super body");
        TaskQueue q = new TaskQueue();
        CompletableFuture<String> f = new GatedChild().start(q);
        q.run();
        ok("suspended inside the inlined body", !f.isDone());
        GATE.complete(null);
        q.run();
        eq("resumed and finished", "child:after-gate", f.join());
    }

    // ------------------------------------------------------------------ generators

    public static class GenBase extends GeneratorFunction<Integer>
    {
        @Override
        protected Void template()
        {
            for(int i = 0; i < 3; i++)
                await(emit(i));
            return null;
        }
    }

    public static final class GenChild extends GenBase
    {
        @Override
        protected Void template()
        {
            await(emit(100));
            super.template();
            await(emit(200));
            return null;
        }
    }

    private static void testGenerators() throws Exception
    {
        section("a final generator subclass calling super.template()");
        List<Integer> values = drain(new GenChild().iterator());
        eq("the super body's emits are interleaved", "[100, 0, 1, 2, 200]", values.toString());
    }

    // ------------------------------------------------------------------ rejections

    public static class SyncBase extends AsyncFunction<String>
    {
        @Override
        protected synchronized String template() throws Throwable
        {
            return "sync";
        }
    }

    public static final class SyncChild extends SyncBase
    {
        @Override
        protected String template() throws Throwable
        {
            return "child:" + super.template();
        }
    }

    private static void testRejectsSynchronizedSuper()
    {
        section("a synchronized super template is rejected");
        try
        {
            new SyncChild().start(new TaskQueue());
            eq("rejected", "a StacklessException", "no exception");
        }
        catch(StacklessException e)
        {
            ok("rejected: " + e.getMessage(), e.getMessage().contains("synchronized"));
        }
        catch(Throwable e)
        {
            eq("rejected", "a StacklessException", e.getClass().getName());
        }
    }
}
