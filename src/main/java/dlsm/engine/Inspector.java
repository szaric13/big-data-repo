package dlsm.engine;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Offline inspector (CP1 odeljak 25): STROGO SAMO ZA ČITANJE. Ne pokreće engine, ne uzima LOCK, ne pravi fajlove ni
 * direktorijume, ne briše orphan/privremene fajlove i ne odseca WAL. Jedan JSON dokument na stdout; izlazni kodovi su
 * dokumentovani u INSPECT.md.
 *
 * <pre>
 * manifest [--data-dir D]
 * wal [--frames] [--data-dir D]
 * sstable &lt;id-or-path&gt; [--records] [--data-dir D]
 * </pre>
 */
public final class Inspector {

    public static final int EXIT_OK = InspectSupport.EXIT_OK;
    public static final int EXIT_IO_ERROR = InspectSupport.EXIT_IO_ERROR;
    public static final int EXIT_USAGE = InspectSupport.EXIT_USAGE;
    public static final int EXIT_CORRUPT = InspectSupport.EXIT_CORRUPT;
    public static final int EXIT_MISSING = InspectSupport.EXIT_MISSING;
    public static final int EXIT_UNSUPPORTED_VERSION = InspectSupport.EXIT_UNSUPPORTED_VERSION;

    private static final String USAGE = """
            usage:
              inspect manifest [--data-dir <dir>]
              inspect wal [--frames] [--data-dir <dir>]
              inspect sstable <table-id-or-file> [--records] [--data-dir <dir>]
            exit codes: 0 ok (VALID or TORN_TAIL), 1 I/O error, 2 usage, 3 corruption, 4 missing object, 5 unsupported version""";

    private Inspector() {
    }

    /**
     * @param args argumenti komande (bez reči "inspect")
     * @param out  tamo ide tačno jedan JSON dokument (osim pri pogrešnoj upotrebi)
     * @param err  tamo ide uputstvo pri pogrešnoj upotrebi i opis I/O greške
     * @return izlazni kod procesa
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        Parsed p;
        try {
            p = parse(args);
        } catch (UsageException e) {
            err.println("inspect: " + e.getMessage());
            err.println(USAGE);
            return EXIT_USAGE;
        }
        DataLayout layout = new DataLayout(Path.of(p.dataDir));
        InspectSupport.Outcome outcome;
        try {
            outcome = dispatch(p, layout);
        } catch (IOException | RuntimeException e) {
            err.println("inspect: I/O error: " + e);
            outcome = new InspectSupport.Outcome(InspectSupport.obj(
                    "command", p.command,
                    "status", "IO_ERROR",
                    "exitCode", EXIT_IO_ERROR,
                    "error", InspectSupport.obj("type", e.getClass().getSimpleName(), "reason", String.valueOf(e.getMessage()))),
                    EXIT_IO_ERROR);
        }
        out.print(JsonWriter.write(outcome.document()));
        out.flush();
        return outcome.exitCode();
    }

    private static InspectSupport.Outcome dispatch(Parsed p, DataLayout layout) throws IOException {
        boolean needsLayout = !p.command.equals("sstable") || p.target.chars().allMatch(Character::isDigit);
        if (needsLayout && !Files.isDirectory(layout.root())) {
            return InspectSupport.missing(p.command, "data directory", p.dataDir);
        }
        switch (p.command) {
            case "manifest":
                return InspectManifest.run(layout);
            case "wal":
                if (!Files.isDirectory(layout.walDir())) {
                    return InspectSupport.missing("wal", "wal directory", "lsm/wal");
                }
                return InspectWal.run(layout, p.detail);
            default: {
                Path file;
                long expected = -1;
                if (p.target.chars().allMatch(Character::isDigit)) {
                    try {
                        expected = Long.parseLong(p.target);
                    } catch (NumberFormatException e) {
                        return InspectSupport.missing("sstable", "table " + p.target, "lsm/sst");
                    }
                    file = layout.sstFile(expected);
                } else {
                    file = Path.of(p.target);
                }
                if (!Files.isRegularFile(file)) {
                    return InspectSupport.missing("sstable", expected >= 0 ? "table " + expected : "file",
                            expected >= 0 ? "lsm/sst/" + DataLayout.sstFileName(expected) : p.target);
                }
                return InspectSSTable.run(file, expected, p.detail);
            }
        }
    }

    private record Parsed(String command, String target, boolean detail, String dataDir) {
    }

    private static final class UsageException extends Exception {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    private static Parsed parse(String[] args) throws UsageException {
        List<String> positional = new ArrayList<>();
        String dataDir = null;
        boolean detail = false;
        boolean detailSeen = false;
        String detailOption = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--data-dir")) {
                if (dataDir != null) {
                    throw new UsageException("--data-dir given twice");
                }
                if (i + 1 >= args.length) {
                    throw new UsageException("--data-dir needs a directory");
                }
                dataDir = args[++i];
            } else if (a.equals("--frames") || a.equals("--records")) {
                if (detailSeen) {
                    throw new UsageException(a + " given twice or combined with " + detailOption);
                }
                detailSeen = true;
                detail = true;
                detailOption = a;
            } else if (a.startsWith("--")) {
                throw new UsageException("unknown option " + a);
            } else {
                positional.add(a);
            }
        }
        if (positional.isEmpty()) {
            throw new UsageException("missing command");
        }
        String command = positional.get(0);
        switch (command) {
            case "manifest", "wal" -> {
                if (positional.size() != 1) {
                    throw new UsageException("unexpected argument " + positional.get(1));
                }
            }
            case "sstable" -> {
                if (positional.size() != 2) {
                    throw new UsageException("sstable needs exactly one <table-id-or-file>");
                }
            }
            default -> throw new UsageException("unknown command " + command);
        }
        if (detailOption != null && detailOption.equals("--frames") && !command.equals("wal")) {
            throw new UsageException("--frames applies to wal only");
        }
        if (detailOption != null && detailOption.equals("--records") && !command.equals("sstable")) {
            throw new UsageException("--records applies to sstable only");
        }
        return new Parsed(command, positional.size() > 1 ? positional.get(1) : "", detail, dataDir == null ? "." : dataDir);
    }

    /** Pomoćno za testove i ulaznu tačku: UTF-8 izlaz bez zavisnosti od platforme. */
    public static PrintStream utf8(java.io.OutputStream stream) {
        return new PrintStream(stream, false, StandardCharsets.UTF_8);
    }
}
