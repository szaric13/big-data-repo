package dlsm.engine;

import java.util.List;

/**
 * Jedino pravilo o tome gde se nepotpun završetak WAL-a sme odseći. Koriste ga oporavak (koji odseca) i offline
 * inspector (koji samo klasifikuje), pa se njihove odluke ne mogu razići.
 */
final class WalTailRule {

    private WalTailRule() {
    }

    /**
     * Indeks poslednjeg segmenta koji uopšte ima sadržaj (važeće okvire ili nepotpun završetak), ili -1.
     * Segmenti su uređeni po numeričkom id-ju.
     */
    static int lastWithContent(List<WalSegmentScanner.Result> results) {
        int last = -1;
        for (int i = 0; i < results.size(); i++) {
            WalSegmentScanner.Result r = results.get(i);
            if (r.records() > 0 || r.incompleteTail()) {
                last = i;
            }
        }
        return last;
    }

    /**
     * Greška koju oporavak prijavljuje kada nepotpun završetak stoji u segmentu koji nije poslednji sa sadržajem
     * (unutrašnji okvir: oštećenje, nikad se ne preskače), ili {@code null} ako je završetak na dozvoljenom mestu.
     */
    static WalCorruptionException misplacedTail(String fileName, WalSegmentScanner.Result result, int index, int lastWithContent) {
        if (result.incompleteTail() && index != lastWithContent) {
            return new WalCorruptionException(fileName + ": incomplete frame inside the log (later segments contain data)",
                    CorruptionCategory.FRAMING, fileName, result.validLength());
        }
        return null;
    }
}
