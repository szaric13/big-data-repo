package dlsm.engine;

import static dlsm.engine.FailpointAction.CRASH;
import static dlsm.engine.FailpointAction.IO_ERROR;
import static dlsm.engine.FailpointAction.PAUSE;
import static dlsm.engine.FailpointAction.RETURN_ERROR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import dlsm.engine.FailpointRegistry.Status;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Registar failpoint-a (CP1 26, Project_Info 21): katalog, pravila, stanja, brave i pravilo "onemogućen = bez uticaja". */
class FailpointRegistryTest extends EngineTestSupport {

    /** Sva imena iz odeljka 26.1, prepisana iz specifikacije (nezavisno od {@link Failpoints}). */
    static final List<String> SPEC_NAMES = List.of(
            "wal.before-append", "wal.after-record-prefix", "wal.after-append.before-sync",
            "wal.after-sync.before-memtable", "memtable.after-apply.before-response",
            "rotation.after-new-wal-sync.before-switch", "rotation.after-switch.before-flush",
            "scan.after-snapshot.before-merge",
            "sstable.after-write.before-sync", "sstable.after-sync.before-rename",
            "sstable.after-rename.before-directory-sync",
            "manifest.after-temp-sync.before-rename", "manifest.after-rename.before-directory-sync",
            "flush.after-sstable-finalize.before-manifest", "flush.after-manifest-publish.before-wal-delete",
            "compaction.after-selection.before-output", "compaction.after-output-finalize.before-manifest",
            "compaction.after-manifest-publish.before-input-delete",
            "recovery.after-manifest-load", "recovery.after-wal-tail-truncate",
            "recovery.after-wal-replay.before-ready");

    /** Tabela "Obavezna IO_ERROR mapiranja" iz odeljka 26.1. */
    static final Set<String> SPEC_IO_ERROR = Set.of(
            "wal.before-append", "wal.after-record-prefix", "wal.after-append.before-sync",
            "sstable.after-write.before-sync", "sstable.after-sync.before-rename",
            "sstable.after-rename.before-directory-sync",
            "manifest.after-temp-sync.before-rename", "manifest.after-rename.before-directory-sync");

    private static Rule rule(String name, FailpointAction action) {
        return Rule.of(name, action);
    }

    // ---------- katalog ----------

    @Test
    void theCatalogListsEveryNameOfSection261EachWithPauseAndCrash() {
        List<FailpointRegistry.CatalogEntry> catalog = FailpointRegistry.enabled().catalog();
        assertEquals(SPEC_NAMES.size(), catalog.size(), "the specification lists " + SPEC_NAMES.size() + " names");
        assertEquals(new TreeSet<>(SPEC_NAMES), catalog.stream().map(FailpointRegistry.CatalogEntry::name)
                .collect(Collectors.toCollection(TreeSet::new)));
        for (FailpointRegistry.CatalogEntry e : catalog) {
            assertTrue(e.actions().contains(PAUSE) && e.actions().contains(CRASH), e.name());
        }
    }

    @Test
    void exactlyTheEightMappedBoundariesSupportIoError() {
        Set<String> withIo = FailpointRegistry.enabled().catalog().stream()
                .filter(e -> e.actions().contains(IO_ERROR)).map(FailpointRegistry.CatalogEntry::name)
                .collect(Collectors.toSet());
        assertEquals(8, withIo.size());
        assertEquals(SPEC_IO_ERROR, withIo);
    }

    @Test
    void theCatalogAlsoWorksOutsideTestMode() {
        assertEquals(SPEC_NAMES.size(), FailpointRegistry.DISABLED.catalog().size());
    }

    // ---------- testni režim ----------

    @Test
    void armIsRefusedOutsideTestModeAndNothingIsRegistered() throws Exception {
        Engine engine = open();          // javni put: config.testMode() == false
        assertFalse(engine.failpoints().isEnabled());
        assertThrows(FailpointsDisabledException.class,
                () -> engine.failpoints().arm("t", rule("wal.before-append", PAUSE)));
        assertEquals(Status.UNKNOWN, engine.failpoints().state("t").status());
    }

    @Test
    void testModeInTheConfigurationEnablesTheRegistryOfAnEngine() throws Exception {
        Engine engine = open(config().withTestMode(true));
        assertTrue(engine.failpoints().isEnabled());
        engine.failpoints().arm("t", rule("wal.before-append", PAUSE));
        assertEquals(Status.ARMED, engine.failpoints().state("t").status());
    }

    @Test
    void aDisabledFailpointHasNoEffectOnBehaviour() throws Exception {
        // 1) onemogućen registar; 2) omogućen, ali pravilo je uklonjeno; 3) omogućen i naoružano pravilo koje ne pogađa
        Engine plain = open(config());
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine armedThenRemoved = open(EngineConfig.of(dataDir.resolve("second")).withAutoFlush(false), fp);
        fp.arm("gone", rule("wal.after-sync.before-memtable", RETURN_ERROR));
        fp.disarm("gone");
        for (Engine e : List.of(plain, armedThenRemoved)) {
            e.put("k", b("v"));
            e.delete("x");
            assertEquals("v", new String(e.get("k").orElseThrow(), java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(1, e.scan("a", "z", 10).size());
            assertFalse(e.status().failed());
        }
    }

    @Test
    void theDisabledFastPathAllocatesNothing() {
        FailpointRegistry disabled = FailpointRegistry.DISABLED;
        com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long id = Thread.currentThread().getId();
        for (int i = 0; i < 200_000; i++) {      // zagrevanje
            disabled.hit(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, "r", Failpoints.KEY_SEQUENCE, i);
        }
        long before = mx.getThreadAllocatedBytes(id);
        for (int i = 0; i < 1_000_000; i++) {
            disabled.hit(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, "r", Failpoints.KEY_SEQUENCE, 100_000L + i);
            disabled.hit(Failpoints.SCAN_AFTER_SNAPSHOT_BEFORE_MERGE, "r");
        }
        long allocated = mx.getThreadAllocatedBytes(id) - before;
        assertTrue(allocated < 16_384, "2M disabled hook calls allocated " + allocated + " bytes");
    }

    @Test
    void anEnabledRegistryWithoutRulesForTheNameAllocatesNothingEither() {
        FailpointRegistry enabled = FailpointRegistry.enabled();
        enabled.arm("other", rule("recovery.after-manifest-load", PAUSE));
        com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long id = Thread.currentThread().getId();
        for (int i = 0; i < 200_000; i++) {
            enabled.hit(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, "r", Failpoints.KEY_SEQUENCE, i);
        }
        long before = mx.getThreadAllocatedBytes(id);
        for (int i = 0; i < 1_000_000; i++) {
            enabled.hit(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, "r", Failpoints.KEY_SEQUENCE, 100_000L + i);
        }
        assertTrue(mx.getThreadAllocatedBytes(id) - before < 16_384);
    }

    // ---------- validacija pravila ----------

    @Test
    void invalidRulesAreRejectedPreciselyAndRegisterNothing() {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Map<String, Rule> bad = new java.util.LinkedHashMap<>();
        bad.put("unknown name", rule("nope.nothing", PAUSE));
        bad.put("action not supported", rule("scan.after-snapshot.before-merge", IO_ERROR));
        bad.put("IO_ERROR on a non-storage hook", rule("wal.after-sync.before-memtable", IO_ERROR));
        bad.put("negative afterHits", rule("wal.before-append", PAUSE).afterHits(-1));
        bad.put("zero maxTriggers", rule("wal.before-append", PAUSE).maxTriggers(0));
        bad.put("zero pause timeout", rule("wal.before-append", PAUSE).pauseTimeoutMs(0));
        bad.put("filter value of an unsupported type", rule("wal.before-append", PAUSE).filter("requestId", new Object()));
        bad.put("unknown parameter", rule("wal.before-append", PAUSE).parameter("prefixBytes", 3));
        bad.put("prefixBytes zero", rule("wal.after-record-prefix", CRASH).parameter("prefixBytes", 0));
        bad.put("prefixBytes not a number", rule("wal.after-record-prefix", CRASH).parameter("prefixBytes", "x"));
        bad.put("empty error code", rule("wal.before-append", IO_ERROR).errorCode(""));
        for (Map.Entry<String, Rule> e : bad.entrySet()) {
            assertThrows(FailpointConfigException.class, () -> fp.arm("t", e.getValue()), e.getKey());
            assertEquals(Status.UNKNOWN, fp.state("t").status(), e.getKey());
        }
        assertThrows(FailpointConfigException.class, () -> fp.arm("bad token!", rule("wal.before-append", PAUSE)));
        assertThrows(FailpointConfigException.class, () -> fp.arm("", rule("wal.before-append", PAUSE)));
    }

    // ---------- semantika brojanja ----------

    private static void hitSequence(FailpointRegistry fp, long sequence, String requestId) {
        fp.hit(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, requestId, Failpoints.KEY_SEQUENCE, sequence);
    }

    @Test
    void afterHitsSkipsMatchingArrivalsAndMaxTriggersLimitsFiring() {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", RETURN_ERROR).afterHits(2).maxTriggers(2).errorCode("E"));

        hitSequence(fp, 1, null);                                  // dolazak 1 i 2: preskočeni
        hitSequence(fp, 2, null);
        assertEquals(Status.ARMED, fp.state("t").status());
        assertEquals(0, fp.state("t").triggers());
        FailpointException first = assertThrows(FailpointException.class, () -> hitSequence(fp, 3, null));
        assertEquals("E", first.errorCode());
        assertThrows(FailpointException.class, () -> hitSequence(fp, 4, null));
        hitSequence(fp, 5, null);                                  // iscrpljeno: nema uticaja

        FailpointRegistry.State s = fp.state("t");
        assertEquals(Status.EXHAUSTED, s.status());
        assertEquals(5, s.hits());
        assertEquals(2, s.triggers());
        assertEquals(2, s.afterHits());
        assertEquals(2, s.maxTriggers());
        assertEquals(RETURN_ERROR, s.action());
        assertEquals("wal.after-sync.before-memtable", s.name());
    }

    @Test
    void defaultsAreAfterHitsZeroAndASingleTrigger() {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", RETURN_ERROR));
        assertThrows(FailpointException.class, () -> hitSequence(fp, 1, null));
        hitSequence(fp, 2, null);
        assertEquals(Status.EXHAUSTED, fp.state("t").status());
        assertEquals(1, fp.state("t").triggers());
    }

    @Test
    void filtersCompareAgainstTheHookContextAndNonMatchingArrivalsAreNotCounted() {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", RETURN_ERROR).filter("requestId", "put-001")
                .filter("sequence", 7));

        hitSequence(fp, 7, "other");           // pogrešan requestId
        hitSequence(fp, 6, "put-001");         // pogrešan sequence
        hitSequence(fp, 7, null);              // bez requestId
        assertEquals(0, fp.state("t").hits(), "only matching arrivals count");
        assertThrows(FailpointException.class, () -> hitSequence(fp, 7, "put-001"));
        assertEquals(1, fp.state("t").hits());
    }

    @Test
    void numericFiltersAcceptIntegralDoublesAsParsedFromJson() {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", RETURN_ERROR).filter("sequence", 7.0));
        assertThrows(FailpointException.class, () -> hitSequence(fp, 7, null));
        assertThrows(FailpointConfigException.class,
                () -> fp.arm("u", rule("wal.after-sync.before-memtable", RETURN_ERROR).filter("sequence", 7.5)));
    }

    @Test
    void ioErrorThrowsAnInjectedIoExceptionAtAStorageHookWithTheConfiguredCode() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("manifest.after-temp-sync.before-rename", IO_ERROR).errorCode("DISK_GONE"));
        InjectedIoException e = assertThrows(InjectedIoException.class,
                () -> fp.hitIo(Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME, null,
                        Failpoints.KEY_MANIFEST_GENERATION, 3));
        assertInstanceOf(IOException.class, e);
        assertEquals("DISK_GONE", e.errorCode());
        assertEquals(Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME, e.failpointName());
    }

    @Test
    void theDefaultErrorCodesAreStable() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("io", rule("wal.before-append", IO_ERROR));
        fp.arm("ret", rule("wal.after-sync.before-memtable", RETURN_ERROR));
        assertEquals("INJECTED_IO_ERROR", assertThrows(InjectedIoException.class,
                () -> fp.hitIo(Failpoints.WAL_BEFORE_APPEND, null, Failpoints.KEY_WAL_SEGMENT_ID, 1)).errorCode());
        assertEquals("INJECTED_ERROR", assertThrows(FailpointException.class, () -> hitSequence(fp, 1, null)).errorCode());
    }

    @Test
    void armingTheSameTokenAgainReplacesTheRuleAndReleasesItsPause() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", PAUSE));
        CompletableFuture<Void> op = CompletableFuture.runAsync(() -> hitSequence(fp, 1, null));
        assertTrue(awaitStatus(fp, "t", Status.TRIGGERED, 10_000));

        fp.arm("t", rule("wal.after-sync.before-memtable", RETURN_ERROR));

        op.get(10, TimeUnit.SECONDS);                     // pauza starog pravila je oslobođena
        assertEquals(Status.ARMED, fp.state("t").status());
        assertEquals(0, fp.state("t").hits());
    }

    // ---------- PAUSE, release, disarm, clearAll ----------

    @Test
    void pauseBlocksOnlyTheOperationAtTheHookAndReleaseContinuesIt() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", PAUSE));
        CompletableFuture<Void> paused = CompletableFuture.runAsync(() -> hitSequence(fp, 1, null));
        assertTrue(awaitStatus(fp, "t", Status.TRIGGERED, 10_000), "TRIGGERED is the proof the hook was reached");
        assertFalse(paused.isDone(), "the operation at the hook is blocked");
        assertEquals(1, fp.state("t").paused());
        hitSequence(fp, 2, null);                          // druga operacija (maxTriggers=1) NIJE blokirana

        assertTrue(fp.release("t"));

        paused.get(10, TimeUnit.SECONDS);
        FailpointRegistry.State s = fp.state("t");
        assertEquals(Status.RELEASED, s.status());
        assertEquals(1, s.released());
        assertEquals(0, s.paused());
        assertFalse(fp.release("t"), "nothing left to release");
    }

    @Test
    void releaseContinuesExactlyOnePausedOperationOldestFirst() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", PAUSE).maxTriggers(2));
        CompletableFuture<Void> a = CompletableFuture.runAsync(() -> hitSequence(fp, 1, null));
        assertTrue(await(() -> fp.state("t").paused() == 1, 10_000));
        CompletableFuture<Void> c = CompletableFuture.runAsync(() -> hitSequence(fp, 2, null));
        assertTrue(await(() -> fp.state("t").paused() == 2, 10_000));

        assertTrue(fp.release("t"));
        a.get(10, TimeUnit.SECONDS);
        assertFalse(c.isDone(), "the second operation is still held");
        assertEquals(Status.TRIGGERED, fp.state("t").status());
        assertTrue(fp.release("t"));
        c.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aPauseThatReachesItsTimeoutContinuesWithADeterministicTimeoutErrorAndNeverBlocksForever() {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", PAUSE).pauseTimeoutMs(150));
        long start = System.nanoTime();

        FailpointTimeoutException e = assertThrows(FailpointTimeoutException.class, () -> hitSequence(fp, 1, null));

        assertEquals(FailpointTimeoutException.CODE, e.errorCode());
        assertEquals("wal.after-sync.before-memtable", e.failpointName());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 100);
        FailpointRegistry.State s = fp.state("t");
        assertEquals(Status.EXHAUSTED, s.status());
        assertEquals(1, s.timedOut());
        assertEquals(0, s.paused());
    }

    @Test
    void disarmRemovesTheRuleAndReleasesItsPausedOperation() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", PAUSE));
        CompletableFuture<Void> op = CompletableFuture.runAsync(() -> hitSequence(fp, 1, null));
        assertTrue(awaitStatus(fp, "t", Status.TRIGGERED, 10_000));

        assertTrue(fp.disarm("t"));

        op.get(10, TimeUnit.SECONDS);
        assertEquals(Status.UNKNOWN, fp.state("t").status());
        assertFalse(fp.disarm("t"));
        hitSequence(fp, 2, null);                          // bez uticaja
    }

    @Test
    void clearAllRemovesEveryRuleAndReleasesEveryPause() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("a", rule("wal.after-sync.before-memtable", PAUSE));
        fp.arm("b", rule("memtable.after-apply.before-response", PAUSE));
        CompletableFuture<Void> x = CompletableFuture.runAsync(() -> hitSequence(fp, 1, null));
        CompletableFuture<Void> y = CompletableFuture.runAsync(
                () -> fp.hit(Failpoints.MEMTABLE_AFTER_APPLY_BEFORE_RESPONSE, null, Failpoints.KEY_SEQUENCE, 1));
        assertTrue(awaitStatus(fp, "a", Status.TRIGGERED, 10_000));
        assertTrue(awaitStatus(fp, "b", Status.TRIGGERED, 10_000));

        fp.clearAll();

        x.get(10, TimeUnit.SECONDS);
        y.get(10, TimeUnit.SECONDS);
        assertEquals(Status.UNKNOWN, fp.state("a").status());
        assertEquals(Status.UNKNOWN, fp.state("b").status());
    }

    @Test
    void anInterruptedPausedOperationFailsDeterministicallyAndKeepsTheInterruptFlag() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", PAUSE));
        Throwable[] seen = new Throwable[1];
        boolean[] flag = new boolean[1];
        Thread t = new Thread(() -> {
            try {
                hitSequence(fp, 1, null);
            } catch (Throwable e) {
                seen[0] = e;
                flag[0] = Thread.currentThread().isInterrupted();
            }
        });
        t.start();
        assertTrue(awaitStatus(fp, "t", Status.TRIGGERED, 10_000));
        t.interrupt();
        t.join(10_000);
        assertNotNull(seen[0]);
        assertEquals("FAILPOINT_INTERRUPTED", ((FailpointException) seen[0]).errorCode());
        assertTrue(flag[0]);
        assertEquals(0, fp.state("t").paused());
    }

    @Test
    void crashCallsTheReplaceableCrasherAndNeverReturnsNormally() {
        String[] seen = new String[2];
        FailpointRegistry fp = FailpointRegistry.enabled((name, token) -> {
            seen[0] = name;
            seen[1] = token;                                  // crasher koji se (pogrešno) vrati
        });
        fp.arm("boom", rule("wal.after-sync.before-memtable", CRASH));

        assertThrows(IllegalStateException.class, () -> hitSequence(fp, 1, null));

        assertEquals("wal.after-sync.before-memtable", seen[0]);
        assertEquals("boom", seen[1]);
        assertEquals(Status.TRIGGERED, fp.state("boom").status());
    }

    @Test
    void aFilterMayNameAnyKeyAndSimplyNeverMatchesWhenTheHookDoesNotProvideIt() {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", RETURN_ERROR).filter("partitionId", 7));
        hitSequence(fp, 1, null);                                  // hook nema partitionId: nema poklapanja
        hitSequence(fp, 2, "req-1");
        assertEquals(Status.ARMED, fp.state("t").status());
        assertEquals(0, fp.state("t").triggers());
        assertEquals(0, fp.state("t").hits());                     // brojе se samo poklapajući dolasci
    }

    @Test
    void aRequestIdFilterOfAnyTypeIsAcceptedAndOnlyMatchesAnEqualString() {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.after-sync.before-memtable", RETURN_ERROR).filter("requestId", 5));
        hitSequence(fp, 1, "5");
        assertEquals(Status.ARMED, fp.state("t").status());
    }

    @Test
    void ioErrorWithTheDefaultSingleTriggerStaysTriggeredUntilANextHitIsIgnored() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("t", rule("wal.before-append", IO_ERROR));            // podrazumevano maxTriggers = 1
        assertThrows(java.io.IOException.class, () -> fp.hitIo("wal.before-append", null, Failpoints.KEY_WAL_SEGMENT_ID, 1L));
        assertEquals(1, fp.state("t").triggers());
        assertTrue(EngineTestSupport.awaitStatus(fp, "t", Status.TRIGGERED, 2000));
        assertEquals(Status.TRIGGERED, fp.state("t").status());      // nije EXHAUSTED odmah po okidanju
        fp.hitIo("wal.before-append", null, Failpoints.KEY_WAL_SEGMENT_ID, 1L);                         // naredni pogodak se ignoriše
        assertEquals(Status.EXHAUSTED, fp.state("t").status());
        assertEquals(1, fp.state("t").triggers());
        fp.disarm("t");
        assertEquals(Status.UNKNOWN, fp.state("t").status());
    }

    @Test
    void theProductionCrasherHaltsWithoutShutdownHooks() throws Exception {
        // Pravi pad procesa: dete JVM koje naoružava CRASH i dolazi do hook-a; shutdown hook NE sme da se izvrši.
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        Process p = new ProcessBuilder(java, "-cp", cp, "dlsm.engine.FailpointRegistryTest$HaltChild")
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(FailpointRegistry.CRASH_EXIT_CODE, p.exitValue(), out);
        assertFalse(out.contains("SHUTDOWN-HOOK-RAN"), out);
        assertFalse(out.contains("SURVIVED"), out);
        assertTrue(out.contains("ABOUT-TO-CRASH"), out);
    }

    /** Glavna klasa deteta za {@link #theProductionCrasherHaltsWithoutShutdownHooks()}. */
    public static final class HaltChild {
        public static void main(String[] args) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("SHUTDOWN-HOOK-RAN")));
            FailpointRegistry fp = FailpointRegistry.enabled();
            fp.arm("boom", Rule.of("wal.after-sync.before-memtable", CRASH));
            System.out.println("ABOUT-TO-CRASH");
            System.out.flush();
            fp.hit(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, null, Failpoints.KEY_SEQUENCE, 1);
            System.out.println("SURVIVED");
        }
    }

    // ---------- brave ----------

    @Test
    void theRegistryAnswersWhileAMutationPausedAtAHookHoldsTheEngineWriteLock() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine engine = open(config(), fp);
        fp.arm("hold", rule("wal.after-sync.before-memtable", PAUSE).filter("requestId", "put-lock"));
        CompletableFuture<Void> writer = CompletableFuture.runAsync(
                () -> engine.put("k", b("v"), RequestContext.unbounded("put-lock")));
        assertTrue(awaitStatus(fp, "hold", Status.TRIGGERED, 10_000));

        // Piscu drži engineLock write: engine operacije stoje, a administrativni API mora da odgovara.
        CompletableFuture<Void> engineRead = CompletableFuture.runAsync(() -> engine.get("k"));
        assertFalse(engineRead.isDone(), "reads are blocked by the paused writer (this is what the test relies on)");
        CompletableFuture<Void> admin = CompletableFuture.runAsync(() -> {
            fp.arm("other", rule("recovery.after-manifest-load", PAUSE));
            assertEquals(Status.ARMED, fp.state("other").status());
            assertEquals(Status.TRIGGERED, fp.state("hold").status());
            assertEquals(21, fp.catalog().size());
            assertTrue(fp.disarm("other"));
        });
        admin.get(10, TimeUnit.SECONDS);                  // ograničen rok: bez blokade

        assertTrue(fp.release("hold"));
        writer.get(10, TimeUnit.SECONDS);
        engineRead.get(10, TimeUnit.SECONDS);
        assertEquals("v", new String(engine.get("k").orElseThrow()));
    }

    @Test
    void clearAllAlsoAnswersWhileTheWriterHoldsTheEngineLockAndFreesIt() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine engine = open(config(), fp);
        fp.arm("hold", rule("wal.before-append", PAUSE));
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> engine.put("k", b("v")));
        assertTrue(awaitStatus(fp, "hold", Status.TRIGGERED, 10_000));

        CompletableFuture.runAsync(fp::clearAll).get(10, TimeUnit.SECONDS);

        writer.get(10, TimeUnit.SECONDS);
        assertEquals("v", new String(engine.get("k").orElseThrow()));
    }

    @Test
    void theRegistrySourceDoesNotReferenceEitherEngineLock() throws Exception {
        for (String file : List.of("FailpointRegistry.java", "Failpoints.java")) {
            String src = Files.readString(Path.of("src/main/java/dlsm/engine", file));
            String code = src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
            assertFalse(code.contains("engineLock") || code.contains("maintenanceLock"), file);
        }
    }
}
