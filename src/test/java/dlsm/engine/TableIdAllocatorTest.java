package dlsm.engine;

import static dlsm.engine.SSTableTestSupport.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Alokator ID-jeva tabela (odeljak 18.3). */
class TableIdAllocatorTest {

    @TempDir
    Path dir;

    @Test
    void aBrandNewDatabaseAllocatesTableOneFirst() {
        TableIdAllocator a = new TableIdAllocator(1, 0);
        assertEquals(1, a.allocate());
        assertEquals(2, a.allocate());
    }

    @Test
    void allocateReturnsTheCurrentValueThenIncrementsAndNextTableIdIsAboveEveryReservedId() {
        TableIdAllocator a = new TableIdAllocator(5, 0);
        assertEquals(5, a.allocate());
        assertEquals(6, a.nextTableId());
        assertEquals(6, a.allocate());
        assertEquals(7, a.allocate());
        assertEquals(8, a.nextTableId());
    }

    @Test
    void anOrphanTableOnDiskMovesTheNextAllocationAboveIt() {
        assertEquals(13, new TableIdAllocator(1, 12).allocate(), "orphan 12 with nextTableId 1 -> 13");
    }

    @Test
    void theManifestValueWinsWhenItIsLarger() {
        assertEquals(20, new TableIdAllocator(20, 5).allocate());
        assertEquals(20, new TableIdAllocator(20, 19).allocate());
        assertEquals(21, new TableIdAllocator(20, 20).allocate());
    }

    @Test
    void scanFindsTheGreatestSyntacticallyValidIdInSstAndTmpAndIgnoresOtherNames() throws Exception {
        DataLayout layout = layout(dir);
        assertEquals(0, TableIdAllocator.scanGreatestId(layout), "no names, no ids");
        Files.writeString(layout.sstDir().resolve("sst-00000000000000000004.sst"), "x");
        Files.writeString(layout.sstDir().resolve("sst-12.sst"), "x");                       // nije 20 cifara
        Files.writeString(layout.sstDir().resolve("sst-00000000000000000099.sst.bak"), "x");  // pogrešan sufiks
        Files.writeString(layout.sstDir().resolve("notes.txt"), "x");
        Files.writeString(layout.sstDir().resolve("sst-99999999999999999999.sst"), "x");      // van opsega long
        assertEquals(4, TableIdAllocator.scanGreatestId(layout));
        Files.writeString(layout.tmpDir().resolve("sst-00000000000000000009.abc.tmp"), "x");
        assertEquals(9, TableIdAllocator.scanGreatestId(layout), "temporary SSTable names count as well");
        Files.writeString(layout.tmpDir().resolve("MANIFEST-3.tmp"), "x");
        Files.writeString(layout.tmpDir().resolve("wal-00000000000000000500.abc.tmp"), "x");
        assertEquals(9, TableIdAllocator.scanGreatestId(layout), "manifest and WAL temporaries are not table ids");
    }

    @Test
    void concurrentAllocationsNeverHandOutTheSameIdTwice() throws Exception {
        TableIdAllocator a = new TableIdAllocator(1, 0);
        int threads = 8;
        int each = 2000;
        Set<Long> seen = ConcurrentHashMap.newKeySet();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread th = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int i = 0; i < each; i++) {
                    assertTrue(seen.add(a.allocate()), "duplicate id");
                }
            });
            workers.add(th);
            th.start();
        }
        start.countDown();
        for (Thread th : workers) {
            th.join();
        }
        assertEquals(threads * each, seen.size());
        assertEquals((long) new TreeSet<>(seen).last(), (long) threads * each, "ids are consecutive from 1");
    }

    @Test
    void exhaustionIsAnExplicitFailureAndAnIdIsNeverReused() {
        TableIdAllocator a = new TableIdAllocator(Long.MAX_VALUE - 1, 0);
        assertEquals(Long.MAX_VALUE - 1, a.allocate());
        assertEquals(Long.MAX_VALUE, a.allocate());
        assertThrows(IllegalStateException.class, a::allocate);
        assertThrows(IllegalStateException.class, a::nextTableId, "nextTableId cannot exceed every reserved id any more");
        TableIdAllocator onDisk = new TableIdAllocator(1, Long.MAX_VALUE);
        assertThrows(IllegalStateException.class, onDisk::allocate);
    }

    @Test
    void invalidInputsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new TableIdAllocator(0, 0));
        assertThrows(IllegalArgumentException.class, () -> new TableIdAllocator(1, -1));
    }
}
