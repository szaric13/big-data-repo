package dlsm.studenttests;

import java.util.List;
import java.util.SplittableRandom;

/** Ulazne vrednosti izvedene iz seed-a (nikad hardkodovane): isti seed daje iste bajtove, drugi seed druge. */
final class SeedData {

    private SeedData() {
    }

    /** Proizvoljni bajtovi dužine {@code [min,max]} (uključuje nul-bajtove i vrednosti >= 0x80). */
    static byte[] bytes(SplittableRandom rnd, int min, int max) {
        byte[] b = new byte[min + rnd.nextInt(max - min + 1)];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) rnd.nextInt(256);
        }
        return b;
    }

    /** Bajtovi različiti od svih zadatih (poređenje celog niza), da zastarela vrednost nikad ne liči na tačnu. */
    static byte[] distinct(SplittableRandom rnd, int min, int max, List<byte[]> avoid) {
        while (true) {
            byte[] candidate = bytes(rnd, min, max);
            boolean clash = false;
            for (byte[] other : avoid) {
                if (java.util.Arrays.equals(candidate, other)) {
                    clash = true;
                    break;
                }
            }
            if (!clash) {
                return candidate;
            }
        }
    }

    /** Kao {@link #distinct}, ali počinje netekstualnim bajtovima {@code 00 FF 80} (nije važeći UTF-8 niz). */
    static byte[] binaryDistinct(SplittableRandom rnd, int min, int max, List<byte[]> avoid) {
        if (min < 3) {
            throw new IllegalArgumentException("binary values need at least 3 bytes");
        }
        while (true) {
            byte[] candidate = bytes(rnd, min, max);
            candidate[0] = 0x00;
            candidate[1] = (byte) 0xFF;
            candidate[2] = (byte) 0x80;
            boolean clash = false;
            for (byte[] other : avoid) {
                if (java.util.Arrays.equals(candidate, other)) {
                    clash = true;
                    break;
                }
            }
            if (!clash) {
                return candidate;
            }
        }
    }
}
