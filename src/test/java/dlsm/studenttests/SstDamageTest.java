package dlsm.studenttests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** {@link SstDamage}: izmene su tačno one koje beleže (jedan bajt, prefiks, polje), a manifest posle izmene polja ostaje važeći sa ispravnom sumom. */
class SstDamageTest {

    @TempDir
    Path dir;

    private static final String BODY = "{\n  \"formatVersion\": 2,\n  \"generation\": 2,\n  \"sstables\": [\n    {\n      \"tableId\": 1,\n      \"file\": \"sst-00000000000000000001.sst\",\n"
            + "      \"minKey\": \"a-00000\",\n      \"minSequence\": 1,\n      \"maxSequence\": 500,\n      \"entryCount\": 500\n    },\n    {\n      \"tableId\": 2,\n"
            + "      \"minSequence\": 501,\n      \"entryCount\": 400\n    }\n  ],\n";

    @Test
    void aSealedManifestHasTheDocumentedTailAndAnIndependentChecksum() {
        byte[] file = SstDamage.sealManifest(BODY);
        assertEquals(BODY, SstDamage.manifestBody(file));
        String text = new String(file, StandardCharsets.UTF_8);
        String stored = text.substring(text.length() - 27 + 15, text.length() - 27 + 23);
        java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(BODY.getBytes(StandardCharsets.UTF_8));
        assertEquals(String.format("%08x", crc.getValue()), stored);
        assertThrows(ScenarioFailure.class, () -> SstDamage.manifestBody("{}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void editingATableFieldChangesExactlyThatFieldOfThatTableAndReseals() throws Exception {
        Path manifest = dir.resolve("MANIFEST.json");
        Files.write(manifest, SstDamage.sealManifest(BODY));
        Trace trace = new Trace();
        String[] change = SstDamage.editTableField(manifest, 2, "entryCount", old -> Long.toString(Long.parseLong(old) + 1), trace);
        assertArrayEquals(new String[] {"400", "401"}, change);
        String body = SstDamage.manifestBody(Files.readAllBytes(manifest));
        assertEquals(BODY.replace("\"entryCount\": 400", "\"entryCount\": 401"), body, "nothing else may change, table 1's entryCount 500 included");
        String text = Files.readString(manifest);
        java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(body.getBytes(StandardCharsets.UTF_8));
        assertTrue(text.endsWith("\"checksum\": \"" + String.format("%08x", crc.getValue()) + "\"\n}\n"), "the checksum matches the edited body");
        String[] quoted = SstDamage.editTableField(manifest, 1, "minKey", old -> old.substring(0, old.length() - 1) + "0\"", trace);
        assertEquals("\"a-00000\"", quoted[0]);
        assertEquals("\"a-000000\"", quoted[1]);
        assertThrows(ScenarioFailure.class, () -> SstDamage.editTableField(manifest, 9, "entryCount", o -> "1", trace));
        assertThrows(ScenarioFailure.class, () -> SstDamage.editTableField(manifest, 1, "entryCount", o -> o, trace), "an unchanged value is not damage");
    }

    @Test
    void flippingTruncatingAndRemovingChangeExactlyWhatTheTraceSays() throws Exception {
        Path f = dir.resolve("x.bin");
        byte[] original = new byte[100];
        for (int i = 0; i < original.length; i++) {
            original[i] = (byte) i;
        }
        Files.write(f, original);
        Trace trace = new Trace();
        FileMutator.Change c = SstDamage.flipByte(f, 40, 0x04, trace);
        byte[] flipped = Files.readAllBytes(f);
        assertEquals(40 ^ 0x04, flipped[40] & 0xFF);
        assertEquals(40, c.oldByte());
        for (int i = 0; i < original.length; i++) {
            if (i != 40) {
                assertEquals(original[i], flipped[i], "only byte 40 may change");
            }
        }
        assertThrows(ScenarioFailure.class, () -> SstDamage.flipByte(f, 100, 1, trace));
        assertThrows(IllegalArgumentException.class, () -> SstDamage.flipByte(f, 1, 0, trace));
        assertEquals(100, SstDamage.truncate(f, 60, trace));
        assertArrayEquals(Arrays.copyOf(flipped, 60), Files.readAllBytes(f));
        assertThrows(ScenarioFailure.class, () -> SstDamage.truncate(f, 60, trace), "not shorter");
        SstDamage.remove(f, trace);
        assertFalse(Files.exists(f));
    }

    @Test
    void digestsCoverEveryRegularFileAndDetectAnyChange() throws Exception {
        Files.createDirectories(dir.resolve("lsm/sst"));
        Files.writeString(dir.resolve("lsm/MANIFEST.json"), "m");
        Files.writeString(dir.resolve("lsm/sst/a.sst"), "a");
        Files.writeString(dir.resolve("LOCK"), "l");
        Map<String, String> before = SstDamage.digests(dir);
        assertEquals(java.util.Set.of("LOCK", "lsm/MANIFEST.json", "lsm/sst/a.sst"), before.keySet());
        SstPhase2Oracles.filesUntouched(before, SstDamage.digests(dir), "w");
        Files.writeString(dir.resolve("lsm/sst/a.sst"), "b");
        assertThrows(ScenarioFailure.class, () -> SstPhase2Oracles.filesUntouched(before, SstDamage.digests(dir), "w"));
        Files.writeString(dir.resolve("lsm/sst/a.sst"), "a");
        Files.delete(dir.resolve("LOCK"));
        assertThrows(ScenarioFailure.class, () -> SstPhase2Oracles.filesUntouched(before, SstDamage.digests(dir), "w"));
    }
}
