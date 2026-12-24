package dlsm.studenttests;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Nezavisno znanje o rasporedu bajtova WAL-a, izvedeno ISKLJUČIVO iz specifikacije (odeljak 16.3.1, preporučeni raspored),
 * bez ijedne klase engine-a: dužine i pomeraji okvira se računaju formulom, pa test ne može da "poveruje" engine-u kad
 * proverava šta je on upisao. Takođe: putanje WAL fajlova na volumenu i otisak (SHA-256) stabla WAL direktorijuma.
 */
final class WalFiles {

    /** Zaglavlje segmenta (24 bajta): magic(8) verzija(2) rezervisano(2) ID segmenta(8) CRC32C(4). */
    static final int HEADER_LENGTH = 24;
    /** {@code totalFrameLength = 30 + k + v}. */
    static final int FRAME_FIXED = 30;
    /** Zaštićeno zaglavlje dužine: {@code totalFrameLength}(4) + njegov bitovski komplement(4). */
    static final int LENGTH_GUARD = 8;

    // Pomeraji unutar okvira (odeljak 16.3.1).
    static final int OFF_TOTAL_LENGTH = 0;
    static final int OFF_COMPLEMENT = 4;
    static final int OFF_RECORD_VERSION = 8;
    static final int OFF_KIND = 10;
    static final int OFF_SEQUENCE = 12;
    static final int OFF_KEY_LENGTH = 20;
    static final int OFF_VALUE_LENGTH = 22;
    static final int OFF_KEY = 26;

    private WalFiles() {
    }

    /** Kodirana dužina okvira sa ključem od {@code keyLength} bajtova i vrednošću od {@code valueLength} bajtova. */
    static long frameLength(int keyLength, int valueLength) {
        return (long) FRAME_FIXED + keyLength + valueLength;
    }

    /** Dužina okvira jedne mutacije (DELETE nema bajtove vrednosti). */
    static long frameLength(CandidateSet.Mutation m) {
        return frameLength(m.key().length(), m.isDelete() ? 0 : m.value().length);
    }

    /** Položaj jednog okvira u segmentu; izračunat formulom, ne pročitan iz fajla. */
    record Frame(CandidateSet.Mutation mutation, long offset, long length) {
        int keyLength() {
            return mutation.key().length();
        }

        int valueLength() {
            return mutation.isDelete() ? 0 : mutation.value().length;
        }

        long keyOffset() {
            return offset + OFF_KEY;
        }

        /** Prvi bajt vrednosti (za prazan PUT i DELETE je to već bajt kontrolne sume: koristi se samo kad je vrednost neprazna). */
        long valueOffset() {
            return offset + OFF_KEY + keyLength();
        }

        long crcOffset() {
            return offset + OFF_KEY + keyLength() + valueLength();
        }

        long end() {
            return offset + length;
        }
    }

    /** Raspored okvira jednog segmenta čiji prvi okvir počinje iza zaglavlja od 24 bajta. */
    static List<Frame> layout(List<CandidateSet.Mutation> mutations) {
        List<Frame> frames = new ArrayList<>();
        long offset = HEADER_LENGTH;
        for (CandidateSet.Mutation m : mutations) {
            long length = frameLength(m);
            frames.add(new Frame(m, offset, length));
            offset += length;
        }
        return frames;
    }

    /** Dužina segmenta koji sadrži samo zadate okvire: {@code 24 + zbir dužina okvira}. */
    static long segmentLength(List<CandidateSet.Mutation> mutations) {
        List<Frame> frames = layout(mutations);
        return frames.isEmpty() ? HEADER_LENGTH : frames.get(frames.size() - 1).end();
    }

    static String fileName(long segmentId) {
        return String.format("wal-%020d.log", segmentId);
    }

    static Path walDir(Path volume) {
        return volume.resolve("lsm").resolve("wal");
    }

    static Path walFile(Path volume, long segmentId) {
        return walDir(volume).resolve(fileName(segmentId));
    }

    /** Veličina WAL segmenta na disku (čita se i dok proces radi: samo za čitanje). */
    static long size(Path volume, long segmentId) throws IOException {
        return Files.size(walFile(volume, segmentId));
    }

    /** Ime i veličina → SHA-256 svakog fajla u {@code lsm/wal}, po imenu; dokaz da se ništa nije popravilo ni skratilo. */
    static Map<String, String> walTreeDigest(Path volume) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> files = Files.list(walDir(volume))) {
            for (Path p : (Iterable<Path>) files.sorted()::iterator) {
                if (Files.isRegularFile(p)) {
                    out.put(p.getFileName().toString(), Files.size(p) + ":" + sha256(Files.readAllBytes(p)));
                }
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
}
