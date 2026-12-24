package dlsm.engine;

import static dlsm.engine.InspectorTestSupport.concat;
import static dlsm.engine.InspectorTestSupport.inspect;
import static dlsm.engine.InspectorTestSupport.list;
import static dlsm.engine.InspectorTestSupport.obj;
import static dlsm.engine.InspectorTestSupport.prefix;
import static dlsm.engine.InspectorTestSupport.snapshot;
import static dlsm.engine.SSTableTestSupport.del;
import static dlsm.engine.SSTableTestSupport.put;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.InspectorTestSupport.Run;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Ulazna tačka: samo za čitanje, determinizam, izlazni kodovi i upotreba (CP1 §25). */
class InspectorCliTest {

    @TempDir
    Path root;

    private Path vol() {
        return root.resolve("vol");
    }

    /**
     * Volumen sa objavljenom tabelom, orphan tabelom, privremenim fajlovima (sst/ i tmp/) i WAL-om sa prekinutim završetkom.
     * Sadrži i sve što pri pokretanju engine čisti ili odseca.
     */
    private DataLayout messyVolume() throws Exception {
        DataLayout l = SSTableTestSupport.layout(vol());
        SSTableMeta t1 = SSTableTestSupport.install(l, 1, put("a", 1, "x"), del("b", 2), put("c", 3, ""));
        Files.writeString(l.manifest(), SSTableTestSupport.manifestOf(1, 3, 3, t1).toJson());
        SSTableTestSupport.install(l, 2, put("orphan", 9, "o"));                          // orphan: nije u manifestu
        Files.write(l.sstDir().resolve("sst-00000000000000000005.deadbeef.tmp"), new byte[] {1, 2, 3});
        Files.write(l.tmpDir().resolve("sst-00000000000000000006.cafe.tmp"), new byte[] {4, 5});
        Files.write(l.walDir().resolve("wal-00000000000000000003.cafe.tmp"), new byte[] {6});
        byte[] torn = TestWal.frame(put("torn", 4, "T"));
        InspectorTestSupport.writeSegment(l, 1, concat(TestWal.segment(1, put("a", 1, "x"), del("b", 2), put("c", 3, "")), prefix(torn, 13)));
        return l;
    }

    private static List<String[]> allCommands(DataLayout l) {
        return List.of(
                new String[] {"manifest"},
                new String[] {"wal"},
                new String[] {"wal", "--frames"},
                new String[] {"sstable", "1"},
                new String[] {"sstable", "1", "--records"},
                new String[] {"sstable", "2", "--records"},
                new String[] {"sstable", l.sstFile(1).toString()},
                new String[] {"sstable", "99"},
                new String[] {"sstable", l.sstFile(2).toString(), "--records"});
    }

    // ---------- samo za čitanje ----------

    @Test
    void everyCommandLeavesAVolumeWithOrphanAndTemporaryFilesAndATornTailByteIdentical() throws Exception {
        DataLayout l = messyVolume();
        Map<String, String> before = snapshot(vol());
        long walSize = Files.size(l.walFile(1));
        for (String[] args : allCommands(l)) {
            inspect(vol(), args);
            assertEquals(before, snapshot(vol()), "after " + String.join(" ", args));
        }
        assertEquals(walSize, Files.size(l.walFile(1)), "the torn tail is not truncated");
        assertTrue(Files.exists(l.sstFile(2)), "the orphan is not deleted");
        assertTrue(Files.exists(l.sstDir().resolve("sst-00000000000000000005.deadbeef.tmp")));
        assertTrue(Files.exists(l.tmpDir().resolve("sst-00000000000000000006.cafe.tmp")));
        assertTrue(Files.exists(l.walDir().resolve("wal-00000000000000000003.cafe.tmp")));
        assertFalse(Files.exists(l.lockFile()), "no LOCK file is created");
    }

    @Test
    void everyClassificationLeavesTheVolumeUnchanged() throws Exception {
        messyVolume();
        List<Path> volumes = new ArrayList<>();
        volumes.add(vol());                                                        // TORN_TAIL
        Path valid = root.resolve("valid");
        DataLayout lv = SSTableTestSupport.layout(valid);
        InspectorTestSupport.writeSegment(lv, 1, TestWal.segment(1, put("a", 1, "x")));
        volumes.add(valid);
        Path corrupt = root.resolve("corrupt");
        DataLayout lc = SSTableTestSupport.layout(corrupt);
        byte[] bad = TestWal.segment(1, put("a", 1, "x"), put("b", 2, "y"));
        bad[bad.length - 2] ^= 0x5A;
        InspectorTestSupport.writeSegment(lc, 1, bad);
        volumes.add(corrupt);
        Path version = root.resolve("version");
        DataLayout lw = SSTableTestSupport.layout(version);
        InspectorTestSupport.writeSegment(lw, 1, InspectorTestSupport.walHeaderWithVersion(1, 9));
        volumes.add(version);
        for (Path v : volumes) {
            Map<String, String> before = snapshot(v);
            for (String[] args : new String[][] {{"wal"}, {"wal", "--frames"}, {"manifest"}, {"sstable", "1"}}) {
                inspect(v, args);
            }
            assertEquals(before, snapshot(v), v.getFileName().toString());
        }
    }

    @Test
    void worksOnAReadOnlyCopyOfAStoppedVolume() throws Exception {
        messyVolume();
        Path copy = root.resolve("snapshot");
        InspectorTestSupport.copyTree(vol(), copy);
        List<Path> all = new ArrayList<>();
        try (var walk = Files.walk(copy)) {
            walk.forEach(all::add);
        }
        for (Path p : all) {
            p.toFile().setWritable(false, false);
        }
        try {
            Map<String, String> before = snapshot(copy);
            Run wal = inspect(copy, "wal");
            assertEquals(0, wal.code());
            assertEquals("TORN_TAIL", wal.json().get("status"));
            assertEquals(0, inspect(copy, "manifest").code());
            assertEquals(0, inspect(copy, "sstable", "2").code());
            assertEquals(before, snapshot(copy));
        } finally {
            for (Path p : all) {
                p.toFile().setWritable(true, true);
            }
        }
    }

    @Test
    void doesNotTakeTheLockSoItWorksWhileAnEngineOwnsTheVolume() throws Exception {
        Path live = root.resolve("live");
        try (Engine e = Engine.open(EngineConfig.of(live).withAutoFlush(false))) {
            e.put("k", "v".getBytes(StandardCharsets.UTF_8));
            Run run = inspect(live, "wal", "--frames");
            assertEquals(0, run.code(), run.err());
            assertEquals("VALID", run.json().get("status"));
            assertEquals(0, inspect(live, "manifest").code());
        }
    }

    @Test
    void aRealEngineVolumeWithATornTailIsInspectedBeforeRecoveryAndRecoveryThenTruncatesExactlyThere() throws Exception {
        Path live = root.resolve("engine");
        try (Engine e = Engine.open(EngineConfig.of(live).withAutoFlush(false))) {
            e.put("a", "1".getBytes(StandardCharsets.UTF_8));
            e.put("b", "2".getBytes(StandardCharsets.UTF_8));
        }
        DataLayout l = new DataLayout(live);
        long id = l.walIds().get(l.walIds().size() - 1);
        long before = Files.size(l.walFile(id));
        TestWal.append(l.walFile(id), prefix(TestWal.frame(put("torn", 3, "T")), 5));

        Run run = inspect(live, "wal");
        assertEquals(0, run.code());
        Map<String, Object> seg = obj(list(run.json().get("segments")).get(list(run.json().get("segments")).size() - 1));
        assertEquals("TORN_TAIL", seg.get("classification"));
        assertEquals(before, obj(seg.get("tornTail")).get("frameStartOffset"));
        assertEquals(before + 5, obj(seg.get("tornTail")).get("eofOffset"));
        assertEquals(before + 5, Files.size(l.walFile(id)), "inspection did not truncate");

        try (Engine e = Engine.open(EngineConfig.of(live).withAutoFlush(false))) {
            assertEquals(1, e.status().wal().truncatedTails());
            assertEquals("2", new String(e.get("b").orElseThrow(), StandardCharsets.UTF_8));
        }
        assertEquals(before, Files.size(l.walFile(id)), "recovery truncated at the offset the inspector reported");
        assertEquals("VALID", inspect(live, "wal").json().get("status"));
    }

    @Test
    void aCorruptRealEngineVolumeIsCorruptForTheInspectorAndEngineStartupFails() throws Exception {
        Path live = root.resolve("engine");
        try (Engine e = Engine.open(EngineConfig.of(live).withAutoFlush(false))) {
            e.put("a", "1".getBytes(StandardCharsets.UTF_8));
            e.put("b", "2".getBytes(StandardCharsets.UTF_8));
        }
        DataLayout l = new DataLayout(live);
        long id = l.walIds().get(l.walIds().size() - 1);
        long size = Files.size(l.walFile(id));
        TestWal.flipByte(l.walFile(id), size - 6);
        Run run = inspect(live, "wal");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> error = obj(obj(run.json().get("recovery")).get("error"));
        WalCorruptionException thrown = org.junit.jupiter.api.Assertions.assertThrows(WalCorruptionException.class,
                () -> Engine.open(EngineConfig.of(live).withAutoFlush(false)).close());
        assertEquals(thrown.category().name(), error.get("category"));
        assertEquals(thrown.offset(), error.get("offset"));
        assertEquals(size, Files.size(l.walFile(id)), "length of the damaged file is not reduced");
    }

    // ---------- determinizam ----------

    @Test
    void twoConsecutiveRunsProduceByteIdenticalOutputForEveryCommand() throws Exception {
        DataLayout l = messyVolume();
        for (String[] args : allCommands(l)) {
            Run a = inspect(vol(), args);
            Run b = inspect(vol(), args);
            assertEquals(a.out(), b.out(), String.join(" ", args));
            assertEquals(a.code(), b.code());
            assertTrue(a.out().endsWith("}\n"));
        }
        // isti bajtovi i kad se volumen kopira na drugo mesto (izlaz ne sadrži putanje ni vremena)
        Path copy = root.resolve("copy");
        InspectorTestSupport.copyTree(vol(), copy);
        for (String[] args : new String[][] {{"manifest"}, {"wal", "--frames"}, {"sstable", "1", "--records"}}) {
            assertEquals(inspect(vol(), args).out(), inspect(copy, args).out(), String.join(" ", args));
        }
    }

    @Test
    void fieldOrderIsFixed() throws Exception {
        messyVolume();
        assertEquals(List.of("command", "status", "exitCode", "directory", "segmentCount", "recovery", "segments"),
                new ArrayList<>(inspect(vol(), "wal").json().keySet()));
        assertEquals(List.of("command", "status", "exitCode", "file", "sizeBytes", "format", "formatVersion", "checksum", "generation",
                        "nextTableId", "flushedThroughSequence", "tableCount", "tables", "validation"),
                new ArrayList<>(inspect(vol(), "manifest").json().keySet()));
        assertEquals(List.of("command", "status", "exitCode", "file", "tableId", "sizeBytes", "format", "formatVersion", "header", "footer",
                        "regions", "bloom", "index", "checksums", "entries", "problem", "records"),
                new ArrayList<>(inspect(vol(), "sstable", "1").json().keySet()));
    }

    // ---------- izlazni kodovi ----------

    @Test
    void exitCodesAreDistinctForCorruptionMissingObjectUnsupportedVersionAndWrongUsage() throws Exception {
        messyVolume();
        Set<Integer> codes = new HashSet<>();

        Run torn = inspect(vol(), "wal");
        assertEquals(0, torn.code(), "TORN_TAIL is a successful inspection");
        assertEquals("TORN_TAIL", torn.json().get("status"));
        Path valid = root.resolve("valid");
        InspectorTestSupport.writeSegment(SSTableTestSupport.layout(valid), 1, TestWal.segment(1, put("a", 1, "x")));
        assertEquals(0, inspect(valid, "wal").code());

        Path corrupt = root.resolve("corrupt");
        byte[] bad = TestWal.segment(1, put("a", 1, "x"));
        bad[bad.length - 1] ^= 1;
        InspectorTestSupport.writeSegment(SSTableTestSupport.layout(corrupt), 1, bad);
        int corruptCode = inspect(corrupt, "wal").code();

        int missingCode = inspect(vol(), "sstable", "99").code();

        Path version = root.resolve("version");
        InspectorTestSupport.writeSegment(SSTableTestSupport.layout(version), 1, InspectorTestSupport.walHeaderWithVersion(1, 2));
        int versionCode = inspect(version, "wal").code();

        Run usage = inspect("frobnicate");
        int usageCode = usage.code();

        codes.add(corruptCode);
        codes.add(missingCode);
        codes.add(versionCode);
        codes.add(usageCode);
        assertEquals(4, codes.size(), "all four codes are pairwise different");
        assertFalse(codes.contains(0));
        assertEquals(3, corruptCode);
        assertEquals(4, missingCode);
        assertEquals(5, versionCode);
        assertEquals(2, usageCode);
        assertEquals("", usage.out(), "no JSON on wrong usage");
        assertTrue(usage.err().contains("usage:"));
    }

    @Test
    void missingObjectsAreReportedWithACodeAndAnErrorDocument() throws Exception {
        Path empty = root.resolve("nothing");
        assertEquals(InspectSupport.EXIT_MISSING, inspect(empty, "manifest").code());
        assertEquals(InspectSupport.EXIT_MISSING, inspect(empty, "wal").code());
        assertEquals(InspectSupport.EXIT_MISSING, inspect(empty, "sstable", "1").code());
        assertFalse(Files.exists(empty), "the inspector does not create the data directory");
        Run noFile = inspect("sstable", root.resolve("no-such.sst").toString());
        assertEquals(InspectSupport.EXIT_MISSING, noFile.code());
        assertEquals("MISSING", noFile.json().get("status"));
        SSTableTestSupport.layout(vol());
        Files.delete(new DataLayout(vol()).walDir());
        assertEquals(InspectSupport.EXIT_MISSING, inspect(vol(), "wal").code());
    }

    @Test
    void wrongUsageIsRejectedWithoutTouchingAnything() throws Exception {
        messyVolume();
        Map<String, String> before = snapshot(vol());
        String[][] bad = {
                {}, {"frobnicate"}, {"wal", "extra"}, {"manifest", "--frames"}, {"sstable"}, {"sstable", "1", "2"},
                {"sstable", "1", "--frames"}, {"wal", "--records"}, {"wal", "--nope"}, {"wal", "--data-dir"},
                {"wal", "--data-dir", "a", "--data-dir", "b"}, {"wal", "--frames", "--frames"},
        };
        for (String[] args : bad) {
            Run run = inspect(args);
            assertEquals(InspectSupport.EXIT_USAGE, run.code(), String.join(" ", args));
            assertEquals("", run.out());
        }
        assertEquals(before, snapshot(vol()));
    }

    @Test
    void numericArgumentIsATableIdOtherwiseAPathAndTheDefaultDataDirIsTheCurrentDirectory() throws Exception {
        DataLayout l = messyVolume();
        Run byId = inspect(vol(), "sstable", "00000000000000000001");
        Run byIdShort = inspect(vol(), "sstable", "1");
        Run byPath = inspect("sstable", l.sstFile(1).toString());
        assertEquals(byId.out(), byIdShort.out());
        assertEquals(byId.out(), byPath.out());
        // bez --data-dir: trenutni direktorijum; ovde nema volumena, pa je tražen objekat nedostajući
        assertEquals(InspectSupport.EXIT_MISSING, inspect("manifest").code());
    }

    @Test
    void theToolsEntryPointDelegatesToTheSameImplementation() throws Exception {
        messyVolume();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = dlsm.tools.Inspect.run(new String[] {"wal", "--data-dir", vol().toString()},
                Inspector.utf8(out), Inspector.utf8(err));
        assertEquals(0, code);
        assertEquals(inspect(vol(), "wal").out(), out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void keysAreShownAndValuesNever() throws Exception {
        DataLayout l = SSTableTestSupport.layout(vol());
        SSTableTestSupport.install(l, 1, put("visible", 1, "SECRET-PAYLOAD"));
        Run run = inspect(vol(), "sstable", "1", "--records");
        assertTrue(run.out().contains("\"visible\""));
        assertFalse(run.out().contains("SECRET-PAYLOAD"));
    }
}
