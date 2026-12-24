package dlsm.tools;

import dlsm.engine.Inspector;
import java.io.PrintStream;

/**
 * Ulazna tačka offline inspector-a (CP1 odeljak 25), koju će {@code ./dbctl inspect ...} pozivati.
 * Sve komande su samo za čitanje; vidi INSPECT.md.
 */
public final class Inspect {

    private Inspect() {
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        return Inspector.run(args, out, err);
    }

    public static void main(String[] args) {
        int code = run(args, Inspector.utf8(System.out), Inspector.utf8(System.err));
        System.exit(code);
    }
}
