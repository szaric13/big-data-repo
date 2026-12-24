package dlsm.engine;

import static dlsm.engine.SSTableTestSupport.*;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.SSTableFormat.Footer;
import dlsm.engine.SSTableFormat.IndexEntry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SSTable builder (odeljci 17.1-17.3, 17.6) i finalizacija fajla (18.1). */
class SSTableWriterTest {

    @TempDir
    Path dir;

    private Path tmp(String name) {
        return dir.resolve(name);
    }

    private static List<IndexEntry> indexOf(byte[] file) {
        Footer f = footerOf(file);
        byte[] region = Arrays.copyOfRange(file, (int) f.indexOffset(), (int) (f.indexOffset() + f.indexLength()));
        return SSTableFormat.decodeIndex(region, f.blockCount(), "t");
    }

    @Test
    void fileConsistsOfHeaderDataBlocksIndexBloomAndFooterInThatOrder() throws Exception {
        Path f = tmp("t.sst");
        SSTableMeta meta = build(f, 3, put("alpha", 1, "A"), put("beta", 2, "B"), del("gamma", 3));
        byte[] b = bytes(f);
        assertEquals(3L, SSTableFormat.decodeHeader(Arrays.copyOfRange(b, 0, 24), "t"));
        Footer footer = footerOf(b);
        assertEquals(24, footer.dataOffset());
        assertEquals(footer.dataOffset() + footer.dataLength(), footer.indexOffset());
        assertEquals(footer.indexOffset() + footer.indexLength(), footer.bloomOffset());
        assertEquals(b.length - 360, footer.bloomOffset() + footer.bloomLength(), "regions tile the file exactly");
        assertEquals(b.length, meta.sizeBytes());
    }

    @Test
    void footerRecordsKeyRangeSequenceRangeAndEntryCountIncludingTombstones() throws Exception {
        Path f = tmp("t.sst");
        SSTableMeta meta = build(f, 9, put("beta", 40, "B"), del("delta", 12), put("zulu", 77, ""));
        assertEquals(new SSTableMeta(9, "beta", "zulu", 12, 77, 3, 1, Files.size(f)), meta);
        Footer footer = footerOf(bytes(f));
        assertEquals(3, footer.entryCount(), "tombstones are counted: entryCount is physical records");
        assertEquals("beta", footer.minKey());
        assertEquals("zulu", footer.maxKey());
        assertEquals(12, footer.minSequence());
        assertEquals(77, footer.maxSequence());
    }

    @Test
    void blocksAreClosedWhenTheNextEntryWouldExceedFourKiB() throws Exception {
        List<InternalRecord> in = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            in.add(put(String.format("key%03d", i), i + 1, "x".repeat(200))); // 15+6+200 = 221 bajt po zapisu
        }
        Path f = tmp("t.sst");
        SSTableMeta meta = build(f, 1, in);
        assertEquals(4096 / 221, 18);
        assertEquals((100 + 17) / 18, meta.blockCount(), "18 entries per block: 18*221=3978, 19*221=4199 > 4096");
        byte[] b = bytes(f);
        for (IndexEntry e : indexOf(b)) {
            int content = e.length() - SSTableFormat.BLOCK_FRAMING;
            assertTrue(content <= SSTableFormat.DATA_BLOCK_TARGET_BYTES, "content " + content);
        }
    }

    @Test
    void anEntryLargerThanTheTargetFormsItsOwnLargerBlock() throws Exception {
        Path f = tmp("t.sst");
        SSTableMeta meta = build(f, 1, put("a", 1, "small"), put("b", 2, new byte[10_000]), put("c", 3, "small"));
        assertEquals(3, meta.blockCount());
        List<IndexEntry> index = indexOf(bytes(f));
        assertTrue(index.get(1).length() > SSTableFormat.DATA_BLOCK_TARGET_BYTES);
        assertEquals(List.of("a", "b", "c"), index.stream().map(IndexEntry::firstKey).toList());
        // i kada je veliki zapis prvi
        SSTableMeta first = build(tmp("u.sst"), 2, put("a", 1, new byte[10_000]), put("b", 2, "small"));
        assertEquals(2, first.blockCount());
    }

    @Test
    void sparseIndexHasOneEntryPerBlockNotPerKeyAndPointsAtRealBlocks() throws Exception {
        Path f = tmp("t.sst");
        SSTableMeta meta = build(f, 1, standardRecords());
        byte[] b = bytes(f);
        List<IndexEntry> index = indexOf(b);
        assertEquals(meta.blockCount(), index.size());
        assertTrue(index.size() < meta.entryCount() / 10, "sparse: far fewer index entries than keys");
        long expectedOffset = 24;
        for (IndexEntry e : index) {
            assertEquals(expectedOffset, e.offset(), "blocks are contiguous");
            List<InternalRecord> records = SSTableFormat.decodeBlock(
                    Arrays.copyOfRange(b, (int) e.offset(), (int) e.offset() + e.length()), "t");
            assertEquals(e.firstKey(), records.get(0).key(), "the index key is the first key of its block");
            expectedOffset += e.length();
        }
    }

    @Test
    void tombstonesArePhysicallyStoredWithKindAndSequence() throws Exception {
        Path f = tmp("t.sst");
        build(f, 1, put("a", 1, "A"), del("b", 5));
        try (SSTable t = SSTable.open(f, 1)) {
            InternalRecord r = t.find("b");
            assertNotNull(r);
            assertEquals(InternalRecord.Kind.DELETE, r.kind());
            assertEquals(5, r.sequence());
            assertNull(r.value());
        }
    }

    @Test
    void bloomFilterContainsEveryKeyIncludingTombstoneKeys() throws Exception {
        Path f = tmp("t.sst");
        List<InternalRecord> in = standardRecords();
        build(f, 1, in);
        try (SSTable t = SSTable.open(f, 1)) {
            for (InternalRecord r : in) {
                assertNotNull(t.find(r.key()), r.key());
            }
            assertEquals(0, t.bloomSkips(), "no stored key (tombstones included) may get a negative Bloom answer");
        }
    }

    @Test
    void bloomFilterIsSizedAsMaxOf64AndTenBitsPerOutputRecord() throws Exception {
        Path f = tmp("t.sst");
        build(f, 1, standardRecords());
        Footer footer = footerOf(bytes(f));
        assertEquals(BloomFilter.REGION_OVERHEAD + (10 * 200 + 7) / 8, footer.bloomLength());
        build(tmp("s.sst"), 2, put("a", 1, "x"));
        assertEquals(BloomFilter.REGION_OVERHEAD + 8, footerOf(bytes(tmp("s.sst"))).bloomLength(), "minimum 64 bits");
    }

    @Test
    void aLargerFilterThanTheOutputNeedsIsAcceptedForCompaction() throws Exception {
        Path f = tmp("t.sst");
        List<InternalRecord> in = List.of(put("a", 1, "x"), put("b", 2, "y"));
        SSTableMeta meta = SSTableWriter.write(f, 1, in.iterator(), 1000);
        assertEquals(2, meta.entryCount());
        assertEquals(BloomFilter.REGION_OVERHEAD + 1250, footerOf(bytes(f)).bloomLength());
        try (SSTable t = SSTable.open(f, 1)) {
            assertNotNull(t.find("a"));
        }
    }

    @Test
    void moreRecordsThanTheFilterWasSizedForAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> SSTableWriter.write(tmp("t.sst"), 1, List.of(put("a", 1, "x"), put("b", 2, "y")).iterator(), 1));
        assertFalse(Files.exists(tmp("t.sst")), "a failed build leaves no file");
    }

    @Test
    void duplicateOrDescendingKeysAreRejectedAndLeaveNoTemporaryFile() {
        assertThrows(IllegalArgumentException.class, () -> build(tmp("d.sst"), 1, put("a", 1, "x"), put("a", 2, "y")));
        assertFalse(Files.exists(tmp("d.sst")));
        assertThrows(IllegalArgumentException.class, () -> build(tmp("e.sst"), 1, put("b", 1, "x"), put("a", 2, "y")));
        assertFalse(Files.exists(tmp("e.sst")));
    }

    @Test
    void emptyInputDoesNotProduceAnSstable() {
        assertThrows(IllegalArgumentException.class,
                () -> SSTableWriter.write(tmp("t.sst"), 1, List.<InternalRecord>of().iterator(), 0));
        assertFalse(Files.exists(tmp("t.sst")));
    }

    @Test
    void invalidKeysAndOversizedValuesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> build(tmp("a.sst"), 1, put("bad key", 1, "x")));
        assertThrows(IllegalArgumentException.class, () -> build(tmp("b.sst"), 1, put("a", 1, new byte[Engine.MAX_VALUE_BYTES + 1])));
        assertThrows(IllegalArgumentException.class, () -> build(tmp("c.sst"), 0, put("a", 1, "x")), "table id must be positive");
    }

    @Test
    void aPreexistingFileAtTheTemporaryPathIsNeverOverwrittenOrDeleted() throws Exception {
        Path f = tmp("t.sst");
        Files.writeString(f, "someone else's data");
        assertThrows(IOException.class, () -> build(f, 1, put("a", 1, "x")));
        assertEquals("someone else's data", Files.readString(f));
    }

    @Test
    void identicalInputProducesByteIdenticalFiles() throws Exception {
        build(tmp("a.sst"), 4, standardRecords());
        build(tmp("b.sst"), 4, standardRecords());
        assertArrayEquals(bytes(tmp("a.sst")), bytes(tmp("b.sst")));
    }

    @Test
    void returnedMetadataEqualsWhatTheProductionReaderReportsForTheFile() throws Exception {
        Path f = tmp("t.sst");
        SSTableMeta built = build(f, 6, standardRecords());
        try (SSTable t = SSTable.open(f, 6)) {
            assertEquals(built, t.meta());
        }
    }

    @Test
    void largestValuesRoundTrip() throws Exception {
        Path f = tmp("t.sst");
        byte[] big = new byte[Engine.MAX_VALUE_BYTES];
        Arrays.fill(big, (byte) 7);
        build(f, 1, put("a".repeat(128), 1, big), put("b", 2, ""));
        try (SSTable t = SSTable.open(f, 1)) {
            assertArrayEquals(big, t.find("a".repeat(128)).value());
            assertEquals(0, t.find("b").value().length, "empty value stays a value");
        }
    }

    @Test
    void aFrozenMemTableCanBeWrittenDirectlyAsFlushInput() throws Exception {
        MemTable table = new MemTable();
        table.apply(put("b", 2, "B"));
        table.apply(del("a", 1));
        table.apply(put("c", 3, "C"));
        table.freeze();
        SSTableMeta meta = SSTableWriter.write(tmp("t.sst"), 1, table.all(), table.size());
        assertEquals(3, meta.entryCount());
        assertEquals("a", meta.minKey());
    }

    // ---------- finalizacija (odeljak 18.1: "finalizovana SSTable") ----------

    /** Beleži redosled trajnih poziva, a delegira pravom sistemu fajlova. */
    private static class Recording implements DurableIo {
        final List<String> calls = new ArrayList<>();

        @Override
        public void forceFile(Path file) throws IOException {
            calls.add("forceFile:" + file.getFileName());
            DurableIo.SYSTEM.forceFile(file);
        }

        @Override
        public void moveAtomic(Path source, Path target, boolean replace) throws IOException {
            calls.add("move:" + source.getFileName() + "->" + target.getFileName() + ":replace=" + replace);
            DurableIo.SYSTEM.moveAtomic(source, target, replace);
        }

        @Override
        public void forceDirectory(Path d) throws IOException {
            calls.add("forceDir:" + d.getFileName());
            DurableIo.SYSTEM.forceDirectory(d);
        }
    }

    @Test
    void finalizeForcesTheFileThenRenamesWithoutReplaceThenForcesTheSstDirectory() throws Exception {
        DataLayout layout = layout(dir.resolve("root"));
        Path tmp = SSTableWriter.newTmpPath(layout, 7);
        build(tmp, 7, put("a", 1, "x"));
        Recording io = new Recording();
        Path target = SSTableWriter.finalizeFile(layout, tmp, 7, io);
        assertEquals(List.of("forceFile:" + tmp.getFileName(),
                "move:" + tmp.getFileName() + "->sst-00000000000000000007.sst:replace=false",
                "forceDir:sst"), io.calls);
        assertTrue(Files.isRegularFile(target));
        assertFalse(Files.exists(tmp));
    }

    @Test
    void finalizeNeverOverwritesAnExistingFinalFile() throws Exception {
        DataLayout layout = layout(dir.resolve("root"));
        install(layout, 7, put("a", 1, "x"));
        byte[] before = bytes(layout.sstFile(7));
        Path tmp = SSTableWriter.newTmpPath(layout, 7);
        build(tmp, 7, put("zzz", 9, "other"));
        assertThrows(FileAlreadyExistsException.class, () -> SSTableWriter.finalizeFile(layout, tmp, 7, DurableIo.SYSTEM));
        assertArrayEquals(before, bytes(layout.sstFile(7)), "the existing file is untouched");
    }

    @Test
    void unsupportedAtomicMoveFailsFinalizationInsteadOfFallingBackToCopy() throws Exception {
        DataLayout layout = layout(dir.resolve("root"));
        Path tmp = SSTableWriter.newTmpPath(layout, 7);
        build(tmp, 7, put("a", 1, "x"));
        DurableIo noAtomic = new Recording() {
            @Override
            public void moveAtomic(Path s, Path t, boolean r) throws IOException {
                throw new AtomicMoveNotSupportedException(s.toString(), t.toString(), "test");
            }
        };
        assertThrows(AtomicMoveNotSupportedException.class, () -> SSTableWriter.finalizeFile(layout, tmp, 7, noAtomic));
        assertFalse(Files.exists(layout.sstFile(7)), "no copy/delete fallback");
    }

    @Test
    void temporaryNameCarriesTheTableIdSoItsIdIsCountedAtStartup() throws Exception {
        DataLayout layout = layout(dir.resolve("root"));
        Path tmp = SSTableWriter.newTmpPath(layout, 31);
        assertEquals(31, DataLayout.parseSstTmpName(tmp.getFileName().toString()));
        assertEquals(layout.tmpDir(), tmp.getParent());
        ByteBuffer.allocate(0);
    }
}
