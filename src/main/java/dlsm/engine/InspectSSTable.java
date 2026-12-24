package dlsm.engine;

import static dlsm.engine.InspectSupport.EXIT_CORRUPT;
import static dlsm.engine.InspectSupport.EXIT_OK;
import static dlsm.engine.InspectSupport.EXIT_UNSUPPORTED_VERSION;
import static dlsm.engine.InspectSupport.obj;

import dlsm.engine.SSTableFormat.Footer;
import dlsm.engine.SSTableFormat.IndexEntry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code inspect sstable}: pokreće ISTI validator kao pokretanje ({@link SSTable#validateReadOnly}) sa posmatračem
 * koji pamti šta je dekodirano, pa je verdikt uvek isti kao engine-ov. Radi i nad orphan tabelom (nema manifesta).
 */
final class InspectSSTable {

    private InspectSSTable() {
    }

    /** Skuplja sve što validator dekodira, redom kojim ga dekodira. */
    private static final class Collector implements SSTable.Observer {
        final boolean withRecords;
        String stage = "header";
        Long headerId;
        Footer footer;
        long fileSize;
        List<IndexEntry> index;
        BloomFilter.Decoded bloom;
        long bloomRegionLength;
        long blocksVerified;
        long puts;
        long deletes;
        final List<Object> records = new ArrayList<>();

        Collector(boolean withRecords) {
            this.withRecords = withRecords;
        }

        @Override
        public void stage(String name) {
            stage = name;
        }

        @Override
        public void header(long tableId) {
            headerId = tableId;
        }

        @Override
        public void footer(Footer f, long size) {
            footer = f;
            fileSize = size;
        }

        @Override
        public void index(List<IndexEntry> entries) {
            index = entries;
        }

        @Override
        public void bloom(BloomFilter.Decoded region, long regionLength) {
            bloom = region;
            bloomRegionLength = regionLength;
        }

        @Override
        public void block(IndexEntry entry, List<InternalRecord> blockRecords) {
            blocksVerified++;
            long offset = entry.offset() + 8; // zapisi počinju iza zaglavlja bloka (u32 payload, u32 count)
            for (InternalRecord r : blockRecords) {
                boolean put = r.kind() == InternalRecord.Kind.PUT;
                int valueLength = put ? r.value().length : 0;
                if (put) {
                    puts++;
                } else {
                    deletes++;
                }
                if (withRecords) {
                    records.add(obj(
                            "offset", offset,
                            "blockOffset", entry.offset(),
                            "key", r.key(),
                            "sequence", r.sequence(),
                            "kind", put ? "PUT" : "DELETE",
                            "valueLength", valueLength,
                            "tombstone", !put));
                }
                offset += SSTableFormat.ENTRY_FIXED + r.key().length() + valueLength;
            }
        }
    }

    static InspectSupport.Outcome run(Path file, long expectedTableId, boolean withRecords) throws IOException {
        String name = file.getFileName().toString();
        long size = java.nio.file.Files.size(file);
        byte[] headerBytes = InspectSupport.readAt(file, 0, SSTableFormat.HEADER_LENGTH);
        Map<String, Object> header = rawHeader(headerBytes);

        long expected = expectedTableId;
        if (expected < 0) {
            long fromName = DataLayout.parseSstFileName(name);
            long fromHeader = headerBytes.length == SSTableFormat.HEADER_LENGTH
                    ? ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN).getLong(12) : 0;
            expected = fromName >= 0 ? fromName : fromHeader;
        }

        Collector c = new Collector(withRecords);
        SSTable.Validated valid = null;
        SSTableCorruptionException error = null;
        try {
            valid = SSTable.validateReadOnly(file, expected, c);
        } catch (SSTableCorruptionException e) {
            error = e;
        }

        String status = error == null ? "VALID" : error instanceof SSTableUnsupportedVersionException ? "UNSUPPORTED_VERSION" : "CORRUPT";
        int exit = error == null ? EXIT_OK : error instanceof SSTableUnsupportedVersionException ? EXIT_UNSUPPORTED_VERSION : EXIT_CORRUPT;

        Footer f = c.footer;
        long blockCount = f != null ? f.blockCount() : (c.index != null ? c.index.size() : 0);

        Map<String, Object> checksums = obj(
                "header", regionChecksum("header", c, error),
                "footer", regionChecksum("footer", c, error),
                "index", regionChecksum("index", c, error),
                "bloom", regionChecksum("bloom", c, error),
                "blocks", obj("total", f == null ? null : (Object) blockCount, "verified", c.blocksVerified,
                        "status", regionChecksum("blocks", c, error)));

        Map<String, Object> doc = obj(
                "command", "sstable",
                "status", status,
                "exitCode", exit,
                "file", name,
                "tableId", c.headerId == null ? null : (Object) c.headerId,
                "sizeBytes", size,
                "format", header == null ? null : header.get("magic"),
                "formatVersion", header == null ? null : header.get("version"),
                "header", header,
                "footer", f == null ? null : footerDoc(f, size),
                "regions", f == null ? null : regions(f, size),
                "bloom", c.bloom == null ? null : obj(
                        "algorithm", "SHA256_DOUBLE",
                        "algorithmId", BloomFilter.ALGORITHM_SHA256_DOUBLE,
                        "probes", BloomFilter.PROBES,
                        "bitCount", c.bloom.filter().bitCount(),
                        "entryCount", c.bloom.entryCount(),
                        "regionLength", c.bloomRegionLength),
                "index", c.index == null ? null : indexDoc(c.index),
                "checksums", checksums,
                "entries", error == null ? obj("total", c.puts + c.deletes, "puts", c.puts, "tombstones", c.deletes) : null,
                "problem", error == null ? null : problem(error, c, size),
                "records", withRecords ? c.records : null);
        return new InspectSupport.Outcome(doc, exit);
    }

    /** Zaglavlje direktno iz bajtova, samo za prikaz; verdikt daje validator. CRC isti ({@link SSTableFormat#crc}). */
    private static Map<String, Object> rawHeader(byte[] h) {
        if (h.length != SSTableFormat.HEADER_LENGTH) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.BIG_ENDIAN);
        return obj(
                "magic", InspectSupport.magic(h, 8),
                "version", b.getShort(8) & 0xFFFF,
                "tableId", b.getLong(12),
                "checksum", SSTableFormat.crc(h, 0, 20) == b.getInt(20) ? "OK" : "MISMATCH");
    }

    private static Map<String, Object> footerDoc(Footer f, long size) {
        return obj(
                "offset", size - SSTableFormat.FOOTER_LENGTH,
                "length", SSTableFormat.FOOTER_LENGTH,
                "magic", new String(SSTableFormat.FOOTER_MAGIC, java.nio.charset.StandardCharsets.US_ASCII),
                "version", SSTableFormat.FORMAT_VERSION,
                "tableId", f.tableId(),
                "entryCount", f.entryCount(),
                "blockCount", f.blockCount(),
                "minKey", f.minKey(),
                "maxKey", f.maxKey(),
                "minSequence", f.minSequence(),
                "maxSequence", f.maxSequence(),
                "checksum", "OK");
    }

    private static Map<String, Object> regions(Footer f, long size) {
        return obj(
                "header", obj("offset", 0, "length", SSTableFormat.HEADER_LENGTH),
                "data", obj("offset", f.dataOffset(), "length", f.dataLength()),
                "index", obj("offset", f.indexOffset(), "length", f.indexLength()),
                "bloom", obj("offset", f.bloomOffset(), "length", f.bloomLength()),
                "footer", obj("offset", size - SSTableFormat.FOOTER_LENGTH, "length", SSTableFormat.FOOTER_LENGTH));
    }

    private static List<Object> indexDoc(List<IndexEntry> index) {
        List<Object> out = new ArrayList<>();
        for (IndexEntry e : index) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("firstKey", e.firstKey());
            m.put("offset", e.offset());
            m.put("length", e.length());
            out.add(m);
        }
        return out;
    }

    /** OK / MISMATCH / NOT_VERIFIED (strukturni otkaz u toj oblasti) / NOT_CHECKED (validator nije stigao dotle). */
    private static String regionChecksum(String region, Collector c, SSTableCorruptionException error) {
        boolean passed = switch (region) {
            case "header" -> c.headerId != null;
            case "footer" -> c.footer != null;
            case "index" -> c.index != null;
            case "bloom" -> c.bloom != null;
            default -> error == null;
        };
        if (passed) {
            return "OK";
        }
        if (region.equals("blocks") && c.stage.equals("statistics")) {
            return "OK"; // svi blokovi su prošli; otkazalo je tek poređenje statistike footer-a
        }
        if (error == null) {
            return "NOT_CHECKED";
        }
        String failing = regionOfStage(c.stage);
        if (!failing.equals(region)) {
            return "NOT_CHECKED";
        }
        return error.category() == CorruptionCategory.CHECKSUM ? "MISMATCH" : "NOT_VERIFIED";
    }

    private static String regionOfStage(String stage) {
        return stage.startsWith("block@") ? "blocks" : stage;
    }

    private static Map<String, Object> problem(SSTableCorruptionException e, Collector c, long size) {
        String stage = c.stage;
        Object offset = null;
        if (e.getMessage() != null && e.getMessage().matches("^[^\\s:]+@\\d+: .*")) {
            offset = e.offset();
        } else if (stage.equals("header")) {
            offset = 0L;
        } else if (stage.equals("footer")) {
            offset = size - SSTableFormat.FOOTER_LENGTH;
        } else if (stage.equals("index") && c.footer != null) {
            offset = c.footer.indexOffset();
        } else if (stage.equals("bloom") && c.footer != null) {
            offset = c.footer.bloomOffset();
        } else if (stage.startsWith("block@")) {
            offset = Long.parseLong(stage.substring("block@".length()));
        }
        return obj(
                "kind", e instanceof SSTableUnsupportedVersionException ? "UNSUPPORTED_VERSION" : "CORRUPTION",
                "category", e.category().name(),
                "stage", stage,
                "offset", offset,
                "reason", InspectSupport.reason(e.getMessage()));
    }
}
