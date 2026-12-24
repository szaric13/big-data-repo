package dlsm.engine;

import java.util.List;
import java.util.Optional;

/**
 * Trenutni snimak stanja za status (odeljci 10, 16.5). Šema HTTP odgovora nije deo ovog koraka;
 * ovo je unutrašnji izvor iz kog će je sloj iznad graditi.
 *
 * @param state               stanje iz odeljka 22 (RECOVERING, SERVING, BACKPRESSURED, FAILED)
 * @param lifecycle           zajednička vrednost životnog ciklusa (RECOVERING, READY, FAILED)
 * @param failed              engine je u stanju FAILED
 * @param rotationNeeded      aktivni logički zbir je dostigao prag, rotacija još nije obavljena
 * @param active              aktivna MemTable i njen WAL segment
 * @param immutable           nepromenljiva MemTable, ako postoji
 * @param writersWaiting      pisci koji trenutno čekaju backpressure
 * @param backpressureWaits   koliko puta je neki pisac počeo da čeka (ukupno)
 * @param backpressureTimeouts koliko je čekanja isteklo (ukupno)
 * @param writeBackpressure   da li je engine trenutno u režimu BACKPRESSURED
 * @param manifestGeneration  generacija trajno objavljenog manifesta
 * @param flushedThroughSequence high-water mark objavljenog manifesta
 * @param sstableIds          ID-jevi objavljenih tabela, rastuće
 * @param maintenance         brojači i stanje flush-a i compaction-a
 */
public record EngineStatus(
        EngineState state,
        EngineState.Lifecycle lifecycle,
        boolean failed,
        boolean rotationNeeded,
        MemtableStatus active,
        Optional<MemtableStatus> immutable,
        int writersWaiting,
        long backpressureWaits,
        long backpressureTimeouts,
        boolean writeBackpressure,
        long manifestGeneration,
        long flushedThroughSequence,
        List<Long> sstableIds,
        Maintenance maintenance,
        WalStats wal) {

    /**
     * @param flushesPublished       uspešni flush-evi; {@code lastFlushError}: poslednja greška flush-a ili prazno
     * @param compactionQueued       jedan automatski compaction je u redu i još nije počeo (odeljak 20.1)
     * @param compactionRunning      compaction (automatski ili ručni) se izvršava
     * @param compactionsPublished   compaction-i čiji je manifest objavljen
     * @param compactionFailures     compaction-i neuspeli PRE objavljivanja manifesta (izlaz je odbačen)
     * @param lastCompactionError    poslednja takva greška, ili prazno posle sledećeg uspeha
     */
    public record Maintenance(long flushesPublished, long flushFailures, Optional<String> lastFlushError,
                              boolean compactionQueued, boolean compactionRunning, long compactionsPublished,
                              long compactionFailures, Optional<String> lastCompactionError) {
    }

    /** @param walSegmentIds aktivna: tačno jedan segment; nepromenljiva: segmenti čiji sadržaj tabela nosi */
    public record MemtableStatus(long generation, long logicalBytes, long maxSequence, List<Long> walSegmentIds) {
    }

    /** Brojači iz odeljka 16.5. */
    public record WalStats(
            long appendAttempts,
            long appendsCompleted,
            long forceAttempts,
            long forceSuccesses,
            long bytesWritten,
            long recordsReplayed,
            long truncatedTails) {
    }
}
