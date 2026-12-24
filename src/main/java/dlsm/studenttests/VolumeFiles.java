package dlsm.studenttests;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Nezavisno znanje o imenima fajlova na volumenu (FORMAT.md / odeljak 18.3), bez klasa engine-a: spisak fajlova
 * {@code lsm/sst}, {@code lsm/tmp} i {@code lsm/wal} i sintaksa imena (konačna tabela {@code sst-<20 cifara>.sst}, privremena
 * {@code sst-<20 cifara>.<sufiks>.tmp}, WAL {@code wal-<20 cifara>.log}). Čita se i dok proces radi (samo za čitanje).
 * Sadržaj fajlova se ovde NIKAD ne tumači: pripadnost tabele bazi određuje samo manifest (I4).
 */
final class VolumeFiles {

    private static final Pattern FINAL_SST = Pattern.compile("sst-(\\d{20})\\.sst");
    private static final Pattern TEMP_SST = Pattern.compile("sst-(\\d{20})\\.[0-9A-Za-z-]+\\.tmp");
    private static final Pattern WAL = Pattern.compile("wal-(\\d{20})\\.log");

    private VolumeFiles() {
    }

    static Path sstDir(Path volume) {
        return volume.resolve("lsm").resolve("sst");
    }

    static Path tmpDir(Path volume) {
        return volume.resolve("lsm").resolve("tmp");
    }

    static Path walDir(Path volume) {
        return volume.resolve("lsm").resolve("wal");
    }

    /** Imena običnih fajlova direktorijuma, sortirana; odsutan direktorijum je prazan skup. */
    static Set<String> names(Path dir) throws IOException {
        Set<String> out = new TreeSet<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                if (Files.isRegularFile(p)) {
                    out.add(p.getFileName().toString());
                }
            }
        }
        return out;
    }

    static String sstName(long tableId) {
        return String.format("sst-%020d.sst", tableId);
    }

    /** ID-jevi sintaksno ispravnih konačnih {@code .sst} imena; ostala imena se ignorišu. */
    static Set<Long> finalTableIds(Collection<String> names) {
        return ids(names, FINAL_SST);
    }

    /** ID-jevi sintaksno ispravnih privremenih imena tabela ({@code sst-<id>.<sufiks>.tmp}). */
    static Set<Long> tempTableIds(Collection<String> names) {
        return ids(names, TEMP_SST);
    }

    static Set<Long> walIds(Path volume) throws IOException {
        return ids(names(walDir(volume)), WAL);
    }

    private static Set<Long> ids(Collection<String> names, Pattern pattern) {
        Set<Long> out = new TreeSet<>();
        for (String n : names) {
            Matcher m = pattern.matcher(n);
            if (m.matches()) {
                out.add(Long.parseLong(m.group(1)));
            }
        }
        return out;
    }

    /** Imena konačnih fajlova za zadate ID-jeve tabela. */
    static Set<String> sstNames(List<Long> tableIds) {
        Set<String> out = new TreeSet<>();
        for (long id : tableIds) {
            out.add(sstName(id));
        }
        return out;
    }

    /** Merodavni manifest volumena ({@code lsm/MANIFEST.json}). */
    static Path manifestFile(Path volume) {
        return volume.resolve("lsm").resolve("MANIFEST.json");
    }

    /** Tačni bajtovi merodavnog manifesta (za poređenje "ostao je isti fajl" i za simulaciju zadržavanja na sistemu fajlova). */
    static byte[] manifestBytes(Path volume) throws IOException {
        return java.nio.file.Files.readAllBytes(manifestFile(volume));
    }

    /** Broj konačnih {@code .sst} fajlova koje manifest ne referencira (orphan-i) i privremenih fajlova, iz spiska imena. */
    static long orphanCount(Set<String> sstOnDisk, Set<String> referenced) {
        return sstOnDisk.stream().filter(n -> !referenced.contains(n)).count();
    }
}
