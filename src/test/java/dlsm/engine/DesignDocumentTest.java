package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Odeljak 13: {@code DESIGN.md} mora da dokumentuje brave i redosled njihovog preuzimanja (proverljivo, ne samo obećano). */
class DesignDocumentTest {

    private static String design() throws Exception {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 4 && dir != null; i++, dir = dir.getParent()) {
            Path candidate = dir.resolve("DESIGN.md");
            if (Files.isRegularFile(candidate)) {
                return Files.readString(candidate, StandardCharsets.UTF_8).replaceAll("\\s+", " ");
            }
        }
        throw new AssertionError("DESIGN.md not found next to the project");
    }

    @Test
    void designDocumentNamesEveryLockItsProtectedStateAndTheAcquisitionOrder() throws Exception {
        String d = design();
        for (String lock : new String[] {"`LOCK`", "`engineLock`", "`maintenanceLock`", "writersMayProceed"}) {
            assertTrue(d.contains(lock), "DESIGN.md must describe " + lock);
        }
        assertTrue(d.contains("`LOCK` (jednom, pri otvaranju) → `maintenanceLock` → `engineLock`"),
                "the lock acquisition order must be stated explicitly");
        assertTrue(d.contains("NIKAD ne uzima `maintenanceLock`"), "client mutations never take the maintenance lock");
        assertTrue(d.contains("ReentrantReadWriteLock"), "fair read-write lock is documented");
    }

    @Test
    void designDocumentExplainsCompactionLocksReaderLifetimeAndTheBloomSizingDecision() throws Exception {
        String d = design();
        assertTrue(d.contains("`maintenanceLock` → `engineLock`"), "compaction keeps the same lock order");
        assertTrue(d.contains("Životni vek čitalaca"), "reader lifetime policy");
        assertTrue(d.contains("READ lock tokom CELOG čitanja"), "readers hold the read lock for the whole read");
        assertTrue(d.contains("bez `engineLock`-a"), "the output is built without engineLock");
        assertTrue(d.contains("countUniqueKeys") && d.contains("PRVI prolaz"), "two-pass Bloom sizing decision");
        for (String point : new String[] {"compaction.after-selection.before-output",
                "compaction.after-output-finalize.before-manifest",
                "compaction.after-manifest-publish.before-input-delete"}) {
            assertTrue(d.contains(point), point);
        }
    }
}
