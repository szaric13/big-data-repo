package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import dlsm.engine.FailpointRegistry.Status;
import java.nio.file.Files;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** {@code wal.after-record-prefix} (CP1 26.1): parametar {@code prefixBytes}, PAUSE/IO_ERROR nastavak, vidljivost u stanju. */
class FailpointWalPrefixTest extends FailpointTestSupport {

    private static final long FRAME = TestWal.frame(TestWal.put("k", 2, "v")).length;

    @Test
    void theStateOfTheRuleExposesTheActualFrameLengthAndTheChosenPrefix() throws Exception {
        Held held = hold(Failpoints.WAL_AFTER_RECORD_PREFIX, "p",
                Rule.of(Failpoints.WAL_AFTER_RECORD_PREFIX, FailpointAction.PAUSE).parameter("prefixBytes", 17));

        Map<String, Object> d = held.fp.state("hold").details();
        assertEquals((int) FRAME, d.get("frameLength"));
        assertEquals(17L, d.get("prefixBytes"));
        held.finish();
    }

    @Test
    void pauseWaitsAfterThePrefixAndTheRemainingAppendContinuesAfterRelease() throws Exception {
        Held held = hold(Failpoints.WAL_AFTER_RECORD_PREFIX, "p",
                Rule.of(Failpoints.WAL_AFTER_RECORD_PREFIX, FailpointAction.PAUSE).parameter("prefixBytes", 17));
        long seed = TestWal.frame(TestWal.put("seed", 1, "S")).length;
        // TRIGGERED (hold() ga je sačekao) znači da je operacija stvarno stala POSLE prefiksa: bez spavanja i trke
        assertEquals(1, held.fp.state("hold").paused());
        assertEquals(WalFormat.HEADER_LENGTH + seed + 17, Files.size(held.layout.walFile(1)), "only the prefix is in the file");
        assertFalse(held.future.isDone(), "the append is parked at the hook");

        assertTrue(held.fp.release("hold"));
        held.future.get(30, java.util.concurrent.TimeUnit.SECONDS);   // PUT je završen PRE provere veličine

        assertEquals(WalFormat.HEADER_LENGTH + seed + FRAME, Files.size(held.layout.walFile(1)), "the frame is complete");
        engines().get(0).close();
        Engine recovered = open(cfgAt(held.dir));
        assertEquals(Map.of("seed", "S", "k", "v"), new TreeMap<>(contents(recovered)));
        assertEquals(0, recovered.status().wal().truncatedTails());
    }

    @Test
    void withoutTheParameterTheDefaultPrefixIsDeterministicAndRecorded() throws Exception {
        Held held = hold(Failpoints.WAL_AFTER_RECORD_PREFIX, "p");
        Map<String, Object> d = held.fp.state("hold").details();
        assertEquals((long) Math.max(1, FRAME / 2), d.get("prefixBytes"));
        assertEquals((int) FRAME, d.get("frameLength"));
        held.finish();
    }

    @Test
    void aPrefixOutsideOneToFrameLengthMinusOneIsRejectedBeforeAnyByteIsWritten() throws Exception {
        for (long bad : new long[] {FRAME, FRAME + 5}) {
            FailpointRegistry fp = FailpointRegistry.enabled();
            Op op = prepare(Failpoints.WAL_AFTER_RECORD_PREFIX, dataDir.resolve("bad-" + bad), fp);
            fp.arm("t", Rule.of(Failpoints.WAL_AFTER_RECORD_PREFIX, FailpointAction.PAUSE).parameter("prefixBytes", bad));
            long before = Files.size(new DataLayout(dataDir.resolve("bad-" + bad)).walFile(1));

            Throwable t = outcome(op);

            assertTrue(t instanceof FailpointException fe && fe.errorCode().equals("INVALID_PREFIX_BYTES"), bad + ": " + t);
            assertEquals(before, Files.size(new DataLayout(dataDir.resolve("bad-" + bad)).walFile(1)), "nothing written");
            assertEquals(0, fp.state("t").paused(), "no orphan pause is left behind");
            assertFalse(engines().get(engines().size() - 1).status().failed(), "the engine is untouched");
        }
    }

    @Test
    void ioErrorMakesTheContinuationFailAndLeavesThePrefixForRecovery() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Op op = prepare(Failpoints.WAL_AFTER_RECORD_PREFIX, dataDir.resolve("io"), fp);
        fp.arm("t", Rule.of(Failpoints.WAL_AFTER_RECORD_PREFIX, FailpointAction.IO_ERROR).parameter("prefixBytes", 9));

        Throwable t = outcome(op);

        assertTrue(chainContains(t, InjectedIoException.class), String.valueOf(t));
        assertTrue(engines().get(0).status().failed());
        long seed = TestWal.frame(TestWal.put("seed", 1, "S")).length;
        DataLayout l = new DataLayout(dataDir.resolve("io"));
        assertEquals(WalFormat.HEADER_LENGTH + seed + 9, Files.size(l.walFile(1)), "the prefix stays");
        engines().get(0).close();
        Engine recovered = open(cfgAt(dataDir.resolve("io")));
        assertEquals(1, recovered.status().wal().truncatedTails());
        assertEquals(Map.of("seed", "S"), contents(recovered));
    }

    @Test
    void thePauseTimeoutAfterThePrefixFailsTheWritePathBecauseTheEndingIsUncertain() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Op op = prepare(Failpoints.WAL_AFTER_RECORD_PREFIX, dataDir.resolve("to"), fp);
        fp.arm("t", Rule.of(Failpoints.WAL_AFTER_RECORD_PREFIX, FailpointAction.PAUSE).pauseTimeoutMs(150));

        Throwable t = outcome(op);

        assertTrue(chainContains(t, FailpointTimeoutException.class), String.valueOf(t));
        assertTrue(engines().get(0).status().failed(), "never keep appending behind a partial frame");
        assertThrows(EngineFailedException.class, () -> engines().get(0).put("x", b("y")));
    }

    @Test
    void thePrefixParameterOnAnotherHookIsRejected() {
        assertThrows(FailpointConfigException.class, () -> FailpointRegistry.enabled().arm("t",
                Rule.of(Failpoints.WAL_BEFORE_APPEND, FailpointAction.CRASH).parameter("prefixBytes", 5)));
    }

    @Test
    void releaseAfterAPrefixPauseOfAFilteredRequestOnlyAffectsThatRequest() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine engine = open(cfgAt(dataDir), fp);
        fp.arm("t", Rule.of(Failpoints.WAL_AFTER_RECORD_PREFIX, FailpointAction.PAUSE).filter("requestId", "put-B")
                .parameter("prefixBytes", 5));
        engine.put("a", b("1"), RequestContext.unbounded("put-A"));
        CompletableFuture<Void> f = CompletableFuture.runAsync(() -> engine.put("b", b("2"), RequestContext.unbounded("put-B")));
        assertTrue(awaitStatus(fp, "t", Status.TRIGGERED, 10_000));
        assertTrue(fp.release("t"));
        f.get(10, TimeUnit.SECONDS);
        assertEquals(Map.of("a", "1", "b", "2"), new TreeMap<>(contents(engine)));
    }
}
