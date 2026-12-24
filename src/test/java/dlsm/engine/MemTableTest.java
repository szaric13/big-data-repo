package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.InternalRecord.Kind;
import org.junit.jupiter.api.Test;

/** Pravilo: zapis menja MemTable i logički zbir samo ako pobeđuje po rednom broju (I3, odeljak 10). */
class MemTableTest {

    private static InternalRecord put(String key, long seq, int valueLength) {
        return new InternalRecord(key, seq, Kind.PUT, new byte[valueLength]);
    }

    private static InternalRecord tombstone(String key, long seq) {
        return new InternalRecord(key, seq, Kind.DELETE, null);
    }

    @Test
    void winningRecordIsAppliedAndCounted() {
        MemTable table = new MemTable();
        assertTrue(table.apply(put("k", 1, 3)));
        assertEquals(32 + 1 + 3, table.logicalBytes());
    }

    @Test
    void lowerSequenceIsDiscardedAndDoesNotChangeBytes() {
        MemTable table = new MemTable();
        table.apply(put("k", 10, 5));

        assertFalse(table.apply(put("k", 5, 100)));

        assertEquals(32 + 1 + 5, table.logicalBytes());
        assertEquals(10, table.find("k").sequence());
        assertEquals(5, table.find("k").storedValueByteLength());
    }

    @Test
    void equalSequenceIsDiscardedAndDoesNotChangeBytes() {
        MemTable table = new MemTable();
        table.apply(put("k", 10, 5));

        assertFalse(table.apply(put("k", 10, 50)));

        assertEquals(32 + 1 + 5, table.logicalBytes());
    }

    @Test
    void olderTombstoneDoesNotReplaceNewerPut() {
        MemTable table = new MemTable();
        table.apply(put("k", 10, 5));

        assertFalse(table.apply(tombstone("k", 9)));

        assertEquals(Kind.PUT, table.find("k").kind());
        assertEquals(32 + 1 + 5, table.logicalBytes());
    }

    @Test
    void newerTombstoneReplacesPutAndCountsZeroValueBytes() {
        MemTable table = new MemTable();
        table.apply(put("k", 10, 5));

        assertTrue(table.apply(tombstone("k", 11)));

        assertEquals(Kind.DELETE, table.find("k").kind());
        assertEquals(32 + 1, table.logicalBytes());
    }

    @Test
    void emptyValueAndTombstoneHaveTheSameLogicalSize() {
        MemTable emptyValue = new MemTable();
        emptyValue.apply(put("k", 1, 0));
        MemTable deleted = new MemTable();
        deleted.apply(tombstone("k", 1));

        assertEquals(deleted.logicalBytes(), emptyValue.logicalBytes());
        assertEquals(33, emptyValue.logicalBytes());
    }

    @Test
    void maxSequenceTracksOnlyWinningRecords() {
        MemTable table = new MemTable();
        assertEquals(0, table.maxSequence());
        table.apply(put("a", 7, 1));
        table.apply(put("b", 3, 1));
        assertEquals(7, table.maxSequence());
        table.apply(put("a", 2, 1)); // odbačen
        assertEquals(7, table.maxSequence());
    }

    @Test
    void frozenTableRejectsEveryWriteAndKeepsItsContent() {
        MemTable table = new MemTable();
        table.apply(put("k", 1, 4));
        table.freeze();

        assertTrue(table.isFrozen());
        assertThrows(IllegalStateException.class, () -> table.apply(put("k", 2, 9)));
        assertThrows(IllegalStateException.class, () -> table.apply(put("other", 3, 1)));
        assertEquals(1, table.find("k").sequence());
        assertEquals(32 + 1 + 4, table.logicalBytes());
    }
}
