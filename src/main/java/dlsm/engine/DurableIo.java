package dlsm.engine;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Tri trajne operacije koje čine obrazac "force fajla → atomsko preimenovanje → force direktorijuma" (odeljci 8.1, 18.1).
 * Postoji kao šav: produkcija koristi {@link #SYSTEM}, a testovi ubacuju dekorator koji beleži redosled poziva
 * ili simulira stvarne greške poziva. Imenovane tačke (failpoint-i) NISU deo ovog šava: njih nosi
 * {@link FailpointRegistry}.
 */
interface DurableIo {

    /** Force sadržaja i metapodataka fajla ({@code force(true)}). */
    void forceFile(Path file) throws IOException;

    /**
     * Atomsko preimenovanje. {@code replaceExisting == false}: postojeće odredište je greška (SSTable, odeljak 18.1);
     * {@code true}: zamena manifesta. Ako atomsko premeštanje nije podržano, izuzetak se propagira
     * (nikada kopiranje/brisanje kao zamena).
     */
    void moveAtomic(Path source, Path target, boolean replaceExisting) throws IOException;

    /** Force direktorijuma (trajnost promene imena). */
    void forceDirectory(Path dir) throws IOException;

    DurableIo SYSTEM = new DurableIo() {
        @Override
        public void forceFile(Path file) throws IOException {
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
        }

        @Override
        public void moveAtomic(Path source, Path target, boolean replaceExisting) throws IOException {
            if (replaceExisting) {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } else {
                DurableFiles.atomicMoveNoOverwrite(source, target);
            }
        }

        @Override
        public void forceDirectory(Path dir) throws IOException {
            DurableFiles.forceDirectory(dir);
        }
    };
}
