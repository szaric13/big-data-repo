package dlsm.engine;

import java.nio.charset.StandardCharsets;

/**
 * Pomoćnik za testove manifesta verzije 2 (FORMAT.md): pečati ručno pravljen JSON ispravnom kontrolnom sumom, da bi
 * test proveravao pravilo koje želi (a ne zastarelu sumu), i pravi tekst verzije 1 (bez sume).
 */
final class ManifestSeal {

    private ManifestSeal() {
    }

    /** Ručno napisan objekat {@code {...}} (bez polja {@code checksum}) postaje fajl verzije 2 sa ispravnim repom. */
    static String seal(String objectJson) {
        String t = objectJson.stripTrailing();
        if (!t.endsWith("}") || t.length() < 3) {
            return objectJson;      // nije objekat: ostaje kakav jeste (test očekuje odbijanje)
        }
        return withTrailer(t.substring(0, t.length() - 1).stripTrailing() + ",\n");
    }

    /** Postojeći fajl verzije 2 posle ručne izmene tela: ukloni stari rep i izračunaj novi. */
    static String reseal(String v2Text) {
        return withTrailer(v2Text.substring(0, v2Text.length() - Manifest.TRAILER_LENGTH));
    }

    /** Isti sadržaj kao fajl verzije 1: {@code formatVersion 1}, bez polja {@code checksum}. */
    static String v1(String v2Text) {
        String body = v2Text.substring(0, v2Text.length() - Manifest.TRAILER_LENGTH);
        return body.substring(0, body.length() - 2).replace("\"formatVersion\": 2", "\"formatVersion\": 1") + "\n}\n";
    }

    private static String withTrailer(String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return body + Manifest.CHECKSUM_PREFIX + Manifest.crcHex(bytes, bytes.length) + Manifest.CHECKSUM_SUFFIX;
    }
}
