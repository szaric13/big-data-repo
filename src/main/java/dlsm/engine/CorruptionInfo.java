package dlsm.engine;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Strukturirani podaci o oštećenju: kategorija, fajl i pomeraj u fajlu ({@code -1}: nepoznat). Nikad ne sadrži
 * vrednosti ključeva ni vrednosti korisnika.
 */
public interface CorruptionInfo {
    CorruptionCategory category();

    /** Ime fajla (bez direktorijuma) ili {@code null}. */
    String file();

    /** Pomeraj u fajlu ili {@code -1}. */
    long offset();

    /** Najdublji uzrok u lancu koji nosi strukturirane podatke o oštećenju, ili {@code null}. */
    static CorruptionInfo find(Throwable t) {
        CorruptionInfo found = null;
        for (Throwable x = t; x != null; x = x.getCause()) {
            if (x instanceof CorruptionInfo c) {
                found = c;
            }
        }
        return found;
    }

    /** Pomoćno: iz prefiksa poruke {@code "ime"} ili {@code "ime@pomeraj"} (zatim ": ") izvlači fajl i pomeraj. */
    final class Where {
        private static final Pattern PREFIX = Pattern.compile("^([^@:\\s]+(?:\\.[A-Za-z0-9_-]+)?)(?:@(\\d+))?: ");

        final String file;
        final long offset;

        private Where(String file, long offset) {
            this.file = file;
            this.offset = offset;
        }

        static Where parse(String message, long defaultOffset) {
            Matcher m = PREFIX.matcher(message == null ? "" : message);
            if (!m.find()) {
                return new Where(null, defaultOffset);
            }
            return new Where(m.group(1), m.group(2) == null ? defaultOffset : Long.parseLong(m.group(2)));
        }
    }
}
