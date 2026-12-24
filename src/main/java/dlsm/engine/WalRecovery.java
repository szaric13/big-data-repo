package dlsm.engine;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Ponovna primena važećih WAL zapisa u MemTable (odeljci 16.1, 16.4, 21.1, 21.3; I6, I7).
 * Čitaju se SVI segmenti u rastućem ID-ju i potpuno se validiraju, ali se u MemTable primenjuju samo zapisi sa
 * {@code sequence > flushedThroughSequence}: ostale već nosi objavljena SSTable. Redni brojevi pokrivenih zapisa
 * i dalje ulaze u {@code maxSequence}, da se sledeći broj nikada ne sudari sa trajnim zapisom.
 */
final class WalRecovery {

    /**
     * @param table             ponovo izgrađena MemTable od zapisa iznad praga (još nije zamrznuta)
     * @param maxSequence       najveći viđeni važeći redni broj (i pokrivenih zapisa), 0 ako nema zapisa
     * @param dataSegmentIds    segmenti sa bar jednim zapisom iznad praga: štite oporavljenu generaciju, ostaju
     * @param coveredSegmentIds segmenti čiji su SVI zapisi na ili ispod praga: suvišni, oporavak ih povlači
     * @param emptySegmentIds   važeći segmenti bez ijednog zapisa (posle odsecanja); oporavak ih sme povući
     * @param scannedBySegment  rezultat skeniranja svakog segmenta (opseg rednih brojeva i veličina, za status)
     */
    record Result(MemTable table, long maxSequence, List<Long> dataSegmentIds, List<Long> coveredSegmentIds,
                  List<Long> emptySegmentIds, java.util.Map<Long, WalSegmentScanner.Result> scannedBySegment) {
    }

    private record Scanned(long id, Path path, WalSegmentScanner.Result result, long applied) {
    }

    private WalRecovery() {
    }

    static Result recover(DataLayout layout, WalCounters counters, long flushedThroughSequence)
            throws IOException {
        return recover(layout, counters, flushedThroughSequence, FailpointRegistry.DISABLED);
    }

    static Result recover(DataLayout layout, WalCounters counters, long flushedThroughSequence,
                          FailpointRegistry failpoints) throws IOException {
        MemTable table = new MemTable();
        List<Scanned> scanned = new ArrayList<>();
        long previous = 0;

        for (long id : layout.walIds()) {
            Path path = layout.walFile(id);
            long[] applied = {0};
            WalSegmentScanner.Result r = WalSegmentScanner.scan(path, id, previous, record -> {
                if (record.sequence() > flushedThroughSequence) { // pravilo ponovne primene, odeljak 21.3
                    table.apply(record);
                    counters.cells().recordsReplayed.incrementAndGet();
                    applied[0]++;
                }
            });
            if (r.records() > 0) {
                previous = r.lastSequence();
            }
            scanned.add(new Scanned(id, path, r, applied[0]));
        }

        // Nepotpun završetak sme da se odseče samo iz poslednjeg segmenta koji uopšte ima sadržaj.
        // Ako iza njega postoji još sadržaja, to je unutrašnji okvir: oštećenje, ne sme se preskočiti.
        List<WalSegmentScanner.Result> results = new ArrayList<>();
        for (Scanned s : scanned) {
            results.add(s.result());
        }
        int lastWithContent = WalTailRule.lastWithContent(results);
        for (int i = 0; i < scanned.size(); i++) {
            Scanned s = scanned.get(i);
            WalCorruptionException misplaced = WalTailRule.misplacedTail(s.path().getFileName().toString(), s.result(), i, lastWithContent);
            if (misplaced != null) {
                throw misplaced;
            }
        }
        if (lastWithContent >= 0 && scanned.get(lastWithContent).result().incompleteTail()) {
            Scanned s = scanned.get(lastWithContent);
            try (FileChannel channel = FileChannel.open(s.path(), StandardOpenOption.WRITE)) {
                channel.truncate(s.result().validLength());
                channel.force(true);
            }
            counters.cells().truncatedTails.incrementAndGet();
            // Hook samo kada je popravka stvarno izvršena i forsirana (CP1 26.2): inače nema šta da se dokaže.
            failpoints.hit(Failpoints.RECOVERY_AFTER_WAL_TAIL_TRUNCATE, null);
        }

        List<Long> data = new ArrayList<>();
        List<Long> covered = new ArrayList<>();
        List<Long> empty = new ArrayList<>();
        for (Scanned s : scanned) {
            if (s.result().records() == 0) {
                empty.add(s.id());
            } else if (s.applied() > 0) {
                data.add(s.id());
            } else {
                covered.add(s.id());
            }
        }
        java.util.Map<Long, WalSegmentScanner.Result> byId = new java.util.LinkedHashMap<>();
        for (Scanned s : scanned) {
            byId.put(s.id(), s.result());
        }
        return new Result(table, previous, data, covered, empty, byId);
    }
}
