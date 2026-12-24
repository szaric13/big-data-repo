package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;

/** Bloom filter (odeljak 17.5). */
class BloomFilterTest {

    private static int crc(byte[] b, int off, int len) {
        CRC32C c = new CRC32C();
        c.update(b, off, len);
        return (int) c.getValue();
    }

    @Test
    void bitCountIsMaxOf64AndTenPerEntryRoundedUpToWholeBytes() {
        assertEquals(64, BloomFilter.bitCountFor(0));
        assertEquals(64, BloomFilter.bitCountFor(6));
        assertEquals(70, BloomFilter.bitCountFor(7));
        assertEquals(1000, BloomFilter.bitCountFor(100));
        assertEquals(8, BloomFilter.create(1).byteLength());
        assertEquals(9, BloomFilter.create(7).byteLength(), "70 bits -> 9 bytes");
        assertEquals(125, BloomFilter.create(100).byteLength());
    }

    @Test
    void thereAreNoFalseNegativesForAnyInsertedKeyIncludingTombstoneKeys() {
        BloomFilter f = BloomFilter.create(5000);
        for (int i = 0; i < 5000; i++) {
            f.add("key" + i);
        }
        for (int i = 0; i < 5000; i++) {
            assertTrue(f.mightContain("key" + i), "key" + i);
        }
    }

    @Test
    void falsePositiveRateOverAbsentKeysIsAtMostFivePercent() {
        BloomFilter f = BloomFilter.create(1000);
        for (int i = 0; i < 1000; i++) {
            f.add("present" + i);
        }
        int positives = 0;
        int probes = 20_000;
        for (int i = 0; i < probes; i++) {
            if (f.mightContain("absent" + i)) {
                positives++;
            }
        }
        assertTrue(positives <= probes * 5 / 100, "false positives: " + positives + "/" + probes);
        assertTrue(positives < probes, "a filter that always answers 'maybe' would be a stand-in, not a filter");
    }

    @Test
    void hashingAndBitNumberingFollowTheDocumentedBaseline() throws Exception {
        // nezavisna reimplementacija pravila iz odeljka 17.5: SHA-256, h1/h2 iz prva dva long-a, h2 neparan, 7 proba
        String[] keys = {"alpha", "beta", "gamma", "customer.0001"};
        long m = BloomFilter.bitCountFor(keys.length); // 64
        byte[] expected = new byte[(int) ((m + 7) / 8)];
        BloomFilter f = BloomFilter.create(keys.length);
        for (String key : keys) {
            f.add(key);
            ByteBuffer d = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
            long h1 = d.getLong(0);
            long h2 = d.getLong(8) | 1L;
            for (int i = 0; i < 7; i++) {
                long p = Long.remainderUnsigned(h1 + i * h2, m);
                expected[(int) (p >>> 3)] |= (byte) (1 << (p & 7));
            }
        }
        byte[] region = f.encode(keys.length);
        assertArrayEquals(expected, Arrays.copyOfRange(region, 20, region.length - 4));
    }

    @Test
    void regionLayoutIsAlgorithmProbesBitCountEntryCountBitsAndChecksum() {
        BloomFilter f = BloomFilter.create(10);
        f.add("a");
        byte[] r = f.encode(10);
        ByteBuffer b = ByteBuffer.wrap(r);
        assertEquals(1, b.getShort(0), "hash algorithm id");
        assertEquals(7, b.getShort(2), "probes");
        assertEquals(100L, b.getLong(4), "bit count");
        assertEquals(10L, b.getLong(12), "entry count");
        assertEquals(24 + 13, r.length, "20 header bytes + ceil(100/8)=13 + 4 CRC");
        assertEquals(crc(r, 0, r.length - 4), b.getInt(r.length - 4));
    }

    @Test
    void decodedFilterAnswersExactlyLikeTheOriginal() {
        BloomFilter f = BloomFilter.create(300);
        for (int i = 0; i < 300; i++) {
            f.add("k" + i);
        }
        BloomFilter.Decoded d = BloomFilter.decode(f.encode(300), "t");
        assertEquals(300, d.entryCount());
        for (int i = 0; i < 2000; i++) {
            assertEquals(f.mightContain("k" + i), d.filter().mightContain("k" + i), "k" + i);
        }
    }

    @Test
    void decodeRejectsChecksumAlgorithmProbesBitCountLengthAndPadding() {
        byte[] good = BloomFilter.create(10).encode(10); // 100 bitova: 4 bita u poslednjem bajtu su padding
        for (int i = 0; i < good.length; i++) {
            byte[] c = good.clone();
            c[i] ^= 0x01;
            int at = i;
            assertThrows(SSTableCorruptionException.class, () -> BloomFilter.decode(c, "t"), "byte " + at);
        }
        // sadržaj pogrešan, ali kontrolna suma ispravna
        int[][] edits = {{1, 2}, {3, 6}, {11, 99}, {19, 11}};
        for (int[] e : edits) { // algoritam, broj proba, m < 10*n, n veći nego što m dozvoljava
            byte[] c = good.clone();
            c[e[0]] = (byte) e[1];
            ByteBuffer.wrap(c).putInt(c.length - 4, crc(c, 0, c.length - 4));
            assertThrows(SSTableCorruptionException.class, () -> BloomFilter.decode(c, "t"), "edit at " + e[0]);
        }
        byte[] padded = good.clone();
        padded[padded.length - 5] |= (byte) 0x80; // bit van m
        ByteBuffer.wrap(padded).putInt(padded.length - 4, crc(padded, 0, padded.length - 4));
        assertThrows(SSTableCorruptionException.class, () -> BloomFilter.decode(padded, "t"), "padding bits must be zero");
        assertThrows(SSTableCorruptionException.class, () -> BloomFilter.decode(Arrays.copyOf(good, good.length - 1), "t"));
        assertThrows(SSTableCorruptionException.class, () -> BloomFilter.decode(new byte[5], "t"));
    }

    @Test
    void decodeRejectsAHugeDeclaredBitCountBeforeAllocatingAnything() {
        byte[] r = BloomFilter.create(10).encode(10);
        ByteBuffer.wrap(r).putLong(4, Long.MAX_VALUE);
        ByteBuffer.wrap(r).putInt(r.length - 4, crc(r, 0, r.length - 4));
        assertThrows(SSTableCorruptionException.class, () -> BloomFilter.decode(r, "t"));
    }

    @Test
    void creatingAFilterForAnAbsurdEntryCountFailsExplicitly() {
        assertThrows(IllegalArgumentException.class, () -> BloomFilter.create(-1));
        assertThrows(IllegalArgumentException.class, () -> BloomFilter.create(Long.MAX_VALUE));
        assertFalse(BloomFilter.create(0).mightContain("anything"));
    }
}
