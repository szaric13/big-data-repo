package dlsm.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimalni strogi čitač za dva mala metapodatka (node.json, MANIFEST.json): jedan objekat sa ključevima
 * i vrednostima tipa string, ceo broj ili PRAZAN niz. Sve drugo je greška. Nema spoljne zavisnosti.
 */
final class FlatJson {

    private final String s;
    private int i;

    private FlatJson(String s) {
        this.s = s;
    }

    /** Vrednosti su {@link String}, {@link Long} ili prazna {@link List}. */
    static Map<String, Object> parse(String text) {
        FlatJson p = new FlatJson(text);
        Map<String, Object> m = p.object();
        p.skipWs();
        if (p.i != p.s.length()) {
            throw p.error("trailing content");
        }
        return m;
    }

    private Map<String, Object> object() {
        Map<String, Object> m = new LinkedHashMap<>();
        skipWs();
        expect('{');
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
            if (m.put(key, value()) != null) {
                throw error("duplicate key " + key);
            }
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

    private Object value() {
        char c = peek();
        if (c == '"') {
            return string();
        }
        if (c == '[') {
            i++;
            skipWs();
            expect(']');
            return new ArrayList<Object>(); // samo prazan niz
        }
        if (c == '-' || (c >= '0' && c <= '9')) {
            int start = i;
            i++;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                i++;
            }
            try {
                return Long.parseLong(s.substring(start, i));
            } catch (NumberFormatException e) {
                throw error("bad integer");
            }
        }
        throw error("unsupported value");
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
                if (e != '"' && e != '\\') {
                    throw error("unsupported escape");
                }
                sb.append(e);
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
