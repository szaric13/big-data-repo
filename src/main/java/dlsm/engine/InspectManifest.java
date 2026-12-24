package dlsm.engine;

import static dlsm.engine.InspectSupport.EXIT_CORRUPT;
import static dlsm.engine.InspectSupport.EXIT_MISSING;
import static dlsm.engine.InspectSupport.EXIT_OK;
import static dlsm.engine.InspectSupport.EXIT_UNSUPPORTED_VERSION;
import static dlsm.engine.InspectSupport.obj;

import dlsm.engine.Manifest.TableEntry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * {@code inspect manifest}: parsira manifest istim kodom kao pokretanje ({@link ManifestStore#load}) i za svaku
 * referenciranu tabelu ponavlja proveru iz odeljka 18.2 (postoji, validna je, metapodaci se poklapaju), bez prekida
 * na prvoj grešci. Ništa se ne menja na disku.
 */
final class InspectManifest {

    private InspectManifest() {
    }

    static InspectSupport.Outcome run(DataLayout layout) throws IOException {
        Path file = layout.manifest();
        if (!Files.isRegularFile(file)) {
            return InspectSupport.missing("manifest", "MANIFEST.json", "lsm/MANIFEST.json");
        }
        long size = Files.size(file);
        Map<String, Object> manifestChecksum = checksumDoc(file);
        Manifest manifest;
        try {
            manifest = ManifestStore.load(layout);
        } catch (ManifestException e) {
            boolean unsupported = e instanceof ManifestUnsupportedVersionException;
            int exit = unsupported ? EXIT_UNSUPPORTED_VERSION : EXIT_CORRUPT;
            Map<String, Object> problem = obj(
                    "kind", unsupported ? "UNSUPPORTED_VERSION" : "INVALID_MANIFEST",
                    "category", e.category().name(),
                    "field", e.location(),
                    "table", null,
                    "reason", e.getMessage());
            Map<String, Object> doc = obj(
                    "command", "manifest",
                    "status", unsupported ? "UNSUPPORTED_VERSION" : "CORRUPT",
                    "exitCode", exit,
                    "file", "MANIFEST.json",
                    "sizeBytes", size,
                    "format", "dlsm-manifest",
                    "formatVersion", null,
                    "checksum", manifestChecksum,
                    "generation", null,
                    "nextTableId", null,
                    "flushedThroughSequence", null,
                    "tableCount", null,
                    "tables", null,
                    "validation", obj("structure", "FAILED", "referencedTablesPresent", null, "referencedTablesValid", null,
                            "metadataMatches", null, "valid", false, "problem", problem));
            return new InspectSupport.Outcome(doc, exit);
        }

        List<TableEntry> entries = new ArrayList<>(manifest.sstables());
        entries.sort(Comparator.comparingLong(TableEntry::tableId));

        List<Object> tables = new ArrayList<>();
        Map<String, Object> firstProblem = null;
        int firstExit = EXIT_OK;
        boolean allPresent = true;
        boolean allValid = true;
        boolean allMatch = true;
        for (TableEntry e : entries) {
            Path path = layout.sstFile(e.tableId());
            String status = "OK";
            String checksum = "NOT_CHECKED";
            Long actualSize = null;
            List<String> mismatched = new ArrayList<>();
            Map<String, Object> problem = null;
            int exit = EXIT_OK;
            if (!Files.isRegularFile(path)) { // isto merilo kao openReferenced
                status = "MISSING";
                allPresent = false;
                exit = EXIT_MISSING;
                problem = obj("kind", "MISSING_TABLE", "category", CorruptionCategory.MANIFEST_REFERENCE.name(),
                        "field", "sstables[" + manifestIndex(manifest, e) + "].file", "table", e.tableId(),
                        "reason", "referenced SSTable is missing: " + e.file());
            } else {
                actualSize = Files.size(path);
                try {
                    SSTable.Validated v = SSTable.validateReadOnly(path, e.tableId(), SSTable.Observer.NONE);
                    checksum = "OK";
                    mismatched = ManifestStore.metadataMismatches(e, v.meta());
                    if (!mismatched.isEmpty()) {
                        status = "METADATA_MISMATCH";
                        allMatch = false;
                        exit = EXIT_CORRUPT;
                        problem = obj("kind", "METADATA_MISMATCH", "category", CorruptionCategory.MANIFEST_REFERENCE.name(),
                                "field", "sstables[" + manifestIndex(manifest, e) + "]." + mismatched.get(0), "table", e.tableId(),
                                "reason", "SSTable " + e.file() + " contradicts the manifest in: " + String.join(", ", mismatched));
                    }
                } catch (SSTableCorruptionException c) {
                    boolean unsupported = c instanceof SSTableUnsupportedVersionException;
                    status = unsupported ? "UNSUPPORTED_VERSION" : "CORRUPT";
                    checksum = c.category() == CorruptionCategory.CHECKSUM ? "MISMATCH" : "NOT_VERIFIED";
                    allValid = false;
                    exit = unsupported ? EXIT_UNSUPPORTED_VERSION : EXIT_CORRUPT;
                    problem = obj("kind", unsupported ? "UNSUPPORTED_VERSION" : "CORRUPT_TABLE", "category", c.category().name(),
                            "field", "sstables[" + manifestIndex(manifest, e) + "].file", "table", e.tableId(),
                            "reason", InspectSupport.reason(c.getMessage()));
                }
            }
            if (problem != null && firstProblem == null) {
                firstProblem = problem;
                firstExit = exit;
            }
            tables.add(obj(
                    "tableId", e.tableId(),
                    "file", e.file(),
                    "minKey", e.minKey(),
                    "maxKey", e.maxKey(),
                    "minSequence", e.minSequence(),
                    "maxSequence", e.maxSequence(),
                    "entryCount", e.entryCount(),
                    "sizeBytes", e.sizeBytes(),
                    "exists", status.equals("MISSING") ? Boolean.FALSE : Boolean.TRUE,
                    "actualSizeBytes", actualSize,
                    "status", status,
                    "checksum", checksum,
                    "mismatchedFields", mismatched,
                    "problem", problem));
        }

        boolean valid = firstProblem == null;
        Map<String, Object> doc = obj(
                "command", "manifest",
                "status", valid ? "VALID" : firstExit == EXIT_UNSUPPORTED_VERSION ? "UNSUPPORTED_VERSION"
                        : firstExit == EXIT_MISSING ? "MISSING_TABLE" : "CORRUPT",
                "exitCode", firstExit,
                "file", "MANIFEST.json",
                "sizeBytes", size,
                "format", "dlsm-manifest",
                "formatVersion", Manifest.FORMAT_VERSION,
                "checksum", manifestChecksum,
                "generation", manifest.generation(),
                "nextTableId", manifest.nextTableId(),
                "flushedThroughSequence", manifest.flushedThroughSequence(),
                "tableCount", entries.size(),
                "tables", tables,
                "validation", obj("structure", "OK", "referencedTablesPresent", allPresent, "referencedTablesValid", allValid,
                        "metadataMatches", allMatch, "valid", valid, "problem", firstProblem));
        return new InspectSupport.Outcome(doc, firstExit);
    }

    /**
     * Kontrolna suma manifesta (FORMAT.md): {@code OK}, {@code MISMATCH}, {@code NOT_APPLICABLE} (verzija 1 nema sumu)
     * ili {@code NOT_VERIFIED} (nije UTF-8, nije JSON, nepoznata verzija). Ista provera kao pri pokretanju.
     */
    private static Map<String, Object> checksumDoc(Path file) throws IOException {
        ManifestStore.ChecksumInfo info;
        try {
            String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(Files.readAllBytes(file))).toString();
            info = ManifestStore.checksumInfo(text);
        } catch (java.nio.charset.CharacterCodingException e) {
            info = new ManifestStore.ChecksumInfo(ManifestStore.ChecksumState.NOT_VERIFIED, null, null, "not valid UTF-8");
        }
        return obj("status", info.state().name(), "algorithm", "CRC32C", "stored", info.stored(),
                "computed", info.computed(), "reason", info.reason());
    }

    private static int manifestIndex(Manifest m, TableEntry e) {
        return m.sstables().indexOf(e);
    }
}
