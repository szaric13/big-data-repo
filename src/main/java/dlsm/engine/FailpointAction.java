package dlsm.engine;

/** Akcije failpoint pravila (Project_Info, odeljak 21.1). */
public enum FailpointAction {
    /** Blokira samo operaciju na hook-u do {@code release} ili {@code pauseTimeoutMs}. */
    PAUSE,
    /** Odmah zaustavlja proces bez shutdown hook-ova ({@link Runtime#halt}), preko zamenjivog crasher-a. */
    CRASH,
    /** Imenovani poziv skladišta vraća {@link InjectedIoException}; ista grana greške kao stvaran {@code IOException}. */
    IO_ERROR,
    /** Operacija koja nije I/O vraća {@link FailpointException}. */
    RETURN_ERROR
}
