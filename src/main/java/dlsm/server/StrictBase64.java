package dlsm.server;

import java.util.Base64;

/**
 * Strogi standardni Base64 sa dopunom (Project_Info 18.1): samo {@code A-Za-z0-9+/}, dužina deljiva sa 4, dopuna
 * {@code =} samo na kraju (najviše dve), bez razmaka i bez URL-safe znakova, i bez nenultih neiskorišćenih bitova
 * (jedino kanonski zapis je važeći). JDK dekoder to ne zahteva (dopuštaju se nedostajuća dopuna i nekanonski bitovi).
 */
final class StrictBase64 {

    private StrictBase64() {
    }

    /** Dekodirana dužina važećeg Base64 teksta; baca {@link IllegalArgumentException} ako tekst nije važeći. */
    static long decodedLength(String s) {
        int n = s.length();
        if (n % 4 != 0) {
            throw new IllegalArgumentException("length is not a multiple of 4");
        }
        if (n == 0) {
            return 0;
        }
        int pad = s.charAt(n - 1) == '=' ? (s.charAt(n - 2) == '=' ? 2 : 1) : 0;
        for (int i = 0; i < n - pad; i++) {
            if (value(s.charAt(i)) < 0) {
                throw new IllegalArgumentException("illegal character at index " + i);
            }
        }
        if (pad == 1 && (value(s.charAt(n - 2)) & 0x03) != 0) {
            throw new IllegalArgumentException("non-canonical trailing bits");
        }
        if (pad == 2 && (value(s.charAt(n - 3)) & 0x0F) != 0) {
            throw new IllegalArgumentException("non-canonical trailing bits");
        }
        return (long) n / 4 * 3 - pad;
    }

    /** Dekodira (posle {@link #decodedLength}); {@code s} mora biti već proveren. */
    static byte[] decodeValidated(String s) {
        return Base64.getDecoder().decode(s);
    }

    static String encode(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static int value(char c) {
        if (c >= 'A' && c <= 'Z') {
            return c - 'A';
        }
        if (c >= 'a' && c <= 'z') {
            return c - 'a' + 26;
        }
        if (c >= '0' && c <= '9') {
            return c - '0' + 52;
        }
        return c == '+' ? 62 : c == '/' ? 63 : -1;
    }
}
