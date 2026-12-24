package dlsm.engine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

/** Zajednički pomoćnici za testove offline inspector-a: pokretanje komande, parsiranje izlaza, snimak volumena. */
final class InspectorTestSupport {

    private InspectorTestSupport() {
    }

    record Run(int code, String out, String err) {
        @SuppressWarnings("unchecked")
        Map<String, Object> json() {
            return (Map<String, Object>) Json.parse(out);
        }
    }

    static Run inspect(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Inspector.run(args, Inspector.utf8(out), Inspector.utf8(err));
        return new Run(code, out.toString(java.nio.charset.StandardCharsets.UTF_8), err.toString(java.nio.charset.StandardCharsets.UTF_8));
    }

    static Run inspect(Path dataDir, String... args) {
        List<String> all = new ArrayList<>(List.of(args));
        all.add("--data-dir");
        all.add(dataDir.toString());
        return inspect(all.toArray(new String[0]));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object o) {
        return (List<Object>) o;
    }

    /** Relativna putanja -> opis: za direktorijume {@code <dir>}, za fajlove SHA-256, veličina i vreme izmene. */
    static Map<String, String> snapshot(Path root) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                String rel = root.relativize(p).toString();
                if (Files.isDirectory(p)) {
                    out.put(rel, "<dir>");
                } else {
                    out.put(rel, TestWal.sha256(p) + " size=" + Files.size(p) + " mtime=" + Files.getLastModifiedTime(p).toMillis());
                }
            }
        }
        return out;
    }

    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }

    static void writeSegment(DataLayout layout, long id, byte[] bytes) throws IOException {
        Files.createDirectories(layout.walDir());
        Files.write(layout.walFile(id), bytes);
    }

    /** Zaglavlje segmenta sa verzijom {@code version}, ali ispravnom kontrolnom sumom (nepodržana, a ne oštećena verzija). */
    static byte[] walHeaderWithVersion(long id, int version) {
        byte[] h = WalFormat.encodeHeader(id);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.BIG_ENDIAN);
        b.putShort(8, (short) version);
        CRC32C crc = new CRC32C();
        crc.update(h, 0, 20);
        b.putInt(20, (int) crc.getValue());
        return h;
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        byte[] all = new byte[n];
        int at = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, all, at, p.length);
            at += p.length;
        }
        return all;
    }

    static byte[] prefix(byte[] bytes, int length) {
        return java.util.Arrays.copyOf(bytes, length);
    }
}
