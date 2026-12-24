package dlsm.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mali strogi JSON parser za metapodatke (MANIFEST.json). Vrednosti: {@code Map<String,Object>}, {@code List<Object>},
 * {@code String}, {@code Long} (samo celi brojevi bez vodećih nula), {@code Boolean}, {@code null}.
 * Duplirani ključevi, prateći sadržaj, nepoznati escape-ovi i preduboko ugnježdavanje su greške.
 */
public final class Json {

    private static final int MAX_DEPTH = 8;
    /** Najveće ugnježdavanje u popustljivom režimu (telo HTTP zahteva); dublje je greška, ne preplavljivanje steka. */
    private static final int LENIENT_MAX_DEPTH = 256;

    private final String s;
    private final boolean lenient;
    private int i;

    private Json(String s, boolean lenient) {
        this.s = s;
        this.lenient = lenient;
    }

    /** @throws IllegalArgumentException nevažeći JSON */
    public static Object parse(String text) {
        return parse(text, false);
    }

    /**
     * Popustljiv režim za TELA HTTP ZAHTEVA (nepoznata polja se ignorišu za bilo koju JSON vrednost): važeći JSON po
     * RFC 8259 sa proizvoljnim brojevima (celi koji staju u {@code long} su {@code Long}, ostali {@code Double}),
     * ugnježdavanjem do {@value #LENIENT_MAX_DEPTH} nivoa i ponovljenim ključevima ispod vrha. Ponovljen KLJUČ NA
     * VRHU je i dalje greška (ne zna se koji je "value"). Manifest, bootstrap i ostali metapodaci koriste strogi
     * {@link #parse(String)}.
     *
     * @throws IllegalArgumentException nevažeći JSON
     */
    public static Object parseLenient(String text) {
        return parse(text, true);
    }

    private static Object parse(String text, boolean lenient) {
        Json p = new Json(text, lenient);
        p.skipWs();
        Object value = p.value(0);
        p.skipWs();
        if (p.i != p.s.length()) {
            throw p.error("trailing content");
        }
        return value;
    }

    public static String quote(String text) {
        StringBuilder sb = new StringBuilder("\"");
        for (int k = 0; k < text.length(); k++) {
            char c = text.charAt(k);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private Object value(int depth) {
        if (depth > (lenient ? LENIENT_MAX_DEPTH : MAX_DEPTH)) {
            throw error("nesting too deep");
        }
        char c = peek();
        if (c == '{') {
            return object(depth);
        }
        if (c == '[') {
            return array(depth);
        }
        if (c == '"') {
            return string();
        }
        if (c == '-' || (c >= '0' && c <= '9')) {
            return number();
        }
        if (s.startsWith("true", i)) {
            i += 4;
            return Boolean.TRUE;
        }
        if (s.startsWith("false", i)) {
            i += 5;
            return Boolean.FALSE;
        }
        if (s.startsWith("null", i)) {
            i += 4;
            return null;
        }
        throw error("unexpected character '" + c + "'");
    }

    private Map<String, Object> object(int depth) {
        Map<String, Object> m = new LinkedHashMap<>();
        i++; // {
        skipWs();
        if (peek() == '}') {
            i++;
            return m;
        }
        while (true) {
            skipWs();
            String key = string();
            skipWs();
            expect(':');
            skipWs();
            Object v = value(depth + 1);
            if (m.containsKey(key) && (!lenient || (depth == 0 && key.equals("value")))) {
                throw error("duplicate key " + key);
            }
            m.put(key, v);
            skipWs();
            char c = next();
            if (c == '}') {
                return m;
            }
            if (c != ',') {
                throw error("expected ',' or '}'");
            }
        }
    }

    private List<Object> array(int depth) {
        List<Object> list = new ArrayList<>();
        i++; // [
        skipWs();
        if (peek() == ']') {
            i++;
            return list;
        }
        while (true) {
            skipWs();
            list.add(value(depth + 1));
            skipWs();
            char c = next();
            if (c == ']') {
                return list;
            }
            if (c != ',') {
                throw error("expected ',' or ']'");
            }
        }
    }

    private Object number() {
        if (lenient) {
            return lenientNumber();
        }
        int start = i;
        if (s.charAt(i) == '-') {
            i++;
        }
        int digits = i;
        while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            i++;
        }
        if (i == digits) {
            throw error("bad number");
        }
        if (s.charAt(digits) == '0' && i - digits > 1) {
            throw error("leading zero in number");
        }
        if (i < s.length() && (s.charAt(i) == '.' || s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            throw error("only integer numbers are supported");
        }
        try {
            return Long.parseLong(s.substring(start, i));
        } catch (NumberFormatException e) {
            throw error("integer out of range");
        }
    }

    /** RFC 8259: {@code -?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?}. */
    private Object lenientNumber() {
        int start = i;
        if (s.charAt(i) == '-') {
            i++;
        }
        int digits = i;
        while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            i++;
        }
        if (i == digits) {
            throw error("bad number");
        }
        if (s.charAt(digits) == '0' && i - digits > 1) {
            throw error("leading zero in number");
        }
        boolean integral = true;
        if (i < s.length() && s.charAt(i) == '.') {
            integral = false;
            i++;
            int frac = i;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                i++;
            }
            if (i == frac) {
                throw error("bad number");
            }
        }
        if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            integral = false;
            i++;
            if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                i++;
            }
            int exp = i;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                i++;
            }
            if (i == exp) {
                throw error("bad number");
            }
        }
        String text = s.substring(start, i);
        if (integral) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                // veći od long: vrednost se ne koristi, ali je važeći JSON
            }
        }
        return Double.parseDouble(text);
    }

    private String string() {
        expect('"');
        StringBuilder sb = new StringBuilder();
        while (true) {
            char c = next();
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\') {
                char e = next();
                switch (e) {
                    case '"', '\\', '/' -> sb.append(e);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) {
                            throw error("truncated \\u escape");
                        }
                        try {
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        } catch (NumberFormatException ex) {
                            throw error("bad \\u escape");
                        }
                        i += 4;
                    }
                    default -> throw error("unsupported escape \\" + e);
                }
            } else if (c < 0x20) {
                throw error("control character in string");
            } else {
                sb.append(c);
            }
        }
    }

    private void skipWs() {
        while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) {
            i++;
        }
    }

    private char peek() {
        if (i >= s.length()) {
            throw error("unexpected end");
        }
        return s.charAt(i);
    }

    private char next() {
        char c = peek();
        i++;
        return c;
    }

    private void expect(char c) {
        if (next() != c) {
            throw error("expected '" + c + "'");
        }
    }

    private IllegalArgumentException error(String what) {
        return new IllegalArgumentException("invalid JSON at " + i + ": " + what);
    }
}
