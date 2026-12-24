package dlsm.engine;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Obrazac trajnog objavljivanja iz odeljka 8.1: upiši svaki bajt privremenog fajla → force fajla →
 * atomsko preimenovanje → force roditeljskog direktorijuma.
 */
final class DurableFiles {

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");

    private DurableFiles() {
    }

    static void writeFully(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) <= 0) {
                throw new IOException("write made no progress");
            }
        }
    }

    /**
     * Force nad direktorijumom. Na Windowsu Java ne može da otvori direktorijum za force; tamo se korak
     * preskače (granica trajnosti direktorijuma tada NIJE obezbeđena; podržana je samo Linux/Docker meta).
     */
    static void forceDirectory(Path dir) throws IOException {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            if (!WINDOWS) {
                throw e;
            }
        }
    }

    /** Atomsko preimenovanje koje nikada ne prepisuje postojeće odredište (odeljak 16.1). */
    static void atomicMoveNoOverwrite(Path source, Path target) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(target.toString());
        }
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * Stvara {@code target} sa tačnim sadržajem: privremeni fajl, force, atomsko preimenovanje, force direktorijuma.
     * Pri grešci pokušava da ukloni privremeni fajl.
     */
    static void publishNew(Path tmpFile, Path target, byte[] content) throws IOException {
        try {
            try (FileChannel channel = FileChannel.open(tmpFile,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                writeFully(channel, ByteBuffer.wrap(content));
                channel.force(true);
            }
            atomicMoveNoOverwrite(tmpFile, target);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(tmpFile);
            throw e;
        }
        forceDirectory(target.getParent());
    }

    /** @return {@code true} samo ako je fajl zaista obrisan (za brojače čišćenja, odeljak 24) */
    static boolean deleteQuietly(Path file) {
        try {
            return Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // privremeni fajl je bezopasan; ukloniće se pri sledećem pokretanju
            return false;
        }
    }
}
