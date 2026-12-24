package dlsm.engine;

import java.util.Objects;

/**
 * Jedna sačuvana verzija ključa (odeljak 6).
 *
 * <p>{@code value} je {@code null} isključivo za {@link Kind#DELETE}; prazan {@code byte[0]}
 * je ispravna vrednost za {@link Kind#PUT}. Bajtovi vrednosti se kopiraju pri ulasku i izlasku.
 */
record InternalRecord(String key, long sequence, Kind kind, byte[] value) {

    enum Kind { PUT, DELETE }

    InternalRecord {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(kind, "kind");
        if (sequence < 1) {
            throw new IllegalArgumentException("sequence must be in 1..2^63-1: " + sequence);
        }
        if (kind == Kind.PUT) {
            Objects.requireNonNull(value, "PUT requires a value");
            value = value.clone();
        } else if (value != null) {
            throw new IllegalArgumentException("DELETE must not carry a value");
        }
    }

    @Override
    public byte[] value() {
        return value == null ? null : value.clone();
    }

    /** Dužina sačuvane vrednosti u bajtovima: 0 za tombstone i za praznu vrednost (odeljak 10). */
    int storedValueByteLength() {
        return value == null ? 0 : value.length;
    }
}
