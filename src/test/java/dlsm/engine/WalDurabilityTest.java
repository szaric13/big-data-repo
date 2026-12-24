package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Put mutacije (odeljak 9.1): dopisivanje, force, I/O greške, FAILED; I1, I2, I5. */
class WalDurabilityTest extends EngineTestSupport {

    /** Obmotava kanal aktivnog WAL-a i ubacuje kratke upise ili I/O greške. */
    static final class Faults {
        volatile int maxChunk = Integer.MAX_VALUE;
        /** Kada je >= 0: toliko bajtova još sme da se upiše, zatim svaki write baca IOException. */
        volatile long failWriteAfterBytes = -1;
        volatile boolean failForce;
        final List<String> events = new ArrayList<>();

        WalChannelDecorator decorator() {
            return (real, id) -> new WalChannel() {
                @Override
                public int write(ByteBuffer src) throws IOException {
                    long budget = failWriteAfterBytes;
                    if (budget == 0) {
                        throw new IOException("simulated write failure");
                    }
                    int n = Math.min(src.remaining(), maxChunk);
                    if (budget > 0) {
                        n = (int) Math.min(n, budget);
                    }
                    ByteBuffer part = src.duplicate();
                    part.limit(part.position() + n);
                    int written = real.write(part);
                    src.position(src.position() + written);
                    if (budget > 0) {
                        failWriteAfterBytes = budget - written;
                    }
                    events.add("write");
                    return written;
                }

                @Override
                public void force() throws IOException {
                    events.add("force");
                    if (failForce) {
                        throw new IOException("simulated force failure");
                    }
                    real.force();
                }

                @Override
                public void close() throws IOException {
                    real.close();
                }
            };
        }
    }

    private static long frameLength(String key, int valueLength) {
        return 30L + key.length() + valueLength;
    }

    // ---------- uspešan put ----------

    @Test
    void successfulMutationIsWrittenAndForcedBeforeItIsReported() throws Exception {
        Faults faults = new Faults();
        Engine engine = open(config(), faults.decorator());

        engine.put("alpha", b("A"));

        assertEquals(List.of("write", "force"), faults.events, "append, then force, then success");
        EngineStatus.WalStats w = engine.status().wal();
        assertEquals(1, w.appendAttempts());
        assertEquals(1, w.appendsCompleted());
        assertEquals(1, w.forceAttempts());
        assertEquals(1, w.forceSuccesses());
        assertEquals(frameLength("alpha", 1), w.bytesWritten());
        // bajtovi su u fajlu čim je poziv vratio uspeh, bez zatvaranja engine-a
        assertEquals(1, TestWal.read(TestWal.file(dataDir, 1), 1).size());
    }

    @Test
    void shortWritesAreRepeatedUntilEveryByteIsWrittenAndRecoveryReadsThemBack() throws Exception {
        Faults faults = new Faults();
        faults.maxChunk = 3;
        Engine engine = open(config(), faults.decorator());
        byte[] big = filled(1000);

        engine.put("short", b("S"));
        engine.put("big", big);
        engine.delete("short");

        long expectedBytes = frameLength("short", 1) + frameLength("big", 1000) + frameLength("short", 0);
        assertEquals(expectedBytes, engine.status().wal().bytesWritten());
        assertEquals(3, engine.status().wal().appendsCompleted());
        assertEquals(3, engine.status().wal().forceSuccesses());
        engine.close();

        Engine recovered = open();
        assertArrayEquals(big, recovered.get("big").orElseThrow());
        assertTrue(recovered.get("short").isEmpty());
        assertEquals(3, recovered.status().wal().recordsReplayed());
        assertEquals(0, recovered.status().wal().truncatedTails());
    }

    // ---------- I/O greške ----------

    @Test
    void appendFailureMakesTheEngineFailedWithoutSuccessAndWithoutFurtherAppends() throws Exception {
        Faults faults = new Faults();
        Engine engine = open(config(), faults.decorator());
        engine.put("a", b("1"));
        Path wal = TestWal.file(dataDir, 1);
        long sizeAfterA = Files.size(wal);

        faults.failWriteAfterBytes = 10; // 10 bajtova sledećeg okvira stignu na disk, pa upis pukne
        EngineFailedException failure = assertThrows(EngineFailedException.class, () -> engine.put("b", b("2")));
        assertInstanceOf(IOException.class, failure.getCause());

        assertTrue(engine.status().failed());
        assertTrue(engine.get("b").isEmpty(), "a mutation that was not confirmed must not be visible (I2)");
        long attempts = engine.status().wal().appendAttempts();
        long forces = engine.status().wal().forceAttempts();
        long partialSize = Files.size(wal);
        assertEquals(sizeAfterA + 10, partialSize);

        assertThrows(EngineFailedException.class, () -> engine.put("c", b("3")));
        assertThrows(EngineFailedException.class, () -> engine.delete("a"));
        assertEquals(attempts, engine.status().wal().appendAttempts(), "no append behind an uncertain WAL end");
        assertEquals(forces, engine.status().wal().forceAttempts());
        assertEquals(partialSize, Files.size(wal));
        assertEquals(2, attempts);
        assertEquals(1, forces, "force is never reached after a failed append");

        // politika čitanja u FAILED: dozvoljeno, potvrđeno stanje je ispravno
        assertArrayEquals(b("1"), engine.get("a").orElseThrow());
        assertEquals(List.of("a"), keys(engine.scan("a", "z", 10)));
        engine.close();

        // restart: nepotpun kraj se odseca, nepotvrđena mutacija je odsutna, njen redni broj sme da se ponovi
        Engine recovered = open();
        assertEquals(1, recovered.status().wal().truncatedTails());
        assertTrue(recovered.get("b").isEmpty());
        assertArrayEquals(b("1"), recovered.get("a").orElseThrow());
        assertEquals(2, recovered.nextSequence());
        recovered.put("c", b("3"));
        assertArrayEquals(b("3"), recovered.get("c").orElseThrow());
    }

    @Test
    void forceFailureMakesTheEngineFailedWithoutSuccessAndWithoutFurtherAppends() throws Exception {
        Faults faults = new Faults();
        Engine engine = open(config(), faults.decorator());
        engine.put("a", b("1"));

        faults.failForce = true;
        EngineFailedException failure = assertThrows(EngineFailedException.class, () -> engine.put("b", b("2")));
        assertInstanceOf(IOException.class, failure.getCause());

        assertTrue(engine.status().failed());
        assertTrue(engine.get("b").isEmpty(), "not forced means not confirmed and not visible (I1, I2)");
        long attempts = engine.status().wal().appendAttempts();
        long forces = engine.status().wal().forceAttempts();
        assertEquals(1, engine.status().wal().forceSuccesses());

        assertThrows(EngineFailedException.class, () -> engine.put("c", b("3")));
        assertEquals(attempts, engine.status().wal().appendAttempts());
        assertEquals(forces, engine.status().wal().forceAttempts(), "no further force after the failure");
        engine.close();

        // Ishod nepotvrđene mutacije posle neuspelog force-a je neizvestan; oba ishoda su dozvoljena,
        // ali stanje mora biti dosledno rednom broju.
        Engine recovered = open();
        boolean recoveredB = recovered.get("b").isPresent();
        assertEquals(recoveredB ? 3 : 2, recovered.nextSequence());
        assertArrayEquals(b("1"), recovered.get("a").orElseThrow());
        assertTrue(recovered.get("c").isEmpty(), "c was rejected before touching the WAL");
    }

    // ---------- nevažeći zahtevi ----------

    @Test
    void invalidRequestsNeitherConsumeASequenceNorTouchTheWal() throws Exception {
        Faults faults = new Faults();
        Engine engine = open(config(), faults.decorator());
        Path wal = TestWal.file(dataDir, 1);
        assertEquals(24, Files.size(wal));

        assertThrows(IllegalArgumentException.class, () -> engine.put("bad key", b("x")));
        assertThrows(IllegalArgumentException.class, () -> engine.put("ok", new byte[Engine.MAX_VALUE_BYTES + 1]));
        assertThrows(IllegalArgumentException.class, () -> engine.put("ok", null));
        assertThrows(IllegalArgumentException.class, () -> engine.delete(""));

        assertEquals(1, engine.nextSequence());
        assertEquals(24, Files.size(wal));
        assertEquals(List.of(), faults.events, "no write and no force");
        EngineStatus.WalStats w = engine.status().wal();
        assertEquals(0, w.appendAttempts());
        assertEquals(0, w.forceAttempts());
        assertEquals(0, w.bytesWritten());

        engine.put("ok", b("v")); // prvi važeći zahtev dobija redni broj 1
        assertEquals(2, engine.nextSequence());
        assertEquals(1L, TestWal.read(wal, 1).get(0).sequence());
        assertFalse(engine.status().failed());
    }
}
