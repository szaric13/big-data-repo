package dlsm.engine;

import dlsm.engine.Manifest.TableEntry;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Upravljač manifestom (odeljak 18): učitavanje i validacija (18.2) i atomska zamena (18.1).
 *
 * <p>Objavljivanje: serijalizuj ceo sledeći manifest u {@code tmp/MANIFEST-<generation>.tmp} → force fajla →
 * atomsko preimenovanje preko {@code lsm/MANIFEST.json} → force {@code lsm/} → TEK TADA stanje u memoriji.
 * Ako atomsko preimenovanje nije podržano, operacija ne uspeva (nema kopiranja/brisanja).
 */
final class ManifestStore {

    /** Greška posle preimenovanja: nov manifest je možda već trajan, pa stanje na disku i u memoriji nije poznato. */
    static final class AmbiguousPublishException extends IOException {
        private static final long serialVersionUID = 1L;

        AmbiguousPublishException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final long MAX_MANIFEST_BYTES = 64L << 20;
    private static final long MIN_TABLE_BYTES =
            SSTableFormat.HEADER_LENGTH + SSTableFormat.MIN_BLOCK_LENGTH + SSTableFormat.FOOTER_LENGTH;

    private final DataLayout layout;
    private final DurableIo io;
    private final FailpointRegistry failpoints;
    private Manifest current;
    /** Statistike engine-a (odeljak 24): privremeni MANIFEST fajl uklonjen posle neuspelog objavljivanja. */
    private volatile EngineStats stats;

    ManifestStore(DataLayout layout, Manifest current, DurableIo io) {
        this(layout, current, io, FailpointRegistry.DISABLED);
    }

    ManifestStore(DataLayout layout, Manifest current, DurableIo io, FailpointRegistry failpoints) {
        this.layout = layout;
        this.current = current;
        this.io = io;
        this.failpoints = failpoints;
    }

    static ManifestStore open(DataLayout layout) throws IOException {
        return open(layout, DurableIo.SYSTEM);
    }

    static ManifestStore open(DataLayout layout, DurableIo io) throws IOException {
        return new ManifestStore(layout, load(layout), io);
    }

    static ManifestStore open(DataLayout layout, DurableIo io, FailpointRegistry failpoints) throws IOException {
        return new ManifestStore(layout, load(layout), io, failpoints);
    }

    void attachStats(EngineStats stats) {
        this.stats = stats;
    }

    /** Trenutni TRAJNO objavljen manifest (zamenjuje se tek posle force-a direktorijuma). */
    synchronized Manifest current() {
        return current;
    }

    // ---------------- učitavanje i validacija (18.2) ----------------

    static Manifest load(DataLayout layout) throws IOException {
        Path file = layout.manifest();
        long size = Files.size(file);
        if (size > MAX_MANIFEST_BYTES) {
            throw new ManifestException("MANIFEST.json is unexpectedly large: " + size + " bytes", CorruptionCategory.MANIFEST_INVALID);
        }
        byte[] bytes = Files.readAllBytes(file);
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new ManifestException("MANIFEST.json is not valid UTF-8", e, CorruptionCategory.MANIFEST_INVALID);
        }
        return parse(text);
    }

    /** Ishod provere sume nad celim tekstom manifesta (bez poverenja u ijedno polje). */
    enum ChecksumState {
        /** Rep je ispravan i suma se slaže. */
        OK,
        /** Rep je ispravan ali se suma ne slaže, ili suma ne postoji / nije u propisanom obliku u fajlu verzije 2. */
        MISMATCH,
        /** Fajl verzije 1 (nema sume). */
        NOT_APPLICABLE,
        /** Ne može se oceniti: nije JSON objekat, nema celobrojnu verziju, ili je verzija nepoznata. */
        NOT_VERIFIED
    }

    /** @param stored upisana suma (8 cifara) ili {@code null}; @param computed izračunata suma ili {@code null} */
    record ChecksumInfo(ChecksumState state, String stored, String computed, String reason) {
    }

    /**
     * Proverava kontrolnu sumu verzije 2 NAD SIROVIM TEKSTOM, pre ikakvog tumačenja polja (FORMAT.md): poslednjih
     * {@link Manifest#TRAILER_LENGTH} bajtova mora biti poslednji red sa sumom (osam malih heksadecimalnih cifara) i
     * zatvaranje objekta, a CRC32C svih bajtova ispred toga mora biti jednak upisanoj sumi. JSON se tumači tek ako se suma slaže; izuzetak je samo
     * odluka o kategoriji greške za fajl bez ispravnog repa (verzija se čita samo da bi se izabrala poruka, nikad
     * da bi se nešto prihvatilo).
     */
    static ChecksumInfo checksumInfo(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int at = bytes.length - Manifest.TRAILER_LENGTH;
        String tail = at > 0 ? new String(bytes, at, Manifest.TRAILER_LENGTH, StandardCharsets.ISO_8859_1) : "";
        if (at > 0 && tail.startsWith(Manifest.CHECKSUM_PREFIX) && tail.endsWith(Manifest.CHECKSUM_SUFFIX)) {
            String stored = tail.substring(Manifest.CHECKSUM_PREFIX.length(),
                    Manifest.CHECKSUM_PREFIX.length() + Manifest.CHECKSUM_HEX_DIGITS);
            if (stored.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                String computed = Manifest.crcHex(bytes, at);
                return stored.equals(computed)
                        ? new ChecksumInfo(ChecksumState.OK, stored, computed, null)
                        : new ChecksumInfo(ChecksumState.MISMATCH, stored, computed,
                                "CRC32C of the manifest body is " + computed + " but the file records " + stored);
            }
        }
        // Nema ispravnog repa: koja je to vrsta fajla?
        Object root;
        try {
            root = Json.parse(text);
        } catch (IllegalArgumentException e) {
            return new ChecksumInfo(ChecksumState.NOT_VERIFIED, null, null, "not valid JSON");
        }
        if (!(root instanceof Map<?, ?> map) || !(map.get("formatVersion") instanceof Long v)) {
            return new ChecksumInfo(ChecksumState.NOT_VERIFIED, null, null, "no integer formatVersion");
        }
        if (v == 1) {
            return new ChecksumInfo(ChecksumState.NOT_APPLICABLE, null, null, "formatVersion 1 has no checksum");
        }
        if (v == Manifest.FORMAT_VERSION) {
            return new ChecksumInfo(ChecksumState.MISMATCH, null, null,
                    "the checksum line is missing or not in the required form");
        }
        return new ChecksumInfo(ChecksumState.NOT_VERIFIED, null, null, "unknown formatVersion " + v);
    }

    /**
     * Strukturna validacija bez diska: kontrolna suma (PRE svega), JSON, polja, verzija, granice, duplikati,
     * high-water konzistentnost.
     */
    static Manifest parse(String text) throws ManifestException {
        ChecksumInfo check = checksumInfo(text);
        switch (check.state()) {
            case MISMATCH -> throw new ManifestException("MANIFEST.json checksum mismatch: " + check.reason(),
                    CorruptionCategory.CHECKSUM, "checksum");
            case NOT_APPLICABLE -> throw new ManifestUnsupportedVersionException("MANIFEST.json: unsupported formatVersion 1");
            case NOT_VERIFIED -> { }   // niže: nevažeći JSON / nepoznata verzija dobijaju svoju grešku
            case OK -> { }
        }
        Object root;
        try {
            root = Json.parse(text);
        } catch (IllegalArgumentException e) {
            throw new ManifestException("MANIFEST.json is not valid JSON: " + e.getMessage(), e, CorruptionCategory.MANIFEST_INVALID);
        }
        if (!(root instanceof Map<?, ?> map)) {
            throw new ManifestException("MANIFEST.json: top-level value must be an object", CorruptionCategory.MANIFEST_INVALID);
        }
        long version = requireLong(map, "formatVersion", "MANIFEST.json");
        if (version != Manifest.FORMAT_VERSION) {
            throw new ManifestUnsupportedVersionException("MANIFEST.json: unsupported formatVersion " + version);
        }
        long generation = requireLong(map, "generation", "MANIFEST.json");
        long nextTableId = requireLong(map, "nextTableId", "MANIFEST.json");
        long flushed = requireLong(map, "flushedThroughSequence", "MANIFEST.json");
        if (generation < 0) {
            throw new ManifestException("MANIFEST.json: generation must be >= 0", CorruptionCategory.MANIFEST_INVALID, "generation");
        }
        if (nextTableId < 1) {
            throw new ManifestException("MANIFEST.json: nextTableId must be >= 1", CorruptionCategory.MANIFEST_INVALID, "nextTableId");
        }
        if (flushed < 0) {
            throw new ManifestException("MANIFEST.json: flushedThroughSequence must be >= 0", CorruptionCategory.MANIFEST_INVALID, "flushedThroughSequence");
        }
        if (!(map.get("sstables") instanceof List<?> items)) {
            throw new ManifestException("MANIFEST.json: missing or invalid sstables array", CorruptionCategory.MANIFEST_INVALID, "sstables");
        }
        List<TableEntry> entries = new ArrayList<>();
        Set<Long> ids = new HashSet<>();
        Set<String> files = new HashSet<>();
        for (int n = 0; n < items.size(); n++) {
            String where = "MANIFEST.json sstables[" + n + "]";
            if (!(items.get(n) instanceof Map<?, ?> item)) {
                throw new ManifestException(where + ": must be an object", CorruptionCategory.MANIFEST_INVALID, "sstables[" + n + "]");
            }
            TableEntry e = new TableEntry(
                    requireLong(item, "tableId", where), requireString(item, "file", where),
                    requireString(item, "minKey", where), requireString(item, "maxKey", where),
                    requireLong(item, "minSequence", where), requireLong(item, "maxSequence", where),
                    requireLong(item, "entryCount", where), requireLong(item, "sizeBytes", where));
            validateEntry(e, nextTableId, flushed, where);
            if (!ids.add(e.tableId())) {
                throw new ManifestException(where + ": duplicate tableId " + e.tableId(), CorruptionCategory.MANIFEST_INVALID, "sstables[" + n + "].tableId");
            }
            if (!files.add(e.file())) {
                throw new ManifestException(where + ": duplicate file " + e.file(), CorruptionCategory.MANIFEST_INVALID, "sstables[" + n + "].file");
            }
            entries.add(e);
        }
        if (flushed > 0 && entries.isEmpty()) {
            // Tombstone se čuvaju, pa svaki objavljen prefiks ostavlja bar jednu tabelu (odeljak 18, high-water).
            throw new ManifestException("MANIFEST.json: flushedThroughSequence " + flushed + " claims flushed data but no SSTable is listed", CorruptionCategory.MANIFEST_INVALID, "flushedThroughSequence");
        }
        return new Manifest(generation, nextTableId, flushed, entries);
    }

    private static void validateEntry(TableEntry e, long nextTableId, long flushed, String where) throws ManifestException {
        final String at = entryLocation(where);
        if (e.tableId() < 1) {
            throw new ManifestException(where + ": tableId must be positive", CorruptionCategory.MANIFEST_INVALID, at + ".tableId");
        }
        if (e.tableId() >= nextTableId) {
            throw new ManifestException(where + ": tableId " + e.tableId() + " is not below nextTableId " + nextTableId, CorruptionCategory.MANIFEST_INVALID, at + ".tableId");
        }
        if (!e.file().equals(DataLayout.sstFileName(e.tableId()))) {
            throw new ManifestException(where + ": file '" + e.file() + "' is not the canonical name of table " + e.tableId(), CorruptionCategory.MANIFEST_INVALID, at + ".file");
        }
        // Granice su obični JSON stringovi (odeljak 18). Primer iz specifikacije koristi "customer:0001", što nije
        // u alfabetu ključeva projekta, pa se ovde proverava samo ograničen vidljiv ASCII; da li granica ODGOVARA
        // stvarnim ključevima tabele proverava openReferenced (neslaganje je greška).
        String[] boundNames = {"minKey", "maxKey"};
        String[] bounds = {e.minKey(), e.maxKey()};
        for (int b = 0; b < 2; b++) {
            String key = bounds[b];
            if (key.isEmpty() || key.length() > Engine.MAX_KEY_LENGTH
                    || key.chars().anyMatch(c -> c < 0x21 || c > 0x7E)) {
                throw new ManifestException(where + ": invalid key bound (1.." + Engine.MAX_KEY_LENGTH
                        + " visible ASCII characters expected)", CorruptionCategory.MANIFEST_INVALID, at + "." + boundNames[b]);
            }
        }
        if (e.minKey().compareTo(e.maxKey()) > 0) {
            throw new ManifestException(where + ": minKey is greater than maxKey", CorruptionCategory.MANIFEST_INVALID, at + ".minKey");
        }
        if (e.minSequence() < 1 || e.maxSequence() < e.minSequence()) {
            throw new ManifestException(where + ": invalid sequence range " + e.minSequence() + ".." + e.maxSequence(), CorruptionCategory.MANIFEST_INVALID, at + ".minSequence");
        }
        if (e.maxSequence() > flushed) {
            throw new ManifestException(where + ": maxSequence " + e.maxSequence()
                    + " exceeds flushedThroughSequence " + flushed, CorruptionCategory.MANIFEST_INVALID, at + ".maxSequence");
        }
        if (e.entryCount() < 1) {
            throw new ManifestException(where + ": entryCount must be positive", CorruptionCategory.MANIFEST_INVALID, at + ".entryCount");
        }
        if (e.sizeBytes() < MIN_TABLE_BYTES) {
            throw new ManifestException(where + ": sizeBytes is smaller than any valid SSTable", CorruptionCategory.MANIFEST_INVALID, at + ".sizeBytes");
        }
    }

    /** {@code "MANIFEST.json sstables[2]"} → {@code "sstables[2]"}. */
    private static String entryLocation(String where) {
        return where.substring(where.indexOf(' ') + 1);
    }

    private static String fieldLocation(String where, String field) {
        return where.indexOf(' ') < 0 ? field : entryLocation(where) + "." + field;
    }

    private static long requireLong(Map<?, ?> map, String field, String where) throws ManifestException {
        if (!(map.get(field) instanceof Long v)) {
            throw new ManifestException(where + ": missing or non-integer field " + field, CorruptionCategory.MANIFEST_INVALID,
                    fieldLocation(where, field));
        }
        return v;
    }

    private static String requireString(Map<?, ?> map, String field, String where) throws ManifestException {
        if (!(map.get(field) instanceof String v)) {
            throw new ManifestException(where + ": missing or non-string field " + field, CorruptionCategory.MANIFEST_INVALID,
                    fieldLocation(where, field));
        }
        return v;
    }

    /**
     * Otvara i POTPUNO validira svaku referenciranu SSTable (odeljak 18.2): nedostaje li fajl, ne prolazi li
     * struktura, protivreče li metapodaci manifestu. Svi fajlovi koji nisu navedeni (orphan) se ignorišu.
     * Pri bilo kojoj grešci zatvara sve što je otvoreno.
     */
    static List<SSTable> openReferenced(DataLayout layout, Manifest manifest) throws IOException {
        return openReferenced(layout, manifest, null);
    }

    /** Isto; blokovi pročitani pri validaciji ulaze u {@code stats} (odeljak 24: validacija pri pokretanju se računa). */
    static List<SSTable> openReferenced(DataLayout layout, Manifest manifest, EngineStats stats) throws IOException {
        List<SSTable> opened = new ArrayList<>();
        try {
            for (TableEntry e : manifest.sstables()) {
                Path file = layout.sstFile(e.tableId());
                if (!Files.isRegularFile(file)) {
                    throw new ManifestException("referenced SSTable is missing: " + e.file(), CorruptionCategory.MANIFEST_REFERENCE);
                }
                SSTable table;
                try {
                    table = SSTable.open(file, e.tableId(), stats);
                } catch (SSTableCorruptionException c) {
                    throw new ManifestException("referenced SSTable " + e.file() + " is corrupt: " + c.getMessage(), c, CorruptionCategory.MANIFEST_REFERENCE);
                }
                opened.add(table);
                SSTableMeta m = table.meta();
                if (!metadataMismatches(e, m).isEmpty()) {
                    throw new ManifestException("SSTable " + e.file() + " contradicts the manifest: file says " + m
                            + ", manifest says " + e, CorruptionCategory.MANIFEST_REFERENCE);
                }
            }
            return List.copyOf(opened);
        } catch (IOException | RuntimeException ex) {
            for (SSTable t : opened) {
                try {
                    t.close();
                } catch (IOException suppressed) {
                    ex.addSuppressed(suppressed);
                }
            }
            throw ex;
        }
    }

    /** Imena polja stavke manifesta koja se ne slažu sa SSTable-om (prazna lista = slaganje). Isto pravilo kao pri pokretanju. */
    static List<String> metadataMismatches(TableEntry e, SSTableMeta m) {
        List<String> out = new ArrayList<>();
        if (!m.minKey().equals(e.minKey())) {
            out.add("minKey");
        }
        if (!m.maxKey().equals(e.maxKey())) {
            out.add("maxKey");
        }
        if (m.minSequence() != e.minSequence()) {
            out.add("minSequence");
        }
        if (m.maxSequence() != e.maxSequence()) {
            out.add("maxSequence");
        }
        if (m.entryCount() != e.entryCount()) {
            out.add("entryCount");
        }
        if (m.sizeBytes() != e.sizeBytes()) {
            out.add("sizeBytes");
        }
        return out;
    }

    // ---------------- atomska zamena (18.1) ----------------

    /**
     * Trajno objavljuje {@code next}. Uslovi: generacija je tačno za 1 veća, {@code nextTableId} i
     * {@code flushedThroughSequence} ne opadaju, kandidat prolazi istu validaciju kao pri pokretanju, a svaka
     * navedena tabela postoji u {@code sst/} sa navedenom veličinom.
     *
     * @throws AmbiguousPublishException greška posle preimenovanja: nov manifest je možda trajan; pozivalac
     *                                   mora tretirati mehanizam kao FAILED do ponovnog pokretanja
     * @throws IOException               greška pre preimenovanja: stari manifest je ostao merodavan
     */
    synchronized void publish(Manifest next) throws IOException {
        if (next.generation() != current.generation() + 1) {
            throw new IllegalArgumentException("generation must grow by exactly one: " + current.generation()
                    + " -> " + next.generation());
        }
        if (next.nextTableId() < current.nextTableId() || next.flushedThroughSequence() < current.flushedThroughSequence()) {
            throw new IllegalArgumentException("nextTableId and flushedThroughSequence must not decrease");
        }
        String json = next.toJson();
        Manifest candidate = parse(json);                       // validacija kandidata pre bilo kog preimenovanja
        if (!candidate.equals(next)) {
            throw new IllegalStateException("manifest does not survive serialization unchanged");
        }
        for (TableEntry e : next.sstables()) {
            Path file = layout.sstFile(e.tableId());
            if (!Files.isRegularFile(file) || Files.size(file) != e.sizeBytes()) {
                throw new ManifestException("cannot publish: SSTable " + e.file() + " is missing or has a different size", CorruptionCategory.MANIFEST_REFERENCE);
            }
        }

        Path tmp = layout.tmpDir().resolve("MANIFEST-" + next.generation() + ".tmp");     // korak 1
        try {
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                DurableFiles.writeFully(channel, ByteBuffer.wrap(json.getBytes(StandardCharsets.UTF_8)));
            }
            io.forceFile(tmp);                                                              // korak 2
            failpoints.hitIo(Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME, null,
                    Failpoints.KEY_MANIFEST_GENERATION, next.generation());
            io.moveAtomic(tmp, layout.manifest(), true);                                    // korak 3
        } catch (IOException | RuntimeException e) {
            if (DurableFiles.deleteQuietly(tmp) && stats != null) {   // stari manifest je netaknut i merodavan
                stats.cells().temporaryFilesRemoved.incrementAndGet();
            }
            throw e;
        }
        try {
            failpoints.hitIo(Failpoints.MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, null,
                    Failpoints.KEY_MANIFEST_GENERATION, next.generation());
            io.forceDirectory(layout.lsmDir());                                             // korak 4
        } catch (IOException | RuntimeException e) {
            throw new AmbiguousPublishException("MANIFEST.json was replaced but lsm/ could not be forced; "
                    + "generation " + next.generation() + " may or may not be durable", e);
        }
        current = next;                                                                     // korak 5
    }
}
