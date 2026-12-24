package dlsm.engine;

import static dlsm.engine.InspectSupport.EXIT_CORRUPT;
import static dlsm.engine.InspectSupport.EXIT_OK;
import static dlsm.engine.InspectSupport.EXIT_UNSUPPORTED_VERSION;
import static dlsm.engine.InspectSupport.obj;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code inspect wal}: klasifikuje svaki WAL segment (VALID | TORN_TAIL | CORRUPT) istim dekoderom i istim pravilom o
 * prekinutom završetku kao oporavak ({@link WalSegmentScanner}, {@link WalTailRule}). Ništa se ne menja na disku.
 */
final class InspectWal {

    private record Scan(long id, Path path, long size, WalSegmentScanner.Result result, WalCorruptionException error,
                        long validFrames, long firstSequence, long lastSequence, List<Map<String, Object>> frames) {
    }

    private InspectWal() {
    }

    static InspectSupport.Outcome run(DataLayout layout, boolean withFrames) throws IOException {
        List<Scan> scans = new ArrayList<>();
        long previous = 0;
        for (long id : layout.walIds()) {
            Path path = layout.walFile(id);
            List<Map<String, Object>> frames = new ArrayList<>();
            long[] seen = {0, 0, 0}; // count, first, last
            WalSegmentScanner.FrameSink sink = (offset, total, record) -> {
                if (seen[0] == 0) {
                    seen[1] = record.sequence();
                }
                seen[0]++;
                seen[2] = record.sequence();
                if (withFrames) {
                    frames.add(frame(offset, total, record));
                }
            };
            long size = java.nio.file.Files.size(path);
            WalSegmentScanner.Result result = null;
            WalCorruptionException error = null;
            try {
                result = WalSegmentScanner.scan(path, id, previous, sink);
            } catch (WalCorruptionException e) {
                error = e;
            }
            if (seen[0] > 0) {
                previous = seen[2]; // isto kao oporavak: prethodni redni broj prati poslednji važeći okvir
            }
            scans.add(new Scan(id, path, size, result, error, seen[0], seen[1], seen[2], frames));
        }

        // Pravilo o mestu prekinutog završetka: isto kao u oporavku. Segment sa greškom se računa kao segment sa sadržajem.
        List<WalSegmentScanner.Result> forRule = new ArrayList<>();
        for (Scan s : scans) {
            forRule.add(s.result() != null ? s.result()
                    : new WalSegmentScanner.Result(Math.max(1, s.validFrames()), s.firstSequence(), s.lastSequence(), 0, s.size(), false));
        }
        int lastWithContent = WalTailRule.lastWithContent(forRule);

        List<Object> segments = new ArrayList<>();
        WalCorruptionException firstScanError = null;
        WalCorruptionException firstMisplaced = null;
        Scan tornToTruncate = null;
        boolean anyTorn = false;
        for (int i = 0; i < scans.size(); i++) {
            Scan s = scans.get(i);
            String name = s.path().getFileName().toString();
            WalCorruptionException problem = s.error();
            if (problem == null) {
                problem = WalTailRule.misplacedTail(name, s.result(), i, lastWithContent);
                if (problem != null && firstMisplaced == null) {
                    firstMisplaced = problem;
                }
            } else if (firstScanError == null) {
                firstScanError = problem;
            }
            String classification;
            if (problem != null) {
                classification = "CORRUPT";
            } else if (s.result().incompleteTail()) {
                classification = "TORN_TAIL";
                anyTorn = true;
                if (i == lastWithContent) {
                    tornToTruncate = s;
                }
            } else {
                classification = "VALID";
            }
            segments.add(segment(s, name, classification, problem, withFrames));
        }

        // Prvu grešku koju bi oporavak prijavio: greške skeniranja (po id-ju), tek onda pogrešno mesto završetka.
        WalCorruptionException recoveryError = firstScanError != null ? firstScanError : firstMisplaced;
        String status;
        int exit;
        if (recoveryError == null) {
            status = anyTorn ? "TORN_TAIL" : "VALID";
            exit = EXIT_OK;
        } else if (recoveryError instanceof WalUnsupportedVersionException) {
            status = "UNSUPPORTED_VERSION";
            exit = EXIT_UNSUPPORTED_VERSION;
        } else {
            status = "CORRUPT";
            exit = EXIT_CORRUPT;
        }

        Map<String, Object> recovery = obj(
                "outcome", recoveryError == null ? "STARTS" : "FAILS",
                "error", recoveryError == null ? null : problem(recoveryError),
                "truncatesTail", recoveryError == null && tornToTruncate != null
                        ? obj("file", tornToTruncate.path().getFileName().toString(),
                                "atOffset", tornToTruncate.result().validLength(),
                                "bytes", tornToTruncate.size() - tornToTruncate.result().validLength())
                        : null);

        Map<String, Object> doc = obj(
                "command", "wal",
                "status", status,
                "exitCode", exit,
                "directory", "lsm/wal",
                "segmentCount", scans.size(),
                "recovery", recovery,
                "segments", segments);
        return new InspectSupport.Outcome(doc, exit);
    }

    private static Map<String, Object> segment(Scan s, String name, String classification, WalCorruptionException problem,
                                               boolean withFrames) throws IOException {
        byte[] header = InspectSupport.readAt(s.path(), 0, WalFormat.HEADER_LENGTH);
        Map<String, Object> headerDoc = null;
        if (header.length == WalFormat.HEADER_LENGTH) {
            ByteBuffer b = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
            headerDoc = obj(
                    "magic", InspectSupport.magic(header, 8),
                    "version", b.getShort(8) & 0xFFFF,
                    "segmentId", b.getLong(12),
                    "checksum", WalFormat.headerChecksumMatches(header) ? "OK" : "MISMATCH");
        }
        boolean intact = s.result() != null && problem == null;
        Map<String, Object> torn = null;
        if (classification.equals("TORN_TAIL")) {
            torn = tornTail(s);
        }
        List<Object> frames = null;
        if (withFrames) {
            frames = new ArrayList<>(s.frames());
            if (problem != null && s.error() != null && problem.offset() >= WalFormat.HEADER_LENGTH) {
                Map<String, Object> damaged = damagedFrame(s, problem.offset());
                if (damaged != null) {
                    frames.add(damaged);
                }
            }
        }
        long count = s.validFrames();
        Map<String, Object> corruption = problem == null ? null : problem(problem);
        return obj(
                "file", name,
                "id", s.id(),
                "header", headerDoc,
                "sizeBytes", s.size(),
                "classification", classification,
                "recordCount", count,
                "minSequence", count == 0 ? null : (Object) s.firstSequence(),
                "maxSequence", count == 0 ? null : (Object) s.lastSequence(),
                "validLength", intact ? (Object) s.result().validLength() : null,
                "tornTail", torn,
                "corruption", corruption,
                "frames", frames);
    }

    private static Map<String, Object> problem(WalCorruptionException e) {
        return obj(
                "kind", e instanceof WalUnsupportedVersionException ? "UNSUPPORTED_VERSION" : "CORRUPTION",
                "category", e.category().name(),
                "file", e.file(),
                "offset", e.offset(),
                "reason", InspectSupport.reason(e.getMessage()));
    }

    private static Map<String, Object> tornTail(Scan s) throws IOException {
        long start = s.result().validLength();
        long eof = s.size();
        long remaining = eof - start;
        boolean lengthCut = remaining < WalFormat.FRAME_LENGTH_PREFIX;
        Object declared = null;
        if (!lengthCut) {
            byte[] len = InspectSupport.readAt(s.path(), start, 4);
            declared = ByteBuffer.wrap(len).order(ByteOrder.BIG_ENDIAN).getInt() & 0xFFFFFFFFL;
        }
        return obj(
                "frameStartOffset", start,
                "eofOffset", eof,
                "incompleteBytes", remaining,
                "cut", lengthCut ? "INSIDE_LENGTH_HEADER" : "INSIDE_FRAME_BODY",
                "declaredFrameLength", declared);
    }

    private static Map<String, Object> frame(long offset, long total, InternalRecord r) {
        boolean put = r.kind() == InternalRecord.Kind.PUT;
        return obj(
                "offset", offset,
                "totalLength", total,
                "sequence", r.sequence(),
                "kind", put ? "PUT" : "DELETE",
                "key", r.key(),
                "keyLength", r.key().length(),
                "valueLength", put ? r.value().length : 0,
                "checksum", "OK",
                "damaged", false);
    }

    /** Oštećen, ali kompletan okvir: sirova polja i status CRC-a; ništa se ne preskače niti traži dalje. */
    private static Map<String, Object> damagedFrame(Scan s, long offset) throws IOException {
        byte[] prefix = InspectSupport.readAt(s.path(), offset, WalFormat.FRAME_LENGTH_PREFIX);
        if (prefix.length < WalFormat.FRAME_LENGTH_PREFIX) {
            return null;
        }
        ByteBuffer p = ByteBuffer.wrap(prefix).order(ByteOrder.BIG_ENDIAN);
        long total = p.getInt(0) & 0xFFFFFFFFL;
        if (p.getInt(4) != ~(int) total || total < WalFormat.MIN_FRAME_LENGTH || total > WalFormat.MAX_FRAME_LENGTH
                || offset + total > s.size()) {
            return null; // dužina nije pouzdana: nema šta da se prikaže
        }
        byte[] bytes = InspectSupport.readAt(s.path(), offset, (int) total);
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        Boolean crc = WalFormat.frameChecksumMatches(bytes);
        int kind = b.get(10) & 0xFF;
        return obj(
                "offset", offset,
                "totalLength", total,
                "sequence", b.getLong(12),
                "kind", kind == WalFormat.KIND_PUT ? "PUT" : kind == WalFormat.KIND_DELETE ? "DELETE" : "UNKNOWN",
                "key", null,
                "keyLength", b.getShort(20) & 0xFFFF,
                "valueLength", b.getInt(22) & 0xFFFFFFFFL,
                "checksum", crc == null ? "NOT_VERIFIABLE" : crc ? "OK" : "MISMATCH",
                "damaged", true);
    }
}
