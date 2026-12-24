package dlsm.studenttests;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

/**
 * Namerna oštećenja objavljenog stanja za CP1-SST-006, napravljena NEZAVISNO od klasa engine-a (samo JDK): promena jednog bajta,
 * skraćivanje, uklanjanje fajla i izmena polja manifesta uz ponovno izračunatu CRC32C sumu (format iz FORMAT.md: telo + rep od 27 bajtova).
 * Menja se samo KOPIJA volumena zaustavljenog čvora; svaka izmena ulazi u trag (fajl, offset, stari/novi bajt, dužina, polje).
 */
final class SstDamage {

    /** Rep manifesta verzije 2 (FORMAT.md): {@code "  \"checksum\": \"xxxxxxxx\"\n}\n"}, uvek 27 bajtova. */
    private static final Pattern TAIL = Pattern.compile("  \"checksum\": \"[0-9a-f]{8}\"\n\\}\n");
    static final int MANIFEST_TAIL_LENGTH = 27;

    private SstDamage() {
    }

    // ---------------- sažeci ----------------

    /** SHA-256 svakog običnog fajla ispod volumena (relativna putanja sa '/'), uključujući LOCK i node.json; uređeno po putanji. */
    static TreeMap<String, String> digests(Path volume) throws IOException {
        TreeMap<String, String> out = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(volume)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                out.put(volume.relativize(p).toString().replace('\\', '/'), sha256(Files.readAllBytes(p)));
            }
        }
        return out;
    }

    /**
     * Isto što {@link #digests}, ali za volumen koji JOŠ POSEDUJE živ proces: {@code LOCK} je tada zaključan (Windows: obavezno zaključavanje, čitanje bi
     * bacilo {@code IOException}), pa se on beleži samo po veličini (metapodatak), a svi ostali fajlovi po SHA-256. LOCK nema sadržaj koji engine menja.
     */
    static TreeMap<String, String> digestsOfOwnedVolume(Path volume) throws IOException {
        TreeMap<String, String> out = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(volume)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String name = volume.relativize(p).toString().replace('\\', '/');
                out.put(name, name.equals("LOCK") ? "size:" + Files.size(p) : sha256(Files.readAllBytes(p)));
            }
        }
        return out;
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------- bajtovi i dužina ----------------

    /** Menja tačno jedan bajt ({@code old XOR mask}); trag nosi fajl, offset, stari i novi bajt (preko {@link FileMutator}). */
    static FileMutator.Change flipByte(Path file, long offset, int mask, Trace trace) throws IOException {
        if (mask < 1 || mask > 255) {
            throw new IllegalArgumentException("mask must be 1..255");
        }
        byte[] all = Files.readAllBytes(file);
        if (offset < 0 || offset >= all.length) {
            throw new ScenarioFailure("SETUP", "offset " + offset + " is outside " + file.getFileName() + " (length " + all.length + ")");
        }
        return FileMutator.setByte(file, offset, (all[(int) offset] & 0xFF) ^ mask, trace);
    }

    /** Skraćuje fajl na {@code newLength} bajtova (prefiks ostaje bajt-identičan); dokaz u tragu. */
    static long truncate(Path file, long newLength, Trace trace) throws IOException {
        long oldLength = Files.size(file);
        if (newLength < 1 || newLength >= oldLength) {
            throw new ScenarioFailure("SETUP", "cannot truncate " + file.getFileName() + " (length " + oldLength + ") to " + newLength);
        }
        byte[] prefix = Arrays.copyOf(Files.readAllBytes(file), (int) newLength);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.truncate(newLength);
            ch.force(true);
        }
        if (Files.size(file) != newLength || !Arrays.equals(prefix, Files.readAllBytes(file))) {
            throw new ScenarioFailure("the truncation of " + file.getFileName() + " changed more than the tail");
        }
        trace.event("FILE_MUTATION", "file", file.getFileName().toString(), "action", "TRUNCATE", "oldLength", oldLength, "newLength", newLength);
        return oldLength;
    }

    /** Uklanja fajl; trag nosi ime, dužinu i SHA-256 uklonjenog sadržaja. */
    static void remove(Path file, Trace trace) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        Files.delete(file);
        trace.event("FILE_MUTATION", "file", file.getFileName().toString(), "action", "REMOVE", "oldLength", (long) bytes.length, "oldSha256", sha256(bytes));
    }

    /** Zamenjuje ceo sadržaj fajla (npr. {@code MANIFEST.json} postaje nevažeći JSON uz isti put); trag nosi staru i novu dužinu. */
    static void overwrite(Path file, byte[] content, Trace trace) throws IOException {
        long oldLength = Files.size(file);
        Files.write(file, content, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        trace.event("FILE_MUTATION", "file", file.getFileName().toString(), "action", "OVERWRITE", "oldLength", oldLength, "newLength", (long) content.length);
    }

    // ---------------- manifest ----------------

    /** CRC32C svih bajtova tela, osam malih heksadecimalnih cifara (FORMAT.md: CRC32C nad TELOM kako stoji u fajlu). */
    static String manifestChecksum(byte[] body) {
        CRC32C crc = new CRC32C();
        crc.update(body, 0, body.length);
        return String.format("%08x", crc.getValue());
    }

    /** Telo manifesta (sve ispred repa od 27 bajtova); neuspeh pripreme ako rep nema propisani oblik. */
    static String manifestBody(byte[] manifestFile) {
        if (manifestFile.length <= MANIFEST_TAIL_LENGTH) {
            throw new ScenarioFailure("SETUP", "MANIFEST.json is too short to carry the checksum tail");
        }
        String text = new String(manifestFile, StandardCharsets.UTF_8);
        String tail = text.substring(text.length() - MANIFEST_TAIL_LENGTH);
        if (!TAIL.matcher(tail).matches()) {
            throw new ScenarioFailure("SETUP", "MANIFEST.json does not end with the documented checksum tail (FORMAT.md)");
        }
        return text.substring(0, text.length() - MANIFEST_TAIL_LENGTH);
    }

    /** Telo + novi rep sa ispravnom sumom: važeći JSON sa ispravnom sumom, ali izmenjenog sadržaja. */
    static byte[] sealManifest(String body) {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        return (body + "  \"checksum\": \"" + manifestChecksum(bodyBytes) + "\"\n}\n").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Menja tačno jedno polje stavke tabele u manifestu i ponovo računa sumu, tako da fajl ostaje važeći JSON sa ispravnom sumom
     * (tvrdnja o neslaganju sa SSTable ostaje jedina greška). {@code newValue} dobija tekst stare vrednosti (brojevi bez navodnika,
     * stringovi sa navodnicima) i vraća tekst nove.
     *
     * @return par {stara vrednost, nova vrednost} kao tekst
     */
    static String[] editTableField(Path manifest, long tableId, String field, UnaryOperator<String> newValue, Trace trace) throws IOException {
        String body = manifestBody(Files.readAllBytes(manifest));
        Matcher entry = Pattern.compile("\"tableId\": " + tableId + ",").matcher(body);
        if (!entry.find()) {
            throw new ScenarioFailure("SETUP", "the manifest has no entry for table " + tableId);
        }
        Matcher f = Pattern.compile("\"" + Pattern.quote(field) + "\": ([^,\\n]+)(,?)\n").matcher(body);
        if (!f.find(entry.end())) {
            throw new ScenarioFailure("SETUP", "the manifest entry of table " + tableId + " has no field " + field);
        }
        String oldValue = f.group(1);
        String replacement = newValue.apply(oldValue);
        if (replacement.equals(oldValue)) {
            throw new ScenarioFailure("SETUP", "the new value of " + field + " equals the old one");
        }
        String edited = body.substring(0, f.start(1)) + replacement + body.substring(f.end(1));
        Files.write(manifest, sealManifest(edited), StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        trace.event("FILE_MUTATION", "file", manifest.getFileName().toString(), "action", "MANIFEST_FIELD", "table", tableId, "field", field,
                "oldValue", oldValue, "newValue", replacement);
        return new String[] {oldValue, replacement};
    }
}
