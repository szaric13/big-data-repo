package dlsm.engine;

/** {@code arm} van testnog režima (odeljak 26.4): failpoint-i su onemogućeni i odbijaju svako pravilo. */
public final class FailpointsDisabledException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public FailpointsDisabledException() {
        super("failpoints are disabled: the engine is not in test mode");
    }
}
