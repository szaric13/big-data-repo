package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * CRASH (CP1 26.1, 26.4): proces staje na imenovanoj granici, pre B. Simulacija: zamenjivi crasher pravi snimak diska
 * u tom trenutku i prekida operaciju; restart nad snimkom mora dati dozvoljeno stanje. Pravi {@code Runtime.halt}
 * dokazuje {@code FailpointRegistryTest#theProductionCrasherHaltsWithoutShutdownHooks}.
 * Hook-ovi oporavka (recovery.*) su u Fazi 2.
 */
class FailpointCrashTest extends FailpointTestSupport {

    static java.util.stream.Stream<String> nonRecoveryNames() {
        return FailpointRegistryTest.SPEC_NAMES.stream().filter(n -> !n.startsWith("recovery."));
    }

    /** Naoružava CRASH, izvršava operaciju do simuliranog pada i vraća snimak diska. */
    private CrashSim crashAt(String hook, Rule rule) throws Exception {
        Path live = dataDir.resolve("live");
        Path image = dataDir.resolve("image");
        CrashSim crash = new CrashSim(live, image);
        FailpointRegistry fp = FailpointRegistry.enabled(crash);
        Op op = prepare(hook, live, fp);
        fp.arm("boom", rule);
        Throwable t = outcome(op);
        assertTrue(t instanceof SimulatedCrash || chainContains(t, SimulatedCrash.class), hook + ": " + t);
        assertEquals(hook, crash.crashedAt);
        assertEquals(FailpointRegistry.Status.TRIGGERED, fp.state("boom").status());
        return crash;
    }

    private Engine restart(Path image) throws Exception {
        return open(cfgAt(image));
    }

    @ParameterizedTest
    @MethodSource("nonRecoveryNames")
    void everyHookCrashesAtItsBoundaryAndRestartYieldsAnAllowedState(String hook) throws Exception {
        CrashSim crash = crashAt(hook, Rule.of(hook, FailpointAction.CRASH));

        for (int pass = 1; pass <= 2; pass++) {                 // I6: ponovljen oporavak daje isto stanje
            Engine recovered = restart(crash.image());
            Map<String, String> c = contents(recovered);
            String where = hook + " restart #" + pass;
            if (hook.startsWith("compaction.")) {
                assertEquals(Map.of("alpha", "A4", "beta", "B3", "epsilon", "E1"), new TreeMap<>(c), where);
            } else {
                // potvrđeni zapisi nikad ne nestaju (seed / "a"); nepotvrđeni "k" sme biti prisutan ili odsutan
                String confirmed = hook.startsWith("rotation.") ? "a" : "seed";
                if (!hook.startsWith("scan.") && !hook.startsWith("sstable.") && !hook.startsWith("manifest.")
                        && !hook.startsWith("flush.")) {
                    assertTrue(c.containsKey(confirmed), where + ": " + c);
                }
                if (c.containsKey("k")) {
                    assertEquals("v", c.get("k"), where);
                }
            }
            DataLayout l = new DataLayout(crash.image());
            assertEquals(List.of(), names(l.tmpDir()), where + ": temporary files are cleaned");
            recovered.close();
        }
    }

    // ---------- tačna stanja za obavezne tačke ----------

    @Test
    void crashAtWalBeforeAppendLeavesAllEarlierStateValidAndTheNewMutationAbsent() throws Exception {
        CrashSim crash = crashAt(Failpoints.WAL_BEFORE_APPEND, Rule.of(Failpoints.WAL_BEFORE_APPEND, FailpointAction.CRASH));
        long seedFrame = TestWal.frame(TestWal.put("seed", 1, "S")).length;
        assertEquals(WalFormat.HEADER_LENGTH + seedFrame, Files.size(new DataLayout(crash.image()).walFile(1)));

        Engine recovered = restart(crash.image());

        assertEquals(Map.of("seed", "S"), contents(recovered));
        assertNull(str(recovered.get("k")));
        assertEquals(0, recovered.status().wal().truncatedTails());
    }

    @Test
    void crashAtWalAfterRecordPrefixLeavesAStrictPrefixThatRecoveryTruncatesKeepingEarlierFrames() throws Exception {
        Rule rule = Rule.of(Failpoints.WAL_AFTER_RECORD_PREFIX, FailpointAction.CRASH).parameter("prefixBytes", 17);
        CrashSim crash = crashAt(Failpoints.WAL_AFTER_RECORD_PREFIX, rule);
        long seedFrame = TestWal.frame(TestWal.put("seed", 1, "S")).length;
        DataLayout l = new DataLayout(crash.image());
        assertEquals(WalFormat.HEADER_LENGTH + seedFrame + 17, Files.size(l.walFile(1)), "exactly the chosen prefix");

        Engine first = restart(crash.image());
        assertEquals(Map.of("seed", "S"), contents(first), "the earlier frame is preserved, the partial one is dropped");
        assertEquals(1, first.status().wal().truncatedTails());
        assertEquals(WalFormat.HEADER_LENGTH + seedFrame, Files.size(l.walFile(1)), "truncated to the exact previous boundary");
        first.put("after", b("ok"));
        first.close();

        Engine second = restart(crash.image());
        assertEquals(Map.of("seed", "S", "after", "ok"), new TreeMap<>(contents(second)), "idempotent, nothing doubled");
        assertEquals(0, second.status().wal().truncatedTails());
    }

    @Test
    void crashAtWalAfterSyncBeforeMemtableIsRepairedByReplayBecauseTheMemtableIsNotTheSourceOfTruth() throws Exception {
        CrashSim crash = crashAt(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE,
                Rule.of(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, FailpointAction.CRASH));

        Engine recovered = restart(crash.image());

        assertEquals(Map.of("seed", "S", "k", "v"), new TreeMap<>(contents(recovered)), "the durable record is re-applied");
        assertEquals(2, recovered.status().wal().recordsReplayed());
    }

    @Test
    void crashAtMemtableAfterApplyBeforeResponseKeepsTheMutationTheClientNeverLearnedAbout() throws Exception {
        CrashSim crash = crashAt(Failpoints.MEMTABLE_AFTER_APPLY_BEFORE_RESPONSE,
                Rule.of(Failpoints.MEMTABLE_AFTER_APPLY_BEFORE_RESPONSE, FailpointAction.CRASH));

        Engine recovered = restart(crash.image());

        assertEquals("v", str(recovered.get("k")), "durable and visible: not rolled back; the client outcome is unknown");
    }

    @Test
    void crashAtRotationAfterSwitchBeforeFlushIsRebuiltFromBothWalGenerations() throws Exception {
        CrashSim crash = crashAt(Failpoints.ROTATION_AFTER_SWITCH_BEFORE_FLUSH,
                Rule.of(Failpoints.ROTATION_AFTER_SWITCH_BEFORE_FLUSH, FailpointAction.CRASH));
        DataLayout l = new DataLayout(crash.image());
        assertEquals(List.of(1L, 2L), l.walIds());
        assertEquals(List.of(), names(l.sstDir()));

        Engine recovered = restart(crash.image());

        assertEquals("a", recovered.scan("a", "b", 10).get(0).key(), "the frozen generation survives via WAL replay");
        assertNull(str(recovered.get("k")), "the mutation that triggered the rotation never reached the WAL");
        assertEquals(1, recovered.status().wal().recordsReplayed());
    }

    @Test
    void crashAtFlushAfterSstableFinalizeBeforeManifestTreatsTheTableAsAnOrphanAndReplaysTheWal() throws Exception {
        CrashSim crash = crashAt(Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST,
                Rule.of(Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST, FailpointAction.CRASH));
        DataLayout l = new DataLayout(crash.image());
        assertEquals(sstNames(1), names(l.sstDir()), "the final table exists before recovery");
        assertEquals(0, ManifestStore.load(l).sstables().size());

        Engine recovered = restart(crash.image());

        assertEquals(List.of(), names(l.sstDir()), "the orphan is removed, not trusted as current");
        assertEquals(List.of(), recovered.status().sstableIds());
        assertEquals("v", str(recovered.get("k")), "the old WAL is re-applied");
    }

    @Test
    void crashAtFlushAfterManifestPublishBeforeWalDeleteSkipsCoveredRecordsAndCleansTheLogWithoutChangingContent() throws Exception {
        CrashSim crash = crashAt(Failpoints.FLUSH_AFTER_MANIFEST_PUBLISH_BEFORE_WAL_DELETE,
                Rule.of(Failpoints.FLUSH_AFTER_MANIFEST_PUBLISH_BEFORE_WAL_DELETE, FailpointAction.CRASH));
        DataLayout l = new DataLayout(crash.image());
        assertEquals(1, ManifestStore.load(l).sstables().size());
        assertTrue(Files.exists(l.walFile(1)), "the covered WAL is still there");

        for (int pass = 1; pass <= 2; pass++) {
            Engine recovered = restart(crash.image());
            assertEquals(List.of(1L), recovered.status().sstableIds());
            assertEquals(Map.of("k", "v"), contents(recovered), "pass " + pass + ": content unchanged, no duplicate");
            assertEquals(0, recovered.status().wal().recordsReplayed(), "covered records are skipped, not re-applied");
            assertFalse(Files.exists(l.walFile(1)), "the redundant log is cleaned");
            recovered.close();
        }
    }

    @Test
    void crashAtSstableAndManifestBoundariesNeverLoseTheConfirmedWrite() throws Exception {
        for (String hook : List.of(Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC, Failpoints.SSTABLE_AFTER_SYNC_BEFORE_RENAME,
                Failpoints.SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME,
                Failpoints.MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC)) {
            Path live = dataDir.resolve("live-" + hook);
            Path image = dataDir.resolve("image-" + hook);
            CrashSim crash = new CrashSim(live, image);
            FailpointRegistry fp = FailpointRegistry.enabled(crash);
            Op op = prepare(hook, live, fp);
            fp.arm("boom", Rule.of(hook, FailpointAction.CRASH));
            Throwable t = outcome(op);
            assertTrue(chainContains(t, SimulatedCrash.class), hook + ": " + t);
            assertEquals(hook, crash.crashedAt);

            DataLayout l = new DataLayout(image);
            boolean newManifestVisible = hook.equals(Failpoints.MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC);
            assertEquals(newManifestVisible ? 1 : 0, ManifestStore.load(l).sstables().size(), hook);

            Engine recovered = open(cfgAt(image));
            assertEquals(Map.of("k", "v"), contents(recovered), hook + ": confirmed write kept, nothing duplicated");
            assertEquals(newManifestVisible ? List.of(1L) : List.of(), recovered.status().sstableIds(), hook);
            assertEquals(newManifestVisible ? sstNames(1) : List.of(), names(l.sstDir()), hook);
        }
    }

    @Test
    void crashAtRotationAfterNewWalSyncBeforeSwitchLeavesAnExtraEmptySegmentThatRecoveryClassifiesWithoutLoss() throws Exception {
        CrashSim crash = crashAt(Failpoints.ROTATION_AFTER_NEW_WAL_SYNC_BEFORE_SWITCH,
                Rule.of(Failpoints.ROTATION_AFTER_NEW_WAL_SYNC_BEFORE_SWITCH, FailpointAction.CRASH));
        DataLayout l = new DataLayout(crash.image());
        assertEquals(List.of(1L, 2L), l.walIds());

        Engine recovered = restart(crash.image());

        assertEquals(Map.of("a", new String(filled(100))), contents(recovered), "the old generation is neither lost nor duplicated");
        assertEquals(1, recovered.status().wal().recordsReplayed());
    }

    @Test
    void crashAtScanAfterSnapshotChangesNothingOnDisk() throws Exception {
        CrashSim crash = crashAt(Failpoints.SCAN_AFTER_SNAPSHOT_BEFORE_MERGE,
                Rule.of(Failpoints.SCAN_AFTER_SNAPSHOT_BEFORE_MERGE, FailpointAction.CRASH));
        Engine recovered = restart(crash.image());
        assertEquals(Map.of("k", "v"), contents(recovered));
    }
}
