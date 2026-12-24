package dlsm.engine;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

/**
 * Čita jedan WAL segment (odeljci 16.3, 16.4). Dekoder ne veruje deklarisanoj dužini pre provere
 * zaštite dužine i granica, i razlikuje nepotpun završetak (sme se odseći) od oštećenja (nikad se ne ignoriše, I7).
 * Radi bez servera baze: ne zavisi od Engine-a.
 */
final class WalSegmentScanner {

    /**
     * @param records        broj važećih okvira
     * @param firstSequence  redni broj prvog važećeg okvira (0 ako ih nema)
     * @param lastSequence   redni broj poslednjeg važećeg okvira (0 ako ih nema)
     * @param validLength    offset do kog je segment važeći (početak nepotpunog završetka, ako ga ima)
     * @param incompleteTail da li iza {@code validLength} postoji nepotpun završni okvir
     */
    record Result(long records, long firstSequence, long lastSequence, long validLength, long fileSize,
                  boolean incompleteTail) {
    }

    private WalSegmentScanner() {
    }

    /** Posmatrač okvira: dobija fizički offset i ukupnu dužinu svakog važećeg okvira. */
    @FunctionalInterface
    interface FrameSink {
        void frame(long offset, long totalLength, InternalRecord record);
    }

    static Result scan(Path file, long expectedSegmentId, long previousSequence, Consumer<InternalRecord> sink)
            throws IOException {
        return scan(file, expectedSegmentId, previousSequence, (offset, total, record) -> sink.accept(record));
    }

    /** Isti dekoder za oporavak i za inspector. Fajl se otvara samo za čitanje; ništa se ne odseca. */
    static Result scan(Path file, long expectedSegmentId, long previousSequence, FrameSink sink)
            throws IOException {
        String name = file.getFileName().toString();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size < WalFormat.HEADER_LENGTH) {
                // Segment se objavljuje tek sa kompletnim, forsiranim zaglavljem: ovo nije posledica pada.
                throw new WalCorruptionException(name + ": segment shorter than its header (" + size + " bytes)", CorruptionCategory.FRAMING);
            }
            ByteBuffer header = ByteBuffer.allocate(WalFormat.HEADER_LENGTH);
            readFully(channel, header, 0, name);
            WalFormat.validateHeader(header.array(), expectedSegmentId, name);

            long position = WalFormat.HEADER_LENGTH;
            long previous = previousSequence;
            long count = 0;
            long first = 0;
            long last = 0;
            boolean tail = false;
            ByteBuffer prefix = ByteBuffer.allocate(WalFormat.FRAME_LENGTH_PREFIX);

            while (position < size) {
                long remaining = size - position;
                String where = name + "@" + position;
                if (remaining < WalFormat.FRAME_LENGTH_PREFIX) {
                    tail = true; // EOF preseca zaštićeno zaglavlje dužine
                    break;
                }
                prefix.clear();
                readFully(channel, prefix, position, where);
                long total = prefix.getInt(0) & 0xFFFFFFFFL;
                int complement = prefix.getInt(4);
                if (complement != ~(int) total) {
                    throw new WalCorruptionException(where + ": frame length protection check failed", CorruptionCategory.FRAMING);
                }
                if (total < WalFormat.MIN_FRAME_LENGTH || total > WalFormat.MAX_FRAME_LENGTH) {
                    throw new WalCorruptionException(where + ": declared frame length out of bounds: " + total, CorruptionCategory.FRAMING);
                }
                if (total > remaining) {
                    tail = true; // važeće zaštićeno zaglavlje, ograničen okvir prelazi EOF
                    break;
                }
                ByteBuffer frame = ByteBuffer.allocate((int) total); // dužina je već ograničena
                readFully(channel, frame, position, where);
                InternalRecord record = WalFormat.decodeFrame(frame.array(), where);
                if (record.sequence() <= previous) {
                    throw new WalCorruptionException(where + ": sequence " + record.sequence()
                            + " is not strictly greater than the previous " + previous, CorruptionCategory.ORDERING);
                }
                previous = record.sequence();
                if (count == 0) {
                    first = previous;
                }
                last = previous;
                sink.frame(position, total, record);
                count++;
                position += total;
            }
            return new Result(count, first, last, position, size, tail);
        }
    }

    private static void readFully(FileChannel channel, ByteBuffer buffer, long position, String where)
            throws IOException {
        long at = position;
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer, at);
            if (n < 0) {
                throw new IOException(where + ": file ended while it was being read");
            }
            at += n;
        }
    }
}
