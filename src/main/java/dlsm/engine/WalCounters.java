package dlsm.engine;

/**
 * Brojači poziva za trajnost (odeljak 16.5): dokaz za testove, ne metrika performansi. Fasada nad trenutnom epohom
 * {@link EngineStats.Cells}: pozivalac sa parom brojača poziva {@link #cells()} jednom (vidi {@link EngineStats}).
 */
final class WalCounters {
    private final EngineStats stats;

    WalCounters(EngineStats stats) {
        this.stats = stats;
    }

    /** Samostalni brojači (bez Engine-a). */
    WalCounters() {
        this.stats = new EngineStats();
    }

    EngineStats.Cells cells() {
        return stats.cells();
    }

    EngineStatus.WalStats snapshot() {
        EngineStats.Cells c = stats.cells();
        long appendsCompleted = c.appendsCompleted.get();
        long forceSuccesses = c.forceSuccesses.get();
        return new EngineStatus.WalStats(c.appendAttempts.get(), appendsCompleted, c.forceAttempts.get(),
                forceSuccesses, c.bytesWritten.get(), c.recordsReplayed.get(), c.truncatedTails.get());
    }
}
