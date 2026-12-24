package dlsm.engine;

import java.time.Duration;

/**
 * Kontekst jednog zahteva (odeljak 9.1, korak 3; rupa S9-03c): identifikator zahteva (za failpoint filtere i
 * dijagnostiku) i rok TOG zahteva. Rok je na monotonom satu ({@link System#nanoTime()}), pa ga promena sata ne pomera.
 *
 * <p>{@link #unbounded(String)} znači "bez roka zahteva": važi samo konfigurisani {@code backpressureTimeout}. To je
 * podrazumevani rok iz konfiguracije koji koriste stari potpisi {@code put/delete} bez konteksta.
 */
public final class RequestContext {

    private final String requestId;
    private final boolean hasDeadline;
    private final long deadlineNanos;

    private RequestContext(String requestId, boolean hasDeadline, long deadlineNanos) {
        this.requestId = requestId;
        this.hasDeadline = hasDeadline;
        this.deadlineNanos = deadlineNanos;
    }

    /** Zahtev čiji rok ističe {@code timeout} od sada. Negativno trajanje je isto što i već istekao rok. */
    public static RequestContext after(String requestId, Duration timeout) {
        return new RequestContext(requestId, true, System.nanoTime() + timeout.toNanos());
    }

    /** Zahtev sa apsolutnim rokom na monotonom satu ({@link System#nanoTime()}). */
    public static RequestContext withDeadlineNanos(String requestId, long deadlineNanoTime) {
        return new RequestContext(requestId, true, deadlineNanoTime);
    }

    /** Zahtev bez sopstvenog roka: važi samo konfigurisani {@code backpressureTimeout}. */
    public static RequestContext unbounded(String requestId) {
        return new RequestContext(requestId, false, 0);
    }

    /** Identifikator zahteva; može biti {@code null} (interni i stari pozivi). */
    public String requestId() {
        return requestId;
    }

    public boolean hasDeadline() {
        return hasDeadline;
    }

    /** Preostalo vreme do roka u nanosekundama (negativno ako je istekao); samo ako {@link #hasDeadline()}. */
    public long remainingNanos() {
        if (!hasDeadline) {
            throw new IllegalStateException("the request has no deadline");
        }
        return deadlineNanos - System.nanoTime();
    }

    /** Rok na monotonom satu; samo ako {@link #hasDeadline()}. Poredi se oduzimanjem, nikad direktno. */
    long deadlineNanos() {
        return deadlineNanos;
    }

    @Override
    public String toString() {
        return "RequestContext[requestId=" + requestId + (hasDeadline ? ", deadline in " + remainingNanos() / 1_000_000 + " ms]"
                : ", no deadline]");
    }
}
