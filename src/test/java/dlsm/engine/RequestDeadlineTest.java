package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Rok po zahtevu (odeljak 9.1, korak 3; rupa S9-03c): backpressure čeka najviše do roka KONKRETNOG zahteva
 * (min sa konfigurisanim {@code backpressureTimeout}) i vraća {@link DeadlineExceededException} (HTTP: 504).
 */
class RequestDeadlineTest extends EngineTestSupport {

    /** Imutabilna {a}, aktivna {b}, rotacija opet potrebna: sledeći pisac čeka backpressure. */
    private Engine blockedEngine(Duration configured) throws Exception {
        Engine engine = open(config().withMemtableMaxBytes(100).withBackpressureTimeout(configured));
        engine.put("a", filled(100));
        engine.put("b", filled(100));
        assertTrue(engine.status().rotationNeeded());
        assertTrue(engine.status().immutable().isPresent());
        return engine;
    }

    private static CompletableFuture<Void> asyncPut(Engine engine, String key, RequestContext ctx) {
        return CompletableFuture.runAsync(() -> engine.put(key, filled(10), ctx));
    }

    @Test
    void aWaitingWriterSucceedsWhenBackpressureIsRemovedWellBeforeItsDeadline() throws Exception {
        Engine engine = blockedEngine(Duration.ofSeconds(60));
        CompletableFuture<Void> writer = asyncPut(engine, "c", RequestContext.after("req-ok", Duration.ofSeconds(30)));
        assertTrue(await(() -> engine.status().writersWaiting() == 1, 10_000), "the writer is waiting");

        engine.removeImmutableForTests();

        writer.get(10, TimeUnit.SECONDS);
        assertArrayEquals(filled(10), engine.get("c").orElseThrow());
        assertEquals(0, engine.status().backpressureTimeouts());
    }

    @Test
    void aWriterGetsDeadlineExceededWhenItsDeadlineExpiresAndNothingIsTouched() throws Exception {
        Engine engine = blockedEngine(Duration.ofSeconds(60));   // konfigurisani rok je daleko
        long appends = engine.status().wal().appendAttempts();
        long nextSequence = engine.nextSequence();
        long start = System.nanoTime();

        DeadlineExceededException e = assertThrows(DeadlineExceededException.class,
                () -> engine.put("c", filled(10), RequestContext.after("req-late", Duration.ofMillis(200))));

        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(waitedMs >= 150, "it really waited for the request deadline, not less: " + waitedMs);
        assertTrue(waitedMs < 10_000, "and did not wait for the configured 60 s: " + waitedMs);
        assertInstanceOf(BackpressureTimeoutException.class, e, "older callers that catch the base type still work");
        EngineStatus s = engine.status();
        assertFalse(s.failed());
        assertEquals(1, s.backpressureTimeouts());
        assertEquals(0, s.writersWaiting());
        assertEquals(appends, s.wal().appendAttempts(), "WAL untouched");
        assertEquals(nextSequence, engine.nextSequence(), "no sequence consumed");
        assertTrue(engine.get("c").isEmpty());
    }

    @Test
    void deleteHonoursTheRequestDeadlineToo() throws Exception {
        Engine engine = blockedEngine(Duration.ofSeconds(60));
        assertThrows(DeadlineExceededException.class,
                () -> engine.delete("c", RequestContext.after("req-del", Duration.ofMillis(100))));
        assertFalse(engine.status().failed());
    }

    @Test
    void oneRequestsDeadlineDoesNotAffectAnotherWaitingRequest() throws Exception {
        Engine engine = blockedEngine(Duration.ofSeconds(60));
        CompletableFuture<Void> shortOne = asyncPut(engine, "s", RequestContext.after("req-short", Duration.ofMillis(200)));
        CompletableFuture<Void> longOne = asyncPut(engine, "l", RequestContext.after("req-long", Duration.ofSeconds(60)));
        CompletableFuture<Void> noDeadline = asyncPut(engine, "n", RequestContext.unbounded("req-none"));

        ExecutionException ee = assertThrows(ExecutionException.class, () -> shortOne.get(10, TimeUnit.SECONDS));
        assertInstanceOf(DeadlineExceededException.class, ee.getCause());
        assertFalse(longOne.isDone(), "the other request keeps waiting after the first one expired");
        assertFalse(noDeadline.isDone());

        engine.removeImmutableForTests();   // oslobađa jedno rotiranje; zatim ponovo blokira ostale dok se ne ukloni opet
        for (int i = 0; i < 50 && !(longOne.isDone() && noDeadline.isDone()); i++) {
            await(() -> engine.isRotationNeeded() && engine.immutableTableForTests() != null
                    || (longOne.isDone() && noDeadline.isDone()), 2_000);
            if (!(longOne.isDone() && noDeadline.isDone()) && engine.immutableTableForTests() != null) {
                engine.removeImmutableForTests();
            }
        }
        longOne.get(10, TimeUnit.SECONDS);
        noDeadline.get(10, TimeUnit.SECONDS);
        assertArrayEquals(filled(10), engine.get("l").orElseThrow());
        assertArrayEquals(filled(10), engine.get("n").orElseThrow());
        assertTrue(engine.get("s").isEmpty(), "the expired request left nothing behind");
    }

    @Test
    void theConfiguredTimeoutStillBoundsTheWaitWhenItIsShorterThanTheRequestDeadline() throws Exception {
        Engine engine = blockedEngine(Duration.ofMillis(150));
        long start = System.nanoTime();

        BackpressureTimeoutException e = assertThrows(BackpressureTimeoutException.class,
                () -> engine.put("c", filled(10), RequestContext.after("req-far", Duration.ofSeconds(60))));

        assertFalse(e instanceof DeadlineExceededException, "the request deadline was not what expired");
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 10_000);
    }

    @Test
    void theOldSignaturesKeepTheConfiguredTimeoutAsTheirDefaultDeadline() throws Exception {
        Engine engine = blockedEngine(Duration.ofMillis(150));
        assertThrows(BackpressureTimeoutException.class, () -> engine.put("c", filled(10)));
        assertThrows(BackpressureTimeoutException.class, () -> engine.delete("c"));
    }

    @Test
    void anExpiredDeadlineDoesNotRejectAWriteThatNeedsNoWaiting() throws Exception {
        Engine engine = open();
        engine.put("a", filled(10), RequestContext.after("req-expired", Duration.ofMillis(-5)));
        assertArrayEquals(filled(10), engine.get("a").orElseThrow());
    }
}
