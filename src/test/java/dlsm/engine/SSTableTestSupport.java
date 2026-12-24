package dlsm.engine;

import dlsm.engine.InternalRecord.Kind;
import dlsm.engine.SSTableFormat.Footer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

/** Pomoćne funkcije za testove SSTable-a i manifesta. */
final class SSTableTestSupport {

    private SSTableTestSupport() {
    }

    static InternalRecord put(String key, long seq, String value) {
        return new InternalRecord(key, seq, Kind.PUT, value.getBytes(StandardCharsets.UTF_8));
    }

    static InternalRecord put(String key, long seq, byte[] value) {
        return new InternalRecord(key, seq, Kind.PUT, value);
    }

    static InternalRecord del(String key, long seq) {
        return new InternalRecord(key, seq, Kind.DELETE, null);
    }

    static SSTableMeta build(Path file, long id, InternalRecord... records) throws IOException {
        return build(file, id, Arrays.asList(records));
    }

    static SSTableMeta build(Path file, long id, List<InternalRecord> records) throws IOException {
        return SSTableWriter.write(file, id, records.iterator(), records.size());
    }

    /** Pravi raspored direktorijuma bez Engine-a (za testove writer-a i manifest store-a). */
    static DataLayout layout(Path root) throws IOException {
        DataLayout layout = new DataLayout(root);
        Files.createDirectories(layout.walDir());
        Files.createDirectories(layout.sstDir());
        Files.createDirectories(layout.tmpDir());
        return layout;
    }

    /** Gradi i finalizuje (force, rename, force dir) tabelu u sst/ - još NIJE objavljena. */
    static SSTableMeta install(DataLayout layout, long id, InternalRecord... records) throws IOException {
        Path tmp = SSTableWriter.newTmpPath(layout, id);
        SSTableMeta meta = SSTableWriter.write(tmp, id, Arrays.asList(records).iterator(), records.length);
        SSTableWriter.finalizeFile(layout, tmp, id, DurableIo.SYSTEM);
        return meta;
    }

    static Manifest manifestOf(long generation, long nextTableId, long flushed, SSTableMeta... tables) {
        return new Manifest(generation, nextTableId, flushed,
                Arrays.stream(tables).map(Manifest.TableEntry::of).toList());
    }

    static byte[] bytes(Path file) throws IOException {
        return Files.readAllBytes(file);
    }

    static void flip(Path file, long offset) throws IOException {
        byte[] b = Files.readAllBytes(file);
        b[(int) offset] ^= 0x01;
        Files.write(file, b);
    }

    static Footer footerOf(byte[] file) {
        return SSTableFormat.decodeFooter(Arrays.copyOfRange(file, file.length - SSTableFormat.FOOTER_LENGTH, file.length), "test");
    }

    static void rewriteFooter(Path file, Footer footer) throws IOException {
        byte[] b = Files.readAllBytes(file);
        byte[] f = SSTableFormat.encodeFooter(footer);
        System.arraycopy(f, 0, b, b.length - SSTableFormat.FOOTER_LENGTH, f.length);
        Files.write(file, b);
    }

    static Footer withLengths(Footer f, long dataLength, long indexOffset, long indexLength, long bloomOffset, long bloomLength) {
        return new Footer(f.tableId(), f.dataOffset(), dataLength, indexOffset, indexLength, bloomOffset, bloomLength,
                f.entryCount(), f.blockCount(), f.minSequence(), f.maxSequence(), f.minKey(), f.maxKey());
    }

    static Footer withStats(Footer f, long entryCount, long minSeq, long maxSeq, String minKey, String maxKey) {
        return new Footer(f.tableId(), f.dataOffset(), f.dataLength(), f.indexOffset(), f.indexLength(),
                f.bloomOffset(), f.bloomLength(), entryCount, f.blockCount(), minSeq, maxSeq, minKey, maxKey);
    }

    static List<InternalRecord> drain(Iterator<InternalRecord> it) {
        java.util.ArrayList<InternalRecord> out = new java.util.ArrayList<>();
        it.forEachRemaining(out::add);
        return out;
    }

    static List<String> keysOf(List<InternalRecord> records) {
        return records.stream().map(InternalRecord::key).toList();
    }

    /** 200 ključeva key000..key199, vrednost 100 bajtova, svaki 10. je tombstone; sequence = i + 1. */
    static List<InternalRecord> standardRecords() {
        java.util.ArrayList<InternalRecord> out = new java.util.ArrayList<>();
        for (int i = 0; i < 200; i++) {
            String key = String.format("key%03d", i);
            out.add(i % 10 == 9 ? del(key, i + 1) : put(key, i + 1, ("v" + i + "-").repeat(40).substring(0, 100)));
        }
        return out;
    }

    static ByteBuffer buf(int n) {
        return ByteBuffer.allocate(n).order(java.nio.ByteOrder.BIG_ENDIAN);
    }
}
