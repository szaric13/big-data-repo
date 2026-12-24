package dlsm.engine;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Jedini sinhronizovani alokator ID-jeva SSTable za flush i compaction (odeljak 18.3).
 *
 * <p>Početna vrednost: {@code max(manifest.nextTableId, 1 + najveći sintaksno važeći ID u sst/ ili tmp/)}; ako
 * nijedno ime ne sadrži ID, drugi član je 1. {@link #allocate()} vraća trenutnu vrednost i uvećava je. Iscrpljen
 * opseg je izričit otkaz, nikada ponovna upotreba ID-ja. ID identifikuje fajl; ne uređuje zapise.
 */
final class TableIdAllocator {

    private long next;
    private boolean exhausted;

    /**
     * @param manifestNextTableId {@code nextTableId} iz trajnog manifesta
     * @param greatestIdOnDisk    najveći sintaksno važeći ID u sst/ ili tmp/, 0 ako ga nema
     */
    TableIdAllocator(long manifestNextTableId, long greatestIdOnDisk) {
        if (manifestNextTableId < 1 || greatestIdOnDisk < 0) {
            throw new IllegalArgumentException("invalid allocator inputs");
        }
        if (greatestIdOnDisk == Long.MAX_VALUE) {
            this.next = Long.MAX_VALUE;
            this.exhausted = true;
        } else {
            this.next = Math.max(manifestNextTableId, greatestIdOnDisk + 1);
        }
    }

    /**
     * Mora se pozvati PRE čišćenja {@code tmp/} (privremeni fajlovi se broje, pa se njihovi ID-jevi ne ponavljaju).
     *
     * @return najveći sintaksno važeći ID u {@code sst/} (konačna i privremena imena) i {@code tmp/}, ili 0
     */
    static long scanGreatestId(DataLayout layout) throws IOException {
        long greatest = 0;
        greatest = Math.max(greatest, scan(layout.sstDir(), true));
        greatest = Math.max(greatest, scan(layout.tmpDir(), false));
        return greatest;
    }

    private static long scan(Path dir, boolean finalNames) throws IOException {
        long greatest = 0;
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) {
                String name = p.getFileName().toString();
                greatest = Math.max(greatest, DataLayout.parseSstTmpName(name));
                if (finalNames) {
                    greatest = Math.max(greatest, DataLayout.parseSstFileName(name));
                }
            }
        }
        return greatest;
    }

    /** Vraća trenutnu vrednost i uvećava je. Isti ID se nikada ne dodeljuje dvaput. */
    synchronized long allocate() {
        if (exhausted) {
            throw new IllegalStateException("SSTable id space is exhausted; ids are never reused");
        }
        long id = next;
        if (id == Long.MAX_VALUE) {
            exhausted = true;
        } else {
            next = id + 1;
        }
        return id;
    }

    /** Vrednost za polje {@code nextTableId} sledećeg manifesta: veća od svakog do sada rezervisanog ID-ja. */
    synchronized long nextTableId() {
        if (exhausted) {
            throw new IllegalStateException("SSTable id space is exhausted; nextTableId cannot be represented");
        }
        return next;
    }
}
