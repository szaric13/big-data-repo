package dlsm.engine;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Obavezni raspored direktorijuma (odeljak 14). */
record DataLayout(Path root) {

    private static final Pattern WAL_FILE = Pattern.compile("wal-(\\d{20})\\.log");
    private static final Pattern WAL_TMP = Pattern.compile("wal-(\\d{20})\\..+\\.tmp");
    private static final Pattern SST_FILE = Pattern.compile("sst-(\\d{20})\\.sst");
    private static final Pattern SST_TMP = Pattern.compile("sst-(\\d{20})\\..+\\.tmp");

    Path lockFile() {
        return root.resolve("LOCK");
    }

    Path nodeJson() {
        return root.resolve("node.json");
    }

    Path lsmDir() {
        return root.resolve("lsm");
    }

    Path manifest() {
        return lsmDir().resolve("MANIFEST.json");
    }

    Path walDir() {
        return lsmDir().resolve("wal");
    }

    Path sstDir() {
        return lsmDir().resolve("sst");
    }

    Path tmpDir() {
        return lsmDir().resolve("tmp");
    }

    Path walFile(long id) {
        return walDir().resolve(walFileName(id));
    }

    Path sstFile(long id) {
        return sstDir().resolve(sstFileName(id));
    }

    static String sstFileName(long id) {
        return String.format("sst-%020d.sst", id);
    }

    /** Privremeno ime SSTable fajla u {@code tmp/}: {@code sst-<id>.<jedinstveno>.tmp}. */
    static String sstTmpName(long id, String unique) {
        return String.format("sst-%020d.%s.tmp", id, unique);
    }

    /** ID iz sintaksno važećeg imena konačnog SSTable fajla, ili -1. */
    static long parseSstFileName(String name) {
        return parseId(SST_FILE.matcher(name));
    }

    /** ID iz sintaksno važećeg imena privremenog SSTable fajla, ili -1. */
    static long parseSstTmpName(String name) {
        return parseId(SST_TMP.matcher(name));
    }

    static String walFileName(long id) {
        return String.format("wal-%020d.log", id);
    }

    /** ID iz sintaksno važećeg imena konačnog WAL fajla, ili -1. */
    static long parseWalFileName(String name) {
        return parseId(WAL_FILE.matcher(name));
    }

    /** ID iz sintaksno važećeg imena privremenog WAL fajla ({@code wal-<id>.<jedinstveno>.tmp}), ili -1. */
    static long parseWalTmpName(String name) {
        return parseId(WAL_TMP.matcher(name));
    }

    private static long parseId(Matcher m) {
        if (!m.matches()) {
            return -1;
        }
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return -1; // 20 cifara van opsega 64-bitnog broja: nije važeći ID
        }
    }

    /** Rastući ID-jevi svih sintaksno važećih konačnih WAL fajlova. Ostala imena u {@code wal/} se ne čitaju. */
    List<Long> walIds() throws IOException {
        List<Long> ids = new ArrayList<>();
        if (Files.isDirectory(walDir())) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(walDir())) {
                for (Path p : stream) {
                    long id = parseWalFileName(p.getFileName().toString());
                    if (id >= 0 && Files.isRegularFile(p)) {
                        ids.add(id);
                    }
                }
            }
        }
        Collections.sort(ids);
        return ids;
    }
}
