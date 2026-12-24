package dlsm.engine;

/** Neispravno failpoint pravilo ili token (nepoznato ime, nepodržana akcija, loš parametar ili filter). */
public class FailpointConfigException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    public FailpointConfigException(String message) {
        super(message);
    }
}
