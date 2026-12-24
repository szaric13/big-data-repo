package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * RETURN_ERROR (Project_Info 21.1): operacija koja nije I/O vraća konfigurisanu internu grešku, kroz ISTU produkcionu
 * granu kao stvarna neproverena greška na tom mestu. Katalog ga nudi samo tamo gde takva grana postoji.
 */
class FailpointReturnErrorTest extends FailpointTestSupport {

    private FailpointRegistry fp;

    private Engine engineWith(String hook, long memtableBytes) throws Exception {
        fp = FailpointRegistry.enabled();
        Engine engine = open(cfgAt(dataDir).withMemtableMaxBytes(memtableBytes), fp);
        fp.arm("err", Rule.of(hook, FailpointAction.RETURN_ERROR).errorCode("BOOM"));
        return engine;
    }

    @Test
    void errorBetweenForceAndApplyIsTheSameBranchAsAFailedApplyAndFailsTheEngine() throws Exception {
        Engine engine = engineWith(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, 1 << 20);

        FailpointException e = assertThrows(FailpointException.class, () -> engine.put("k", b("v")));

        assertEquals("BOOM", e.errorCode());
        assertTrue(engine.status().failed(), "durable but not applied: memory and WAL disagree, so FAILED");
        assertTrue(engine.get("k").isEmpty(), "never visible before restart");
        engine.close();
        assertEquals("v", str(open(cfgAt(dataDir)).get("k")), "the durable record returns through replay");
    }

    @Test
    void errorAfterApplyDoesNotFailTheEngineAndTheMutationStays() throws Exception {
        Engine engine = engineWith(Failpoints.MEMTABLE_AFTER_APPLY_BEFORE_RESPONSE, 1 << 20);

        assertThrows(FailpointException.class, () -> engine.put("k", b("v")));

        assertFalse(engine.status().failed());
        assertEquals("v", str(engine.get("k")), "durable and visible: the client outcome is unknown, not rolled back");
        engine.put("k2", b("v2"));
    }

    @Test
    void errorAfterTheNewWalSegmentIsTheSameBranchAsAFailedRotation() throws Exception {
        Engine engine = engineWith(Failpoints.ROTATION_AFTER_NEW_WAL_SYNC_BEFORE_SWITCH, 100);
        engine.put("a", filled(100));
        long next = engine.nextSequence();

        RotationFailedException e = assertThrows(RotationFailedException.class, () -> engine.put("b", b("x")));

        assertInstanceOf(FailpointException.class, e.getCause());
        EngineStatus s = engine.status();
        assertFalse(s.failed());
        assertEquals(1, s.active().generation(), "the old pair stays current");
        assertTrue(s.immutable().isEmpty());
        assertTrue(s.rotationNeeded());
        assertEquals(next, engine.nextSequence(), "no sequence consumed");
        engine.put("b", b("x"));                                   // maxTriggers=1: sledeći pokušaj rotira
        assertEquals(2, engine.status().active().generation());
    }

    @Test
    void errorInTheScanFailsOnlyThatScan() throws Exception {
        Engine engine = engineWith(Failpoints.SCAN_AFTER_SNAPSHOT_BEFORE_MERGE, 1 << 20);
        engine.put("k", b("v"));

        assertThrows(FailpointException.class, () -> engine.scan("a", "z", 10));

        assertEquals(1, engine.scan("a", "z", 10).size());
        assertFalse(engine.status().failed());
    }

    @Test
    void errorBeforeTheManifestIsTheSameBranchAsAFailedFlush() throws Exception {
        Engine engine = engineWith(Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST, 1 << 20);
        engine.put("k", b("v"));

        FlushFailedException e = assertThrows(FlushFailedException.class, engine::flush);

        assertInstanceOf(FailpointException.class, e.getCause());
        DataLayout l = new DataLayout(dataDir);
        assertEquals(List.of(), names(l.sstDir()), "the unpublished output is removed");
        assertEquals(0, engine.manifestForTests().generation());
        assertFalse(engine.status().failed());
        assertTrue(engine.flush().published(), "a retry succeeds");
    }

    @Test
    void errorAfterPublishingIsOnlyAHarmlessSkippedWalCleanup() throws Exception {
        Engine engine = engineWith(Failpoints.FLUSH_AFTER_MANIFEST_PUBLISH_BEFORE_WAL_DELETE, 1 << 20);
        engine.put("k", b("v"));

        assertTrue(engine.flush().published());

        DataLayout l = new DataLayout(dataDir);
        assertTrue(Files.exists(l.walFile(1)), "the covered log was not deleted");
        assertFalse(engine.status().failed());
        engine.close();
        Engine recovered = open(cfgAt(dataDir));
        assertEquals(Map.of("k", "v"), new TreeMap<>(contents(recovered)));
        assertEquals(0, recovered.status().wal().recordsReplayed(), "covered records are skipped");
        assertFalse(Files.exists(l.walFile(1)), "recovery removes the redundant log");
    }

    @Test
    void errorsAtTheCompactionPointsAreAFailedAttemptBeforeAndHarmlessAfterPublication() throws Exception {
        for (String hook : List.of(Failpoints.COMPACTION_AFTER_SELECTION_BEFORE_OUTPUT,
                Failpoints.COMPACTION_AFTER_OUTPUT_FINALIZE_BEFORE_MANIFEST)) {
            Engine engine = open(cfgAt(dataDir.resolve(hook)), fp = FailpointRegistry.enabled());
            buildFourTables(engine);
            fp.arm("err", Rule.of(hook, FailpointAction.RETURN_ERROR));
            CompactionFailedException e = assertThrows(CompactionFailedException.class, engine::compact, hook);
            assertInstanceOf(FailpointException.class, e.getCause(), hook);
            assertFalse(engine.status().failed(), hook);
            assertEquals(4, engine.status().sstableIds().size(), hook);
        }
        Engine engine = open(cfgAt(dataDir.resolve("harmless")), fp = FailpointRegistry.enabled());
        buildFourTables(engine);
        fp.arm("err", Rule.of(Failpoints.COMPACTION_AFTER_MANIFEST_PUBLISH_BEFORE_INPUT_DELETE, FailpointAction.RETURN_ERROR));
        assertTrue(engine.compact().published());
        assertFalse(engine.status().failed());
    }

    @Test
    void hooksWithoutASafeProductionBranchRefuseReturnError() {
        for (String hook : List.of(Failpoints.WAL_BEFORE_APPEND, Failpoints.ROTATION_AFTER_SWITCH_BEFORE_FLUSH,
                Failpoints.RECOVERY_AFTER_MANIFEST_LOAD, Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC)) {
            assertThrows(FailpointConfigException.class,
                    () -> FailpointRegistry.enabled().arm("t", Rule.of(hook, FailpointAction.RETURN_ERROR)), hook);
        }
    }
}
