package dlsm.studenttests;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Deterministički plan CP1-MDL-001 (odeljak 29.6): prostor ključeva, niz od najmanje 10 000 sekvencijalnih operacija (45% PUT, 20% DELETE,
 * 20% GET, 15% SCAN), raspored održavanja (ručni flush, compaction, nagli prekid/restart, jedna sonda automatskog compaction-a) i pragovi
 * čvora. Plan je ČISTA funkcija seed-a ({@link #generate}): ne čita nikakvo stanje engine-a, vreme ni {@code HashMap} redosled, pa isti seed
 * daje isti plan bajt po bajt ({@link #digest()}), a drugi seed drugi. Sve što zavisi od opaženog stanja (npr. koliko tabela trenutno postoji)
 * odlučuje scenario u trenutku izvršavanja i beleži u trag; plan samo kaže KADA se održavanje pokušava.
 */
final class MdlPlan {

    enum Kind {PUT, DELETE, GET, SCAN}

    enum Maint {FLUSH, COMPACT, RESTART, AUTO_PROBE}

    /** Jedna operacija klijenta; {@code value} je samo za PUT, {@code end}/{@code limit} samo za SCAN ({@code key} je tada početak). */
    record Op(int index, Kind kind, String key, byte[] value, String end, int limit) {
    }

    static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._~-";
    static final int MIN_OPERATIONS = 10_000;
    static final int MIN_KEYS = 512;
    static final int MIN_FLUSHES = 20;
    static final int MIN_COMPACTIONS = 5;
    static final int MIN_RESTARTS = 10;
    static final int COMPACTION_THRESHOLD = 4;
    /** Najveći mogući ključ (128 znakova '~'): nijedan ključ iz prostora mu nije jednak, pa je gornja granica potpunog skeniranja. */
    static final String TOP = "~".repeat(128);
    /** Najmanji mogući prvi znak ('-'): svaki važeći ključ je jednak ili veći od njega, pa je donja granica potpunog skeniranja. */
    static final String BOTTOM = "-";

    private final long seed;
    private final List<String> keys;
    private final List<Op> ops;
    private final TreeMap<Integer, Maint> schedule;
    private final long memtableMaxBytes;

    private MdlPlan(long seed, List<String> keys, List<Op> ops, TreeMap<Integer, Maint> schedule, long memtableMaxBytes) {
        this.seed = seed;
        this.keys = List.copyOf(keys);
        this.ops = List.copyOf(ops);
        this.schedule = schedule;
        this.memtableMaxBytes = memtableMaxBytes;
    }

    long seed() {
        return seed;
    }

    /** Ceo prostor važećih ključeva, uređen (ASCII bajtovi). */
    List<String> keys() {
        return keys;
    }

    List<Op> ops() {
        return ops;
    }

    /** Održavanje koje se pokušava neposredno PRE operacije sa datim indeksom (nikad usred mutacije). */
    TreeMap<Integer, Maint> schedule() {
        return schedule;
    }

    long memtableMaxBytes() {
        return memtableMaxBytes;
    }

    long count(Maint m) {
        return schedule.values().stream().filter(x -> x == m).count();
    }

    long count(Kind k) {
        return ops.stream().filter(o -> o.kind() == k).count();
    }

    static boolean validKey(String key) {
        if (key.isEmpty() || key.length() > 128) {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            if (ALPHABET.indexOf(key.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    static MdlPlan generate(long seed) {
        SplittableRandom root = new SplittableRandom(seed ^ Seed.fnv1a("CP1-MDL-001"));
        SplittableRandom keyRnd = root.split();
        SplittableRandom opRnd = root.split();
        SplittableRandom valueRnd = root.split();
        SplittableRandom schedRnd = root.split();

        List<String> keys = generateKeys(keyRnd);
        int total = MIN_OPERATIONS + schedRnd.nextInt(200);
        List<Op> ops = generateOps(opRnd, valueRnd, keys, total);

        // Hotovi ključevi (češće prepisivani) su unapred izvedeni iz seed-a; ostatak je ravnomeran.
        long memtable = 12_288L + 1024L * schedRnd.nextInt(9);

        int flushes = MIN_FLUSHES + schedRnd.nextInt(5);
        int compactions = MIN_COMPACTIONS + schedRnd.nextInt(3);
        int restarts = MIN_RESTARTS + schedRnd.nextInt(3);
        int slots = flushes + compactions + restarts + 1;
        List<Integer> positions = new ArrayList<>();
        TreeSet<Integer> taken = new TreeSet<>();
        while (positions.size() < slots) {
            int p = 50 + schedRnd.nextInt(total - 100);
            if (taken.add(p)) {
                positions.add(p);
            }
        }
        TreeMap<Integer, Maint> schedule = new TreeMap<>();
        int next = 0;
        for (int i = 0; i < flushes; i++) {
            schedule.put(positions.get(next++), Maint.FLUSH);
        }
        for (int i = 0; i < compactions; i++) {
            schedule.put(positions.get(next++), Maint.COMPACT);
        }
        for (int i = 0; i < restarts; i++) {
            schedule.put(positions.get(next++), Maint.RESTART);
        }
        schedule.put(positions.get(next), Maint.AUTO_PROBE);
        return new MdlPlan(seed, keys, ops, schedule, memtable);
    }

    // ---------------- ključevi ----------------

    private static String randomKey(SplittableRandom rnd, int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHABET.charAt(rnd.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    private static List<String> generateKeys(SplittableRandom rnd) {
        int target = MIN_KEYS + rnd.nextInt(33);
        TreeSet<String> set = new TreeSet<>();
        // porodica ključeva sa zajedničkim prefiksom: proverava redosled bajtova (velika/mala slova, '-', '.', '_', '~', cifre)
        String base = randomKey(rnd, 1 + rnd.nextInt(3));
        set.add(base);
        for (int i = 0; i < 30; i++) {
            set.add(base + ALPHABET.charAt(rnd.nextInt(ALPHABET.length())));
        }
        // granični ključevi: jedan znak, najduži dozvoljeni (128), i ključevi koji se razlikuju samo veličinom slova
        set.add(String.valueOf(ALPHABET.charAt(rnd.nextInt(ALPHABET.length()))));
        set.add(randomKey(rnd, 128));
        set.add(randomKey(rnd, 127));
        String cased = randomKey(rnd, 4) + "x";
        set.add(cased);
        set.add(cased.toUpperCase(java.util.Locale.ROOT));
        while (set.size() < target) {
            int roll = rnd.nextInt(100);
            int length = roll < 40 ? 1 + rnd.nextInt(6) : roll < 85 ? 7 + rnd.nextInt(18) : roll < 97 ? 25 + rnd.nextInt(40) : 65 + rnd.nextInt(64);
            set.add(randomKey(rnd, length));
        }
        set.remove(TOP);
        return new ArrayList<>(set);
    }

    // ---------------- operacije ----------------

    private static List<Op> generateOps(SplittableRandom opRnd, SplittableRandom valueRnd, List<String> keys, int total) {
        List<Integer> hot = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            hot.add(i);
        }
        Collections.shuffle(hot, new java.util.Random(opRnd.nextLong()));
        List<Integer> hotSet = hot.subList(0, 48);
        List<byte[]> pool = new ArrayList<>();
        List<Op> ops = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            int roll = opRnd.nextInt(100);
            if (roll < 45) {
                ops.add(new Op(i, Kind.PUT, pickKey(opRnd, keys, hotSet), value(valueRnd, pool), null, 0));
            } else if (roll < 65) {
                ops.add(new Op(i, Kind.DELETE, pickKey(opRnd, keys, hotSet), null, null, 0));
            } else if (roll < 85) {
                ops.add(new Op(i, Kind.GET, pickKey(opRnd, keys, hotSet), null, null, 0));
            } else {
                String a = scanBound(opRnd, keys);
                String b = scanBound(opRnd, keys);
                while (a.equals(b)) {
                    b = scanBound(opRnd, keys);
                }
                String start = a.compareTo(b) < 0 ? a : b;
                String end = a.compareTo(b) < 0 ? b : a;
                int[] limits = {1, 2, 3, 5, 10, 25, 100, 1000};
                int limit = opRnd.nextInt(100) < 60 ? limits[opRnd.nextInt(limits.length)] : 1 + opRnd.nextInt(80);
                ops.add(new Op(i, Kind.SCAN, start, null, end, limit));
            }
        }
        return ops;
    }

    private static String pickKey(SplittableRandom rnd, List<String> keys, List<Integer> hotSet) {
        return rnd.nextInt(100) < 70 ? keys.get(hotSet.get(rnd.nextInt(hotSet.size()))) : keys.get(rnd.nextInt(keys.size()));
    }

    private static String scanBound(SplittableRandom rnd, List<String> keys) {
        int roll = rnd.nextInt(100);
        if (roll < 60) {
            return keys.get(rnd.nextInt(keys.size()));
        }
        if (roll < 90) {
            return randomKey(rnd, 1 + rnd.nextInt(12));   // granica koja obično NIJE ključ iz prostora
        }
        return roll < 95 ? BOTTOM : TOP;
    }

    /** Prazne, kratke, srednje, duge, ponovljene (isti bajtovi za različite ključeve), nulte i 0xFF vrednosti; sve ispod 256 KiB. */
    private static byte[] value(SplittableRandom rnd, List<byte[]> pool) {
        int roll = rnd.nextInt(100);
        byte[] v;
        if (roll < 8) {
            return new byte[0];
        } else if (roll < 28) {
            v = SeedData.bytes(rnd, 1, 16);
        } else if (roll < 63) {
            v = SeedData.bytes(rnd, 17, 300);
        } else if (roll < 81) {
            v = SeedData.bytes(rnd, 301, 2000);
        } else if (roll < 91 && !pool.isEmpty()) {
            return pool.get(rnd.nextInt(pool.size())).clone();
        } else if (roll < 95) {
            return new byte[1 + rnd.nextInt(64)];
        } else if (roll < 98) {
            v = new byte[1 + rnd.nextInt(64)];
            java.util.Arrays.fill(v, (byte) 0xFF);
            return v;
        } else {
            v = SeedData.bytes(rnd, 17, 300);
        }
        if (pool.size() < 32 && rnd.nextInt(6) == 0) {
            pool.add(v.clone());
        }
        return v;
    }

    // ---------------- ponovljivost ----------------

    /** SHA-256 celog plana (ključevi, operacije, raspored, prag). Isti seed uvek daje isti digest. */
    String digest() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeLong(seed);
            out.writeLong(memtableMaxBytes);
            out.writeInt(keys.size());
            for (String k : keys) {
                out.writeUTF(k);
            }
            out.writeInt(ops.size());
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (Op o : ops) {
                out.writeInt(o.index());
                out.writeUTF(o.kind().name());
                out.writeUTF(o.key());
                out.writeUTF(o.end() == null ? "" : o.end());
                out.writeInt(o.limit());
                out.write(o.value() == null ? new byte[] {-1} : sha.digest(o.value()));
            }
            for (var e : schedule.entrySet()) {
                out.writeInt(e.getKey());
                out.writeUTF(e.getValue().name());
            }
            out.flush();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Sažet opis operacije za trag (bez vrednosti korisnika: samo dužina). */
    static String describe(Op o) {
        return switch (o.kind()) {
            case PUT -> "PUT " + o.key() + " len=" + o.value().length;
            case DELETE -> "DELETE " + o.key();
            case GET -> "GET " + o.key();
            case SCAN -> "SCAN [" + o.key() + "," + o.end() + ") limit " + o.limit();
        };
    }

    static String utf8Sha(String s) {
        return KvClient.sha256(s.getBytes(StandardCharsets.UTF_8));
    }
}
