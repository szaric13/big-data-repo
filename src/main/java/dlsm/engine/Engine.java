package dlsm.engine;

import dlsm.engine.InternalRecord.Kind;
import dlsm.engine.StorageStatus.MaintenanceOperation;
import dlsm.engine.StorageStatus.MaintenancePhase;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Lokalni LSM engine: aktivna MemTable + najviše jedna nepromenljiva, trajni WAL, SSTable objavljene manifestom,
 * flush (odeljak 19), compaction (odeljak 20) i oporavak (odeljak 21). Brave, redosled i šta se drži tokom force-a,
 * rotacije, flush-a i compaction-a: vidi {@code DESIGN.md}.
 *
 * <p>Mutacija ide tačno redom iz odeljka 9.1 i potvrđuje se TEK posle force-a; vidljiva postaje tek posle
 * primene na MemTable. Sve pod jednim {@code engineLock} write lock-om.
 */
public final class Engine implements AutoCloseable {

    /** Podrazumevani prag aktivne MemTable: 1 MiB (odeljak 10, {@code MEMTABLE_MAX_BYTES}). */
    public static final long DEFAULT_MEMTABLE_MAX_BYTES = 1L << 20;

    /** Najveća dužina ključa u znacima (ASCII, pa i u bajtovima). */
    public static final int MAX_KEY_LENGTH = 128;

    /** Najveća dužina vrednosti: 256 KiB. */
    public static final int MAX_VALUE_BYTES = 256 * 1024;


    /** Živ zapis vraćen iz {@link #scan}. */
    public record KeyValue(String key, byte[] value) {
        public KeyValue {
            value = value.clone();
        }

        @Override
        public byte[] value() {
            return value.clone();
        }
    }

    /** Aktivna MemTable i njen WAL segment: par koji se menja zajedno, pod write lock-om (odeljak 10.1). */
    private record ActivePair(MemTable table, long generation, WalWriter wal) {
    }

    /** Zamrznuta generacija (odeljak 10.1): tabela, njena generacija i WAL segmenti čiji sadržaj nosi. */
    private record FrozenGeneration(MemTable table, long generation, List<Long> walSegmentIds) {
    }

    /**
     * Ishod ručnog flush-a (odeljak 23.1).
     *
     * @param published              {@code true}: objavljen je bar jedan manifest ({@code PUBLISHED}); inače {@code NO_OP}
     * @param targetSequence         najveći redni broj zastupljen u izvorima u trenutku poziva, 0 ako ga nema
     * @param publishedTableIds      tabele koje je ovaj poziv objavio, po redosledu objavljivanja
     * @param manifestGeneration     generacija trajnog manifesta posle poziva
     * @param flushedThroughSequence high-water mark posle poziva (može premašiti {@code targetSequence})
     */
    public record FlushResult(boolean published, long targetSequence, List<Long> publishedTableIds,
                              long manifestGeneration, long flushedThroughSequence) {
    }

    private final ReentrantReadWriteLock engineLock = new ReentrantReadWriteLock(true);
    /** Vezan za write lock: {@code await} oslobađa bravu, pa čitanja teku dok pisac čeka (backpressure). */
    private final Condition writersMayProceed = engineLock.writeLock().newCondition();

    private final EngineConfig config;
    private final StorageDirectory directory;
    private final WalCounters counters;
    /** Svi brojači iz odeljka 24; {@code counters} su njegovih sedam WAL brojača. */
    private final EngineStats stats;
    /** Ogledalo stanja za status bez engine brava (DESIGN.md, odeljak 9). */
    private final StatusBoard board;
    private final WalChannelDecorator decorator;
    private final DurableIo io;
    private final FailpointRegistry failpoints;
    /**
     * Serijalizuje cele poslove održavanja (flush i compaction). Redosled: maintenanceLock -> engineLock; mutacija ga
     * nikad ne uzima. Fer, pa flush koji već čeka dobija bravu pre compaction-a koji stigne posle njega (odeljak 20.1).
     */
    private final ReentrantLock maintenanceLock = new ReentrantLock(true);
    private ExecutorService maintenanceWorker;

    // Sve što sledi čuva engineLock.
    private EngineState state = EngineState.RECOVERING;
    private long flushesPublished;
    private long flushFailures;
    private String lastFlushError;
    /** Automatski compaction (odeljak 20.1): najviše jedan u redu ili u toku. */
    private enum AutoCompaction { IDLE, QUEUED, RUNNING }
    private AutoCompaction autoCompaction = AutoCompaction.IDLE;
    private boolean manualCompactionRunning;
    private long compactionsPublished;
    private long compactionFailures;
    private String lastCompactionError;
    private final AtomicLong autoCompactionsScheduled = new AtomicLong();
    private ActivePair active;
    private FrozenGeneration immutable;
    /** Objavljene SSTable iz trenutnog manifesta (odeljak 11: izvori čitanja posle MemTable). */
    private List<SSTable> tables = List.of();
    private ManifestStore manifestStore;
    private TableIdAllocator tableIds;
    private long nextSequence;
    private long nextWalId;
    private String failureReason;
    private String failureCode;
    private boolean rotationNeeded;
    private boolean closed;
    private int writersWaiting;
    private long backpressureWaits;
    private long backpressureTimeouts;

    private Engine(EngineConfig config, StorageDirectory directory, EngineStats stats,
                   WalChannelDecorator decorator, DurableIo io, FailpointRegistry failpoints) {
        this.failpoints = failpoints;
        failpoints.nodeId(config.nodeId());
        this.config = config;
        this.directory = directory;
        this.stats = stats;
        this.counters = stats.wal;
        this.board = new StatusBoard(config.nodeId(), stats);
        this.decorator = decorator;
        this.io = io;
    }

    /**
     * Otvara (ili inicijalizuje) bazu i oporavlja stanje iz WAL-a (odeljci 14.2, 16.1).
     *
     * @throws WalCorruptionException  oštećen WAL (I7)
     * @throws DataDirectoryException  brava, identitet čvora, nejasna inicijalizacija, nepodržan manifest
     */
    public static Engine open(EngineConfig config) throws IOException {
        return open(config, System::getenv);
    }

    /**
     * Kao {@link #open(EngineConfig)}, ali sa zamenljivim izvorom okruženja (testovi). U testnom režimu čita
     * {@value FailpointBootstrap#ENV_VAR} i naoružava pravila pre oporavka; van testnog režima je postavljena
     * promenljiva {@link TestConfigurationException}. Greška prekida podizanje pre izmene fajlova baze.
     */
    public static Engine open(EngineConfig config, java.util.function.Function<String, String> env)
            throws IOException {
        return open(config, env,
                config.testMode() ? FailpointRegistry.enabled() : FailpointRegistry.DISABLED);
    }

    /** Samo za testove: bootstrap iz {@code env} u zadati registar (npr. sa simuliranim crasher-om). */
    static Engine open(EngineConfig config, java.util.function.Function<String, String> env,
                       FailpointRegistry registry) throws IOException {
        FailpointBootstrap.apply(registry, env.apply(FailpointBootstrap.ENV_VAR));
        return open(config, WalChannelDecorator.IDENTITY, DurableIo.SYSTEM, registry);
    }

    /**
     * Pokretanje koje NE baca zbog oštećenja ili neuspeha oporavka: gornji sloj dobija {@link StartupResult} sa
     * životnim ciklusom {@code FAILED}, {@code lastFatalError} i dijagnostikom (proces ne pada bez dijagnostike), i bez ikakvog
     * KV saobraćaja. {@link #open(EngineConfig)} ostaje kao i pre.
     */
    public static StartupResult openOrFailed(EngineConfig config) {
        return openOrFailed(config, System::getenv);
    }

    public static StartupResult openOrFailed(EngineConfig config, java.util.function.Function<String, String> env) {
        try {
            return StartupResult.ready(open(config, env));
        } catch (IOException | RuntimeException e) {
            return StartupResult.failed(config, e);
        }
    }

    /**
     * Isto, ali sa registrom failpoint-a koji pravi pozivalac (omotač čvora): admin API mora da dosegne registar i dok
     * oporavak još traje (PAUSE na {@code recovery.*} mora biti vidljiv kao TRIGGERED), pa registar postoji PRE oporavka.
     * Bootstrap pravila iz {@code env} se naoružavaju u ovaj registar pre algoritma oporavka. Registar mora biti
     * {@link FailpointRegistry#enabled()} samo ako je {@code config.testMode()}.
     */
    public static StartupResult openOrFailed(EngineConfig config, java.util.function.Function<String, String> env,
                                             FailpointRegistry registry) {
        try {
            return StartupResult.ready(open(config, env, registry));
        } catch (IOException | RuntimeException e) {
            return StartupResult.failed(config, e);
        }
    }

    /** Samo za testove: dekorator kanala aktivnog WAL-a (kratki upisi, simulirane I/O greške). */
    static Engine open(EngineConfig config, WalChannelDecorator decorator) throws IOException {
        return open(config, decorator, DurableIo.SYSTEM);
    }

    /** Samo za testove: i šav za trajnost (force/rename/force-dir) SSTable-a i manifesta. */
    static Engine open(EngineConfig config, WalChannelDecorator decorator, DurableIo io) throws IOException {
        return open(config, decorator, io,
                config.testMode() ? FailpointRegistry.enabled() : FailpointRegistry.DISABLED);
    }

    /**
     * Samo za testove: i registar failpoint-a (omogućen sa simuliranim crasher-om, ili već naoružan pravilima pre
     * oporavka). Javni {@link #open(EngineConfig)} ga pravi iz {@code config.testMode()}.
     */
    static Engine open(EngineConfig config, WalChannelDecorator decorator, DurableIo io,
                       FailpointRegistry failpoints) throws IOException {
        StorageDirectory directory = StorageDirectory.open(config.dataDir(), config.nodeId());
        WalWriter newWal = null;
        List<SSTable> openedTables = List.of();
        boolean success = false;
        try {
            EngineStats stats = new EngineStats();
            WalCounters counters = stats.wal;
            Engine engine = new Engine(config, directory, stats, decorator, io, failpoints);

            // Koraci 3-4 (odeljak 21.1): manifest i potpuna validacija svake referencirane SSTable.
            ManifestStore store = ManifestStore.open(directory.layout(), io, failpoints);
            store.attachStats(stats);
            Manifest manifest = store.current();
            openedTables = ManifestStore.openReferenced(directory.layout(), manifest, stats);
            engine.manifestStore = store;
            engine.tables = openedTables;
            engine.tableIds = new TableIdAllocator(manifest.nextTableId(), directory.greatestTableIdOnDisk());
            failpoints.hit(Failpoints.RECOVERY_AFTER_MANIFEST_LOAD, null);

            // Koraci 5-6: čišćenje TEK posle validacije; orphan i privremeni fajlovi nisu deo baze (I4).
            Set<Long> referenced = new HashSet<>();
            manifest.sstables().forEach(e -> referenced.add(e.tableId()));
            int removed = directory.cleanup(referenced, stats);

            // Koraci 7-10: WAL se čita i validira ceo; u MemTable ulaze samo zapisi iznad praga manifesta.
            WalRecovery.Result recovery =
                    WalRecovery.recover(directory.layout(), counters, manifest.flushedThroughSequence(), failpoints);

            // Korak 12: nov aktivni WAL, nikad nastavak starog segmenta.
            long walId = directory.nextWalId();
            newWal = WalSegments.create(directory.layout(), walId, decorator, counters, failpoints);
            engine.nextWalId = walId + 1;

            // Korak 13: prazni i potpuno pokriveni segmenti se povlače tek kad je novi aktivni segment trajan.
            List<Long> obsolete = new ArrayList<>(recovery.emptySegmentIds());
            obsolete.addAll(recovery.coveredSegmentIds());
            for (long id : obsolete) {
                Files.deleteIfExists(directory.layout().walFile(id));
            }
            if (!obsolete.isEmpty()) {
                DurableFiles.forceDirectory(directory.layout().walDir());
            }

            // Oporavljena tabela je nepromenljiva generacija 1, nova aktivna je 2 (odeljak 14.2).
            if (recovery.table().isEmpty()) {
                engine.active = new ActivePair(new MemTable(), 1, newWal);
            } else {
                recovery.table().freeze();
                engine.immutable = new FrozenGeneration(recovery.table(), 1, recovery.dataSegmentIds());
                engine.active = new ActivePair(new MemTable(), 2, newWal);
            }

            // Spremnost još nije objavljena: oporavljeno stanje postoji samo u memoriji (CP1 26.2).
            failpoints.hit(Failpoints.RECOVERY_AFTER_WAL_REPLAY_BEFORE_READY, null);

            // Korak 11: max(flushedThroughSequence, najveći važeći WAL broj) + 1; praznine su bezbedne.
            long highest = Math.max(recovery.maxSequence(), manifest.flushedThroughSequence());
            engine.nextSequence = highest == 0 ? 1 : highest;
            boolean exhausted = highest == Long.MAX_VALUE;
            if (exhausted) {
                engine.failureReason = "sequence space exhausted";
                engine.failureCode = "SEQUENCE_EXHAUSTED";
            } else if (highest > 0) {
                engine.nextSequence = highest + 1;
            }

            // Ogledalo statusa (odeljak 24): puni se pre prelaza u READY, dok engine još niko ne vidi.
            List<StorageStatus.WalSegment> recoveredSegments = new ArrayList<>();
            for (long id : recovery.dataSegmentIds()) {
                WalSegmentScanner.Result r = recovery.scannedBySegment().get(id);
                recoveredSegments.add(new StorageStatus.WalSegment(id, StorageStatus.WalRole.IMMUTABLE,
                        r.firstSequence() == 0 ? null : r.firstSequence(), r.lastSequence() == 0 ? null : r.lastSequence(),
                        r.validLength()));
            }
            engine.board.recovered(manifest, openedTables, highest, engine.active.generation(), walId,
                    WalFormat.HEADER_LENGTH, recovery.table().isEmpty() ? null : recovery.table(),
                    recovery.dataSegmentIds(), recoveredSegments, 1);
            engine.board.nextSequence(engine.nextSequence, exhausted);

            // Korak 15: READY tek kad je sve uspelo (RECOVERING -> SERVING, ili FAILED kod iscrpljenih brojeva).
            engine.transition(exhausted ? EngineState.FAILED : EngineState.SERVING, engine.failureReason);

            engine.log(System.Logger.Level.INFO, "engine.opened",
                    "manifestGeneration", manifest.generation(),
                    "flushedThroughSequence", manifest.flushedThroughSequence(),
                    "sstableCount", manifest.sstables().size(),
                    "removedOrphansAndTmp", removed,
                    "recordsReplayed", counters.cells().recordsReplayed.get(),
                    "truncatedTails", counters.cells().truncatedTails.get(),
                    "walSegment", walId, "sequence", engine.nextSequence);
            success = true;

            // Odeljak 21.3 (izabrano, determinističko ponašanje): oporavljena nepromenljiva generacija ulazi u
            // red za neposredni flush POSLE spremnosti; do objavljivanja važi uobičajeno backpressure pravilo.
            if (config.autoFlush()) {
                engine.maintenanceWorker = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "dlsm-maintenance");
                    t.setDaemon(true);
                    return t;
                });
                if (engine.immutable != null) {
                    engine.scheduleFlush();     // flush ima prednost pred compaction-om (odeljak 20.1)
                }
                // Odeljak 20.1: posle oporavka, kad je engine spreman, proveri okidač compaction-a.
                engine.engineLock.writeLock().lock();
                try {
                    engine.queueAutoCompactionIfNeededLocked();
                } finally {
                    engine.engineLock.writeLock().unlock();
                }
            }
            return engine;
        } finally {
            if (!success) {
                if (newWal != null) {
                    closeQuietly(newWal);
                }
                closeTables(openedTables);
                directory.close();
            }
        }
    }

    // ================= mutacije (odeljak 9.1) =================

    /** Registar failpoint-a (odeljak 26): upravljački API za testove; van testnog režima {@code arm} je odbijen. */
    public FailpointRegistry failpoints() {
        return failpoints;
    }

    /** PUT(key, value): ubacuje ili zamenjuje vrednost. Prazna vrednost je dozvoljena. Bez roka zahteva. */
    public void put(String key, byte[] value) {
        put(key, value, RequestContext.unbounded(null));
    }

    /** PUT sa kontekstom zahteva: backpressure čeka najviše do roka OVOG zahteva (min sa konfigurisanim). */
    public void put(String key, byte[] value, RequestContext request) {
        Objects.requireNonNull(request, "request");
        Validation.validateKey(key);      // korak 1: pre ikakvog stanja, bez sporednog efekta
        Validation.validateValue(value);
        mutate(key, Kind.PUT, value, request);
    }

    /** DELETE(key): stvara tombstone, i kada ključ ne postoji. Bez roka zahteva. */
    public void delete(String key) {
        delete(key, RequestContext.unbounded(null));
    }

    public void delete(String key, RequestContext request) {
        Objects.requireNonNull(request, "request");
        Validation.validateKey(key);
        mutate(key, Kind.DELETE, null, request);
    }

    private void mutate(String key, Kind kind, byte[] value, RequestContext request) {
        String requestId = request.requestId();
        engineLock.writeLock().lock();                         // korak 2
        try {
            prepareForMutation(request);                       // korak 3: FAILED, rotacija, backpressure
            long sequence = allocateSequence();                // korak 4
            InternalRecord record = new InternalRecord(key, sequence, kind, value);
            ByteBuffer frame = WalFormat.encodeFrame(record);  // korak 5: WAL još nije dodirnut
            try {
                active.wal().append(frame, requestId);         // korak 6 (wal.before-append, wal.after-record-prefix)
                board.walAppended(sequence, active.wal().offset()); // segment u statusu već sadrži okvir (odeljak 24)
                active.wal().force(requestId);                 // korak 7: granica trajnosti (wal.after-append.before-sync)
                board.walDurable(sequence);                    // tek sada je zapis "trajan" za status
            } catch (IOException e) {
                // Završetak WAL-a je neizvestan: nikad ne dopisujemo iza njega, klijent ne dobija uspeh.
                board.walSize(active.wal().offset());          // moguće delimično dopisani bajtovi
                fail("WAL_IO_ERROR", "WAL append/force failed: " + e.getMessage(), e);
                throw new EngineFailedException("mutation not confirmed: " + failureReason, e);
            }
            try {
                // Trajno, ali još nevidljivo: neuspeh ovde je kao neuspeh primene (FAILED), restart ponavlja zapis.
                failpoints.hit(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, requestId, Failpoints.KEY_SEQUENCE, sequence);
                active.table().apply(record);                  // koraci 8-9: sada je vidljivo
            } catch (RuntimeException | Error e) {
                fail("MEMTABLE_APPLY_FAILED", "applying a durable record to the MemTable failed", e);
                throw e;
            }
            if (active.table().logicalBytes() >= config.memtableMaxBytes()) {
                rotationNeeded = true;                         // mutacija se normalno završava; rotira sledeća
            }
            board.applied(sequence, active.table(), rotationNeeded);   // zapis je vidljiv (odeljak 24)
            // Trajna i vidljiva, klijent još ne zna: greška ovde NE kvari engine (ishod za klijenta je nepoznat).
            failpoints.hit(Failpoints.MEMTABLE_AFTER_APPLY_BEFORE_RESPONSE, requestId, Failpoints.KEY_SEQUENCE, sequence);
        } finally {
            engineLock.writeLock().unlock();                   // korak 10
        }
    }

    /**
     * Korak 3: odbij ako je FAILED; ako je rotacija potrebna, obavi je ili čekaj (backpressure). Čekanje traje najviše
     * do ranijeg od roka OVOG zahteva i konfigurisanog {@code backpressureTimeout}-a (računato od ulaska).
     * Ističe li rok zahteva (ili je izjednačen), baca se {@link DeadlineExceededException}; ističe li ranije
     * konfigurisani, osnovni {@link BackpressureTimeoutException}.
     */
    private void prepareForMutation(RequestContext request) {
        long start = System.nanoTime();
        long limit = start + config.backpressureTimeout().toNanos();
        boolean byRequestDeadline = false;
        if (request.hasDeadline() && request.deadlineNanos() - limit <= 0) {
            limit = request.deadlineNanos();
            byRequestDeadline = true;
        }
        boolean counted = false;
        while (true) {
            requireUsable();
            if (!rotationNeeded) {
                return;
            }
            if (immutable == null) {
                rotateLocked(request.requestId());
                return;
            }
            long remaining = limit - System.nanoTime();
            if (remaining <= 0) {
                backpressureTimeouts++;
                String what = byRequestDeadline ? "the request deadline expired" : "the backpressure timeout of "
                        + config.backpressureTimeout() + " expired";
                log(System.Logger.Level.WARNING, "backpressure.timeout", "operation", "MUTATION",
                        "generation", immutable.generation(),
                        "reason", byRequestDeadline ? "REQUEST_DEADLINE" : "BACKPRESSURE_TIMEOUT");
                String message = "rotation needed but the immutable MemTable was not removed: " + what;
                throw byRequestDeadline ? new DeadlineExceededException(message)
                        : new BackpressureTimeoutException(message);
            }
            transition(EngineState.BACKPRESSURED, "immutable generation " + immutable.generation() + " blocks rotation");
            if (!counted) {
                counted = true;
                backpressureWaits++;
                scheduleFlush(); // ponovni pokušaj ako je prethodni flush propao; inače bezopasan prazan prolaz
                log(System.Logger.Level.WARNING, "backpressure.wait", "operation", "MUTATION",
                        "generation", immutable.generation());
            }
            writersWaiting++;
            board.writersWaiting(writersWaiting);
            try {
                writersMayProceed.awaitNanos(remaining);       // oslobađa engineLock dok čeka
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for backpressure to clear", e);
            } finally {
                writersWaiting--;
                board.writersWaiting(writersWaiting);
            }
        }
    }

    /**
     * Rotacija (odeljak 10.1), pod write lock-om: novi segment se potpuno stvori PRE ikakve izmene stanja;
     * tek onda se stara tabela zamrzne i par se zameni. Ako stvaranje ne uspe, stari par ostaje trenutan.
     */
    private void rotateLocked(String requestId) {
        rotateLocked(requestId, true);
    }

    /**
     * @param scheduleWorker {@code false} za ručni flush: pozivalac sam izvršava flush pod {@code maintenanceLock}-om, pa pozadinski
     *                       radnik ne sme da ponovi neuspeli flush pre nego što pozivalac vidi grešku (tests/12_FLS.md, FLS-005)
     */
    private void rotateLocked(String requestId, boolean scheduleWorker) {
        long newId = nextWalId++;      // ID se rezerviše i ako stvaranje ne uspe: praznine su dozvoljene
        WalWriter newWal;
        try {
            newWal = WalSegments.create(directory.layout(), newId, decorator, counters, failpoints);
        } catch (IOException | RuntimeException e) {
            log(System.Logger.Level.WARNING, StructuredLog.cause(e, "event.detail", "rotation.failed",
                    "operation", "ROTATION", "walSegment", newId, "generation", active.generation()));
            throw new RotationFailedException("could not create WAL segment " + newId
                    + "; the current generation stays active", e);
        }
        try {
            // Novi prazan segment je trajan, stari par je još aktivan (CP1 26.2): greška = neuspela rotacija.
            failpoints.hit(Failpoints.ROTATION_AFTER_NEW_WAL_SYNC_BEFORE_SWITCH, requestId,
                    Failpoints.KEY_WAL_SEGMENT_ID, newId);
        } catch (RuntimeException e) {
            closeQuietly(newWal, this);          // segment ostaje na disku (prazan i važeći): restart ga klasifikuje
            log(System.Logger.Level.WARNING, StructuredLog.cause(e, "event.detail", "rotation.aborted",
                    "operation", "ROTATION", "walSegment", newId, "generation", active.generation()));
            throw new RotationFailedException("rotation aborted after creating WAL segment " + newId
                    + "; the current generation stays active", e);
        }
        ActivePair old = active;
        old.table().freeze();
        immutable = new FrozenGeneration(old.table(), old.generation(), List.of(old.wal().segmentId()));
        active = new ActivePair(new MemTable(), old.generation() + 1, newWal);
        rotationNeeded = false;
        board.rotated(active.generation(), newId, WalFormat.HEADER_LENGTH, old.wal().segmentId());
        closeQuietly(old.wal(), this);       // stari segment je već trajan: svaka mutacija je forsirana
        log(System.Logger.Level.INFO, "rotation.completed", "operation", "ROTATION",
                "generation", old.generation(), "walSegment", old.wal().segmentId(), "newWalSegment", newId);
        try {
            // Rotacija je završena, SSTable još nije izgrađena; greška hook-a ne sme da preskoči zakazivanje flush-a.
            failpoints.hit(Failpoints.ROTATION_AFTER_SWITCH_BEFORE_FLUSH, requestId, Failpoints.KEY_WAL_SEGMENT_ID, newId);
        } finally {
            if (scheduleWorker) {
                scheduleFlush();
            }
        }
    }

    /** Poziva se pod write lock-om. Poslednji važeći broj se dodeljuje; posle njega engine prelazi u FAILED. */
    private long allocateSequence() {
        long sequence = nextSequence;
        if (sequence == Long.MAX_VALUE) {
            fail("SEQUENCE_EXHAUSTED", "sequence space exhausted", null);
            board.nextSequence(sequence, true);    // poslednji važeći broj je dodeljen: nextSequence je null
        } else {
            nextSequence = sequence + 1;
            board.nextSequence(nextSequence, false);
        }
        return sequence;
    }

    /** Poziva se pod write lock-om. FAILED je trajno do ponovnog pokretanja procesa (odeljak 22). */
    private void fail(String code, String reason, Throwable cause) {
        if (state != EngineState.FAILED) {
            failureReason = reason;
            failureCode = code;
            log(System.Logger.Level.ERROR, StructuredLog.cause(cause, "event.detail", "engine.failed",
                    "errorCode", code, "reason", reason));
            transition(EngineState.FAILED, reason);
        }
        writersMayProceed.signalAll(); // pisci koji čekaju moraju da vide FAILED, ne da čekaju do isteka roka
    }

    /**
     * Jedino mesto gde se menja stanje (odeljak 22): proverava dijagram, beleži prelaz u log. Prelaz u isto stanje
     * je no-op; nedozvoljen prelaz (npr. iz FAILED) je programska greška. Poziva se pod write lock-om.
     */
    private void transition(EngineState next, String why) {
        if (state == next) {
            return;
        }
        if (!state.canTransitionTo(next)) {
            throw new IllegalStateException("illegal engine state transition " + state + " -> " + next);
        }
        log(System.Logger.Level.INFO, "lifecycle.changed", "from", state.name(), "to", next.name(),
                "toLifecycle", next.lifecycle().name(), "reason", why);
        state = next;
        board.state(next, failureCode, why);
    }

    /** Jedan strukturirani zapis; nodeId i lifecycle su uvek prisutni (StructuredLog, odeljak 27). */
    private void log(System.Logger.Level level, String event, Object... kv) {
        Object[] all = new Object[kv.length + 4];
        all[0] = "nodeId";
        all[1] = config.nodeId();
        all[2] = "lifecycle";
        all[3] = state.lifecycle().name();
        System.arraycopy(kv, 0, all, 4, kv.length);
        StructuredLog.emit(level, event, all);
    }

    /** Varijanta za {@link StructuredLog#cause}: prvo polje {@code event.detail} je ime događaja. */
    private void log(System.Logger.Level level, Object[] causeFields) {
        Object[] rest = java.util.Arrays.copyOfRange(causeFields, 2, causeFields.length);
        log(level, (String) causeFields[1], rest);
    }

    private void requireUsable() {
        if (closed) {
            throw new IllegalStateException("engine is closed");
        }
        if (state == EngineState.FAILED) {
            throw new EngineFailedException("engine is FAILED: " + failureReason);
        }
    }

    // ================= čitanje (odeljak 11) =================

    /** GET(key): trenutna vrednost, ili prazan Optional za NOT_FOUND (nepostojeći ključ ili tombstone). */
    public Optional<byte[]> get(String key) {
        Objects.requireNonNull(key, "key");
        engineLock.readLock().lock();
        try {
            requireOpen();
            // 1. MemTable izvori, od najnovijeg: svaki zapis u njima ima veći redni broj od bilo koje verzije istog ključa
            //    u SSTable, pa prvi pogodak (PUT ili tombstone) odlučuje i pretraga staje bez dodira diska.
            InternalRecord winner = active.table().find(key);
            if (winner == null && immutable != null) {
                winner = immutable.table().find(key);
            }
            // 2. Tek ako ga MemTable nemaju: SSTable se preklapaju, pa se kandidati porede po rednom broju, ne po mestu (I3).
            if (winner == null) {
                for (SSTable table : tables) {
                    InternalRecord candidate = table.find(key);
                    if (candidate != null && (winner == null || candidate.sequence() > winner.sequence())) {
                        winner = candidate;
                    }
                }
            }
            if (winner == null || winner.kind() == Kind.DELETE) {
                return Optional.empty();
            }
            return Optional.of(winner.value());
        } finally {
            engineLock.readLock().unlock();
        }
    }

    /**
     * SCAN[startInclusive, endExclusive): najviše {@code limit} živih zapisa, rastuće po ključu, iz jednog
     * stabilnog pogleda (read lock traje do kraja). Tombstone se ne emituje i ne ulazi u {@code limit}.
     */
    public List<KeyValue> scan(String startInclusive, String endExclusive, int limit) {
        return scan(startInclusive, endExclusive, limit, RequestContext.unbounded(null));
    }

    /** SCAN sa kontekstom zahteva (samo za failpoint filtere; rok ne utiče na čitanje). */
    public List<KeyValue> scan(String startInclusive, String endExclusive, int limit, RequestContext request) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(startInclusive, "startInclusive");
        Objects.requireNonNull(endExclusive, "endExclusive");
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be >= 0: " + limit);
        }
        if (limit == 0 || startInclusive.compareTo(endExclusive) >= 0) {
            return List.of();
        }
        engineLock.readLock().lock();
        try {
            requireOpen();
            List<java.util.Iterator<InternalRecord>> iterators = new ArrayList<>();
            for (ReadSource source : readSources()) {
                iterators.add(source.range(startInclusive, endExclusive));
            }
            // Stabilan pogled je preuzet i zaštićen, prvi zapis još nije uzet (CP1 26.2).
            failpoints.hit(Failpoints.SCAN_AFTER_SNAPSHOT_BEFORE_MERGE, request.requestId());
            List<KeyValue> result = new ArrayList<>();
            for (InternalRecord winner : MergingScan.merge(iterators, endExclusive, limit)) {
                result.add(new KeyValue(winner.key(), winner.value()));
            }
            return List.copyOf(result);
        } finally {
            engineLock.readLock().unlock();
        }
    }

    /**
     * Lista izvora čitanja: aktivna, pa nepromenljiva MemTable, pa sve SSTable objavljene manifestom; {@link #get} i
     * {@link #scan} ne znaju razliku. Poziva se pod bar read lock-om, koji čitalac drži do kraja čitanja: zato
     * compaction sme da zatvori i obriše zamenjene tabele pod write lock-om (DESIGN.md, odeljak 5b).
     */
    private List<ReadSource> readSources() {
        List<ReadSource> sources = new ArrayList<>(2 + tables.size());
        sources.add(active.table());
        if (immutable != null) {
            sources.add(immutable.table());
        }
        sources.addAll(tables); // pobednik je uvek najveći redni broj, nikad pozicija izvora ni ID tabele (I3)
        return sources;
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("engine is closed");
        }
    }

    // ================= stanje =================

    /** Aktivni logički zbir (odeljak 10). */
    public long activeMemtableLogicalBytes() {
        engineLock.readLock().lock();
        try {
            return active.table().logicalBytes();
        } finally {
            engineLock.readLock().unlock();
        }
    }

    /**
     * Da li je rotacija potrebna: aktivni logički zbir je dostigao {@code MEMTABLE_MAX_BYTES}.
     * Briše je samo uspešna rotacija, koju obavlja prva sledeća mutacija.
     */
    public boolean isRotationNeeded() {
        engineLock.readLock().lock();
        try {
            return rotationNeeded;
        } finally {
            engineLock.readLock().unlock();
        }
    }

    /** Snimak stanja: obe MemTable, backpressure i WAL brojači. */
    public EngineStatus status() {
        engineLock.readLock().lock();
        try {
            EngineStatus.MemtableStatus activeStatus = new EngineStatus.MemtableStatus(active.generation(),
                    active.table().logicalBytes(), active.table().maxSequence(), List.of(active.wal().segmentId()));
            Optional<EngineStatus.MemtableStatus> immutableStatus = Optional.ofNullable(immutable).map(g ->
                    new EngineStatus.MemtableStatus(g.generation(), g.table().logicalBytes(),
                            g.table().maxSequence(), g.walSegmentIds()));
            Manifest manifest = manifestStore.current();
            List<Long> ids = manifest.sstables().stream().map(Manifest.TableEntry::tableId).sorted().toList();
            return new EngineStatus(state, state.lifecycle(), state == EngineState.FAILED, rotationNeeded,
                    activeStatus, immutableStatus, writersWaiting, backpressureWaits, backpressureTimeouts,
                    state == EngineState.BACKPRESSURED, manifest.generation(), manifest.flushedThroughSequence(), ids,
                    new EngineStatus.Maintenance(flushesPublished, flushFailures, Optional.ofNullable(lastFlushError),
                            autoCompaction == AutoCompaction.QUEUED,
                            autoCompaction == AutoCompaction.RUNNING || manualCompactionRunning,
                            compactionsPublished, compactionFailures, Optional.ofNullable(lastCompactionError)),
                    counters.snapshot());
        } finally {
            engineLock.readLock().unlock();
        }
    }

    /**
     * Interno konzistentan snapshot skladišta iz odeljka 24 ({@code GET /admin/v1/storage/status}). NE uzima
     * {@code engineLock} ni {@code maintenanceLock}: odgovara i dok je upis zaglavljen na PAUSE ili dok traje
     * flush/compaction (DESIGN.md, odeljak 9).
     */
    public StorageStatus storageStatus() {
        return board.snapshot().storage();
    }

    /** Zajednički status čvora iz odeljka 24 ({@code GET /admin/v1/status}); isti snimak, iste garancije. */
    public NodeStatus nodeStatus() {
        return board.snapshot().node();
    }

    /**
     * Resetuje brojače iz objekta {@code stats} (odeljak 24.1): jedna atomska granica, uvećava {@code resetEpoch}.
     * Ne dira brojeve aktiviranja failpoint-a, ID-jeve fajlova, generaciju manifesta, redne brojeve ni sadržaj baze.
     *
     * @return novi {@code resetEpoch}
     */
    public long resetStats() {
        long epoch = stats.reset();
        log(System.Logger.Level.INFO, "stats.reset", "resetEpoch", epoch);
        return epoch;
    }

    /** Samo za testove: trenutno objavljen manifest. */
    Manifest manifestForTests() {
        return manifestStore.current();
    }

    /** Samo za testove: objavljene SSTable (čitači). */
    List<SSTable> tablesForTests() {
        engineLock.readLock().lock();
        try {
            return tables;
        } finally {
            engineLock.readLock().unlock();
        }
    }

    /** Samo za testove: vrednost koju bi alokator upisao u {@code nextTableId} (ne troši ID). */
    long nextTableIdForTests() {
        return tableIds.nextTableId();
    }

    /** Samo za testove: generacija aktivne MemTable (odeljak 14.2). */
    long generationOfActiveForTests() {
        engineLock.readLock().lock();
        try {
            return active.generation();
        } finally {
            engineLock.readLock().unlock();
        }
    }

    /** Samo za testove: sledeći redni broj koji će biti dodeljen. */
    long nextSequence() {
        engineLock.readLock().lock();
        try {
            return nextSequence;
        } finally {
            engineLock.readLock().unlock();
        }
    }

    /** Samo za testove: trenutna nepromenljiva MemTable, ili {@code null}. */
    MemTable immutableTableForTests() {
        engineLock.readLock().lock();
        try {
            return immutable == null ? null : immutable.table();
        } finally {
            engineLock.readLock().unlock();
        }
    }

    /**
     * Samo za testove: uklanja nepromenljivu MemTable bez flush-a (kao što to radi flush posle objavljivanja
     * SSTable-a), i budi pisce koji čekaju backpressure.
     */
    void removeImmutableForTests() {
        engineLock.writeLock().lock();
        try {
            immutable = null;
            if (state == EngineState.BACKPRESSURED) {
                transition(EngineState.SERVING, "immutable generation removed");
            }
            writersMayProceed.signalAll();
        } finally {
            engineLock.writeLock().unlock();
        }
    }

    // ================= flush (odeljak 19) =================

    /** Poziva se pod engineLock-om ili iz open(): zakazuje flush nepromenljive generacije ako je radnik uključen. */
    private void scheduleFlush() {
        ExecutorService worker = maintenanceWorker;
        if (worker == null) {
            return;
        }
        try {
            worker.execute(() -> {
                try {
                    while (flushOldestImmutable(false, null) != null) {
                        // FIFO: najviše jedna nepromenljiva generacija, pa petlja završava posle jedne iteracije
                        // osim ako je u međuvremenu nastala nova
                    }
                } catch (RuntimeException e) {
                    // Greška je već u logu i statusu; bez beskonačnog ponavljanja: sledeća rotacija ili ručni flush.
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // close() je u toku
        }
    }

    /**
     * Ručni flush (odeljak 23.1): beleži {@code targetSequence} i izvršava FIFO flush-eve dok manifest ne pokrije
     * cilj. Prvo nepromenljiva generacija; ako ciljni zapisi ostanu u aktivnoj, rotira se pa flush. Mutacije posle
     * preuzimanja cilja ne proširuju obavezu. Serijalizovano sa pozadinskim radnikom ({@code maintenanceLock}).
     *
     * @throws FlushFailedException      neuspeh pre objavljivanja manifesta; stanje je netaknuto (odeljak 19.3)
     * @throws EngineFailedException     engine je FAILED (ili je objavljivanje bilo dvosmisleno)
     */
    public FlushResult flush() {
        return flushJob(null);
    }

    /**
     * Ručni flush sa rokom zahteva (odeljak 23.1). Sa rokom posao teče na pomoćnoj niti: ako rok istekne, baca se
     * {@link DeadlineExceededException}, a posao koji je već počeo ipak može da završi (pozivalac proverava status).
     * Posao koji do roka nije dobio {@code maintenanceLock} ne počinje i ne ostavlja nikakav trag.
     */
    public FlushResult flush(RequestContext request) {
        return runMaintenance(request, () -> flushJob(request));
    }

    private FlushResult flushJob(RequestContext request) {
        maintenanceLock.lock();
        try {
            checkDeadlineBeforeStart(request);
            long target;
            engineLock.readLock().lock();
            try {
                requireUsable();
                target = highestSequenceInSources();
            } finally {
                engineLock.readLock().unlock();
            }
            List<Long> published = new ArrayList<>();
            while (true) {
                engineLock.readLock().lock();
                try {
                    requireUsable();
                    if (manifestStore.current().flushedThroughSequence() >= target) {
                        break;
                    }
                } finally {
                    engineLock.readLock().unlock();
                }
                Long id = flushOldestImmutable(true, target);
                if (id == null) {
                    break; // ništa više da se flush-uje (cilj pokriven ili nema zapisa)
                }
                published.add(id);
            }
            engineLock.readLock().lock();
            try {
                Manifest m = manifestStore.current();
                return new FlushResult(!published.isEmpty(), target, List.copyOf(published), m.generation(),
                        m.flushedThroughSequence());
            } finally {
                engineLock.readLock().unlock();
            }
        } finally {
            maintenanceLock.unlock();
        }
    }

    /** Pomoćne niti ručnog održavanja sa rokom; demonske, pa ne drže proces. */
    private final java.util.concurrent.ExecutorService maintenanceCallers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "dlsm-maintenance-call");
        t.setDaemon(true);
        return t;
    });

    /**
     * Izvršava ručni posao održavanja. Bez roka: na niti pozivaoca. Sa rokom: na pomoćnoj niti, a pozivalac čeka najviše
     * do roka. FAILED/zatvoren engine se odbija odmah (NODE_NOT_READY).
     */
    private <T> T runMaintenance(RequestContext request, java.util.function.Supplier<T> job) {
        Objects.requireNonNull(request, "request");
        if (closed || state == EngineState.FAILED) {
            requireUsable();
        }
        if (!request.hasDeadline()) {
            return job.get();
        }
        if (request.remainingNanos() <= 0) {
            throw new DeadlineExceededException("the request deadline has already passed; nothing was started");
        }
        java.util.concurrent.Future<T> future = maintenanceCallers.submit(job::get);
        try {
            return future.get(Math.max(1, request.remainingNanos()), java.util.concurrent.TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new DeadlineExceededException(
                    "the request deadline passed while the maintenance job was waiting or running; the job may still"
                            + " complete, check the status");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for the maintenance job", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException(cause);
        }
    }

    /** Pod {@code maintenanceLock}, pre ikakvog posla: posao čiji je rok istekao dok je čekao red ne počinje. */
    private static void checkDeadlineBeforeStart(RequestContext request) {
        if (request != null && request.hasDeadline() && request.remainingNanos() <= 0) {
            throw new DeadlineExceededException("the request deadline passed before the maintenance job started");
        }
    }

    /** Pod bar read lock-om: najveći redni broj u aktivnoj, nepromenljivoj ili objavljenom manifestu. */
    private long highestSequenceInSources() {
        long highest = manifestStore.current().flushedThroughSequence();
        highest = Math.max(highest, active.table().maxSequence());
        if (immutable != null) {
            highest = Math.max(highest, immutable.table().maxSequence());
        }
        return highest;
    }

    /**
     * Jedan korak FIFO flush-a (odeljak 19.1), pod {@code maintenanceLock}.
     *
     * @param rotateActive ručni poziv: ako nema nepromenljive, a aktivna ima zapise iznad praga, najpre rotira
     * @param manualTarget {@code targetSequence} ručnog poziva za status ({@code null}: pozadinski radnik, cilj je
     *                     najveći redni broj generacije koja se flush-uje)
     * @return ID objavljene tabele, ili {@code null} ako nema posla (NO_OP)
     */
    private Long flushOldestImmutable(boolean rotateActive, Long manualTarget) {
        maintenanceLock.lock();
        try {
            // Koraci 1-3: pod engineLock-om; izabrati generaciju i rezervisati ID.
            FrozenGeneration frozen;
            long tableId;
            EngineStats.Cells flushCells;
            engineLock.writeLock().lock();
            try {
                requireUsable();
                if (immutable == null) {
                    if (!rotateActive || active.table().isEmpty()
                            || active.table().maxSequence() <= manifestStore.current().flushedThroughSequence()) {
                        return null;
                    }
                    // Ručni flush rotira kao svoj prvi korak: hook-ovi rotacije (B = flush) vide FLUSH/CAPTURE.
                    board.maintenance(MaintenanceOperation.FLUSH, MaintenancePhase.CAPTURE, manualTarget, List.of());
                    rotateLocked(null, false);        // ručni flush sam izvršava posao: bez pozadinskog ponavljanja posle greške
                }
                frozen = immutable;
                tableId = tableIds.allocate();
                flushCells = stats.cells();                 // jedna epoha za par pokušaj -> objava
                flushCells.flushAttempts.incrementAndGet(); // jedna generacija počinje pokušaj flush-a (odeljak 24)
                board.maintenance(MaintenanceOperation.FLUSH, MaintenancePhase.CAPTURE,
                        manualTarget != null ? manualTarget : frozen.table().maxSequence(), List.of());
            } finally {
                engineLock.writeLock().unlock();
            }

            // Koraci 4-8 BEZ engineLock-a: čitanja i upisi teku; nepromenljiva tabela se ne menja.
            Path tmp = SSTableWriter.newTmpPath(directory.layout(), tableId);
            SSTableMeta meta;
            SSTable opened = null;
            boolean published = false;
            boolean ambiguous = false;
            try {
                board.phase(MaintenancePhase.WRITE_OUTPUT);
                meta = SSTableWriter.write(tmp, tableId, frozen.table().all(), frozen.table().size(), stats);
                SSTableWriter.finalizeFile(directory.layout(), tmp, tableId, io, failpoints, board::phase);
                opened = SSTable.open(directory.layout().sstFile(tableId), tableId, stats);
                // Finalizovana tabela postoji, manifest je ne referencira (pre engineLock-a: upisi i čitanja teku).
                board.phase(MaintenancePhase.PUBLISH_MANIFEST);       // B hook-a je objavljivanje manifesta
                failpoints.hit(Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST, null,
                        Failpoints.KEY_TABLE_ID, tableId);

                // Koraci 9-11: ponovo preuzeti engineLock, revalidirati, objaviti manifest i pogled.
                engineLock.writeLock().lock();
                try {
                    requireUsable();
                    if (immutable != frozen) {
                        throw new IllegalStateException("immutable generation changed during flush");
                    }
                    Manifest current = manifestStore.current();
                    List<Manifest.TableEntry> entries = new ArrayList<>(current.sstables());
                    entries.add(Manifest.TableEntry.of(meta));
                    Manifest next = new Manifest(current.generation() + 1, tableIds.nextTableId(),
                            Math.max(current.flushedThroughSequence(), frozen.table().maxSequence()), entries);
                    try {
                        manifestStore.publish(next);                       // korak 10: granica objavljivanja
                    } catch (ManifestStore.AmbiguousPublishException e) {
                        ambiguous = true;          // nov manifest je možda trajan: tabela se NE sme brisati
                        fail("MANIFEST_PUBLISH_AMBIGUOUS", "manifest publication is ambiguous: " + e.getMessage(), e);
                        throw new EngineFailedException("flush outcome is uncertain: " + failureReason, e);
                    }
                    published = true;
                    List<SSTable> view = new ArrayList<>(tables);
                    view.add(opened);
                    tables = List.copyOf(view);                            // korak 11: pogled se menja atomski
                    immutable = null;
                    flushCells.flushPublications.incrementAndGet();        // posle manifesta i pogleda (odeljak 24)
                    board.flushPublished(next, tables);                    // faza RETIRE_INPUTS, WAL čeka brisanje
                    queueAutoCompactionIfNeededLocked();                   // odeljak 20.1: posle svakog objavljivanja
                    flushesPublished++;
                    lastFlushError = null;
                    if (state == EngineState.BACKPRESSURED) {
                        transition(EngineState.SERVING, "flush published table " + tableId);
                    }
                    writersMayProceed.signalAll();
                    log(System.Logger.Level.INFO, "flush.published", "operation", "FLUSH",
                            "maintenancePhase", MaintenancePhase.PUBLISH_MANIFEST.name(), "sstableId", tableId,
                            "generation", frozen.generation(), "sequence", next.flushedThroughSequence(),
                            "manifestGeneration", next.generation());
                } finally {
                    engineLock.writeLock().unlock();
                }
            } catch (EngineFailedException e) {
                if (!ambiguous) {
                    board.phase(MaintenancePhase.CLEANUP);
                    discardTemporary(tmp);
                    discardOrphan(directory.layout().sstFile(tableId));
                }
                closeQuietlyTable(opened);
                throw e;
            } catch (IOException | RuntimeException e) {
                // Pre objavljivanja: stari manifest i WAL su merodavni. Izlaz se uklanja, engine ostaje ispravan.
                board.phase(MaintenancePhase.CLEANUP);
                discardTemporary(tmp);
                if (!published) {
                    discardOrphan(directory.layout().sstFile(tableId));
                    closeQuietlyTable(opened);
                }
                engineLock.writeLock().lock();
                try {
                    flushFailures++;
                    lastFlushError = String.valueOf(e);
                } finally {
                    engineLock.writeLock().unlock();
                }
                log(System.Logger.Level.WARNING, StructuredLog.cause(e, "event.detail", "flush.failed",
                        "operation", "FLUSH", "sstableId", tableId, "generation", frozen.generation()));
                if (e instanceof IllegalStateException ise && closedMessage(ise)) {
                    throw ise;
                }
                throw new FlushFailedException("flush failed before publication: " + e.getMessage(), e);
            }

            // Koraci 12-13: čišćenje WAL-a; otkaz ovde ne ugrožava objavljene podatke.
            deleteCoveredWal(frozen, tableId);
            return tableId;
        } finally {
            board.maintenanceIdle();       // faza IDLE i na putanji greške; pod maintenanceLock-om, pa ne preskače tuđ posao
            maintenanceLock.unlock();
        }
    }

    private static boolean closedMessage(IllegalStateException e) {
        return "engine is closed".equals(e.getMessage());
    }

    /** Briše segmente koje je flush pokrio (svi njihovi zapisi su {@code <=} novog praga), pa force WAL dir. */
    private void deleteCoveredWal(FrozenGeneration frozen, long tableId) {
        try {
            // Objavljeno i u pogledu; pokriveni WAL još postoji. Greška hook-a je kao greška brisanja: bezopasna.
            failpoints.hit(Failpoints.FLUSH_AFTER_MANIFEST_PUBLISH_BEFORE_WAL_DELETE, null,
                    Failpoints.KEY_TABLE_ID, tableId);
            boolean touched = false;
            for (long id : frozen.walSegmentIds()) {
                touched |= Files.deleteIfExists(directory.layout().walFile(id));
                board.walRemoved(id);      // fajla više nema: segment nestaje iz statusa
            }
            if (touched) {
                board.phase(MaintenancePhase.CLEANUP);
                io.forceDirectory(directory.layout().walDir());
            }
        } catch (IOException | RuntimeException e) {
            log(System.Logger.Level.WARNING, StructuredLog.cause(e, "event.detail", "flush.wal-cleanup-failed",
                    "operation", "FLUSH", "maintenancePhase", MaintenancePhase.CLEANUP.name(),
                    "walSegments", frozen.walSegmentIds().toString(), "harmless", true));
        }
    }

    /** Briše privremeni fajl; brojač {@code temporaryFilesRemoved} raste samo ako je fajl zaista obrisan. */
    private void discardTemporary(Path file) {
        if (DurableFiles.deleteQuietly(file)) {
            stats.cells().temporaryFilesRemoved.incrementAndGet();
        }
    }

    /** Briše finalizovan, a neobjavljen {@code .sst}; {@code orphanFilesRemoved} raste samo ako je zaista obrisan. */
    private void discardOrphan(Path file) {
        if (DurableFiles.deleteQuietly(file)) {
            stats.cells().orphanFilesRemoved.incrementAndGet();
        }
    }

    private static void closeQuietlyTable(SSTable table) {
        if (table != null) {
            try {
                table.close();
            } catch (IOException ignored) {
                // izlaz se ionako odbacuje
            }
        }
    }


    // ================= compaction (odeljak 20) =================

    /**
     * Ishod compaction-a.
     *
     * @param published          {@code true}: objavljen je manifest sa izlaznom tabelom; inače {@code NO_OP}
     * @param inputTableIds      izabrane (i zamenjene) tabele, rastuće; prazno za NO_OP
     * @param outputTableId      ID izlazne tabele; prazno za NO_OP
     * @param manifestGeneration generacija trajnog manifesta posle poziva
     * @param flushedThroughSequence high-water mark posle poziva (compaction ga nikad ne pomera)
     */
    public record CompactionResult(boolean published, List<Long> inputTableIds, OptionalLong outputTableId,
                                   long manifestGeneration, long flushedThroughSequence) {
    }

    /**
     * Ručni compaction (odeljak 20.1): sažima SVE objavljene tabele u jednu ako ih ima bar dve, inače {@code NO_OP}.
     * Serijalizovano sa flush-om i automatskim compaction-om ({@code maintenanceLock}).
     *
     * @throws CompactionFailedException neuspeh pre objavljivanja manifesta; stari skup je merodavan (odeljak 20.5)
     * @throws EngineFailedException     engine je FAILED (ili je objavljivanje bilo dvosmisleno)
     */
    public CompactionResult compact() {
        return compactJob(null);
    }

    /** Ručni compaction sa rokom zahteva; ista pravila roka kao {@link #flush(RequestContext)} (odeljak 23.2). */
    public CompactionResult compact(RequestContext request) {
        return runMaintenance(request, () -> compactJob(request));
    }

    private CompactionResult compactJob(RequestContext request) {
        boolean succeeded = false;
        try {
            CompactionResult result = compactAll(false, request);
            succeeded = true;
            return result;
        } finally {
            if (succeeded) {
                engineLock.writeLock().lock();
                try {
                    queueAutoCompactionIfNeededLocked();
                } finally {
                    engineLock.writeLock().unlock();
                }
            }
        }
    }

    /**
     * Okidač (odeljak 20.1), pod write lock-om: ako je objavljeno bar {@code compactionThreshold} tabela i nijedan
     * automatski compaction nije u redu ni u toku, stavlja tačno jedan u red. Poziva se posle oporavka, posle svakog
     * objavljivanja manifesta i po završetku posla. Bez pozadinskog radnika ({@code autoFlush=false}) ne radi ništa.
     */
    private void queueAutoCompactionIfNeededLocked() {
        ExecutorService worker = maintenanceWorker;
        if (worker == null || closed || state == EngineState.FAILED || autoCompaction != AutoCompaction.IDLE
                || tables.size() < config.compactionThreshold()) {
            return;
        }
        autoCompaction = AutoCompaction.QUEUED;
        autoCompactionsScheduled.incrementAndGet();
        try {
            worker.execute(this::autoCompactionJob);
        } catch (RejectedExecutionException e) {
            autoCompaction = AutoCompaction.IDLE; // close() je u toku
        }
    }

    private void autoCompactionJob() {
        boolean succeeded = false;
        try {
            while (flushOldestImmutable(false, null) != null) {
                // flush koji čeka ima prednost pred compaction-om (odeljak 20.1)
            }
            compactAll(true);
            succeeded = true;
        } catch (RuntimeException e) {
            // Već je u logu i statusu. Bez ponavljanja u petlji: sledeće objavljivanje manifesta ili ručni poziv.
        } finally {
            engineLock.writeLock().lock();
            try {
                autoCompaction = AutoCompaction.IDLE;
                if (succeeded) {
                    queueAutoCompactionIfNeededLocked();   // po završetku posla: provera ponovo (odeljak 20.1)
                }
            } finally {
                engineLock.writeLock().unlock();
            }
        }
    }

    /**
     * Jedan major compaction (odeljak 20.3, koraci 1-10), pod {@code maintenanceLock}. Izgradnja izlaza (koraci 2-5)
     * teče BEZ engineLock-a; izbor, revalidacija, objavljivanje, zamena pogleda i brisanje su pod njim.
     *
     * @param automatic {@code true}: traži bar {@code compactionThreshold} tabela; {@code false}: bar 2
     */
    private CompactionResult compactAll(boolean automatic) {
        return compactAll(automatic, null);
    }

    private CompactionResult compactAll(boolean automatic, RequestContext request) {
        maintenanceLock.lock();
        boolean started = false;
        try {
            checkDeadlineBeforeStart(request);
            // Korak 1: stabilan snapshot SVIH objavljenih tabela, njihovi metapodaci i osnovna generacija manifesta.
            List<SSTable> inputs;
            List<Manifest.TableEntry> inputEntries;
            long baseGeneration;
            long outputId;
            EngineStats.Cells compactionCells;
            engineLock.writeLock().lock();
            try {
                requireUsable();
                Manifest base = manifestStore.current();
                if (base.sstables().size() < (automatic ? config.compactionThreshold() : 2)) {
                    return new CompactionResult(false, List.of(), OptionalLong.empty(), base.generation(),
                            base.flushedThroughSequence());
                }
                inputEntries = List.copyOf(base.sstables());
                inputs = List.copyOf(tables);
                baseGeneration = base.generation();
                outputId = tableIds.allocate();
                started = true;
                compactionCells = stats.cells();              // jedna epoha za par pokušaj -> objava
                compactionCells.compactionAttempts.incrementAndGet();   // izabran skup od >= 2 ulaza počinje izgradnju izlaza
                board.maintenance(MaintenanceOperation.COMPACTION, MaintenancePhase.CAPTURE, null,
                        inputEntries.stream().map(Manifest.TableEntry::tableId).sorted().toList());
                if (automatic) {
                    autoCompaction = AutoCompaction.RUNNING;
                } else {
                    manualCompactionRunning = true;
                }
            } finally {
                engineLock.writeLock().unlock();
            }
            List<Long> inputIds = inputEntries.stream().map(Manifest.TableEntry::tableId).sorted().toList();

            Path tmp = SSTableWriter.newTmpPath(directory.layout(), outputId);
            SSTable output = null;
            boolean published = false;
            boolean ambiguous = false;
            boolean obsoleteTouched = false;
            try {
                board.phase(MaintenancePhase.WRITE_OUTPUT);   // B hook-a je izgradnja izlaza
                failpoints.hit(Failpoints.COMPACTION_AFTER_SELECTION_BEFORE_OUTPUT, null, Failpoints.KEY_OUTPUT_TABLE_ID, outputId);

                // Koraci 2-3: dva prolaza (prvi samo broji jedinstvene ključeve, jer Bloom filter traži tačan broj
                // zapisa: DESIGN.md), pa upis u privremeni izlaz; writer ga sam proverava produkcionim čitačem.
                long unique = countUniqueKeys(inputs);
                SSTableMeta meta = SSTableWriter.write(tmp, outputId, new CompactionMerge(allOf(inputs)), unique, stats);
                if (meta.entryCount() != unique) {
                    throw new IllegalStateException("compaction output has " + meta.entryCount()
                            + " records, the counting pass found " + unique);
                }
                // Koraci 3-5: force izlaza, atomsko preimenovanje bez zamene, force sst/.
                SSTableWriter.finalizeFile(directory.layout(), tmp, outputId, io, failpoints, board::phase);
                output = SSTable.open(directory.layout().sstFile(outputId), outputId, stats);
                board.phase(MaintenancePhase.PUBLISH_MANIFEST);   // B hook-a je objavljivanje manifesta
                failpoints.hit(Failpoints.COMPACTION_AFTER_OUTPUT_FINALIZE_BEFORE_MANIFEST, null,
                        Failpoints.KEY_OUTPUT_TABLE_ID, outputId);

                // Koraci 6-9 pod engineLock-om.
                engineLock.writeLock().lock();
                try {
                    requireUsable();
                    Manifest current = manifestStore.current();
                    // Korak 6: svaki izabrani ulaz je još objavljen i referencira isti nepromenljivi fajl.
                    Map<Long, Manifest.TableEntry> now = new java.util.HashMap<>();
                    current.sstables().forEach(e -> now.put(e.tableId(), e));
                    for (Manifest.TableEntry e : inputEntries) {
                        if (!e.equals(now.get(e.tableId()))) {
                            throw new IllegalStateException("compaction input table " + e.tableId()
                                    + " is no longer published as selected (base generation " + baseGeneration
                                    + ", current " + current.generation() + "); the output is discarded");
                        }
                    }
                    Set<SSTable> selected = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                    selected.addAll(inputs);
                    for (SSTable t : selected) {
                        if (!tables.contains(t)) {
                            throw new IllegalStateException("compaction input " + t.path().getFileName()
                                    + " is no longer in the read view; the output is discarded");
                        }
                    }

                    // Korak 7: ceo nov manifest nad NAJNOVIJIM stanjem; nepovezane tabele ostaju; H se čuva.
                    List<Manifest.TableEntry> entries = new ArrayList<>();
                    for (Manifest.TableEntry e : current.sstables()) {
                        if (!inputIds.contains(e.tableId())) {
                            entries.add(e);
                        }
                    }
                    entries.add(Manifest.TableEntry.of(meta));
                    entries.sort(Comparator.comparingLong(Manifest.TableEntry::tableId));
                    Manifest next = new Manifest(current.generation() + 1, tableIds.nextTableId(),
                            current.flushedThroughSequence(), entries);
                    try {
                        manifestStore.publish(next);
                    } catch (ManifestStore.AmbiguousPublishException e) {
                        ambiguous = true;          // nov manifest je možda trajan: ni izlaz ni ulazi se NE brišu
                        fail("MANIFEST_PUBLISH_AMBIGUOUS", "manifest publication is ambiguous: " + e.getMessage(), e);
                        throw new EngineFailedException("compaction outcome is uncertain: " + failureReason, e);
                    }
                    published = true;

                    // Korak 8: nov pogled atomski; od sada nijedan čitalac ne vidi zamenjene tabele.
                    List<SSTable> view = new ArrayList<>();
                    for (SSTable t : tables) {
                        if (!selected.contains(t)) {
                            view.add(t);
                        }
                    }
                    view.add(output);
                    view.sort(Comparator.comparingLong(t -> t.meta().tableId()));
                    tables = List.copyOf(view);
                    compactionCells.compactionPublications.incrementAndGet();   // posle manifesta i zamenskog pogleda (odeljak 24)
                    board.compactionPublished(next, tables);          // faza RETIRE_INPUTS
                    compactionsPublished++;
                    lastCompactionError = null;
                    log(System.Logger.Level.INFO, "compaction.published", "operation", "COMPACTION",
                            "maintenancePhase", MaintenancePhase.RETIRE_INPUTS.name(), "sstableId", outputId,
                            "inputTableIds", inputIds.toString(), "recordCount", meta.entryCount(),
                            "manifestGeneration", next.generation(), "sequence", next.flushedThroughSequence());
                    queueAutoCompactionIfNeededLocked();

                    // Korak 9: GET/SCAN drže read lock do kraja čitanja, a mi write lock: nijedan čitalac ne može
                    // da koristi zamenjene tabele. Zatvori njihove handle-ove pa obriši fajlove; greška je bezopasna.
                    closeTables(inputs, this);
                    try {
                        failpoints.hit(Failpoints.COMPACTION_AFTER_MANIFEST_PUBLISH_BEFORE_INPUT_DELETE, null,
                                Failpoints.KEY_OUTPUT_TABLE_ID, outputId);
                        for (Manifest.TableEntry e : inputEntries) {
                            obsoleteTouched |= Files.deleteIfExists(directory.layout().sstFile(e.tableId()));
                        }
                    } catch (IOException | RuntimeException e) {
                        log(System.Logger.Level.WARNING, StructuredLog.cause(e, "event.detail",
                                "compaction.input-cleanup-failed", "operation", "COMPACTION",
                                "maintenancePhase", MaintenancePhase.RETIRE_INPUTS.name(),
                                "inputTableIds", inputIds.toString(), "harmless", true));
                    }
                } finally {
                    engineLock.writeLock().unlock();
                }
            } catch (EngineFailedException e) {
                if (!ambiguous) {
                    board.phase(MaintenancePhase.CLEANUP);
                    discardTemporary(tmp);
                    discardOrphan(directory.layout().sstFile(outputId));
                }
                closeQuietlyTable(output);
                throw e;
            } catch (IOException | RuntimeException e) {
                // Pre objavljivanja: stari skup je merodavan. Izlaz (privremeni i konačan) se uklanja.
                board.phase(MaintenancePhase.CLEANUP);
                discardTemporary(tmp);
                if (!published) {
                    discardOrphan(directory.layout().sstFile(outputId));
                    closeQuietlyTable(output);
                }
                engineLock.writeLock().lock();
                try {
                    compactionFailures++;
                    lastCompactionError = String.valueOf(e);
                } finally {
                    engineLock.writeLock().unlock();
                }
                log(System.Logger.Level.WARNING, StructuredLog.cause(e, "event.detail", "compaction.failed",
                        "operation", "COMPACTION", "sstableId", outputId, "inputTableIds", inputIds.toString()));
                if (e instanceof IllegalStateException ise && closedMessage(ise)) {
                    throw ise;
                }
                throw new CompactionFailedException("compaction failed before publication: " + e.getMessage(), e);
            }

            // Korak 10: force sst/ posle brisanja; greška je bezopasna (oporavak čisti orphan fajlove).
            if (obsoleteTouched) {
                board.phase(MaintenancePhase.CLEANUP);
                try {
                    io.forceDirectory(directory.layout().sstDir());
                } catch (IOException | RuntimeException e) {
                    log(System.Logger.Level.WARNING, StructuredLog.cause(e, "event.detail",
                            "compaction.directory-force-failed", "operation", "COMPACTION",
                            "maintenancePhase", MaintenancePhase.CLEANUP.name(), "harmless", true));
                }
            }
            engineLock.readLock().lock();
            try {
                Manifest m = manifestStore.current();
                return new CompactionResult(true, inputIds, OptionalLong.of(outputId), m.generation(),
                        m.flushedThroughSequence());
            } finally {
                engineLock.readLock().unlock();
            }
        } finally {
            if (started) {
                board.maintenanceIdle();   // IDLE i na putanji greške; pod maintenanceLock-om
            }
            if (started && !automatic) {
                engineLock.writeLock().lock();
                try {
                    manualCompactionRunning = false;
                } finally {
                    engineLock.writeLock().unlock();
                }
            }
            maintenanceLock.unlock();
        }
    }

    private static List<Iterator<InternalRecord>> allOf(List<SSTable> inputs) {
        List<Iterator<InternalRecord>> iterators = new ArrayList<>();
        for (SSTable t : inputs) {
            iterators.add(t.all());
        }
        return iterators;
    }

    private static long countUniqueKeys(List<SSTable> inputs) {
        CompactionMerge merge = new CompactionMerge(allOf(inputs));
        long count = 0;
        while (merge.hasNext()) {
            merge.next();
            count++;
        }
        return count;
    }

    /** Samo za testove: koliko je automatskih compaction poslova ikada stavljeno u red. */
    long autoCompactionsScheduledForTests() {
        return autoCompactionsScheduled.get();
    }

    /**
     * Oslobađa WAL kanal i {@code LOCK}. Ne dodaje trajnost: svaka potvrđena mutacija je već forsirana,
     * pa je zatvaranje sa stanovišta podataka ekvivalentno padu procesa.
     */
    @Override
    public void close() {
        engineLock.writeLock().lock();
        try {
            if (closed) {
                return;
            }
            closed = true;                 // flush u toku će pri revalidaciji odustati i ukloniti svoj izlaz
            writersMayProceed.signalAll();
        } finally {
            engineLock.writeLock().unlock();
        }
        if (maintenanceWorker != null) {
            maintenanceWorker.shutdown();
        }
        maintenanceCallers.shutdown();
        maintenanceLock.lock();            // sačekaj flush koji je u toku (maintenanceLock -> engineLock)
        try {
            engineLock.writeLock().lock();
            try {
                closeQuietly(active.wal(), this);
                closeTables(tables, this);
                directory.close();
            } finally {
                engineLock.writeLock().unlock();
            }
        } finally {
            maintenanceLock.unlock();
        }
    }

    private static void closeTables(List<SSTable> toClose) {
        closeTables(toClose, null);
    }

    private static void closeTables(List<SSTable> toClose, Engine logger) {
        for (SSTable t : toClose) {
            try {
                t.close();
            } catch (IOException e) {
                emitClose(logger, StructuredLog.cause(e, "event.detail", "close.sstable-failed",
                        "file", t.path().getFileName().toString()));
            }
        }
    }

    private static void closeQuietly(WalWriter writer) {
        closeQuietly(writer, null);
    }

    private static void closeQuietly(WalWriter writer, Engine logger) {
        try {
            writer.close();
        } catch (IOException e) {
            emitClose(logger, StructuredLog.cause(e, "event.detail", "close.wal-failed",
                    "walSegment", writer.segmentId()));
        }
    }

    /** Greška pri zatvaranju: sa engine-om u zapis ulaze nodeId i lifecycle, bez njega (neuspelo otvaranje) samo polja. */
    private static void emitClose(Engine logger, Object[] causeFields) {
        if (logger != null) {
            logger.log(System.Logger.Level.WARNING, causeFields);
        } else {
            StructuredLog.emit(System.Logger.Level.WARNING, (String) causeFields[1],
                    java.util.Arrays.copyOfRange(causeFields, 2, causeFields.length));
        }
    }
}
