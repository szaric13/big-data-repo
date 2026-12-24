package dlsm.studenttests;

import dlsm.studenttests.CmpOracles.Planted;
import dlsm.studenttests.FlushOracles.ManifestView;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dlsm.studenttests.ScenarioSupport.*;
import static dlsm.studenttests.WalFaultScenarios.BUDGET_MS;

/**
 * CP1-CMP-001..005 (odeljak 29.5) tačno po {@code docs/spec/tests/14_CMP.md}; CMP-004/005 su faza 2 ({@link CmpPhase2Oracles}, {@link CmpFixture}). Logika provere je u {@link CmpOracles}
 * (čiste funkcije nad opažanjima). Vrednosti, redosledi, brojevi tabela i restarta potiču iz seed-a; čekanja su samo {@link Await#until}.
 * Svi scenariji traže SIGKILL/CRASH i restart nad istim volumenom, pa su CHILD_PROCESS. Očekivano stanje se računa iz verzija koje je test
 * upisao (pobednik = najveći redni broj iz statusa), nikad iz produkcionog koda spajanja. Vidi DESIGN.md 14.13.
 *
 * <p>Hook-ovi {@code compaction.*} nose samo {@code outputTableId} (ne {@code requestId}); failpoint se filtrira po njemu, a ID zahteva ima oblik
 * {@code CP1-CMP-00X-<uloga>.s<seed>}.
 */
final class CompactionScenarios {

    /** Prag MemTable dovoljno velik da ceo skup mutacija ostane u jednoj generaciji; prag compaction-a podrazumevan (4, a ovde je najviše 3 tabele). */
    private static final NodeOptions ONE_GENERATION = new NodeOptions(64L << 20, null);

    private static final String AFTER_FINALIZE_HOOK = "compaction.after-output-finalize.before-manifest";

    private CompactionScenarios() {
    }

    // ================================================================================================================
    // zajednički delovi
    // ================================================================================================================

    private static Map<String, Object> awaitIdle(KvClient kv, String what) throws Exception {
        return Await.until(what, BUDGET_MS, () -> {
            Map<String, Object> st = kv.storageStatus();
            Map<String, Object> mt = obj(st.get("maintenance"), "maintenance");
            boolean idle = "NONE".equals(mt.get("operation")) && "IDLE".equals(mt.get("phase"));
            return idle ? Await.Polled.done(st) : Await.Polled.pending("maintenance=" + mt.get("operation") + "/" + mt.get("phase"));
        });
    }

    private static void awaitCoveredWalCleaned(KvClient kv, Path volume, long flushedThrough) throws Exception {
        Await.until("the covered WAL to be deleted", BUDGET_MS, () -> {
            Map<String, Object> st = kv.storageStatus();
            boolean cleaned = FlushOracles.coveredWalCleaned(st, VolumeFiles.walIds(volume), flushedThrough);
            return cleaned ? Await.Polled.done(st) : Await.Polled.pending("walSegments=" + st.get("walSegments"));
        });
    }

    private static byte[] distinctValue(SplittableRandom rnd, List<byte[]> used) {
        byte[] v = SeedData.binaryDistinct(rnd, 8, 64, used);
        used.add(v);
        return v;
    }

    /** Potvrđena mutacija (PUT ili, za {@code value == null}, DELETE); redni broj se čita iz statusa posle odgovora, ne računa se. */
    private static Planted confirmed(ScenarioContext c, KvClient kv, String key, byte[] value, String label) throws Exception {
        String rid = c.namedRequestId(label);
        KvClient.Response r = value == null ? kv.delete(key, rid) : kv.put(key, value, rid);
        expectOk(r, rid, (value == null ? "DELETE " : "PUT ") + key);
        long sequence = num(kv.storageStatus().get("nextSequence"), "nextSequence") - 1;
        return new Planted(key, sequence, value);
    }

    /** Sledeća objava (ručni flush) iz trenutne generacije: tačno jedna tabela više, pokriveni WAL obrisan. */
    private static ManifestView flushAnother(ScenarioContext c, KvClient kv, Path volume, ManifestView before, String label) throws Exception {
        long t = num(kv.storageStatus().get("nextSequence"), "nextSequence") - 1;
        String rid = c.namedRequestId(label);
        KvClient.Response f = kv.flush(rid);
        FlushOracles.flushPublished(f, rid, t, before);
        Map<String, Object> idle = awaitIdle(kv, "maintenance to become idle after " + label);
        ManifestView m = FlushOracles.publishedState(idle, f, t, VolumeFiles.names(VolumeFiles.sstDir(volume)), VolumeFiles.names(VolumeFiles.tmpDir(volume)));
        awaitCoveredWalCleaned(kv, volume, m.flushedThrough());
        c.expect(m.tableIds().size() == before.tableIds().size() + 1, label + " must publish exactly one more SSTable, but the manifest references " + m.tableIds());
        return m;
    }

    /** Svi imenovani ključevi (GET; odsutni moraju biti NOT_FOUND) i nekoliko uređenih skeniranja uporedo sa modelom. */
    private static void readAll(ScenarioContext c, KvClient kv, ReferenceModel model, List<String> keys, List<String[]> scans, String point) throws Exception {
        for (String key : keys) {
            String rid = c.namedRequestId(point + "-get-" + key);
            KvClient.Response r = kv.get(key, rid);
            byte[] expected = model.get(key);
            if (expected == null) {
                expectNotFound(r, rid, point + " GET " + key);
            } else {
                expectValue(r, rid, expected, point + " GET " + key);
            }
        }
        int i = 0;
        for (String[] s : scans) {
            String rid = c.namedRequestId(point + "-scan-" + (i++));
            int limit = Integer.parseInt(s[2]);
            checkScan(kv.scan(s[0], s[1], limit, rid), rid, model.scan(s[0], s[1], limit), point + " SCAN [" + s[0] + "," + s[1] + ") limit " + limit);
        }
    }

    private static Map<String, Boolean> bloomAnswers(Path copy, long tableId, Set<String> keys) {
        Map<String, Boolean> answers = new LinkedHashMap<>();
        try (SstBloomProbe probe = SstBloomProbe.open(VolumeFiles.sstDir(copy).resolve(VolumeFiles.sstName(tableId)), tableId)) {
            for (String key : keys) {
                answers.put(key, probe.mightContain(key));
            }
        } catch (java.io.IOException e) {
            throw new ScenarioFailure("the Bloom probe of table " + tableId + " could not be closed: " + e);
        }
        return answers;
    }

    private static Set<String> keysOfPlanted(List<Planted> versions) {
        Set<String> keys = new TreeSet<>();
        for (Planted p : versions) {
            keys.add(p.key());
        }
        return keys;
    }

    // ================================================================================================================
    // CP1-CMP-001
    // ================================================================================================================

    private static final List<String> CMP001_KEYS = List.of("alpha", "beta", "gamma", "delta", "epsilon", "omega");
    private static final List<String[]> CMP001_SCANS = List.of(new String[] {"alpha", "zzzz", "100"}, new String[] {"beta", "epsilon", "100"},
            new String[] {"alpha", "zzzz", "2"}, new String[] {"delta", "gamma", "100"});

    /**
     * Tri objavljene tabele tačno kao u specifikaciji: T1 {@code alpha=A1, beta=B1, delta=D1}; T2 {@code alpha=A2, gamma=G2}; T3
     * {@code beta=B3, delta=D3, epsilon=E3}; obe MemTable prazne. Pre compaction-a: tačan GET/SCAN model. Reset brojača, ručni compaction:
     * {@code PUBLISHED} sa svim ulaznim ID-jevima i jednim novim izlaznim, manifest atomski ({@code pre - ulazi + izlaz}, generacija +1),
     * high-water nepromenjen, brojači +1/+1. Isto stanje odmah posle i posle SIGKILL-a i restarta. Fizički (inspector nad kopijom zaustavljenog
     * volumena): jedan zapis po ključu sa najvećim rednim brojem, uređen, sa važećim indeksom i filterom (svi ključevi u filteru). Dodaci:
     * seed bira da li je {@code E3} prazna vrednost; ponovljeni compaction nad jednom tabelom je {@code NO_OP} bez promene manifesta.
     */
    static void cp1Cmp001(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        List<byte[]> used = new ArrayList<>();
        ScenarioContext.TargetNode n1 = c.startNode(ONE_GENERATION, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();
        ManifestView m0 = FlushOracles.fromStatus(kv.storageStatus(), "the clean node");
        c.expect(m0.tableIds().isEmpty(), "the clean node must start without any SSTable, but the manifest references " + m0.tableIds());

        byte[] a1 = distinctValue(rnd, used);
        byte[] b1 = distinctValue(rnd, used);
        byte[] d1 = distinctValue(rnd, used);
        byte[] a2 = distinctValue(rnd, used);
        byte[] g2 = distinctValue(rnd, used);
        byte[] b3 = distinctValue(rnd, used);
        byte[] d3 = distinctValue(rnd, used);
        boolean emptyE3 = rnd.nextInt(3) == 0;                          // varijacija: prazna vrednost je prisutna, nije tombstone
        byte[] e3 = emptyE3 ? new byte[0] : distinctValue(rnd, used);
        c.note("e3IsEmptyValue", emptyE3);

        List<Planted> versions = new ArrayList<>();
        c.phase("TABLE_1");
        versions.add(confirmed(c, kv, "alpha", a1, "put-alpha-A1"));
        versions.add(confirmed(c, kv, "beta", b1, "put-beta-B1"));
        versions.add(confirmed(c, kv, "delta", d1, "put-delta-D1"));
        ManifestView m1 = flushAnother(c, kv, volume, m0, "flush-T1");
        c.phase("TABLE_2");
        versions.add(confirmed(c, kv, "alpha", a2, "put-alpha-A2"));
        versions.add(confirmed(c, kv, "gamma", g2, "put-gamma-G2"));
        ManifestView m2 = flushAnother(c, kv, volume, m1, "flush-T2");
        c.phase("TABLE_3");
        versions.add(confirmed(c, kv, "beta", b3, "put-beta-B3"));
        versions.add(confirmed(c, kv, "delta", d3, "put-delta-D3"));
        versions.add(confirmed(c, kv, "epsilon", e3, "put-epsilon-E3"));
        ManifestView m3 = flushAnother(c, kv, volume, m2, "flush-T3");

        // Očekivano stanje napisano nezavisno (iz specifikacije) i izvedeno po najvećem rednom broju: moraju se slagati.
        TreeMap<String, Planted> winners = CmpOracles.winners(versions);
        ReferenceModel model = CmpOracles.liveModel(winners);
        ReferenceModel spec = new ReferenceModel();
        spec.put("alpha", a2);
        spec.put("beta", b3);
        spec.put("delta", d3);
        spec.put("epsilon", e3);
        spec.put("gamma", g2);
        c.expect(model.sameState(spec), "the winner-by-sequence model differs from the state the specification requires (alpha=A2, beta=B3, delta=D3, epsilon=E3, gamma=G2)");

        Map<String, Object> before = kv.storageStatus();
        ManifestView mBefore = FlushOracles.fromStatus(before, "before the compaction");
        FlushOracles.sameManifest(m3, mBefore, "before the compaction");
        CmpOracles.memtablesEmpty(before, "before the compaction");
        Set<Long> inputs = new TreeSet<>(mBefore.tableIds());
        c.expect(inputs.size() == 3, "the setup must publish exactly three tables, got " + inputs);
        c.note("inputTableIds", inputs.toString());
        c.note("manifestBefore", mBefore.describe().toString());
        readAll(c, kv, model, CMP001_KEYS, CMP001_SCANS, "before");
        c.oracle("CP1-CMP-001: three published tables " + inputs + " (T1 alpha/beta/delta, T2 alpha/gamma, T3 beta/delta/epsilon), both MemTables empty; GET/SCAN show "
                + "alpha=A2, beta=B3, delta=D3, epsilon=E3, gamma=G2 (omega NOT_FOUND)");

        c.phase("COMPACTION");
        StatsWindow win = StatsWindow.open(kv);
        String rid = c.namedRequestId("compact");
        KvClient.Response resp = kv.compact(rid);
        long outputId = CmpOracles.publishedResponse(resp, inputs, mBefore, "the manual compaction");
        c.expect(rid.equals(resp.field("requestId")), "the compaction response must echo the request id " + rid + ", got " + resp.field("requestId"));
        Map<String, Object> idle = awaitIdle(kv, "maintenance to become idle after the compaction");
        ManifestView mAfter = FlushOracles.fromStatus(idle, "after the compaction");
        CmpOracles.manifestAfter(mBefore, mAfter, inputs, outputId, "after the compaction");
        CmpOracles.counters(win.delta(idle, "compactionAttempts"), win.delta(idle, "compactionPublications"), win.delta(idle, "flushAttempts"),
                win.delta(idle, "flushPublications"), "after the compaction");
        List<Map<String, Object>> tables = SstPhase2Oracles.sstables(idle);
        c.expect(tables.size() == 1 && Long.valueOf(5).equals(tables.get(0).get("entryCount")),
                "the status must list the single output table with 5 entries, got " + tables);
        CmpOracles.memtablesEmpty(idle, "after the compaction");
        Set<String> lingering = CmpOracles.filesAfterPublication(mAfter, inputs, VolumeFiles.names(VolumeFiles.sstDir(volume)),
                VolumeFiles.names(VolumeFiles.tmpDir(volume)), "after the compaction");
        c.note("outputTableId", outputId);
        c.note("manifestAfter", mAfter.describe().toString());
        c.note("lingeringInputFilesRightAfter", lingering.size());
        c.oracle("CP1-CMP-001: the response names inputs " + inputs + " and ONE new output " + outputId + "; the manifest atomically replaced exactly them (generation "
                + mBefore.generation() + " -> " + mAfter.generation() + "), flushedThroughSequence stays " + mAfter.flushedThrough()
                + "; compactionAttempts and compactionPublications grew by exactly 1 (no flush counter moved)");
        readAll(c, kv, model, CMP001_KEYS, CMP001_SCANS, "right-after");
        c.oracle("CP1-CMP-001: immediately after the compaction every GET and SCAN equals the state before it");

        c.phase("PHYSICAL");
        c.kill(n1);
        Path copy = c.copyVolume(n1, "cmp001");
        FlushOracles.sameManifest(mAfter, FlushOracles.fromInspect(c.inspect().manifest(copy), "the inspected volume"), "the inspected volume");
        Set<String> lingeringAfterKill = CmpOracles.filesAfterPublication(mAfter, inputs, VolumeFiles.names(VolumeFiles.sstDir(copy)),
                VolumeFiles.names(VolumeFiles.tmpDir(copy)), "the stopped volume");
        Map<String, Object> inspected = c.inspect().sstable(copy, outputId, true);
        CmpOracles.outputTable(inspected, versions, "the compaction output " + outputId);
        CmpOracles.bloomHoldsEveryKey(bloomAnswers(copy, outputId, winners.keySet()), winners.keySet(), Set.of(), "the filter of the compaction output");
        c.oracle("CP1-CMP-001: the output table " + outputId + " (inspector) holds exactly one ordered record per key, each with the HIGHEST input sequence ("
                + winners.values().stream().map(p -> p.key() + "@" + p.sequence()).toList() + "), a valid new index and a filter that contains all " + winners.size() + " keys");

        c.phase("RESTART");
        ScenarioContext.TargetNode n2 = c.startNode(ONE_GENERATION, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        Map<String, Object> st2 = kv2.storageStatus();
        ManifestView m2r = FlushOracles.fromStatus(st2, "after the restart");
        CmpOracles.manifestUnchanged(mAfter, m2r, "after the restart");
        c.expect(stat(st2, "orphanFilesRemoved") == lingeringAfterKill.size(), "recovery removed " + stat(st2, "orphanFilesRemoved")
                + " orphan files, expected exactly the " + lingeringAfterKill.size() + " consumed inputs that lingered on the stopped volume");
        c.expect(stat(st2, "compactionPublications") == 0, "a restart must not publish a compaction");
        readAll(c, kv2, model, CMP001_KEYS, CMP001_SCANS, "after-restart");
        c.oracle("CP1-CMP-001: after SIGKILL and restart the manifest is the same (" + mAfter.tableIds() + ") and every GET/SCAN equals the state before the compaction");

        c.phase("REPEATED_COMPACTION");                        // varijacija: manje od dve tabele
        KvClient.Response again = kv2.compact(c.namedRequestId("compact-again"));
        CmpOracles.noOpResponse(again, "the repeated compaction over one table");
        Map<String, Object> idle2 = awaitIdle(kv2, "maintenance to become idle after the repeated compaction");
        CmpOracles.manifestUnchanged(mAfter, FlushOracles.fromStatus(idle2, "after the repeated compaction"), "after the repeated compaction");
        c.expect(stat(idle2, "compactionPublications") == 0, "a NO_OP compaction must not count as a publication");
        readAll(c, kv2, model, CMP001_KEYS, CMP001_SCANS, "after-noop");
        c.oracle("CP1-CMP-001 (variation): a repeated compaction over one table is NO_OP, the manifest and the state do not change");
    }

    // ================================================================================================================
    // CP1-CMP-002
    // ================================================================================================================

    private static final List<String> CMP002_KEYS = List.of("alpha", "beta", "ghost");
    private static final List<String[]> CMP002_SCANS = List.of(new String[] {"a", "zzzz", "100"}, new String[] {"alpha", "gamma", "100"},
            new String[] {"ghost", "ghosu", "100"}, new String[] {"beta", "zzzz", "1"});

    /**
     * T1 {@code alpha=A1, beta=B1}; kasnija T2 sa {@code DELETE(alpha)}, {@code DELETE(ghost)} (nikad upisan) i {@code PUT(beta,B2)} (redosled
     * ovih triju mutacija iz seed-a). Pre compaction-a alpha/ghost su odsutni, beta je B2. Posle compaction-a: tačno tri zapisa u izlazu (tombstone
     * zapisi alpha i ghost sa najvećim rednim brojem, beta=B2), oba tombstone ključa u Bloom filteru, tombstone nije prazan PUT; GET/SCAN isti; ista
     * provera posle 1..2 restarta (broj iz seed-a), uključujući fizički izlaz posle svakog (tombstone se ne čisti ni pri oporavku).
     */
    static void cp1Cmp002(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        List<byte[]> used = new ArrayList<>();
        ScenarioContext.TargetNode n1 = c.startNode(ONE_GENERATION, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();
        ManifestView m0 = FlushOracles.fromStatus(kv.storageStatus(), "the clean node");
        c.expect(m0.tableIds().isEmpty(), "the clean node must start without any SSTable, but the manifest references " + m0.tableIds());
        byte[] a1 = distinctValue(rnd, used);
        byte[] b1 = distinctValue(rnd, used);
        byte[] b2 = distinctValue(rnd, used);

        List<Planted> versions = new ArrayList<>();
        c.phase("TABLE_1");
        versions.add(confirmed(c, kv, "alpha", a1, "put-alpha-A1"));
        versions.add(confirmed(c, kv, "beta", b1, "put-beta-B1"));
        ManifestView m1 = flushAnother(c, kv, volume, m0, "flush-T1");
        c.phase("TABLE_2");
        List<String> order = new ArrayList<>(List.of("delete-alpha", "delete-ghost", "put-beta-B2"));
        for (int i = order.size() - 1; i > 0; i--) {                 // varijacija: redosled mutacija iz seed-a
            java.util.Collections.swap(order, i, rnd.nextInt(i + 1));
        }
        c.note("table2Order", order.toString());
        for (String op : order) {
            switch (op) {
                case "delete-alpha" -> versions.add(confirmed(c, kv, "alpha", null, op));
                case "delete-ghost" -> versions.add(confirmed(c, kv, "ghost", null, op));
                default -> versions.add(confirmed(c, kv, "beta", b2, op));
            }
        }
        ManifestView m2 = flushAnother(c, kv, volume, m1, "flush-T2");

        TreeMap<String, Planted> winners = CmpOracles.winners(versions);
        ReferenceModel model = CmpOracles.liveModel(winners);
        ReferenceModel spec = new ReferenceModel();                  // tačno stanje iz specifikacije, napisano nezavisno
        spec.put("beta", b2);
        c.expect(model.sameState(spec), "the winner-by-sequence model differs from the state the specification requires (only beta=B2)");
        c.expect(winners.get("alpha").tombstone() && winners.get("ghost").tombstone() && !winners.get("beta").tombstone(),
                "the planted winners must be tombstone alpha, tombstone ghost and the value of beta");
        Map<String, Object> before = kv.storageStatus();
        ManifestView mBefore = FlushOracles.fromStatus(before, "before the compaction");
        FlushOracles.sameManifest(m2, mBefore, "before the compaction");
        CmpOracles.memtablesEmpty(before, "before the compaction");
        Set<Long> inputs = new TreeSet<>(mBefore.tableIds());
        readAll(c, kv, model, CMP002_KEYS, CMP002_SCANS, "before");
        c.oracle("CP1-CMP-002: before the compaction alpha and ghost are NOT_FOUND, beta=B2 and every scan holds only beta (T1 " + m1.tableIds() + ", T2 -> " + inputs + ")");

        c.phase("COMPACTION");
        StatsWindow win = StatsWindow.open(kv);
        String rid = c.namedRequestId("compact");
        KvClient.Response resp = kv.compact(rid);
        long outputId = CmpOracles.publishedResponse(resp, inputs, mBefore, "the manual compaction");
        Map<String, Object> idle = awaitIdle(kv, "maintenance to become idle after the compaction");
        ManifestView mAfter = FlushOracles.fromStatus(idle, "after the compaction");
        CmpOracles.manifestAfter(mBefore, mAfter, inputs, outputId, "after the compaction");
        CmpOracles.counters(win.delta(idle, "compactionAttempts"), win.delta(idle, "compactionPublications"), win.delta(idle, "flushAttempts"),
                win.delta(idle, "flushPublications"), "after the compaction");
        List<Map<String, Object>> tables = SstPhase2Oracles.sstables(idle);
        c.expect(tables.size() == 1 && Long.valueOf(3).equals(tables.get(0).get("entryCount")),
                "the status must list the single output table with 3 entries (two tombstones and beta), got " + tables);
        readAll(c, kv, model, CMP002_KEYS, CMP002_SCANS, "after-compaction");
        c.note("outputTableId", outputId);
        c.oracle("CP1-CMP-002: the compaction of " + inputs + " published table " + outputId + " with 3 entries; alpha and ghost stay NOT_FOUND, beta=B2");

        int restarts = 1 + rnd.nextInt(2);
        c.note("restarts", restarts);
        ScenarioContext.TargetNode node = n1;
        KvClient current = kv;
        Set<String> tombstoneKeys = Set.of("alpha", "ghost");
        for (int i = 0; i <= restarts; i++) {
            String label = i == 0 ? "after the compaction" : "after restart " + i;
            c.phase("PHYSICAL(" + i + ")");
            c.kill(node);
            Path copy = c.copyVolume(node, "cmp002-" + i);
            FlushOracles.sameManifest(mAfter, FlushOracles.fromInspect(c.inspect().manifest(copy), label), label);
            Map<String, Object> inspected = c.inspect().sstable(copy, outputId, true);
            CmpOracles.outputTable(inspected, versions, "the compaction output " + outputId + " " + label);
            TreeMap<String, SstOracles.Physical> physical = SstOracles.recordsFromInspect(inspected, "the compaction output " + label);
            c.expect(physical.size() == 3 && physical.get("alpha").tombstone() && physical.get("ghost").tombstone() && !physical.get("beta").tombstone(),
                    label + ": the output must keep tombstone alpha, tombstone ghost and the value beta, got " + physical);
            CmpOracles.bloomHoldsEveryKey(bloomAnswers(copy, outputId, winners.keySet()), winners.keySet(), tombstoneKeys, "the filter of the compaction output " + label);
            c.oracle("CP1-CMP-002: " + label + " the output physically keeps the tombstones of alpha (sequence " + winners.get("alpha").sequence() + ") and ghost ("
                    + winners.get("ghost").sequence() + ") with the highest sequence, they are real tombstones (not empty PUTs), the filter contains alpha, ghost and beta, and the record count is three");
            if (i == restarts) {
                break;
            }
            c.phase("RESTART(" + (i + 1) + ")");
            node = c.startNode(ONE_GENERATION, volume);
            current = node.client();
            c.awaitReady(node);
            ManifestView mr = FlushOracles.fromStatus(current.storageStatus(), "after restart " + (i + 1));
            CmpOracles.manifestUnchanged(mAfter, mr, "after restart " + (i + 1));
            readAll(c, current, model, CMP002_KEYS, CMP002_SCANS, "after-restart-" + (i + 1));
            c.oracle("CP1-CMP-002: after restart " + (i + 1) + " alpha and ghost stay NOT_FOUND, beta=B2, scans hold only beta");
        }
    }

    // ================================================================================================================
    // CP1-CMP-003
    // ================================================================================================================

    private static final List<String> CMP003_POOL = List.of("alpha", "beta", "delta", "epsilon", "gamma");

    /**
     * 2..3 preklopljene objavljene tabele (svaka sadrži ceo skup ključeva, jedan ključ je u poslednjoj tabeli obrisan); stari manifest {@code M}.
     * CRASH na {@code compaction.after-output-finalize.before-manifest} (filter {@code outputTableId} = sledeći ID iz statusa); zahtev nema odgovor.
     * Na kopiji zaustavljenog volumena: manifest je tačno {@code M}, svi ulazi su na disku, finalizovan izlaz postoji i važeći je, ali nije
     * referenciran. Oporavak: manifest {@code M}, svi ulazi živi, izlaz uklonjen kao orphan ({@code orphanFilesRemoved=1}), nijedno objavljivanje
     * compaction-a ({@code compactionPublications=0}), logički model nepromenjen. Dodaci: ponovni compaction posle oporavka objavljuje izlaz sa
     * ID-jem iznad napuštenog, a drugi restart daje isti manifest i isto stanje.
     */
    static void cp1Cmp003(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        List<byte[]> used = new ArrayList<>();
        ScenarioContext.TargetNode n1 = c.startNode(ONE_GENERATION, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();
        ManifestView m = FlushOracles.fromStatus(kv.storageStatus(), "the clean node");
        c.expect(m.tableIds().isEmpty(), "the clean node must start without any SSTable, but the manifest references " + m.tableIds());
        int tableCount = 2 + rnd.nextInt(2);
        int poolSize = 3 + rnd.nextInt(3);
        List<String> pool = new ArrayList<>(CMP003_POOL.subList(0, poolSize));
        String deleted = pool.get(rnd.nextInt(pool.size()));
        c.note("tables", tableCount);
        c.note("keys", pool.toString());
        List<Planted> versions = new ArrayList<>();
        for (int t = 1; t <= tableCount; t++) {
            c.phase("TABLE_" + t);
            for (String key : pool) {
                boolean del = t == tableCount && key.equals(deleted);
                versions.add(confirmed(c, kv, key, del ? null : distinctValue(rnd, used), "t" + t + (del ? "-delete-" : "-put-") + key));
            }
            m = flushAnother(c, kv, volume, m, "flush-T" + t);
        }
        TreeMap<String, Planted> winners = CmpOracles.winners(versions);
        ReferenceModel model = CmpOracles.liveModel(winners);
        c.expect(model.get(deleted) == null && model.size() == pool.size() - 1, "the planted state must hold every key but the deleted " + deleted);
        List<String[]> scans = List.of(new String[] {"a", "zzzz", "100"}, new String[] {"beta", "gamma", "100"});
        List<String> readKeys = new ArrayList<>(pool);
        readKeys.add("omega");

        Map<String, Object> before = kv.storageStatus();
        ManifestView mOld = FlushOracles.fromStatus(before, "before the compaction");
        FlushOracles.sameManifest(m, mOld, "before the compaction");
        CmpOracles.memtablesEmpty(before, "before the compaction");
        Set<Long> inputs = new TreeSet<>(mOld.tableIds());
        long outputId = mOld.nextTableId();
        c.expect(inputs.size() == tableCount, "the setup must publish " + tableCount + " tables, got " + inputs);
        c.note("manifestM", mOld.describe().toString());
        c.note("reservedOutputTableId", outputId);
        readAll(c, kv, model, readKeys, scans, "before");
        c.oracle("CP1-CMP-003: " + tableCount + " overlapping published tables " + inputs + " (every key has " + tableCount + " versions), manifest M generation " + mOld.generation()
                + ", the logical model is read back exactly");

        c.phase("CRASH");
        FailpointClient fp = c.failpoints(n1);
        fp.arm(c.failpointToken("cmp003-crash"), FailpointClient.Rule.crash(AFTER_FINALIZE_HOOK).filter("outputTableId", Long.valueOf(outputId)));
        KvClient.Attempt attempt = kv.tryCompact(c.namedRequestId("compact"));
        FlushOracles.noResponse(attempt, "the manual compaction at " + AFTER_FINALIZE_HOOK);
        c.awaitCrash(n1, BUDGET_MS, attempt);
        CmpOracles.hookReached(Files.readString(n1.child().logFile(), StandardCharsets.UTF_8), AFTER_FINALIZE_HOOK, outputId);
        c.oracle("CP1-CMP-003: the process stopped on its own at " + AFTER_FINALIZE_HOOK + " (outputTableId " + outputId + "); the compaction request got no answer");

        c.phase("PRE_RECOVERY_INSPECT");
        Path copy = c.copyVolume(n1, "pre-recovery");
        Set<String> sstPre = VolumeFiles.names(VolumeFiles.sstDir(copy));
        CmpOracles.crashedBeforeManifest(mOld, FlushOracles.fromInspect(c.inspect().manifest(copy), "pre-recovery"), sstPre,
                VolumeFiles.names(VolumeFiles.tmpDir(copy)), outputId, "pre-recovery");
        CmpOracles.outputTable(c.inspect().sstable(copy, outputId, true), versions, "the finalized, unpublished output " + outputId);
        c.note("orphanFile", VolumeFiles.sstName(outputId));
        c.oracle("CP1-CMP-003: on the stopped volume the authoritative manifest is exactly M, every input " + mOld.files() + " is still on disk, and the finalized output "
                + VolumeFiles.sstName(outputId) + " is a complete valid file that no manifest references");

        c.phase("RECOVERY");
        ScenarioContext.TargetNode n2 = c.startNode(ONE_GENERATION, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        Await.until("recovery to remove the unpublished output", BUDGET_MS, () -> {
            Set<String> sst = VolumeFiles.names(VolumeFiles.sstDir(volume));
            return sst.equals(mOld.files()) ? Await.Polled.done(sst) : Await.Polled.pending("sst files " + sst);
        });
        Map<String, Object> st2 = awaitIdle(kv2, "maintenance to become idle after the recovery");
        CmpOracles.recoveredAfterCrash(mOld, FlushOracles.fromStatus(st2, "after the recovery"), VolumeFiles.names(VolumeFiles.sstDir(volume)),
                VolumeFiles.names(VolumeFiles.tmpDir(volume)), outputId, st2, "after the recovery");
        readAll(c, kv2, model, readKeys, scans, "after-recovery");
        c.oracle("CP1-CMP-003: recovery chose the unchanged manifest M (generation " + mOld.generation() + ", tables " + mOld.tableIds() + "), kept every input, removed the finalized output as an "
                + "orphan (orphanFilesRemoved=1), published no compaction (compactionPublications=0) and the logical model is exactly the state before the compaction");

        c.phase("RETRY");                                       // dodatak: novi pokušaj posle oporavka
        ManifestView mRecovered = FlushOracles.fromStatus(st2, "after the recovery");
        StatsWindow win = StatsWindow.open(kv2);
        KvClient.Response retry = kv2.compact(c.namedRequestId("compact-retry"));
        long retryId = CmpOracles.publishedResponse(retry, inputs, mRecovered, "the retried compaction");
        CmpOracles.retryAfterRecovery(outputId, retryId, "the retried compaction");
        Map<String, Object> idle = awaitIdle(kv2, "maintenance to become idle after the retried compaction");
        ManifestView mDone = FlushOracles.fromStatus(idle, "after the retried compaction");
        CmpOracles.manifestAfter(mRecovered, mDone, inputs, retryId, "after the retried compaction");
        CmpOracles.counters(win.delta(idle, "compactionAttempts"), win.delta(idle, "compactionPublications"), win.delta(idle, "flushAttempts"),
                win.delta(idle, "flushPublications"), "after the retried compaction");
        readAll(c, kv2, model, readKeys, scans, "after-retry");
        c.oracle("CP1-CMP-003 (addition): the retried compaction is a new publication with output " + retryId + " above the abandoned " + outputId + " and the state is unchanged");

        c.phase("SECOND_RESTART");
        c.kill(n2);
        Path copy2 = c.copyVolume(n2, "second-restart");
        FlushOracles.sameManifest(mDone, FlushOracles.fromInspect(c.inspect().manifest(copy2), "second restart volume"), "second restart volume");
        CmpOracles.outputTable(c.inspect().sstable(copy2, retryId, true), versions, "the retried compaction output " + retryId);
        ScenarioContext.TargetNode n3 = c.startNode(ONE_GENERATION, volume);
        c.awaitReady(n3);
        CmpOracles.manifestUnchanged(mDone, FlushOracles.fromStatus(n3.client().storageStatus(), "second restart"), "second restart");
        readAll(c, n3.client(), model, readKeys, scans, "post-2nd");
        c.oracle("CP1-CMP-003 (addition): a second restart gives the same manifest and the same logical state");
    }

    // ================================================================================================================
    // CP1-CMP-004
    // ================================================================================================================

    private static final String AFTER_PUBLISH_HOOK = "compaction.after-manifest-publish.before-input-delete";
    private static final String AFTER_SELECTION_HOOK = "compaction.after-selection.before-output";

    /**
     * 2..3 preklopljene objavljene tabele (svaka sadrži ceo skup ključeva, jedan ključ je u poslednjoj tabeli obrisan, pa tombstone mora ostati);
     * CRASH na {@code compaction.after-manifest-publish.before-input-delete} (filter {@code outputTableId}). Zaustavljen volumen (kopija): manifest
     * je NOV ({@code M - ulazi + izlaz}), nijedan izabrani ulaz nije u njemu, svi ulazi su još na disku, izlaz je važeća tabela sa pobednicima.
     * Restart 1: isti nov manifest, model pre compaction-a, ulazi nikad u živom skupu (proverava se pri svakom ispitivanju dok se čiste), čišćenje
     * se čeka ({@link Await#until}); restart 2: isti manifest, isti model, nijedan orphan. High-water je nepromenjen u svakoj tački.
     */
    static void cp1Cmp004(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        List<byte[]> used = new ArrayList<>();
        ScenarioContext.TargetNode n1 = c.startNode(ONE_GENERATION, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();
        ManifestView m = FlushOracles.fromStatus(kv.storageStatus(), "the clean node");
        c.expect(m.tableIds().isEmpty(), "the clean node must start without any SSTable, but the manifest references " + m.tableIds());
        int tableCount = 2 + rnd.nextInt(2);
        int poolSize = 3 + rnd.nextInt(3);
        List<String> pool = new ArrayList<>(CMP003_POOL.subList(0, poolSize));
        String deleted = pool.get(rnd.nextInt(pool.size()));
        c.note("tables", tableCount);
        c.note("keys", pool.toString());
        c.note("deletedKey", deleted);
        List<Planted> versions = new ArrayList<>();
        for (int t = 1; t <= tableCount; t++) {
            c.phase("TABLE_" + t);
            for (String key : pool) {
                boolean del = t == tableCount && key.equals(deleted);
                versions.add(confirmed(c, kv, key, del ? null : distinctValue(rnd, used), "t" + t + (del ? "-delete-" : "-put-") + key));
            }
            m = flushAnother(c, kv, volume, m, "flush-T" + t);
        }
        TreeMap<String, Planted> winners = CmpOracles.winners(versions);
        ReferenceModel model = CmpOracles.liveModel(winners);
        c.expect(model.get(deleted) == null && model.size() == pool.size() - 1, "the planted state must hold every key but the deleted " + deleted);
        List<String[]> scans = List.of(new String[] {"a", "zzzz", "100"}, new String[] {"beta", "gamma", "100"});
        List<String> readKeys = new ArrayList<>(pool);
        readKeys.add("omega");

        Map<String, Object> before = kv.storageStatus();
        ManifestView mOld = FlushOracles.fromStatus(before, "before the compaction");
        FlushOracles.sameManifest(m, mOld, "before the compaction");
        CmpOracles.memtablesEmpty(before, "before the compaction");
        Set<Long> inputs = new TreeSet<>(mOld.tableIds());
        long outputId = mOld.nextTableId();
        c.expect(inputs.size() == tableCount, "the setup must publish " + tableCount + " tables, got " + inputs);
        c.note("manifestBefore", mOld.describe().toString());
        c.note("reservedOutputTableId", outputId);
        readAll(c, kv, model, readKeys, scans, "before");
        c.oracle("CP1-CMP-004: " + tableCount + " overlapping published tables " + inputs + " (every key has " + tableCount + " versions, " + deleted
                + " ends as a tombstone), the logical model is read back exactly");

        c.phase("CRASH");
        FailpointClient fp = c.failpoints(n1);
        fp.arm(c.failpointToken("cmp004-crash"), FailpointClient.Rule.crash(AFTER_PUBLISH_HOOK).filter("outputTableId", Long.valueOf(outputId)));
        KvClient.Attempt attempt = kv.tryCompact(c.namedRequestId("compact"));
        FlushOracles.noResponse(attempt, "the manual compaction at " + AFTER_PUBLISH_HOOK);
        c.awaitCrash(n1, BUDGET_MS, attempt);
        CmpOracles.hookReached(Files.readString(n1.child().logFile(), StandardCharsets.UTF_8), AFTER_PUBLISH_HOOK, outputId);
        c.oracle("CP1-CMP-004: the process stopped on its own at " + AFTER_PUBLISH_HOOK + " (outputTableId " + outputId + "); the compaction request got no answer");

        c.phase("PRE_RECOVERY_INSPECT");
        Path copy = c.copyVolume(n1, "pre-recovery");
        Set<String> sstPre = VolumeFiles.names(VolumeFiles.sstDir(copy));
        ManifestView mNew = FlushOracles.fromInspect(c.inspect().manifest(copy), "pre-recovery");
        CmpPhase2Oracles.crashedAfterManifest(mOld, mNew, inputs, outputId, sstPre, VolumeFiles.names(VolumeFiles.tmpDir(copy)), "pre-recovery");
        Map<String, Object> inspectedOut = c.inspect().sstable(copy, outputId, true);
        CmpOracles.outputTable(inspectedOut, versions, "the published output " + outputId + " before recovery");
        Set<String> lingeringPre = new TreeSet<>(sstPre);
        lingeringPre.removeAll(mNew.files());
        c.note("manifestNew", mNew.describe().toString());
        c.note("orphanInputFiles", lingeringPre.toString());
        c.oracle("CP1-CMP-004: on the stopped volume the NEW manifest (generation " + mOld.generation() + " -> " + mNew.generation() + ") references only the output " + outputId
                + " and none of the inputs " + inputs + "; the high-water mark is unchanged (" + mNew.flushedThrough() + "); the inputs " + lingeringPre
                + " still lie on disk as files no manifest names");

        c.phase("RECOVERY_1");
        ScenarioContext.TargetNode n2 = c.startNode(ONE_GENERATION, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        Map<String, Object> st2 = kv2.storageStatus();
        CmpPhase2Oracles.recoveredWithNewManifest(mNew, FlushOracles.fromStatus(st2, "after the first restart"), inputs, st2, "after the first restart");
        readAll(c, kv2, model, readKeys, scans, "restart1");
        c.oracle("CP1-CMP-004: after the first restart the authoritative manifest is the new one (tables " + mNew.tableIds() + "), no consumed input is in the live set, "
                + "compactionPublications=0 and every GET/SCAN equals the state before the compaction (one visible version per key, tombstone of " + deleted + " kept)");

        c.phase("CLEANUP");
        Map<String, Object> clean = Await.until("the consumed inputs to be cleaned up as orphans", BUDGET_MS, () -> {
            Map<String, Object> st = kv2.storageStatus();
            ManifestView live = FlushOracles.fromStatus(st, "while the orphans are cleaned");
            CmpPhase2Oracles.liveSetExcludesInputs(live, st, inputs, "while the orphans are cleaned");
            FlushOracles.sameManifest(mNew, live, "while the orphans are cleaned");
            Set<String> sst = VolumeFiles.names(VolumeFiles.sstDir(volume));
            if (!sst.containsAll(mNew.files())) {
                throw new ScenarioFailure("while the orphans are cleaned the referenced output is missing on disk: " + sst);
            }
            return sst.equals(mNew.files()) ? Await.Polled.done(st) : Await.Polled.pending("sst files " + sst);
        });
        CmpPhase2Oracles.cleanedUp(mNew, VolumeFiles.names(VolumeFiles.sstDir(volume)), VolumeFiles.names(VolumeFiles.tmpDir(volume)), "after the cleanup");
        CmpPhase2Oracles.orphansRemoved(clean, lingeringPre.size(), "after the cleanup");
        readAll(c, kv2, model, readKeys, scans, "cleaned");
        c.oracle("CP1-CMP-004: the old inputs were removed as orphans (orphanFilesRemoved=" + lingeringPre.size() + ") and were in no live set at any observation; "
                + "the state is unchanged after the cleanup");

        c.phase("PHYSICAL");
        c.kill(n2);
        Path copy2 = c.copyVolume(n2, "after-cleanup");
        FlushOracles.sameManifest(mNew, FlushOracles.fromInspect(c.inspect().manifest(copy2), "after the cleanup"), "after the cleanup");
        CmpOracles.outputTable(c.inspect().sstable(copy2, outputId, true), versions, "the output " + outputId + " after the cleanup");
        CmpOracles.bloomHoldsEveryKey(bloomAnswers(copy2, outputId, winners.keySet()), winners.keySet(), Set.of(deleted), "the filter of the output after the cleanup");
        c.oracle("CP1-CMP-004: the output is a complete valid table: one ordered record per key with the highest sequence, the tombstone of " + deleted
                + " kept and present in the filter");

        c.phase("RECOVERY_2");
        ScenarioContext.TargetNode n3 = c.startNode(ONE_GENERATION, volume);
        c.awaitReady(n3);
        Map<String, Object> st3 = n3.client().storageStatus();
        ManifestView m3 = FlushOracles.fromStatus(st3, "after the second restart");
        CmpPhase2Oracles.liveSetExcludesInputs(m3, st3, inputs, "after the second restart");
        FlushOracles.sameManifest(mNew, m3, "after the second restart");
        CmpPhase2Oracles.orphansRemoved(st3, 0, "after the second restart");
        c.expect(stat(st3, "compactionPublications") == 0, "a restart must not publish a compaction");
        CmpPhase2Oracles.cleanedUp(mNew, VolumeFiles.names(VolumeFiles.sstDir(volume)), VolumeFiles.names(VolumeFiles.tmpDir(volume)), "after the second restart");
        readAll(c, n3.client(), model, readKeys, scans, "restart2");
        c.oracle("CP1-CMP-004: after the second restart the manifest, the file set and the logical model are the same; the old versions never came back");
    }

    // ================================================================================================================
    // CP1-CMP-005
    // ================================================================================================================

    private static final String NEWCOMER = "newcomer";

    /**
     * Trka flush-a i izbora ulaza. Postavka: 2..3 objavljene preklopljene tabele U FIKSTURI SA RAZILAŽENJEM (tabela sa najnižim ID-jem nosi najviše redne
     * brojeve: zamena identiteta na zaustavljenom volumenu, {@link CmpFixture}), pa {@code PUT(newcomer,N)} u aktivnoj MemTable bez flush-a.
     * {@code PAUSE} (jedno aktiviranje) na {@code compaction.after-selection.before-output} (filter {@code outputTableId}); izabrani ulazi iz statusa;
     * ručni flush se šalje sa niti uloge {@code flusher} dok je compaction pauziran i njegov završetak se NE zahteva; oslobađanje; dozvoljeni ishodi
     * (blokiran do oslobađanja, objavljuje dok je pauziran, 409 pa uspešan ponovni pokušaj); konačni manifest = izlaz + flush tabela. Logički model posle
     * trke i posle restarta = unija stanja pre compaction-a i {@code newcomer=N}.
     */
    static void cp1Cmp005(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        List<byte[]> used = new ArrayList<>();
        ScenarioContext.TargetNode n1 = c.startNode(ONE_GENERATION, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();
        ManifestView m = FlushOracles.fromStatus(kv.storageStatus(), "the clean node");
        c.expect(m.tableIds().isEmpty(), "the clean node must start without any SSTable, but the manifest references " + m.tableIds());
        int tableCount = 2 + rnd.nextInt(2);
        int poolSize = 3 + rnd.nextInt(3);
        List<String> pool = new ArrayList<>(CMP003_POOL.subList(0, poolSize));
        String deleted = pool.get(rnd.nextInt(pool.size()));
        byte[] newcomerValue = distinctValue(rnd, used);
        c.note("tables", tableCount);
        c.note("keys", pool.toString());
        c.note("deletedKey", deleted);
        List<Planted> versions = new ArrayList<>();
        for (int t = 1; t <= tableCount; t++) {
            c.phase("TABLE_" + t);
            for (String key : pool) {
                boolean del = t == tableCount && key.equals(deleted);
                versions.add(confirmed(c, kv, key, del ? null : distinctValue(rnd, used), "t" + t + (del ? "-delete-" : "-put-") + key));
            }
            m = flushAnother(c, kv, volume, m, "flush-T" + t);
        }

        c.phase("DIVERGE_IDS_AND_SEQUENCES");
        List<Long> ids = new ArrayList<>(m.tableIds());
        long lowest = ids.get(0);
        long highest = ids.get(ids.size() - 1);
        c.kill(n1);
        CmpFixture.swapTableContents(volume, lowest, highest, c.trace());
        c.note("swappedContentsOfTables", lowest + "<->" + highest);

        c.phase("RESTART_OVER_FIXTURE");
        ScenarioContext.TargetNode n2 = c.startNode(ONE_GENERATION, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        TreeMap<String, Planted> winners = CmpOracles.winners(versions);
        ReferenceModel model = CmpOracles.liveModel(winners);
        c.expect(model.get(deleted) == null && model.size() == pool.size() - 1, "the planted state must hold every key but the deleted " + deleted);
        List<String[]> scans = List.of(new String[] {"a", "zzzz", "100"}, new String[] {"beta", "gamma", "100"});
        List<String> readKeys = new ArrayList<>(pool);
        readKeys.add(NEWCOMER);
        readKeys.add("omega");
        Map<String, Object> st0 = kv2.storageStatus();
        FlushOracles.sameManifest(m, FlushOracles.fromStatus(st0, "after the restart over the fixture"), "after the restart over the fixture");
        CmpOracles.memtablesEmpty(st0, "after the restart over the fixture");
        CmpPhase2Oracles.fixtureDiverges(SstPhase2Oracles.sstables(st0), "the fixture " + ids);
        readAll(c, kv2, model, readKeys, scans, "fixture");
        c.oracle("CP1-CMP-005: the published tables " + ids + " have DIVERGING ID and sequence order (table " + lowest + " holds the highest sequences, table " + highest
                + " the lowest); every GET/SCAN still equals the model derived from the highest sequence per key (never from table order or table ID)");

        c.phase("NEWCOMER");
        Planted newcomer = confirmed(c, kv2, NEWCOMER, newcomerValue, "put-newcomer");
        List<Planted> withNewcomer = new ArrayList<>(versions);
        withNewcomer.add(newcomer);
        ReferenceModel union = CmpOracles.liveModel(CmpOracles.winners(withNewcomer));
        Map<String, Object> before = kv2.storageStatus();
        ManifestView mBefore = FlushOracles.fromStatus(before, "before the compaction");
        FlushOracles.sameManifest(m, mBefore, "before the compaction (the newcomer must stay in the MemTable)");
        Map<String, Object> active = obj(before.get("activeMemtable"), "activeMemtable");
        c.expect(Long.valueOf(1).equals(active.get("entryCount")) && before.get("immutableMemtable") == null,
                "the newcomer must be the single entry of the active MemTable and no flush may have run, got " + active + " / " + before.get("immutableMemtable"));
        Set<Long> published = new TreeSet<>(mBefore.tableIds());
        long outputId = mBefore.nextTableId();
        c.note("newcomerSequence", newcomer.sequence());
        c.note("manifestBefore", mBefore.describe().toString());
        c.note("reservedOutputTableId", outputId);
        c.oracle("CP1-CMP-005: " + published + " are published and PUT(" + NEWCOMER + ",N) with sequence " + newcomer.sequence() + " sits in the active MemTable (no flush)");

        c.phase("PAUSED_COMPACTION");
        StatsWindow win = StatsWindow.open(kv2);
        FailpointClient fp = c.failpoints(n2);
        String pause = c.failpointToken("cmp005-pause");
        fp.arm(pause, FailpointClient.Rule.pause(AFTER_SELECTION_HOOK).filter("outputTableId", Long.valueOf(outputId)));   // maxTriggers = 1: jedno aktiviranje
        String compactRid = c.namedRequestId("compact");
        ScenarioTask<KvClient.Attempt> compactor = c.spawn("compactor", () -> kv2.tryCompact(compactRid));
        fp.awaitState(pause, "TRIGGERED", BUDGET_MS);
        Set<Long> selected = CmpPhase2Oracles.pausedSelection(kv2.storageStatus(), published, "while the compaction is paused");
        c.note("selectedInputTableIds", selected.toString());
        c.oracle("CP1-CMP-005: the compaction is paused after its selection (TRIGGERED, outputTableId " + outputId + "); it selected exactly the inputs " + selected);

        c.phase("FLUSH_DURING_PAUSE");
        String flushRid = c.namedRequestId("flush");
        CountDownLatch dispatched = new CountDownLatch(1);
        ScenarioTask<KvClient.Attempt> flusher = c.spawn("flusher", () -> {
            dispatched.countDown();
            return kv2.tryFlush(flushRid);
        });
        c.expect(dispatched.await(BUDGET_MS, TimeUnit.MILLISECONDS), "the flush call was not dispatched within " + BUDGET_MS + " ms");
        int[] polls = {0};
        Await.until("the dispatched flush call to be observed in flight beside the paused compaction", BUDGET_MS, () -> {
            Map<String, Object> st = kv2.storageStatus();
            Map<String, Object> mt = obj(st.get("maintenance"), "maintenance");
            if (!"COMPACTION".equals(mt.get("operation"))) {
                return Await.Polled.done(st);                 // flush objavio dok je compaction pauziran, ili compaction završen: obe su dozvoljene
            }
            return ++polls[0] >= 3 ? Await.Polled.done(st) : Await.Polled.pending("flush dispatched, observation " + polls[0]);
        });
        boolean answeredWhilePaused = flusher.isDone();
        c.note("flushAnsweredWhilePaused", answeredWhilePaused);
        c.oracle("CP1-CMP-005: the manual flush was dispatched while the compaction was paused (its completion is not demanded yet; answered while paused: " + answeredWhilePaused + ")");

        c.phase("RELEASE");
        fp.release(pause);
        KvClient.Attempt compactAttempt = compactor.await(BUDGET_MS);
        c.expect(compactAttempt.response() != null, "the released compaction produced no response (" + compactAttempt.failure() + "): deadlock or lost operation");
        KvClient.Response compaction = compactAttempt.response();
        KvClient.Attempt flushAttempt = flusher.await(BUDGET_MS);
        c.expect(flushAttempt.response() != null, "the flush produced no response after the compaction was released (" + flushAttempt.failure() + "): deadlock or lost operation");
        KvClient.Response firstFlush = flushAttempt.response();
        KvClient.Response retry = null;
        if (firstFlush.status() == 409) {                    // dokumentovani konflikt: obavezan ponovni pokušaj kad se aktivni poziv održavanja završi
            awaitIdle(kv2, "the active maintenance call to finish before the refused flush is retried");
            retry = kv2.flush(c.namedRequestId("flush-retry"));
        }
        CmpPhase2Oracles.FlushOutcome outcome = CmpPhase2Oracles.classifyFlush(firstFlush, retry, answeredWhilePaused, newcomer.sequence(), "the manual flush");
        List<Long> flushIds = CmpPhase2Oracles.publishedFlushIds(retry != null ? retry : firstFlush);
        long compactionOutput = CmpPhase2Oracles.compactionResponseInRace(compaction, selected, mBefore, "the released compaction");
        c.expect(compactionOutput == outputId, "the compaction output is " + compactionOutput + ", the reserved ID was " + outputId);
        c.note("flushOutcome", outcome.name());
        c.note("flushTableIds", flushIds.toString());
        boolean compactionFirst = num(compaction.field("manifestGeneration"), "manifestGeneration") == mBefore.generation() + 1;
        c.note("publicationOrder", compactionFirst ? "COMPACTION_THEN_FLUSH" : "FLUSH_THEN_COMPACTION");
        c.oracle("CP1-CMP-005: both operations succeeded without deadlock; flush outcome " + outcome + ", publication order "
                + (compactionFirst ? "compaction then flush" : "flush then compaction (rebase)") + ", compaction output " + compactionOutput + ", flush table(s) " + flushIds);

        c.phase("FINAL_STATE");
        Map<String, Object> idle = awaitIdle(kv2, "maintenance to become idle after the race");
        ManifestView mAfter = FlushOracles.fromStatus(idle, "after the race");
        CmpPhase2Oracles.raceManifest(mBefore, selected, compactionOutput, flushIds, newcomer.sequence(), mAfter, "after the race");
        CmpPhase2Oracles.raceCounters(win.delta(idle, "compactionPublications"), win.delta(idle, "flushPublications"), "after the race");
        Set<String> lingering = CmpOracles.filesAfterPublication(mAfter, selected, VolumeFiles.names(VolumeFiles.sstDir(volume)),
                VolumeFiles.names(VolumeFiles.tmpDir(volume)), "after the race");
        c.note("manifestAfter", mAfter.describe().toString());
        readAll(c, kv2, union, readKeys, scans, "union");
        c.oracle("CP1-CMP-005: the final manifest " + mAfter.tableIds() + " references the compaction output " + compactionOutput + " and the flush table(s) " + flushIds
                + ", none of the selected inputs " + selected + " (each replaced exactly once), generation " + mBefore.generation() + " -> " + mAfter.generation()
                + ", high-water " + mAfter.flushedThrough() + "; every GET/SCAN equals the state before the compaction plus " + NEWCOMER + "=N");

        c.phase("PHYSICAL");
        c.kill(n2);
        Path copy = c.copyVolume(n2, "cmp005");
        FlushOracles.sameManifest(mAfter, FlushOracles.fromInspect(c.inspect().manifest(copy), "the inspected volume"), "the inspected volume");
        CmpPhase2Oracles.outputOverDivergentFixture(c.inspect().sstable(copy, compactionOutput, true), versions, "the compaction output " + compactionOutput);
        Map<Long, TreeMap<String, SstOracles.Physical>> records = new LinkedHashMap<>();
        for (long id : mAfter.tableIds()) {
            records.put(id, SstOracles.recordsFromInspect(c.inspect().sstable(copy, id, true), "table " + id));
        }
        CmpPhase2Oracles.newcomerExactlyOnce(records, NEWCOMER, newcomer.sequence(), newcomerValue.length, new TreeSet<>(flushIds), "after the race");
        c.oracle("CP1-CMP-005: the compaction output holds one record per key with the HIGHEST sequence although the input IDs and sequences diverge (no stale or resurrected version), "
                + "and " + NEWCOMER + " is stored exactly once, in the flush table");

        c.phase("RESTART");
        ScenarioContext.TargetNode n3 = c.startNode(ONE_GENERATION, volume);
        KvClient kv3 = n3.client();
        c.awaitReady(n3);
        Map<String, Object> st3 = kv3.storageStatus();
        CmpOracles.manifestUnchanged(mAfter, FlushOracles.fromStatus(st3, "after the restart"), "after the restart");
        CmpPhase2Oracles.orphansRemoved(st3, VolumeFiles.orphanCount(VolumeFiles.names(VolumeFiles.sstDir(copy)), mAfter.files()), "after the restart");
        c.expect(stat(st3, "compactionPublications") == 0, "a restart must not publish a compaction");
        readAll(c, kv3, union, readKeys, scans, "restart");
        c.oracle("CP1-CMP-005: after SIGKILL and restart the manifest is the same (" + mAfter.tableIds() + ") and the state is the union of the state before the compaction and "
                + NEWCOMER + "=N (lingering consumed inputs on the stopped volume: " + lingering.size() + ")");
    }
}
