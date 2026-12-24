package dlsm.engine;

import static dlsm.engine.InspectorTestSupport.inspect;
import static dlsm.engine.InspectorTestSupport.list;
import static dlsm.engine.InspectorTestSupport.obj;
import static dlsm.engine.SSTableTestSupport.del;
import static dlsm.engine.SSTableTestSupport.put;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.InspectorTestSupport.Run;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code inspect sstable}: oblasti, kontrolne sume, indeks, zapisi, tombstone naspram prazne vrednosti, oštećenje (CP1 §25, I7, I8). */
class InspectorSSTableTest {

    @TempDir
    Path root;

    private Path vol() {
        return root.resolve("vol");
    }

    private DataLayout layout() throws Exception {
        return SSTableTestSupport.layout(vol());
    }

    private Path installStandard(DataLayout l, long id) throws Exception {
        List<InternalRecord> records = SSTableTestSupport.standardRecords();
        SSTableTestSupport.install(l, id, records.toArray(new InternalRecord[0]));
        return l.sstFile(id);
    }

    @Test
    void validTableReportsHeaderFooterRegionsBloomIndexAndChecksums() throws Exception {
        DataLayout l = layout();
        Path file = installStandard(l, 3);
        Run run = inspect(vol(), "sstable", "3");
        assertEquals(0, run.code(), run.out());
        Map<String, Object> d = run.json();
        assertEquals("VALID", d.get("status"));
        assertEquals("sst-00000000000000000003.sst", d.get("file"));
        assertEquals(3L, d.get("tableId"));
        assertEquals(Files.size(file), d.get("sizeBytes"));
        assertEquals("LSMSST01", d.get("format"));
        assertEquals(1L, d.get("formatVersion"));
        Map<String, Object> header = obj(d.get("header"));
        assertEquals("OK", header.get("checksum"));
        Map<String, Object> footer = obj(d.get("footer"));
        assertEquals("LSMSFT01", footer.get("magic"));
        assertEquals("OK", footer.get("checksum"));
        assertEquals(200L, footer.get("entryCount"));
        assertEquals("key000", footer.get("minKey"));
        assertEquals("key199", footer.get("maxKey"));
        assertEquals(1L, footer.get("minSequence"));
        assertEquals(200L, footer.get("maxSequence"));

        Map<String, Object> regions = obj(d.get("regions"));
        long dataOffset = (Long) obj(regions.get("data")).get("offset");
        long dataLength = (Long) obj(regions.get("data")).get("length");
        long indexOffset = (Long) obj(regions.get("index")).get("offset");
        long indexLength = (Long) obj(regions.get("index")).get("length");
        long bloomOffset = (Long) obj(regions.get("bloom")).get("offset");
        long bloomLength = (Long) obj(regions.get("bloom")).get("length");
        assertEquals(24L, dataOffset);
        assertEquals(dataOffset + dataLength, indexOffset);
        assertEquals(indexOffset + indexLength, bloomOffset);
        assertEquals(Files.size(file) - SSTableFormat.FOOTER_LENGTH, bloomOffset + bloomLength);

        Map<String, Object> bloom = obj(d.get("bloom"));
        assertEquals("SHA256_DOUBLE", bloom.get("algorithm"));
        assertEquals(7L, bloom.get("probes"));
        assertEquals(200L, bloom.get("entryCount"));
        assertTrue((Long) bloom.get("bitCount") > 0);
        assertEquals(bloomLength, bloom.get("regionLength"));

        Map<String, Object> checksums = obj(d.get("checksums"));
        assertEquals("OK", checksums.get("header"));
        assertEquals("OK", checksums.get("footer"));
        assertEquals("OK", checksums.get("index"));
        assertEquals("OK", checksums.get("bloom"));
        assertEquals("OK", obj(checksums.get("blocks")).get("status"));

        Map<String, Object> entries = obj(d.get("entries"));
        assertEquals(200L, entries.get("total"));
        assertEquals(20L, entries.get("tombstones"));
        assertEquals(180L, entries.get("puts"));
        assertNull(d.get("problem"));
        assertNull(d.get("records"), "records only with --records");
    }

    @Test
    void indexEntriesAreOrderedByKeyAndPointToContiguousBlocks() throws Exception {
        DataLayout l = layout();
        installStandard(l, 1);
        Map<String, Object> d = inspect(vol(), "sstable", "1").json();
        List<Object> index = list(d.get("index"));
        assertTrue(index.size() >= 4, "several blocks");
        assertEquals((long) index.size(), obj(d.get("footer")).get("blockCount"));
        String previousKey = null;
        long expectedOffset = 24;
        for (Object o : index) {
            Map<String, Object> e = obj(o);
            String key = (String) e.get("firstKey");
            if (previousKey != null) {
                assertTrue(key.compareTo(previousKey) > 0, "index entries ordered by key");
            }
            assertEquals(expectedOffset, e.get("offset"));
            expectedOffset += (Long) e.get("length");
            previousKey = key;
        }
        assertEquals(obj(obj(d.get("regions")).get("index")).get("offset"), expectedOffset);
    }

    @Test
    void recordsAreListedByPhysicalPositionWithSequenceKindAndValueLength() throws Exception {
        DataLayout l = layout();
        installStandard(l, 1);
        Map<String, Object> d = inspect(vol(), "sstable", "1", "--records").json();
        List<Object> records = list(d.get("records"));
        assertEquals(200, records.size());
        long previousOffset = -1;
        String previousKey = null;
        for (int i = 0; i < records.size(); i++) {
            Map<String, Object> r = obj(records.get(i));
            long offset = (Long) r.get("offset");
            assertTrue(offset > previousOffset, "physical order");
            previousOffset = offset;
            String key = (String) r.get("key");
            assertEquals(String.format("key%03d", i), key);
            if (previousKey != null) {
                assertTrue(key.compareTo(previousKey) > 0);
            }
            previousKey = key;
            assertEquals((long) (i + 1), r.get("sequence"));
            boolean tombstone = i % 10 == 9;
            assertEquals(tombstone ? "DELETE" : "PUT", r.get("kind"));
            assertEquals(tombstone ? 0L : 100L, r.get("valueLength"));
            assertEquals(tombstone, r.get("tombstone"));
        }
        // zapisi su stvarno na prijavljenom mestu: ključ se nalazi na offset + 15 (ENTRY_FIXED)
        byte[] bytes = Files.readAllBytes(l.sstFile(1));
        Map<String, Object> r5 = obj(records.get(5));
        int at = (int) (long) (Long) r5.get("offset");
        assertEquals("key005", new String(bytes, at + SSTableFormat.ENTRY_FIXED, 6, java.nio.charset.StandardCharsets.US_ASCII));
    }

    @Test
    void aTombstoneIsClearlyDifferentFromAnEmptyValue() throws Exception {
        DataLayout l = layout();
        SSTableTestSupport.install(l, 1, put("empty", 1, ""), del("gone", 2), put("zfull", 3, "x"));
        Map<String, Object> d = inspect(vol(), "sstable", "1", "--records").json();
        List<Object> records = list(d.get("records"));
        Map<String, Object> empty = obj(records.get(0));
        Map<String, Object> gone = obj(records.get(1));
        assertEquals("empty", empty.get("key"));
        assertEquals("PUT", empty.get("kind"));
        assertEquals(0L, empty.get("valueLength"));
        assertEquals(false, empty.get("tombstone"));
        assertEquals("gone", gone.get("key"));
        assertEquals("DELETE", gone.get("kind"));
        assertEquals(0L, gone.get("valueLength"));
        assertEquals(true, gone.get("tombstone"));
        assertEquals(1L, obj(d.get("entries")).get("tombstones"));
    }

    @Test
    void byIdAndByPathGiveTheSameDocumentAndAnOrphanTableCanBeInspected() throws Exception {
        DataLayout l = layout();
        installStandard(l, 7); // nema manifesta: orphan
        Run byId = inspect(vol(), "sstable", "7");
        Run byPath = inspect("sstable", l.sstFile(7).toString());
        assertEquals(0, byId.code());
        assertEquals(0, byPath.code());
        assertEquals(byId.out(), byPath.out());
        assertEquals("VALID", byId.json().get("status"));
    }

    @Test
    void aTableWithANonCanonicalNameIsValidatedAgainstItsOwnHeaderId() throws Exception {
        DataLayout l = layout();
        installStandard(l, 4);
        Path copy = vol().resolve("copy-of-table.bin");
        Files.copy(l.sstFile(4), copy);
        Run run = inspect("sstable", copy.toString());
        assertEquals(0, run.code(), run.out());
        assertEquals(4L, run.json().get("tableId"));
    }

    // ---------- oštećenje ----------

    @Test
    void aDamagedBlockIsReportedWithItsExactOffsetAndTheChecksumReasonAndIsNeverSkipped() throws Exception {
        DataLayout l = layout();
        Path file = installStandard(l, 1);
        List<Object> index = list(inspect(vol(), "sstable", "1").json().get("index"));
        Map<String, Object> third = obj(index.get(2));
        long blockOffset = (Long) third.get("offset");
        SSTableTestSupport.flip(file, blockOffset + 20);
        byte[] before = Files.readAllBytes(file);

        Run run = inspect(vol(), "sstable", "1", "--records");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> d = run.json();
        assertEquals("CORRUPT", d.get("status"));
        Map<String, Object> p = obj(d.get("problem"));
        assertEquals(blockOffset, p.get("offset"));
        assertEquals("CHECKSUM", p.get("category"));
        assertEquals("block@" + blockOffset, p.get("stage"));
        assertTrue(((String) p.get("reason")).contains("checksum"), (String) p.get("reason"));
        Map<String, Object> blocks = obj(obj(d.get("checksums")).get("blocks"));
        assertEquals("MISMATCH", blocks.get("status"));
        assertEquals(2L, blocks.get("verified"));
        assertEquals("OK", obj(d.get("checksums")).get("footer"));
        assertNull(d.get("entries"));
        assertTrue(list(d.get("records")).size() > 0, "records before the damaged block are still shown");
        assertTrue(Arrays_equals(before, Files.readAllBytes(file)));
        // isti verdikt kao engine: čitač otkazuje na istoj tabeli
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(SSTableCorruptionException.class,
                () -> SSTable.open(file, 1)).getMessage().contains("checksum"));
    }

    private static boolean Arrays_equals(byte[] a, byte[] b) {
        return java.util.Arrays.equals(a, b);
    }

    @Test
    void headerAndFooterDamageAreReportedWithTheirOwnOffsetsAndStages() throws Exception {
        DataLayout l = layout();
        Path file = installStandard(l, 1);
        long size = Files.size(file);

        SSTableTestSupport.flip(file, 21); // CRC zaglavlja
        Map<String, Object> d = inspect(vol(), "sstable", "1").json();
        Map<String, Object> p = obj(d.get("problem"));
        assertEquals("header", p.get("stage"));
        assertEquals(0L, p.get("offset"));
        assertEquals("CHECKSUM", p.get("category"));
        assertEquals("MISMATCH", obj(d.get("checksums")).get("header"));
        assertEquals("NOT_CHECKED", obj(d.get("checksums")).get("footer"));
        SSTableTestSupport.flip(file, 21);

        SSTableTestSupport.flip(file, size - 5); // footer
        d = inspect(vol(), "sstable", "1").json();
        p = obj(d.get("problem"));
        assertEquals("footer", p.get("stage"));
        assertEquals(size - SSTableFormat.FOOTER_LENGTH, p.get("offset"));
        assertEquals("MISMATCH", obj(d.get("checksums")).get("footer"));
        assertEquals("OK", obj(d.get("checksums")).get("header"));
        assertNull(d.get("footer"));
    }

    @Test
    void anUnsupportedVersionHasItsOwnExitCode() throws Exception {
        DataLayout l = layout();
        Path file = installStandard(l, 1);
        byte[] bytes = Files.readAllBytes(file);
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        b.putShort(8, (short) 2);
        b.putInt(20, SSTableFormat.crc(bytes, 0, 20));
        Files.write(file, bytes);
        Run run = inspect(vol(), "sstable", "1");
        assertEquals(InspectSupport.EXIT_UNSUPPORTED_VERSION, run.code());
        assertEquals("UNSUPPORTED_VERSION", run.json().get("status"));
        assertEquals("UNSUPPORTED_VERSION", obj(run.json().get("problem")).get("kind"));
        assertEquals(2L, run.json().get("formatVersion"));
    }

    @Test
    void aTruncatedTableIsCorruptAndNotRepaired() throws Exception {
        DataLayout l = layout();
        Path file = installStandard(l, 1);
        byte[] bytes = Files.readAllBytes(file);
        Files.write(file, java.util.Arrays.copyOf(bytes, bytes.length - 100));
        Run run = inspect(vol(), "sstable", "1");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        assertEquals(bytes.length - 100L, Files.size(file));
    }

    // ---------- veliki ----------

    @Test
    void aTableWithTwentyThousandKeysAndOverTwoHundredBlocksSupportsTheTailRangeQuestion() throws Exception {
        DataLayout l = layout();
        List<InternalRecord> records = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            String key = String.format("k%05d", i);
            records.add(i % 7 == 6 ? del(key, i + 1) : put(key, i + 1, "value-" + String.format("%017d", i)));
        }
        SSTableTestSupport.build(l.sstFile(1), 1, records);

        long t0 = System.nanoTime();
        Run run = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> inspect(vol(), "sstable", "1", "--records"));
        long millis = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(0, run.code());
        Map<String, Object> d = run.json();
        List<Object> index = list(d.get("index"));
        assertTrue(index.size() >= 200, "blocks: " + index.size());
        List<Object> recs = list(d.get("records"));
        assertEquals(20_000, recs.size());
        assertEquals(20_000L, obj(d.get("entries")).get("total"));

        // Početni ključ u poslednjih 10% tabele; kandidat blok = poslednji indeks sa firstKey <= start
        String start = "k18400";
        assertTrue(18_400 >= 20_000 * 0.9);
        assertEquals("PUT", obj(recs.get(18_400)).get("kind"), "the start key is live");
        long candidate = -1;
        int candidateIndex = -1;
        for (int i = 0; i < index.size(); i++) {
            Map<String, Object> e = obj(index.get(i));
            if (((String) e.get("firstKey")).compareTo(start) <= 0) {
                candidate = (Long) e.get("offset");
                candidateIndex = i;
            }
        }
        assertTrue(candidateIndex > index.size() * 0.85, "candidate lies in the last 10% of the table");
        // Sledećih 20 živih ključeva i blokovi koji ih obuhvataju
        Set<Long> blocks = new HashSet<>();
        int live = 0;
        String lastLive = null;
        for (Object o : recs) {
            Map<String, Object> r = obj(o);
            if (((String) r.get("key")).compareTo(start) < 0) {
                continue;
            }
            blocks.add((Long) r.get("blockOffset"));
            if ("PUT".equals(r.get("kind"))) {
                live++;
                lastLive = (String) r.get("key");
                if (live == 20) {
                    break;
                }
            }
        }
        assertEquals(20, live);
        assertTrue(blocks.contains(candidate), "the candidate block is the first block of the scan");
        assertTrue(blocks.size() >= 1 && blocks.size() <= 2, "20 live keys (~23 records) span 1 or 2 blocks: " + blocks.size());

        // Provera protiv engine čitača: isti skup blokova pročitan skeniranjem
        try (SSTable table = SSTable.open(l.sstFile(1), 1)) {
            java.util.Iterator<InternalRecord> it = table.range(start, "k99999");
            int seenLive = 0;
            while (it.hasNext() && seenLive < 20) {
                if (it.next().kind() == InternalRecord.Kind.PUT) {
                    seenLive++;
                }
            }
            long reads = table.rangeBlockReads();
            assertTrue(reads >= blocks.size() && reads <= blocks.size() + 1, "engine read " + reads + " blocks, inspector derived " + blocks.size());
        }
        assertNotNull(lastLive);
        assertTrue(millis < 20_000, "inspection took " + millis + " ms");
        System.out.println("[InspectorSSTableTest] 20000 keys, " + index.size() + " blocks inspected in " + millis + " ms; candidate block @"
                + candidate + " (index #" + candidateIndex + " of " + index.size() + "), 20 live keys end at " + lastLive
                + " in " + blocks.size() + " block(s)");
    }
}
