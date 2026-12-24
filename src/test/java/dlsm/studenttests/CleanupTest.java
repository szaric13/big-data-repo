package dlsm.studenttests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Čišćenje je idempotentno i dira SAMO resurse sa identifikatorom ovog pokretanja (Project_Info §25.2, §25.5). */
class CleanupTest {

    @TempDir
    Path root;

    private ScenarioContext context(String runId) {
        return new ScenarioContext("CP1-API-001", 1, ExecutionMode.CHILD_PROCESS, root, runId, System.getProperty("java.class.path"),
                null, new Trace());
    }

    @Test
    void removesOnlyItsOwnDirectoriesAndIsIdempotent() throws Exception {
        Path foreignPlain = Files.createDirectory(root.resolve("student-data"));
        Files.writeString(foreignPlain.resolve("precious.txt"), "keep");
        Path foreignOtherRun = Files.createDirectory(root.resolve("dlsm-st-deadbeef-CP1-API-001-data-1"));
        Files.writeString(foreignOtherRun.resolve("other-run.txt"), "keep");

        ScenarioContext c = context("0badc0de");
        Path mine = c.isolatedDir("data");
        Files.createDirectories(mine.resolve("lsm/wal"));
        Files.writeString(mine.resolve("lsm/wal/x"), "x");
        assertTrue(mine.getFileName().toString().startsWith("dlsm-st-0badc0de-"));

        c.cleanup();
        assertFalse(Files.exists(mine));
        c.cleanup();   // drugi put: bez izuzetka, bez dejstva
        assertTrue(c.cleaned());
        assertTrue(Files.exists(foreignPlain.resolve("precious.txt")));
        assertTrue(Files.exists(foreignOtherRun.resolve("other-run.txt")), "a directory of ANOTHER run must survive");
    }

    @Test
    void doesNotFollowSymlinksOutOfItsDirectory() throws Exception {
        Path outside = Files.createDirectory(root.resolve("outside"));
        Files.writeString(outside.resolve("keep.txt"), "keep");
        ScenarioContext c = context("11223344");
        Path mine = c.isolatedDir("data");
        try {
            Files.createSymbolicLink(mine.resolve("link"), outside);
        } catch (UnsupportedOperationException | java.io.IOException e) {
            return;   // platforma bez simboličkih veza
        }
        c.cleanup();
        assertFalse(Files.exists(mine));
        assertTrue(Files.exists(outside.resolve("keep.txt")), "the symlink target must not be deleted");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void killsTheChildProcessAndDeletesItsDataEvenAfterAFailure() throws Exception {
        ScenarioContext c = context("55667788");
        ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, null);
        c.awaitReady(n);
        assertTrue(n.child().alive());
        Path data = n.dataDir();
        assertTrue(Files.isDirectory(data));
        c.cleanup();
        assertFalse(n.child().alive(), "the child process must be gone");
        assertFalse(Files.exists(data));
        c.cleanup();
    }
}
