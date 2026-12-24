package dlsm.engine;

import java.util.Iterator;

/**
 * Jedan izvor verzija za put čitanja (odeljak 11). Implementiraju ga {@link MemTable} i {@link SSTable}; novi izvor
 * se samo doda u listu izvora ({@link Engine#readSources()}) bez izmena u {@link Engine#get} i {@link Engine#scan}.
 */
interface ReadSource {

    /** Najnovija verzija ključa u ovom izvoru (PUT ili tombstone), ili {@code null} ako je nema. */
    InternalRecord find(String key);

    /** Po jedna (najnovija) verzija svakog ključa iz [startInclusive, endExclusive), rastuće po ključu. */
    Iterator<InternalRecord> range(String startInclusive, String endExclusive);
}
