package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Mašina stanja tokom rada (odeljak 22): dozvoljeni prelazi, vidljivost u statusu, FAILED je završno. */
class StateMachineTest extends EngineTestSupport {

    @Test
    void theTransitionTableIsExactlyTheDiagramOfSection22() {
        Set<String> allowed = Set.of("RECOVERING>SERVING", "RECOVERING>FAILED", "SERVING>BACKPRESSURED",
                "SERVING>FAILED", "BACKPRESSURED>SERVING", "BACKPRESSURED>FAILED");
        for (EngineState from : EngineState.values()) {
            for (EngineState to : EngineState.values()) {
                assertEquals(allowed.contains(from + ">" + to), from.canTransitionTo(to), from + " -> " + to);
            }
        }
        assertEquals(EnumSet.noneOf(EngineState.class).size(),
                java.util.Arrays.stream(EngineState.values()).filter(EngineState.FAILED::canTransitionTo).count(),
                "no arrow leaves FAILED: only a process restart helps");
    }

    @Test
    void servingAndBackpressuredAreModesOfTheCommonReadyLifecycleValue() {
        assertEquals(EngineState.Lifecycle.RECOVERING, EngineState.RECOVERING.lifecycle());
        assertEquals(EngineState.Lifecycle.READY, EngineState.SERVING.lifecycle());
        assertEquals(EngineState.Lifecycle.READY, EngineState.BACKPRESSURED.lifecycle());
        assertEquals(EngineState.Lifecycle.FAILED, EngineState.FAILED.lifecycle());
    }

    @Test
    void anOpenedEngineHasPassedRecoveryAndIsServing() throws Exception {
        Engine engine = open();
        EngineStatus status = engine.status();
        assertEquals(EngineState.SERVING, status.state());
        assertEquals(EngineState.Lifecycle.READY, status.lifecycle());
        assertFalse(status.writeBackpressure());
        assertFalse(status.failed());
    }

    @Test
    void anEngineWhoseSequenceSpaceIsExhaustedNeverBecomesReady() throws Exception {
        Engine engine = open();
        engine.put("a", b("x"));
        engine.close();
        // trajni zapis sa najvećim mogućim brojem: sledeći broj bi se prelio, pa FAILED već pri pokretanju
        java.nio.file.Files.write(TestWal.file(dataDir, 5),
                TestWal.segment(5, TestWal.put("max", Long.MAX_VALUE, "v")));
        Engine failed = open();
        assertEquals(EngineState.FAILED, failed.status().state());
        assertEquals(EngineState.Lifecycle.FAILED, failed.status().lifecycle());
        assertThrows(EngineFailedException.class, () -> failed.put("b", b("y")));
    }

    @Test
    void backpressureIsEnteredWhenAWriterMustWaitAndLeftWhenAFlushPublishes() throws Exception {
        Engine engine = open(config().withMemtableMaxBytes(200).withBackpressureTimeout(Duration.ofSeconds(30)));
        String big = "x".repeat(170);
        engine.put("k1", b(big));
        engine.put("k2", b(big));                           // k1 je nepromenljiva, k2 je puna aktivna
        assertEquals(EngineState.SERVING, engine.status().state(), "no writer waits yet");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> blocked = pool.submit(() -> engine.put("k3", b(big)));
            assertTrue(await(() -> engine.status().state() == EngineState.BACKPRESSURED, 10_000));
            EngineStatus status = engine.status();
            assertTrue(status.writeBackpressure());
            assertEquals(EngineState.Lifecycle.READY, status.lifecycle(), "still READY: reads and health stay up");
            assertEquals(1, status.writersWaiting());
            assertEquals(big, new String(engine.get("k2").orElseThrow()), "reads are served in BACKPRESSURED");

            engine.flush();                                  // BACKPRESSURED -> SERVING: flush objavljuje
            blocked.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(EngineState.SERVING, engine.status().state());
        assertFalse(engine.status().writeBackpressure());
    }

    @Test
    void aFatalStorageFailureIsTerminalForTheProcessAndReadsStillWork() throws Exception {
        FaultIo io = new FaultIo();
        Engine engine = open(config(), io);
        engine.put("a", b("1"));
        io.failOn = "forceDir:lsm"::equals;
        assertThrows(EngineFailedException.class, engine::flush);

        assertEquals(EngineState.FAILED, engine.status().state());
        assertEquals(EngineState.Lifecycle.FAILED, engine.status().lifecycle());
        assertThrows(EngineFailedException.class, () -> engine.put("b", b("2")));
        assertThrows(EngineFailedException.class, engine::flush, "even maintenance is refused in FAILED");
        assertEquals("1", new String(engine.get("a").orElseThrow()), "documented policy: confirmed reads stay allowed");
        io.failOn = label -> false;
        assertThrows(EngineFailedException.class, () -> engine.put("c", b("3")), "FAILED never returns to SERVING");
        assertEquals(EngineState.FAILED, engine.status().state());
    }
}
