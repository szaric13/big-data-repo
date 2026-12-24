package dlsm.studenttests;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32C;

/**
 * Fiksture za CP1-CMP-005 kojima redosled ID-jeva tabela i redosled rednih brojeva RAZILAZE (DESIGN.md 14.13, nastavak): zamena identiteta
 * dve tabele u ZAUSTAVLJENOM volumenu, napravljena NEZAVISNO od klasa engine-a (samo JDK; format iz FORMAT.md).
 *
 * <p>Zašto offline: u serijalizovanoj osnovi i posle ispravnog rada engine-a veći ID tabele uvek nosi veće redne brojeve (flush i izlaz
 * compaction-a dobijaju sve veće ID-jeve u trenutku kada su njihovi sadržaji najnoviji), pa se preko HTTP API-ja takva fikstura ne može
 * napraviti. Zamenom identiteta ostaje sve što format zahteva (zaglavlje i footer nose {@code tableId} i svoje CRC32C sume, manifest nosi
 * metapodatke tabele i svoju sumu), a tabela sa NIŽIM ID-jem nosi VIŠE redne brojeve. Takav volumen je važeći po specifikaciji (I3: pobeđuje
 * najveći redni broj, nikad redosled tabela ni ID tabele), pa greška "poređenje po ID-ju tabele" postaje razlikovna.
 */
final class CmpFixture {

    private static final int HEADER_LENGTH = 24;
    private static final int FOOTER_LENGTH = 360;
    private static final int ID_OFFSET = 12;
    /** Polja stavke tabele u manifestu koja opisuju SADRŽAJ tabele (identitet {@code tableId}/{@code file} ostaje na mestu). */
    static final List<String> CONTENT_FIELDS = List.of("minKey", "maxKey", "minSequence", "maxSequence", "entryCount", "sizeBytes");

    private CmpFixture() {
    }

    private static long crc32c(byte[] bytes, int from, int length) {
        CRC32C crc = new CRC32C();
        crc.update(bytes, from, length);
        return crc.getValue();
    }

    private static void putLong(byte[] b, int offset, long v) {
        ByteBuffer.wrap(b).putLong(offset, v);
    }

    private static long getLong(byte[] b, int offset) {
        return ByteBuffer.wrap(b).getLong(offset);
    }

    private static void requireCrc(byte[] file, int from, int length, int crcOffset, String what) {
        long stored = ByteBuffer.wrap(file).getInt(crcOffset) & 0xFFFFFFFFL;
        if (stored != crc32c(file, from, length)) {
            throw new ScenarioFailure("SETUP", "the " + what + " of the table image carries a wrong CRC32C before the identity swap");
        }
    }

    /**
     * Slika tabele sa novim {@code tableId} u zaglavlju i footeru i ponovo izračunatim CRC32C sumama (zaglavlje: bajtovi 0..19 na 20;
     * footer: bajtovi 0..355 na 356). Pre izmene proverava da su obe sume ispravne, posle izmene da se ID zaista promenio; ostalo ostaje
     * bajt-identično (blokovi, indeks i Bloom oblast ne nose ID).
     */
    static byte[] withTableId(byte[] image, long newId) {
        if (image.length < HEADER_LENGTH + FOOTER_LENGTH) {
            throw new ScenarioFailure("SETUP", "the table image is too short (" + image.length + " bytes)");
        }
        int footer = image.length - FOOTER_LENGTH;
        requireCrc(image, 0, HEADER_LENGTH - 4, HEADER_LENGTH - 4, "header");
        requireCrc(image, footer, FOOTER_LENGTH - 4, footer + FOOTER_LENGTH - 4, "footer");
        if (getLong(image, ID_OFFSET) != getLong(image, footer + ID_OFFSET)) {
            throw new ScenarioFailure("SETUP", "the header and the footer name different tables before the identity swap");
        }
        byte[] out = image.clone();
        putLong(out, ID_OFFSET, newId);
        ByteBuffer.wrap(out).putInt(HEADER_LENGTH - 4, (int) crc32c(out, 0, HEADER_LENGTH - 4));
        putLong(out, footer + ID_OFFSET, newId);
        ByteBuffer.wrap(out).putInt(footer + FOOTER_LENGTH - 4, (int) crc32c(out, footer, FOOTER_LENGTH - 4));
        return out;
    }

    static long tableIdOf(byte[] image) {
        return getLong(image, ID_OFFSET);
    }

    /** Tekst vrednosti polja stavke tabele u telu manifesta (brojevi bez navodnika, stringovi sa navodnicima). */
    static String manifestField(String body, long tableId, String field) {
        Matcher entry = Pattern.compile("\"tableId\": " + tableId + ",").matcher(body);
        if (!entry.find()) {
            throw new ScenarioFailure("SETUP", "the manifest has no entry for table " + tableId);
        }
        Matcher f = Pattern.compile("\"" + Pattern.quote(field) + "\": ([^,\\n]+)(,?)\n").matcher(body);
        if (!f.find(entry.end())) {
            throw new ScenarioFailure("SETUP", "the manifest entry of table " + tableId + " has no field " + field);
        }
        return f.group(1);
    }

    /**
     * Zamenjuje SADRŽAJE dve objavljene tabele zaustavljenog volumena: fajl sa ID-jem {@code a} dobija sadržaj tabele {@code b} i obrnuto
     * (uz izmenjen {@code tableId} u zaglavlju i footeru i nove sume), a stavke manifesta zamenjuju metapodatke sadržaja
     * ({@link #CONTENT_FIELDS}) uz ponovo izračunatu sumu manifesta. Ime fajla, {@code tableId} i {@code file} ostaju na svom mestu.
     * Svaka izmena ulazi u trag.
     */
    static void swapTableContents(Path volume, long a, long b, Trace trace) throws IOException {
        if (a == b) {
            throw new ScenarioFailure("SETUP", "cannot swap a table with itself");
        }
        Path sst = VolumeFiles.sstDir(volume);
        Path fileA = sst.resolve(VolumeFiles.sstName(a));
        Path fileB = sst.resolve(VolumeFiles.sstName(b));
        byte[] imageA = Files.readAllBytes(fileA);
        byte[] imageB = Files.readAllBytes(fileB);
        if (tableIdOf(imageA) != a || tableIdOf(imageB) != b) {
            throw new ScenarioFailure("SETUP", "the table files do not carry the IDs " + a + " and " + b + " in their headers");
        }
        byte[] newA = withTableId(imageB, a);
        byte[] newB = withTableId(imageA, b);
        Path manifest = VolumeFiles.manifestFile(volume);
        String body = SstDamage.manifestBody(Files.readAllBytes(manifest));
        for (String field : CONTENT_FIELDS) {
            String valueA = manifestField(body, a, field);
            String valueB = manifestField(body, b, field);
            if (!valueA.equals(valueB)) {
                SstDamage.editTableField(manifest, a, field, old -> valueB, trace);
                SstDamage.editTableField(manifest, b, field, old -> valueA, trace);
            }
        }
        Files.write(fileA, newA, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        Files.write(fileB, newB, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        trace.event("FILE_MUTATION", "action", "SWAP_TABLE_CONTENTS", "tableA", a, "tableB", b, "lengthA", (long) newA.length, "lengthB", (long) newB.length);
    }
}
