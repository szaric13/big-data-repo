package dlsm.engine;

import dlsm.engine.InternalRecord.Kind;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * Binarni format SSTable (odeljci 15, 17). Svi celi brojevi su big-endian, kontrolna suma je CRC32C.
 * Opis bajt po bajt: {@code FORMAT.md}. Raspored fajla:
 *
 * <pre>
 *   zaglavlje (24) | blokovi podataka | retki indeks | Bloom oblast | footer (360)
 * </pre>
 */
final class SSTableFormat {

    static final byte[] HEADER_MAGIC = "LSMSST01".getBytes(StandardCharsets.US_ASCII);
    static final byte[] FOOTER_MAGIC = "LSMSFT01".getBytes(StandardCharsets.US_ASCII);
    static final int FORMAT_VERSION = 1;

    static final int HEADER_LENGTH = 24;
    static final int FOOTER_LENGTH = 360;
    private static final int FOOTER_KEY_AREA = 128;

    /** Zapis u bloku: kind(1) + sequence(8) + keyLen(2) + valueLen(4) = 15 fiksnih bajtova. */
    static final int ENTRY_FIXED = 15;
    /** Okvir bloka: payloadLength(4) + entryCount(4) ... CRC(4). */
    static final int BLOCK_FRAMING = 12;
    static final int DATA_BLOCK_TARGET_BYTES = 4096;
    static final int MAX_ENTRY_BYTES = ENTRY_FIXED + Engine.MAX_KEY_LENGTH + Engine.MAX_VALUE_BYTES;
    static final int MIN_BLOCK_LENGTH = BLOCK_FRAMING + ENTRY_FIXED + 1;
    static final int MAX_BLOCK_LENGTH = BLOCK_FRAMING + Math.max(DATA_BLOCK_TARGET_BYTES, MAX_ENTRY_BYTES);

    /** Stavka retkog indeksa: keyLen(2) + offset(8) + length(4) + ključ. */
    static final int INDEX_ENTRY_FIXED = 14;

    private SSTableFormat() {
    }

    static int crc(byte[] data, int offset, int length) {
        CRC32C crc = new CRC32C();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }

    // ---------------- zaglavlje ----------------

    static byte[] encodeHeader(long tableId) {
        ByteBuffer b = ByteBuffer.allocate(HEADER_LENGTH).order(ByteOrder.BIG_ENDIAN);
        b.put(HEADER_MAGIC);
        b.putShort((short) FORMAT_VERSION);
        b.putShort((short) 0);
        b.putLong(tableId);
        b.putInt(crc(b.array(), 0, 20));
        return b.array();
    }

    /** @return ID tabele iz zaglavlja */
    static long decodeHeader(byte[] header, String where) {
        if (header.length != HEADER_LENGTH) {
            throw new SSTableCorruptionException(where + ": header has " + header.length + " bytes", CorruptionCategory.FRAMING);
        }
        ByteBuffer b = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
        if (!Arrays.equals(Arrays.copyOfRange(header, 0, 8), HEADER_MAGIC)) {
            throw new SSTableCorruptionException(where + ": bad SSTable magic", CorruptionCategory.FORMAT);
        }
        if (crc(header, 0, 20) != b.getInt(20)) {
            throw new SSTableCorruptionException(where + ": header checksum mismatch", CorruptionCategory.CHECKSUM);
        }
        int version = b.getShort(8) & 0xFFFF;
        if (version != FORMAT_VERSION) {
            throw new SSTableUnsupportedVersionException(where + ": unsupported SSTable format version " + version);
        }
        if (b.getShort(10) != 0) {
            throw new SSTableCorruptionException(where + ": reserved header field is not zero", CorruptionCategory.FORMAT);
        }
        long id = b.getLong(12);
        if (id <= 0) {
            throw new SSTableCorruptionException(where + ": table id in header is not positive: " + id, CorruptionCategory.FORMAT);
        }
        return id;
    }

    // ---------------- footer ----------------

    record Footer(long tableId, long dataOffset, long dataLength, long indexOffset, long indexLength,
                  long bloomOffset, long bloomLength, long entryCount, long blockCount,
                  long minSequence, long maxSequence, String minKey, String maxKey) {
    }

    static byte[] encodeFooter(Footer f) {
        ByteBuffer b = ByteBuffer.allocate(FOOTER_LENGTH).order(ByteOrder.BIG_ENDIAN);
        b.put(FOOTER_MAGIC);
        b.putShort((short) FORMAT_VERSION);
        b.putShort((short) 0);
        b.putLong(f.tableId());
        b.putLong(f.dataOffset());
        b.putLong(f.dataLength());
        b.putLong(f.indexOffset());
        b.putLong(f.indexLength());
        b.putLong(f.bloomOffset());
        b.putLong(f.bloomLength());
        b.putLong(f.entryCount());
        b.putInt((int) f.blockCount());
        b.putLong(f.minSequence());
        b.putLong(f.maxSequence());
        byte[] min = f.minKey().getBytes(StandardCharsets.US_ASCII);
        byte[] max = f.maxKey().getBytes(StandardCharsets.US_ASCII);
        b.putShort((short) min.length);
        b.putShort((short) max.length);
        b.put(min);
        b.position(b.position() + FOOTER_KEY_AREA - min.length);
        b.put(max);
        b.position(b.position() + FOOTER_KEY_AREA - max.length);
        b.putInt(crc(b.array(), 0, FOOTER_LENGTH - 4));
        return b.array();
    }

    static Footer decodeFooter(byte[] footer, String where) {
        if (footer.length != FOOTER_LENGTH) {
            throw new SSTableCorruptionException(where + ": footer has " + footer.length + " bytes", CorruptionCategory.FRAMING);
        }
        ByteBuffer b = ByteBuffer.wrap(footer).order(ByteOrder.BIG_ENDIAN);
        if (!Arrays.equals(Arrays.copyOfRange(footer, 0, 8), FOOTER_MAGIC)) {
            throw new SSTableCorruptionException(where + ": bad footer magic", CorruptionCategory.FORMAT);
        }
        if (crc(footer, 0, FOOTER_LENGTH - 4) != b.getInt(FOOTER_LENGTH - 4)) {
            throw new SSTableCorruptionException(where + ": footer checksum mismatch", CorruptionCategory.CHECKSUM);
        }
        int version = b.getShort(8) & 0xFFFF;
        if (version != FORMAT_VERSION) {
            throw new SSTableUnsupportedVersionException(where + ": unsupported footer format version " + version);
        }
        if (b.getShort(10) != 0) {
            throw new SSTableCorruptionException(where + ": reserved footer field is not zero", CorruptionCategory.FORMAT);
        }
        long tableId = b.getLong(12);
        long dataOffset = b.getLong(20);
        long dataLength = b.getLong(28);
        long indexOffset = b.getLong(36);
        long indexLength = b.getLong(44);
        long bloomOffset = b.getLong(52);
        long bloomLength = b.getLong(60);
        long entryCount = b.getLong(68);
        long blockCount = b.getInt(76) & 0xFFFFFFFFL;
        long minSequence = b.getLong(80);
        long maxSequence = b.getLong(88);
        int minLen = b.getShort(96) & 0xFFFF;
        int maxLen = b.getShort(98) & 0xFFFF;
        if (tableId <= 0) {
            throw new SSTableCorruptionException(where + ": footer table id is not positive", CorruptionCategory.FORMAT);
        }
        for (long v : new long[] {dataOffset, dataLength, indexOffset, indexLength, bloomOffset, bloomLength}) {
            if (v < 0) {
                throw new SSTableCorruptionException(where + ": negative region offset or length in footer", CorruptionCategory.FRAMING);
            }
        }
        if (entryCount < 1 || blockCount < 1 || blockCount > entryCount) {
            throw new SSTableCorruptionException(where + ": footer entry/block counts are invalid: "
                    + entryCount + "/" + blockCount, CorruptionCategory.CONSISTENCY);
        }
        if (minSequence < 1 || maxSequence < minSequence) {
            throw new SSTableCorruptionException(where + ": footer sequence range is invalid", CorruptionCategory.CONSISTENCY);
        }
        String minKey = footerKey(footer, 100, minLen, "minKey", where);
        String maxKey = footerKey(footer, 100 + FOOTER_KEY_AREA, maxLen, "maxKey", where);
        if (minKey.compareTo(maxKey) > 0) {
            throw new SSTableCorruptionException(where + ": footer minKey is greater than maxKey", CorruptionCategory.CONSISTENCY);
        }
        return new Footer(tableId, dataOffset, dataLength, indexOffset, indexLength, bloomOffset, bloomLength,
                entryCount, blockCount, minSequence, maxSequence, minKey, maxKey);
    }

    private static String footerKey(byte[] footer, int offset, int length, String name, String where) {
        if (length < 1 || length > Engine.MAX_KEY_LENGTH) {
            throw new SSTableCorruptionException(where + ": footer " + name + " length out of range: " + length, CorruptionCategory.FRAMING);
        }
        if (!Validation.isValidKeyBytes(footer, offset, length)) {
            throw new SSTableCorruptionException(where + ": footer " + name + " is not a valid project key", CorruptionCategory.FORMAT);
        }
        for (int i = offset + length; i < offset + FOOTER_KEY_AREA; i++) {
            if (footer[i] != 0) {
                throw new SSTableCorruptionException(where + ": footer " + name + " padding is not zero", CorruptionCategory.FORMAT);
            }
        }
        return new String(footer, offset, length, StandardCharsets.US_ASCII);
    }

    // ---------------- zapis i blok podataka ----------------

    static int entrySize(InternalRecord r) {
        return ENTRY_FIXED + r.key().length() + r.storedValueByteLength();
    }

    private static void putEntry(ByteBuffer b, InternalRecord r) {
        byte[] key = r.key().getBytes(StandardCharsets.US_ASCII);
        byte[] value = r.kind() == Kind.PUT ? r.value() : new byte[0];
        b.put((byte) (r.kind() == Kind.PUT ? 1 : 2));
        b.putLong(r.sequence());
        b.putShort((short) key.length);
        b.putInt(value.length);
        b.put(key);
        b.put(value);
    }

    /** Blok: {@code u32 payloadLength, u32 entryCount, zapisi, u32 CRC32C(prva dva polja + zapisi)}. */
    static byte[] encodeBlock(List<InternalRecord> records) {
        int payload = 0;
        for (InternalRecord r : records) {
            payload += entrySize(r);
        }
        ByteBuffer b = ByteBuffer.allocate(BLOCK_FRAMING + payload).order(ByteOrder.BIG_ENDIAN);
        b.putInt(payload);
        b.putInt(records.size());
        for (InternalRecord r : records) {
            putEntry(b, r);
        }
        b.putInt(crc(b.array(), 0, 8 + payload));
        return b.array();
    }

    /**
     * Potpuno validira jedan fizički blok: dužina, kontrolna suma (PRE parsiranja zapisa), granice svakog zapisa,
     * pravila ključa/vrste, strogo rastući ključevi, tačno potrošen sadržaj.
     */
    static List<InternalRecord> decodeBlock(byte[] block, String where) {
        if (block.length < MIN_BLOCK_LENGTH || block.length > MAX_BLOCK_LENGTH) {
            throw new SSTableCorruptionException(where + ": block length out of bounds: " + block.length, CorruptionCategory.FRAMING);
        }
        ByteBuffer b = ByteBuffer.wrap(block).order(ByteOrder.BIG_ENDIAN);
        long payload = b.getInt(0) & 0xFFFFFFFFL;
        if (payload != block.length - BLOCK_FRAMING) {
            throw new SSTableCorruptionException(where + ": block payload length does not match the block length", CorruptionCategory.CONSISTENCY);
        }
        if (crc(block, 0, 8 + (int) payload) != b.getInt(8 + (int) payload)) {
            throw new SSTableCorruptionException(where + ": data block checksum mismatch", CorruptionCategory.CHECKSUM);
        }
        long count = b.getInt(4) & 0xFFFFFFFFL;
        if (count < 1 || count > payload / (ENTRY_FIXED + 1)) {
            throw new SSTableCorruptionException(where + ": block entry count out of range: " + count, CorruptionCategory.FRAMING);
        }
        List<InternalRecord> records = new ArrayList<>((int) count);
        int pos = 8;
        int end = 8 + (int) payload;
        String previous = null;
        for (long i = 0; i < count; i++) {
            if (end - pos < ENTRY_FIXED) {
                throw new SSTableCorruptionException(where + ": block entry header exceeds the block", CorruptionCategory.FRAMING);
            }
            int kind = b.get(pos) & 0xFF;
            long sequence = b.getLong(pos + 1);
            int k = b.getShort(pos + 9) & 0xFFFF;
            long v = b.getInt(pos + 11) & 0xFFFFFFFFL;
            if (kind != 1 && kind != 2) {
                throw new SSTableCorruptionException(where + ": unknown record kind " + kind, CorruptionCategory.FORMAT);
            }
            if (sequence < 1) {
                throw new SSTableCorruptionException(where + ": record sequence is not positive", CorruptionCategory.FORMAT);
            }
            if (k < 1 || k > Engine.MAX_KEY_LENGTH || v > Engine.MAX_VALUE_BYTES || (kind == 2 && v != 0)) {
                throw new SSTableCorruptionException(where + ": record key/value length out of range", CorruptionCategory.FRAMING);
            }
            if ((long) end - pos - ENTRY_FIXED < k + v) {
                throw new SSTableCorruptionException(where + ": record exceeds the block", CorruptionCategory.FRAMING);
            }
            int keyStart = pos + ENTRY_FIXED;
            if (!Validation.isValidKeyBytes(block, keyStart, k)) {
                throw new SSTableCorruptionException(where + ": record key is not a valid project key", CorruptionCategory.FORMAT);
            }
            String key = new String(block, keyStart, k, StandardCharsets.US_ASCII);
            if (previous != null && key.compareTo(previous) <= 0) {
                throw new SSTableCorruptionException(where + ": keys in the block are not strictly ascending", CorruptionCategory.ORDERING);
            }
            previous = key;
            int valueStart = keyStart + k;
            records.add(kind == 2
                    ? new InternalRecord(key, sequence, Kind.DELETE, null)
                    : new InternalRecord(key, sequence, Kind.PUT, Arrays.copyOfRange(block, valueStart, valueStart + (int) v)));
            pos = valueStart + (int) v;
        }
        if (pos != end) {
            throw new SSTableCorruptionException(where + ": block has bytes not explained by its entries", CorruptionCategory.FRAMING);
        }
        return records;
    }

    // ---------------- retki indeks ----------------

    /** Prvi ključ bloka → offset i fizička dužina bloka (odeljak 17.4). */
    record IndexEntry(String firstKey, long offset, int length) {
    }

    /** Oblast: {@code u32 blockCount, stavke (u16 keyLen, u64 offset, u32 length, ključ), u32 CRC32C}. */
    static byte[] encodeIndex(List<IndexEntry> entries) {
        int size = 8;
        for (IndexEntry e : entries) {
            size += INDEX_ENTRY_FIXED + e.firstKey().length();
        }
        ByteBuffer b = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN);
        b.putInt(entries.size());
        for (IndexEntry e : entries) {
            byte[] key = e.firstKey().getBytes(StandardCharsets.US_ASCII);
            b.putShort((short) key.length);
            b.putLong(e.offset());
            b.putInt(e.length());
            b.put(key);
        }
        b.putInt(crc(b.array(), 0, size - 4));
        return b.array();
    }

    static List<IndexEntry> decodeIndex(byte[] region, long expectedBlockCount, String where) {
        if (region.length < 8) {
            throw new SSTableCorruptionException(where + ": index region too short", CorruptionCategory.FRAMING);
        }
        ByteBuffer b = ByteBuffer.wrap(region).order(ByteOrder.BIG_ENDIAN);
        if (crc(region, 0, region.length - 4) != b.getInt(region.length - 4)) {
            throw new SSTableCorruptionException(where + ": index region checksum mismatch", CorruptionCategory.CHECKSUM);
        }
        long count = b.getInt(0) & 0xFFFFFFFFL;
        if (count != expectedBlockCount) {
            throw new SSTableCorruptionException(where + ": index block count " + count
                    + " differs from the footer (" + expectedBlockCount + ")", CorruptionCategory.CONSISTENCY);
        }
        if (count > (region.length - 8L) / (INDEX_ENTRY_FIXED + 1)) {
            throw new SSTableCorruptionException(where + ": index block count does not fit the index region", CorruptionCategory.FRAMING);
        }
        List<IndexEntry> entries = new ArrayList<>((int) count);
        int pos = 4;
        int end = region.length - 4;
        for (long i = 0; i < count; i++) {
            if (end - pos < INDEX_ENTRY_FIXED) {
                throw new SSTableCorruptionException(where + ": index entry exceeds the index region", CorruptionCategory.FRAMING);
            }
            int k = b.getShort(pos) & 0xFFFF;
            long offset = b.getLong(pos + 2);
            long length = b.getInt(pos + 10) & 0xFFFFFFFFL;
            if (k < 1 || k > Engine.MAX_KEY_LENGTH || end - pos - INDEX_ENTRY_FIXED < k) {
                throw new SSTableCorruptionException(where + ": index key length out of range", CorruptionCategory.FRAMING);
            }
            if (!Validation.isValidKeyBytes(region, pos + INDEX_ENTRY_FIXED, k)) {
                throw new SSTableCorruptionException(where + ": index key is not a valid project key", CorruptionCategory.FORMAT);
            }
            if (offset < 0 || length < MIN_BLOCK_LENGTH || length > MAX_BLOCK_LENGTH) {
                throw new SSTableCorruptionException(where + ": index entry offset/length out of bounds", CorruptionCategory.FRAMING);
            }
            entries.add(new IndexEntry(new String(region, pos + INDEX_ENTRY_FIXED, k, StandardCharsets.US_ASCII),
                    offset, (int) length));
            pos += INDEX_ENTRY_FIXED + k;
        }
        if (pos != end) {
            throw new SSTableCorruptionException(where + ": index region has bytes not explained by its entries", CorruptionCategory.FRAMING);
        }
        return entries;
    }
}
