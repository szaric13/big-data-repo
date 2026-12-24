package dlsm.engine;

import static dlsm.engine.SSTableTestSupport.*;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.SSTableFormat.Footer;
import dlsm.engine.SSTableFormat.IndexEntry;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;

/** Bajtovi SSTable formata (odeljci 15, 17.1-17.4): zaglavlje, footer, blok, zapis, retki indeks. */
class SSTableFormatTest {

    private static int crc(byte[] b, int off, int len) {
        CRC32C c = new CRC32C();
        c.update(b, off, len);
        return (int) c.getValue();
    }

    private static Footer sampleFooter() {
        return new Footer(5, 24, 100, 124, 40, 164, 50, 3, 1, 2, 9, "alpha", "gamma");
    }

    @Test
    void headerMatchesTheDocumentedLayoutByteForByte() {
        byte[] h = SSTableFormat.encodeHeader(5);
        assertEquals(24, h.length);
        assertArrayEquals("LSMSST01".getBytes(StandardCharsets.US_ASCII), Arrays.copyOfRange(h, 0, 8));
        assertArrayEquals(new byte[] {0, 1}, Arrays.copyOfRange(h, 8, 10), "format version 1, big-endian u16");
        assertArrayEquals(new byte[] {0, 0}, Arrays.copyOfRange(h, 10, 12), "reserved zero");
        assertArrayEquals(new byte[] {0, 0, 0, 0, 0, 0, 0, 5}, Arrays.copyOfRange(h, 12, 20), "table id, big-endian u64");
        assertEquals(crc(h, 0, 20), ByteBuffer.wrap(h).getInt(20), "CRC32C covers bytes 0..19");
        assertEquals(5L, SSTableFormat.decodeHeader(h, "t"));
    }

    @Test
    void headerRejectsBadMagicVersionReservedChecksumAndNonPositiveId() {
        for (int offset : new int[] {0, 7, 8, 9, 10, 11, 12, 19, 20, 23}) {
            byte[] h = SSTableFormat.encodeHeader(5);
            h[offset] ^= 0x01;
            assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeHeader(h, "t"), "offset " + offset);
        }
        // pogrešna verzija / rezervisano polje SA ispravnom kontrolnom sumom: odbija se zbog sadržaja, ne zbog CRC-a
        for (int offset : new int[] {9, 11}) {
            byte[] h = SSTableFormat.encodeHeader(5);
            h[offset] = 7;
            ByteBuffer.wrap(h).putInt(20, crc(h, 0, 20));
            SSTableCorruptionException e = assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeHeader(h, "t"));
            assertTrue(e.getMessage().contains("version") || e.getMessage().contains("reserved"), e.getMessage());
        }
        byte[] zero = SSTableFormat.encodeHeader(0);
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeHeader(zero, "t"));
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeHeader(new byte[23], "t"));
    }

    @Test
    void footerHasFixedSizeAndRoundTrips() {
        byte[] f = SSTableFormat.encodeFooter(sampleFooter());
        assertEquals(360, f.length);
        assertEquals("LSMSFT01", new String(f, 0, 8, StandardCharsets.US_ASCII));
        assertEquals(sampleFooter(), SSTableFormat.decodeFooter(f, "t"));
        assertEquals(crc(f, 0, 356), ByteBuffer.wrap(f).getInt(356), "CRC32C covers everything before it");
        for (int i = 100 + 5; i < 100 + 128; i++) {
            assertEquals(0, f[i], "minKey padding is zero");
        }
    }

    @Test
    void footerRejectsEveryFlippedByte() {
        byte[] good = SSTableFormat.encodeFooter(sampleFooter());
        for (int i = 0; i < good.length; i++) {
            byte[] f = good.clone();
            f[i] ^= 0x01;
            int at = i;
            assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeFooter(f, "t"), "byte " + at);
        }
    }

    @Test
    void footerRejectsUnsupportedVersionReservedPaddingAndImpossibleValuesEvenWithValidChecksum() {
        byte[][] bad = new byte[6][];
        for (int n = 0; n < bad.length; n++) {
            bad[n] = SSTableFormat.encodeFooter(sampleFooter());
        }
        bad[0][9] = 2;                                   // verzija
        bad[1][11] = 1;                                  // rezervisano
        bad[2][100 + 20] = 1;                            // padding minKey
        ByteBuffer.wrap(bad[3]).putInt(76, 0);           // blockCount = 0
        ByteBuffer.wrap(bad[4]).putLong(80, 0);          // minSequence = 0
        ByteBuffer.wrap(bad[5]).putShort(96, (short) 0); // dužina minKey = 0
        for (byte[] f : bad) {
            ByteBuffer.wrap(f).putInt(356, crc(f, 0, 356));
            assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeFooter(f, "t"));
        }
    }

    @Test
    void blockMatchesTheDocumentedLayoutByteForByte() {
        byte[] block = SSTableFormat.encodeBlock(List.of(put("a", 7, "xy"), del("b", 8)));
        // zapis PUT: kind(1) seq(8) keyLen(2) valLen(4) key value = 15+1+2 = 18; DELETE: 15+1 = 16
        ByteBuffer b = ByteBuffer.wrap(block);
        assertEquals(34, b.getInt(0), "payloadLength");
        assertEquals(2, b.getInt(4), "entryCount");
        assertEquals(1, block[8], "kind PUT = 1");
        assertEquals(7L, b.getLong(9));
        assertEquals(1, b.getShort(17));
        assertEquals(2, b.getInt(19));
        assertEquals('a', block[23]);
        assertEquals('x', block[24]);
        assertEquals('y', block[25]);
        assertEquals(2, block[26], "kind DELETE = 2");
        assertEquals(8L, b.getLong(27));
        assertEquals(0, b.getInt(37), "tombstone has no value");
        assertEquals('b', block[41]);
        assertEquals(12 + 34, block.length);
        assertEquals(crc(block, 0, 8 + 34), b.getInt(8 + 34), "CRC32C covers length, count and entries");
    }

    @Test
    void blockRoundTripKeepsTombstonesEmptyValuesAndSequences() {
        List<InternalRecord> in = List.of(put("a", 1, ""), del("b", 2), put("c", Long.MAX_VALUE, "z"));
        List<InternalRecord> out = SSTableFormat.decodeBlock(SSTableFormat.encodeBlock(in), "t");
        assertEquals(3, out.size());
        assertEquals(0, out.get(0).value().length, "empty value is a value");
        assertEquals(InternalRecord.Kind.DELETE, out.get(1).kind());
        assertEquals(Long.MAX_VALUE, out.get(2).sequence());
    }

    @Test
    void blockChecksumIsVerifiedBeforeAnyEntryIsParsed() {
        byte[] block = SSTableFormat.encodeBlock(List.of(put("a", 7, "xy")));
        for (int i = 0; i < block.length; i++) {
            byte[] c = block.clone();
            c[i] ^= 0x01;
            int at = i;
            assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeBlock(c, "t"), "byte " + at);
        }
    }

    /** Okvir bloka sa ispravnom kontrolnom sumom oko proizvoljnog sadržaja (da se proveri validacija, ne CRC). */
    private static byte[] sealed(byte[] payload, int count) {
        ByteBuffer b = ByteBuffer.allocate(12 + payload.length);
        b.putInt(payload.length).putInt(count).put(payload);
        b.putInt(crc(b.array(), 0, 8 + payload.length));
        return b.array();
    }

    private static byte[] entry(int kind, long seq, int keyLen, int valLen, String key, int valueBytes) {
        ByteBuffer b = ByteBuffer.allocate(15 + key.length() + valueBytes);
        b.put((byte) kind).putLong(seq).putShort((short) keyLen).putInt(valLen).put(key.getBytes(StandardCharsets.US_ASCII));
        return b.array();
    }

    @Test
    void blockRejectsDeclaredLengthsThatDoNotFitBeforeTrustingThem() {
        // dužina ključa veća od preostalog sadržaja bloka, uz ispravan CRC
        assertThrows(SSTableCorruptionException.class,
                () -> SSTableFormat.decodeBlock(sealed(entry(1, 1, 100, 0, "a", 0), 1), "t"));
        // dužina vrednosti ogromna (4 GiB-1) uz ispravan CRC: odbija se bez dodele memorije
        assertThrows(SSTableCorruptionException.class,
                () -> SSTableFormat.decodeBlock(sealed(entry(1, 1, 1, -1, "a", 0), 1), "t"));
        // broj zapisa veći nego što sadržaj može da sadrži
        assertThrows(SSTableCorruptionException.class,
                () -> SSTableFormat.decodeBlock(sealed(entry(1, 1, 1, 0, "a", 0), 1_000_000), "t"));
        // payloadLength koji ne odgovara fizičkoj dužini
        byte[] block = SSTableFormat.encodeBlock(List.of(put("a", 7, "xy")));
        ByteBuffer.wrap(block).putInt(0, 1 << 30);
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeBlock(block, "t"));
    }

    @Test
    void blockRejectsUnknownKindZeroSequenceInvalidKeyDeleteWithValueUnsortedAndTrailingBytes() {
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeBlock(sealed(entry(3, 1, 1, 0, "a", 0), 1), "t"));
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeBlock(sealed(entry(1, 0, 1, 0, "a", 0), 1), "t"));
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeBlock(sealed(entry(1, 1, 1, 0, "!", 0), 1), "t"));
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeBlock(sealed(entry(2, 1, 1, 1, "a", 1), 1), "t"));
        byte[] two = concat(entry(1, 1, 1, 0, "b", 0), entry(1, 2, 1, 0, "a", 0));
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeBlock(sealed(two, 2), "t"));
        byte[] trailing = concat(entry(1, 1, 1, 0, "a", 0), new byte[] {0});
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeBlock(sealed(trailing, 1), "t"));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    @Test
    void largestAllowedEntryFitsTheDocumentedMaximumBlockLength() {
        byte[] value = new byte[Engine.MAX_VALUE_BYTES];
        String key = "k".repeat(Engine.MAX_KEY_LENGTH);
        byte[] block = SSTableFormat.encodeBlock(List.of(put(key, 1, value)));
        assertEquals(SSTableFormat.MAX_BLOCK_LENGTH, block.length);
        assertEquals(1, SSTableFormat.decodeBlock(block, "t").size());
    }

    @Test
    void sparseIndexMatchesTheDocumentedLayoutAndRoundTrips() {
        List<IndexEntry> entries = List.of(new IndexEntry("alpha", 24, 100), new IndexEntry("gamma", 124, 80));
        byte[] region = SSTableFormat.encodeIndex(entries);
        ByteBuffer b = ByteBuffer.wrap(region);
        assertEquals(2, b.getInt(0), "blockCount");
        assertEquals(5, b.getShort(4), "keyLen");
        assertEquals(24L, b.getLong(6), "block offset");
        assertEquals(100, b.getInt(14), "block length");
        assertEquals("alpha", new String(region, 18, 5, StandardCharsets.US_ASCII));
        assertEquals(4 + 2 * 14 + 5 + 5 + 4, region.length);
        assertEquals(crc(region, 0, region.length - 4), b.getInt(region.length - 4));
        assertEquals(entries, SSTableFormat.decodeIndex(region, 2, "t"));
    }

    @Test
    void sparseIndexRejectsChecksumCountAndOutOfBoundsEntries() {
        byte[] region = SSTableFormat.encodeIndex(List.of(new IndexEntry("alpha", 24, 100)));
        for (int i = 0; i < region.length; i++) {
            byte[] c = region.clone();
            c[i] ^= 0x01;
            int at = i;
            assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeIndex(c, 1, "t"), "byte " + at);
        }
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeIndex(region, 2, "t"), "count differs from the footer");
        byte[] tiny = SSTableFormat.encodeIndex(List.of(new IndexEntry("alpha", 24, 3)));
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeIndex(tiny, 1, "t"), "block shorter than any block");
        byte[] huge = SSTableFormat.encodeIndex(List.of(new IndexEntry("alpha", 24, Integer.MAX_VALUE)));
        assertThrows(SSTableCorruptionException.class, () -> SSTableFormat.decodeIndex(huge, 1, "t"), "block longer than the maximum");
    }
}
