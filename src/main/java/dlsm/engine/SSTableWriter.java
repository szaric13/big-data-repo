package dlsm.engine;

import dlsm.engine.SSTableFormat.IndexEntry;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/**
 * Jedini builder SSTable fajlova; koriste ga i flush i compaction (odeljak 17.6). Ne zna odakle zapisi dolaze.
 * Ne objavljuje ništa: gradi privremeni fajl, sam ga proverava produkcionim reader-om i vraća metapodatke.
 * Sync, preimenovanje i manifest rade {@link #finalizeFile} i {@link ManifestStore}.
 */
final class SSTableWriter {

    private SSTableWriter() {
    }

    /**
     * Gradi kompletan SSTable u {@code tmpFile} (korak 1-8 iz odeljka 17.6).
     *
     * @param input        zapisi u STROGO rastućem redosledu ključeva, najviše jedan po ključu (tombstone je zapis)
     * @param bloomEntries broj zapisa za koji se dimenzioniše Bloom filter ({@code >=} stvarni broj; flush zna tačan
     *                     broj, compaction sme da prijavi zbir ulaza)
     * @throws IllegalArgumentException prazan ulaz, ulaz koji nije strogo rastući, nevažeći ključ/vrednost,
     *                                  više zapisa nego što je filter dimenzionisan
     */
    static SSTableMeta write(Path tmpFile, long tableId, Iterator<InternalRecord> input, long bloomEntries)
            throws IOException {
        return write(tmpFile, tableId, input, bloomEntries, null);
    }

    /** Isto; neuspeo upis koji sam ukloni svoj privremeni fajl to upisuje u {@code temporaryFilesRemoved}. */
    static SSTableMeta write(Path tmpFile, long tableId, Iterator<InternalRecord> input, long bloomEntries,
                             EngineStats stats) throws IOException {
        if (tableId <= 0) {
            throw new IllegalArgumentException("tableId must be positive");
        }
        boolean success = false;
        boolean created = false;
        try (FileChannel channel = FileChannel.open(tmpFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            created = true; // CREATE_NEW: tuđ postojeći fajl se nikad ne briše
            Out out = new Out(channel);
            out.put(SSTableFormat.encodeHeader(tableId));                       // korak 1

            BloomFilter bloom = BloomFilter.create(bloomEntries);
            List<IndexEntry> index = new ArrayList<>();
            List<InternalRecord> block = new ArrayList<>();
            int blockContent = 0;
            long count = 0;
            long minSeq = Long.MAX_VALUE;
            long maxSeq = 0;
            String minKey = null;
            String previousKey = null;

            while (input.hasNext()) {
                InternalRecord r = input.next();                                // korak 2
                Validation.validateKey(r.key());
                if (r.kind() == InternalRecord.Kind.PUT) {
                    Validation.validateValue(r.value());
                }
                if (previousKey != null && r.key().compareTo(previousKey) <= 0) {
                    throw new IllegalArgumentException("SSTable input must be strictly ascending by key: '"
                            + r.key() + "' after '" + previousKey + "'");
                }
                if (count >= bloomEntries) {
                    throw new IllegalArgumentException("more records than the Bloom filter was sized for ("
                            + bloomEntries + ")");
                }
                int size = SSTableFormat.entrySize(r);                          // korak 4: pakovanje
                if (!block.isEmpty() && blockContent + size > SSTableFormat.DATA_BLOCK_TARGET_BYTES) {
                    flushBlock(out, block, index);
                    blockContent = 0;
                }
                block.add(r);                                                   // korak 3
                blockContent += size;
                bloom.add(r.key());                                             // i tombstone ključevi
                if (minKey == null) {
                    minKey = r.key();
                }
                previousKey = r.key();
                minSeq = Math.min(minSeq, r.sequence());
                maxSeq = Math.max(maxSeq, r.sequence());
                count++;
            }
            if (count == 0) {
                throw new IllegalArgumentException("empty input does not produce an SSTable");
            }
            flushBlock(out, block, index);

            long dataOffset = SSTableFormat.HEADER_LENGTH;
            long dataLength = out.offset - dataOffset;
            byte[] indexRegion = SSTableFormat.encodeIndex(index);              // korak 6
            long indexOffset = out.offset;
            out.put(indexRegion);
            byte[] bloomRegion = bloom.encode(count);
            long bloomOffset = out.offset;
            out.put(bloomRegion);
            SSTableFormat.Footer footer = new SSTableFormat.Footer(tableId, dataOffset, dataLength,
                    indexOffset, indexRegion.length, bloomOffset, bloomRegion.length, count, index.size(),
                    minSeq, maxSeq, minKey, previousKey);
            out.put(SSTableFormat.encodeFooter(footer));                        // korak 7
            long size = out.offset;
            SSTableMeta built = new SSTableMeta(tableId, minKey, previousKey, minSeq, maxSeq, count, index.size(), size);

            // korak 8: isti strukturni reader kao pri pokretanju; neslaganje writer/reader otkriva se pre objavljivanja
            try (SSTable verify = SSTable.open(tmpFile, tableId)) {
                if (!verify.meta().equals(built)) {
                    throw new IOException("self-check failed: reader metadata " + verify.meta()
                            + " differ from writer metadata " + built);
                }
            }
            success = true;
            return built;
        } finally {
            if (!success && created && DurableFiles.deleteQuietly(tmpFile) && stats != null) {
                stats.cells().temporaryFilesRemoved.incrementAndGet();
            }
        }
    }

    private static void flushBlock(Out out, List<InternalRecord> block, List<IndexEntry> index) throws IOException {
        if (block.isEmpty()) {
            return;
        }
        byte[] bytes = SSTableFormat.encodeBlock(block);
        index.add(new IndexEntry(block.get(0).key(), out.offset, bytes.length)); // korak 5
        out.put(bytes);
        block.clear();
    }

    /**
     * "Finalizovana SSTable" (odeljak 18.1): force kompletnog privremenog fajla, atomsko preimenovanje na
     * rezervisanu konačnu putanju (postojeće odredište je greška) i force {@code sst/}. Tabela time još NIJE
     * objavljena: to radi tek trajan manifest.
     */
    static Path finalizeFile(DataLayout layout, Path tmpFile, long tableId, DurableIo io) throws IOException {
        return finalizeFile(layout, tmpFile, tableId, io, FailpointRegistry.DISABLED);
    }

    /**
     * Isto, sa tri {@code sstable.*} hook-a. Svaki je neposredno PRE poziva B u istom {@code throws IOException} toku,
     * pa {@code IO_ERROR} ide istom granom greške kao stvaran otkaz tog poziva.
     */
    static Path finalizeFile(DataLayout layout, Path tmpFile, long tableId, DurableIo io,
                             FailpointRegistry failpoints) throws IOException {
        return finalizeFile(layout, tmpFile, tableId, io, failpoints, phase -> { });
    }

    /**
     * Isto, uz {@code phases}: poziva se PRE svakog hook-a sa fazom koju hook najavljuje (faza je B iz "after-A.before-B"):
     * {@code SYNC_OUTPUT} pre {@code sstable.after-write.before-sync}, {@code FINALIZE_OUTPUT} pre preostala dva.
     */
    static Path finalizeFile(DataLayout layout, Path tmpFile, long tableId, DurableIo io,
                             FailpointRegistry failpoints, java.util.function.Consumer<StorageStatus.MaintenancePhase> phases)
            throws IOException {
        Path target = layout.sstFile(tableId);
        phases.accept(StorageStatus.MaintenancePhase.SYNC_OUTPUT);
        failpoints.hitIo(Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC, null, Failpoints.KEY_TABLE_ID, tableId);
        io.forceFile(tmpFile);
        phases.accept(StorageStatus.MaintenancePhase.FINALIZE_OUTPUT);
        failpoints.hitIo(Failpoints.SSTABLE_AFTER_SYNC_BEFORE_RENAME, null, Failpoints.KEY_TABLE_ID, tableId);
        io.moveAtomic(tmpFile, target, false);
        failpoints.hitIo(Failpoints.SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, null, Failpoints.KEY_TABLE_ID, tableId);
        io.forceDirectory(layout.sstDir());
        return target;
    }

    static Path newTmpPath(DataLayout layout, long tableId) {
        return layout.tmpDir().resolve(DataLayout.sstTmpName(tableId, UUID.randomUUID().toString()));
    }

    private static final class Out {
        private final FileChannel channel;
        long offset;

        Out(FileChannel channel) {
            this.channel = channel;
        }

        void put(byte[] bytes) throws IOException {
            DurableFiles.writeFully(channel, ByteBuffer.wrap(bytes));
            offset += bytes.length;
        }
    }
}
