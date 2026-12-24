package dlsm.studenttests;

/**
 * Klasifikacija ishoda klijentske mutacije (CP1 28.1 deo 4 i 28.3): od nje zavisi šta referentni model sme da pretpostavi.
 * Uspeh i izričito odbijanje su određeni; timeout, gubitak veze i izostanak odgovora su NEIZVESNI (mutacija može biti
 * trajna, a odgovor izgubljen), osim ako dokaz failpoint-a ne kaže drugačije.
 */
public enum ClientOutcome {
    /** HTTP 200: mutacija je potvrđena i mora preživeti. */
    SUCCESS,
    /** Server je izričito odbio zahtev pre bilo kog dopisivanja (4xx, ili 503 NODE_NOT_READY): mutacije nema. */
    EXPLICIT_FAILURE,
    /** Klijentski rok je istekao ili je server vratio 504 DEADLINE_EXCEEDED: ishod je nepoznat. */
    TIMEOUT,
    /** Veza je prekinuta/odbijena posle slanja: ishod je nepoznat. */
    CONNECTION_LOST,
    /** Odgovor stigao ali ne daje konačan sud (npr. 5xx koji nije izričito odbijanje): ishod je nepoznat. */
    NO_RESPONSE;

    /** Neizvesni ishodi zadržavaju oba kandidata modela (stanje bez mutacije i stanje sa kompletnom mutacijom). */
    public boolean uncertain() {
        return this == TIMEOUT || this == CONNECTION_LOST || this == NO_RESPONSE;
    }

    /**
     * Određuje ishod iz odgovora. 200 = SUCCESS; 4xx i 503 NODE_NOT_READY (backpressure/engine nije spreman: odbijeno pre
     * dopisivanja, DESIGN.md) = EXPLICIT_FAILURE; 504 = TIMEOUT; svaki drugi 5xx (npr. 500 STORAGE_IO) = NO_RESPONSE,
     * jer ne dokazuje da mutacije nema. Ovo je namerno konzervativno: neizvesno je uvek bezbednije od lažne sigurnosti.
     */
    public static ClientOutcome of(KvClient.Response r) {
        int s = r.status();
        if (s == 200) {
            return SUCCESS;
        }
        if (s == 504) {
            return TIMEOUT;
        }
        if (s == 503 && "NODE_NOT_READY".equals(r.errorCode())) {
            return EXPLICIT_FAILURE;
        }
        if (s >= 400 && s < 500) {
            return EXPLICIT_FAILURE;
        }
        return NO_RESPONSE;
    }

    /** Ishod iz greške veze: istek roka je TIMEOUT, svaki drugi I/O prekid je CONNECTION_LOST. */
    public static ClientOutcome of(java.io.IOException failure) {
        return failure instanceof java.net.http.HttpTimeoutException ? TIMEOUT : CONNECTION_LOST;
    }
}
