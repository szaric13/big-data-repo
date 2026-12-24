package dlsm.engine;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Iterator;
import java.util.TreeMap;

/**
 * Uređena mapa ključ -> zapis sa najvećim rednim brojem (odeljak 10).
 *
 * <p>Nije thread-safe: sve pozive štiti {@code engineLock} iz {@link Engine}. Posle {@link #freeze()}
 * (rotacija, odeljak 10.1) tabela je nepromenljiva i svaki {@link #apply} baca izuzetak.
 */
final class MemTable implements ReadSource {

    /** Fiksni deo logičkog obračuna po zapisu (odeljak 10); nije tvrdnja o veličini JVM objekta. */
    static final int ENTRY_OVERHEAD_BYTES = 32;

    private final TreeMap<String, InternalRecord> entries = new TreeMap<>();
    private long logicalBytes;
    private long maxSequence;
    private long minSequence;
    private boolean frozen;

    /**
     * Primenjuje zapis samo ako njegov redni broj pobeđuje postojeći zapis istog ključa (I3);
     * nikada po vremenu poziva. Logički zbir se menja samo kada zapis zaista pobedi.
     *
     * @return {@code true} ako je zapis primenjen, {@code false} ako je odbačen
     */
    boolean apply(InternalRecord incoming) {
        if (frozen) {
            throw new IllegalStateException("MemTable is frozen: an immutable generation is never modified");
        }
        InternalRecord existing = entries.get(incoming.key());
        if (existing != null && incoming.sequence() <= existing.sequence()) {
            return false;
        }
        entries.put(incoming.key(), incoming);
        logicalBytes += entryBytes(incoming) - (existing == null ? 0 : entryBytes(existing));
        if (incoming.sequence() > maxSequence) {
            maxSequence = incoming.sequence();
        }
        if (minSequence == 0 || incoming.sequence() < minSequence) {
            minSequence = incoming.sequence();
        }
        return true;
    }

    @Override
    public InternalRecord find(String key) {
        return entries.get(key);
    }

    @Override
    public Iterator<InternalRecord> range(String startInclusive, String endExclusive) {
        if (startInclusive.compareTo(endExclusive) >= 0) {
            return Collections.emptyIterator();
        }
        return entries.subMap(startInclusive, true, endExclusive, false).values().iterator();
    }

    void freeze() {
        frozen = true;
    }

    boolean isFrozen() {
        return frozen;
    }

    /** Broj ključeva (zapisa, uključujući tombstone). */
    int size() {
        return entries.size();
    }

    /** Svi zapisi po rastućem ključu: ulaz za flush (odeljak 17.6). Tabela mora biti zamrznuta. */
    Iterator<InternalRecord> all() {
        return entries.values().iterator();
    }

    boolean isEmpty() {
        return entries.isEmpty();
    }

    /** Logički zbir svih zapisa u ovoj MemTable (odeljak 10). */
    long logicalBytes() {
        return logicalBytes;
    }

    /** Najveći redni broj primenjen u ovoj tabeli, 0 ako je prazna. */
    long maxSequence() {
        return maxSequence;
    }

    /** Najmanji redni broj primenjen u ovoj tabeli (zapis koji je pobedio pri primeni), 0 ako je prazna. */
    long minSequence() {
        return minSequence;
    }

    /** {@code entryBytes = 32 + dužina ključa u bajtovima + dužina sačuvane vrednosti u bajtovima}. */
    static long entryBytes(InternalRecord record) {
        return ENTRY_OVERHEAD_BYTES
                + record.key().getBytes(StandardCharsets.UTF_8).length
                + record.storedValueByteLength();
    }
}
