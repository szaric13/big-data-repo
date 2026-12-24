package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** Logička ekvivalentnost (odeljak 20.4): compaction menja fizičku predstavu, nikad odgovor GET/SCAN. I3, I6, I8. */
class CompactionModelTest extends CompactionTestSupport {

    private static final int KEYS = 40;
    private static final int SEEDS = 40;

    private static String key(int i) {
        return String.format("k%03d", i);
    }

    private static List<String> universe() {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < KEYS + 5; i++) {      // poslednjih pet nikad nije upisano
            keys.add(key(i));
        }
        return keys;
    }

    /** Svi odgovori engine-a moraju biti jednaki referentnom TreeMap-u: GET svakog ključa, ceo SCAN i nasumični opsezi. */
    private static void verify(Engine engine, TreeMap<String, String> model, Random rnd, String where) {
        assertEquals(model, new TreeMap<>(contents(engine)), where + ": full SCAN");
        for (String k : universe()) {
            assertEquals(model.get(k), str(engine.get(k)), where + ": GET " + k);
        }
        for (int n = 0; n < 6; n++) {
            String start = key(rnd.nextInt(KEYS));
            String end = key(rnd.nextInt(KEYS + 5));
            int limit = rnd.nextInt(12);
            List<String> expected = new ArrayList<>();
            if (start.compareTo(end) < 0) {
                for (Map.Entry<String, String> e : model.subMap(start, end).entrySet()) {
                    if (expected.size() < limit) {
                        expected.add(e.getKey() + "=" + e.getValue());
                    }
                }
            }
            List<String> actual = engine.scan(start, end, limit).stream()
                    .map(kv -> kv.key() + "=" + new String(kv.value(), java.nio.charset.StandardCharsets.UTF_8)).toList();
            assertEquals(expected, actual, where + ": SCAN [" + start + "," + end + ") limit " + limit);
        }
    }

    @Test
    void randomHistoriesGiveIdenticalGetAndScanBeforeAfterCompactionAndAfterRestart() throws Exception {
        int compactions = 0;
        for (long seed = 1; seed <= SEEDS; seed++) {
            Path dir = dataDir.resolve("seed" + seed);
            Random rnd = new Random(seed);
            TreeMap<String, String> model = new TreeMap<>();
            Set<String> everFlushed = new HashSet<>();
            Set<String> inMemory = new HashSet<>();
            Engine engine = open(cfgAt(dir));
            int rounds = 3 + rnd.nextInt(5);
            for (int round = 1; round <= rounds; round++) {
                int ops = 5 + rnd.nextInt(40);
                for (int i = 0; i < ops; i++) {
                    String k = key(rnd.nextInt(KEYS));
                    if (rnd.nextInt(10) < 7) {
                        String v = "v" + seed + "-" + round + "-" + i;
                        engine.put(k, b(v));
                        model.put(k, v);
                    } else {
                        engine.delete(k);                // i ključ koji ne postoji: tombstone
                        model.remove(k);
                    }
                    inMemory.add(k);
                }
                engine.flush();
                everFlushed.addAll(inMemory);
                inMemory.clear();
                if (rnd.nextInt(5) == 0) {               // povremeni compaction usred istorije
                    String mid = fingerprint(engine, universe());
                    engine.compact();
                    compactions++;
                    assertEquals(mid, fingerprint(engine, universe()), "seed " + seed + " round " + round + ": mid-history compaction");
                }
            }
            if (rnd.nextBoolean()) {                     // ostatak u memoriji (nije flush-ovan)
                for (int i = 0; i < 6; i++) {
                    String k = key(rnd.nextInt(KEYS));
                    if (rnd.nextBoolean()) {
                        engine.put(k, b("tail" + i));
                        model.put(k, "tail" + i);
                    } else {
                        engine.delete(k);
                        model.remove(k);
                    }
                }
            }
            String where = "seed " + seed;
            verify(engine, model, new Random(seed), where + " before compaction");
            String before = fingerprint(engine, universe());
            int tablesBefore = engine.status().sstableIds().size();

            Engine.CompactionResult r = engine.compact();

            assertEquals(tablesBefore >= 2, r.published(), where);
            assertEquals(Math.min(tablesBefore, 1), engine.status().sstableIds().size(), where);
            verify(engine, model, new Random(seed), where + " after compaction");
            assertEquals(before, fingerprint(engine, universe()), where + ": responses are identical, not just equal to the model");
            if (r.published()) {
                compactions++;
                assertEquals(everFlushed.size(), engine.tablesForTests().get(0).meta().entryCount(),
                        where + ": one record per key ever flushed, tombstones included (I8)");
            }
            engine.close();

            Engine restarted = open(cfgAt(dir));
            verify(restarted, model, new Random(seed), where + " after restart");
            assertEquals(before, fingerprint(restarted, universe()), where + " after restart: identical");
            restarted.close();
        }
        assertTrue(compactions >= SEEDS, "the test really compacted: " + compactions);
    }
}
