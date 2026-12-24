package dlsm.engine;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

/** Zajednički pomoćnici offline inspector-a: izlazni kodovi, građenje JSON-a sa fiksnim redosledom, čitanje samo za čitanje. */
final class InspectSupport {

    static final int EXIT_OK = 0;
    static final int EXIT_IO_ERROR = 1;
    static final int EXIT_USAGE = 2;
    static final int EXIT_CORRUPT = 3;
    static final int EXIT_MISSING = 4;
    static final int EXIT_UNSUPPORTED_VERSION = 5;

    /** Dokument + izlazni kod komande. */
    record Outcome(Map<String, Object> document, int exitCode) {
    }

    private InspectSupport() {
    }

    /** Tražen objekat ne postoji: dokument sa jednim {@code error} objektom i kodom {@link #EXIT_MISSING}. */
    static Outcome missing(String command, String object, String path) {
        Map<String, Object> doc = obj(
                "command", command,
                "status", "MISSING",
                "exitCode", EXIT_MISSING,
                "error", obj("object", object, "path", path, "reason", "required object does not exist"));
        return new Outcome(doc, EXIT_MISSING);
    }

    /** Mapa sa redosledom umetanja: {@code obj("a", 1, "b", 2)}. */
    static Map<String, Object> obj(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    /** Čita najviše {@code length} bajtova od {@code position}; fajl se otvara samo za čitanje. */
    static byte[] readAt(Path file, long position, int length) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long available = Math.max(0, Math.min(length, channel.size() - position));
            ByteBuffer buffer = ByteBuffer.allocate((int) available);
            long at = position;
            while (buffer.hasRemaining()) {
                int n = channel.read(buffer, at);
                if (n < 0) {
                    break;
                }
                at += n;
            }
            return buffer.array();
        }
    }

    /** Magic kao tekst ako je ispisiv ASCII, inače heksadecimalno. */
    static String magic(byte[] bytes, int length) {
        int n = Math.min(length, bytes.length);
        StringBuilder text = new StringBuilder();
        StringBuilder hex = new StringBuilder("0x");
        boolean printable = true;
        for (int i = 0; i < n; i++) {
            int c = bytes[i] & 0xFF;
            hex.append(String.format("%02x", c));
            if (c < 0x20 || c > 0x7E) {
                printable = false;
            }
            text.append((char) c);
        }
        return printable ? new String(text.toString().getBytes(StandardCharsets.US_ASCII), StandardCharsets.US_ASCII) : hex.toString();
    }

    /** Poruka greške bez prefiksa {@code ime@pomeraj: } (fajl i pomeraj se prijavljuju zasebno). */
    static String reason(String message) {
        if (message == null) {
            return "";
        }
        int i = message.indexOf(": ");
        if (i > 0 && message.substring(0, i).matches("[^\\s:]+(@\\d+)?")) {
            return message.substring(i + 2);
        }
        return message;
    }
}
