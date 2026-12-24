package dlsm.studenttests;

/** Način izvršavanja koji scenario bira (Project_Info 25.2). */
public enum ExecutionMode {
    /** Isti produkcioni jar ({@code dlsm.server.Main}) kao proces dete nad izolovanim direktorijumom. */
    CHILD_PROCESS,
    /** Black-box prema zadatim osnovnim adresama već pokrenutog servisa (npr. Compose {@code standalone}). */
    COMPOSE_URL
}
