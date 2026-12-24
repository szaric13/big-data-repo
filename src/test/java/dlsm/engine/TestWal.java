package dlsm.engine;

import dlsm.engine.InternalRecord.Kind;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Pomoćnik za testove: pravljenje, dopisivanje i kvarenje WAL fajlova bajt po bajt. */
final class TestWal {

    private TestWal() {
    }

    static Path file(Path dataDir, long id) {
        return new DataLayout(dataDir).walFile(id);
    }

    static Path walDir(Path dataDir) {
        return new DataLayout(dataDir).walDir();
    }

    static List<Long> ids(Path dataDir) throws IOException {
        return new DataLayout(dataDir).walIds();
    }

    static InternalRecord put(String key, long sequence, String value) {
        return new InternalRecord(key, sequence, Kind.PUT, value.getBytes(StandardCharsets.UTF_8));
    }

    static InternalRecord del(String key, long sequence) {
        return new InternalRecord(key, sequence, Kind.DELETE, null);
    }

    static byte[] frame(InternalRecord record) {
        ByteBuffer buffer = WalFormat.encodeFrame(record);
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    static void append(Path file, byte[] bytes) throws IOException {
        Files.write(file, bytes, StandardOpenOption.APPEND);
    }

    /** Ceo segment: važeće zaglavlje + okviri, kao da ga je napisao writer. */
    static byte[] segment(long id, InternalRecord... records) {
        List<byte[]> parts = new ArrayList<>();
        parts.add(WalFormat.encodeHeader(id));
        for (InternalRecord r : records) {
            parts.add(frame(r));
        }
        int total = parts.stream().mapToInt(p -> p.length).sum();
        byte[] all = new byte[total];
        int at = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, all, at, p.length);
            at += p.length;
        }
        return all;
    }

    static void flipByte(Path file, long offset) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        bytes[(int) offset] ^= 0x5A;
        Files.write(file, bytes);
    }

    static String sha256(Path file) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Svi važeći okviri jednog segmenta, čitani produkcionim skenerom (isti kod kao oporavak). */
    static List<InternalRecord> read(Path file, long id) throws IOException {
        List<InternalRecord> out = new ArrayList<>();
        WalSegmentScanner.scan(file, id, 0, out::add);
        return out;
    }
}
