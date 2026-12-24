package dlsm.engine;

import static dlsm.engine.InspectorTestSupport.inspect;
import static dlsm.engine.InspectorTestSupport.list;
import static dlsm.engine.InspectorTestSupport.obj;
import static dlsm.engine.SSTableTestSupport.del;
import static dlsm.engine.SSTableTestSupport.put;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.InspectorTestSupport.Run;
import dlsm.engine.Manifest.TableEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code inspect manifest}: polja, validacija iz 18.2, referencirane tabele i tačan uzrok otkaza (CP1 §25, §18.2, I4, I7, I9). */
class InspectorManifestTest {

    @TempDir
    Path root;

    private Path vol() {
        return root.resolve("vol");
    }

    /** Volumen sa dve objavljene tabele (1: a,b ; 2: c,d-tombstone) i ispravnim manifestom. */
    private DataLayout publishedVolume() throws Exception {
        DataLayout l = SSTableTestSupport.layout(vol());
        SSTableMeta t1 = SSTableTestSupport.install(l, 1, put("a", 1, "x"), put("b", 2, "y"));
        SSTableMeta t2 = SSTableTestSupport.install(l, 2, put("c", 3, "z"), del("d", 4));
        Files.writeString(l.manifest(), SSTableTestSupport.manifestOf(2, 3, 4, t1, t2).toJson());
        return l;
    }

    private void rewriteManifest(DataLayout l, String from, String to) throws Exception {
        String text = Files.readString(l.manifest());
        assertTrue(text.contains(from), "manifest text contains " + from);
        Files.writeString(l.manifest(), ManifestSeal.reseal(text.replace(from, to)));   // ispravna suma: proverava se pravilo, ne suma
    }

    @Test
    void validManifestReportsEveryFieldAndTheValidationResult() throws Exception {
        DataLayout l = publishedVolume();
        Run run = inspect(vol(), "manifest");
        assertEquals(0, run.code(), run.out());
        Map<String, Object> d = run.json();
        assertEquals("VALID", d.get("status"));
        assertEquals("dlsm-manifest", d.get("format"));
        assertEquals(2L, d.get("formatVersion"));
        assertEquals(2L, d.get("generation"));
        assertEquals(3L, d.get("nextTableId"));
        assertEquals(4L, d.get("flushedThroughSequence"));
        assertEquals(2L, d.get("tableCount"));
        Map<String, Object> checksum = obj(d.get("checksum"));
        assertEquals("OK", checksum.get("status"));
        assertEquals("CRC32C", checksum.get("algorithm"));
        assertEquals(checksum.get("stored"), checksum.get("computed"));
        assertTrue(((String) checksum.get("stored")).matches("[0-9a-f]{8}"));
        Map<String, Object> v = obj(d.get("validation"));
        assertEquals("OK", v.get("structure"));
        assertEquals(true, v.get("referencedTablesPresent"));
        assertEquals(true, v.get("referencedTablesValid"));
        assertEquals(true, v.get("metadataMatches"));
        assertEquals(true, v.get("valid"));
        assertNull(v.get("problem"));

        List<Object> tables = list(d.get("tables"));
        Map<String, Object> t2 = obj(tables.get(1));
        assertEquals(2L, t2.get("tableId"));
        assertEquals("sst-00000000000000000002.sst", t2.get("file"));
        assertEquals("c", t2.get("minKey"));
        assertEquals("d", t2.get("maxKey"));
        assertEquals(3L, t2.get("minSequence"));
        assertEquals(4L, t2.get("maxSequence"));
        assertEquals(2L, t2.get("entryCount"));
        assertEquals(Files.size(l.sstFile(2)), t2.get("sizeBytes"));
        assertEquals(true, t2.get("exists"));
        assertEquals("OK", t2.get("status"));
        assertEquals("OK", t2.get("checksum"));
        assertEquals(List.of(), list(t2.get("mismatchedFields")));
    }

    @Test
    void tablesAreOrderedByNumericTableId() throws Exception {
        DataLayout l = SSTableTestSupport.layout(vol());
        SSTableMeta t2 = SSTableTestSupport.install(l, 2, put("a", 1, "x"));
        SSTableMeta t10 = SSTableTestSupport.install(l, 10, put("b", 2, "x"));
        Files.writeString(l.manifest(), SSTableTestSupport.manifestOf(1, 11, 2, t10, t2).toJson());
        List<Object> tables = list(inspect(vol(), "manifest").json().get("tables"));
        assertEquals(List.of(2L, 10L), tables.stream().map(t -> obj(t).get("tableId")).toList());
    }

    @Test
    void aMissingReferencedTableIsReportedByNameFieldAndCauseWithItsOwnExitCode() throws Exception {
        DataLayout l = publishedVolume();
        Files.delete(l.sstFile(2));
        Run run = inspect(vol(), "manifest");
        assertEquals(InspectSupport.EXIT_MISSING, run.code());
        Map<String, Object> d = run.json();
        assertEquals("MISSING_TABLE", d.get("status"));
        Map<String, Object> p = obj(obj(d.get("validation")).get("problem"));
        assertEquals("MISSING_TABLE", p.get("kind"));
        assertEquals(2L, p.get("table"));
        assertEquals("sstables[1].file", p.get("field"));
        assertTrue(((String) p.get("reason")).contains("sst-00000000000000000002.sst"));
        Map<String, Object> t2 = obj(list(d.get("tables")).get(1));
        assertEquals(false, t2.get("exists"));
        assertEquals("MISSING", t2.get("status"));
        assertEquals("OK", obj(list(d.get("tables")).get(0)).get("status"));
        // isti uzrok kao pri pokretanju
        ManifestException e = assertThrows(ManifestException.class, () -> ManifestStore.openReferenced(l, ManifestStore.load(l)));
        assertEquals(CorruptionCategory.MANIFEST_REFERENCE, e.category());
        assertTrue(e.getMessage().contains("missing"));
        assertTrue(Files.exists(l.sstFile(1)));
    }

    @Test
    void aReferencedTableWithABadChecksumIsReportedAsTheTableChecksumFailure() throws Exception {
        DataLayout l = publishedVolume();
        SSTableTestSupport.flip(l.sstFile(1), 30); // prvi blok podataka
        Run run = inspect(vol(), "manifest");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> d = run.json();
        assertEquals("CORRUPT", d.get("status"));
        Map<String, Object> t1 = obj(list(d.get("tables")).get(0));
        assertEquals("CORRUPT", t1.get("status"));
        assertEquals("MISMATCH", t1.get("checksum"));
        Map<String, Object> p = obj(obj(d.get("validation")).get("problem"));
        assertEquals("CORRUPT_TABLE", p.get("kind"));
        assertEquals("CHECKSUM", p.get("category"));
        assertEquals(1L, p.get("table"));
        assertEquals("sstables[0].file", p.get("field"));
        assertEquals("OK", obj(list(d.get("tables")).get(1)).get("status"), "the other table is still examined");
        // isti verdikt kao pri pokretanju
        ManifestException e = assertThrows(ManifestException.class, () -> ManifestStore.openReferenced(l, ManifestStore.load(l)));
        assertEquals(CorruptionCategory.MANIFEST_REFERENCE, e.category());
        assertTrue(e.getMessage().contains("checksum"));
    }

    @Test
    void anUnsupportedFormatVersionHasItsOwnExitCode() throws Exception {
        DataLayout l = publishedVolume();
        Files.writeString(l.manifest(), ManifestSeal.v1(Files.readString(l.manifest())));   // verzija 1: nema sume, bez migracije
        Run run = inspect(vol(), "manifest");
        assertEquals(InspectSupport.EXIT_UNSUPPORTED_VERSION, run.code());
        assertEquals("UNSUPPORTED_VERSION", run.json().get("status"));
        assertEquals("NOT_APPLICABLE", obj(run.json().get("checksum")).get("status"), "version 1 has no checksum");
        Map<String, Object> p = obj(obj(run.json().get("validation")).get("problem"));
        assertEquals("UNSUPPORTED_VERSION", p.get("kind"));
        assertEquals("formatVersion", p.get("field"));
        assertTrue(((String) p.get("reason")).contains("unsupported formatVersion 1"));
    }

    @Test
    void aTableThatContradictsTheManifestNamesTheDisagreeingFields() throws Exception {
        DataLayout l = SSTableTestSupport.layout(vol());
        SSTableMeta t1 = SSTableTestSupport.install(l, 1, put("a", 1, "x"), put("b", 2, "y"));
        TableEntry lie = new TableEntry(1, DataLayout.sstFileName(1), "a", "b", 1, 2, t1.entryCount() + 5, t1.sizeBytes());
        Files.writeString(l.manifest(), new Manifest(1, 2, 2, List.of(lie)).toJson());
        Run run = inspect(vol(), "manifest");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> d = run.json();
        Map<String, Object> t = obj(list(d.get("tables")).get(0));
        assertEquals("METADATA_MISMATCH", t.get("status"));
        assertEquals(List.of("entryCount"), list(t.get("mismatchedFields")));
        assertEquals("OK", t.get("checksum"), "the table itself is intact");
        Map<String, Object> p = obj(obj(d.get("validation")).get("problem"));
        assertEquals("sstables[0].entryCount", p.get("field"));
        assertEquals(false, obj(d.get("validation")).get("metadataMatches"));
        assertEquals(List.of("entryCount"), ManifestStore.metadataMismatches(lie, SSTable.open(l.sstFile(1), 1).meta()));
    }

    @Test
    void aStructurallyBrokenManifestNamesTheExactField() throws Exception {
        DataLayout l = publishedVolume();
        rewriteManifest(l, "\"minKey\": \"c\"", "\"minKeyX\": \"c\"");
        Run run = inspect(vol(), "manifest");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> d = run.json();
        assertEquals("CORRUPT", d.get("status"));
        Map<String, Object> p = obj(obj(d.get("validation")).get("problem"));
        assertEquals("INVALID_MANIFEST", p.get("kind"));
        assertEquals("sstables[1].minKey", p.get("field"));
        assertEquals("MANIFEST_INVALID", p.get("category"));
        assertNull(d.get("tables"));
        assertEquals("FAILED", obj(d.get("validation")).get("structure"));
    }

    @Test
    void namedStructuralFieldsAreExactForTopLevelAndEntryChecks() throws Exception {
        DataLayout l = publishedVolume();
        String original = Files.readString(l.manifest());
        String[][] cases = {
                {"\"generation\": 2", "\"generation\": -1", "generation"},
                {"\"nextTableId\": 3", "\"nextTableId\": 0", "nextTableId"},
                {"\"flushedThroughSequence\": 4", "\"flushedThroughSequence\": 3", "sstables[1].maxSequence"},
                {"\"entryCount\": 2", "\"entryCount\": 0", "sstables[0].entryCount"},
                {"\"file\": \"sst-00000000000000000001.sst\"", "\"file\": \"other.sst\"", "sstables[0].file"},
        };
        for (String[] c : cases) {
            Files.writeString(l.manifest(), ManifestSeal.reseal(original.replace(c[0], c[1])));
            Run run = inspect(vol(), "manifest");
            assertEquals(InspectSupport.EXIT_CORRUPT, run.code(), c[1]);
            assertEquals(c[2], obj(obj(run.json().get("validation")).get("problem")).get("field"), c[1]);
            ManifestException e = assertThrows(ManifestException.class, () -> ManifestStore.load(l));
            assertEquals(c[2], e.location(), "the engine reports the same location");
        }
    }

    @Test
    void notJsonAtAllIsCorruptWithoutAField() throws Exception {
        DataLayout l = publishedVolume();
        Files.write(l.manifest(), "{ not json".getBytes(StandardCharsets.UTF_8));
        Run run = inspect(vol(), "manifest");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> p = obj(obj(run.json().get("validation")).get("problem"));
        assertEquals("INVALID_MANIFEST", p.get("kind"));
        assertNull(p.get("field"));
    }

    @Test
    void aMissingManifestIsAMissingObject() throws Exception {
        SSTableTestSupport.layout(vol());
        Run run = inspect(vol(), "manifest");
        assertEquals(InspectSupport.EXIT_MISSING, run.code());
        assertEquals("MISSING", run.json().get("status"));
        assertEquals("MANIFEST.json", obj(run.json().get("error")).get("object"));
        assertFalse_exists(vol().resolve("lsm").resolve("MANIFEST.json"));
    }

    private static void assertFalse_exists(Path p) {
        assertTrue(!Files.exists(p), "the inspector must not create the manifest");
    }

    @Test
    void anOrphanTableIsNotPartOfTheManifestReport() throws Exception {
        DataLayout l = publishedVolume();
        SSTableTestSupport.install(l, 9, put("zz", 50, "orphan"));
        Map<String, Object> d = inspect(vol(), "manifest").json();
        assertEquals(2L, d.get("tableCount"), "I4: only the manifest decides what is published");
        assertTrue(!d.toString().contains("sst-00000000000000000009"));
        assertEquals(0, inspect(vol(), "sstable", "9").code(), "but the orphan can still be inspected on request");
    }

    // ---------- pravi engine volumeni ----------

    @Test
    void tombstonesOfAFlushedEngineVolumeAreVisibleAndCoveredByTheHighWaterMark() throws Exception {
        Path dir = vol();
        try (EngineHandle h = EngineHandle.open(dir)) {
            h.engine.put("alpha", "one".getBytes(StandardCharsets.UTF_8));
            h.engine.delete("alpha");
            h.engine.delete("ghost");
            h.engine.put("keep", new byte[0]);
            h.engine.flush();
        }
        Map<String, Object> manifest = inspect(dir, "manifest").json();
        assertNull(obj(manifest.get("validation")).get("problem"));
        long flushed = (Long) manifest.get("flushedThroughSequence");
        Map<String, Object> table = obj(list(manifest.get("tables")).get(0));
        long id = (Long) table.get("tableId");
        Map<String, Object> d = inspect(dir, "sstable", String.valueOf(id), "--records").json();
        Map<String, Map<String, Object>> byKey = new java.util.LinkedHashMap<>();
        for (Object o : list(d.get("records"))) {
            byKey.put((String) obj(o).get("key"), obj(o));
        }
        assertEquals("DELETE", byKey.get("alpha").get("kind"));
        assertEquals("DELETE", byKey.get("ghost").get("kind"));
        assertEquals("PUT", byKey.get("keep").get("kind"), "an empty value is a PUT, not a tombstone");
        assertEquals(0L, byKey.get("keep").get("valueLength"));
        assertEquals(2L, byKey.get("alpha").get("sequence"), "the tombstone replaces the PUT: highest sequence wins (I3)");
        assertTrue((Long) byKey.get("alpha").get("sequence") <= flushed);
        assertTrue((Long) byKey.get("ghost").get("sequence") <= flushed, "high-water covers both deletes");
        assertEquals(4L, flushed);
    }

    @Test
    void threeHundredOrderedKeysFlushedToOneTableShowTheBoundariesAndTheBlockIndex() throws Exception {
        Path dir = vol();
        try (EngineHandle h = EngineHandle.open(dir)) {
            for (int i = 0; i < 300; i++) {
                byte[] value = new byte[16 + i % 5];
                new java.util.Random(i).nextBytes(value);
                h.engine.put(String.format("k%04d", i), value);
            }
            h.engine.flush();
        }
        Map<String, Object> manifest = inspect(dir, "manifest").json();
        assertEquals(1L, manifest.get("tableCount"));
        Map<String, Object> t = obj(list(manifest.get("tables")).get(0));
        assertEquals("k0000", t.get("minKey"));
        assertEquals("k0299", t.get("maxKey"));
        assertEquals(300L, t.get("entryCount"));
        Map<String, Object> d = inspect(dir, "sstable", String.valueOf(t.get("tableId"))).json();
        List<Object> index = list(d.get("index"));
        assertTrue(index.size() >= 2);
        assertEquals("k0000", obj(index.get(0)).get("firstKey"));
        String previous = "";
        for (Object o : index) {
            String key = (String) obj(o).get("firstKey");
            assertTrue(key.compareTo(previous) > 0);
            previous = key;
        }
    }

    @Test
    void compactionOutputHasOneRecordPerKeyWithTheHighestSequenceAndTheTombstoneKept() throws Exception {
        Path dir = vol();
        try (EngineHandle h = EngineHandle.open(dir)) {
            h.engine.put("a", "1".getBytes(StandardCharsets.UTF_8));
            h.engine.put("b", "1".getBytes(StandardCharsets.UTF_8));
            h.engine.flush();
            h.engine.put("a", "2".getBytes(StandardCharsets.UTF_8));
            h.engine.delete("b");
            h.engine.flush();
            Engine.CompactionResult r = h.engine.compact();
            assertTrue(r.published());
        }
        Map<String, Object> manifest = inspect(dir, "manifest").json();
        assertEquals(1L, manifest.get("tableCount"));
        long id = (Long) obj(list(manifest.get("tables")).get(0)).get("tableId");
        List<Object> records = list(inspect(dir, "sstable", String.valueOf(id), "--records").json().get("records"));
        assertEquals(2, records.size(), "exactly one record per key");
        assertEquals("a", obj(records.get(0)).get("key"));
        assertEquals(3L, obj(records.get(0)).get("sequence"));
        assertEquals("PUT", obj(records.get(0)).get("kind"));
        assertEquals("b", obj(records.get(1)).get("key"));
        assertEquals(4L, obj(records.get(1)).get("sequence"));
        assertEquals("DELETE", obj(records.get(1)).get("kind"), "I8: the tombstone is kept by compaction");
        assertNotNull(manifest.get("generation"));
    }

    /** Engine bez pozadinskih radnika, zatvoren pri izlasku. */
    private static final class EngineHandle implements AutoCloseable {
        final Engine engine;

        private EngineHandle(Engine engine) {
            this.engine = engine;
        }

        static EngineHandle open(Path dir) throws Exception {
            return new EngineHandle(Engine.open(EngineConfig.of(dir).withAutoFlush(false)));
        }

        @Override
        public void close() {
            engine.close();
        }
    }
}
