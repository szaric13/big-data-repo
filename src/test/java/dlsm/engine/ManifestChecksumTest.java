package dlsm.engine;

import static dlsm.engine.InspectorTestSupport.inspect;
import static dlsm.engine.InspectorTestSupport.obj;
import static dlsm.engine.SSTableTestSupport.install;
import static dlsm.engine.SSTableTestSupport.layout;
import static dlsm.engine.SSTableTestSupport.manifestOf;
import static dlsm.engine.SSTableTestSupport.put;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.InspectorTestSupport.Run;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Kontrolna suma manifesta, verzija 2 (FORMAT.md; odluka tima, razlog: I7). Promenjena cifra koja ostaje važeći JSON
 * mora biti MISMATCH, nikad tihi prihvat koji preskače WAL zapise.
 */
class ManifestChecksumTest {

    @TempDir
    Path dir;

    /** Volumen sa jednom objavljenom tabelom (a@1, b@2) i manifestom generacije 1. */
    private DataLayout volume() throws Exception {
        DataLayout l = layout(dir);
        SSTableMeta t = install(l, 1, put("a", 1, "A"), put("b", 2, "B"));
        Files.writeString(l.manifest(), manifestOf(1, 2, 2, t).toJson());
        return l;
    }

    private static ManifestException rejected(DataLayout l) {
        return assertThrows(ManifestException.class, () -> ManifestStore.load(l));
    }

    private static void assertChecksumMismatch(ManifestException e) {
        assertEquals(CorruptionCategory.CHECKSUM, e.category());
        assertEquals("checksum", e.location());
        assertEquals("MANIFEST.json", e.file());
        assertFalse(e instanceof ManifestUnsupportedVersionException);
    }

    // ---------- promenjena cifra: MISMATCH, ne tihi prihvat ----------

    @Test
    void aChangedDigitInFlushedThroughSequenceIsAMismatchAndNotASilentAcceptance() throws Exception {
        DataLayout l = volume();
        String good = Files.readString(l.manifest());
        String tampered = good.replace("\"flushedThroughSequence\": 2", "\"flushedThroughSequence\": 9");
        assertNotEquals(good, tampered);
        // bez sume bi ovo bilo potpuno važeće stanje koje tiho preskače WAL zapise 3..9 (to je rupa koju suma zatvara)
        assertEquals(9, ManifestStore.parse(ManifestSeal.reseal(tampered)).flushedThroughSequence());
        Files.writeString(l.manifest(), tampered);
        assertChecksumMismatch(rejected(l));
    }

    @Test
    void aChangedDigitInNextTableIdIsAMismatchAndNotASilentAcceptance() throws Exception {
        DataLayout l = volume();
        String good = Files.readString(l.manifest());
        String tampered = good.replace("\"nextTableId\": 2", "\"nextTableId\": 7");
        assertNotEquals(good, tampered);
        assertEquals(7, ManifestStore.parse(ManifestSeal.reseal(tampered)).nextTableId());
        Files.writeString(l.manifest(), tampered);
        assertChecksumMismatch(rejected(l));
    }

    @Test
    void everySingleByteCorruptionOfTheFileIsRefused() throws Exception {
        DataLayout l = volume();
        byte[] good = Files.readAllBytes(l.manifest());
        for (int i = 0; i < good.length; i++) {
            byte[] bad = good.clone();
            bad[i] ^= 0x01;
            Files.write(l.manifest(), bad);
            int at = i;
            assertThrows(ManifestException.class, () -> ManifestStore.load(l), "byte " + at + " flipped");
        }
        Files.write(l.manifest(), good);
        assertEquals(1, ManifestStore.load(l).generation(), "the untouched file still loads");
    }

    // ---------- dokumentovana odluka: suma pokriva svaki bajt tela ----------

    @Test
    void unrelatedWhitespaceAndFieldOrderAreCoveredToo() throws Exception {
        DataLayout l = volume();
        String good = Files.readString(l.manifest());
        Files.writeString(l.manifest(), good.replace("\"generation\": 1", "\"generation\":  1"));       // razmak
        assertChecksumMismatch(rejected(l));
        Files.writeString(l.manifest(), good.replace("{\n", "{\n\n"));                                  // prazan red
        assertChecksumMismatch(rejected(l));
        String reordered = good.replace("  \"generation\": 1,\n  \"nextTableId\": 2,\n", "  \"nextTableId\": 2,\n  \"generation\": 1,\n");
        assertNotEquals(good, reordered);
        Files.writeString(l.manifest(), reordered);                                                     // redosled polja
        assertChecksumMismatch(rejected(l));
        Files.writeString(l.manifest(), good.replace("\"sstables\": [", "\"extra\": 1,\n  \"sstables\": ["));   // dodato polje
        assertChecksumMismatch(rejected(l));
        Files.writeString(l.manifest(), good);
        assertEquals(1, ManifestStore.load(l).generation());
    }

    // ---------- rep fajla ----------

    @Test
    void aDamagedOrMissingTrailerIsAChecksumFailureForAVersionTwoFile() throws Exception {
        DataLayout l = volume();
        String good = Files.readString(l.manifest());
        String hex = ManifestStore.checksumInfo(good).stored();
        String[] bad = {
                good.replace(hex, hex.toUpperCase().equals(hex) ? hex.replace('0', 'f') : hex.toUpperCase()),   // velika slova
                good.replace(hex, "zzzzzzzz"),                                                                    // nije heksadecimalno
                good.replace(hex, hex.substring(1)),                                                              // prekratka
                good.substring(0, good.length() - 5),                                                             // skraćen fajl
                good.substring(0, good.length() - Manifest.TRAILER_LENGTH) .replaceAll(",\\n$", "\n") + "}\n",    // rep uklonjen
                good.replace("\"checksum\"", "\"checksun\""),                                                     // preimenovano polje
        };
        for (int i = 0; i < bad.length; i++) {
            Files.writeString(l.manifest(), bad[i]);
            ManifestException e = rejected(l);
            // skraćen fajl (i) više nije JSON; ostali su važeći JSON verzije 2 sa oštećenim ili nedostajućim repom
            if (i == 3) {
                assertEquals(CorruptionCategory.MANIFEST_INVALID, e.category(), "truncated: not JSON any more");
            } else {
                assertChecksumMismatch(e);
            }
        }
    }

    @Test
    void aVersionOneManifestIsUnsupportedAndIsNeverMigrated() throws Exception {
        DataLayout l = volume();
        String v1 = ManifestSeal.v1(Files.readString(l.manifest()));
        assertTrue(v1.contains("\"formatVersion\": 1") && !v1.contains("checksum"));
        Files.writeString(l.manifest(), v1);
        ManifestException e = rejected(l);
        assertTrue(e instanceof ManifestUnsupportedVersionException, e.getMessage());
        assertEquals("formatVersion", e.location());
        assertEquals(v1, Files.readString(l.manifest()), "no migration: the file is untouched");
    }

    @Test
    void anotherVersionWithAValidChecksumIsUnsupportedButWithAStaleChecksumItIsAMismatch() throws Exception {
        DataLayout l = volume();
        String good = Files.readString(l.manifest());
        String v3 = good.replace("\"formatVersion\": 2", "\"formatVersion\": 3");
        Files.writeString(l.manifest(), v3);
        assertChecksumMismatch(rejected(l));                      // suma se proverava PRE tumačenja verzije
        Files.writeString(l.manifest(), ManifestSeal.reseal(v3));
        assertTrue(rejected(l) instanceof ManifestUnsupportedVersionException);
    }

    // ---------- pokretanje, oporavak, održavanje ----------

    private EngineConfig config() {
        return EngineConfig.of(dir).withAutoFlush(false);
    }

    @Test
    void startupWithAChecksumFailureIsFailedWithADiagnosisAndNeverServes() throws Exception {
        try (Engine e = Engine.open(config())) {
            e.put("a", "A".getBytes(StandardCharsets.UTF_8));
            e.flush();
        }
        DataLayout l = new DataLayout(dir);
        String good = Files.readString(l.manifest());
        Files.writeString(l.manifest(), good.replace("\"flushedThroughSequence\": 1", "\"flushedThroughSequence\": 8"));
        StartupResult r = Engine.openOrFailed(config());
        assertFalse(r.ready());
        assertNull(r.engine());
        assertEquals(EngineState.Lifecycle.FAILED, r.nodeStatus().lifecycle());
        assertEquals("MANIFEST_INVALID", r.lastFatalError().code());
        assertEquals("CHECKSUM", r.diagnostics().category());
        assertEquals("MANIFEST.json", r.diagnostics().file());
    }

    @Test
    void publishRecoveryFlushAndCompactionAllWorkWithVersionTwo() throws Exception {
        DataLayout l = new DataLayout(dir);
        try (Engine e = Engine.open(config())) {
            e.put("a", "1".getBytes(StandardCharsets.UTF_8));
            e.flush();
            e.put("b", "2".getBytes(StandardCharsets.UTF_8));
            e.flush();
            e.delete("a");
            e.flush();
            assertEquals(3, e.manifestForTests().sstables().size());
            assertTrue(e.compact().published());
        }
        String text = Files.readString(l.manifest());
        assertEquals(ManifestStore.ChecksumState.OK, ManifestStore.checksumInfo(text).state());
        assertTrue(text.contains("\"formatVersion\": 2"));
        assertTrue(text.endsWith("\"\n}\n"));
        try (Engine e = Engine.open(config())) {            // oporavak čita verziju 2
            assertEquals(Optional.empty(), e.get("a"));
            assertEquals("2", new String(e.get("b").orElseThrow(), StandardCharsets.UTF_8));
            assertEquals(4, e.manifestForTests().generation());
        }
    }

    // ---------- inspector ----------

    @Test
    void inspectReportsChecksumOkOrMismatchAndNeverTrustsFieldsOfAFailingFile() throws Exception {
        DataLayout l = volume();
        Run ok = inspect(dir, "manifest");
        assertEquals(0, ok.code(), ok.out());
        assertEquals("OK", obj(ok.json().get("checksum")).get("status"));

        String good = Files.readString(l.manifest());
        Files.writeString(l.manifest(), good.replace("\"flushedThroughSequence\": 2", "\"flushedThroughSequence\": 9"));
        Run bad = inspect(dir, "manifest");
        assertEquals(InspectSupport.EXIT_CORRUPT, bad.code());
        assertEquals("CORRUPT", bad.json().get("status"));
        Map<String, Object> c = obj(bad.json().get("checksum"));
        assertEquals("MISMATCH", c.get("status"));
        assertNotEquals(c.get("stored"), c.get("computed"));
        Map<String, Object> p = obj(obj(bad.json().get("validation")).get("problem"));
        assertEquals("CHECKSUM", p.get("category"));
        assertEquals("checksum", p.get("field"));
        assertNull(bad.json().get("flushedThroughSequence"), "an untrusted file reports no field values");
        assertNull(bad.json().get("tables"));
        assertEquals(good.replace("\"flushedThroughSequence\": 2", "\"flushedThroughSequence\": 9"),
                Files.readString(l.manifest()), "inspect never writes");
    }
}
