package dlsm.engine;

import dlsm.engine.InternalRecord.Kind;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32C;

/**
 * Binarni format WAL-a: tačno RECOMMENDED BASELINE iz odeljka 16.3.1, big-endian, CRC32C.
 * Opis bajt po bajt je u {@code FORMAT.md}.
 */
final class WalFormat {

    static final byte[] MAGIC = "LSMWAL01".getBytes(StandardCharsets.US_ASCII);
    static final int HEADER_LENGTH = 24;
    static final int FORMAT_VERSION = 1;

    static final int RECORD_VERSION = 1;
    static final int KIND_PUT = 1;
    static final int KIND_DELETE = 2;
    /** Fiksni deo okvira: totalFrameLength = 30 + k + v. */
    static final int FRAME_FIXED = 30;
    static final int FRAME_LENGTH_PREFIX = 8;
    static final long MIN_FRAME_LENGTH = FRAME_FIXED + 1;
    static final long MAX_FRAME_LENGTH = (long) FRAME_FIXED + Engine.MAX_KEY_LENGTH + Engine.MAX_VALUE_BYTES;

    private WalFormat() {
    }

    // ---- zaglavlje segmenta (24 bajta) ----

    static byte[] encodeHeader(long segmentId) {
        ByteBuffer b = ByteBuffer.allocate(HEADER_LENGTH).order(ByteOrder.BIG_ENDIAN);
        b.put(MAGIC);
        b.putShort((short) FORMAT_VERSION);
        b.putShort((short) 0);
        b.putLong(segmentId);
        CRC32C crc = new CRC32C();
        crc.update(b.array(), 0, 20);
        b.putInt((int) crc.getValue());
        return b.array();
    }

    /** Dijagnostika: da li se CRC32C zaglavlja (isti raspon kao u {@link #validateHeader}) poklapa. */
    static boolean headerChecksumMatches(byte[] header) {
        if (header.length != HEADER_LENGTH) {
            return false;
        }
        CRC32C crc = new CRC32C();
        crc.update(header, 0, 20);
        return (int) crc.getValue() == ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).getInt(20);
    }

    /** @throws WalCorruptionException ako zaglavlje nije važeće ili ne odgovara ID-ju iz imena fajla */
    static void validateHeader(byte[] header, long expectedSegmentId, String where) throws WalCorruptionException {
        if (header.length != HEADER_LENGTH) {
            throw new WalCorruptionException(where + ": segment header has " + header.length + " bytes", CorruptionCategory.FRAMING);
        }
        ByteBuffer b = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
        if (!Arrays.equals(Arrays.copyOfRange(header, 0, 8), MAGIC)) {
            throw new WalCorruptionException(where + ": bad WAL magic", CorruptionCategory.FORMAT);
        }
        CRC32C crc = new CRC32C();
        crc.update(header, 0, 20);
        if ((int) crc.getValue() != b.getInt(20)) {
            throw new WalCorruptionException(where + ": segment header checksum mismatch", CorruptionCategory.CHECKSUM);
        }
        if ((b.getShort(8) & 0xFFFF) != FORMAT_VERSION) {
            throw new WalUnsupportedVersionException(where + ": unsupported WAL format version " + (b.getShort(8) & 0xFFFF));
        }
        if (b.getShort(10) != 0) {
            throw new WalCorruptionException(where + ": reserved header field is not zero", CorruptionCategory.FORMAT);
        }
        long id = b.getLong(12);
        if (id <= 0) {
            throw new WalCorruptionException(where + ": segment id in header is not positive: " + id, CorruptionCategory.FORMAT);
        }
        if (id != expectedSegmentId) {
            throw new WalCorruptionException(where + ": segment id in header (" + id
                    + ") does not match the file name (" + expectedSegmentId + ")", CorruptionCategory.CONSISTENCY);
        }
    }

    // ---- okvir zapisa ----

    /** Gradi ceo okvir u memoriji pre ikakvog dopisivanja (odeljak 9.1, korak 5). */
    static ByteBuffer encodeFrame(InternalRecord record) {
        byte[] key = record.key().getBytes(StandardCharsets.US_ASCII);
        byte[] value = record.kind() == Kind.PUT ? record.value() : new byte[0];
        int k = key.length;
        int v = value.length;
        int total = FRAME_FIXED + k + v;

        ByteBuffer b = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN);
        b.putInt(total);
        b.putInt(~total);
        b.putShort((short) RECORD_VERSION);
        b.put((byte) (record.kind() == Kind.PUT ? KIND_PUT : KIND_DELETE));
        b.put((byte) 0);
        b.putLong(record.sequence());
        b.putShort((short) k);
        b.putInt(v);
        b.put(key);
        b.put(value);
        CRC32C crc = new CRC32C();
        crc.update(b.array(), FRAME_LENGTH_PREFIX, 18 + k + v); // bajtovi 8..(25+k+v)
        b.putInt((int) crc.getValue());
        b.flip();
        return b;
    }

    /**
     * Dekodira i potpuno validira jedan KOMPLETAN okvir ({@code frame.length == totalFrameLength}).
     * Redosled provera prati odeljak 16.3.1: unutrašnje dužine, vrsta/ključ, na kraju CRC.
     * Svaki neuspeh je oštećenje, nikad „nepotpun završetak“.
     */
    /**
     * Dijagnostika oštećenog, ali kompletnog okvira: da li se CRC32C (ista definicija kao u {@link #decodeFrame})
     * poklapa. {@code null} kada unutrašnje dužine ne objašnjavaju okvir pa CRC nema smisla računati.
     */
    static Boolean frameChecksumMatches(byte[] frame) {
        if (frame.length < MIN_FRAME_LENGTH) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN);
        int k = b.getShort(20) & 0xFFFF;
        long v = b.getInt(22) & 0xFFFFFFFFL;
        if (frame.length != FRAME_FIXED + k + v) {
            return null;
        }
        CRC32C crc = new CRC32C();
        crc.update(frame, FRAME_LENGTH_PREFIX, 18 + k + (int) v);
        return (int) crc.getValue() == b.getInt(26 + k + (int) v);
    }

    static InternalRecord decodeFrame(byte[] frame, String where) throws WalCorruptionException {
        ByteBuffer b = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN);
        int version = b.getShort(8) & 0xFFFF;
        if (version != RECORD_VERSION) {
            throw new WalCorruptionException(where + ": unsupported record version " + version, CorruptionCategory.FORMAT);
        }
        int kindByte = b.get(10) & 0xFF;
        if (kindByte != KIND_PUT && kindByte != KIND_DELETE) {
            throw new WalCorruptionException(where + ": unknown record kind " + kindByte, CorruptionCategory.FORMAT);
        }
        if (b.get(11) != 0) {
            throw new WalCorruptionException(where + ": reserved record byte is not zero", CorruptionCategory.FORMAT);
        }
        long sequence = b.getLong(12);
        if (sequence <= 0) {
            throw new WalCorruptionException(where + ": record sequence is not positive: " + sequence, CorruptionCategory.FORMAT);
        }
        int k = b.getShort(20) & 0xFFFF;
        long v = b.getInt(22) & 0xFFFFFFFFL;
        if (k < 1 || k > Engine.MAX_KEY_LENGTH) {
            throw new WalCorruptionException(where + ": key length out of range: " + k, CorruptionCategory.FRAMING);
        }
        if (v > Engine.MAX_VALUE_BYTES) {
            throw new WalCorruptionException(where + ": value length out of range: " + v, CorruptionCategory.FRAMING);
        }
        if (kindByte == KIND_DELETE && v != 0) {
            throw new WalCorruptionException(where + ": DELETE record carries a value", CorruptionCategory.FRAMING);
        }
        if (frame.length != FRAME_FIXED + k + v) {
            throw new WalCorruptionException(where + ": inner lengths do not explain totalFrameLength", CorruptionCategory.FRAMING);
        }
        if (!Validation.isValidKeyBytes(frame, 26, k)) {
            throw new WalCorruptionException(where + ": key bytes are not a valid project key", CorruptionCategory.FORMAT);
        }
        int valueLength = (int) v;
        CRC32C crc = new CRC32C();
        crc.update(frame, FRAME_LENGTH_PREFIX, 18 + k + valueLength);
        if ((int) crc.getValue() != b.getInt(26 + k + valueLength)) {
            throw new WalCorruptionException(where + ": record checksum mismatch", CorruptionCategory.CHECKSUM);
        }
        String key = new String(frame, 26, k, StandardCharsets.US_ASCII);
        if (kindByte == KIND_DELETE) {
            return new InternalRecord(key, sequence, Kind.DELETE, null);
        }
        return new InternalRecord(key, sequence, Kind.PUT, Arrays.copyOfRange(frame, 26 + k, 26 + k + valueLength));
    }
}
