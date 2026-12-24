package dlsm.engine;

import static dlsm.engine.TestWal.frame;
import static dlsm.engine.TestWal.put;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Oporavak iz WAL-a: restart, nepotpun kraj (sme da se odseče), oštećenje (nikad tiho), idempotencija. */
class WalRecoveryTest extends EngineTestSupport {

    // ---------- restart ----------

    @Test
    void restartRecoversConfirmedMutationsAndContinuesTheSequence() throws Exception {
        Engine first = open();
        first.put("a", b("1"));
        first.put("b", b("2"));
        first.delete("a");
        first.put("c", b("3"));
        first.close();

        Engine second = open();
        assertTrue(second.get("a").isEmpty());
        assertArrayEquals(b("2"), second.get("b").orElseThrow());
        assertArrayEquals(b("3"), second.get("c").orElseThrow());
        assertEquals(5, second.nextSequence());
        assertEquals(4, second.status().wal().recordsReplayed());

        // oporavljena tabela je nepromenljiva generacija 1, nova aktivna je 2 (odeljak 14.2)
        assertEquals(1, second.status().immutable().orElseThrow().generation());
        assertEquals(2, second.status().active().generation());

        second.put("d", b("4"));
        second.close();
        Engine third = open();
        assertEquals(6, third.nextSequence());
        assertArrayEquals(b("4"), third.get("d").orElseThrow());
    }

    @Test
    void newestVersionWinsAcrossRestartsBySequence() throws Exception {
        Engine e1 = open();
        e1.put("x", b("v1"));
        e1.close();
        Engine e2 = open();
        e2.put("x", b("v2"));
        e2.delete("y");
        e2.close();
        Engine e3 = open();
        assertArrayEquals(b("v2"), e3.get("x").orElseThrow());
        assertEquals(List.of("x"), keys(e3.scan("a", "z", 10)));
    }

    @Test
    void emptyDatabaseRestartsToAnActiveGenerationOneWithoutImmutable() throws Exception {
        open().close();
        Engine engine = open();
        assertTrue(engine.status().immutable().isEmpty());
        assertEquals(1, engine.status().active().generation());
        assertEquals(1, engine.nextSequence());
    }

    // ---------- nepotpun završni okvir ----------

    private Path threeRecordsThenClose() throws Exception {
        Engine e = open();
        e.put("k1", b("aaaaaaaaaa"));
        e.put("k2", b("bbbbbbbbbb"));
        e.put("k3", b("cccccccccc"));
        e.close();
        return TestWal.file(dataDir, 1);
    }

    /** Dužine prekinutog 4. okvira (ukupno 44 bajta): unutar zaštićenog zaglavlja, tačno zaglavlje, sredina, bez 1 bajta. */
    @ParameterizedTest
    @ValueSource(ints = {1, 4, 7, 8, 20, 43})
    void incompleteFinalFrameIsTruncatedAndRecoveryIsIdempotent(int partialLength) throws Exception {
        Path wal = threeRecordsThenClose();
        long goodSize = Files.size(wal);
        byte[] fourth = frame(put("dddd", 4, "tail-value"));
        assertEquals(44, fourth.length);
        TestWal.append(wal, Arrays.copyOf(fourth, partialLength));

        Engine recovered = open();
        assertEquals(1, recovered.status().wal().truncatedTails());
        assertEquals(3, recovered.status().wal().recordsReplayed());
        assertEquals(goodSize, Files.size(wal), "the incomplete tail must be physically cut");
        assertTrue(recovered.get("dddd").isEmpty());
        assertArrayEquals(b("cccccccccc"), recovered.get("k3").orElseThrow());
        assertEquals(4, recovered.nextSequence(), "sequence 4 was never durable, so it may be reused");
        recovered.close();

        Engine again = open(); // ponovljen oporavak: isto stanje, ništa više za odsecanje
        assertEquals(0, again.status().wal().truncatedTails());
        assertEquals(3, again.status().wal().recordsReplayed());
        assertEquals(4, again.nextSequence());
    }

    @Test
    void incompleteTailIsStillTruncatedWhenOnlyEmptySegmentsFollowIt() throws Exception {
        Path wal = threeRecordsThenClose();
        long goodSize = Files.size(wal);
        TestWal.append(wal, Arrays.copyOf(frame(put("dddd", 4, "tail-value")), 20));
        Files.write(TestWal.file(dataDir, 2), TestWal.segment(2)); // važeći prazan segment posle pada pri rotaciji

        Engine recovered = open();
        assertEquals(1, recovered.status().wal().truncatedTails());
        assertEquals(goodSize, Files.size(wal));
        assertEquals(3, recovered.status().wal().recordsReplayed());
    }

    @Test
    void incompleteFrameFollowedByDataInALaterSegmentIsCorruptionNotATail() throws Exception {
        Path wal = threeRecordsThenClose();
        TestWal.append(wal, Arrays.copyOf(frame(put("dddd", 4, "tail-value")), 20));
        Files.write(TestWal.file(dataDir, 2), TestWal.segment(2, put("later", 9, "L")));
        assertOpenFailsAndNothingIsRepaired();
    }

    // ---------- oštećenje (I7): nikad se ne ignoriše ----------

    private void assertOpenFailsAndNothingIsRepaired() throws Exception {
        Map<Path, String> before = checksums();
        assertThrows(WalCorruptionException.class, () -> open());
        assertEquals(before, checksums(), "a corrupt WAL must not be truncated or repaired");
        assertThrows(WalCorruptionException.class, () -> open()); // i brava je oslobođena posle neuspeha
    }

    private Map<Path, String> checksums() throws Exception {
        Map<Path, String> sums = new HashMap<>();
        for (long id : TestWal.ids(dataDir)) {
            sums.put(TestWal.file(dataDir, id), TestWal.sha256(TestWal.file(dataDir, id)));
        }
        return sums;
    }

    // okviri iz threeRecordsThenClose(): svaki 42 bajta (30 + 2 + 10), počinju na 24, 66, 108
    private static final long R1 = 24;
    private static final long R2 = 66;
    private static final long R3 = 108;

    @Test
    void corruptValueInAMiddleRecordIsReported() throws Exception {
        Path wal = threeRecordsThenClose();
        TestWal.flipByte(wal, R2 + 30);
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void badChecksumOnTheLastCompleteFrameIsCorruptionNotATail() throws Exception {
        Path wal = threeRecordsThenClose();
        TestWal.flipByte(wal, R3 + 41); // poslednji bajt CRC-a poslednjeg okvira
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void failedLengthProtectionOnTheLastFrameIsCorruption() throws Exception {
        Path wal = threeRecordsThenClose();
        TestWal.flipByte(wal, R3 + 5); // bajt komplementa dužine
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void failedLengthProtectionInTheMiddleIsCorruption() throws Exception {
        Path wal = threeRecordsThenClose();
        TestWal.flipByte(wal, R2 + 1);
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void protectedButOutOfBoundsLengthIsCorruptionNotATail() throws Exception {
        Path wal = threeRecordsThenClose();
        overwrite(wal, R3, ByteBuffer.allocate(8).putInt(0x7FFFFFFF).putInt(~0x7FFFFFFF).array());
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void protectedButTooSmallLengthIsCorruption() throws Exception {
        Path wal = threeRecordsThenClose();
        overwrite(wal, R2, ByteBuffer.allocate(8).putInt(20).putInt(~20).array());
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void zeroFilledTailIsCorruptionBecauseItsLengthProtectionFails() throws Exception {
        Path wal = threeRecordsThenClose();
        TestWal.append(wal, new byte[40]);
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void bytesRemovedFromTheMiddleNeverGetSilentlySkipped() throws Exception {
        Path wal = threeRecordsThenClose();
        byte[] all = Files.readAllBytes(wal);
        byte[] cut = new byte[all.length - 5];
        System.arraycopy(all, 0, cut, 0, (int) R2 + 12);
        System.arraycopy(all, (int) R2 + 17, cut, (int) R2 + 12, all.length - (int) R2 - 17);
        Files.write(wal, cut);
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void unknownRecordKindAndUnsupportedRecordVersionAbortStartup() throws Exception {
        Path wal = threeRecordsThenClose();
        overwrite(wal, R3 + 10, new byte[]{9});
        assertOpenFailsAndNothingIsRepaired();

        Files.write(wal, TestWal.segment(1, put("k1", 1, "a"), put("k2", 2, "b")));
        overwrite(wal, 24 + 9, new byte[]{7}); // verzija zapisa
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void nonIncreasingSequenceInsideASegmentAbortsStartup() throws Exception {
        open().close();
        Files.write(TestWal.file(dataDir, 1), TestWal.segment(1, put("a", 5, "x"), put("b", 5, "y")));
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void nonIncreasingSequenceAcrossSegmentsAbortsStartup() throws Exception {
        open().close();
        Files.write(TestWal.file(dataDir, 1), TestWal.segment(1, put("a", 5, "x")));
        Files.write(TestWal.file(dataDir, 2), TestWal.segment(2, put("b", 3, "y")));
        assertOpenFailsAndNothingIsRepaired();
    }

    /** Magic, verzija, rezervisano polje, ID segmenta, CRC zaglavlja. */
    @ParameterizedTest
    @ValueSource(ints = {0, 8, 10, 12, 21})
    void damagedSegmentHeaderAbortsStartup(int offset) throws Exception {
        open().close(); // wal-1 je sada samo zaglavlje (24 bajta)
        TestWal.flipByte(TestWal.file(dataDir, 1), offset);
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void segmentIdInHeaderMustMatchTheFileName() throws Exception {
        open().close();
        Files.write(TestWal.file(dataDir, 5), TestWal.segment(1, put("a", 1, "x"))); // zaglavlje kaže 1
        assertOpenFailsAndNothingIsRepaired();
    }

    @Test
    void fileShorterThanTheHeaderAbortsStartup() throws Exception {
        open().close();
        Files.write(TestWal.file(dataDir, 1), new byte[10]);
        assertOpenFailsAndNothingIsRepaired();
    }

    private static void overwrite(Path file, long offset, byte[] bytes) throws Exception {
        byte[] all = Files.readAllBytes(file);
        System.arraycopy(bytes, 0, all, (int) offset, bytes.length);
        Files.write(file, all);
    }

    // ---------- idempotencija (I6) ----------

    @Test
    void repeatedRecoveryYieldsTheSameStateAndLeavesDataSegmentsUntouched() throws Exception {
        Engine e = open(200); // mali prag: i rotacija je u igri
        for (int i = 0; i < 12; i++) {
            e.put("key" + (i % 5), b("value-" + i + "-" + "x".repeat(40)));
            if (i % 3 == 2) {
                e.removeImmutableForTests();
            }
        }
        e.delete("key1");
        e.close();

        String baselineScan = null;
        Map<Path, String> dataSums = null;
        long baselineReplayed = -1;
        for (int round = 0; round < 4; round++) {
            Engine r = open(200);
            String scan = r.scan("A", "~", 100).stream()
                    .map(kv -> kv.key() + "=" + new String(kv.value(), java.nio.charset.StandardCharsets.UTF_8))
                    .toList().toString();
            long replayed = r.status().wal().recordsReplayed();
            Map<Path, String> sums = new HashMap<>();
            for (long id : TestWal.ids(dataDir)) {
                Path p = TestWal.file(dataDir, id);
                if (!TestWal.read(p, id).isEmpty()) {
                    sums.put(p, TestWal.sha256(p));
                }
            }
            if (round == 0) {
                baselineScan = scan;
                dataSums = sums;
                baselineReplayed = replayed;
            } else {
                assertEquals(baselineScan, scan, "state differs after recovery round " + round);
                assertEquals(dataSums, sums, "segments with records must stay byte-identical");
                assertEquals(baselineReplayed, replayed);
            }
            assertEquals(14, r.nextSequence()); // 12 PUT + 1 DELETE
            r.close();
        }
    }
}
