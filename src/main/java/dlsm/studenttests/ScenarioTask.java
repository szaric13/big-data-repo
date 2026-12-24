package dlsm.studenttests;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Nit sa ulogom (npr. {@code client-A}, {@code scan}) za konkurentne scenarije. Početak i kraj ulaze u trag sa imenom uloge;
 * {@link #await} je OGRANIČENO čekanje (nikad beskonačno). Nit je daemon i prekida se pri čišćenju konteksta.
 */
public final class ScenarioTask<T> {

    private final String role;
    private final Trace trace;
    private final Thread thread;
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile T result;
    private volatile Throwable error;

    ScenarioTask(String role, Trace trace, Callable<T> body) {
        this.role = role;
        this.trace = trace;
        this.thread = new Thread(() -> {
            trace.event("TASK", "role", role, "action", "START");
            try {
                result = body.call();
            } catch (Throwable t) {
                error = t;
            } finally {
                trace.event("TASK", "role", role, "action", "END", "failed", error != null);
                finished.countDown();
            }
        }, role);
        this.thread.setDaemon(true);
    }

    ScenarioTask<T> start() {
        thread.start();
        return this;
    }

    public String role() {
        return role;
    }

    public boolean isDone() {
        return finished.getCount() == 0;
    }

    /** Čeka završetak do roka; neuspeh scenarija ako istekne ili ako je telo niti bacilo izuzetak. */
    public T await(long budgetMs) throws InterruptedException {
        if (!finished.await(budgetMs, TimeUnit.MILLISECONDS)) {
            throw new ScenarioFailure("task " + role + " did not finish within " + budgetMs + " ms");
        }
        Throwable t = error;
        if (t instanceof ScenarioFailure sf) {
            throw sf;
        }
        if (t != null) {
            throw new ScenarioFailure("task " + role + " failed: " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage()), t);
        }
        return result;
    }

    void interrupt() {
        thread.interrupt();
    }
}
