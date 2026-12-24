package dlsm.studenttests;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeSet;

/**
 * Deterministički plan CP1-MDL-002 (odeljak 29.6, {@code docs/spec/tests/15_MDL.md}): kampanja padova i failpoint-a. Plan je ČISTA funkcija seed-a
 * ({@link #generate}): ne čita stanje engine-a, vreme ni {@code HashMap} redosled, pa isti seed daje isti plan bajt po bajt ({@link #digest()}) i istu
 * OČEKIVANU mapu pokrivenosti ({@link #expectedCoverage()}). Šta se desi u trenutku izvršavanja (npr. koliko tabela trenutno postoji) odlučuje
 * {@link CrashCampaign} i beleži u trag; plan samo kaže KOJI hook, KOJIM putem i iz kakvog početnog stanja.
 *
 * <p>Ukupno {@link #MIN_CRASH_CYCLES} do {@code MIN_CRASH_CYCLES + 7} CRASH ciklusa: svaki od 21 obaveznih imena (26.1) bar jednom, svaki
 * {@code sstable.*} i {@code manifest.*} i preko flush-a i preko compaction-a, svaki {@code recovery.*} sa PONOVLJENIM padom, ostatak su dopune iz
 * seed-a. Pored toga: osam obaveznih {@code IO_ERROR} mapiranja (ne računaju se u 50), iteracije oštećenja kloniranog volumena i podslučajevi
 * zaštite pokretanja.
 */
final class CrashPlan {

    static final String ID = "CP1-MDL-002";
    static final int MIN_CRASH_CYCLES = 50;
    /** Visok prag: automatski compaction se ne meša u izgrađena stanja; compaction se izaziva ručno (stanje svakog hook-a gradi kampanja). */
    static final int COMPACTION_THRESHOLD = 64;

    /** 21 obavezno ime iz odeljka 26.1, kako ih navodi specifikacija (NE iz koda engine-a: odsutno ime u katalogu je neuspeh). */
    static final List<String> CRASH_HOOKS = List.of(
            "wal.before-append", "wal.after-record-prefix", "wal.after-append.before-sync", "wal.after-sync.before-memtable",
            "memtable.after-apply.before-response",
            "rotation.after-new-wal-sync.before-switch", "rotation.after-switch.before-flush",
            "scan.after-snapshot.before-merge",
            "sstable.after-write.before-sync", "sstable.after-sync.before-rename", "sstable.after-rename.before-directory-sync",
            "manifest.after-temp-sync.before-rename", "manifest.after-rename.before-directory-sync",
            "flush.after-sstable-finalize.before-manifest", "flush.after-manifest-publish.before-wal-delete",
            "compaction.after-selection.before-output", "compaction.after-output-finalize.before-manifest",
            "compaction.after-manifest-publish.before-input-delete",
            "recovery.after-manifest-load", "recovery.after-wal-tail-truncate", "recovery.after-wal-replay.before-ready");

    /** Osam obaveznih {@code IO_ERROR} mapiranja iz tabele u odeljku 26.1. */
    static final List<String> IO_HOOKS = List.of(
            "wal.before-append", "wal.after-record-prefix", "wal.after-append.before-sync",
            "sstable.after-write.before-sync", "sstable.after-sync.before-rename", "sstable.after-rename.before-directory-sync",
            "manifest.after-temp-sync.before-rename", "manifest.after-rename.before-directory-sync");

    static final Set<String> RECOVERY_HOOKS = Set.of("recovery.after-manifest-load", "recovery.after-wal-tail-truncate",
            "recovery.after-wal-replay.before-ready");

    /** Put do hook-a: mutacija, ručno održavanje, skeniranje, rotacija (mutacija posle praga) ili pokretanje procesa (bootstrap pravila). */
    enum Via {PUT, DELETE, FLUSH, COMPACT, SCAN, ROTATE_PUT, RECOVERY}

    /** Početno stanje: samo WAL (bez zahteva za objavljenim tabelama) ili mešovito (bar jedna objavljena tabela i nepokriven WAL). */
    enum Start {WAL_ONLY, MIXED}

    enum Variant {RETRY_THEN_RESTART, RESTART_THEN_RETRY}

    enum Damage {WAL_FRAME, WAL_HEADER, MANIFEST, MISSING_SST, SST_REGION}

    enum Guard {SECOND_PROCESS, NODE_JSON_MISSING, NODE_JSON_MISMATCH, MANIFEST_MISSING}

    /** Posao između dva pada: potvrđene mutacije, čitanja, i povremeno uspešan flush ({@code 1}) ili compaction ({@code 2}, samo ako postoje 2 tabele). */
    record Interlude(int mutations, int reads, int maintenance) {
    }

    /**
     * Jedna jedinica kampanje. Za {@link Via#RECOVERY}: {@code setupHook} je pad koji pravi stanje (strogi prefiks, trajan nepokriven zapis), a
     * {@code rounds} je broj PONOVLJENIH padova na {@code hook}-u ({@code recovery.after-wal-tail-truncate} se pogađa samo dok rep postoji, pa
     * svaki krug dobija nov strogi prefiks; druga dva hook-a se pogađaju na uzastopnim pokretanjima nad istim stanjem).
     */
    record Unit(int index, String hook, Via via, Start start, int rounds, String setupHook, int prefixSelector, Interlude interlude) {

        /** Broj procesa srušenih ovom jedinicom (računa i pad koji pravi stanje za recovery hook). */
        int crashes() {
            if (via != Via.RECOVERY) {
                return 1;
            }
            return hook.equals("recovery.after-wal-tail-truncate") ? 2 * rounds : 1 + rounds;
        }

        String text() {
            return index + ":" + hook + ":" + via + ":" + start + ":" + rounds + ":" + setupHook + ":" + prefixSelector + ":"
                    + interlude.mutations() + "/" + interlude.reads() + "/" + interlude.maintenance();
        }
    }

    record IoIteration(int index, String hook, Via via, Variant variant, int prefixSelector) {
        String text() {
            return index + ":" + hook + ":" + via + ":" + variant + ":" + prefixSelector;
        }
    }

    record DamageIteration(int index, Damage kind, int variant, long seed) {
        String text() {
            return index + ":" + kind + ":" + variant;
        }
    }

    private final long seed;
    private final List<String> keys;
    private final long memtableMaxBytes;
    private final List<Unit> units;
    private final List<IoIteration> io;
    private final List<DamageIteration> damage;
    private final List<Guard> guards;

    private CrashPlan(long seed, List<String> keys, long memtableMaxBytes, List<Unit> units, List<IoIteration> io, List<DamageIteration> damage,
                      List<Guard> guards) {
        this.seed = seed;
        this.keys = List.copyOf(keys);
        this.memtableMaxBytes = memtableMaxBytes;
        this.units = List.copyOf(units);
        this.io = List.copyOf(io);
        this.damage = List.copyOf(damage);
        this.guards = List.copyOf(guards);
    }

    long seed() {
        return seed;
    }

    List<String> keys() {
        return keys;
    }

    long memtableMaxBytes() {
        return memtableMaxBytes;
    }

    List<Unit> units() {
        return units;
    }

    List<IoIteration> io() {
        return io;
    }

    List<DamageIteration> damage() {
        return damage;
    }

    List<Guard> guards() {
        return guards;
    }

    /** Ukupan broj CRASH ciklusa (procesa koje failpoint obara). */
    int crashCycles() {
        return units.stream().mapToInt(Unit::crashes).sum();
    }

    /** Očekivana mapa pokrivenosti: hook → broj CRASH-eva (uključujući padove koji grade stanje za recovery hook). Redosled je redosled iz 26.1. */
    Map<String, Integer> expectedCoverage() {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (String h : CRASH_HOOKS) {
            m.put(h, 0);
        }
        for (Unit u : units) {
            if (u.via() == Via.RECOVERY) {
                int setupCrashes = u.hook().equals("recovery.after-wal-tail-truncate") ? u.rounds() : 1;
                m.merge(u.setupHook(), setupCrashes, Integer::sum);
                m.merge(u.hook(), u.rounds(), Integer::sum);
            } else {
                m.merge(u.hook(), 1, Integer::sum);
            }
        }
        return m;
    }

    static CrashPlan generate(long seed) {
        SplittableRandom root = new SplittableRandom(seed ^ Seed.fnv1a(ID));
        SplittableRandom keyRnd = root.split();
        SplittableRandom unitRnd = root.split();
        SplittableRandom ioRnd = root.split();
        SplittableRandom damageRnd = root.split();

        List<String> keys = generateKeys(keyRnd);
        long memtable = 3072L + 256L * unitRnd.nextInt(9);

        List<Unit> units = new ArrayList<>();
        int[] counter = {0};
        for (String h : CRASH_HOOKS) {
            if (RECOVERY_HOOKS.contains(h)) {
                units.add(recoveryUnit(counter[0]++, h, unitRnd));
            } else if (h.startsWith("sstable.") || h.startsWith("manifest.")) {
                Via first = unitRnd.nextBoolean() ? Via.FLUSH : Via.COMPACT;
                units.add(unit(counter[0]++, h, first, unitRnd));
                units.add(unit(counter[0]++, h, first == Via.FLUSH ? Via.COMPACT : Via.FLUSH, unitRnd));
            } else {
                units.add(unit(counter[0]++, h, defaultVia(h, unitRnd), unitRnd));
            }
        }
        int target = MIN_CRASH_CYCLES + unitRnd.nextInt(8);
        List<String> pool = new ArrayList<>();
        for (String h : CRASH_HOOKS) {
            if (!RECOVERY_HOOKS.contains(h)) {
                pool.add(h);
            }
        }
        int crashes = units.stream().mapToInt(Unit::crashes).sum();
        while (crashes < target) {
            String h = pool.get(unitRnd.nextInt(pool.size()));
            Via via = h.startsWith("sstable.") || h.startsWith("manifest.") ? (unitRnd.nextBoolean() ? Via.FLUSH : Via.COMPACT) : defaultVia(h, unitRnd);
            Unit u = unit(counter[0]++, h, via, unitRnd);
            units.add(u);
            crashes += u.crashes();
        }
        // permutacija iz seed-a (Fisher-Yates nad java.util.Random sa seed-om izvedenim iz toka); indeksi se zatim dodeljuju redom
        Collections.shuffle(units, new Random(unitRnd.nextLong()));
        List<Unit> ordered = new ArrayList<>();
        for (int i = 0; i < units.size(); i++) {
            Unit u = units.get(i);
            ordered.add(new Unit(i, u.hook(), u.via(), u.start(), u.rounds(), u.setupHook(), u.prefixSelector(), u.interlude()));
        }

        List<IoIteration> io = new ArrayList<>();
        for (String h : IO_HOOKS) {
            if (h.startsWith("wal.")) {
                io.add(new IoIteration(0, h, ioRnd.nextBoolean() ? Via.PUT : Via.DELETE, Variant.RETRY_THEN_RESTART, ioRnd.nextInt(4)));
            } else {
                Via first = ioRnd.nextBoolean() ? Via.FLUSH : Via.COMPACT;
                io.add(new IoIteration(0, h, first, Variant.RETRY_THEN_RESTART, 0));
                io.add(new IoIteration(0, h, first == Via.FLUSH ? Via.COMPACT : Via.FLUSH, Variant.RESTART_THEN_RETRY, 0));
            }
        }
        Collections.shuffle(io, new Random(ioRnd.nextLong()));
        List<IoIteration> ioOrdered = new ArrayList<>();
        for (int i = 0; i < io.size(); i++) {
            IoIteration x = io.get(i);
            ioOrdered.add(new IoIteration(i, x.hook(), x.via(), x.variant(), x.prefixSelector()));
        }

        List<DamageIteration> damage = new ArrayList<>();
        List<Integer> walClasses = new ArrayList<>(List.of(0, 1, 2, 3, 4));       // ključ, vrednost, kontrolna suma, redni broj, zaštita dužine
        Collections.shuffle(walClasses, new Random(damageRnd.nextLong()));
        List<Integer> sstClasses = new ArrayList<>(List.of(0, 1, 2, 3, 4));       // blok, indeks, Bloom, footer, skraćivanje
        Collections.shuffle(sstClasses, new Random(damageRnd.nextLong()));
        List<Integer> manifestClasses = new ArrayList<>(List.of(0, 1, 2));        // nije JSON, skraćen, bajt tela
        Collections.shuffle(manifestClasses, new Random(damageRnd.nextLong()));
        List<DamageIteration> raw = new ArrayList<>();
        raw.add(new DamageIteration(0, Damage.WAL_FRAME, walClasses.get(0), damageRnd.nextLong()));
        raw.add(new DamageIteration(0, Damage.WAL_FRAME, walClasses.get(1), damageRnd.nextLong()));
        raw.add(new DamageIteration(0, Damage.WAL_HEADER, damageRnd.nextInt(4), damageRnd.nextLong()));
        raw.add(new DamageIteration(0, Damage.MANIFEST, manifestClasses.get(0), damageRnd.nextLong()));
        raw.add(new DamageIteration(0, Damage.MANIFEST, manifestClasses.get(1), damageRnd.nextLong()));
        raw.add(new DamageIteration(0, Damage.MISSING_SST, 0, damageRnd.nextLong()));
        raw.add(new DamageIteration(0, Damage.SST_REGION, sstClasses.get(0), damageRnd.nextLong()));
        raw.add(new DamageIteration(0, Damage.SST_REGION, sstClasses.get(1), damageRnd.nextLong()));
        Collections.shuffle(raw, new Random(damageRnd.nextLong()));
        for (int i = 0; i < raw.size(); i++) {
            DamageIteration d = raw.get(i);
            damage.add(new DamageIteration(i, d.kind(), d.variant(), d.seed()));
        }

        List<Guard> guards = new ArrayList<>(List.of(Guard.values()));
        return new CrashPlan(seed, keys, memtable, ordered, ioOrdered, damage, guards);
    }

    private static Via defaultVia(String hook, SplittableRandom rnd) {
        if (hook.startsWith("rotation.")) {
            return Via.ROTATE_PUT;
        }
        if (hook.startsWith("scan.")) {
            return Via.SCAN;
        }
        if (hook.startsWith("flush.")) {
            return Via.FLUSH;
        }
        if (hook.startsWith("compaction.")) {
            return Via.COMPACT;
        }
        return rnd.nextInt(100) < 70 ? Via.PUT : Via.DELETE;
    }

    private static Unit unit(int index, String hook, Via via, SplittableRandom rnd) {
        return new Unit(index, hook, via, rnd.nextBoolean() ? Start.MIXED : Start.WAL_ONLY, 1, "", rnd.nextInt(4), interlude(rnd));
    }

    private static Unit recoveryUnit(int index, String hook, SplittableRandom rnd) {
        String setup = switch (hook) {
            case "recovery.after-wal-tail-truncate" -> "wal.after-record-prefix";
            case "recovery.after-manifest-load" -> rnd.nextBoolean() ? "wal.after-append.before-sync" : "wal.after-sync.before-memtable";
            default -> rnd.nextBoolean() ? "wal.after-sync.before-memtable" : "memtable.after-apply.before-response";
        };
        return new Unit(index, hook, Via.RECOVERY, rnd.nextBoolean() ? Start.MIXED : Start.WAL_ONLY, 2, setup, rnd.nextInt(4), interlude(rnd));
    }

    private static Interlude interlude(SplittableRandom rnd) {
        int roll = rnd.nextInt(100);
        return new Interlude(1 + rnd.nextInt(4), 2 + rnd.nextInt(5), roll < 50 ? 0 : roll < 80 ? 1 : 2);
    }

    /** 40..47 važećih ključeva (dužine 1..128, jedan od 128 znakova), uređeni; mali prostor, pa se ceo čita posle svakog oporavka. */
    private static List<String> generateKeys(SplittableRandom rnd) {
        int target = 40 + rnd.nextInt(8);
        TreeSet<String> set = new TreeSet<>();
        set.add(randomKey(rnd, 128));
        set.add(randomKey(rnd, 1));
        while (set.size() < target) {
            int roll = rnd.nextInt(100);
            set.add(randomKey(rnd, roll < 50 ? 2 + rnd.nextInt(6) : roll < 90 ? 8 + rnd.nextInt(20) : 28 + rnd.nextInt(60)));
        }
        set.remove(MdlPlan.TOP);
        return new ArrayList<>(set);
    }

    private static String randomKey(SplittableRandom rnd, int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(MdlPlan.ALPHABET.charAt(rnd.nextInt(MdlPlan.ALPHABET.length())));
        }
        return sb.toString();
    }

    /** Kanonski tekst celog plana (za digest i za trag). */
    String canonical() {
        StringBuilder sb = new StringBuilder();
        sb.append("seed=").append(Seed.toText(seed)).append('\n');
        sb.append("memtable=").append(memtableMaxBytes).append(" threshold=").append(COMPACTION_THRESHOLD).append('\n');
        sb.append("keys=").append(String.join(",", keys)).append('\n');
        units.forEach(u -> sb.append("unit ").append(u.text()).append('\n'));
        io.forEach(i -> sb.append("io ").append(i.text()).append('\n'));
        damage.forEach(d -> sb.append("damage ").append(d.text()).append('\n'));
        guards.forEach(g -> sb.append("guard ").append(g).append('\n'));
        return sb.toString();
    }

    String digest() {
        return KvClient.sha256(canonical().getBytes(StandardCharsets.UTF_8));
    }

    /** Digest očekivane mape pokrivenosti (hook → broj padova). */
    String coverageDigest() {
        return coverageDigest(expectedCoverage());
    }

    static String coverageDigest(Map<String, Integer> coverage) {
        StringBuilder sb = new StringBuilder();
        coverage.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        return KvClient.sha256(sb.toString().getBytes(StandardCharsets.UTF_8));
    }
}
