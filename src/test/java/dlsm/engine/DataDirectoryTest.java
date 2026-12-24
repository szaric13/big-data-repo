package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Raspored direktorijuma, brava, identitet i klasifikacija početnog stanja (odeljci 14, 14.1, 14.2, 16.1). */
class DataDirectoryTest extends EngineTestSupport {

    private DataLayout layout() {
        return new DataLayout(dataDir);
    }

    private static List<String> names(Path dir) throws Exception {
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            java.util.List<String> out = new java.util.ArrayList<>();
            s.forEach(p -> out.add(p.getFileName().toString()));
            java.util.Collections.sort(out);
            return out;
        }
    }

    @Test
    void firstInitializationCreatesTheMandatoryLayoutWithInitialValues() throws Exception {
        Engine engine = open();

        assertTrue(Files.isRegularFile(layout().lockFile()));
        for (Path dir : List.of(layout().lsmDir(), layout().walDir(), layout().sstDir(), layout().tmpDir())) {
            assertTrue(Files.isDirectory(dir), dir.toString());
        }
        Map<String, Object> node = FlatJson.parse(Files.readString(layout().nodeJson()));
        assertEquals(1L, node.get("formatVersion"));
        assertEquals("standalone", node.get("nodeId"));

        Map<String, Object> manifest = FlatJson.parse(Files.readString(layout().manifest()));
        assertEquals(2L, manifest.get("formatVersion"));
        assertTrue(((String) manifest.get("checksum")).matches("[0-9a-f]{8}"), "the initial manifest carries its checksum");
        assertEquals(0L, manifest.get("generation"));
        assertEquals(1L, manifest.get("nextTableId"));
        assertEquals(0L, manifest.get("flushedThroughSequence"));
        assertEquals(List.of(), manifest.get("sstables"));

        // korak 4: prvi aktivni WAL je segment 1, samo zaglavlje; sledeći redni broj je 1; generacija MemTable 1
        assertEquals(List.of("wal-00000000000000000001.log"), names(layout().walDir()));
        assertEquals(24, Files.size(layout().walFile(1)));
        assertEquals(1, engine.nextSequence());
        assertEquals(List.of(1L), engine.status().active().walSegmentIds());
        assertEquals(1, engine.status().active().generation());
        assertEquals(List.of(), names(layout().tmpDir()), "tmp/ is never a source of state and is left empty");
    }

    @Test
    void onlyOneOwnerMayOpenTheDirectoryAtATime() throws Exception {
        Engine first = open();
        assertThrows(DataDirectoryException.class, () -> open());
        first.close();
        open(); // brava je oslobođena zatvaranjem
    }

    @Test
    void failedOpenReleasesTheLock() throws Exception {
        open().close();
        Files.write(layout().walFile(1), new byte[3]); // oštećen WAL
        assertThrows(WalCorruptionException.class, () -> open());
        assertThrows(WalCorruptionException.class, () -> open()); // a ne DataDirectoryException zbog brave
    }

    @Test
    void differentNodeIdIsRejectedAndNothingIsRewritten() throws Exception {
        open().close();
        String before = Files.readString(layout().nodeJson());
        assertThrows(DataDirectoryException.class, () -> open(config().withNodeId("other")));
        assertEquals(before, Files.readString(layout().nodeJson()));
    }

    @Test
    void unreadableNodeIdentityIsRejectedInsteadOfSilentlyRecreated() throws Exception {
        open().close();
        Files.writeString(layout().nodeJson(), "not json");
        assertThrows(DataDirectoryException.class, () -> open());
        Files.writeString(layout().nodeJson(), "{\"formatVersion\": 2, \"nodeId\": \"standalone\"}");
        assertThrows(DataDirectoryException.class, () -> open());
    }

    @Test
    void manifestWithoutNodeJsonIsNotAnEmptyVolume() throws Exception {
        open().close();
        Files.delete(layout().nodeJson());
        assertThrows(DataDirectoryException.class, () -> open());
    }

    @Test
    void walWithoutManifestIsNotAnEmptyVolume() throws Exception {
        Engine e = open();
        e.put("a", b("1"));
        e.close();
        Files.delete(layout().manifest());
        assertThrows(DataDirectoryException.class, () -> open());
    }

    @Test
    void walWithoutAnyMetadataIsNotAnEmptyVolume() throws Exception {
        open().close();
        Files.delete(layout().manifest());
        Files.delete(layout().nodeJson());
        assertThrows(DataDirectoryException.class, () -> open());
    }

    @Test
    void validNodeAndNoWalAndNoManifestResumesInitializationFromStepThree() throws Exception {
        open().close();
        Files.delete(layout().manifest());
        Files.delete(layout().walFile(1));
        Engine engine = open();
        assertTrue(Files.isRegularFile(layout().manifest()));
        assertEquals(1, engine.nextSequence());
    }

    @Test
    void directoriesWithoutNodeJsonRestartInitializationFromStepOne() throws Exception {
        Files.createDirectories(layout().walDir());
        Files.createDirectories(layout().sstDir());
        Files.createDirectories(layout().tmpDir());
        Files.writeString(layout().tmpDir().resolve("node.json.leftover.tmp"), "half written");
        Engine engine = open();
        assertTrue(Files.isRegularFile(layout().nodeJson()));
        assertEquals(List.of(), names(layout().tmpDir()));
        assertEquals(1, engine.nextSequence());
    }

    @Test
    void missingRequiredDirectoryAfterMetadataWasPublishedIsAnError() throws Exception {
        open().close();
        Files.delete(layout().sstDir());
        assertThrows(DataDirectoryException.class, () -> open());
    }

    @Test
    void manifestThatReferencesMissingTablesOrClaimsFlushedDataWithoutTablesIsRefused() throws Exception {
        open().close();
        String base = "{\"formatVersion\":2,\"generation\":%d,\"nextTableId\":2,\"flushedThroughSequence\":%d,"
                + "\"sstables\":%s}";
        Files.writeString(layout().manifest(), ManifestSeal.seal(String.format(base, 1, 0, "[1]")));
        assertThrows(DataDirectoryException.class, () -> open());
        Files.writeString(layout().manifest(), ManifestSeal.seal(String.format(base, 1, 7, "[]")));
        assertThrows(DataDirectoryException.class, () -> open());
        Files.writeString(layout().manifest(), ManifestSeal.seal("{\"formatVersion\":2}"));
        assertThrows(DataDirectoryException.class, () -> open());
    }

    @Test
    void leftoverTmpFilesAreRemovedButTheirWalIdsStillCountForAllocation() throws Exception {
        open().close();
        Files.writeString(layout().tmpDir().resolve("wal-00000000000000000009.deadbeef.tmp"), "partial");
        Files.writeString(layout().tmpDir().resolve("MANIFEST.json.cafe.tmp"), "partial");

        Engine engine = open();

        assertEquals(List.of(), names(layout().tmpDir()));
        assertEquals(List.of(10L), engine.status().active().walSegmentIds(), "max(1, 1 + greatest id in wal/ or tmp/)");
    }

    @Test
    void walIdAllocationLeavesGapsAboveTheGreatestExistingSegment() throws Exception {
        open().close();
        Files.write(layout().walFile(5), TestWal.segment(5, TestWal.put("a", 1, "x")));
        Engine engine = open();
        assertEquals(List.of(6L), engine.status().active().walSegmentIds());
    }

    @Test
    void validEmptySegmentsLeftByACrashAreRetiredOnlyAfterTheNewActiveOneIsDurable() throws Exception {
        open().close();                       // wal-1: prazan
        assertEquals(List.of(1L), TestWal.ids(dataDir));
        Engine engine = open();               // wal-2 postaje aktivan, prazan wal-1 se povlači
        assertEquals(List.of(2L), TestWal.ids(dataDir));
        assertEquals(List.of(2L), engine.status().active().walSegmentIds());
    }

    @Test
    void segmentsWithRecordsAreNeverRetired() throws Exception {
        Engine e = open();
        e.put("a", b("1"));
        e.close();
        open().close();
        open().close();
        assertTrue(TestWal.ids(dataDir).contains(1L));
        assertEquals(1, TestWal.read(layout().walFile(1), 1).size());
    }

    @Test
    void namesThatAreNotSyntacticallyValidWalFilesAreIgnored() throws Exception {
        open().close();
        Files.writeString(layout().walDir().resolve("wal-1.log"), "not a segment");
        Files.writeString(layout().walDir().resolve("notes.txt"), "hello");
        Engine engine = open();
        assertFalse(engine.status().failed());
    }

    /**
     * Odeljak 21.4, poslednja stavka (S214-03): ako se siguran aktivni WAL ne može stvoriti, pokretanje se prekida.
     * Stvarna greška bez failpoint-a: sledeći ID segmenta je zauzet direktorijumom (WAL ID alokator broji samo obične
     * fajlove), pa atomsko preimenovanje bez zamene ne uspeva. Force zaglavlja se ne može ubaciti bez failpoint-a (Deo V).
     */
    @Test
    void failingToCreateTheActiveWalAbortsStartupAndReleasesTheLock() throws Exception {
        open().close();                                   // wal-1 postoji; sledeći ID je 2
        Path blocker = layout().walFile(2);
        Files.createDirectory(blocker);

        java.io.IOException e = assertThrows(java.io.IOException.class, () -> Engine.open(EngineConfig.of(dataDir)
                .withAutoFlush(false)));
        assertTrue(e instanceof java.nio.file.FileAlreadyExistsException, "creation failed: " + e);
        assertTrue(Files.isDirectory(blocker), "nothing was repaired or overwritten");

        Files.delete(blocker);                            // isti direktorijum: LOCK je pušten, pokretanje sada uspeva
        Engine engine = open();
        assertEquals(EngineState.SERVING, engine.status().state());
    }
}
