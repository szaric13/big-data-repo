package dlsm.engine;

/** Pravila ulaza za mutacije (odeljak 9.1, korak 1) i za ključeve pročitane iz WAL-a. */
final class Validation {

    private Validation() {
    }

    /** Ključ: 1..128 ASCII znakova iz [A-Za-z0-9._~-]. */
    static void validateKey(String key) {
        if (key == null) {
            throw new IllegalArgumentException("key must not be null");
        }
        int length = key.length();
        if (length < 1 || length > Engine.MAX_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "key length must be 1.." + Engine.MAX_KEY_LENGTH + " but was " + length);
        }
        for (int i = 0; i < length; i++) {
            if (!isAllowedKeyChar(key.charAt(i))) {
                throw new IllegalArgumentException("key has a disallowed character at index " + i);
            }
        }
    }

    /** Vrednost: najviše 256 KiB; prazna vrednost je ispravna. */
    static void validateValue(byte[] value) {
        if (value == null) {
            throw new IllegalArgumentException("value must not be null");
        }
        if (value.length > Engine.MAX_VALUE_BYTES) {
            throw new IllegalArgumentException(
                    "value must be at most " + Engine.MAX_VALUE_BYTES + " bytes but was " + value.length);
        }
    }

    static boolean isAllowedKeyChar(int c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '.' || c == '_' || c == '~' || c == '-';
    }

    /** Isto pravilo nad sirovim bajtovima ključa (dekoder WAL-a). Dužina mora biti 1..128. */
    static boolean isValidKeyBytes(byte[] bytes, int offset, int length) {
        if (length < 1 || length > Engine.MAX_KEY_LENGTH) {
            return false;
        }
        for (int i = offset; i < offset + length; i++) {
            if (!isAllowedKeyChar(bytes[i])) { // negativan bajt (ne-ASCII) nikad nije dozvoljen znak
                return false;
            }
        }
        return true;
    }
}
