package dlsm.engine;

import java.util.List;

/**
 * Potpun opis objavljenog skupa SSTable (odeljak 18). Nije istorija; svaka zamena je ceo nov snapshot.
 *
 * @param generation             {@code manifestGeneration}; raste za 1 pri svakom objavljivanju
 * @param nextTableId            veći od svakog ID-ja tabele rezervisanog pre serijalizacije ovog manifesta
 * @param flushedThroughSequence H: efekat svake važeće mutacije {@code <= H} ugrađen je u objavljene SSTable
 * @param sstables               ceo merodavni skup
 */
record Manifest(long generation, long nextTableId, long flushedThroughSequence, List<TableEntry> sstables) {

    static final int FORMAT_VERSION = 2;

    /** Početak poslednjeg reda: {@code   "checksum": "} (FORMAT.md, odeljak o manifestu verzije 2). */
    static final String CHECKSUM_PREFIX = "  \"checksum\": \"";
    /** Kraj fajla posle 8 heksadecimalnih cifara sume. */
    static final String CHECKSUM_SUFFIX = "\"\n}\n";
    static final int CHECKSUM_HEX_DIGITS = 8;
    /** Dužina fiksnog repa fajla (poslednji red sa sumom + zatvaranje objekta), u bajtovima (sve je ASCII). */
    static final int TRAILER_LENGTH = CHECKSUM_PREFIX.length() + CHECKSUM_HEX_DIGITS + CHECKSUM_SUFFIX.length();

    /** CRC32C nad datim bajtovima, kao 8 malih heksadecimalnih cifara. */
    static String crcHex(byte[] bytes, int length) {
        java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(bytes, 0, length);
        return String.format("%08x", crc.getValue());
    }

    /** Jedna objavljena tabela; polja iz odeljka 18. */
    record TableEntry(long tableId, String file, String minKey, String maxKey, long minSequence, long maxSequence,
                      long entryCount, long sizeBytes) {

        static TableEntry of(SSTableMeta m) {
            return new TableEntry(m.tableId(), DataLayout.sstFileName(m.tableId()), m.minKey(), m.maxKey(),
                    m.minSequence(), m.maxSequence(), m.entryCount(), m.sizeBytes());
        }
    }

    Manifest {
        sstables = List.copyOf(sstables);
    }

    /** Početni kompletan prazan manifest generacije 0 (odeljak 14.2). */
    static Manifest empty() {
        return new Manifest(0, 1, 0, List.of());
    }

    /**
     * Deterministička serijalizacija verzije 2: telo (sva polja osim sume, tačno kao u odeljku 18, završeno sa
     * {@code ",\n"}) i fiksan rep sa CRC32C-om svih bajtova tela. Suma pokriva bajt-po-bajt sve pre svog reda.
     */
    String toJson() {
        String body = bodyJson();
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return body + CHECKSUM_PREFIX + crcHex(bytes, bytes.length) + CHECKSUM_SUFFIX;
    }

    private String bodyJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"formatVersion\": ").append(FORMAT_VERSION).append(",\n");
        sb.append("  \"generation\": ").append(generation).append(",\n");
        sb.append("  \"nextTableId\": ").append(nextTableId).append(",\n");
        sb.append("  \"flushedThroughSequence\": ").append(flushedThroughSequence).append(",\n");
        if (sstables.isEmpty()) {
            sb.append("  \"sstables\": [],\n");
        } else {
            sb.append("  \"sstables\": [\n");
            for (int n = 0; n < sstables.size(); n++) {
                TableEntry e = sstables.get(n);
                sb.append("    {\n");
                sb.append("      \"tableId\": ").append(e.tableId()).append(",\n");
                sb.append("      \"file\": ").append(Json.quote(e.file())).append(",\n");
                sb.append("      \"minKey\": ").append(Json.quote(e.minKey())).append(",\n");
                sb.append("      \"maxKey\": ").append(Json.quote(e.maxKey())).append(",\n");
                sb.append("      \"minSequence\": ").append(e.minSequence()).append(",\n");
                sb.append("      \"maxSequence\": ").append(e.maxSequence()).append(",\n");
                sb.append("      \"entryCount\": ").append(e.entryCount()).append(",\n");
                sb.append("      \"sizeBytes\": ").append(e.sizeBytes()).append("\n");
                sb.append("    }").append(n + 1 < sstables.size() ? ",\n" : "\n");
            }
            sb.append("  ],\n");
        }
        return sb.toString();
    }
}
