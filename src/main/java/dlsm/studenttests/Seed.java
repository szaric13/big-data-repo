package dlsm.studenttests;

/** Neoznačeni 64-bitni seed (0 .. 2^64-1). Izveštaj ga nosi kao STRING decimalnog zapisa. */
public final class Seed {

    private Seed() {
    }

    /** @throws IllegalArgumentException negativan, prazan, nenumerički ili veći od 2^64-1 */
    public static long parse(String text) {
        if (text == null || !text.matches("[0-9]{1,20}")) {
            throw new IllegalArgumentException("seed must be an unsigned 64-bit decimal integer (0..18446744073709551615)");
        }
        try {
            return Long.parseUnsignedLong(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("seed is larger than 2^64-1: " + text);
        }
    }

    public static String toText(long seed) {
        return Long.toUnsignedString(seed);
    }

    /** Stabilan 64-bitni FNV-1a heš (za izvođenje zasebnog toka slučajnosti po ID-ju scenarija). */
    public static long fnv1a(String text) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < text.length(); i++) {
            h ^= text.charAt(i);
            h *= 0x100000001b3L;
        }
        return h;
    }
}
