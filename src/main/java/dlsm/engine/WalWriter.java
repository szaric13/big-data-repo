package dlsm.engine;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Dopisuje okvire u jedan aktivni WAL segment (odeljak 9.1, koraci 6 i 7).
 * Nije thread-safe: poziva se samo pod write lock-om engine-a.
 */
final class WalWriter implements Closeable {

    private final WalChannel channel;
    private final long segmentId;
    private final WalCounters counters;
    private final FailpointRegistry failpoints;
    private long offset;

    WalWriter(WalChannel channel, long segmentId, long startOffset, WalCounters counters) {
        this(channel, segmentId, startOffset, counters, FailpointRegistry.DISABLED);
    }

    WalWriter(WalChannel channel, long segmentId, long startOffset, WalCounters counters,
              FailpointRegistry failpoints) {
        this.channel = channel;
        this.segmentId = segmentId;
        this.offset = startOffset;
        this.counters = counters;
        this.failpoints = failpoints;
    }

    long segmentId() {
        return segmentId;
    }

    /** Offset sledećeg bajta u segmentu = broj bajtova do sada upisanih u fajl (uključujući zaglavlje). */
    long offset() {
        return offset;
    }

    /**
     * Dopisuje ceo okvir, ponavljajući upis dok svaki bajt nije upisan (jedan {@code write} može biti kratak).
     *
     * @return offset na kome je okvir počeo (za dijagnostiku)
     */
    long append(ByteBuffer frame) throws IOException {
        return append(frame, null);
    }

    /**
     * Isto, sa identifikatorom zahteva za failpoint filtere. Hook-ovi {@code wal.before-append} (pre prvog bajta) i
     * {@code wal.after-record-prefix} (posle strogog prefiksa okvira, pre nastavka) leže u OVOJ metodi, pa
     * {@code IO_ERROR} ide istom granom kao stvaran otkaz {@code write} poziva (pozivalac: FAILED).
     */
    long append(ByteBuffer frame, String requestId) throws IOException {
        long start = offset;
        EngineStats.Cells cells = counters.cells();      // jedna epoha za ceo par pokušaj -> završetak
        cells.appendAttempts.incrementAndGet();
        hook(Failpoints.WAL_BEFORE_APPEND, requestId);
        FailpointRegistry.Activation prefix = failpoints.arrive(Failpoints.WAL_AFTER_RECORD_PREFIX, requestId,
                Failpoints.KEY_WAL_SEGMENT_ID, segmentId);
        if (prefix != null) {
            int frameLength = frame.remaining();
            int prefixBytes = prefix.prefixBytes(frameLength);          // 1..frameLength-1, pre ikakvog upisa
            ByteBuffer head = frame.duplicate();
            head.limit(head.position() + prefixBytes);
            try {
                while (head.hasRemaining()) {
                    int written = channel.write(head);
                    if (written <= 0) {
                        throw new IOException("WAL append made no progress");
                    }
                    offset += written;
                    cells.bytesWritten.addAndGet(written);
                }
            } catch (IOException e) {
                prefix.cancel();           // pauza nikad nije počela
                throw e;
            }
            frame.position(frame.position() + prefixBytes);
            try {
                prefix.run();              // CRASH staje ovde, PAUSE čeka, IO_ERROR: nastavak ne uspeva
            } catch (FailpointException e) {
                // Prefiks je već u fajlu: završetak WAL-a je neizvestan, pa svaka greška hook-a mora u istu granu
                // kao neuspeo upis (FAILED), nikako da engine nastavi da dopisuje iza nepotpunog okvira.
                throw new IOException("failpoint aborted the append after a record prefix: " + e.getMessage(), e);
            }
        }
        while (frame.hasRemaining()) {
            int written = channel.write(frame);
            if (written <= 0) {
                throw new IOException("WAL append made no progress");
            }
            offset += written;
            cells.bytesWritten.addAndGet(written);
        }
        cells.appendsCompleted.incrementAndGet();
        return start;
    }

    /** Granica trajnosti: običan upis nije dovoljan (I1). */
    void force() throws IOException {
        force(null);
    }

    /** Hook {@code wal.after-append.before-sync} je neposredno pre force poziva; IO_ERROR = force ne uspeva. */
    void force(String requestId) throws IOException {
        EngineStats.Cells cells = counters.cells();
        cells.forceAttempts.incrementAndGet();
        hook(Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC, requestId);
        channel.force();
        cells.forceSuccesses.incrementAndGet();
    }

    /**
     * Hook u toku dopisivanja ili force-a. Neproverena greška hook-a (istek PAUSE-a) postaje {@link IOException}:
     * od dopisivanja nadalje završetak WAL-a je neizvestan, pa je jedina bezbedna reakcija ista kao za stvaran otkaz.
     */
    private void hook(String name, String requestId) throws IOException {
        try {
            failpoints.hitIo(name, requestId, Failpoints.KEY_WAL_SEGMENT_ID, segmentId);
        } catch (FailpointException e) {
            throw new IOException("failpoint " + name + " failed the WAL write: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
