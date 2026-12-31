package stackless.test.other;

import stackless.AsyncFunction;

import java.util.concurrent.CompletableFuture;

/** A coroutine in another package that awaits and then calls a private method of its own. */
public class OtherCoroutine extends AsyncFunction<String>
{
    private final String prefix;

    public OtherCoroutine(String prefix)
    {
        this.prefix = prefix;
    }

    private String decorate(String value)
    {
        return prefix + ":" + value;
    }

    @Override
    protected String template() throws Throwable
    {
        await0(CompletableFuture.<Void>completedFuture(null));
        return decorate("body");
    }
}
