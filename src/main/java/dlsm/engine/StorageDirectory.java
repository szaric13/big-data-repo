package dlsm.engine;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Vlasništvo nad direktorijumom baze i klasifikacija početnog stanja (odeljci 14, 14.1, 14.2):
 * preuzima {@code LOCK}, ili prepoznaje dokazano nov prazan volumen i inicijalizuje ga propisanim redosledom,
 * ili proverava postojeći identitet i manifest. Sve drugo prekida pokretanje.
 */
final class StorageDirectory implements Closeable {

    private static final long MAX_METADATA_BYTES = 1 << 20;

    private final DataLayout layout;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final long nextWalId;
    private final long greatestTableIdOnDisk;

    private StorageDirectory(DataLayout layout, FileChannel lockChannel, FileLock lock, long nextWalId,
                             long greatestTableIdOnDisk) {
        this.layout = layout;
        this.lockChannel = lockChannel;
        this.lock = lock;
        this.nextWalId = nextWalId;
        this.greatestTableIdOnDisk = greatestTableIdOnDisk;
    }

    /** Najveći sintaksno važeći ID tabele u {@code sst/} ili {@code tmp/} (0 ako ga nema), izračunat PRE čišćenja. */
    long greatestTableIdOnDisk() {
        return greatestTableIdOnDisk;
    }

    DataLayout layout() {
        return layout;
    }

    /** Sledeći WAL ID: {@code max(1, 1 + najveći sintaksno važeći ID u wal/ ili tmp/)}, izračunat PRE čišćenja. */
    long nextWalId() {
        return nextWalId;
    }

    static StorageDirectory open(Path root, String nodeId) throws IOException {
        Files.createDirectories(root);
        DataLayout layout = new DataLayout(root);
        FileChannel channel = FileChannel.open(layout.lockFile(),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = null;
        try {
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                lock = null; // ista JVM već drži bravu
            }
            if (lock == null) {
                throw new DataDirectoryException("data directory is owned by another instance: " + root);
            }
            classifyAndInitialize(layout, nodeId);
            long nextWalId = computeNextWalId(layout);
            long greatestTableId = TableIdAllocator.scanGreatestId(layout); // odeljak 18.3: pre čišćenja tmp/
            return new StorageDirectory(layout, channel, lock, nextWalId, greatestTableId);
        } catch (IOException | RuntimeException e) {
            release(lock, channel);
            throw e;
        }
    }

    @Override
    public void close() {
        release(lock, lockChannel);
    }

    private static void release(FileLock lock, FileChannel channel) {
        try {
            if (lock != null && lock.isValid()) {
                lock.release();
            }
        } catch (IOException ignored) {
            // zatvaranje kanala ionako oslobađa bravu
        }
        try {
            channel.close();
        } catch (IOException ignored) {
            // nema šta dalje da se uradi
        }
    }

    // ---- klasifikacija početnog stanja ----

    private static void classifyAndInitialize(DataLayout layout, String nodeId) throws IOException {
        boolean hasNodeJson = Files.isRegularFile(layout.nodeJson());
        boolean hasManifest = Files.isRegularFile(layout.manifest());
        boolean hasWal = !layout.walIds().isEmpty();
        boolean hasSst = hasSstFiles(layout);

        if (!hasNodeJson) {
            if (hasManifest) {
                throw new DataDirectoryException(
                        "MANIFEST.json exists but node.json is missing: not a provably new empty volume");
            }
            if (hasWal || hasSst) {
                throw new DataDirectoryException(
                        "WAL/SSTable files exist without node.json and manifest: not a provably new empty volume");
            }
            initializeFromStepOne(layout, nodeId);
            return;
        }

        validateNodeJson(layout, nodeId);
        for (Path dir : List.of(layout.lsmDir(), layout.walDir(), layout.sstDir(), layout.tmpDir())) {
            if (!Files.isDirectory(dir)) {
                throw new DataDirectoryException("required directory is missing after metadata was published: " + dir);
            }
        }
        if (!hasManifest) {
            if (hasWal || hasSst) {
                throw new DataDirectoryException("WAL/SSTable files exist without MANIFEST.json");
            }
            publishInitialManifest(layout); // nastavak inicijalizacije od koraka 3
            return;
        }
        validateManifest(layout);
    }

    /** Odeljak 14.2, koraci 1-3 (korak 4, prvi WAL, radi pozivalac istim protokolom kao svaka rotacija). */
    private static void initializeFromStepOne(DataLayout layout, String nodeId) throws IOException {
        Files.createDirectories(layout.walDir());
        Files.createDirectories(layout.sstDir());
        Files.createDirectories(layout.tmpDir());
        DurableFiles.forceDirectory(layout.root());
        DurableFiles.forceDirectory(layout.lsmDir());

        String node = "{\n  \"formatVersion\": 1,\n  \"nodeId\": \"" + nodeId + "\"\n}\n";
        DurableFiles.publishNew(tmpFile(layout, "node.json"), layout.nodeJson(), bytes(node));
        publishInitialManifest(layout);
    }

    private static void publishInitialManifest(DataLayout layout) throws IOException {
        DurableFiles.publishNew(tmpFile(layout, "MANIFEST.json"), layout.manifest(),
                bytes(Manifest.empty().toJson()));
    }

    private static void validateNodeJson(DataLayout layout, String nodeId) throws IOException {
        Map<String, Object> json = readJson(layout.nodeJson());
        if (!Long.valueOf(1).equals(json.get("formatVersion"))) {
            throw new DataDirectoryException("node.json: unsupported or missing formatVersion");
        }
        if (!nodeId.equals(json.get("nodeId"))) {
            throw new DataDirectoryException("node.json: nodeId " + json.get("nodeId")
                    + " does not match the configured node id " + nodeId);
        }
    }

    /** Strukturna validacija manifesta (odeljak 18.2); referencirane SSTable otvara {@code Engine.open}. */
    private static void validateManifest(DataLayout layout) throws IOException {
        ManifestStore.load(layout);
    }

    private static Map<String, Object> readJson(Path file) throws IOException {
        if (Files.size(file) > MAX_METADATA_BYTES) {
            throw new DataDirectoryException(file.getFileName() + " is unexpectedly large");
        }
        try {
            return FlatJson.parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new DataDirectoryException(file.getFileName() + " is not valid: " + e.getMessage(), e);
        }
    }

    private static boolean hasSstFiles(DataLayout layout) throws IOException {
        if (!Files.isDirectory(layout.sstDir())) {
            return false;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(layout.sstDir(), "sst-*.sst")) {
            return stream.iterator().hasNext();
        }
    }

    private static long computeNextWalId(DataLayout layout) throws IOException {
        long greatest = 0;
        for (long id : layout.walIds()) {
            greatest = Math.max(greatest, id);
        }
        if (Files.isDirectory(layout.tmpDir())) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(layout.tmpDir())) {
                for (Path p : stream) {
                    greatest = Math.max(greatest, DataLayout.parseWalTmpName(p.getFileName().toString()));
                }
            }
        }
        if (greatest == Long.MAX_VALUE) {
            throw new DataDirectoryException("WAL id space is exhausted");
        }
        return Math.max(1, greatest + 1);
    }

    /**
     * Koraci 5-6 oporavka (odeljak 21.1): poziva se TEK posle potpune validacije manifesta i referenciranih tabela,
     * da oporavak ne briše dokaze oslanjajući se na neispravan merodavan izvor. Briše zaostale privremene fajlove
     * (nikada izvor stanja, odeljak 14) i konačne {@code .sst} fajlove koje manifest ne navodi (orphan, I4), pa
     * izvršava force nad obuhvaćenim direktorijumima. Ne dira nijedan WAL. Ponovno izvršavanje posle pada usred
     * brisanja daje isti zaključak, jer se klasifikuje prema nepromenjenom manifestu.
     *
     * @return broj obrisanih fajlova
     */
    int cleanup(java.util.Set<Long> referencedTableIds) throws IOException {
        return cleanup(referencedTableIds, null);
    }

    /** Isto; svaki stvarno obrisan fajl uvećava {@code temporaryFilesRemoved} odnosno {@code orphanFilesRemoved}. */
    int cleanup(java.util.Set<Long> referencedTableIds, EngineStats stats) throws IOException {
        int removed = 0;
        boolean tmpTouched = false;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(layout.tmpDir())) {
            for (Path p : stream) {
                if (Files.isRegularFile(p) && Files.deleteIfExists(p)) {
                    removed++;
                    tmpTouched = true;
                    if (stats != null) {
                        stats.cells().temporaryFilesRemoved.incrementAndGet();
                    }
                }
            }
        }
        boolean sstTouched = false;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(layout.sstDir())) {
            for (Path p : stream) {
                long id = DataLayout.parseSstFileName(p.getFileName().toString());
                if (id > 0 && !referencedTableIds.contains(id) && Files.isRegularFile(p) && Files.deleteIfExists(p)) {
                    removed++;
                    sstTouched = true;
                    if (stats != null) {
                        stats.cells().orphanFilesRemoved.incrementAndGet();
                    }
                }
            }
        }
        if (tmpTouched) {
            DurableFiles.forceDirectory(layout.tmpDir());
        }
        if (sstTouched) {
            DurableFiles.forceDirectory(layout.sstDir());
        }
        return removed;
    }

    private static Path tmpFile(DataLayout layout, String finalName) {
        return layout.tmpDir().resolve(finalName + "." + UUID.randomUUID() + ".tmp");
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
