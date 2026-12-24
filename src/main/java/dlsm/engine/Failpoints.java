package dlsm.engine;

import static dlsm.engine.FailpointAction.CRASH;
import static dlsm.engine.FailpointAction.IO_ERROR;
import static dlsm.engine.FailpointAction.PAUSE;
import static dlsm.engine.FailpointAction.RETURN_ERROR;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Imena i katalog failpoint-a (CP1 odeljak 26.1). Konvencija "after-A.before-B": dostizanje hook-a dokazuje da je A
 * završeno, PAUSE blokira pre B, CRASH staje pre B, IO_ERROR sprečava B (B vraća ubrizgan otkaz).
 */
public final class Failpoints {

    public static final String WAL_BEFORE_APPEND = "wal.before-append";
    public static final String WAL_AFTER_RECORD_PREFIX = "wal.after-record-prefix";
    public static final String WAL_AFTER_APPEND_BEFORE_SYNC = "wal.after-append.before-sync";
    public static final String WAL_AFTER_SYNC_BEFORE_MEMTABLE = "wal.after-sync.before-memtable";
    public static final String MEMTABLE_AFTER_APPLY_BEFORE_RESPONSE = "memtable.after-apply.before-response";
    public static final String ROTATION_AFTER_NEW_WAL_SYNC_BEFORE_SWITCH = "rotation.after-new-wal-sync.before-switch";
    public static final String ROTATION_AFTER_SWITCH_BEFORE_FLUSH = "rotation.after-switch.before-flush";
    public static final String SCAN_AFTER_SNAPSHOT_BEFORE_MERGE = "scan.after-snapshot.before-merge";
    public static final String SSTABLE_AFTER_WRITE_BEFORE_SYNC = "sstable.after-write.before-sync";
    public static final String SSTABLE_AFTER_SYNC_BEFORE_RENAME = "sstable.after-sync.before-rename";
    public static final String SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC = "sstable.after-rename.before-directory-sync";
    public static final String MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME = "manifest.after-temp-sync.before-rename";
    public static final String MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC = "manifest.after-rename.before-directory-sync";
    public static final String FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST = "flush.after-sstable-finalize.before-manifest";
    public static final String FLUSH_AFTER_MANIFEST_PUBLISH_BEFORE_WAL_DELETE = "flush.after-manifest-publish.before-wal-delete";
    public static final String COMPACTION_AFTER_SELECTION_BEFORE_OUTPUT = "compaction.after-selection.before-output";
    public static final String COMPACTION_AFTER_OUTPUT_FINALIZE_BEFORE_MANIFEST = "compaction.after-output-finalize.before-manifest";
    public static final String COMPACTION_AFTER_MANIFEST_PUBLISH_BEFORE_INPUT_DELETE = "compaction.after-manifest-publish.before-input-delete";
    public static final String RECOVERY_AFTER_MANIFEST_LOAD = "recovery.after-manifest-load";
    public static final String RECOVERY_AFTER_WAL_TAIL_TRUNCATE = "recovery.after-wal-tail-truncate";
    public static final String RECOVERY_AFTER_WAL_REPLAY_BEFORE_READY = "recovery.after-wal-replay.before-ready";

    /** Ključevi konteksta hook-a. */
    public static final String KEY_REQUEST_ID = "requestId";
    /** Svi hook-ovi: sintetička particija (odeljak 24); uvek 0. */
    public static final String KEY_PARTITION_ID = "partitionId";
    /** Svi hook-ovi: epoha particije (Checkpoint 1 je jedna, nepromenljiva); uvek 0. */
    public static final String KEY_EPOCH = "epoch";
    public static final String KEY_WAL_SEGMENT_ID = "walSegmentId";
    public static final String KEY_SEQUENCE = "sequence";
    public static final String KEY_TABLE_ID = "tableId";
    public static final String KEY_MANIFEST_GENERATION = "manifestGeneration";
    public static final String KEY_OUTPUT_TABLE_ID = "outputTableId";

    /** Jedno implementirano ime: podržane akcije i ključevi konteksta koji se smeju koristiti kao filteri. */
    public record Spec(String name, Set<FailpointAction> actions, Set<String> contextKeys) {
    }

    private static final Map<String, Spec> SPECS = new LinkedHashMap<>();

    private static void add(String name, Set<FailpointAction> extra, String... keys) {
        Set<FailpointAction> actions = EnumSet.of(PAUSE, CRASH);
        actions.addAll(extra);
        Set<String> all = new java.util.LinkedHashSet<>(List.of(keys));
        all.add(KEY_PARTITION_ID);
        all.add(KEY_EPOCH);
        SPECS.put(name, new Spec(name, Set.copyOf(actions), Set.copyOf(all)));
    }

    private static final Set<FailpointAction> NONE = EnumSet.noneOf(FailpointAction.class);
    private static final Set<FailpointAction> IO = EnumSet.of(IO_ERROR);
    private static final Set<FailpointAction> RET = EnumSet.of(RETURN_ERROR);

    static {
        add(WAL_BEFORE_APPEND, IO, KEY_REQUEST_ID, KEY_WAL_SEGMENT_ID);
        add(WAL_AFTER_RECORD_PREFIX, IO, KEY_REQUEST_ID, KEY_WAL_SEGMENT_ID);
        add(WAL_AFTER_APPEND_BEFORE_SYNC, IO, KEY_REQUEST_ID, KEY_WAL_SEGMENT_ID);
        add(WAL_AFTER_SYNC_BEFORE_MEMTABLE, RET, KEY_REQUEST_ID, KEY_SEQUENCE);
        add(MEMTABLE_AFTER_APPLY_BEFORE_RESPONSE, RET, KEY_REQUEST_ID, KEY_SEQUENCE);
        add(ROTATION_AFTER_NEW_WAL_SYNC_BEFORE_SWITCH, RET, KEY_REQUEST_ID, KEY_WAL_SEGMENT_ID);
        add(ROTATION_AFTER_SWITCH_BEFORE_FLUSH, NONE, KEY_REQUEST_ID, KEY_WAL_SEGMENT_ID);
        add(SCAN_AFTER_SNAPSHOT_BEFORE_MERGE, RET, KEY_REQUEST_ID);
        add(SSTABLE_AFTER_WRITE_BEFORE_SYNC, IO, KEY_TABLE_ID);
        add(SSTABLE_AFTER_SYNC_BEFORE_RENAME, IO, KEY_TABLE_ID);
        add(SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, IO, KEY_TABLE_ID);
        add(MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME, IO, KEY_MANIFEST_GENERATION);
        add(MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, IO, KEY_MANIFEST_GENERATION);
        add(FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST, RET, KEY_TABLE_ID);
        add(FLUSH_AFTER_MANIFEST_PUBLISH_BEFORE_WAL_DELETE, RET, KEY_TABLE_ID);
        add(COMPACTION_AFTER_SELECTION_BEFORE_OUTPUT, RET, KEY_OUTPUT_TABLE_ID);
        add(COMPACTION_AFTER_OUTPUT_FINALIZE_BEFORE_MANIFEST, RET, KEY_OUTPUT_TABLE_ID);
        add(COMPACTION_AFTER_MANIFEST_PUBLISH_BEFORE_INPUT_DELETE, RET, KEY_OUTPUT_TABLE_ID);
        add(RECOVERY_AFTER_MANIFEST_LOAD, NONE);
        add(RECOVERY_AFTER_WAL_TAIL_TRUNCATE, NONE);
        add(RECOVERY_AFTER_WAL_REPLAY_BEFORE_READY, NONE);
    }

    private Failpoints() {
    }

    /** Sva implementirana imena u redosledu iz odeljka 26.1. */
    public static List<Spec> all() {
        return new ArrayList<>(SPECS.values());
    }

    static Spec spec(String name) {
        return SPECS.get(name);
    }
}
