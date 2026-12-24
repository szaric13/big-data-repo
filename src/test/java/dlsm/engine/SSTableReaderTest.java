package dlsm.engine;

import static dlsm.engine.SSTableTestSupport.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.SSTableFormat.Footer;
import dlsm.engine.SSTableFormat.IndexEntry;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SSTable reader: GET (odeljak 11.2), iterator za SCAN (12), retki indeks (17.4), otkrivanje oštećenja (I7, 17.3). */
class SSTableReaderTest {

    @TempDir
    Path dir;

    /** Nikad se ne menja: testovi koji kvare fajl rade nad kopijom. */
    private byte[] pristine() throws Exception {
        Path f = dir.resolve("pristine.sst");
        if (!Files.exists(f)) {
            build(f, 1, standardRecords());
        }
        return Files.readAllBytes(f);
    }

    private Path standard() throws Exception {
        Path f = dir.resolve("std.sst");
        if (!Files.exists(f)) {
            build(f, 1, standardRecords());
        }
        return f;
    }

    // ---------- GET ----------

    @Test
    void findReturnsPutValueTombstoneAndNothingForMissingKeys() throws Exception {
        try (SSTable t = SSTable.open(standard(), 1)) {
            assertEquals(1 + 5, t.find("key005").sequence());
            assertEquals(InternalRecord.Kind.PUT, t.find("key005").kind());
            assertEquals(InternalRecord.Kind.DELETE, t.find("key009").kind(), "tombstone is a version, not absence");
            assertNull(t.find("key005.x"));
            assertNull(t.find("a"));
            assertNull(t.find("zzz"));
        }
    }

    @Test
    void keyOutsideTheValidatedKeyRangeIsRejectedWithoutBloomCheckOrBlockRead() throws Exception {
        try (SSTable t = SSTable.open(standard(), 1)) {
            assertNull(t.find("a"));
            assertNull(t.find("zzz"));
            assertEquals(2, t.keyRangeSkips());
            assertEquals(0, t.bloomChecks());
            assertEquals(0, t.blockReads());
        }
    }

    @Test
    void negativeBloomAnswerStopsTheSearchWithoutReadingAnyDataBlock() throws Exception {
        try (SSTable t = SSTable.open(standard(), 1)) {
            for (int i = 0; i < 2000; i++) {
                assertNull(t.find(String.format("key%03d.%d", i % 199, i)));
            }
            assertEquals(2000, t.bloomChecks());
            assertTrue(t.bloomSkips() > 1900, "almost every absent key is answered by the filter alone: " + t.bloomSkips());
            assertEquals(t.bloomChecks(), t.bloomSkips() + t.blockReads(), "a block is read only after a positive Bloom answer");
            assertEquals(t.blockReads(), t.bloomFalsePositives());
        }
    }

    @Test
    void falsePositiveStillReturnsTheCorrectResultAndReadsExactlyOneBlock() throws Exception {
        try (SSTable t = SSTable.open(standard(), 1)) {
            int falsePositivesSeen = 0;
            for (int i = 0; i < 20_000 && falsePositivesSeen < 3; i++) {
                String absent = String.format("key%03d.%d", i % 199, i);
                long before = t.blockReads();
                assertNull(t.find(absent), absent);
                long delta = t.blockReads() - before;
                assertTrue(delta <= 1, "never more than one candidate block per table");
                falsePositivesSeen += (int) delta;
            }
            assertTrue(falsePositivesSeen >= 3, "20000 absent probes against a 1% filter must hit false positives");
        }
    }

    @Test
    void everyStoredKeyIsFoundWithExactlyOneBlockRead() throws Exception {
        try (SSTable t = SSTable.open(standard(), 1)) {
            for (InternalRecord r : standardRecords()) {
                long before = t.blockReads();
                InternalRecord found = t.find(r.key());
                assertNotNull(found, r.key());
                assertEquals(r.sequence(), found.sequence());
                assertEquals(1, t.blockReads() - before, "one candidate block per successful lookup: " + r.key());
            }
        }
    }

    @Test
    void sparseIndexLivesInMemoryWithOneEntryPerBlockAndBinarySearchPicksTheRightBlockAtEveryBoundary() throws Exception {
        Path f = standard();
        byte[] b = bytes(f);
        Footer footer = footerOf(b);
        List<IndexEntry> index = SSTableFormat.decodeIndex(
                Arrays.copyOfRange(b, (int) footer.indexOffset(), (int) (footer.indexOffset() + footer.indexLength())),
                footer.blockCount(), "t");
        try (SSTable t = SSTable.open(f, 1)) {
            assertEquals(index.size(), t.indexEntries());
            assertTrue(t.indexEntries() < 20, "far fewer index entries than the 200 keys");
            for (int i = 0; i < index.size(); i++) {
                String first = index.get(i).firstKey();
                assertNotNull(t.find(first), "first key of block " + i);
                if (i > 0) {
                    String lastOfPrevious = String.format("key%03d", Integer.parseInt(first.substring(3)) - 1);
                    assertNotNull(t.find(lastOfPrevious), "last key of block " + (i - 1));
                }
            }
        }
    }

    // ---------- SCAN iterator ----------

    @Test
    void rangeStartsNearTheLowerBoundAndReadsOnlyTheBlocksItNeeds() throws Exception {
        try (SSTable t = SSTable.open(standard(), 1)) {
            List<InternalRecord> r = drain(t.range("key150", "key160"));
            assertEquals(10, r.size());
            assertEquals("key150", r.get(0).key());
            assertEquals("key159", r.get(9).key());
            assertTrue(t.rangeBlockReads() <= 2, "positioned by the sparse index, not from block 0: " + t.rangeBlockReads());
            assertTrue(t.indexEntries() >= 6);
        }
    }

    @Test
    void rangeIsHalfOpenOrderedAndIncludesTombstonesForTheMerge() throws Exception {
        try (SSTable t = SSTable.open(standard(), 1)) {
            List<InternalRecord> r = drain(t.range("key005", "key010"));
            assertEquals(List.of("key005", "key006", "key007", "key008", "key009"), keysOf(r));
            assertEquals(InternalRecord.Kind.DELETE, r.get(4).kind());
            assertEquals(List.of("key010"), keysOf(drain(t.range("key010", "key010.1"))), "start inclusive, bounds need not exist");
        }
    }

    @Test
    void rangeOutsideTheTableIsEmptyAndReadsNothing() throws Exception {
        try (SSTable t = SSTable.open(standard(), 1)) {
            assertEquals(0, drain(t.range("a", "key000")).size(), "end == minKey is exclusive");
            assertEquals(0, drain(t.range("key199.1", "zzz")).size());
            assertEquals(0, drain(t.range("key100", "key100")).size());
            assertEquals(0, drain(t.range("key110", "key100")).size());
            assertEquals(0, t.rangeBlockReads());
        }
    }

    @Test
    void rangeWithStartBeforeMinKeyStartsAtTheFirstBlockAndAllReturnsEverythingInOrder() throws Exception {
        try (SSTable t = SSTable.open(standard(), 1)) {
            assertEquals("key000", drain(t.range("a", "key003")).get(0).key());
            List<InternalRecord> all = drain(t.all());
            assertEquals(200, all.size());
            for (int i = 1; i < all.size(); i++) {
                assertTrue(all.get(i - 1).key().compareTo(all.get(i).key()) < 0);
            }
        }
    }

    // ---------- oštećenje (I7) ----------

    @Test
    void aSingleFlippedByteAnywhereInASmallFileIsDetectedAtOpen() throws Exception {
        Path f = dir.resolve("small.sst");
        build(f, 1, put("alpha", 1, "A"), del("beta", 2), put("gamma", 3, "G"));
        byte[] good = bytes(f);
        for (int i = 0; i < good.length; i++) {
            byte[] c = good.clone();
            c[i] ^= 0x01;
            Path bad = dir.resolve("bad.sst");
            Files.write(bad, c);
            int at = i;
            assertThrows(SSTableCorruptionException.class, () -> SSTable.open(bad, 1).close(), "byte " + at + " of " + good.length);
        }
    }

    @Test
    void everyRegionOfALargerFileDetectsCorruptionAtOpen() throws Exception {
        Path f = standard();
        byte[] b = bytes(f);
        Footer footer = footerOf(b);
        long[] offsets = {3, 15, 24 + 5, footer.indexOffset() - 3, footer.indexOffset() + 9, footer.bloomOffset() + 30,
                footer.bloomOffset() + footer.bloomLength() - 1, b.length - 200, b.length - 1};
        for (long off : offsets) {
            Path bad = dir.resolve("bad-" + off + ".sst");
            Files.write(bad, b);
            flip(bad, off);
            assertThrows(SSTableCorruptionException.class, () -> SSTable.open(bad, 1).close(), "offset " + off);
        }
    }

    @Test
    void truncationAtAnyLengthIsDetected() throws Exception {
        byte[] b = bytes(standard());
        for (int len = 0; len < b.length; len += 97) {
            Path bad = dir.resolve("trunc.sst");
            Files.write(bad, Arrays.copyOf(b, len));
            int at = len;
            assertThrows(SSTableCorruptionException.class, () -> SSTable.open(bad, 1).close(), "length " + at);
        }
        Path almost = dir.resolve("almost.sst");
        Files.write(almost, Arrays.copyOf(b, b.length - 1));
        assertThrows(SSTableCorruptionException.class, () -> SSTable.open(almost, 1).close());
    }

    @Test
    void tableIdInTheFileMustMatchTheExpectedId() throws Exception {
        Path f = standard();
        assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 2));
    }

    @Test
    void unsupportedFormatVersionIsRejectedEvenWithValidChecksums() throws Exception {
        Path f = standard();
        byte[] b = bytes(f);
        b[9] = 2;
        CRC32C c = new CRC32C();
        c.update(b, 0, 20);
        ByteBuffer.wrap(b).putInt(20, (int) c.getValue());
        Files.write(f, b);
        SSTableCorruptionException e = assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1));
        assertTrue(e.getMessage().contains("version"), e.getMessage());
    }

    @Test
    void footerClaimingOffsetsOutsideTheFileIsRejectedBeforeAnyAllocationEvenWithAValidChecksum() throws Exception {
        for (long huge : new long[] {Long.MAX_VALUE / 2, Integer.MAX_VALUE, 1L << 40}) {
            Path f = dir.resolve("huge" + huge + ".sst");
            Files.write(f, pristine());
            Footer ok = footerOf(bytes(f));
            rewriteFooter(f, withLengths(ok, ok.dataLength(), ok.indexOffset(), huge, ok.bloomOffset(), ok.bloomLength()));
            assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1), "index length " + huge);
            Files.write(f, pristine());
            rewriteFooter(f, withLengths(ok, ok.dataLength(), ok.indexOffset(), ok.indexLength(), ok.bloomOffset(), huge));
            assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1), "bloom length " + huge);
        }
    }

    @Test
    void regionsThatOverlapOrLeaveGapsAreRejected() throws Exception {
        Footer ok = footerOf(pristine());
        Path f = dir.resolve("gap.sst");
        Files.write(f, pristine());
        rewriteFooter(f, withLengths(ok, ok.dataLength() - 1, ok.indexOffset(), ok.indexLength(), ok.bloomOffset(), ok.bloomLength()));
        assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1), "data region shorter than index offset");
        Files.write(f, pristine());
        rewriteFooter(f, withLengths(ok, ok.dataLength(), ok.indexOffset() - 1, ok.indexLength(), ok.bloomOffset(), ok.bloomLength()));
        assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1), "index overlaps data");
        Files.write(f, pristine());
        rewriteFooter(f, withLengths(ok, ok.dataLength(), ok.indexOffset(), ok.indexLength(), ok.bloomOffset() + 1, ok.bloomLength()));
        assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1), "gap before the Bloom region");
    }

    @Test
    void footerStatisticsThatContradictTheDataAreRejected() throws Exception {
        Footer ok = footerOf(pristine());
        Footer[] lies = {
                withStats(ok, ok.entryCount() + 1, ok.minSequence(), ok.maxSequence(), ok.minKey(), ok.maxKey()),
                withStats(ok, ok.entryCount(), ok.minSequence() + 1, ok.maxSequence(), ok.minKey(), ok.maxKey()),
                withStats(ok, ok.entryCount(), ok.minSequence(), ok.maxSequence() + 1, ok.minKey(), ok.maxKey()),
                withStats(ok, ok.entryCount(), ok.minSequence(), ok.maxSequence(), "key001", ok.maxKey()),
                withStats(ok, ok.entryCount(), ok.minSequence(), ok.maxSequence(), ok.minKey(), "key198"),
        };
        for (int i = 0; i < lies.length; i++) {
            Path f = dir.resolve("lie" + i + ".sst");
            Files.write(f, pristine());
            rewriteFooter(f, lies[i]);
            int at = i;
            assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1), "lie " + at);
        }
    }

    @Test
    void indexThatPointsAtTheWrongBlockIsRejectedEvenWithAValidIndexChecksum() throws Exception {
        Path f = standard();
        byte[] b = bytes(f);
        Footer footer = footerOf(b);
        int at = (int) footer.indexOffset();
        // zameni offset prvog bloka (bajtovi at+6..at+13) za 1 i ponovo izračunaj CRC indeksa
        b[at + 13] ^= 0x01;
        CRC32C c = new CRC32C();
        c.update(b, at, (int) footer.indexLength() - 4);
        ByteBuffer.wrap(b).putInt(at + (int) footer.indexLength() - 4, (int) c.getValue());
        Files.write(f, b);
        assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1));
    }

    @Test
    void aBloomFilterWithAFalseNegativeIsDetectedAtOpen() throws Exception {
        Path f = standard();
        byte[] b = bytes(f);
        Footer footer = footerOf(b);
        byte[] empty = BloomFilter.create(200).encode(200); // isti m i n, ali bez ijednog postavljenog bita
        assertEquals(footer.bloomLength(), empty.length);
        System.arraycopy(empty, 0, b, (int) footer.bloomOffset(), empty.length);
        Files.write(f, b);
        SSTableCorruptionException e = assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1));
        assertTrue(e.getMessage().contains("false negative"), e.getMessage());
    }

    @Test
    void blockDamagedAfterOpenIsAnExplicitStorageErrorNeverNotFound() throws Exception {
        Path f = standard();
        try (SSTable t = SSTable.open(f, 1)) {
            assertNotNull(t.find("key050"));
            flip(f, 24 + 30 + 2000); // negde u prvim blokovima podataka
            boolean sawError = false;
            for (int i = 0; i < 200 && !sawError; i++) {
                try {
                    t.find(String.format("key%03d", i));
                } catch (SSTableCorruptionException e) {
                    sawError = true;
                    assertTrue(e.getMessage().contains("checksum"), e.getMessage());
                }
            }
            assertTrue(sawError, "the damaged block must surface as an error");
            assertThrows(SSTableCorruptionException.class, () -> drain(t.all()));
        }
    }

    @Test
    void openValidatesEveryBlockNotOnlyTheOnesALookupWouldTouch() throws Exception {
        Path f = standard();
        Footer footer = footerOf(bytes(f));
        flip(f, footer.indexOffset() - 5); // poslednji bajtovi poslednjeg bloka (CRC bloka)
        assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1));
        assertFalse(Files.size(f) == 0);
    }

    @Test
    void openingAFileThatIsTooShortOrNotAnSstableFailsExplicitly() throws Exception {
        Path f = dir.resolve("junk.sst");
        Files.writeString(f, "not an sstable");
        assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1));
        Files.write(f, new byte[0]);
        assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1));
        Files.write(f, new byte[4096]);
        assertThrows(SSTableCorruptionException.class, () -> SSTable.open(f, 1));
    }
}
