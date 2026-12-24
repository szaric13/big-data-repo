package dlsm.engine;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/**
 * k-struko spajanje za compaction (odeljak 20.2). Za svaki ključ vraća tačno jedan zapis: onaj sa NAJVEĆIM rednim
 * brojem (I3), nikad prema poziciji izvora, ID-ju tabele ni starosti fajla. Tombstone je prava verzija i zadržava se
 * (I8). Izlaz je strogo rastući po ključu. Dva zapisa istog ključa sa istim rednim brojem su kršenje invarijante
 * (redni brojevi su jedinstveni) i prijavljuju se izričito, a ne rešavaju proizvoljno.
 */
final class CompactionMerge implements Iterator<InternalRecord> {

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

    private final PriorityQueue<Cursor> heap = new PriorityQueue<>((a, b) -> a.current.key().compareTo(b.current.key()));
    private final List<Cursor> group = new ArrayList<>();
    private InternalRecord next;

    CompactionMerge(List<Iterator<InternalRecord>> sources) {
        for (Iterator<InternalRecord> source : sources) {
            Cursor cursor = new Cursor(source);
            if (cursor.current != null) {
                heap.add(cursor);
            }
        }
        advance();
    }

    private void advance() {
        if (heap.isEmpty()) {
            next = null;
            return;
        }
        String key = heap.peek().current.key();
        group.clear();
        InternalRecord winner = null;
        while (!heap.isEmpty() && heap.peek().current.key().equals(key)) {
            Cursor cursor = heap.poll();
            group.add(cursor);
            if (winner != null && cursor.current.sequence() == winner.sequence()) {
                throw new IllegalStateException("two versions of key '" + key + "' carry the same sequence "
                        + winner.sequence() + ": sequence numbers must be unique");
            }
            if (winner == null || cursor.current.sequence() > winner.sequence()) {
                winner = cursor.current;
            }
        }
        for (Cursor cursor : group) {
            cursor.advance();
            if (cursor.current != null) {
                heap.add(cursor);
            }
        }
        next = winner;
    }

    @Override
    public boolean hasNext() {
        return next != null;
    }

    @Override
    public InternalRecord next() {
        if (next == null) {
            throw new NoSuchElementException();
        }
        InternalRecord result = next;
        advance();
        return result;
    }
}
