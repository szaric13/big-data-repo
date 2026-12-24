package dlsm.engine;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ishod pokretanja za gornji sloj ({@link Engine#openOrFailed}): ili spreman {@link Engine}, ili opis neuspeha sa
 * životnim ciklusom {@code FAILED}, {@code lastFatalError} i dijagnostikom (kategorija, fajl, pomeraj). Čvor u neuspelom
 * pokretanju ne prima nikakav KV saobraćaj: nema {@code Engine} objekta koji bi ga primio.
 *
 * @param engine         spreman engine, ili {@code null} ako pokretanje nije uspelo
 * @param nodeStatus     zajednički status čvora (lifecycle {@code FAILED} i {@code ready=false} kod neuspeha)
 * @param lastFatalError {@code null} kod uspeha; inače {@code {code, message}}
 * @param diagnostics    {@code null} kod uspeha; inače polja o oštećenju ili uzroku
 */
public record StartupResult(Engine engine, NodeStatus nodeStatus, StorageStatus.FatalError lastFatalError,
                            Diagnostics diagnostics) {

    /**
     * @param category kategorija oštećenja ({@link CorruptionCategory}) ili {@code null} ako uzrok nije oštećenje
     * @param file     ime fajla ili {@code null}
     * @param offset   pomeraj u fajlu ili {@code -1}
     * @param cause    ime tipa izuzetka
     */
    public record Diagnostics(String category, String file, long offset, String cause) {
    }

    public boolean ready() {
        return engine != null;
    }

    /** Status za {@code GET /admin/v1/status}: kod neuspeha uz zajednički status stoje lastFatalError i dijagnostika. */
    public String toJson() {
        Map<String, Object> root = new LinkedHashMap<>(nodeStatus.toMap());
        if (lastFatalError != null) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("code", lastFatalError.code());
            e.put("message", lastFatalError.message());
            root.put("lastFatalError", e);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("category", diagnostics.category());
            d.put("file", diagnostics.file());
            d.put("offset", diagnostics.offset());
            d.put("cause", diagnostics.cause());
            root.put("diagnostics", d);
        }
        return JsonWriter.write(root);
    }

    static StartupResult ready(Engine engine) {
        return new StartupResult(engine, engine.nodeStatus(), null, null);
    }

    static StartupResult failed(EngineConfig config, Throwable t) {
        CorruptionInfo corruption = CorruptionInfo.find(t);
        Throwable root = corruption instanceof Throwable r ? r : t;
        String code;
        if (root instanceof WalCorruptionException) {
            code = "WAL_CORRUPT";
        } else if (root instanceof SSTableCorruptionException) {
            code = "SSTABLE_CORRUPT";
        } else if (t instanceof ManifestException) {
            code = "MANIFEST_INVALID";
        } else if (t instanceof DataDirectoryException) {
            code = "DATA_DIRECTORY_INVALID";
        } else if (t instanceof TestConfigurationException || t instanceof FailpointConfigException) {
            code = "TEST_CONFIGURATION_INVALID";
        } else if (t instanceof java.io.IOException) {
            code = "STARTUP_IO_ERROR";
        } else {
            code = "STARTUP_INTERNAL_ERROR";
        }
        String category = null;
        String file = null;
        long offset = -1;
        if (corruption != null) {
            category = corruption.category().name();
            file = corruption.file();
            offset = corruption.offset();
        }
        Diagnostics diagnostics = new Diagnostics(category, file, offset, t.getClass().getSimpleName());
        StorageStatus.FatalError fatal = new StorageStatus.FatalError(code, String.valueOf(t.getMessage()));
        NodeStatus node = new NodeStatus(StorageStatus.PROTOCOL_VERSION, config.nodeId(), "STORAGE", EngineState.Lifecycle.FAILED, 0, null,
                List.of(new NodeStatus.Partition(0, "PRIMARY", 0, false, 0, 0)),
                new NodeStatus.StandaloneStorage(EngineState.FAILED, 0, 0, 0, 0, false));
        StructuredLog.emit(System.Logger.Level.ERROR, "startup.failed", "nodeId", config.nodeId(),
                "lifecycle", "FAILED", "errorCode", code, "corruptionCategory", category, "file", file,
                "offset", offset, "cause", diagnostics.cause(), "causeMessage", t.getMessage());
        return new StartupResult(null, node, fatal, diagnostics);
    }
}
