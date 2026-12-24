package dlsm.engine;

import static dlsm.engine.SSTableTestSupport.del;
import static dlsm.engine.SSTableTestSupport.install;
import static dlsm.engine.SSTableTestSupport.manifestOf;
import static dlsm.engine.SSTableTestSupport.put;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Compaction protokol (odeljak 20): izbor i okidač (20.1), pravilo spajanja (20.2), redosled objavljivanja (20.3),
 * primer (20.4), ishodi pada (20.5). Štiti I3, I4, I5, I6, I8, I9.
 */
class CompactionTest extends CompactionTestSupport {

    // Imenovane tačke nosi FailpointRegistry (odeljak 26); šav DurableIo ih više ne poznaje.
    private static final String AFTER_SELECTION = Failpoints.COMPACTION_AFTER_SELECTION_BEFORE_OUTPUT;
    private static final String AFTER_FINALIZE = Failpoints.COMPACTION_AFTER_OUTPUT_FINALIZE_BEFORE_MANIFEST;
    private static final String AFTER_PUBLISH = Failpoints.COMPACTION_AFTER_MANIFEST_PUBLISH_BEFORE_INPUT_DELETE;

    private DataLayout initialized(Path root) throws Exception {
        Engine.open(EngineConfig.of(root)).close();
        return new DataLayout(root);
    }

    private static void publish(DataLayout layout, long generation, long nextTableId, long flushed, SSTableMeta... t)
            throws Exception {
        Files.writeString(layout.manifest(), manifestOf(generation, nextTableId, flushed, t).toJson());
    }

    // ---------- 20.4: razrađen primer ----------

    @Test
    void theWorkedExampleOfSection204KeepsTheTombstoneAndTheHighestSequence() throws Exception {
        DataLayout layout = initialized(dataDir);
        SSTableMeta t4 = install(layout, 4, put("alpha", 10, "A"), put("beta", 11, "B"));
        SSTableMeta t7 = install(layout, 7, del("alpha", 18), put("gamma", 19, "G"));
        publish(layout, 1, 8, 19, t4, t7);
        Engine engine = open();
        Map<String, String> before = contents(engine);
        assertEquals(Map.of("beta", "B", "gamma", "G"), before, "alpha is hidden by its tombstone");

        Engine.CompactionResult r = engine.compact();

        assertTrue(r.published());
        assertEquals(List.of(4L, 7L), r.inputTableIds());
        assertEquals(OptionalLong.of(8), r.outputTableId());
        List<SSTable> tables = engine.tablesForTests();
        assertEquals(1, tables.size());
        List<String> records = drain(tables.get(0).all()).stream().map(CompactionTestSupport::show).toList();
        assertEquals(List.of("alpha@18=DELETE", "beta@11=B", "gamma@19=G"), records,
                "the tombstone is kept (I8), the highest sequence wins per key");
        assertEquals(3, tables.get(0).meta().entryCount(), "entryCount counts the physical tombstone");
        assertEquals(before, contents(engine));
        assertEquals(java.util.Optional.empty(), engine.get("alpha"));
        assertEquals(List.of(sstNames(8).get(0)), names(layout.sstDir()), "the replaced inputs are deleted");
    }

    // ---------- 20.2: pobednik je redni broj, ne ID i ne starost fajla ----------

    @Test
    void theWinnerIsTheHighestSequenceNeverTheTableIdNorTheAgeOfTheFile() throws Exception {
        for (boolean newerInLowerId : new boolean[] {true, false}) {
            Path root = dataDir.resolve(newerInLowerId ? "low" : "high");
            DataLayout layout = initialized(root);
            SSTableMeta lowId = install(layout, 3, newerInLowerId ? put("k", 50, "NEW") : put("k", 20, "OLD"),
                    put("z", 2, "Z"));
            SSTableMeta highId = install(layout, 9, put("a", 1, "A"),
                    newerInLowerId ? put("k", 20, "OLD") : put("k", 50, "NEW"));
            // starost fajla suprotna od redosleda brojeva: fajl sa pobedničkim zapisom je STARIJI
            Path newerData = layout.sstFile(newerInLowerId ? 3 : 9);
            Path olderData = layout.sstFile(newerInLowerId ? 9 : 3);
            Files.setLastModifiedTime(newerData, FileTime.fromMillis(1_000_000_000L));
            Files.setLastModifiedTime(olderData, FileTime.fromMillis(2_000_000_000L));
            publish(layout, 1, 10, 50, lowId, highId);
            Engine engine = open(cfgAt(root));
            assertEquals("NEW", str(engine.get("k")), "before: lowId=" + newerInLowerId);

            engine.compact();

            List<InternalRecord> out = drain(engine.tablesForTests().get(0).all());
            assertEquals(List.of("a@1=A", "k@50=NEW", "z@2=Z"), out.stream().map(CompactionTestSupport::show).toList());
            assertEquals("NEW", str(engine.get("k")), "after: lowId=" + newerInLowerId);
            engine.close();
            Engine restarted = open(cfgAt(root));
            assertEquals("NEW", str(restarted.get("k")), "restart: lowId=" + newerInLowerId);
        }
    }

    @Test
    void theMergeKeepsOneRecordPerKeyAscendingAndEveryTombstone() {
        List<Iterator<InternalRecord>> sources = List.of(
                List.of(put("b", 5, "b5"), put("d", 1, "d1"), del("f", 9)).iterator(),
                List.of(put("a", 2, "a2"), del("b", 7), put("f", 3, "f3")).iterator(),
                List.of(put("a", 8, "a8"), put("c", 4, "c4")).iterator());
        List<String> merged = drain(new CompactionMerge(sources)).stream().map(CompactionTestSupport::show).toList();
        assertEquals(List.of("a@8=a8", "b@7=DELETE", "c@4=c4", "d@1=d1", "f@9=DELETE"), merged);
    }

    @Test
    void aDuplicateSequenceFailsTheMergeExplicitly() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new CompactionMerge(List.of(
                List.of(put("k", 5, "x")).iterator(), List.of(put("k", 5, "y")).iterator())));
        assertTrue(e.getMessage().contains("same sequence"));
    }

    // ---------- 20.2: Bloom filter dimenzionisan prema stvarnom broju jedinstvenih ključeva ----------

    @Test
    void theOutputBloomFilterIsSizedForTheExactNumberOfDistinctKeys() throws Exception {
        DataLayout layout = initialized(dataDir);
        List<InternalRecord> a = new ArrayList<>();
        List<InternalRecord> c = new ArrayList<>();
        List<InternalRecord> d = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            a.add(put(String.format("key%03d", i), 1 + i, "a"));
            c.add(put(String.format("key%03d", i + 40), 200 + i, "c"));   // preklapanje 60 ključeva sa prvom
            d.add(del(String.format("key%03d", i + 80), 400 + i));        // preklapanje 60 ključeva sa drugom
        }
        SSTableMeta t1 = install(layout, 1, a.toArray(new InternalRecord[0]));
        SSTableMeta t2 = install(layout, 2, c.toArray(new InternalRecord[0]));
        SSTableMeta t3 = install(layout, 3, d.toArray(new InternalRecord[0]));
        publish(layout, 1, 4, 499, t1, t2, t3);
        long sum = t1.entryCount() + t2.entryCount() + t3.entryCount();
        Engine engine = open();

        engine.compact();

        SSTable out = engine.tablesForTests().get(0);
        long distinct = 180;                      // key000..key179
        assertEquals(distinct, out.meta().entryCount());
        assertTrue(sum > distinct, "the sum of the inputs would have oversized the filter");
        byte[] bytes = Files.readAllBytes(out.path());
        SSTableFormat.Footer f = SSTableTestSupport.footerOf(bytes);
        long expectedBloomLength = BloomFilter.REGION_OVERHEAD + (BloomFilter.bitCountFor(distinct) + 7) / 8;
        assertEquals(expectedBloomLength, f.bloomLength(), "m = max(64, 10 * n) for the real n");
    }

    // ---------- 20.1: ručni compaction ----------

    @Test
    void aManualCompactionOfExactlyTwoTablesWorksAndFewerThanTwoIsNoOp() throws Exception {
        Engine engine = open();
        Engine.CompactionResult none = engine.compact();
        assertFalse(none.published());
        assertEquals(List.of(), none.inputTableIds());
        assertEquals(OptionalLong.empty(), none.outputTableId());

        engine.put("a", b("1"));
        engine.flush();
        long generation = engine.manifestForTests().generation();
        Engine.CompactionResult one = engine.compact();
        assertFalse(one.published(), "one table is below the minimum of two");
        assertEquals(generation, engine.manifestForTests().generation(), "no manifest is published for a NO_OP");
        assertEquals(sstNames(1), names(new DataLayout(dataDir).sstDir()));

        engine.put("a", b("2"));
        engine.put("b", b("3"));
        engine.flush();
        assertEquals(2, engine.status().sstableIds().size());
        Engine.CompactionResult two = engine.compact();
        assertTrue(two.published());
        assertEquals(List.of(1L, 2L), two.inputTableIds());
        assertEquals(OptionalLong.of(3), two.outputTableId());
        assertEquals(List.of(3L), engine.status().sstableIds());
        assertEquals(Map.of("a", "2", "b", "3"), contents(engine));
        assertEquals(1, engine.status().maintenance().compactionsPublished());
        assertEquals(0, engine.status().maintenance().compactionFailures());
    }

    // ---------- 20.1: automatski okidač ----------

    private EngineConfig autoConfig(Path dir, int threshold) {
        return cfgAt(dir).withAutoFlush(true).withCompactionThreshold(threshold);
    }

    @Test
    void threeTablesDoNotTriggerAndTheFourthDoes() throws Exception {
        Engine engine = open(autoConfig(dataDir, 4));
        for (int i = 1; i <= 3; i++) {
            engine.put("k" + i, b("v" + i));
            engine.flush();
        }
        Thread.sleep(300);
        EngineStatus.Maintenance m = engine.status().maintenance();
        assertEquals(3, engine.status().sstableIds().size());
        assertEquals(0, m.compactionsPublished());
        assertFalse(m.compactionQueued());
        assertFalse(m.compactionRunning());
        assertEquals(0, engine.autoCompactionsScheduledForTests(), "three tables never queue a compaction");

        engine.put("k4", b("v4"));
        engine.flush();

        assertTrue(await(() -> engine.status().maintenance().compactionsPublished() == 1, 10_000));
        assertEquals(1, engine.status().sstableIds().size());
        assertEquals(1, engine.autoCompactionsScheduledForTests());
        assertEquals(Map.of("k1", "v1", "k2", "v2", "k3", "v3", "k4", "v4"), contents(engine));
    }

    @Test
    void theThresholdIsConfigurableAndDefaultsToFour() {
        assertEquals(4, EngineConfig.of(dataDir).compactionThreshold());
        assertEquals(2, EngineConfig.of(dataDir).withCompactionThreshold(2).compactionThreshold());
        assertThrows(IllegalArgumentException.class, () -> EngineConfig.of(dataDir).withCompactionThreshold(1));
    }

    @Test
    void afterRecoveryOnlyOneCompactionIsQueuedAndAPendingFlushRunsBeforeIt() throws Exception {
        Engine first = open();
        buildFourTables(first);
        first.put("late", b("L"));      // ostaje samo u WAL-u: posle restarta je oporavljena nepromenljiva generacija
        first.close();

        FaultIo io = new FaultIo();
        io.pauseOn = "forceFile:sst-tmp";     // oporavljeni flush stoji dok držimo održavanje
        Engine engine = open(autoConfig(dataDir, 4), io);
        assertTrue(io.reached.await(10, java.util.concurrent.TimeUnit.SECONDS), "the recovered flush runs first");

        EngineStatus.Maintenance waiting = engine.status().maintenance();
        assertTrue(waiting.compactionQueued(), "four tables after recovery queue exactly one compaction");
        assertFalse(waiting.compactionRunning());
        assertEquals(1, engine.autoCompactionsScheduledForTests());

        io.release.countDown();
        assertTrue(await(() -> engine.status().maintenance().compactionsPublished() == 1, 10_000));
        assertTrue(await(() -> !engine.status().maintenance().compactionRunning(), 10_000));

        assertEquals(1, engine.autoCompactionsScheduledForTests(), "the publication of the flush did not queue a second one");
        assertEquals(1, engine.status().sstableIds().size(), "the flushed table was compacted together with the four");
        int flushPublish = io.calls.indexOf("move:manifest");
        int compactionStart = io.calls.lastIndexOf("move:sst");   // izlaz compaction-a je poslednje preimenovanje SSTable
        assertTrue(flushPublish >= 0 && flushPublish < compactionStart,
                "a flush that waits goes before the compaction: " + io.calls);
        Map<String, String> expected = new LinkedHashMap<>(Map.of("alpha", "A4", "beta", "B3", "epsilon", "E1"));
        expected.put("late", "L");
        assertEquals(new java.util.TreeMap<>(expected), new java.util.TreeMap<>(contents(engine)));
    }

    @Test
    void afterTheJobTheTriggerIsCheckedAgainAndAnUnrelatedTableSurvivesTheReplacement() throws Exception {
        FaultIo io = new FaultIo();
        FailpointRegistry fp = FailpointRegistry.enabled();
        // Broji dolaske na prvu tačku compaction-a (hits se broje i kad pravilo nikad ne aktivira).
        fp.arm("count", FailpointRegistry.Rule.of(AFTER_SELECTION, FailpointAction.RETURN_ERROR).afterHits(1_000_000));
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Engine[] holder = new Engine[1];
        AtomicInteger sstDirForces = new AtomicInteger();
        io.beforeCall = (n, label) -> {
            // treće force-ovanje sst/ je završetak izlaza compaction-a (prva dva su flush-evi): tabela je već preimenovana
            if (label.equals("forceDir:sst") && sstDirForces.incrementAndGet() == 3 && done.compareAndSet(false, true)) {
                try {          // preklopljeni flush: objavljuje tabelu koju compaction nije izabrao (isti thread: brava je reentrantna)
                    holder[0].put("late", b("L"));
                    holder[0].flush();
                } catch (Throwable t) {
                    error.set(t);
                }
            }
        };
        Engine engine = open(autoConfig(dataDir, 2), io, fp);
        holder[0] = engine;
        engine.put("a", b("1"));
        engine.flush();
        engine.put("b", b("2"));
        engine.flush();            // dve tabele: okidač

        assertTrue(await(() -> engine.status().maintenance().compactionsPublished() == 2
                && !engine.status().maintenance().compactionRunning()
                && !engine.status().maintenance().compactionQueued(), 15_000), "the second compaction follows the first");
        assertEquals(null, error.get());
        assertEquals(2, engine.autoCompactionsScheduledForTests(), "exactly one more job after the first one ended");
        assertEquals(1, engine.status().sstableIds().size());
        assertEquals(Map.of("a", "1", "b", "2", "late", "L"), contents(engine));
        assertEquals(engine.status().flushedThroughSequence(), 3, "compaction preserved the high-water mark of the flush");
        // tabela koju je flush objavio dok je compaction gradio izlaz nije izgubljena: bila je u manifestu posle prvog posla
        assertEquals(2, fp.state("count").hits(), "two compaction jobs reached the first named point");
    }

    // ---------- 20.3: redosled objavljivanja ----------

    @Test
    void compactionRunsTheTenStepsInTheDocumentedDurabilityOrder() throws Exception {
        FaultIo io = new FaultIo();
        Engine engine = open(config(), io);
        Map<String, String> model = buildFourTables(engine);
        DataLayout layout = new DataLayout(dataDir);
        io.calls.clear();
        List<String> observed = new ArrayList<>();
        // Stanje diska se posmatra neposredno pre poziva koji sledi imenovanu tačku (same tačke: FailpointTest i
        // CRASH snimci ispod); redosled objavljivanja je ovde nepromenjen.
        io.beforeCall = (n, label) -> {
            try {
                if (label.equals("forceFile:sst-tmp")) {
                    observed.add("selection: output exists=" + Files.exists(layout.sstFile(5))
                            + " manifestTables=" + ManifestStore.load(layout).sstables().size());
                } else if (label.equals("forceFile:manifest-tmp")) {
                    observed.add("finalized: output exists=" + Files.exists(layout.sstFile(5))
                            + " manifestTables=" + ManifestStore.load(layout).sstables().size()
                            + " inputs=" + names(layout.sstDir()).size());
                } else if (label.equals("forceDir:lsm")) {
                    observed.add("published: manifestTables=" + ManifestStore.load(layout).sstables().size()
                            + " inputs=" + names(layout.sstDir()).size());
                }
            } catch (IOException e) {
                observed.add("error " + e);
            }
        };

        engine.compact();

        assertEquals(List.of("forceFile:sst-tmp", "move:sst", "forceDir:sst",
                "forceFile:manifest-tmp", "move:manifest", "forceDir:lsm", "forceDir:sst"), io.calls);
        assertEquals(List.of("selection: output exists=false manifestTables=4",
                "finalized: output exists=true manifestTables=4 inputs=5",
                "published: manifestTables=1 inputs=5"), observed,
                "the inputs are still on disk when the manifest is already durable, and removed only afterwards");
        assertEquals(sstNames(5), names(layout.sstDir()));
        assertEquals(model, contents(engine));
    }

    @Test
    void compactionNeverMovesTheHighWaterMarkAndInteractsCorrectlyWithFlush() throws Exception {
        Engine engine = open();
        buildFourTables(engine);
        engine.put("late", b("L"));              // samo u memoriji: iznad praga
        long h = engine.status().flushedThroughSequence();
        long generation = engine.manifestForTests().generation();
        long nextSequence = engine.nextSequence();

        Engine.CompactionResult r = engine.compact();

        assertEquals(h, engine.status().flushedThroughSequence(), "compaction never moves flushedThroughSequence");
        assertEquals(h, r.flushedThroughSequence());
        assertEquals(generation + 1, engine.manifestForTests().generation());
        assertEquals(6, engine.manifestForTests().nextTableId(), "the output id 5 is reserved");
        assertEquals(nextSequence, engine.nextSequence());
        assertEquals("L", str(engine.get("late")), "the unflushed record stays served from memory");

        engine.flush();                           // flush posle compaction-a
        assertEquals(List.of(5L, 6L), engine.status().sstableIds());
        assertEquals(nextSequence - 1, engine.status().flushedThroughSequence(), "the flush moves it through 'late'");
        Engine.CompactionResult again = engine.compact();   // compaction posle flush-a
        assertEquals(List.of(5L, 6L), again.inputTableIds());
        assertEquals(nextSequence - 1, engine.status().flushedThroughSequence(), "still the flush's mark");
        Map<String, String> expected = new LinkedHashMap<>(Map.of("alpha", "A4", "beta", "B3", "epsilon", "E1"));
        expected.put("late", "L");
        String before = fingerprint(engine, UNIVERSE);
        engine.close();
        Engine restarted = open();
        assertEquals(before, fingerprint(restarted, UNIVERSE));
        assertEquals(new java.util.TreeMap<>(expected), new java.util.TreeMap<>(contents(restarted)));
    }

    // ---------- 20.5: pad u svakoj od tri tačke ----------

    @Test
    void recoveryAfterACrashAtEachNamedPointGivesTheAuthoritativeStateAndCleansOrphans() throws Exception {
        String[] points = {AFTER_SELECTION, AFTER_FINALIZE, AFTER_PUBLISH};
        for (String point : points) {
            Path live = dataDir.resolve("live-" + point);
            Path image = dataDir.resolve("image-" + point);
            CrashSim crash = new CrashSim(live, image);       // snimak diska TAČNO na imenovanoj tački
            FailpointRegistry fp = FailpointRegistry.enabled(crash);
            Engine engine = open(cfgAt(live), fp);
            Map<String, String> model = buildFourTables(engine);
            fp.arm("crash", FailpointRegistry.Rule.of(point, FailpointAction.CRASH));
            assertThrows(SimulatedCrash.class, engine::compact, point);
            assertEquals(point, crash.crashedAt);
            engine.close();

            DataLayout il = new DataLayout(image);
            boolean afterManifest = point.equals(AFTER_PUBLISH);
            if (point.equals(AFTER_FINALIZE)) {
                assertEquals(sstNames(1, 2, 3, 4, 5), names(il.sstDir()), point + ": the final output is an orphan before recovery");
            } else if (afterManifest) {
                assertEquals(sstNames(1, 2, 3, 4, 5), names(il.sstDir()), point + ": the inputs are orphans before recovery");
            }

            for (int pass = 1; pass <= 2; pass++) {            // druga provera: oporavak je idempotentan (I6)
                Engine recovered = open(cfgAt(image));
                String where = point + " recovery #" + pass;
                assertEquals(afterManifest ? List.of(5L) : List.of(1L, 2L, 3L, 4L), recovered.status().sstableIds(), where);
                assertEquals(afterManifest ? sstNames(5) : sstNames(1, 2, 3, 4), names(il.sstDir()), where + ": orphans are removed");
                assertEquals(List.of(), names(il.tmpDir()), where);
                assertEquals(model, contents(recovered), where + ": SCAN");
                Map<String, String> gets = getAll(recovered, UNIVERSE);
                Map<String, String> expectedGets = new java.util.TreeMap<>();
                UNIVERSE.forEach(k -> expectedGets.put(k, model.get(k)));
                assertEquals(expectedGets, gets, where + ": GET");
                recovered.close();
            }
        }
    }

    // ---------- 20.5: greške ----------

    @Test
    void aFailureBeforeThePublicationLeavesTheOldSetAuthoritativeAndTheEngineServing() throws Exception {
        List<String> failing = List.of(AFTER_SELECTION, "forceFile:sst-tmp", "move:sst", "forceDir:sst", AFTER_FINALIZE,
                "forceFile:manifest-tmp", "move:manifest");
        for (String label : failing) {
            boolean point = label.startsWith("compaction.");      // imenovana tačka (registar) ili poziv skladišta (FaultIo)
            Path dir = dataDir.resolve("fail-" + label.replace(':', '_'));
            FaultIo io = new FaultIo();
            FailpointRegistry fp = FailpointRegistry.enabled();
            Engine engine = open(cfgAt(dir), io, fp);
            Map<String, String> model = buildFourTables(engine);
            DataLayout layout = new DataLayout(dir);
            long generation = engine.manifestForTests().generation();
            if (point) {
                fp.arm("fail", FailpointRegistry.Rule.of(label, FailpointAction.RETURN_ERROR));
            } else {
                io.failOn = label::equals;
            }

            CompactionFailedException e = assertThrows(CompactionFailedException.class, engine::compact, label);
            assertTrue(point ? e.getCause() instanceof FailpointException : e.getCause() instanceof IOException, label + ": " + e.getCause());

            EngineStatus st = engine.status();
            assertFalse(st.failed(), label + ": not fatal");
            assertEquals(EngineState.SERVING, st.state(), label);
            assertEquals(1, st.maintenance().compactionFailures(), label);
            assertTrue(st.maintenance().lastCompactionError().isPresent(), label);
            assertEquals(0, st.maintenance().compactionsPublished(), label);
            assertFalse(st.maintenance().compactionRunning(), label);
            assertEquals(generation, engine.manifestForTests().generation(), label);
            assertEquals(sstNames(1, 2, 3, 4), names(layout.sstDir()), label + ": the output (temporary and final) is removed");
            assertEquals(List.of(), names(layout.tmpDir()), label);
            assertEquals(model, contents(engine), label + ": nothing is lost or hidden");
            engine.put("after", b("ok"));                 // engine i dalje prima mutacije

            io.failOn = x -> false;
            assertTrue(engine.compact().published(), label + ": a retry succeeds");
            assertTrue(engine.status().maintenance().lastCompactionError().isEmpty(), label + ": cleared by success");
            assertEquals(1, engine.status().maintenance().compactionFailures(), label + ": the counter keeps history");
            Map<String, String> expected = new LinkedHashMap<>(model);
            expected.put("after", "ok");
            assertEquals(new java.util.TreeMap<>(expected), new java.util.TreeMap<>(contents(engine)), label);
            engine.close();
        }
    }

    @Test
    void anAmbiguousManifestPublicationFailsTheEngineAndDeletesNeitherOutputNorInputs() throws Exception {
        FaultIo io = new FaultIo();
        Engine engine = open(config(), io);
        Map<String, String> model = buildFourTables(engine);
        DataLayout layout = new DataLayout(dataDir);
        io.failOn = "forceDir:lsm"::equals;       // preimenovanje manifesta je prošlo, force lsm/ nije

        assertThrows(EngineFailedException.class, engine::compact);

        assertTrue(engine.status().failed());
        assertEquals(EngineState.FAILED, engine.status().state());
        assertEquals(4, engine.manifestForTests().generation(), "the in-memory view is not swapped");
        assertEquals(sstNames(1, 2, 3, 4, 5), names(layout.sstDir()), "neither the output nor the inputs are deleted");
        assertEquals(0, engine.status().maintenance().compactionsPublished());
        assertEquals(model, contents(engine), "reads stay allowed in FAILED");
        assertThrows(EngineFailedException.class, () -> engine.put("x", b("y")));
        assertThrows(EngineFailedException.class, engine::compact);
        engine.close();

        Engine recovered = open();                // nov manifest je trajan: izlaz je merodavan, ulazi su orphan
        assertEquals(List.of(5L), recovered.status().sstableIds());
        assertEquals(sstNames(5), names(layout.sstDir()));
        assertEquals(model, contents(recovered));
    }

    @Test
    void aFailureWhileDeletingTheInputsOrForcingTheDirectoryAfterPublicationIsOnlyHarmless() throws Exception {
        for (String failing : List.of(AFTER_PUBLISH, "forceDir:sst")) {
            boolean point = failing.equals(AFTER_PUBLISH);
            Path dir = dataDir.resolve("harmless-" + failing.replace(':', '_'));
            FaultIo io = new FaultIo();
            FailpointRegistry fp = FailpointRegistry.enabled();
            Engine engine = open(cfgAt(dir), io, fp);
            Map<String, String> model = buildFourTables(engine);
            DataLayout layout = new DataLayout(dir);
            AtomicBoolean armed = new AtomicBoolean();
            io.beforeCall = (n, label) -> {
                if (label.equals("forceDir:lsm")) {
                    armed.set(true);                  // "forceDir:sst" ima i ranije pojavljivanje (finalizacija izlaza)
                }
            };
            if (point) {
                fp.arm("fail", FailpointRegistry.Rule.of(AFTER_PUBLISH, FailpointAction.RETURN_ERROR));
            } else {
                io.failOn = label -> label.equals(failing) && armed.get();
            }

            Engine.CompactionResult r = engine.compact();

            assertTrue(r.published(), failing + ": the manifest is already authoritative");
            assertFalse(engine.status().failed(), failing);
            assertEquals(1, engine.status().maintenance().compactionsPublished(), failing);
            assertEquals(0, engine.status().maintenance().compactionFailures(), failing);
            assertEquals(model, contents(engine), failing);
            engine.close();
            Engine recovered = open(cfgAt(dir));      // oporavak ih tretira kao orphan (postojeće čišćenje, bez izmene)
            assertEquals(sstNames(5), names(layout.sstDir()), failing + ": leftover inputs are cleaned at startup");
            assertEquals(model, contents(recovered), failing);
        }
    }

    // ---------- 20.3 korak 6: revalidacija ----------

    @Test
    void anOutputWhoseInputsWereReplacedMeanwhileIsDiscardedAsAnOrphan() throws Exception {
        FaultIo io = new FaultIo();
        Engine[] holder = new Engine[1];
        AtomicBoolean nested = new AtomicBoolean();
        AtomicReference<Engine.CompactionResult> inner = new AtomicReference<>();
        Engine engine = open(config(), io);
        holder[0] = engine;
        Map<String, String> model = buildFourTables(engine);
        DataLayout layout = new DataLayout(dataDir);
        io.beforeCall = (n, label) -> {
            // prvi forceDir:sst posle izgradnje tabela je završetak izlaza compaction-a: izlaz je već preimenovan
            if (label.equals("forceDir:sst") && nested.compareAndSet(false, true)) {
                inner.set(holder[0].compact());       // drugi compaction objavi zamenu ulaza pre prvog (isti thread)
            }
        };

        CompactionFailedException e = assertThrows(CompactionFailedException.class, engine::compact);

        assertNotNull(inner.get());
        assertTrue(inner.get().published());
        assertTrue(e.getMessage().contains("no longer published as selected"), e.getMessage());
        assertEquals(List.of(6L), engine.status().sstableIds(), "only the inner compaction's output is published");
        assertEquals(sstNames(6), names(layout.sstDir()), "the rejected output (table 5) is gone");
        assertEquals(model, contents(engine));
        assertFalse(engine.status().failed());
    }
}
