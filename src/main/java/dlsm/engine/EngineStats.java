package dlsm.engine;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Sve statistike iz objekta {@code stats} (odeljak 24): 18 brojača i {@code resetEpoch}.
 *
 * <p><b>Atomska granica resetovanja (odeljak 24.1).</b> Brojači žive u nepromenljivo vezanoj "epohi" {@link Cells}
 * (jedan {@code volatile} pokazivač). {@link #reset()} jednom dodelom zamenjuje epohu novom, nultom, sa
 * {@code resetEpoch + 1}. Operacija sa PARNIM brojačima (pokušaj → završetak) uzme epohu JEDNOM na početku i oba uvećanja
 * upiše u nju: ako reset stigne usred operacije, ceo par ostaje u odbačenoj epohi, pa nova epoha nikad ne sadrži
 * "završetak" bez njegovog "pokušaja". Snapshot čita jednu epohu (vrednosti i {@code resetEpoch} zajedno), i to zavisne
 * brojače PRE onih od kojih zavise ({@code completed} pre {@code attempts}); pošto se pokušaj uvećava pre završetka,
 * u svakom statusu važi {@code completed <= attempts} (isto za force, flush i compaction). Brave nema nigde osim
 * serijalizacije samih {@code reset} poziva.
 */
final class EngineStats {

    /** Brojači jedne epohe. */
    static final class Cells {
        final long epoch;
        final AtomicLong appendAttempts = new AtomicLong();
        final AtomicLong appendsCompleted = new AtomicLong();
        final AtomicLong forceAttempts = new AtomicLong();
        final AtomicLong forceSuccesses = new AtomicLong();
        final AtomicLong bytesWritten = new AtomicLong();
        final AtomicLong flushAttempts = new AtomicLong();
        final AtomicLong flushPublications = new AtomicLong();
        final AtomicLong compactionAttempts = new AtomicLong();
        final AtomicLong compactionPublications = new AtomicLong();
        final AtomicLong sstableDataBlocksRead = new AtomicLong();
        final AtomicLong sstableDataBytesRead = new AtomicLong();
        final AtomicLong bloomNegativeSkips = new AtomicLong();
        final AtomicLong bloomPositiveProbes = new AtomicLong();
        final AtomicLong rangeScanBlocksRead = new AtomicLong();
        final AtomicLong orphanFilesRemoved = new AtomicLong();
        final AtomicLong temporaryFilesRemoved = new AtomicLong();
        final AtomicLong recordsReplayed = new AtomicLong();
        final AtomicLong truncatedTails = new AtomicLong();

        Cells(long epoch) {
            this.epoch = epoch;
        }
    }

    private volatile Cells cells = new Cells(0);

    /** Sedam WAL brojača kao fasada nad istom epohom (isti okvir, iste granice). */
    final WalCounters wal = new WalCounters(this);

    /** Trenutna epoha. Operacija sa parom brojača je uzima JEDNOM i oba uvećanja piše u nju. */
    Cells cells() {
        return cells;
    }

    /** Jedno logičko učitavanje bloka podataka iz fajla: {@code bytes} su fizički bajtovi uokvirenog bloka. */
    void blockRead(long bytes, boolean forScan) {
        Cells c = cells;
        c.sstableDataBlocksRead.incrementAndGet();
        c.sstableDataBytesRead.addAndGet(bytes);
        if (forScan) {
            c.rangeScanBlocksRead.incrementAndGet();   // uključeno i u sstableDataBlocksRead
        }
    }

    StorageStatus.Stats snapshot() {
        Cells c = cells;
        // Zavisni brojači se čitaju PRE onih od kojih zavise (pokušaj se uvećava pre završetka).
        long appendsCompleted = c.appendsCompleted.get();
        long forceSuccesses = c.forceSuccesses.get();
        long flushPublications = c.flushPublications.get();
        long compactionPublications = c.compactionPublications.get();
        long rangeScan = c.rangeScanBlocksRead.get();
        long blocks = c.sstableDataBlocksRead.get();
        return new StorageStatus.Stats(c.epoch,
                c.appendAttempts.get(), appendsCompleted, c.forceAttempts.get(), forceSuccesses,
                c.bytesWritten.get(), c.flushAttempts.get(), flushPublications, c.compactionAttempts.get(),
                compactionPublications, Math.max(blocks, rangeScan), c.sstableDataBytesRead.get(),
                c.bloomNegativeSkips.get(), c.bloomPositiveProbes.get(), rangeScan,
                c.orphanFilesRemoved.get(), c.temporaryFilesRemoved.get(), c.recordsReplayed.get(),
                c.truncatedTails.get());
    }

    /** Jedna atomska granica: nova nulta epoha sa uvećanim {@code resetEpoch}. @return novi {@code resetEpoch} */
    synchronized long reset() {
        Cells next = new Cells(cells.epoch + 1);
        cells = next;
        return next.epoch;
    }
}
