package dlsm.studenttests;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Namerna izmena bajtova fajla ZAUSTAVLJENOG procesa (CP1 29: direktne izmene samo dok nijedan proces ne drži izvor).
 * Menja tačno jedan zadati bajt, dokazuje da su svi ostali bajtovi i dužina fajla ostali isti i beleži u trag fajl,
 * offset, stari i novi bajt i dužinu fajla. Poziva se preko {@link ScenarioContext#mutateFile} koji proverava da proces
 * ne radi.
 */
public final class FileMutator {

    /** Dokaz izmene za trag i izveštaj. */
    public record Change(String file, long offset, int oldByte, int newByte, long fileLength) {
    }

    private FileMutator() {
    }

    static Change setByte(Path file, long offset, int newByte, Trace trace) throws IOException {
        if (newByte < 0 || newByte > 255) {
            throw new IllegalArgumentException("newByte must be 0..255");
        }
        long length = Files.size(file);
        if (offset < 0 || offset >= length) {
            throw new ScenarioFailure("offset " + offset + " is outside " + file.getFileName() + " (length " + length + ")");
        }
        String before = digestExcluding(file, offset);
        int old;
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            raf.seek(offset);
            old = raf.read();
            raf.seek(offset);
            raf.write(newByte);
            raf.getFD().sync();
        }
        if (Files.size(file) != length) {
            throw new ScenarioFailure("the file length of " + file.getFileName() + " changed during the mutation");
        }
        if (!before.equals(digestExcluding(file, offset))) {
            throw new ScenarioFailure("bytes other than the target changed in " + file.getFileName());
        }
        Change c = new Change(file.getFileName().toString(), offset, old, newByte, length);
        trace.event("FILE_MUTATION", "file", c.file(), "offset", c.offset(), "oldByte", (long) c.oldByte(),
                "newByte", (long) c.newByte(), "fileLength", c.fileLength());
        return c;
    }

    private static String digestExcluding(Path file, long skip) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] all = Files.readAllBytes(file);
            md.update(all, 0, (int) skip);
            md.update(all, (int) skip + 1, all.length - (int) skip - 1);
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
