package dlsm.engine;

import static dlsm.engine.TestWal.del;
import static dlsm.engine.TestWal.frame;
import static dlsm.engine.TestWal.put;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dlsm.engine.InternalRecord.Kind;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;

/** Bajtovi na disku moraju tačno odgovarati odeljku 16.3.1 (i FORMAT.md). */
class WalFormatTest {

    private static byte[] hex(String s) {
        String clean = s.replace(" ", "");
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static int crc32c(byte[] bytes, int from, int length) {
        CRC32C crc = new CRC32C();
        crc.update(bytes, from, length);
        return (int) crc.getValue();
    }

    @Test
    void segmentHeaderMatchesTheBaselineLayoutByteForByte() {
        byte[] header = WalFormat.encodeHeader(1);
        assertEquals(24, header.length);
        // "LSMWAL01" | verzija 0001 | rezervisano 0000 | ID segmenta 0000000000000001
        assertArrayEquals(hex("4C534D57414C3031 0001 0000 0000000000000001"), Arrays.copyOfRange(header, 0, 20));
        assertEquals(crc32c(header, 0, 20), ByteBuffer.wrap(header).getInt(20));
    }

    @Test
    void putFrameMatchesTheBaselineLayoutByteForByte() {
        byte[] frame = frame(put("a", 1, "b"));
        assertEquals(32, frame.length);                        // 30 + k(1) + v(1)
        // total=32 | ~total | ver 0001 | PUT 01 | rez 00 | seq 1 | k=1 | v=1 | 'a' | 'b'
        assertArrayEquals(hex("00000020 FFFFFFDF 0001 01 00 0000000000000001 0001 00000001 61 62"),
                Arrays.copyOfRange(frame, 0, 28));
        // CRC pokriva bajtove 8..27 (verzija zapisa do poslednjeg bajta vrednosti), ne i prefiks dužine
        assertEquals(crc32c(frame, 8, 20), ByteBuffer.wrap(frame).getInt(28));
    }

    @Test
    void deleteFrameHasKindTwoAndNoValue() {
        byte[] frame = frame(del("ab", 7));
        assertEquals(32, frame.length);                        // 30 + 2 + 0
        assertEquals(2, frame[10]);
        assertEquals(0, ByteBuffer.wrap(frame).getInt(22));
    }

    @Test
    void frameSizesAtTheDocumentedLimits() {
        assertEquals(31, frame(put("k", 1, "")).length);       // najmanji važeći okvir
        InternalRecord biggest = new InternalRecord("k".repeat(128), 1, Kind.PUT, new byte[256 * 1024]);
        assertEquals(262302, frame(biggest).length);           // najveći važeći okvir
    }

    @Test
    void encodeThenDecodeRoundTrips() throws Exception {
        InternalRecord[] records = {
                put("alpha", 1, "value"), put("e", 2, ""), del("gone", 3),
                new InternalRecord("AZaz09._~-", Long.MAX_VALUE, Kind.PUT, new byte[]{0, -1, 127, -128})};
        for (InternalRecord in : records) {
            InternalRecord out = WalFormat.decodeFrame(frame(in), "test");
            assertEquals(in.key(), out.key());
            assertEquals(in.sequence(), out.sequence());
            assertEquals(in.kind(), out.kind());
            assertArrayEquals(in.value(), out.value());
        }
    }

    @Test
    void anyFlippedBitInsideTheChecksummedRangeIsDetected() {
        byte[] good = frame(put("key", 5, "payload"));
        for (int i = 8; i < good.length; i++) { // 8.. = verzija, vrsta, redni broj, dužine, ključ, vrednost, CRC
            byte[] bad = good.clone();
            bad[i] ^= 0x01;
            int at = i;
            assertThrows(WalCorruptionException.class, () -> WalFormat.decodeFrame(bad, "byte " + at));
        }
    }

    @Test
    void headerRejectsBadMagicVersionReservedChecksumAndIdMismatch() throws Exception {
        WalFormat.validateHeader(WalFormat.encodeHeader(5), 5, "ok");
        for (int i = 0; i < 24; i++) {
            byte[] bad = WalFormat.encodeHeader(5);
            bad[i] ^= 0x01;
            int at = i;
            assertThrows(WalCorruptionException.class, () -> WalFormat.validateHeader(bad, 5, "byte " + at));
        }
        assertThrows(WalCorruptionException.class, () -> WalFormat.validateHeader(WalFormat.encodeHeader(5), 6, "id"));
    }
}
