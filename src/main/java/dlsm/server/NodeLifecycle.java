package dlsm.server;

/**
 * Životni ciklus omotača čvora: podskup zajedničkog skupa iz Project_Info odeljka 20.1 koji standalone čvor koristi
 * ({@code JOINING} i {@code DEGRADED} ne postoje u CP1).
 *
 * <pre>
 *   STARTING -> RECOVERING -> READY | FAILED -> STOPPING
 * </pre>
 *
 * {@code STOPPING} se dostiže iz svakog stanja. {@code READY} omotača je potreban ali ne i dovoljan uslov spremnosti:
 * engine koji je posle toga postao {@code FAILED} (npr. neizvestan WAL završetak) se prijavljuje kao {@code FAILED}.
 */
public enum NodeLifecycle {
    STARTING, RECOVERING, READY, FAILED, STOPPING
}
