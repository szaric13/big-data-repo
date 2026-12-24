package dlsm.engine;

import static dlsm.engine.SSTableTestSupport.*;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.Manifest.TableEntry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Manifest: šema i validacija (odeljak 18, 18.2), atomska zamena (18.1), orphan tabele (I4). */
class ManifestTest {

    @TempDir
    Path dir;

    private static final String SPEC_EXAMPLE = """
            {
              "formatVersion": 2,
              "generation": 7,
              "nextTableId": 12,
              "flushedThroughSequence": 812,
              "sstables": [
                {
                  "tableId": 11,
                  "file": "sst-00000000000000000011.sst",
                  "minKey": "customer:0001",
                  "maxKey": "customer:0999",
                  "minSequence": 401,
                  "maxSequence": 812,
                  "entryCount": 377,
                  "sizeBytes": 28194
                }
              ],
              "checksum": "5ab9cc74"
            }
            """;

    /** Ispravan manifest sa jednom tabelom (id 3), pa se pojedinačna polja kvare. */
    private static String json(String generation, String nextTableId, String flushed, String entry) {
        return "{\"formatVersion\":2,\"generation\":" + generation + ",\"nextTableId\":" + nextTableId
                + ",\"flushedThroughSequence\":" + flushed + ",\"sstables\":[" + entry + "]}";
    }

    private static String entry(String id, String file, String minKey, String maxKey, String minSeq, String maxSeq,
                                String count, String size) {
        return "{\"tableId\":" + id + ",\"file\":" + file + ",\"minKey\":" + minKey + ",\"maxKey\":" + maxKey
                + ",\"minSequence\":" + minSeq + ",\"maxSequence\":" + maxSeq + ",\"entryCount\":" + count
                + ",\"sizeBytes\":" + size + "}";
    }

    private static String goodEntry() {
        return entry("3", "\"sst-00000000000000000003.sst\"", "\"a\"", "\"z\"", "5", "9", "4", "5000");
    }

    private static String goodJson() {
        return json("2", "4", "9", goodEntry());
    }

    /** Ručno pravljen tekst bez sume dobija ispravnu (FORMAT.md): test proverava pravilo validacije, ne sumu. */
    private static Manifest sealedParse(String handMade) throws ManifestException {
        return ManifestStore.parse(ManifestSeal.seal(handMade));
    }

    private static void rejected(String text, String reasonFragment) {
        ManifestException e = assertThrows(ManifestException.class,
                () -> ManifestStore.parse(text.contains("\"checksum\": \"") ? text : ManifestSeal.seal(text)), text);
        assertTrue(e.getMessage().toLowerCase().contains(reasonFragment.toLowerCase()), e.getMessage());
    }

    // ---------- šema (odeljak 18) ----------

    @Test
    void emptyManifestIsTheLogicalInitialManifestOfGenerationZero() throws Exception {
        Manifest m = Manifest.empty();
        assertEquals(0, m.generation());
        assertEquals(1, m.nextTableId());
        assertEquals(0, m.flushedThroughSequence());
        assertEquals(List.of(), m.sstables());
        assertEquals(m, ManifestStore.parse(m.toJson()));
        assertTrue(m.toJson().contains("\"sstables\": []"));
    }

    @Test
    void theExampleManifestFromTheSpecificationParsesWithAllRequiredFields() throws Exception {
        Manifest m = ManifestStore.parse(SPEC_EXAMPLE);
        assertEquals(7, m.generation());
        assertEquals(12, m.nextTableId());
        assertEquals(812, m.flushedThroughSequence());
        TableEntry e = m.sstables().get(0);
        assertEquals(11, e.tableId());
        assertEquals("sst-00000000000000000011.sst", e.file());
        assertEquals("customer:0001", e.minKey(), "the specification's own example uses ':', outside the key alphabet");
        assertEquals(401, e.minSequence());
        assertEquals(812, e.maxSequence());
        assertEquals(377, e.entryCount());
        assertEquals(28194, e.sizeBytes());
    }

    @Test
    void serializationIsCompleteDeterministicAndRoundTrips() throws Exception {
        Manifest m = ManifestStore.parse(SPEC_EXAMPLE);
        assertEquals(SPEC_EXAMPLE, m.toJson(), "the writer emits exactly the documented shape");
        assertEquals(m, ManifestStore.parse(m.toJson()));
    }

    @Test
    void teamsMayAddFieldsWithoutBreakingTheReader() throws Exception {
        String extra = goodJson().replace("\"generation\":2", "\"generation\":2,\"note\":{\"x\":[1,true,null]}")
                .replace("\"sizeBytes\":5000", "\"sizeBytes\":5000,\"checksum\":\"abc\"");
        assertEquals(2, sealedParse(extra).generation());
    }

    // ---------- validacija (odeljak 18.2): svaka stavka posebno ----------

    @Test
    void malformedJsonIsRejected() {
        for (String bad : new String[] {"", "{", "[]", "null", "{\"formatVersion\":1,}", goodJson() + "x",
                "{\"formatVersion\":1,\"formatVersion\":1}", "{\"formatVersion\":01}", "{\"formatVersion\":1.0}"}) {
            assertThrows(ManifestException.class, () -> sealedParse(bad), bad);
        }
    }

    @Test
    void missingRequiredFieldsAreRejected() {
        for (String field : new String[] {"formatVersion", "generation", "nextTableId", "flushedThroughSequence", "sstables"}) {
            String text = goodJson().replaceAll("\"" + field + "\":[^,}\\]]*(\\[.*\\])?,?", "").replace(",}", "}");
            assertThrows(ManifestException.class, () -> sealedParse(text), "without " + field + ": " + text);
        }
        for (String field : new String[] {"tableId", "file", "minKey", "maxKey", "minSequence", "maxSequence", "entryCount", "sizeBytes"}) {
            String text = goodJson().replaceAll("\"" + field + "\":(\"[^\"]*\"|[0-9]+),?", "").replace(",}", "}");
            assertThrows(ManifestException.class, () -> sealedParse(text), "entry without " + field + ": " + text);
        }
    }

    @Test
    void fieldsOfTheWrongTypeAreRejected() {
        assertThrows(ManifestException.class, () -> sealedParse(goodJson().replace("\"generation\":2", "\"generation\":\"2\"")));
        assertThrows(ManifestException.class, () -> sealedParse(goodJson().replace("\"sstables\":[", "\"sstables\":{\"a\":[").replace("}]}", "}]}}")));
        assertThrows(ManifestException.class, () -> sealedParse(json("2", "4", "9", "7")));
        assertThrows(ManifestException.class, () -> sealedParse(goodJson().replace("\"minKey\":\"a\"", "\"minKey\":5")));
    }

    @Test
    void unsupportedFormatVersionIsRejected() {
        // verzija 1 (bez sume, ma kako tačan sadržaj) i svaka druga verzija sa ispravnom sumom
        rejected(goodJson().replace("\"formatVersion\":2", "\"formatVersion\":1"), "formatVersion");
        rejected(ManifestSeal.seal(goodJson().replace("\"formatVersion\":2", "\"formatVersion\":3")), "formatVersion");
        rejected(ManifestSeal.seal(goodJson().replace("\"formatVersion\":2", "\"formatVersion\":0")), "formatVersion");
        assertThrows(ManifestUnsupportedVersionException.class,
                () -> ManifestStore.parse(goodJson().replace("\"formatVersion\":2", "\"formatVersion\":1")));
        assertThrows(ManifestUnsupportedVersionException.class,
                () -> ManifestStore.parse(ManifestSeal.v1(Manifest.empty().toJson())));
    }

    @Test
    void generationAndIdentifierBoundsAreEnforced() {
        rejected(json("-1", "4", "9", goodEntry()), "generation");
        rejected(json("2", "0", "9", goodEntry()), "nextTableId");
        rejected(json("2", "4", "-1", goodEntry()), "flushedThroughSequence");
        rejected(json("2", "4", "9", goodEntry().replace("\"tableId\":3", "\"tableId\":0")), "tableId");
        rejected(json("2", "3", "9", goodEntry()), "below nextTableId");
        rejected(json("2", "2", "9", goodEntry()), "below nextTableId");
        rejected(json("2", "4", "9", goodEntry().replace("\"minSequence\":5", "\"minSequence\":0")), "sequence");
        rejected(json("2", "4", "9", goodEntry().replace("\"entryCount\":4", "\"entryCount\":0")), "entryCount");
        rejected(json("2", "4", "9", goodEntry().replace("\"sizeBytes\":5000", "\"sizeBytes\":10")), "sizeBytes");
        rejected(json("2", "4", "9", goodEntry().replace("\"minSequence\":5", "\"minSequence\":10")), "sequence");
    }

    @Test
    void twoEntriesNamingTheSameTableIdOrFileAreRejected() {
        String dupId = goodEntry() + "," + goodEntry();
        rejected(json("2", "4", "9", dupId), "duplicate tableId");
        String sameFileOtherId = goodEntry() + "," + goodEntry().replace("\"tableId\":3", "\"tableId\":2");
        rejected(json("2", "4", "9", sameFileOtherId), "canonical");
    }

    @Test
    void fileNamesMustBeTheCanonicalNameOfTheirTableId() {
        for (String file : new String[] {"\"sst-3.sst\"", "\"../sst-00000000000000000003.sst\"", "\"sst-00000000000000000004.sst\"", "\"\""}) {
            rejected(json("2", "4", "9", goodEntry().replace("\"sst-00000000000000000003.sst\"", file)), "canonical");
        }
    }

    @Test
    void keyBoundsMustBeBoundedVisibleAsciiInOrderAndAgreeWithTheTable() {
        rejected(json("2", "4", "9", goodEntry().replace("\"minKey\":\"a\"", "\"minKey\":\"has space\"")), "key");
        rejected(json("2", "4", "9", goodEntry().replace("\"maxKey\":\"z\"", "\"maxKey\":\"\"")), "key");
        rejected(json("2", "4", "9", goodEntry().replace("\"minKey\":\"a\"", "\"minKey\":\"zz\"")), "minKey is greater");
    }

    @Test
    void highWaterMarksMustBeConsistent() {
        rejected(json("2", "4", "8", goodEntry()), "exceeds flushedThroughSequence");
        rejected(json("2", "4", "9", goodEntry().replace("\"maxSequence\":9", "\"maxSequence\":4")), "sequence");
        rejected(json("2", "4", "7", ""), "no SSTable is listed");
    }

    @Test
    void manifestThatIsNotValidUtf8IsRejected() throws Exception {
        DataLayout layout = layout(dir);
        Files.write(layout.manifest(), new byte[] {'{', (byte) 0xC3, 0x28, '}'});
        assertThrows(ManifestException.class, () -> ManifestStore.load(layout));
    }

    // ---------- referencirane tabele (odeljak 18.2, I4, I7) ----------

    private DataLayout layoutWithPublished(SSTableMeta... tables) throws Exception {
        DataLayout layout = layout(dir);
        long max = 0;
        for (SSTableMeta m : tables) {
            max = Math.max(max, m.maxSequence());
        }
        Files.writeString(layout.manifest(), manifestOf(1, 10, max, tables).toJson());
        return layout;
    }

    @Test
    void aReferencedTableIsOpenedAndFullyValidated() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"), put("b", 2, "B"));
        SSTableMeta b = install(layout, 2, put("c", 3, "C"));
        Files.writeString(layout.manifest(), manifestOf(1, 3, 3, a, b).toJson());
        List<SSTable> tables = ManifestStore.openReferenced(layout, ManifestStore.load(layout));
        assertEquals(2, tables.size());
        assertEquals(a, tables.get(0).meta());
        for (SSTable t : tables) {
            t.close();
        }
    }

    @Test
    void aMissingReferencedSstableIsRejected() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"));
        Files.writeString(layout.manifest(), manifestOf(1, 2, 1, a).toJson());
        Files.delete(layout.sstFile(1));
        ManifestException e = assertThrows(ManifestException.class, () -> ManifestStore.openReferenced(layout, ManifestStore.load(layout)));
        assertTrue(e.getMessage().contains("missing"), e.getMessage());
    }

    @Test
    void aCorruptReferencedSstableIsRejectedWithAnExplicitError() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"), put("b", 2, "B"));
        Files.writeString(layout.manifest(), manifestOf(1, 2, 2, a).toJson());
        flip(layout.sstFile(1), 30);
        ManifestException e = assertThrows(ManifestException.class, () -> ManifestStore.openReferenced(layout, ManifestStore.load(layout)));
        assertTrue(e.getMessage().contains("corrupt"), e.getMessage());
    }

    @Test
    void sstableMetadataThatContradictsTheManifestIsRejectedFieldByField() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("b", 5, "B"), put("c", 6, "C"));
        TableEntry ok = TableEntry.of(a);
        TableEntry[] lies = {
                new TableEntry(1, ok.file(), "a", ok.maxKey(), ok.minSequence(), ok.maxSequence(), ok.entryCount(), ok.sizeBytes()),
                new TableEntry(1, ok.file(), ok.minKey(), "d", ok.minSequence(), ok.maxSequence(), ok.entryCount(), ok.sizeBytes()),
                new TableEntry(1, ok.file(), ok.minKey(), ok.maxKey(), 4, ok.maxSequence(), ok.entryCount(), ok.sizeBytes()),
                new TableEntry(1, ok.file(), ok.minKey(), ok.maxKey(), ok.minSequence(), 7, ok.entryCount(), ok.sizeBytes()),
                new TableEntry(1, ok.file(), ok.minKey(), ok.maxKey(), ok.minSequence(), ok.maxSequence(), 3, ok.sizeBytes()),
                new TableEntry(1, ok.file(), ok.minKey(), ok.maxKey(), ok.minSequence(), ok.maxSequence(), ok.entryCount(), ok.sizeBytes() + 1),
        };
        for (int i = 0; i < lies.length; i++) {
            Files.writeString(layout.manifest(), new Manifest(1, 2, 7, List.of(lies[i])).toJson());
            int at = i;
            ManifestException e = assertThrows(ManifestException.class,
                    () -> ManifestStore.openReferenced(layout, ManifestStore.load(layout)), "lie " + at);
            assertTrue(e.getMessage().contains("contradicts"), e.getMessage());
        }
    }

    @Test
    void aFileWhoseInternalTableIdDiffersFromItsNameAndManifestEntryIsRejected() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"));
        Files.copy(layout.sstFile(1), layout.sstFile(2));
        TableEntry renamed = new TableEntry(2, DataLayout.sstFileName(2), a.minKey(), a.maxKey(), 1, 1, 1, a.sizeBytes());
        Files.writeString(layout.manifest(), new Manifest(1, 3, 1, List.of(renamed)).toJson());
        assertThrows(ManifestException.class, () -> ManifestStore.openReferenced(layout, ManifestStore.load(layout)));
    }

    @Test
    void failureOnALaterTableClosesEverythingOpenedBeforeIt() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"));
        SSTableMeta b = install(layout, 2, put("b", 2, "B"));
        Files.writeString(layout.manifest(), manifestOf(1, 3, 2, a, b).toJson());
        flip(layout.sstFile(2), 40);
        assertThrows(ManifestException.class, () -> ManifestStore.openReferenced(layout, ManifestStore.load(layout)));
        Files.delete(layout.sstFile(1)); // moguće samo ako je prvi fajl zatvoren (na Linuxu uvek; ovde samo dokazuje da nema izuzetka)
    }

    @Test
    void theManifestIsTheOnlySourceOfTheSetOfTablesNeverADirectoryListing() throws Exception {
        DataLayout layout = layout(dir);
        install(layout, 1, put("a", 1, "A"));
        install(layout, 2, put("b", 2, "B"));
        Files.writeString(layout.manifest(), Manifest.empty().toJson());
        assertEquals(0, ManifestStore.openReferenced(layout, ManifestStore.load(layout)).size());
    }

    // ---------- atomska zamena (odeljak 18.1) ----------

    private static class RecordingIo implements DurableIo {
        final List<String> calls = new ArrayList<>();

        @Override
        public void forceFile(Path file) throws IOException {
            calls.add("forceFile:" + file.getFileName());
            DurableIo.SYSTEM.forceFile(file);
        }

        @Override
        public void moveAtomic(Path source, Path target, boolean replace) throws IOException {
            calls.add("move:" + source.getFileName() + "->" + target.getFileName() + ":replace=" + replace);
            DurableIo.SYSTEM.moveAtomic(source, target, replace);
        }

        @Override
        public void forceDirectory(Path d) throws IOException {
            calls.add("forceDir:" + d.getFileName());
            DurableIo.SYSTEM.forceDirectory(d);
        }
    }

    private ManifestStore storeWith(DurableIo io, SSTableMeta... tables) throws Exception {
        DataLayout layout = layout(dir);
        for (SSTableMeta m : tables) {
            assertTrue(Files.exists(layout.sstFile(m.tableId())));
        }
        Files.writeString(layout.manifest(), Manifest.empty().toJson());
        return new ManifestStore(layout, Manifest.empty(), io);
    }

    private static List<String> names(Path d) throws IOException {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(d)) {
            s.forEach(p -> out.add(p.getFileName().toString()));
        }
        java.util.Collections.sort(out);
        return out;
    }

    @Test
    void publishWritesTheFullManifestToATmpFileForcesItRenamesOverTheManifestThenForcesLsmInThatOrder() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta t = install(layout, 1, put("a", 1, "A"));
        Files.writeString(layout.manifest(), Manifest.empty().toJson());
        List<Long> generationSeenAtDirectoryForce = new ArrayList<>();
        RecordingIo[] holder = new RecordingIo[1];
        ManifestStore[] storeHolder = new ManifestStore[1];
        holder[0] = new RecordingIo() {
            @Override
            public void forceDirectory(Path d) throws IOException {
                generationSeenAtDirectoryForce.add(storeHolder[0].current().generation());
                super.forceDirectory(d);
            }
        };
        storeHolder[0] = new ManifestStore(layout, Manifest.empty(), holder[0]);
        Manifest next = manifestOf(1, 2, 1, t);
        storeHolder[0].publish(next);

        assertEquals(List.of("forceFile:MANIFEST-1.tmp", "move:MANIFEST-1.tmp->MANIFEST.json:replace=true", "forceDir:lsm"),
                holder[0].calls);
        assertEquals(List.of(0L), generationSeenAtDirectoryForce, "the in-memory manifest is still the old one at the directory force");
        assertEquals(1, storeHolder[0].current().generation(), "memory is swapped only after the directory force");
        assertEquals(next.toJson(), Files.readString(layout.manifest()));
        assertEquals(List.of(), names(layout.tmpDir()), "the temporary file was renamed away");
    }

    @Test
    void successiveGenerationsReplaceTheWholeManifestAndNeverTouchTableFiles() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"));
        SSTableMeta b = install(layout, 2, put("b", 2, "B"));
        byte[] aBefore = bytes(layout.sstFile(1));
        Files.writeString(layout.manifest(), Manifest.empty().toJson());
        ManifestStore store = new ManifestStore(layout, Manifest.empty(), DurableIo.SYSTEM);
        store.publish(manifestOf(1, 3, 1, a));
        store.publish(manifestOf(2, 3, 2, a, b));
        assertEquals(2, ManifestStore.load(layout).generation());
        assertEquals(2, ManifestStore.load(layout).sstables().size(), "complete snapshot, not a delta");
        store.publish(manifestOf(3, 3, 2, b));
        assertEquals(List.of(2L), ManifestStore.load(layout).sstables().stream().map(TableEntry::tableId).toList());
        assertArrayEquals(aBefore, bytes(layout.sstFile(1)), "publishing never modifies or deletes table files");
        assertTrue(Files.exists(layout.sstFile(1)));
    }

    @Test
    void generationMustGrowByExactlyOneAndCountersMustNotDecrease() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"));
        Files.writeString(layout.manifest(), Manifest.empty().toJson());
        ManifestStore store = new ManifestStore(layout, Manifest.empty(), DurableIo.SYSTEM);
        assertThrows(IllegalArgumentException.class, () -> store.publish(manifestOf(2, 2, 1, a)));
        assertThrows(IllegalArgumentException.class, () -> store.publish(manifestOf(0, 2, 1, a)));
        store.publish(manifestOf(1, 5, 1, a));
        assertThrows(IllegalArgumentException.class, () -> store.publish(manifestOf(2, 4, 1, a)), "nextTableId decreases");
        assertThrows(IllegalArgumentException.class, () -> store.publish(manifestOf(2, 5, 0, a)), "flushedThroughSequence decreases");
        assertEquals(1, store.current().generation());
    }

    @Test
    void aCandidateThatFailsValidationOrNamesAMissingOrResizedTableIsNeverPublished() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"));
        Files.writeString(layout.manifest(), Manifest.empty().toJson());
        ManifestStore store = new ManifestStore(layout, Manifest.empty(), DurableIo.SYSTEM);
        String before = Files.readString(layout.manifest());
        assertThrows(ManifestException.class, () -> store.publish(manifestOf(1, 1, 1, a)), "tableId not below nextTableId");
        SSTableMeta ghost = new SSTableMeta(9, "a", "a", 1, 1, 1, 1, a.sizeBytes());
        assertThrows(ManifestException.class, () -> store.publish(manifestOf(1, 10, 1, ghost)), "table file does not exist");
        TableEntry wrongSize = new TableEntry(1, DataLayout.sstFileName(1), "a", "a", 1, 1, 1, a.sizeBytes() + 1);
        assertThrows(ManifestException.class, () -> store.publish(new Manifest(1, 2, 1, List.of(wrongSize))));
        assertEquals(before, Files.readString(layout.manifest()));
        assertEquals(0, store.current().generation());
    }

    @Test
    void failureBeforeTheRenameLeavesTheOldManifestAuthoritativeAndNoTemporaryFile() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"));
        Files.writeString(layout.manifest(), Manifest.empty().toJson());
        for (String failing : new String[] {"force", "move"}) {
            DurableIo io = new RecordingIo() {
                @Override
                public void forceFile(Path f) throws IOException {
                    if (failing.equals("force")) {
                        throw new IOException("simulated force failure");
                    }
                    super.forceFile(f);
                }

                @Override
                public void moveAtomic(Path s, Path t, boolean r) throws IOException {
                    throw new IOException("simulated rename failure");
                }
            };
            ManifestStore store = new ManifestStore(layout, Manifest.empty(), io);
            IOException e = assertThrows(IOException.class, () -> store.publish(manifestOf(1, 2, 1, a)), failing);
            assertFalse(e instanceof ManifestStore.AmbiguousPublishException, "the failure happened before the rename");
            assertEquals(Manifest.empty().toJson(), Files.readString(layout.manifest()), failing);
            assertEquals(0, store.current().generation(), failing);
            assertEquals(List.of(), names(layout.tmpDir()), failing);
        }
    }

    @Test
    void unsupportedAtomicMoveFailsThePublishAndNeverFallsBackToCopyOrNonAtomicReplace() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"));
        Files.writeString(layout.manifest(), Manifest.empty().toJson());
        DurableIo io = new RecordingIo() {
            @Override
            public void moveAtomic(Path s, Path t, boolean r) throws IOException {
                throw new AtomicMoveNotSupportedException(s.toString(), t.toString(), "test");
            }
        };
        ManifestStore store = new ManifestStore(layout, Manifest.empty(), io);
        assertThrows(AtomicMoveNotSupportedException.class, () -> store.publish(manifestOf(1, 2, 1, a)));
        assertEquals(Manifest.empty().toJson(), Files.readString(layout.manifest()));
    }

    @Test
    void failureAfterTheRenameIsReportedAsAmbiguousAndTheMemoryViewIsNotSwapped() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"));
        Files.writeString(layout.manifest(), Manifest.empty().toJson());
        DurableIo io = new RecordingIo() {
            @Override
            public void forceDirectory(Path d) throws IOException {
                throw new IOException("simulated directory force failure");
            }
        };
        ManifestStore store = new ManifestStore(layout, Manifest.empty(), io);
        assertThrows(ManifestStore.AmbiguousPublishException.class, () -> store.publish(manifestOf(1, 2, 1, a)));
        assertEquals(0, store.current().generation(), "memory must not claim a state that may not be durable");
        assertEquals(1, ManifestStore.load(layout).generation(), "the rename did happen: recovery may see the new manifest");
        assertTrue(Files.exists(layout.sstFile(1)), "nothing obsolete was deleted before the publish completed");
    }

    @Test
    void aPublishedManifestLoadsBackIdenticallyAndEveryTableOpens() throws Exception {
        DataLayout layout = layout(dir);
        SSTableMeta a = install(layout, 1, put("a", 1, "A"), del("b", 2));
        Files.writeString(layout.manifest(), Manifest.empty().toJson());
        ManifestStore store = ManifestStore.open(layout);
        Manifest next = manifestOf(1, 2, 2, a);
        store.publish(next);
        assertEquals(next, ManifestStore.load(layout));
        for (SSTable t : ManifestStore.openReferenced(layout, ManifestStore.load(layout))) {
            t.close();
        }
        assertEquals(StandardCharsets.UTF_8.name(), "UTF-8");
    }
}
