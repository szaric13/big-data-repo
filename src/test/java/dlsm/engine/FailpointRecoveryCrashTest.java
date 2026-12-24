package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CRASH na hook-ovima oporavka (CP1 §26, I2/I3/I4/I7): proces staje usred oporavka, drugi restart iz snimka mora dati
 * isto stanje bez duplih zapisa. Pravilo stiže bootstrap-om iz okruženja (kao u pravom crash testu) ili direktnim arm-om.
 */
class FailpointRecoveryCrashTest extends EngineTestSupport {

    private static final int N = 10;

    private Path live;
    private Path image;

    private EngineConfig cfg(Path dir) {
        return EngineConfig.of(dir).withAutoFlush(false);
    }

    private static String crashRule(String hook) {
        String json = "[{\"token\":\"crash\",\"name\":\"" + hook + "\",\"action\":\"CRASH\"}]";
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    /** N ključeva: prvih N/2 u SSTable-u (manifest ih zna), ostali samo u WAL-u. */
    private void populate(Path dir) throws IOException {
        Engine e = Engine.open(cfg(dir));
        for (int i = 0; i < N / 2; i++) {
            e.put("k" + i, ("v" + i).getBytes(StandardCharsets.UTF_8));
        }
        e.flush();
        for (int i = N / 2; i < N; i++) {
            e.put("k" + i, ("v" + i).getBytes(StandardCharsets.UTF_8));
        }
        e.close();
    }

    private CrashSim crashDuringOpen(String hook) {
        CrashSim sim = new CrashSim(live, image);
        FailpointRegistry fp = FailpointRegistry.enabled(sim);
        assertThrows(SimulatedCrash.class, () -> Engine.open(cfg(live),
                name -> "DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64".equals(name) ? crashRule(hook) : null, fp));
        assertEquals(hook, sim.crashedAt);
        return sim;
    }

    private long assertCompleteState(Engine engine) {
        for (int i = 0; i < N; i++) {
            assertEquals("v" + i, new String(engine.get("k" + i).orElseThrow(), StandardCharsets.UTF_8));
        }
        assertEquals(N, engine.scan("k", "l", 1000).size(), "exactly N live keys: no duplicates, nothing lost");
        return engine.status().wal().recordsReplayed();
    }

    private void assertTwoRestartsAreEqual() throws IOException {
        Engine first = Engine.open(cfg(image));
        long replayed1 = assertCompleteState(first);
        first.put("after", new byte[] {1});                          // sekvenca ide dalje bez sudara
        first.close();
        Engine second = Engine.open(cfg(image));
        try {
            long replayed2 = assertCompleteState(second);
            assertEquals(replayed1 + 1, replayed2, "the second restart replays each record exactly once");
            assertTrue(second.get("after").isPresent());
        } finally {
            second.close();
        }
    }

    @Test
    void crashAfterManifestLoadLeavesAnIdenticallyRecoverableDatabase() throws Exception {
        live = dataDir.resolve("live");
        image = dataDir.resolve("image");
        populate(live);
        crashDuringOpen(Failpoints.RECOVERY_AFTER_MANIFEST_LOAD);
        assertTwoRestartsAreEqual();
    }

    @Test
    void crashAfterWalReplayBeforeReadyLeavesAnIdenticallyRecoverableDatabase() throws Exception {
        live = dataDir.resolve("live");
        image = dataDir.resolve("image");
        populate(live);
        crashDuringOpen(Failpoints.RECOVERY_AFTER_WAL_REPLAY_BEFORE_READY);
        assertTwoRestartsAreEqual();
    }

    @Test
    void crashAfterWalTailTruncateKeepsEveryCompleteRecordAndNeedsNoSecondTruncation() throws Exception {
        live = dataDir.resolve("live");
        image = dataDir.resolve("image");
        populate(live);
        List<Long> ids = TestWal.ids(live);
        Path last = TestWal.file(live, ids.get(ids.size() - 1));
        byte[] partial = TestWal.frame(TestWal.put("zz", 9_999, "torn"));
        TestWal.append(last, Arrays.copyOf(partial, partial.length - 5));
        long tornSize = Files.size(last);

        crashDuringOpen(Failpoints.RECOVERY_AFTER_WAL_TAIL_TRUNCATE);

        Path imageLast = TestWal.file(image, ids.get(ids.size() - 1));
        assertTrue(Files.size(imageLast) < tornSize, "the snapshot already contains the forced truncation");
        Engine first = Engine.open(cfg(image));
        try {
            assertEquals(0, first.status().wal().truncatedTails(), "nothing left to truncate after the crash");
            assertFalse(first.get("zz").isPresent());
            assertCompleteState(first);
        } finally {
            first.close();
        }
        assertTwoRestartsAreEqual();
    }

    @Test
    void aDirectlyArmedCrashRuleBehavesTheSameAsTheBootstrapOne() throws Exception {
        live = dataDir.resolve("live");
        image = dataDir.resolve("image");
        populate(live);
        CrashSim sim = new CrashSim(live, image);
        FailpointRegistry fp = FailpointRegistry.enabled(sim);
        fp.arm("c", FailpointRegistry.Rule.of(Failpoints.RECOVERY_AFTER_MANIFEST_LOAD, FailpointAction.CRASH));
        assertThrows(SimulatedCrash.class, () -> Engine.open(cfg(live), WalChannelDecorator.IDENTITY,
                DurableIo.SYSTEM, fp));
        assertEquals(FailpointRegistry.Status.TRIGGERED, fp.state("c").status());
        assertTwoRestartsAreEqual();
    }
}
