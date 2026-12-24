package dlsm.engine;

import static dlsm.engine.SSTableTestSupport.*;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Engine nad objavljenim SSTable fajlovima: I3, I4, I5, I7, I9 i putevi čitanja iz odeljaka 11 i 12. */
class EngineSSTableTest extends EngineTestSupport {

    private DataLayout initialized(Path root) throws Exception {
        Engine e = Engine.open(EngineConfig.of(root));
        e.close();
        return new DataLayout(root);
    }

    private DataLayout initialized() throws Exception {
        return initialized(dataDir);
    }

    private static void publish(DataLayout layout, long generation, long nextTableId, long flushed, SSTableMeta... tables)
            throws Exception {
        Files.writeString(layout.manifest(), manifestOf(generation, nextTableId, flushed, tables).toJson());
    }

    private static List<String> names(Path dir) throws Exception {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            s.forEach(p -> out.add(p.getFileName().toString()));
        }
        java.util.Collections.sort(out);
        return out;
    }

    private static String str(java.util.Optional<byte[]> v) {
        return v.map(x -> new String(x, java.nio.charset.StandardCharsets.UTF_8)).orElse(null);
    }

    // ---------- GET i SCAN nad objavljenim tabelama ----------

    @Test
    void getAndScanReadFromPublishedTables() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 3, install(layout, 1, put("a", 1, "A"), put("b", 2, "B"), put("c", 3, "C")));
        Engine engine = open();
        assertEquals("B", str(engine.get("b")));
        assertEquals(java.util.Optional.empty(), engine.get("zzz"));
        assertEquals(List.of("a", "b", "c"), keys(engine.scan("a", "d", 10)));
        assertEquals(List.of("b"), keys(engine.scan("b", "c", 10)));
    }

    @Test
    void scanMergesActiveImmutableAndSstableVersionsLikeTheWorkedExampleOfSection12() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 8, 6, install(layout, 7, put("alpha", 3, "A1"), put("gamma", 6, "G")));
        Engine engine = open(70);
        engine.put("alpha", b("A2"));   // -> nepromenljiva
        engine.put("beta", b("B"));     // -> nepromenljiva (prag dostignut, rotira sledeća mutacija)
        engine.delete("beta");          // rotacija; tombstone u aktivnoj
        engine.put("delta", b("D"));    // aktivna
        assertTrue(engine.status().immutable().isPresent(), "the example needs all three kinds of source");

        List<Engine.KeyValue> result = engine.scan("alpha", "omega", 100);
        assertEquals(List.of("alpha", "delta", "gamma"), keys(result));
        assertEquals("A2", new String(result.get(0).value()));
        assertEquals("D", new String(result.get(1).value()));
        assertEquals("G", new String(result.get(2).value()));
        assertEquals(java.util.Optional.empty(), engine.get("beta"), "tombstone @ newest source hides the older value");
    }

    @Test
    void theHighestSequenceWinsNeverTheTableIdNorThePositionOfTheTable() throws Exception {
        for (boolean newerInLowerId : new boolean[] {true, false}) {
            Path root = dataDir.resolve(newerInLowerId ? "low" : "high");
            DataLayout layout = initialized(root);
            SSTableMeta t1 = install(layout, 1, newerInLowerId ? put("k", 10, "NEW") : put("k", 3, "OLD"));
            SSTableMeta t2 = install(layout, 2, newerInLowerId ? put("k", 3, "OLD") : put("k", 10, "NEW"));
            publish(layout, 1, 3, 10, t1, t2);
            Engine engine = open(EngineConfig.of(root));
            assertEquals("NEW", str(engine.get("k")), "newer in lower id: " + newerInLowerId);
            assertEquals("NEW", new String(engine.scan("a", "z", 10).get(0).value()));
        }
    }

    @Test
    void aTombstoneInANewerTableHidesTheOlderValueAndIsNotCountedInTheScanLimit() throws Exception {
        DataLayout layout = initialized();
        SSTableMeta older = install(layout, 1, put("a", 1, "A"), put("k", 2, "V"), put("z", 3, "Z"));
        SSTableMeta newer = install(layout, 2, del("k", 5));
        publish(layout, 1, 3, 5, older, newer);
        Engine engine = open();
        assertEquals(java.util.Optional.empty(), engine.get("k"));
        assertEquals(List.of("a", "z"), keys(engine.scan("a", "zz", 2)), "limit counts live keys only");
        assertEquals(List.of("a"), keys(engine.scan("a", "zz", 1)));
    }

    @Test
    void memTableWritesOverrideTablesAndTheNewSequenceFollowsTheFlushedHighWaterMark() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 50, install(layout, 1, put("k", 50, "FROM-TABLE")));
        Engine engine = open();
        assertEquals(51, engine.nextSequence(), "never below flushedThroughSequence + 1");
        engine.put("k", b("FROM-MEM"));
        assertEquals("FROM-MEM", str(engine.get("k")));
        engine.delete("k");
        assertEquals(java.util.Optional.empty(), engine.get("k"));
        assertEquals(List.of(), keys(engine.scan("a", "z", 10)));
    }

    @Test
    void restartKeepsServingTheSamePublishedTables() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 2, install(layout, 1, put("a", 1, "A"), put("b", 2, "B")));
        open().close();
        Engine engine = open();
        assertEquals(1, engine.manifestForTests().generation());
        assertEquals(1, engine.tablesForTests().size());
        assertEquals("A", str(engine.get("a")));
    }

    @Test
    void aManifestPublishedByTheStoreIsRecoveredByTheEngine() throws Exception {
        DataLayout layout = initialized();
        SSTableMeta t = install(layout, 1, put("a", 1, "A"));
        ManifestStore store = ManifestStore.open(layout);
        store.publish(manifestOf(1, 2, 1, t));
        Engine engine = open();
        assertEquals("A", str(engine.get("a")));
        assertEquals(1, engine.manifestForTests().generation());
    }

    // ---------- I4: samo manifest objavljuje ----------

    @Test
    void aFinalizedSstableThatNoManifestNamesIsNotPartOfTheDatabase() throws Exception {
        DataLayout layout = initialized();
        install(layout, 1, put("ghost", 1, "BOO"));
        Engine engine = open();
        assertEquals(java.util.Optional.empty(), engine.get("ghost"));
        assertEquals(List.of(), keys(engine.scan("a", "z", 10)));
        assertEquals(0, engine.tablesForTests().size());
        // odeljak 21.1 korak 6 / 19.3: nereferencirana konačna SSTable se uklanja pri pokretanju
        assertFalse(Files.exists(layout.sstFile(1)), "an unreferenced final SSTable is removed at startup");
        assertEquals(2, engine.nextTableIdForTests(), "its id still counts for the allocator (computed before cleanup)");
    }

    @Test
    void aTableIsNotVisibleUntilTheManifestNamesItAndThenItIs() throws Exception {
        DataLayout layout = initialized();
        SSTableMeta t = install(layout, 1, put("k", 1, "V"));
        publish(layout, 1, 2, 1, t);                   // dok manifest ne navede tabelu, ona je samo orphan
        assertEquals("V", str(open().get("k")));       // (to dokazuje prethodni test); čim je navede, vidljiva je
    }

    @Test
    void startupNeverReconstructsAManifestFromTheSstDirectory() throws Exception {
        DataLayout layout = initialized();
        install(layout, 1, put("k", 1, "V"));
        Files.delete(layout.manifest());
        assertThrows(DataDirectoryException.class, () -> open());
        assertFalse(Files.exists(layout.manifest()), "nothing was recreated");
    }

    @Test
    void leftoverTemporarySstablesAreRemovedAtStartupButTheirIdsStillCount() throws Exception {
        DataLayout layout = initialized();
        Files.writeString(layout.tmpDir().resolve("sst-00000000000000000020.abc.tmp"), "partial");
        Engine engine = open();
        assertEquals(List.of(), names(layout.tmpDir()));
        assertEquals(21, engine.nextTableIdForTests(), "the id of a removed temporary file is never reused");
    }

    @Test
    void anOrphanTableRaisesTheAllocatorAboveItsIdEvenWhenTheManifestSaysOtherwise() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 3, 1, install(layout, 1, put("a", 1, "A")));
        install(layout, 12, put("orphan", 2, "x"));
        Engine engine = open();
        assertEquals(13, engine.nextTableIdForTests(), "max(manifest.nextTableId=3, 1 + 12)");
    }

    @Test
    void aFreshDatabaseStartsAllocatingAtTableOne() throws Exception {
        Engine engine = open();
        assertEquals(1, engine.nextTableIdForTests());
    }

    // ---------- I7, I9: pokretanje se prekida pre READY ----------

    @Test
    void aCorruptReferencedSstableAbortsStartupAndReleasesTheLock() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 2, install(layout, 1, put("a", 1, "A"), put("b", 2, "B")));
        byte[] good = bytes(layout.sstFile(1));
        flip(layout.sstFile(1), 40);
        ManifestException e = assertThrows(ManifestException.class, () -> open());
        assertTrue(e.getMessage().contains("corrupt"), e.getMessage());
        Files.write(layout.sstFile(1), good); // popravka: isti proces sada sme da preuzme LOCK
        assertEquals("A", str(open().get("a")));
    }

    @Test
    void aMissingReferencedSstableAbortsStartup() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 1, install(layout, 1, put("a", 1, "A")));
        Files.delete(layout.sstFile(1));
        assertThrows(ManifestException.class, () -> open());
    }

    @Test
    void aTableThatContradictsTheManifestAbortsStartup() throws Exception {
        DataLayout layout = initialized();
        SSTableMeta t = install(layout, 1, put("a", 1, "A"), put("b", 2, "B"));
        Files.writeString(layout.manifest(), new Manifest(1, 2, 2,
                List.of(new Manifest.TableEntry(1, DataLayout.sstFileName(1), "a", "c", 1, 2, 2, t.sizeBytes()))).toJson());
        assertThrows(ManifestException.class, () -> open());
    }

    @Test
    void anInvalidManifestAbortsStartupInsteadOfBeingGuessedAround() throws Exception {
        DataLayout layout = initialized();
        install(layout, 1, put("a", 1, "A"));
        // "" i "{": nisu JSON; zatim verzija 2 BEZ sume (rep izgubljen), verzija 1 (nepodržana), verzija 2 sa sumom a bez polja
        for (String bad : new String[] {"", "{", "{\"formatVersion\":2,\"generation\":0,\"nextTableId\":1,"
                + "\"flushedThroughSequence\":0,\"sstables\":[]}", "{\"formatVersion\":1}",
                ManifestSeal.seal("{\"formatVersion\":2}")}) {
            Files.writeString(layout.manifest(), bad);
            assertThrows(DataDirectoryException.class, () -> open(), bad);
        }
    }

    // ---------- put čitanja: Bloom i retki indeks u Engine-u ----------

    @Test
    void getUsesBloomAndSparseIndexOfEveryTableAndReadsAtMostOneCandidateBlockPerTable() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 200, install(layout, 1, standardRecords().toArray(new InternalRecord[0])));
        Engine engine = open();
        SSTable table = engine.tablesForTests().get(0);
        table.resetCounters();
        assertArrayEquals(standardRecords().get(7).value(), engine.get("key007").get());
        assertEquals(1, table.blockReads());
        assertEquals(0, table.bloomSkips());
        for (int i = 0; i < 300; i++) {
            engine.get("key" + String.format("%03d", i % 199) + "." + i);
        }
        assertTrue(table.bloomSkips() > 250, "absent keys are mostly answered by the filter: " + table.bloomSkips());
    }

    @Test
    void readingScanningAndRestartingNeverModifyAPublishedTableFile() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 200, install(layout, 1, standardRecords().toArray(new InternalRecord[0])));
        byte[] before = bytes(layout.sstFile(1));
        Engine engine = open(); // veliki prag: bez rotacije
        for (int i = 0; i < 50; i++) {
            engine.get("key" + String.format("%03d", i));
            engine.put("w" + i, b("x".repeat(40)));
        }
        engine.scan("a", "z", 1000);
        engine.close();
        open().close();
        assertArrayEquals(before, bytes(layout.sstFile(1)), "published SSTable files are immutable");
    }

    @Test
    void concurrentScansOverTablesAndWritersAlwaysSeeAnOrderedConsistentView() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 200, install(layout, 1, standardRecords().toArray(new InternalRecord[0])));
        Engine engine = open();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> readers = new ArrayList<>();
        for (int r = 0; r < 3; r++) {
            Thread t = new Thread(() -> {
                try {
                    while (!stop.get()) {
                        List<Engine.KeyValue> all = engine.scan("key000", "key200", 1000);
                        for (int i = 1; i < all.size(); i++) {
                            if (all.get(i - 1).key().compareTo(all.get(i).key()) >= 0) {
                                throw new AssertionError("scan is not strictly ascending");
                            }
                        }
                        long live = all.stream().filter(kv -> !kv.key().startsWith("key") || true).count();
                        if (live < 180) {
                            throw new AssertionError("scan lost table keys: " + live);
                        }
                    }
                } catch (Throwable e) {
                    failure.set(e);
                }
            });
            readers.add(t);
            t.start();
        }
        for (int i = 0; i < 300; i++) {
            engine.put("key" + String.format("%03d", i % 200) + ".w", b("x"));
        }
        stop.set(true);
        for (Thread t : readers) {
            t.join();
        }
        assertEquals(null, failure.get());
    }
}
