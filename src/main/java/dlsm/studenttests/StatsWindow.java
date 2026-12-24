package dlsm.studenttests;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Merni interval brojača skladišta (CP1 29, zajednička pravila): {@link #open} poziva reset neposredno pre merenja i pamti
 * vraćenu epohu; {@link #delta} vraća razliku brojača od tog trenutka i odbija da radi ako je epoha druga (npr. posle
 * restarta ili novog reseta), da istorijski zbir nikad ne bi bio proglašen razlikom.
 */
public final class StatsWindow {

    private final long epoch;
    private final Map<String, Long> baseline;

    private StatsWindow(long epoch, Map<String, Long> baseline) {
        this.epoch = epoch;
        this.baseline = baseline;
    }

    public long epoch() {
        return epoch;
    }

    /** Reset brojača ({@code TEST_MODE}); neuspeh ako reset ne uspe ili status ne nosi vraćenu epohu. */
    public static StatsWindow open(KvClient kv) throws IOException, InterruptedException {
        KvClient.Response r = kv.resetStats();
        if (r.status() != 200 || !(r.field("resetEpoch") instanceof Long epoch)) {
            throw new ScenarioFailure("stats reset returned HTTP " + r.status() + " without a resetEpoch (the target needs TEST_MODE=true)");
        }
        Map<String, Object> status = kv.storageStatus();
        long seen = ScenarioSupport.num(ScenarioSupport.stats(status).get("resetEpoch"), "stats.resetEpoch");
        if (seen != epoch) {
            throw new ScenarioFailure("status reports reset epoch " + seen + " right after a reset that returned " + epoch);
        }
        Map<String, Long> base = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : ScenarioSupport.stats(status).entrySet()) {
            if (e.getValue() instanceof Long l && !e.getKey().equals("resetEpoch")) {
                base.put(e.getKey(), l);
            }
        }
        return new StatsWindow(epoch, base);
    }

    /** Razlika brojača {@code name} od otvaranja intervala, iz datog statusa skladišta. */
    public long delta(Map<String, Object> storageStatus, String name) {
        long seen = ScenarioSupport.num(ScenarioSupport.stats(storageStatus).get("resetEpoch"), "stats.resetEpoch");
        if (seen != epoch) {
            throw new ScenarioFailure("stats epoch is " + seen + " but this window was opened at epoch " + epoch
                    + " (the node was restarted or the counters were reset again): open a new window");
        }
        Long base = baseline.get(name);
        if (base == null) {
            throw new ScenarioFailure("unknown counter " + name);
        }
        return ScenarioSupport.stat(storageStatus, name) - base;
    }
}
