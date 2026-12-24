package dlsm.engine;

import dlsm.engine.StorageStatus.MaintenanceInfo;
import dlsm.engine.StorageStatus.MaintenanceOperation;
import dlsm.engine.StorageStatus.MaintenancePhase;
import dlsm.engine.StorageStatus.WalRole;
import dlsm.engine.StorageStatus.WalSegment;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Ogledalo stanja za status (odeljak 24), odvojeno od {@code engineLock}-a.
 *
 * <p><b>Zašto.</b> Upis zaglavljen na {@code PAUSE} ({@code wal.after-append.before-sync},
 * {@code memtable.after-apply.before-response}) drži {@code engineLock} write, a status mora i tada da odgovori.
 * Zato {@link #snapshot()} NE uzima {@code engineLock} ni {@code maintenanceLock}: uzima samo {@code lock} ove klase.
 *
 * <p><b>Pravila koja daju dokaz bez zaglavljivanja i bez nekonzistentnosti</b> (DESIGN.md, odeljak 9):
 * <ol>
 *   <li>{@code lock} je list-brava: pod njom se ne uzima nijedna druga brava, ne radi I/O, ne poziva failpoint hook
 *       niti tuđ kod. Zato nijedna nit ne može držati {@code lock} dok čeka na nešto što drži zaglavljen pisac.</li>
 *   <li>Redosled brava je {@code maintenanceLock → engineLock → lock}; status uzima samo poslednju.</li>
 *   <li>Strukturne promene (rotacija, flush, compaction, promena režima) su JEDAN poziv po promeni i menjaju sve
 *       povezano pod istom bravom; male brojke po mutaciji ({@link #walDurable}, {@link #applied}) takođe.
 *       Čitalac vidi ili stanje pre ili posle, nikad pola. {@code sstableCount} se ne čuva: izvodi se iz iste
 *       liste kao niz {@code sstables}, pa ne mogu da se razlikuju.</li>
 *   <li>Cena po mutaciji: tri kratke sekcije (redni broj, force, primena), bez alokacije osim zamene malog zapisa.</li>
 * </ol>
 * Engine ostaje izvor istine; ovo ogledalo se ažurira na istim mestima gde se menja stanje, a testovi ga porede
 * sa stvarnim stanjem (manifest, tabele, MemTable).
 */
final class StatusBoard {

    /** Nepromenljiva generacija: brojke se pri rotaciji preuzimaju od aktivne i ne menjaju se do flush-a. */
    private record Immutable(long generation, long entryCount, long logicalBytes, long minSequence,
                             long maxSequence, List<Long> walSegmentIds) {
    }

    private final Object lock = new Object();
    private final String nodeId;
    private final EngineStats stats;

    // ---- sve ispod čuva `lock` ----
    private EngineState state = EngineState.RECOVERING;
    private String fatalCode;
    private String fatalMessage;
    private long nextSequence = 1;
    private boolean exhausted;
    private long lastAccepted;
    private long lastDurable;
    private int writersWaiting;

    private long activeGeneration;
    private long activeWalId;
    private long activeEntries;
    private long activeBytes;
    private long activeMin;          // 0 = nema
    private long activeMax;
    private boolean rotationRequired;
    private long walMin;             // aktivni WAL segment; 0 = nema
    private long walMax;
    private long walSize;

    private Immutable immutable;
    private List<WalSegment> otherWal = List.of();   // IMMUTABLE i COVERED_PENDING_DELETE segmenti

    private long manifestGeneration;
    private long nextTableId = 1;
    private long flushedThrough;
    private List<StorageStatus.SstableInfo> sstables = List.of();

    private MaintenanceInfo maintenance = MaintenanceInfo.IDLE;

    StatusBoard(String nodeId, EngineStats stats) {
        this.nodeId = nodeId;
        this.stats = stats;
    }

    // ================= promene stanja (pozivaju se pod bravama engine-a; ovde samo `lock`) =================

    void state(EngineState next, String fatalCode, String fatalMessage) {
        synchronized (lock) {
            this.state = next;
            if (next == EngineState.FAILED) {
                this.fatalCode = fatalCode == null ? "UNKNOWN" : fatalCode;
                this.fatalMessage = fatalMessage == null ? "" : fatalMessage;
            }
        }
    }

    void writersWaiting(int count) {
        synchronized (lock) {
            this.writersWaiting = count;
        }
    }

    /** Posle dodele broja; {@code exhausted}: poslednji važeći broj je dodeljen (ili oporavljen). */
    void nextSequence(long next, boolean exhausted) {
        synchronized (lock) {
            this.nextSequence = next;
            this.exhausted = exhausted;
        }
    }

    /**
     * Odmah posle dopisivanja celog okvira (pre force-a): WAL segment opisuje stvaran fajl, pa mu veličina i opseg
     * rednih brojeva već uključuju okvir. {@code lastDurableSequence} se NE menja: to radi tek {@link #walDurable}.
     */
    void walAppended(long sequence, long walSizeBytes) {
        synchronized (lock) {
            if (walMin == 0) {
                walMin = sequence;
            }
            walMax = sequence;
            walSize = walSizeBytes;
        }
    }

    /** Odmah posle uspešnog force-a: tek tada zapis ulazi u {@code lastDurableSequence}. */
    void walDurable(long sequence) {
        synchronized (lock) {
            lastDurable = Math.max(lastDurable, sequence);
        }
    }

    /** Neuspeo append/force: u fajlu mogu biti delimično dopisani bajtovi; veličina je stvarna, opseg nepromenjen. */
    void walSize(long walSizeBytes) {
        synchronized (lock) {
            walSize = walSizeBytes;
        }
    }

    /** Posle primene na aktivnu MemTable: zapis je vidljiv. Brojke se čitaju pod {@code engineLock} write. */
    void applied(long sequence, MemTable table, boolean rotationRequired) {
        synchronized (lock) {
            lastAccepted = Math.max(lastAccepted, sequence);
            activeEntries = table.size();
            activeBytes = table.logicalBytes();
            activeMin = table.minSequence();
            activeMax = table.maxSequence();
            this.rotationRequired = rotationRequired;
        }
    }

    /** Rotacija: aktivna generacija i njen WAL postaju nepromenljivi, nov prazan par je aktivan. */
    void rotated(long newGeneration, long newWalId, long newWalHeaderBytes, long oldWalId) {
        synchronized (lock) {
            immutable = new Immutable(activeGeneration, activeEntries, activeBytes, activeMin, activeMax,
                    List.of(oldWalId));
            List<WalSegment> others = new ArrayList<>(otherWal);
            others.add(new WalSegment(oldWalId, WalRole.IMMUTABLE, orNull(walMin), orNull(walMax), walSize));
            otherWal = List.copyOf(others);
            activeGeneration = newGeneration;
            activeWalId = newWalId;
            activeEntries = 0;
            activeBytes = 0;
            activeMin = 0;
            activeMax = 0;
            rotationRequired = false;
            walMin = 0;
            walMax = 0;
            walSize = newWalHeaderBytes;
        }
    }

    /**
     * Oporavak (pre {@code READY}): stanje posle koraka 3-12 iz odeljka 21.1. {@code recovered} je oporavljena
     * nepromenljiva generacija ili {@code null}.
     */
    void recovered(Manifest manifest, List<SSTable> tables, long highestSequence, long activeGeneration,
                   long activeWalId, long activeWalHeaderBytes, MemTable recovered, List<Long> recoveredWalIds,
                   List<WalSegment> recoveredSegments, long recoveredGeneration) {
        synchronized (lock) {
            setManifest(manifest, tables);
            lastAccepted = highestSequence;
            lastDurable = highestSequence;
            this.activeGeneration = activeGeneration;
            this.activeWalId = activeWalId;
            walSize = activeWalHeaderBytes;
            if (recovered != null) {
                immutable = new Immutable(recoveredGeneration, recovered.size(), recovered.logicalBytes(),
                        recovered.minSequence(), recovered.maxSequence(), List.copyOf(recoveredWalIds));
                otherWal = List.copyOf(recoveredSegments);
            }
        }
    }

    /** Objavljen flush: nov manifest i pogled, nepromenljiva generacija nestaje, njen WAL čeka brisanje. */
    void flushPublished(Manifest manifest, List<SSTable> tables) {
        synchronized (lock) {
            setManifest(manifest, tables);
            immutable = null;
            List<WalSegment> others = new ArrayList<>();
            for (WalSegment s : otherWal) {
                others.add(s.role() == WalRole.IMMUTABLE
                        ? new WalSegment(s.segmentId(), WalRole.COVERED_PENDING_DELETE, s.minSequence(),
                                s.maxSequence(), s.sizeBytes())
                        : s);
            }
            otherWal = List.copyOf(others);
            maintenance = new MaintenanceInfo(maintenance.operation(), MaintenancePhase.RETIRE_INPUTS,
                    maintenance.targetSequence(), maintenance.inputTableIds());
        }
    }

    /** Objavljen compaction: nov manifest i pogled; zamenjeni ulazi se tek brišu (RETIRE_INPUTS). */
    void compactionPublished(Manifest manifest, List<SSTable> tables) {
        synchronized (lock) {
            setManifest(manifest, tables);
            maintenance = new MaintenanceInfo(maintenance.operation(), MaintenancePhase.RETIRE_INPUTS,
                    maintenance.targetSequence(), maintenance.inputTableIds());
        }
    }

    /** WAL segment je zaista obrisan: nestaje iz liste. */
    void walRemoved(long segmentId) {
        synchronized (lock) {
            List<WalSegment> others = new ArrayList<>(otherWal);
            others.removeIf(s -> s.segmentId() == segmentId);
            otherWal = List.copyOf(others);
        }
    }

    void maintenance(MaintenanceOperation operation, MaintenancePhase phase, Long targetSequence,
                     List<Long> inputTableIds) {
        synchronized (lock) {
            maintenance = new MaintenanceInfo(operation, phase, targetSequence, List.copyOf(inputTableIds));
        }
    }

    /** Menja samo fazu tekuće operacije; posle {@link #maintenanceIdle()} je bez dejstva. */
    void phase(MaintenancePhase phase) {
        synchronized (lock) {
            if (maintenance.operation() != MaintenanceOperation.NONE) {
                maintenance = new MaintenanceInfo(maintenance.operation(), phase, maintenance.targetSequence(),
                        maintenance.inputTableIds());
            }
        }
    }

    void maintenanceIdle() {
        synchronized (lock) {
            maintenance = MaintenanceInfo.IDLE;
        }
    }

    private void setManifest(Manifest manifest, List<SSTable> tables) {
        manifestGeneration = manifest.generation();
        nextTableId = manifest.nextTableId();
        flushedThrough = manifest.flushedThroughSequence();
        List<StorageStatus.SstableInfo> infos = new ArrayList<>(tables.size());
        for (SSTable t : tables) {
            SSTableMeta m = t.meta();
            infos.add(new StorageStatus.SstableInfo(m.tableId(), DataLayout.sstFileName(m.tableId()), m.minKey(),
                    m.maxKey(), m.minSequence(), m.maxSequence(), m.entryCount(), m.sizeBytes()));
        }
        infos.sort(Comparator.comparingLong(StorageStatus.SstableInfo::tableId));
        sstables = List.copyOf(infos);
    }

    // ================= snapshot =================

    /** Jedan interno konzistentan snimak; ne uzima nijednu bravu engine-a. */
    Snapshot snapshot() {
        // Brojači imaju sopstvenu list-bravu (EngineStats.gate); čitaju se PRE `lock`-a da se brave ne ugnežđavaju.
        StorageStatus.Stats counters = stats.snapshot();
        StorageStatus.ManifestInfo manifestInfo;
        StorageStatus storage;
        long accepted;
        long durable;
        synchronized (lock) {
            List<WalSegment> segments = new ArrayList<>(otherWal);
            segments.add(new WalSegment(activeWalId, WalRole.ACTIVE, orNull(walMin), orNull(walMax), walSize));
            segments.sort(Comparator.comparingLong(WalSegment::segmentId));
            StorageStatus.ImmutableMemtable imm = immutable == null ? null
                    : new StorageStatus.ImmutableMemtable(immutable.generation(), immutable.entryCount(),
                            immutable.logicalBytes(), orNull(immutable.minSequence()), orNull(immutable.maxSequence()),
                            immutable.walSegmentIds());
            StorageStatus.FatalError fatal = state == EngineState.FAILED
                    ? new StorageStatus.FatalError(fatalCode, fatalMessage) : null;
            manifestInfo = new StorageStatus.ManifestInfo(manifestGeneration, nextTableId, flushedThrough,
                    sstables.size());
            storage = new StorageStatus(StorageStatus.PROTOCOL_VERSION, nodeId, state.lifecycle(), state,
                    state == EngineState.BACKPRESSURED, writersWaiting, fatal, exhausted ? null : nextSequence,
                    new StorageStatus.ActiveMemtable(activeGeneration, activeWalId, activeEntries, activeBytes,
                            orNull(activeMin), orNull(activeMax), rotationRequired),
                    imm, segments, manifestInfo, sstables, maintenance, counters);
            accepted = lastAccepted;
            durable = lastDurable;
        }
        return new Snapshot(storage, accepted, durable);
    }

    private static Long orNull(long sequence) {
        return sequence == 0 ? null : sequence;
    }

    /** Snimak skladišta uz dva redna broja za zajednički status. */
    record Snapshot(StorageStatus storage, long lastAcceptedSequence, long lastDurableSequence) {

        NodeStatus node() {
            StorageStatus s = storage;
            return new NodeStatus(StorageStatus.PROTOCOL_VERSION, s.nodeId(), "STORAGE", s.lifecycle(), 0, null,
                    List.of(new NodeStatus.Partition(0, "PRIMARY", 0, s.lifecycle() == EngineState.Lifecycle.READY,
                            lastAcceptedSequence, lastDurableSequence)),
                    new NodeStatus.StandaloneStorage(s.engineMode(), s.manifest().generation(),
                            s.manifest().flushedThroughSequence(), s.activeMemtable().walSegmentId(),
                            s.manifest().sstableCount(), s.writeBackpressure()));
        }
    }
}
