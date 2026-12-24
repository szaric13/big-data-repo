package dlsm.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Šav za trajnost sa beleženjem redosti, ubacivanjem grešaka, pauziranjem i "snimkom pada": kopija direktorijuma
 * podataka napravljena TAČNO pre izvršavanja zadatog poziva predstavlja stanje diska ako proces stane na tom mestu.
 *
 * <p>Oznake poziva: {@code forceFile:sst-tmp}, {@code move:sst}, {@code forceDir:sst}, {@code forceFile:manifest-tmp},
 * {@code move:manifest}, {@code forceDir:lsm}, {@code forceDir:wal}. Imenovane tačke (failpoint-i) NISU deo ovog šava: njih nosi
 * {@link FailpointRegistry} (odeljak 26).
 */
final class FaultIo implements DurableIo {

    final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    /** Poziv čija oznaka zadovolji uslov baca IOException PRE izvršavanja (stvarni efekat izostaje). */
    volatile Predicate<String> failOn = label -> false;
    /** Poziva se pre svakog poziva: (redni broj od 1, oznaka). */
    volatile BiConsumer<Integer, String> beforeCall = (n, label) -> { };
    /** Ako nije null, poziv sa ovom oznakom čeka na {@link #release} i javlja {@link #reached}. */
    volatile String pauseOn;
    final CountDownLatch reached = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);

    private void step(String label) throws IOException {
        int n;
        synchronized (calls) {
            calls.add(label);
            n = calls.size();
        }
        beforeCall.accept(n, label);
        if (label.equals(pauseOn)) {
            reached.countDown();
            try {
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new IOException("test pause timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
        if (failOn.test(label)) {
            throw new IOException("injected failure at " + label);
        }
    }

    private static String kindOf(Path file) {
        String n = file.getFileName().toString();
        if (n.startsWith("sst-") && n.endsWith(".tmp")) {
            return "sst-tmp";
        }
        if (n.startsWith("MANIFEST-")) {
            return "manifest-tmp";
        }
        return n;
    }

    @Override
    public void forceFile(Path file) throws IOException {
        step("forceFile:" + kindOf(file));
        DurableIo.SYSTEM.forceFile(file);
    }

    @Override
    public void moveAtomic(Path source, Path target, boolean replaceExisting) throws IOException {
        String t = target.getFileName().toString();
        step("move:" + (t.equals("MANIFEST.json") ? "manifest" : "sst"));
        DurableIo.SYSTEM.moveAtomic(source, target, replaceExisting);
    }

    @Override
    public void forceDirectory(Path dir) throws IOException {
        step("forceDir:" + dir.getFileName());
        DurableIo.SYSTEM.forceDirectory(dir);
    }

    /** Rekurzivna kopija stabla (snimak diska); {@code LOCK} se kopira kao običan fajl. */
    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
