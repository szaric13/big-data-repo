package dlsm.studenttests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.*;

/** {@link CmpFixture}: zamena identiteta tabela menja tačno ID u zaglavlju/footeru (uz nove sume) i polja sadržaja u manifestu (uz novu sumu). */
class CmpFixtureTest {

    @TempDir
    Path dir;

    private static long crc(byte[] b, int from, int len) {
        CRC32C c = new CRC32C();
        c.update(b, from, len);
        return c.getValue();
    }

    /** Sintetička slika: zaglavlje(24) + telo + footer(360) sa ispravnim sumama; telo je prepoznatljivo. */
    private static byte[] image(long id, int bodyLength, int fill) {
        byte[] b = new byte[24 + bodyLength + 360];
        ByteBuffer buf = ByteBuffer.wrap(b);
        buf.put("LSMSST01".getBytes(StandardCharsets.US_ASCII));
        buf.putShort(8, (short) 1);
        buf.putLong(12, id);
        buf.putInt(20, (int) crc(b, 0, 20));
        Arrays.fill(b, 24, 24 + bodyLength, (byte) fill);
        int f = 24 + bodyLength;
        System.arraycopy("LSMSFT01".getBytes(StandardCharsets.US_ASCII), 0, b, f, 8);
        buf.putShort(f + 8, (short) 1);
        buf.putLong(f + 12, id);
        buf.putInt(f + 356, (int) crc(b, f, 356));
        return b;
    }

    @Test
    void withTableIdChangesOnlyTheIdAndTheTwoChecksums() {
        byte[] original = image(3, 50, 7);
        byte[] patched = CmpFixture.withTableId(original, 1);
        assertEquals(1, CmpFixture.tableIdOf(patched));
        assertEquals(original.length, patched.length);
        int f = patched.length - 360;
        assertEquals(1, ByteBuffer.wrap(patched).getLong(f + 12));
        assertEquals(crc(patched, 0, 20), ByteBuffer.wrap(patched).getInt(20) & 0xFFFFFFFFL);
        assertEquals(crc(patched, f, 356), ByteBuffer.wrap(patched).getInt(f + 356) & 0xFFFFFFFFL);
        for (int i = 0; i < original.length; i++) {
            boolean idOrCrc = (i >= 12 && i < 24) || (i >= f + 12 && i < f + 20) || (i >= f + 356);
            if (!idOrCrc) {
                assertEquals(original[i], patched[i], "byte " + i + " must stay identical");
            }
        }
        assertArrayEquals(original, CmpFixture.withTableId(patched, 3), "patching back restores the original image");
    }

    @Test
    void anImageWithAWrongChecksumOrDisagreeingIdsIsRefusedBeforeAnyChange() {
        byte[] badHeader = image(3, 50, 7);
        badHeader[5] ^= 1;
        assertThrows(ScenarioFailure.class, () -> CmpFixture.withTableId(badHeader, 1));
        byte[] badFooter = image(3, 50, 7);
        badFooter[badFooter.length - 100] ^= 1;
        assertThrows(ScenarioFailure.class, () -> CmpFixture.withTableId(badFooter, 1));
        assertThrows(ScenarioFailure.class, () -> CmpFixture.withTableId(new byte[100], 1));
        byte[] mismatch = image(3, 50, 7);
        int f = mismatch.length - 360;
        ByteBuffer.wrap(mismatch).putLong(f + 12, 9);
        ByteBuffer.wrap(mismatch).putInt(f + 356, (int) crc(mismatch, f, 356));
        assertThrows(ScenarioFailure.class, () -> CmpFixture.withTableId(mismatch, 1));
    }

    private static String entry(long id, String minKey, long minSeq, long maxSeq, long entries, long size, boolean last) {
        return "    {\n      \"tableId\": " + id + ",\n      \"file\": \"" + VolumeFiles.sstName(id) + "\",\n      \"minKey\": \"" + minKey + "\",\n      \"maxKey\": \"z\",\n"
                + "      \"minSequence\": " + minSeq + ",\n      \"maxSequence\": " + maxSeq + ",\n      \"entryCount\": " + entries + ",\n      \"sizeBytes\": " + size + "\n    }" + (last ? "\n" : ",\n");
    }

    @Test
    void swappingTwoTablesExchangesTheirContentsAndManifestMetadataButNotTheirIdentity() throws Exception {
        Path volume = dir.resolve("vol");
        Files.createDirectories(VolumeFiles.sstDir(volume));
        Files.createDirectories(VolumeFiles.manifestFile(volume).getParent());
        byte[] one = image(1, 40, 1);
        byte[] two = image(2, 60, 2);
        Files.write(VolumeFiles.sstDir(volume).resolve(VolumeFiles.sstName(1)), one);
        Files.write(VolumeFiles.sstDir(volume).resolve(VolumeFiles.sstName(2)), two);
        String body = "{\n  \"formatVersion\": 2,\n  \"generation\": 2,\n  \"sstables\": [\n" + entry(1, "a", 1, 3, 3, 424, false) + entry(2, "b", 4, 6, 3, 444, true) + "  ],\n";
        Files.write(VolumeFiles.manifestFile(volume), SstDamage.sealManifest(body));
        Trace trace = new Trace();

        CmpFixture.swapTableContents(volume, 1, 2, trace);

        byte[] newOne = Files.readAllBytes(VolumeFiles.sstDir(volume).resolve(VolumeFiles.sstName(1)));
        byte[] newTwo = Files.readAllBytes(VolumeFiles.sstDir(volume).resolve(VolumeFiles.sstName(2)));
        assertEquals(1, CmpFixture.tableIdOf(newOne), "the file named for table 1 still says it is table 1");
        assertEquals(2, CmpFixture.tableIdOf(newTwo));
        assertEquals(two.length, newOne.length, "table 1 now holds the former content of table 2");
        assertEquals(one.length, newTwo.length);
        assertEquals(2, newOne[30], "payload of the former table 2");
        assertEquals(1, newTwo[30], "payload of the former table 1");
        byte[] manifest = Files.readAllBytes(VolumeFiles.manifestFile(volume));
        String after = SstDamage.manifestBody(manifest);
        assertEquals("\"b\"", CmpFixture.manifestField(after, 1, "minKey"));
        assertEquals("\"a\"", CmpFixture.manifestField(after, 2, "minKey"));
        assertEquals("4", CmpFixture.manifestField(after, 1, "minSequence"));
        assertEquals("6", CmpFixture.manifestField(after, 1, "maxSequence"));
        assertEquals("1", CmpFixture.manifestField(after, 2, "minSequence"));
        assertEquals("444", CmpFixture.manifestField(after, 1, "sizeBytes"));
        assertEquals("424", CmpFixture.manifestField(after, 2, "sizeBytes"));
        assertEquals("\"" + VolumeFiles.sstName(1) + "\"", CmpFixture.manifestField(after, 1, "file"), "identity fields stay in place");
        assertEquals("\"" + VolumeFiles.sstName(2) + "\"", CmpFixture.manifestField(after, 2, "file"));
        String text = new String(manifest, StandardCharsets.UTF_8);
        assertTrue(text.endsWith("\"checksum\": \"" + SstDamage.manifestChecksum(after.getBytes(StandardCharsets.UTF_8)) + "\"\n}\n"), "the manifest is sealed again");
        assertThrows(ScenarioFailure.class, () -> CmpFixture.swapTableContents(volume, 1, 1, trace));
        assertThrows(java.io.IOException.class, () -> CmpFixture.swapTableContents(volume, 1, 9, trace), "an unknown table is refused before anything is changed");
    }
}
