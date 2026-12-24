package dlsm.engine;

import static dlsm.engine.InspectorTestSupport.concat;
import static dlsm.engine.InspectorTestSupport.inspect;
import static dlsm.engine.InspectorTestSupport.list;
import static dlsm.engine.InspectorTestSupport.obj;
import static dlsm.engine.InspectorTestSupport.prefix;
import static dlsm.engine.InspectorTestSupport.snapshot;
import static dlsm.engine.InspectorTestSupport.walHeaderWithVersion;
import static dlsm.engine.InspectorTestSupport.writeSegment;
import static dlsm.engine.TestWal.del;
import static dlsm.engine.TestWal.put;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.InspectorTestSupport.Run;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code inspect wal}: klasifikacija, tačni offset-i, numerički redosled i slaganje sa oporavkom (CP1 §25, I7). */
class InspectorWalTest {

    @TempDir
    Path root;

    /** Volumen koji se pregleda; kopije za oporavak idu u {@code root/copies}, van njega. */
    private Path vol() {
        return root.resolve("vol");
    }

    private DataLayout layout() throws IOException {
        return SSTableTestSupport.layout(vol());
    }

    private static byte[] three(long id) {
        return TestWal.segment(id, put("a", 1, "v1"), put("b", 2, "v2"), del("a", 3));
    }

    private Map<String, Object> segment(Run run, int index) {
        return obj(list(run.json().get("segments")).get(index));
    }

    // ---------- VALID ----------

    @Test
    void validSegmentIsReportedWithHeaderCountsAndFramesAtTheirPhysicalPosition() throws Exception {
        writeSegment(layout(), 1, three(1));
        Run run = inspect(vol(), "wal", "--frames");
        assertEquals(0, run.code());
        Map<String, Object> doc = run.json();
        assertEquals("VALID", doc.get("status"));
        Map<String, Object> s = segment(run, 0);
        assertEquals("wal-00000000000000000001.log", s.get("file"));
        assertEquals(1L, s.get("id"));
        assertEquals("VALID", s.get("classification"));
        assertEquals(3L, s.get("recordCount"));
        assertEquals(1L, s.get("minSequence"));
        assertEquals(3L, s.get("maxSequence"));
        Map<String, Object> header = obj(s.get("header"));
        assertEquals("LSMWAL01", header.get("magic"));
        assertEquals(1L, header.get("version"));
        assertEquals(1L, header.get("segmentId"));
        assertEquals("OK", header.get("checksum"));
        assertNull(s.get("tornTail"));
        assertNull(s.get("corruption"));

        List<Object> frames = list(s.get("frames"));
        assertEquals(3, frames.size());
        long expectedOffset = WalFormat.HEADER_LENGTH;
        String[] kinds = {"PUT", "PUT", "DELETE"};
        String[] keys = {"a", "b", "a"};
        long[] valueLengths = {2, 2, 0};
        for (int i = 0; i < 3; i++) {
            Map<String, Object> f = obj(frames.get(i));
            assertEquals(expectedOffset, f.get("offset"), "frames are listed by physical position");
            assertEquals((long) (i + 1), f.get("sequence"));
            assertEquals(kinds[i], f.get("kind"));
            assertEquals(keys[i], f.get("key"));
            assertEquals(1L, f.get("keyLength"));
            assertEquals(valueLengths[i], f.get("valueLength"));
            assertEquals("OK", f.get("checksum"));
            expectedOffset += (Long) f.get("totalLength");
        }
        assertEquals(expectedOffset, s.get("sizeBytes"));
        assertEquals(expectedOffset, s.get("validLength"));
    }

    @Test
    void userValuesAreNeverPrinted() throws Exception {
        writeSegment(layout(), 1, TestWal.segment(1, put("visible-key", 1, "SECRET-VALUE-XYZ")));
        Run run = inspect(vol(), "wal", "--frames");
        assertTrue(run.out().contains("visible-key"));
        assertFalse(run.out().contains("SECRET-VALUE-XYZ"));
    }

    @Test
    void framesAreOnlyListedWhenRequested() throws Exception {
        writeSegment(layout(), 1, three(1));
        assertNull(segment(inspect(vol(), "wal"), 0).get("frames"));
    }

    @Test
    void segmentsAreOrderedNumericallyNotLexicographically() throws Exception {
        DataLayout l = layout();
        writeSegment(l, 10, TestWal.segment(10, put("c", 5, "x")));
        writeSegment(l, 2, TestWal.segment(2, put("b", 4, "x")));
        writeSegment(l, 1, three(1));
        Run run = inspect(vol(), "wal");
        assertEquals(0, run.code());
        List<Object> segments = list(run.json().get("segments"));
        assertEquals(List.of(1L, 2L, 10L), segments.stream().map(s -> obj(s).get("id")).toList());
        assertEquals("wal-00000000000000000010.log", obj(segments.get(2)).get("file"));
    }

    @Test
    void anEmptySegmentIsValidWithNoRecords() throws Exception {
        writeSegment(layout(), 1, WalFormat.encodeHeader(1));
        Run run = inspect(vol(), "wal", "--frames");
        assertEquals(0, run.code());
        Map<String, Object> s = segment(run, 0);
        assertEquals("VALID", s.get("classification"));
        assertEquals(0L, s.get("recordCount"));
        assertNull(s.get("minSequence"));
        assertNull(s.get("maxSequence"));
        assertEquals(List.of(), list(s.get("frames")));
    }

    @Test
    void aVolumeWithoutSegmentsIsValid() throws Exception {
        layout();
        Run run = inspect(vol(), "wal");
        assertEquals(0, run.code());
        assertEquals("VALID", run.json().get("status"));
        assertEquals(0L, run.json().get("segmentCount"));
    }

    // ---------- TORN_TAIL ----------

    /** Preseci iz specifikacije: unutar zaštićenog zaglavlja dužine, neposredno iza njega, jedan bajt pre kraja okvira. */
    @Test
    void tornTailIsReportedWithExactOffsetsForEveryRequiredCutAndNothingIsTruncated() throws Exception {
        byte[] fourth = TestWal.frame(put("torn", 4, "T"));
        int total = fourth.length;
        int[] cuts = {1, 4, 7, 8, 20, total - 1};
        for (int cut : cuts) {
            Path volume = root.resolve("cut" + cut);
            DataLayout l = SSTableTestSupport.layout(volume);
            byte[] valid = three(1);
            byte[] bytes = concat(valid, prefix(fourth, cut));
            writeSegment(l, 1, bytes);
            Map<String, String> before = snapshot(volume);

            Run run = inspect(volume, "wal");
            assertEquals(0, run.code(), "TORN_TAIL is a successful inspection (cut " + cut + ")");
            Map<String, Object> doc = run.json();
            assertEquals("TORN_TAIL", doc.get("status"));
            Map<String, Object> s = segment(run, 0);
            assertEquals("TORN_TAIL", s.get("classification"));
            Map<String, Object> torn = obj(s.get("tornTail"));
            assertEquals((long) valid.length, torn.get("frameStartOffset"), "start of the incomplete frame, cut " + cut);
            assertEquals((long) bytes.length, torn.get("eofOffset"), "EOF, cut " + cut);
            assertEquals((long) cut, torn.get("incompleteBytes"));
            assertEquals(cut < 8 ? "INSIDE_LENGTH_HEADER" : "INSIDE_FRAME_BODY", torn.get("cut"));
            assertEquals(cut < 8 ? null : (Object) (long) total, torn.get("declaredFrameLength"));
            assertEquals(3L, s.get("recordCount"), "only complete frames are counted");
            assertNull(s.get("corruption"));
            Map<String, Object> recovery = obj(doc.get("recovery"));
            assertEquals("STARTS", recovery.get("outcome"));
            assertEquals((long) valid.length, obj(recovery.get("truncatesTail")).get("atOffset"));
            assertEquals(before, snapshot(volume), "the inspector does not truncate the WAL (cut " + cut + ")");
            assertEquals((long) bytes.length, Files.size(l.walFile(1)));
        }
    }

    @Test
    void aTornTailFollowedOnlyByAnEmptySegmentIsStillATornTail() throws Exception {
        DataLayout l = layout();
        byte[] fourth = TestWal.frame(put("torn", 4, "T"));
        writeSegment(l, 1, concat(three(1), prefix(fourth, 12)));
        writeSegment(l, 2, WalFormat.encodeHeader(2));
        Run run = inspect(vol(), "wal");
        assertEquals(0, run.code());
        assertEquals("TORN_TAIL", segment(run, 0).get("classification"));
        assertEquals("VALID", segment(run, 1).get("classification"));
        agreesWithRecovery(vol());
    }

    // ---------- CORRUPT ----------

    @Test
    void aFlippedByteInTheMiddleIsCorruptAtTheExactFrameWithTheChecksumReason() throws Exception {
        DataLayout l = layout();
        byte[] bytes = three(1);
        long secondFrame = WalFormat.HEADER_LENGTH + TestWal.frame(put("a", 1, "v1")).length;
        long valueByte = secondFrame + 26 + 1; // prvi bajt vrednosti drugog okvira
        bytes[(int) valueByte] ^= 0x5A;
        writeSegment(l, 1, bytes);
        Map<String, String> before = snapshot(vol());

        Run run = inspect(vol(), "wal", "--frames");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> doc = run.json();
        assertEquals("CORRUPT", doc.get("status"));
        Map<String, Object> s = segment(run, 0);
        assertEquals("CORRUPT", s.get("classification"));
        Map<String, Object> c = obj(s.get("corruption"));
        assertEquals(secondFrame, c.get("offset"));
        assertEquals("CHECKSUM", c.get("category"));
        assertEquals("CORRUPTION", c.get("kind"));
        assertTrue(((String) c.get("reason")).contains("checksum"), (String) c.get("reason"));
        assertEquals("wal-00000000000000000001.log", c.get("file"));
        List<Object> frames = list(s.get("frames"));
        assertEquals(2, frames.size(), "one valid frame, then the damaged one; nothing after is scanned");
        Map<String, Object> damaged = obj(frames.get(1));
        assertEquals(secondFrame, damaged.get("offset"));
        assertEquals("MISMATCH", damaged.get("checksum"));
        assertEquals(Boolean.TRUE, damaged.get("damaged"));
        assertEquals(before, snapshot(vol()), "a damaged WAL is not repaired or shortened");
        agreesWithRecovery(vol());
    }

    @Test
    void aDamagedSegmentHeaderIsCorruptAtOffsetZeroAndTheChecksumReasonIsExact() throws Exception {
        DataLayout l = layout();
        byte[] bytes = three(1);
        bytes[0] ^= 0x5A; // magic
        writeSegment(l, 1, bytes);
        Run run = inspect(vol(), "wal");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> c = obj(segment(run, 0).get("corruption"));
        assertEquals(0L, c.get("offset"));
        assertEquals("FORMAT", c.get("category"));
        assertEquals("bad WAL magic", c.get("reason"));
        agreesWithRecovery(vol());

        bytes = three(1);
        bytes[21] ^= 0x5A; // CRC zaglavlja
        Files.write(l.walFile(1), bytes);
        run = inspect(vol(), "wal");
        c = obj(segment(run, 0).get("corruption"));
        assertEquals(0L, c.get("offset"));
        assertEquals("CHECKSUM", c.get("category"));
        assertEquals("MISMATCH", obj(segment(run, 0).get("header")).get("checksum"));
        agreesWithRecovery(vol());
    }

    @Test
    void anUnsupportedVersionHasItsOwnExitCodeAndIsNotRepaired() throws Exception {
        DataLayout l = layout();
        writeSegment(l, 1, concat(walHeaderWithVersion(1, 2), TestWal.frame(put("a", 1, "v"))));
        Run run = inspect(vol(), "wal");
        assertEquals(InspectSupport.EXIT_UNSUPPORTED_VERSION, run.code());
        assertEquals("UNSUPPORTED_VERSION", run.json().get("status"));
        Map<String, Object> c = obj(segment(run, 0).get("corruption"));
        assertEquals("UNSUPPORTED_VERSION", c.get("kind"));
        assertEquals(0L, c.get("offset"));
        assertEquals(2L, obj(segment(run, 0).get("header")).get("version"));
        assertEquals("OK", obj(segment(run, 0).get("header")).get("checksum"));
        agreesWithRecovery(vol());
    }

    @Test
    void aSegmentShorterThanItsHeaderIsCorruptNotATornTail() throws Exception {
        writeSegment(layout(), 1, prefix(WalFormat.encodeHeader(1), 10));
        Run run = inspect(vol(), "wal");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> s = segment(run, 0);
        assertNull(s.get("header"));
        assertEquals("FRAMING", obj(s.get("corruption")).get("category"));
        agreesWithRecovery(vol());
    }

    @Test
    void anIncompleteFrameInsideTheLogIsCorruptAtTheFrameStartLikeRecovery() throws Exception {
        DataLayout l = layout();
        byte[] fourth = TestWal.frame(put("torn", 4, "T"));
        byte[] first = concat(three(1), prefix(fourth, 12));
        writeSegment(l, 1, first);
        writeSegment(l, 2, TestWal.segment(2, put("later", 5, "x")));
        Run run = inspect(vol(), "wal");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> s = segment(run, 0);
        assertEquals("CORRUPT", s.get("classification"));
        assertEquals((long) three(1).length, obj(s.get("corruption")).get("offset"));
        assertEquals("FRAMING", obj(s.get("corruption")).get("category"));
        assertEquals("VALID", segment(run, 1).get("classification"));
        agreesWithRecovery(vol());
    }

    @Test
    void sequencesThatDoNotGrowAcrossSegmentsAreOrderingCorruption() throws Exception {
        DataLayout l = layout();
        writeSegment(l, 1, three(1));
        writeSegment(l, 2, TestWal.segment(2, put("x", 3, "x")));
        Run run = inspect(vol(), "wal");
        assertEquals(InspectSupport.EXIT_CORRUPT, run.code());
        Map<String, Object> c = obj(segment(run, 1).get("corruption"));
        assertEquals("ORDERING", c.get("category"));
        assertEquals((long) WalFormat.HEADER_LENGTH, c.get("offset"));
        agreesWithRecovery(vol());
    }

    // ---------- slaganje sa oporavkom ----------

    @Test
    void theClassificationMatchesWhatRecoveryDoesForEveryGeneratedDamage() throws Exception {
        byte[] fourth = TestWal.frame(put("torn", 4, "T"));
        List<Consumer<DataLayout>> cases = new ArrayList<>();
        for (int cut : new int[] {1, 7, 8, 9, fourth.length - 1}) {
            cases.add(l -> write(l, 1, concat(three(1), prefix(fourth, cut))));
        }
        for (int at : new int[] {0, 8, 12, 21, 24, 30, 40, 50}) {
            cases.add(l -> write(l, 1, flip(three(1), at)));
        }
        cases.add(l -> {
            write(l, 1, concat(three(1), prefix(fourth, 9)));
            write(l, 2, TestWal.segment(2, put("z", 9, "x")));
        });
        cases.add(l -> {
            write(l, 1, three(1));
            write(l, 2, concat(TestWal.segment(2, put("z", 9, "x")), prefix(fourth, 5)));
            write(l, 3, WalFormat.encodeHeader(3));
        });
        cases.add(l -> {
            write(l, 1, three(1));
            write(l, 2, flip(TestWal.segment(2, put("z", 9, "x")), 35));
            write(l, 3, concat(TestWal.segment(3, put("q", 10, "x")), prefix(fourth, 5)));
        });
        cases.add(l -> write(l, 1, concat(walHeaderWithVersion(1, 7))));
        cases.add(l -> write(l, 1, new byte[0]));
        cases.add(l -> write(l, 1, TestWal.segment(2, put("a", 1, "v")))); // id u zaglavlju != id u imenu

        int n = 0;
        for (Consumer<DataLayout> c : cases) {
            Path volume = root.resolve("case" + n++);
            c.accept(SSTableTestSupport.layout(volume));
            agreesWithRecovery(volume);
        }
        assertTrue(n >= 18);
    }

    private static void write(DataLayout l, long id, byte[] bytes) {
        try {
            writeSegment(l, id, bytes);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] flip(byte[] bytes, int at) {
        byte[] copy = bytes.clone();
        copy[at] ^= 0x5A;
        return copy;
    }

    /**
     * Inspector na izvornom volumenu; zatim pravi oporavak nad KOPIJOM. FAILS ⇒ oporavak baca isti
     * kategoriju/fajl/offset; STARTS ⇒ ne baca, a odseca tačno ono što inspector kaže (ili ništa).
     */
    private void agreesWithRecovery(Path volume) throws Exception {
        Map<String, String> before = snapshot(volume);
        Run run = inspect(volume, "wal", "--frames");
        assertEquals(before, snapshot(volume), "inspection changes nothing");
        Map<String, Object> doc = run.json();
        Map<String, Object> recovery = obj(doc.get("recovery"));

        Files.createDirectories(root.resolve("copies"));
        Path copy = Files.createTempDirectory(root.resolve("copies"), "recovery");
        InspectorTestSupport.copyTree(volume, copy);
        DataLayout copyLayout = new DataLayout(copy);
        Map<String, Long> sizes = new java.util.TreeMap<>();
        for (long id : copyLayout.walIds()) {
            sizes.put(DataLayout.walFileName(id), Files.size(copyLayout.walFile(id)));
        }
        if ("FAILS".equals(recovery.get("outcome"))) {
            Map<String, Object> e = obj(recovery.get("error"));
            WalCorruptionException thrown = assertThrows(WalCorruptionException.class,
                    () -> WalRecovery.recover(copyLayout, new WalCounters(), 0));
            assertEquals(thrown.category().name(), e.get("category"), "category");
            assertEquals(thrown.file(), e.get("file"), "file");
            assertEquals(thrown.offset(), e.get("offset"), "offset");
            assertEquals(thrown instanceof WalUnsupportedVersionException ? "UNSUPPORTED_VERSION" : "CORRUPTION", e.get("kind"));
            assertEquals(thrown instanceof WalUnsupportedVersionException ? 5 : 3, run.code());
            assertTrue(list(doc.get("segments")).stream().anyMatch(s -> "CORRUPT".equals(obj(s).get("classification"))));
            for (long id : copyLayout.walIds()) {
                assertEquals(sizes.get(DataLayout.walFileName(id)), (Long) Files.size(copyLayout.walFile(id)), "recovery does not shorten a corrupt log");
            }
        } else {
            assertEquals(0, run.code());
            WalRecovery.recover(copyLayout, new WalCounters(), 0);
            Map<String, Object> trunc = recovery.get("truncatesTail") == null ? null : obj(recovery.get("truncatesTail"));
            for (long id : copyLayout.walIds()) {
                String name = DataLayout.walFileName(id);
                long expected = trunc != null && name.equals(trunc.get("file")) ? (Long) trunc.get("atOffset") : sizes.get(name);
                assertEquals((Long) expected, (Long) Files.size(copyLayout.walFile(id)), "recovery truncates exactly where the inspector said, " + name);
            }
            boolean anyTorn = list(doc.get("segments")).stream().anyMatch(s -> "TORN_TAIL".equals(obj(s).get("classification")));
            assertEquals(anyTorn, trunc != null);
            assertEquals(anyTorn ? "TORN_TAIL" : "VALID", doc.get("status"));
            // posle oporavka isti volumen je VALID (idempotencija, I6)
            Run after = inspect(copy, "wal");
            assertEquals("VALID", after.json().get("status"));
        }
        assertNotNull(doc.get("segmentCount"));
    }
}
