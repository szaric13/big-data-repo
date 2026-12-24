package dlsm.engine;

/**
 * Kategorija oštećenja trajnih podataka (WAL, SSTable, manifest). Stabilna imena: koriste se u logovima, dijagnostici
 * pokretanja i testovima (CP1 odeljak 27).
 */
public enum CorruptionCategory {
    /** Dužine, granice, skraćeni ili prekoračeni delovi fajla. */
    FRAMING,
    /** Neslaganje kontrolne sume. */
    CHECKSUM,
    /** Magic, verzija, rezervisana polja, nevažeći tip zapisa ili ključ. */
    FORMAT,
    /** Poredak ključeva, rednih brojeva ili blokova. */
    ORDERING,
    /** Delovi fajla se međusobno protivreče (zaglavlje/podnožje/indeks/Bloom/brojači). */
    CONSISTENCY,
    /** MANIFEST.json nije važeći ili sadrži nemoguće vrednosti. */
    MANIFEST_INVALID,
    /** Manifest se ne slaže sa SSTable fajlom na koji upućuje (nedostaje, oštećen, drugačiji opis). */
    MANIFEST_REFERENCE
}
