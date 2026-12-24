package dlsm.engine;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bootstrap failpoint pravila iz okruženja (CP1 §26, tačka 9): promenljiva
 * {@value #ENV_VAR} nosi standardni Base64 od UTF-8 JSON niza pravila. Pravila se naoružavaju pre algoritma
 * oporavka, nikad se ne upisuju na volumen. Svaka greška (Base64, UTF-8, JSON, pravilo, akcija, upotreba van testnog
 * režima) je {@link TestConfigurationException} i prekida podizanje pre izmene bilo kog fajla baze.
 */
final class FailpointBootstrap {

    static final String ENV_VAR = "DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64";

    private static final Set<String> FIELDS = Set.of(
            "token", "name", "action", "afterHits", "maxTriggers", "filters", "errorCode", "pauseTimeoutMs",
            "parameters");

    private FailpointBootstrap() {
    }

    /** Naoružava pravila iz {@code value} ({@code null} = promenljiva nije postavljena) u {@code registry}. */
    static void apply(FailpointRegistry registry, String value) {
        if (value == null) {
            return;
        }
        if (!registry.isEnabled()) {
            throw new TestConfigurationException(ENV_VAR + " is set but failpoints are only available in test mode");
        }
        Map<String, FailpointRegistry.Rule> rules = parse(value);
        FailpointRegistry probe = FailpointRegistry.enabled();      // sva pravila se proveravaju pre prvog naoružavanja
        int index = 0;
        for (Map.Entry<String, FailpointRegistry.Rule> r : rules.entrySet()) {
            try {
                probe.arm(r.getKey(), r.getValue());
            } catch (FailpointConfigException e) {
                throw new TestConfigurationException(ENV_VAR + " rule #" + index + ": " + e.getMessage(), e);
            }
            index++;
        }
        rules.forEach(registry::arm);
    }

    static Map<String, FailpointRegistry.Rule> parse(String value) {
        if (value.isEmpty()) {
            throw new TestConfigurationException(ENV_VAR + " is set but empty");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            throw new TestConfigurationException(ENV_VAR + " is not valid standard Base64: " + e.getMessage(), e);
        }
        String json;
        try {
            json = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new TestConfigurationException(ENV_VAR + " does not decode to valid UTF-8", e);
        }
        Object parsed;
        try {
            parsed = Json.parse(json);
        } catch (IllegalArgumentException e) {
            throw new TestConfigurationException(ENV_VAR + " is not valid JSON: " + e.getMessage(), e);
        }
        if (!(parsed instanceof List<?> list)) {
            throw new TestConfigurationException(ENV_VAR + " must be a JSON array of rules");
        }
        Map<String, FailpointRegistry.Rule> rules = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            String where = ENV_VAR + " rule #" + i + ": ";
            if (!(list.get(i) instanceof Map<?, ?> obj)) {
                throw new TestConfigurationException(where + "must be a JSON object");
            }
            for (Object k : obj.keySet()) {
                if (!FIELDS.contains(k)) {
                    throw new TestConfigurationException(where + "unknown field '" + k + "'");
                }
            }
            String token = string(obj, "token", where, true);
            if (token.isEmpty()) {
                throw new TestConfigurationException(where + "'token' must not be empty");
            }
            if (!seen.add(token)) {
                throw new TestConfigurationException(where + "duplicate token '" + token + "'");
            }
            String name = string(obj, "name", where, true);
            String actionText = string(obj, "action", where, true);
            FailpointAction action;
            try {
                action = FailpointAction.valueOf(actionText);
            } catch (IllegalArgumentException e) {
                throw new TestConfigurationException(where + "unknown action '" + actionText + "'; expected one of "
                        + List.of(FailpointAction.values()));
            }
            FailpointRegistry.Rule rule = FailpointRegistry.Rule.of(name, action);
            if (obj.containsKey("afterHits")) {
                rule = rule.afterHits(integer(obj, "afterHits", where));
            }
            if (obj.containsKey("maxTriggers")) {
                long n = integer(obj, "maxTriggers", where);
                if (n < 1 || n > Integer.MAX_VALUE) {
                    throw new TestConfigurationException(where + "'maxTriggers' out of range");
                }
                rule = rule.maxTriggers((int) n);
            }
            if (obj.containsKey("pauseTimeoutMs")) {
                rule = rule.pauseTimeoutMs(integer(obj, "pauseTimeoutMs", where));
            }
            if (obj.containsKey("errorCode")) {
                rule = rule.errorCode(string(obj, "errorCode", where, false));
            }
            if (obj.containsKey("filters")) {
                for (Map.Entry<String, Object> f : object(obj, "filters", where).entrySet()) {
                    rule = rule.filter(f.getKey(), f.getValue());
                }
            }
            if (obj.containsKey("parameters")) {
                for (Map.Entry<String, Object> p : object(obj, "parameters", where).entrySet()) {
                    rule = rule.parameter(p.getKey(), p.getValue());
                }
            }
            rules.put(token, rule);
        }
        return rules;
    }

    private static String string(Map<?, ?> obj, String key, String where, boolean required) {
        Object v = obj.get(key);
        if (v == null) {
            if (required) {
                throw new TestConfigurationException(where + "missing mandatory '" + key + "'");
            }
            throw new TestConfigurationException(where + "'" + key + "' must be a string");
        }
        if (!(v instanceof String s)) {
            throw new TestConfigurationException(where + "'" + key + "' must be a string");
        }
        return s;
    }

    private static long integer(Map<?, ?> obj, String key, String where) {
        if (obj.get(key) instanceof Long l) {
            return l;
        }
        throw new TestConfigurationException(where + "'" + key + "' must be an integer");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Map<?, ?> obj, String key, String where) {
        if (obj.get(key) instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new TestConfigurationException(where + "'" + key + "' must be a JSON object");
    }
}
