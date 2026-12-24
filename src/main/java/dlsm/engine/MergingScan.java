package dlsm.engine;

import dlsm.engine.InternalRecord.Kind;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * k-struko spajanje po ključu za SCAN (odeljak 11, korak 8). Za svaki ključ bira verziju sa NAJVEĆIM rednim
 * brojem iz svih izvora, nikad po poziciji izvora (I3). Emituje samo PUT; tombstone pobeđuje i skriva ključ,
 * ali ne ulazi u {@code limit}. Ne zna ni za MemTable ni za SSTable: prima samo iteratore.
 */
final class MergingScan {

    private static final class Cursor {
        final Iterator<InternalRecord> iterator;
        InternalRecord current;

        Cursor(Iterator<InternalRecord> iterator) {
            this.iterator = iterator;
            advance();
        }

        void advance() {
            current = iterator.hasNext() ? iterator.next() : null;
        }
    }

    private MergingScan() {
    }

    /** Pobednički PUT zapisi, rastuće po ključu, najviše {@code limit}, svi ključevi strogo manji od {@code endExclusive}. */
    static List<InternalRecord> merge(List<Iterator<InternalRecord>> sources, String endExclusive, int limit) {
        PriorityQueue<Cursor> heap = new PriorityQueue<>((a, b) -> a.current.key().compareTo(b.current.key()));
        for (Iterator<InternalRecord> source : sources) {
            Cursor cursor = new Cursor(source);
            if (cursor.current != null) {
                heap.add(cursor);
            }
        }

        List<InternalRecord> result = new ArrayList<>();
        List<Cursor> group = new ArrayList<>();
        while (!heap.isEmpty() && result.size() < limit) {
            String key = heap.peek().current.key();
            if (key.compareTo(endExclusive) >= 0) {
                break; // endExclusive se ne emituje čak ni ako ga iterator izvora vrati
            }
            group.clear();
            InternalRecord winner = null;
            while (!heap.isEmpty() && heap.peek().current.key().equals(key)) {
                Cursor cursor = heap.poll();
                group.add(cursor);
                if (winner == null || cursor.current.sequence() > winner.sequence()) {
                    winner = cursor.current;
                }
            }
            if (winner.kind() == Kind.PUT) {
                result.add(winner);
            }
            for (Cursor cursor : group) {
                cursor.advance();
                if (cursor.current != null) {
                    heap.add(cursor);
                }
            }
        }
        return result;
    }
}
