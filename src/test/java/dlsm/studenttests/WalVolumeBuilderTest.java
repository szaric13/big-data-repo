package dlsm.studenttests;

import dlsm.engine.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovera nezavisnog graditelja: bajtovi se poklapaju sa primerom iz FORMAT.md (heks zapis zaglavlja i okvira), a pravi
 * inspector (samo čitanje) prihvata sagrađen volumen kao VALID, odnosno prijavljuje ORDERING za opadajući redni broj.
 */
class WalVolumeBuilderTest {

    @TempDir
    Path dir;

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    @Test
    void headerAndFrameMatchTheByteExampleInFormatMd() {
        assertEquals("4c534d57414c3031" + "0001" + "0000" + "0000000000000001" + "e85678a9", hex(WalVolumeBuilder.header(1)));
        byte[] frame = WalVolumeBuilder.frame(WalVolumeBuilder.Rec.put(1, "alpha", "A".getBytes(StandardCharsets.US_ASCII)));
        assertEquals("00000024" + "ffffffdb" + "0001" + "01" + "00" + "0000000000000001" + "0005" + "00000001"
                + "616c706861" + "41" + "f220f3d8", hex(frame));
        assertEquals(36, frame.length, "30 + k(5) + v(1)");
    }

    @Test
    void aDeleteFrameHasNoValueBytesAndKindTwo() {
        byte[] frame = WalVolumeBuilder.frame(WalVolumeBuilder.Rec.delete(4, "beta"));
        assertEquals(34, frame.length);
        assertEquals(2, frame[10]);
        assertEquals(0, frame[22] | frame[23] | frame[24] | frame[25], "value length is zero");
    }

    @Test
    void theEmptyManifestIsVersionTwoWithATwentySevenByteTrailer() {
        String m = WalVolumeBuilder.emptyManifest();
        assertTrue(m.contains("\"formatVersion\": 2") && m.contains("\"sstables\": [],\n"));
        String tail = m.substring(m.lastIndexOf("  \"checksum\""));
        assertEquals(27, tail.getBytes(StandardCharsets.UTF_8).length);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> inspect(Path volume) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int code = dlsm.tools.Inspect.run(new String[] {"wal", "--frames", "--data-dir", volume.toString()},
                new java.io.PrintStream(out, true, StandardCharsets.UTF_8), new java.io.PrintStream(new java.io.ByteArrayOutputStream()));
        Map<String, Object> json = (Map<String, Object>) Json.parse(out.toString(StandardCharsets.UTF_8));
        json.put("__exit", (long) code);
        return json;
    }

    private static List<WalVolumeBuilder.Segment> segments(long firstOfFive) {
        byte[] v = {1, 2, 3};
        return List.of(
                new WalVolumeBuilder.Segment(2, List.of(WalVolumeBuilder.Rec.put(1, "alpha", v), WalVolumeBuilder.Rec.put(2, "beta", v))),
                new WalVolumeBuilder.Segment(5, List.of(WalVolumeBuilder.Rec.put(firstOfFive, "alpha", v), WalVolumeBuilder.Rec.delete(4, "beta"))),
                new WalVolumeBuilder.Segment(9, List.of(WalVolumeBuilder.Rec.put(5, "gamma", v), WalVolumeBuilder.Rec.put(6, "alpha", v))));
    }

    @Test
    void theRealInspectorAcceptsAVolumeBuiltIndependentlyAndOrderOfCreationDoesNotMatter() throws Exception {
        Path volume = dir.resolve("v");
        WalVolumeBuilder.build(volume, "standalone", segments(3), List.of(2, 0, 1));
        Map<String, Object> json = inspect(volume);
        assertEquals("VALID", json.get("status"), json.toString());
        assertEquals(0L, json.get("__exit"));
        assertEquals(3L, json.get("segmentCount"));
        assertTrue(Files.isRegularFile(volume.resolve("node.json")) && Files.isDirectory(volume.resolve("lsm/sst")));
    }

    @Test
    void aDecreasingSequenceAcrossASegmentBoundaryIsReportedAsOrderingAtTheFirstFrameOfTheLaterSegment() throws Exception {
        Path volume = dir.resolve("bad");
        WalVolumeBuilder.build(volume, "standalone", segments(1), List.of(0, 1, 2));
        Map<String, Object> json = inspect(volume);
        assertEquals("CORRUPT", json.get("status"), json.toString());
        Map<?, ?> error = (Map<?, ?>) ((Map<?, ?>) json.get("recovery")).get("error");
        assertEquals("ORDERING", error.get("category"));
        assertEquals("wal-00000000000000000005.log", error.get("file"));
        assertEquals(24L, error.get("offset"));
    }
}
