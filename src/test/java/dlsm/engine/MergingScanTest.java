package dlsm.engine;

import static dlsm.engine.TestWal.del;
import static dlsm.engine.TestWal.put;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Iterator;
import java.util.List;
import org.junit.jupiter.api.Test;

/** k-struko spajanje bez ikakvog znanja o MemTable ili SSTable: pobednik je redni broj, nikad pozicija (I3). */
class MergingScanTest {

    @SafeVarargs
    private static List<Iterator<InternalRecord>> sources(List<InternalRecord>... lists) {
        List<Iterator<InternalRecord>> iterators = new java.util.ArrayList<>();
        for (List<InternalRecord> list : lists) {
            iterators.add(list.iterator());
        }
        return iterators;
    }

    private static List<String> render(List<InternalRecord> records) {
        return records.stream()
                .map(r -> r.key() + "=" + new String(r.value(), java.nio.charset.StandardCharsets.UTF_8))
                .toList();
    }

    @Test
    void sourceListedLastWinsWhenItsSequenceIsHigher() {
        var first = List.of(put("a", 1, "old"));
        var second = List.of(put("a", 9, "new"));
        assertEquals(List.of("a=new"), render(MergingScan.merge(sources(first, second), "z", 10)));
    }

    @Test
    void sourceListedFirstWinsWhenItsSequenceIsHigher() {
        var first = List.of(put("a", 9, "new"));
        var second = List.of(put("a", 1, "old"));
        assertEquals(List.of("a=new"), render(MergingScan.merge(sources(first, second), "z", 10)));
    }

    @Test
    void newerTombstoneInAnyPositionHidesTheKey() {
        assertTrue(MergingScan.merge(sources(List.of(del("a", 5)), List.of(put("a", 2, "v"))), "z", 10).isEmpty());
        assertTrue(MergingScan.merge(sources(List.of(put("a", 2, "v")), List.of(del("a", 5))), "z", 10).isEmpty());
    }

    @Test
    void newerPutBeatsOlderTombstoneInAnyPosition() {
        assertEquals(List.of("a=v"),
                render(MergingScan.merge(sources(List.of(put("a", 7, "v")), List.of(del("a", 5))), "z", 10)));
        assertEquals(List.of("a=v"),
                render(MergingScan.merge(sources(List.of(del("a", 5)), List.of(put("a", 7, "v"))), "z", 10)));
    }

    @Test
    void outputIsAscendingByKeyAcrossInterleavedSources() {
        var s1 = List.of(put("a", 1, "1"), put("d", 4, "4"), put("g", 7, "7"));
        var s2 = List.of(put("b", 2, "2"), put("e", 5, "5"));
        var s3 = List.of(put("c", 3, "3"), put("f", 6, "6"));
        assertEquals(List.of("a=1", "b=2", "c=3", "d=4", "e=5", "f=6", "g=7"),
                render(MergingScan.merge(sources(s1, s2, s3), "z", 100)));
    }

    @Test
    void threeVersionsOfOneKeyEmitExactlyTheHighestSequence() {
        var s1 = List.of(put("k", 3, "mid"));
        var s2 = List.of(put("k", 8, "top"));
        var s3 = List.of(put("k", 1, "low"));
        assertEquals(List.of("k=top"), render(MergingScan.merge(sources(s1, s2, s3), "z", 10)));
    }

    @Test
    void tombstonesAreNotCountedInLimit() {
        var s1 = List.of(put("a", 1, "A"), del("b", 6), put("c", 3, "C"), put("d", 4, "D"));
        var s2 = List.of(put("b", 2, "B"));
        assertEquals(List.of("a=A", "c=C", "d=D"), render(MergingScan.merge(sources(s1, s2), "z", 3)));
        assertEquals(List.of("a=A", "c=C"), render(MergingScan.merge(sources(s1, s2), "z", 2)));
    }

    @Test
    void endExclusiveIsNeverEmittedEvenIfASourceReturnsIt() {
        var s1 = List.of(put("a", 1, "A"), put("m", 2, "M"), put("n", 3, "N"));
        assertEquals(List.of("a=A"), render(MergingScan.merge(sources(s1), "m", 10)));
    }

    @Test
    void emptyAndNoSources() {
        assertTrue(MergingScan.merge(List.of(), "z", 10).isEmpty());
        assertTrue(MergingScan.merge(sources(List.of(), List.of()), "z", 10).isEmpty());
    }

    @Test
    void limitZeroReturnsNothing() {
        assertTrue(MergingScan.merge(sources(List.of(put("a", 1, "A"))), "z", 0).isEmpty());
    }
}
