package dlsm.engine;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.zip.CRC32C;

/**
 * Bloom filter SSTable-a (odeljak 17.5), tačno RECOMMENDED BASELINE.
 *
 * <ul>
 *   <li>{@code m = max(64, 10 * n)} bitova, zaokruženo naviše na cele bajtove;</li>
 *   <li>{@code k = 7} proba; heš: SHA-256 ASCII ključa, {@code h1} = bajtovi 0..7, {@code h2} = bajtovi 8..15
 *       (big-endian {@code long}), {@code h2 |= 1}; proba {@code i}: {@code Long.remainderUnsigned(h1 + i*h2, m)};</li>
 *   <li>bit {@code p} je bit {@code (p & 7)} (od najmanje značajnog) bajta {@code p >>> 3};</li>
 *   <li>oblast na disku (big-endian): {@code u16 hashAlgorithm=1, u16 probes, u64 bitCount, u64 entryCount,
 *       bajtovi filtera, u32 CRC32C svih prethodnih bajtova}.</li>
 * </ul>
 */
final class BloomFilter {

    static final int ALGORITHM_SHA256_DOUBLE = 1;
    static final int PROBES = 7;
    /** 2 + 2 + 8 + 8 bajtova zaglavlja oblasti i 4 bajta kontrolne sume. */
    static final int REGION_OVERHEAD = 24;
    private static final long MAX_BYTES = Integer.MAX_VALUE - 16L;

    private final long bitCount;
    private final byte[] bits;

    private BloomFilter(long bitCount, byte[] bits) {
        this.bitCount = bitCount;
        this.bits = bits;
    }

    /** {@code max(64, 10 * entries)}. */
    static long bitCountFor(long entries) {
        if (entries < 0 || entries > Long.MAX_VALUE / 10) {
            throw new IllegalArgumentException("entry count out of range: " + entries);
        }
        return Math.max(64, 10 * entries);
    }

    static BloomFilter create(long entries) {
        long m = bitCountFor(entries);
        long bytes = (m + 7) / 8;
        if (bytes > MAX_BYTES) {
            throw new IllegalArgumentException("Bloom filter would be too large for " + entries + " entries");
        }
        return new BloomFilter(m, new byte[(int) bytes]);
    }

    long bitCount() {
        return bitCount;
    }

    int byteLength() {
        return bits.length;
    }

    void add(String key) {
        long[] h = hashes(key);
        for (int i = 0; i < PROBES; i++) {
            long p = position(h, i);
            bits[(int) (p >>> 3)] |= (byte) (1 << (p & 7));
        }
    }

    /** {@code false}: ključ je SIGURNO odsutan. {@code true}: možda prisutan (lažno pozitivni su dozvoljeni). */
    boolean mightContain(String key) {
        long[] h = hashes(key);
        for (int i = 0; i < PROBES; i++) {
            long p = position(h, i);
            if ((bits[(int) (p >>> 3)] & (1 << (p & 7))) == 0) {
                return false;
            }
        }
        return true;
    }

    private long position(long[] h, int probe) {
        return Long.remainderUnsigned(h[0] + probe * h[1], bitCount);
    }

    private static long[] hashes(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.US_ASCII));
            ByteBuffer b = ByteBuffer.wrap(digest).order(ByteOrder.BIG_ENDIAN);
            long h1 = b.getLong(0);
            long h2 = b.getLong(8) | 1L;
            return new long[] {h1, h2};
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the format", e);
        }
    }

    /** Serijalizovana oblast (odeljak 17.5): metapodaci filtera zaštićeni kontrolnom sumom. */
    byte[] encode(long entryCount) {
        ByteBuffer b = ByteBuffer.allocate(REGION_OVERHEAD + bits.length).order(ByteOrder.BIG_ENDIAN);
        b.putShort((short) ALGORITHM_SHA256_DOUBLE);
        b.putShort((short) PROBES);
        b.putLong(bitCount);
        b.putLong(entryCount);
        b.put(bits);
        CRC32C crc = new CRC32C();
        crc.update(b.array(), 0, b.position());
        b.putInt((int) crc.getValue());
        return b.array();
    }

    /** Rezultat dekodiranja: filter i broj ključeva koje je writer upisao. */
    record Decoded(BloomFilter filter, long entryCount) {
    }

    /** Dužina se proverava PRE dodele; kontrolna suma, algoritam, broj proba i odnos {@code m}/{@code n} se odbijaju. */
    static Decoded decode(byte[] region, String where) {
        if (region.length < REGION_OVERHEAD + 8) {
            throw new SSTableCorruptionException(where + ": Bloom region too short: " + region.length, CorruptionCategory.FRAMING);
        }
        ByteBuffer b = ByteBuffer.wrap(region).order(ByteOrder.BIG_ENDIAN);
        CRC32C crc = new CRC32C();
        crc.update(region, 0, region.length - 4);
        if ((int) crc.getValue() != b.getInt(region.length - 4)) {
            throw new SSTableCorruptionException(where + ": Bloom region checksum mismatch", CorruptionCategory.CHECKSUM);
        }
        int algorithm = b.getShort(0) & 0xFFFF;
        int probes = b.getShort(2) & 0xFFFF;
        long m = b.getLong(4);
        long n = b.getLong(12);
        if (algorithm != ALGORITHM_SHA256_DOUBLE) {
            throw new SSTableCorruptionException(where + ": unsupported Bloom hash algorithm " + algorithm, CorruptionCategory.FORMAT);
        }
        if (probes != PROBES) {
            throw new SSTableCorruptionException(where + ": unsupported Bloom probe count " + probes, CorruptionCategory.FORMAT);
        }
        if (n < 0 || n > Long.MAX_VALUE / 10) {
            throw new SSTableCorruptionException(where + ": Bloom entry count out of range: " + n, CorruptionCategory.FRAMING);
        }
        if (m < Math.max(64, 10 * n)) {
            throw new SSTableCorruptionException(where + ": Bloom bit count " + m + " is below max(64, 10*n) for n=" + n, CorruptionCategory.CONSISTENCY);
        }
        long expectedBytes = (m + 7) / 8; // m <= 2^63-1 pa nema prekoračenja
        if (expectedBytes != region.length - REGION_OVERHEAD) {
            throw new SSTableCorruptionException(where + ": Bloom region length does not match its bit count", CorruptionCategory.CONSISTENCY);
        }
        byte[] bits = new byte[(int) expectedBytes]; // region.length je stvarna, već pročitana dužina
        System.arraycopy(region, 20, bits, 0, bits.length);
        int usedBitsInLastByte = (int) (m & 7);
        if (usedBitsInLastByte != 0 && (bits[bits.length - 1] & (0xFF << usedBitsInLastByte)) != 0) {
            throw new SSTableCorruptionException(where + ": Bloom padding bits are not zero", CorruptionCategory.FORMAT);
        }
        return new Decoded(new BloomFilter(m, bits), n);
    }
}
