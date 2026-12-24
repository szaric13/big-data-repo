package dlsm.engine;

import dlsm.engine.SSTableFormat.Footer;
import dlsm.engine.SSTableFormat.IndexEntry;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Čitač jedne objavljene SSTable (odeljci 11.2, 12, 17). Pri otvaranju PROLAZI STRIMOVANJEM kroz ceo fajl i
 * validira svaku oblast (REQUIRED politika pokretanja, odeljak 17.3); u memoriji ostaju samo retki indeks i Bloom
 * filter. Svako kasnije čitanje bloka ponovo proverava njegovu kontrolnu sumu.
 *
 * <p>Thread-safe za čitanje: koristi samo pozicione {@code read} pozive i nepromenljivo stanje; brojači su atomski.
 */
final class SSTable implements ReadSource, Closeable {

    private final Path path;
    private final FileChannel channel;
    private final long fileSize;
    private final SSTableMeta meta;
    private final List<IndexEntry> index;
    private final BloomFilter bloom;
    /** Statistike engine-a (odeljak 24); {@code null} za čitače izvan engine-a (npr. samoprovera writer-a). */
    private final EngineStats stats;

    private final AtomicLong keyRangeSkips = new AtomicLong();
    private final AtomicLong bloomChecks = new AtomicLong();
    private final AtomicLong bloomSkips = new AtomicLong();
    private final AtomicLong bloomFalsePositives = new AtomicLong();
    private final AtomicLong blockReads = new AtomicLong();
    private final AtomicLong rangeBlockReads = new AtomicLong();

    private SSTable(Path path, FileChannel channel, long fileSize, SSTableMeta meta, List<IndexEntry> index,
                    BloomFilter bloom, EngineStats stats) {
        this.path = path;
        this.channel = channel;
        this.fileSize = fileSize;
        this.meta = meta;
        this.index = index;
        this.bloom = bloom;
        this.stats = stats;
    }

    SSTableMeta meta() {
        return meta;
    }

    Path path() {
        return path;
    }

    /** Broj stavki retkog indeksa (jedna po bloku). */
    int indexEntries() {
        return index.size();
    }

    // ---------------- otvaranje i potpuna validacija ----------------

    /**
     * @param expectedTableId ID iz imena fajla / manifesta; mora se poklapati sa zaglavljem i footer-om
     * @throws SSTableCorruptionException svako kršenje formata (I7)
     * @throws IOException                I/O greška
     */
    static SSTable open(Path file, long expectedTableId) throws IOException {
        return open(file, expectedTableId, null);
    }

    /**
     * Isto, ali čitač koji pripada engine-u: svako logičko učitavanje bloka (i pri validaciji u ovoj metodi) i svaka
     * Bloom konsultacija ulaze u {@code stats} (odeljak 24).
     */
    static SSTable open(Path file, long expectedTableId, EngineStats stats) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
        try {
            return validateAndBuild(file, channel, expectedTableId, stats);
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    /** Rezultat potpune validacije; ništa u njemu ne drži otvoren fajl. */
    record Validated(SSTableMeta meta, Footer footer, List<IndexEntry> index, BloomFilter bloom) {
    }

    /**
     * Posmatrač potpune validacije: dobija svaku oblast tek pošto je ta oblast dekodirana, a {@link #stage} pre nego što
     * počne. Koristi ga offline inspector da bi pri oštećenju znao dokle je validator stigao; validator je isti kod koji
     * koristi engine, pa se verdikt ne može razići.
     */
    interface Observer {
        Observer NONE = new Observer() { };

        /** Oblast koja se upravo proverava: header, footer, regions, index, bloom, index-layout, block@&lt;offset&gt;, statistics. */
        default void stage(String name) {
        }

        default void header(long tableId) {
        }

        default void footer(Footer footer, long fileSize) {
        }

        default void index(List<IndexEntry> index) {
        }

        default void bloom(BloomFilter.Decoded region, long regionLength) {
        }

        default void block(IndexEntry entry, List<InternalRecord> records) {
        }
    }

    /**
     * Samo za čitanje: otvara fajl sa READ, validira istim putem kao pokretanje, zatvara. {@code expectedTableId}
     * se poredi sa zaglavljem i footer-om.
     */
    static Validated validateReadOnly(Path file, long expectedTableId, Observer observer) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return validate(file, channel, expectedTableId, null, observer);
        }
    }

    private static SSTable validateAndBuild(Path file, FileChannel channel, long expectedTableId, EngineStats stats)
            throws IOException {
        Validated v = validate(file, channel, expectedTableId, stats, Observer.NONE);
        return new SSTable(file, channel, v.meta().sizeBytes(), v.meta(), List.copyOf(v.index()), v.bloom(), stats);
    }

    private static Validated validate(Path file, FileChannel channel, long expectedTableId, EngineStats stats, Observer obs)
            throws IOException {
        String where = file.getFileName().toString();
        long size = channel.size();
        obs.stage("header");
        if (size < SSTableFormat.HEADER_LENGTH + SSTableFormat.MIN_BLOCK_LENGTH + SSTableFormat.FOOTER_LENGTH) {
            throw new SSTableCorruptionException(where + ": file too short to be an SSTable (" + size + " bytes)", CorruptionCategory.FRAMING);
        }
        long headerId = SSTableFormat.decodeHeader(readExact(channel, 0, SSTableFormat.HEADER_LENGTH, size, where), where);
        obs.header(headerId);
        obs.stage("footer");
        Footer footer = SSTableFormat.decodeFooter(
                readExact(channel, size - SSTableFormat.FOOTER_LENGTH, SSTableFormat.FOOTER_LENGTH, size, where), where);
        obs.footer(footer, size);
        obs.stage("regions");
        if (headerId != footer.tableId()) {
            throw new SSTableCorruptionException(where + ": header table id " + headerId + " differs from footer " + footer.tableId(), CorruptionCategory.CONSISTENCY);
        }
        if (headerId != expectedTableId) {
            throw new SSTableCorruptionException(where + ": table id " + headerId + " differs from the expected " + expectedTableId, CorruptionCategory.CONSISTENCY);
        }

        // Granice oblasti protiv STVARNE veličine fajla, pre ikakve dodele: oblasti tačno popunjavaju fajl.
        long bodyEnd = size - SSTableFormat.FOOTER_LENGTH;
        for (long len : new long[] {footer.dataLength(), footer.indexLength(), footer.bloomLength()}) {
            if (len > size) {
                throw new SSTableCorruptionException(where + ": region length exceeds the file size", CorruptionCategory.FRAMING);
            }
        }
        if (footer.indexLength() > Integer.MAX_VALUE - 16 || footer.bloomLength() > Integer.MAX_VALUE - 16) {
            throw new SSTableCorruptionException(where + ": index or Bloom region is implausibly large", CorruptionCategory.FRAMING);
        }
        if (footer.dataOffset() != SSTableFormat.HEADER_LENGTH
                || footer.indexOffset() != footer.dataOffset() + footer.dataLength()
                || footer.bloomOffset() != footer.indexOffset() + footer.indexLength()
                || footer.bloomOffset() + footer.bloomLength() != bodyEnd) {
            throw new SSTableCorruptionException(where + ": regions overlap, leave gaps or lie outside the file", CorruptionCategory.CONSISTENCY);
        }
        if (footer.dataLength() < SSTableFormat.MIN_BLOCK_LENGTH) {
            throw new SSTableCorruptionException(where + ": data region too small", CorruptionCategory.FRAMING);
        }

        obs.stage("index");
        List<IndexEntry> index = SSTableFormat.decodeIndex(
                readExact(channel, footer.indexOffset(), (int) footer.indexLength(), size, where),
                footer.blockCount(), where);
        obs.index(index);
        obs.stage("bloom");
        BloomFilter.Decoded bloomRegion = BloomFilter.decode(
                readExact(channel, footer.bloomOffset(), (int) footer.bloomLength(), size, where), where);
        obs.bloom(bloomRegion, footer.bloomLength());
        if (bloomRegion.entryCount() != footer.entryCount()) {
            throw new SSTableCorruptionException(where + ": Bloom entry count differs from the footer", CorruptionCategory.CONSISTENCY);
        }
        BloomFilter bloom = bloomRegion.filter();

        // Indeks: blokovi tačno popunjavaju oblast podataka, bez preklapanja; prvi ključevi strogo rastu.
        obs.stage("index-layout");
        long expectedOffset = footer.dataOffset();
        String previousFirst = null;
        for (IndexEntry e : index) {
            if (e.offset() != expectedOffset) {
                throw new SSTableCorruptionException(where + ": index blocks are not contiguous at offset " + e.offset(), CorruptionCategory.ORDERING);
            }
            if (previousFirst != null && e.firstKey().compareTo(previousFirst) <= 0) {
                throw new SSTableCorruptionException(where + ": index keys are not strictly ascending", CorruptionCategory.ORDERING);
            }
            previousFirst = e.firstKey();
            expectedOffset += e.length();
        }
        if (expectedOffset != footer.indexOffset()) {
            throw new SSTableCorruptionException(where + ": index blocks do not fill the data region", CorruptionCategory.CONSISTENCY);
        }

        // Strimovanje: svaki blok, jedan po jedan.
        long entries = 0;
        long minSeq = Long.MAX_VALUE;
        long maxSeq = 0;
        String first = null;
        String last = null;
        for (IndexEntry e : index) {
            obs.stage("block@" + e.offset());
            byte[] blockBytes = readExact(channel, e.offset(), e.length(), size, where);
            if (stats != null) {
                stats.blockRead(e.length(), false);      // validacija pri pokretanju se računa (odeljak 24)
            }
            List<InternalRecord> records = SSTableFormat.decodeBlock(blockBytes, where + "@" + e.offset());
            obs.block(e, records);
            if (!records.get(0).key().equals(e.firstKey())) {
                throw new SSTableCorruptionException(where + ": index key does not match the first key of its block", CorruptionCategory.CONSISTENCY);
            }
            for (InternalRecord r : records) {
                if (last != null && r.key().compareTo(last) <= 0) {
                    throw new SSTableCorruptionException(where + ": keys are not strictly ascending across blocks", CorruptionCategory.ORDERING);
                }
                if (!bloom.mightContain(r.key())) {
                    throw new SSTableCorruptionException(where + ": Bloom filter has a false negative for '" + r.key() + "'", CorruptionCategory.CONSISTENCY);
                }
                last = r.key();
                if (first == null) {
                    first = r.key();
                }
                minSeq = Math.min(minSeq, r.sequence());
                maxSeq = Math.max(maxSeq, r.sequence());
            }
            entries += records.size();
        }
        obs.stage("statistics");
        if (entries != footer.entryCount() || !footer.minKey().equals(first) || !footer.maxKey().equals(last)
                || footer.minSequence() != minSeq || footer.maxSequence() != maxSeq) {
            throw new SSTableCorruptionException(where + ": footer statistics contradict the data blocks", CorruptionCategory.CONSISTENCY);
        }
        SSTableMeta meta = new SSTableMeta(footer.tableId(), first, last, minSeq, maxSeq, entries, index.size(), size);
        return new Validated(meta, footer, index, bloom);
    }

    /** Čita tačno {@code length} bajtova; opseg mora biti unutar STVARNE veličine fajla. */
    private static byte[] readExact(FileChannel channel, long position, int length, long size, String where)
            throws IOException {
        if (position < 0 || length < 0 || position + length > size) {
            throw new SSTableCorruptionException(where + ": read of " + length + " bytes at " + position
                    + " lies outside the file (" + size + " bytes)", CorruptionCategory.FRAMING);
        }
        ByteBuffer buffer = ByteBuffer.allocate(length);
        long at = position;
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer, at);
            if (n < 0) {
                throw new SSTableCorruptionException(where + ": file ended at " + at + " while reading", CorruptionCategory.FRAMING);
            }
            at += n;
        }
        return buffer.array();
    }

    // ---------------- GET (odeljak 11.2) ----------------

    @Override
    public InternalRecord find(String key) {
        if (key.compareTo(meta.minKey()) < 0 || key.compareTo(meta.maxKey()) > 0) {   // korak 1
            keyRangeSkips.incrementAndGet();
            return null;
        }
        bloomChecks.incrementAndGet();                                                // korak 2
        if (!bloom.mightContain(key)) {                                               // korak 3
            bloomSkips.incrementAndGet();
            if (stats != null) {
                stats.cells().bloomNegativeSkips.incrementAndGet();
            }
            return null;
        }
        if (stats != null) {
            stats.cells().bloomPositiveProbes.incrementAndGet();
        }
        int position = floor(key);                                                    // korak 4
        if (position < 0) {
            return null; // nemoguće za key >= minKey, ali nikad ne čitaj blok na pogrešnom mestu
        }
        List<InternalRecord> records = readBlock(index.get(position), blockReads, false); // korak 5
        int found = -1;
        for (int lo = 0, hi = records.size() - 1; lo <= hi; ) {
            int mid = (lo + hi) >>> 1;
            int cmp = records.get(mid).key().compareTo(key);
            if (cmp == 0) {
                found = mid;
                break;
            } else if (cmp < 0) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (found < 0) {                                                              // korak 6
            bloomFalsePositives.incrementAndGet();
            return null;
        }
        return records.get(found);
    }

    /** Indeks poslednje stavke retkog indeksa čiji je prvi ključ {@code <= key}; -1 ako je key ispred svih. */
    private int floor(String key) {
        int lo = 0;
        int hi = index.size() - 1;
        int result = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (index.get(mid).firstKey().compareTo(key) <= 0) {
                result = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return result;
    }

    /** @param forScan blok se učitava za SCAN (a ne za GET ni za flush/compaction ulaz): ulazi u rangeScanBlocksRead */
    private List<InternalRecord> readBlock(IndexEntry entry, AtomicLong counter, boolean forScan) {
        counter.incrementAndGet();
        String where = path.getFileName() + "@" + entry.offset();
        try {
            byte[] bytes = readExact(channel, entry.offset(), entry.length(), fileSize, where);
            if (stats != null) {
                stats.blockRead(entry.length(), forScan);
            }
            return SSTableFormat.decodeBlock(bytes, where);
        } catch (IOException e) {
            throw new UncheckedIOException(where + ": cannot read data block", e);
        }
    }

    // ---------------- SCAN (odeljak 12) ----------------

    @Override
    public Iterator<InternalRecord> range(String startInclusive, String endExclusive) {
        if (startInclusive.compareTo(endExclusive) >= 0
                || endExclusive.compareTo(meta.minKey()) <= 0 || startInclusive.compareTo(meta.maxKey()) > 0) {
            keyRangeSkips.incrementAndGet();
            return Collections.emptyIterator();
        }
        return new RangeIterator(startInclusive, endExclusive, true);
    }

    /** Svi zapisi tabele po redosledu ključeva (za flush/compaction ulaze). */
    Iterator<InternalRecord> all() {
        return new RangeIterator(meta.minKey(), meta.maxKey() + "\u0000", false);
    }

    /** Pozicionira se retkim indeksom blizu {@code start} i čita uzastopne blokove, lenjo. */
    private final class RangeIterator implements Iterator<InternalRecord> {
        private final String start;
        private final String end;
        private final boolean forScan;
        private int blockIndex;
        private List<InternalRecord> block;
        private int position;
        private InternalRecord next;
        private boolean finished;

        RangeIterator(String start, String end, boolean forScan) {
            this.start = start;
            this.end = end;
            this.forScan = forScan;
            this.blockIndex = Math.max(0, floor(start));
            advance();
        }

        private void advance() {
            next = null;
            while (!finished) {
                if (block == null) {
                    if (blockIndex >= index.size() || index.get(blockIndex).firstKey().compareTo(end) >= 0) {
                        finished = true;
                        return;
                    }
                    block = readBlock(index.get(blockIndex), rangeBlockReads, forScan);
                    position = 0;
                }
                while (position < block.size()) {
                    InternalRecord r = block.get(position++);
                    if (r.key().compareTo(start) < 0) {
                        continue;
                    }
                    if (r.key().compareTo(end) >= 0) {
                        finished = true;
                        return;
                    }
                    next = r;
                    return;
                }
                block = null;
                blockIndex++;
            }
        }

        @Override
        public boolean hasNext() {
            return next != null;
        }

        @Override
        public InternalRecord next() {
            if (next == null) {
                throw new NoSuchElementException();
            }
            InternalRecord result = next;
            advance();
            return result;
        }
    }

    // ---------------- brojači (dokaz za testove) ----------------

    long keyRangeSkips() {
        return keyRangeSkips.get();
    }

    long bloomChecks() {
        return bloomChecks.get();
    }

    /** Pretrage prekinute negativnim Bloom odgovorom, bez čitanja bloka. */
    long bloomSkips() {
        return bloomSkips.get();
    }

    /** Bloom je rekao "možda", a blok ključ nije sadržao. */
    long bloomFalsePositives() {
        return bloomFalsePositives.get();
    }

    /** Blokovi pročitani zbog GET-a. */
    long blockReads() {
        return blockReads.get();
    }

    /** Blokovi pročitani zbog SCAN-a. */
    long rangeBlockReads() {
        return rangeBlockReads.get();
    }

    void resetCounters() {
        keyRangeSkips.set(0);
        bloomChecks.set(0);
        bloomSkips.set(0);
        bloomFalsePositives.set(0);
        blockReads.set(0);
        rangeBlockReads.set(0);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
