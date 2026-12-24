package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Strukturirani logovi i dijagnostika oštećenja (odeljak 27): proveravaju se POLJA, nikad slobodan tekst. */
class ObservabilityTest extends FailpointTestSupport {

    private static final String SECRET_VALUE = "SECRET-VALUE-9f3a";
    private final List<StructuredLog.Event> events = new CopyOnWriteArrayList<>();
    private AutoCloseable registration;

    @BeforeEach
    void capture() {
        registration = StructuredLog.addSink(events::add);
    }

    @AfterEach
    void release() throws Exception {
        registration.close();
    }

    private List<StructuredLog.Event> named(String event) {
        return events.stream().filter(e -> e.event().equals(event)).collect(Collectors.toList());
    }

    private StructuredLog.Event only(String event) {
        List<StructuredLog.Event> found = named(event);
        assertEquals(1, found.size(), event + " events: " + found);
        return found.get(0);
    }

    private EngineConfig node(String id) {
        return config().withNodeId(id);
    }

    // ---------- polja zapisa ----------

    @Test
    void everyEventCarriesTheNodeAndTheLifecycleAndTheFieldsOfItsBoundary() throws Exception {
        Engine e = open(node("node-obs-1"));
        e.put("a", b("1"));
        e.put("b", b("2"));
        e.flush();
        e.put("c", b("3"));
        e.flush();
        e.compact();

        StructuredLog.Event opened = only("engine.opened");
        assertEquals("node-obs-1", opened.get("nodeId"));
        assertEquals("READY", opened.get("lifecycle"), "the record is written after the transition to SERVING");
        assertEquals(0L, opened.get("manifestGeneration"));
        assertNotNull(opened.get("walSegment"));

        List<StructuredLog.Event> flushes = named("flush.published");
        assertEquals(2, flushes.size());
        StructuredLog.Event f = flushes.get(0);
        assertEquals("FLUSH", f.get("operation"));
        assertEquals("PUBLISH_MANIFEST", f.get("maintenancePhase"));
        assertEquals(1L, f.get("sstableId"));
        assertEquals(1L, f.get("manifestGeneration"));
        assertEquals(2L, f.get("sequence"), "flushed through sequence 2");
        assertEquals("READY", f.get("lifecycle"));
        assertEquals("node-obs-1", f.get("nodeId"));

        StructuredLog.Event c = only("compaction.published");
        assertEquals("COMPACTION", c.get("operation"));
        assertEquals("RETIRE_INPUTS", c.get("maintenancePhase"));
        assertEquals(3L, c.get("sstableId"));
        assertEquals("[1, 2]", c.get("inputTableIds"));
        assertEquals(3L, c.get("manifestGeneration"));
        assertEquals(3L, c.get("sequence"));

        StructuredLog.Event change = named("lifecycle.changed").get(0);
        assertEquals("RECOVERING", change.get("from"));
        assertEquals("SERVING", change.get("to"));
        assertEquals("READY", change.get("toLifecycle"));
    }

    @Test
    void aRotationAndAFatalFailureAreLoggedWithTheirIdsAndTheErrorCode() throws Exception {
        FaultIo io = new FaultIo();
        Engine e = open(node("node-obs-2").withMemtableMaxBytes(60), io);
        e.put("a", b("1234567890123456789012345678901234567890"));
        e.put("b", b("1234567890123456789012345678901234567890"));
        StructuredLog.Event rotation = only("rotation.completed");
        assertEquals("ROTATION", rotation.get("operation"));
        assertEquals(1L, rotation.get("walSegment"));
        assertEquals(2L, rotation.get("newWalSegment"));

        e.flush();
        io.failOn = "forceDir:lsm"::equals;
        e.put("c", b("x"));
        assertThrows(EngineFailedException.class, e::flush);
        StructuredLog.Event failed = only("engine.failed");
        assertEquals("MANIFEST_PUBLISH_AMBIGUOUS", failed.get("errorCode"));
        assertEquals("node-obs-2", failed.get("nodeId"));
        assertEquals("READY", failed.get("lifecycle"), "the record is written just before the transition");
        assertNotNull(failed.get("cause"), "the error cause is a field of the record");
        assertEquals("FAILED", named("lifecycle.changed").stream()
                .filter(x -> "FAILED".equals(x.get("to"))).findFirst().orElseThrow().get("toLifecycle"));
    }

    @Test
    void noRecordEverContainsAValueOrAKeyOfTheUser() throws Exception {
        FaultIo io = new FaultIo();
        Engine e = open(node("node-obs-3").withMemtableMaxBytes(80).withAutoFlush(true), io);
        for (int i = 0; i < 6; i++) {
            e.put("secret-key-" + i, b(SECRET_VALUE + i));
        }
        e.delete("secret-key-1");
        e.scan("a", "z", 10);
        e.flush();
        e.compact();
        io.failOn = "forceDir:lsm"::equals;
        e.put("secret-key-9", b(SECRET_VALUE));
        assertThrows(EngineFailedException.class, e::flush);
        e.close();
        assertFalse(events.isEmpty());
        for (StructuredLog.Event ev : events) {
            String json = ev.toJson();
            assertFalse(json.contains(SECRET_VALUE), "value leaked into " + json);
            assertFalse(json.contains("secret-key"), "key leaked into " + json);
        }
    }

    @Test
    void eachRecordIsOneJsonLineWithTheEventNameFirst() {
        StructuredLog.emit(System.Logger.Level.INFO, "x.y", "nodeId", "n", "offset", 5L, "note", "a\"b\nc", "none", null);
        StructuredLog.Event ev = events.get(events.size() - 1);
        assertEquals("{\"event\":\"x.y\",\"nodeId\":\"n\",\"offset\":5,\"note\":\"a\\\"b\\nc\",\"none\":null}", ev.toJson());
        assertFalse(ev.toJson().contains("\n"));
    }

    // ---------- failpoint-i u logu ----------

    @Test
    void aTriggeredFailpointIsLoggedWithItsNameAndActionAndTheHookContext() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(node("node-obs-4"), fp);
        fp.arm("t", Rule.of(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, FailpointAction.RETURN_ERROR));
        assertThrows(RuntimeException.class, () -> e.put("k", b("v"), RequestContext.unbounded("req-7")));
        StructuredLog.Event ev = only("failpoint.triggered");
        assertEquals(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, ev.get("failpoint"));
        assertEquals("RETURN_ERROR", ev.get("failpointAction"));
        assertEquals("node-obs-4", ev.get("nodeId"));
        assertEquals("req-7", ev.get("requestId"));
        assertEquals(1L, ev.get("sequence"));
        assertEquals(0L, ev.get("partitionId"));
        assertEquals(0L, ev.get("epoch"));
    }

    // ---------- oštećenja: kategorija, fajl, pomeraj ----------

    private Path threeRecordsClosed() throws Exception {
        Engine e = open();
        e.put("k1", b("aaaaaaaaaa"));
        e.put("k2", b("bbbbbbbbbb"));
        e.put("k3", b("cccccccccc"));
        e.close();
        return TestWal.file(dataDir, 1);
    }

    private static final long R2 = 24 + 42;   // zaglavlje 24 bajta, okviri od po 42

    @Test
    void aWalChecksumMismatchNamesTheCategoryTheFileAndTheFrameOffset() throws Exception {
        Path wal = threeRecordsClosed();
        TestWal.flipByte(wal, R2 + 30);
        WalCorruptionException ex = assertThrows(WalCorruptionException.class, () -> open());
        assertEquals(CorruptionCategory.CHECKSUM, ex.category());
        assertEquals(wal.getFileName().toString(), ex.file());
        assertEquals(R2, ex.offset());
    }

    @Test
    void aWalFramingFailureNamesItsCategoryAndOffset() throws Exception {
        Path wal = threeRecordsClosed();
        TestWal.flipByte(wal, R2 + 1);
        WalCorruptionException ex = assertThrows(WalCorruptionException.class, () -> open());
        assertEquals(CorruptionCategory.FRAMING, ex.category());
        assertEquals(wal.getFileName().toString(), ex.file());
        assertEquals(R2, ex.offset());
    }

    @Test
    void aBrokenWalHeaderIsFormatCorruptionAtOffsetZero() throws Exception {
        Path wal = threeRecordsClosed();
        TestWal.flipByte(wal, 0);
        WalCorruptionException ex = assertThrows(WalCorruptionException.class, () -> open());
        assertEquals(CorruptionCategory.FORMAT, ex.category());
        assertEquals(0L, ex.offset());
        assertEquals(wal.getFileName().toString(), ex.file());
    }

    @Test
    void aCorruptSstableIsReportedWithItsCategoryFileAndBlockOffsetUnderTheManifestError() throws Exception {
        Engine e = open();
        e.put("a", b("1"));
        e.flush();
        e.close();
        Path sst = new DataLayout(dataDir).sstFile(1);
        TestWal.flipByte(sst, 30);     // unutar prvog bloka podataka (posle zaglavlja od 24 bajta)
        ManifestException ex = assertThrows(ManifestException.class, () -> open());
        assertEquals(CorruptionCategory.MANIFEST_REFERENCE, ex.category());
        CorruptionInfo root = CorruptionInfo.find(ex);
        assertTrue(root instanceof SSTableCorruptionException);
        assertEquals(CorruptionCategory.CHECKSUM, root.category());
        assertEquals(sst.getFileName().toString(), root.file());
        assertEquals(24L, root.offset(), "the data block starts right after the 24-byte header");
    }

    @Test
    void anInvalidManifestIsManifestInvalidWithItsFile() throws Exception {
        Engine e = open();
        e.put("a", b("1"));
        e.flush();
        e.close();
        Files.writeString(new DataLayout(dataDir).manifest(), "{ not json");
        ManifestException ex = assertThrows(ManifestException.class, () -> open());
        assertEquals(CorruptionCategory.MANIFEST_INVALID, ex.category());
        assertEquals("MANIFEST.json", ex.file());
        assertEquals(-1L, ex.offset());
    }

    // ---------- neuspelo pokretanje: FAILED bez KV saobraćaja ----------

    @Test
    void aFailedStartupYieldsAFailedStatusWithDiagnosticsAndNoEngineToServeTraffic() throws Exception {
        Path wal = threeRecordsClosed();
        TestWal.flipByte(wal, R2 + 30);
        StartupResult r = Engine.openOrFailed(config());

        assertFalse(r.ready());
        assertNull(r.engine(), "there is no engine object, so no KV request can ever be served");
        assertEquals(EngineState.Lifecycle.FAILED, r.nodeStatus().lifecycle());
        assertEquals(config().nodeId(), r.nodeStatus().nodeId());
        assertFalse(r.nodeStatus().partitions().get(0).ready());
        assertEquals("WAL_CORRUPT", r.lastFatalError().code());
        assertTrue(r.lastFatalError().message().contains(wal.getFileName().toString()));
        assertEquals("CHECKSUM", r.diagnostics().category());
        assertEquals(wal.getFileName().toString(), r.diagnostics().file());
        assertEquals(R2, r.diagnostics().offset());

        String json = r.toJson();
        assertTrue(json.contains("\"lifecycle\": \"FAILED\"") || json.contains("\"lifecycle\":\"FAILED\""), json);
        assertTrue(json.contains("WAL_CORRUPT"), json);
        assertTrue(json.contains("\"offset\""), json);

        StructuredLog.Event ev = only("startup.failed");
        assertEquals(config().nodeId(), ev.get("nodeId"));
        assertEquals("FAILED", ev.get("lifecycle"));
        assertEquals("WAL_CORRUPT", ev.get("errorCode"));
        assertEquals("CHECKSUM", ev.get("corruptionCategory"));
        assertEquals(wal.getFileName().toString(), ev.get("file"));
        assertEquals(R2, ev.get("offset"));
        assertEquals("WalCorruptionException", ev.get("cause"));
    }

    @Test
    void aFailedStartupOnACorruptSstableNamesTheSstableNotTheManifest() throws Exception {
        Engine e = open();
        e.put("a", b("1"));
        e.flush();
        e.close();
        Path sst = new DataLayout(dataDir).sstFile(1);
        TestWal.flipByte(sst, 30);
        StartupResult r = Engine.openOrFailed(config());
        assertEquals("SSTABLE_CORRUPT", r.lastFatalError().code());
        assertEquals("CHECKSUM", r.diagnostics().category());
        assertEquals(sst.getFileName().toString(), r.diagnostics().file());
        assertEquals(24L, r.diagnostics().offset());
    }

    @Test
    void aFailedStartupWithoutCorruptionStillCarriesTheCauseAndAHealthyStartupHasNoFailureFields() throws Exception {
        StartupResult ok = Engine.openOrFailed(config());
        assertTrue(ok.ready());
        track(ok.engine());
        assertNull(ok.lastFatalError());
        assertNull(ok.diagnostics());
        assertEquals(EngineState.Lifecycle.READY, ok.nodeStatus().lifecycle());
        ok.engine().put("a", b("1"));

        // second open of the same directory: the lock is held, which is a directory error, not corruption
        StartupResult locked = Engine.openOrFailed(config());
        assertFalse(locked.ready());
        assertEquals("DATA_DIRECTORY_INVALID", locked.lastFatalError().code());
        assertNull(locked.diagnostics().category());
        assertEquals(-1L, locked.diagnostics().offset());
        assertNotNull(locked.diagnostics().cause());
        assertEquals("a", new String(ok.engine().scan("a", "b", 1).get(0).key().getBytes()));
    }

    // ---------- partitionId i epoch u kontekstu SVIH hook-ova ----------

    @Test
    void everyHookExposesPartitionIdAndEpochInItsCatalogAndInItsContext() throws Exception {
        for (FailpointRegistry.CatalogEntry entry : FailpointRegistry.enabled().catalog()) {
            assertNotNull(entry.name());
        }
        FailpointRegistry fp = FailpointRegistry.enabled();
        // filter partitionId:0 matches, partitionId:7 never does; same for epoch
        for (String name : Failpoints.all().stream().map(Failpoints.Spec::name).toList()) {
            fp.arm("p0-" + name, Rule.of(name, FailpointAction.PAUSE).afterHits(1_000_000).filter("partitionId", 0));
            fp.arm("p7-" + name, Rule.of(name, FailpointAction.PAUSE).afterHits(1_000_000).filter("partitionId", 7));
            fp.arm("e0-" + name, Rule.of(name, FailpointAction.PAUSE).afterHits(1_000_000).filter("epoch", 0));
            fp.arm("e1-" + name, Rule.of(name, FailpointAction.PAUSE).afterHits(1_000_000).filter("epoch", 1));
        }
        // recovery hooks need an existing database
        Engine first = open(config().withMemtableMaxBytes(80), fp);
        first.put("a", b("1"));
        first.close();
        // a torn tail, so that recovery.after-wal-tail-truncate is reached as well
        List<Long> ids = TestWal.ids(dataDir);
        TestWal.append(TestWal.file(dataDir, ids.get(ids.size() - 1)),
                java.util.Arrays.copyOf(TestWal.frame(TestWal.put("torn", 99, "tail")), 20));

        Engine e = open(config().withMemtableMaxBytes(80).withAutoFlush(true), fp);
        for (int i = 0; i < 5; i++) {
            e.put("k" + i, b("0123456789012345678901234567890123456789"));
        }
        e.scan("a", "z", 10);
        e.flush();
        e.put("z", b("z"));
        e.flush();
        e.compact();

        for (String name : Failpoints.all().stream().map(Failpoints.Spec::name).toList()) {
            assertTrue(fp.state("p0-" + name).hits() > 0, name + " was not reached with partitionId 0 in its context");
            assertEquals(0, fp.state("p7-" + name).hits(), name + ": partitionId:7 must never match");
            assertEquals(fp.state("p0-" + name).hits(), fp.state("e0-" + name).hits(), name + ": epoch 0 matches");
            assertEquals(0, fp.state("e1-" + name).hits(), name + ": epoch:1 must never match");
        }
    }
}
