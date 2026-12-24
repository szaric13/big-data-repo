package dlsm.studenttests;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * NEZAVISAN graditelj pripremljenog volumena za CP1-WAL-007 (11_WAL.md: "nezavisan graditelj testnih podataka", bez
 * produkcionog {@code WalWriter}-a). Znanje o bajtovima je preuzeto ISKLJUČIVO iz {@code FORMAT.md} / odeljka 16.3.1
 * (zaglavlje segmenta 24 B, okvir {@code 30 + k + v} B, big-endian, CRC32C) i iz {@code FORMAT.md} za {@code node.json} i
 * {@code MANIFEST.json} (verzija 2: telo + rep sa CRC32C). Ne koristi nijednu klasu iz {@code dlsm.engine}; jedina
 * zajednička stvar je CRC32C iz JDK-a, pa test ne može da "poveruje" engine-u kad proverava šta je pročitao.
 * Graditelj, za razliku od engine-a, sme da upiše i NEVAŽEĆ redosled rednih brojeva (važeće uokvirivanje i kontrolne sume,
 * neispravna istorija) jer redni broj svakog zapisa zadaje pozivalac.
 */
final class WalVolumeBuilder {

    static final int HEADER_LENGTH = 24;
    static final int FRAME_FIXED = 30;

    /** Jedan zapis: redni broj, vrsta, ključ i vrednost (vrednost je {@code null} za DELETE). */
    record Rec(long sequence, boolean delete, String key, byte[] value) {
        static Rec put(long sequence, String key, byte[] value) {
            return new Rec(sequence, false, key, value.clone());
        }

        static Rec delete(long sequence, String key) {
            return new Rec(sequence, true, key, null);
        }

        Rec withSequence(long newSequence) {
            return new Rec(newSequence, delete, key, value);
        }
    }

    /** Jedan segment: ID u imenu i zaglavlju i zapisi po redosledu upisa. */
    record Segment(long id, List<Rec> records) {
    }

    private WalVolumeBuilder() {
    }

    // ---------------- bajtovi (FORMAT.md) ----------------

    /** Zaglavlje segmenta: {@code LSMWAL01 | u16 verzija=1 | u16 0 | u64 ID | u32 CRC32C(0..19)}. */
    static byte[] header(long segmentId) {
        ByteBuffer b = ByteBuffer.allocate(HEADER_LENGTH);
        b.put("LSMWAL01".getBytes(StandardCharsets.US_ASCII));
        b.putShort((short) 1);
        b.putShort((short) 0);
        b.putLong(segmentId);
        b.putInt((int) crc(b.array(), 0, 20));
        return b.array();
    }

    /**
     * Okvir: {@code u32 total | u32 ~total | u16 verzija=1 | u8 vrsta | u8 0 | u64 redni broj | u16 k | u32 v | ključ | vrednost
     * | u32 CRC32C(8..25+k+v)}; {@code total = 30 + k + v}.
     */
    static byte[] frame(Rec r) {
        byte[] key = r.key().getBytes(StandardCharsets.US_ASCII);
        byte[] value = r.delete() ? new byte[0] : r.value();
        int total = FRAME_FIXED + key.length + value.length;
        ByteBuffer b = ByteBuffer.allocate(total);
        b.putInt(total);
        b.putInt(total ^ 0xFFFFFFFF);
        b.putShort((short) 1);
        b.put((byte) (r.delete() ? 2 : 1));
        b.put((byte) 0);
        b.putLong(r.sequence());
        b.putShort((short) key.length);
        b.putInt(value.length);
        b.put(key);
        b.put(value);
        b.putInt((int) crc(b.array(), 8, total - 4 - 8));
        return b.array();
    }

    /** Ceo segment: zaglavlje pa okviri po redosledu. */
    static byte[] segmentBytes(Segment s) {
        List<byte[]> parts = new ArrayList<>();
        parts.add(header(s.id()));
        for (Rec r : s.records()) {
            parts.add(frame(r));
        }
        int len = parts.stream().mapToInt(p -> p.length).sum();
        ByteBuffer b = ByteBuffer.allocate(len);
        parts.forEach(b::put);
        return b.array();
    }

    /** Pomeraj početka okvira {@code index} unutar segmenta: {@code 24 +} zbir dužina prethodnih okvira. */
    static long frameOffset(Segment s, int index) {
        long off = HEADER_LENGTH;
        for (int i = 0; i < index; i++) {
            off += frame(s.records().get(i)).length;
        }
        return off;
    }

    static String walFileName(long id) {
        return String.format("wal-%020d.log", id);
    }

    /** {@code node.json} i {@code MANIFEST.json} generacije 0 (verzija 2) tačno kao u FORMAT.md. */
    static String nodeJson(String nodeId) {
        return "{\n  \"formatVersion\": 1,\n  \"nodeId\": \"" + nodeId + "\"\n}\n";
    }

    static String emptyManifest() {
        String body = "{\n  \"formatVersion\": 2,\n  \"generation\": 0,\n  \"nextTableId\": 1,\n  \"flushedThroughSequence\": 0,\n"
                + "  \"sstables\": [],\n";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return body + "  \"checksum\": \"" + String.format("%08x", crc(bytes, 0, bytes.length)) + "\"\n}\n";
    }

    private static long crc(byte[] data, int from, int length) {
        CRC32C c = new CRC32C();
        c.update(data, from, length);
        return c.getValue();
    }

    // ---------------- volumen ----------------

    /**
     * Pravi volumen: {@code node.json}, prazan manifest generacije 0, prazan {@code sst/} i {@code tmp/} i zadate WAL segmente;
     * segmenti se stvaraju REDOSLEDOM {@code creationOrder} (indeksi u {@code segments}), da redosled listanja direktorijuma ne
     * bude redosled ID-jeva. Svaki fajl se sinhronizuje ({@code force}), pa direktorijumi.
     * Pomeraje okvira pozivalac računa pomoću {@link #frameOffset}.
     */
    static void build(Path volume, String nodeId, List<Segment> segments, List<Integer> creationOrder) throws IOException {
        Path lsm = volume.resolve("lsm");
        Path wal = lsm.resolve("wal");
        Files.createDirectories(wal);
        Files.createDirectories(lsm.resolve("sst"));
        Files.createDirectories(lsm.resolve("tmp"));
        writeSynced(volume.resolve("node.json"), nodeJson(nodeId).getBytes(StandardCharsets.UTF_8));
        writeSynced(lsm.resolve("MANIFEST.json"), emptyManifest().getBytes(StandardCharsets.UTF_8));
        if (creationOrder.size() != segments.size()) {
            throw new IllegalArgumentException("creationOrder must list every segment once");
        }
        for (int index : creationOrder) {
            Segment s = segments.get(index);
            writeSynced(wal.resolve(walFileName(s.id())), segmentBytes(s));
        }
        for (Path dir : List.of(wal, lsm.resolve("sst"), lsm.resolve("tmp"), lsm, volume)) {
            forceDirectory(dir);
        }
    }

    private static void writeSynced(Path file, byte[] bytes) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ch.write(ByteBuffer.wrap(bytes));
            ch.force(true);
        }
    }

    private static void forceDirectory(Path dir) throws IOException {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException unsupported) {
            // neki sistemi fajlova ne dozvoljavaju force nad direktorijumom; pripremljeni fajlovi su već forsirani
        }
    }
}
