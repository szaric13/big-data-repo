package dlsm.studenttests;

import java.util.ArrayList;
import java.util.List;

/**
 * Registar tačno 33 stabilna ID-ja kontrolne tačke 1 (odeljak 29). Nijedan ID se ne preimenuje; redosled je redosled
 * odeljka 29 i redosled pokretanja.
 */
public final class ScenarioRegistry {

    private static final List<ExecutionMode> CHILD = List.of(ExecutionMode.CHILD_PROCESS);
    private static final List<ExecutionMode> BOTH = List.of(ExecutionMode.CHILD_PROCESS, ExecutionMode.COMPOSE_URL);
    /** Kampanja padova ima sopstveni rok (280 s), unutar petominutnog budžeta celog skupa; DESIGN.md 14.15. */
    static final long CAMPAIGN_BUDGET_MS = 280_000;

    private static final List<ScenarioDef> ALL = build();

    private ScenarioRegistry() {
    }

    public static List<ScenarioDef> all() {
        return ALL;
    }

    public static ScenarioDef find(String id) {
        for (ScenarioDef d : ALL) {
            if (d.id().equals(id)) {
                return d;
            }
        }
        return null;
    }

    private static List<ScenarioDef> build() {
        List<ScenarioDef> l = new ArrayList<>();
        // 29.1 API
        l.add(new ScenarioDef("CP1-API-001", "upis, čitanje, prepisivanje i prazna vrednost", BOTH, ApiScenarios::cp1Api001));
        l.add(new ScenarioDef("CP1-API-002", "brisanje postojećih i nepostojećih ključeva", CHILD, ApiScenarios::cp1Api002));
        l.add(new ScenarioDef("CP1-API-003", "ograničeno uređeno skeniranje", BOTH, ApiScenarios::cp1Api003));
        l.add(new ScenarioDef("CP1-API-004", "konkurentne mutacije istog ključa", CHILD, ApiScenarios::cp1Api004));
        l.add(new ScenarioDef("CP1-API-005", "skeniranje konkurentno sa mutacijama", CHILD, ApiScenarios::cp1Api005));
        // 29.2 WAL
        l.add(new ScenarioDef("CP1-WAL-001", "prekid posle potvrđenih mutacija", CHILD, WalScenarios::cp1Wal001));
        l.add(new ScenarioDef("CP1-WAL-002", "nepotpun završni okvir na više mesta preseka", CHILD, WalScenarios::cp1Wal002));
        l.add(new ScenarioDef("CP1-WAL-003", "oštećenje kompletnog okvira", CHILD, WalScenarios::cp1Wal003));
        l.add(new ScenarioDef("CP1-WAL-004", "ubrizgane greške dopisivanja i force-a", CHILD, WalScenarios::cp1Wal004));
        l.add(new ScenarioDef("CP1-WAL-005", "pad posle force-a, pre objavljivanja u MemTable", CHILD, WalScenarios::cp1Wal005));
        l.add(new ScenarioDef("CP1-WAL-006", "pad posle kompletnog dopisivanja, pre force-a", CHILD, WalScenarios::cp1Wal006));
        l.add(new ScenarioDef("CP1-WAL-007", "replay više WAL segmenata redom", CHILD, WalScenarios::cp1Wal007));
        l.add(new ScenarioDef("CP1-WAL-008", "ponavljani padovi tokom oporavka", CHILD, WalScenarios::cp1Wal008));
        // 29.3 FLS
        l.add(new ScenarioDef("CP1-FLS-001", "ručni flush, no-op flush i restart", CHILD, FlushScenarios::cp1Fls001));
        l.add(new ScenarioDef("CP1-FLS-002", "pad pre force-a ili konačnog preimenovanja SSTable", CHILD, FlushScenarios::cp1Fls002));
        l.add(new ScenarioDef("CP1-FLS-003", "pad posle finalizacije SSTable, pre manifesta", CHILD, FlushScenarios::cp1Fls003));
        l.add(new ScenarioDef("CP1-FLS-004", "pad posle objavljivanja manifesta, pre brisanja WAL-a", CHILD, FlushScenarios::cp1Fls004));
        l.add(new ScenarioDef("CP1-FLS-005", "I/O greška pre preimenovanja manifesta", CHILD, FlushScenarios::cp1Fls005));
        l.add(new ScenarioDef("CP1-FLS-006", "otkaz posle preimenovanja manifesta, pre sinhronizacije direktorijuma", CHILD, FlushScenarios::cp1Fls006));
        l.add(new ScenarioDef("CP1-FLS-007", "vidljiv backpressure dok je flush pauziran", CHILD, FlushScenarios::cp1Fls007));
        // 29.4 SST
        l.add(new ScenarioDef("CP1-SST-001", "čitanje prvog, srednjeg, poslednjeg i odsutnih ključeva", CHILD, SstScenarios::cp1Sst001));
        l.add(new ScenarioDef("CP1-SST-002", "lažno negativni i lažno pozitivni rezultati Bloom filtera", CHILD, SstScenarios::cp1Sst002));
        l.add(new ScenarioDef("CP1-SST-003", "ograničena pretraga retkim indeksom u velikoj tabeli", CHILD, SstScenarios::cp1Sst003));
        l.add(new ScenarioDef("CP1-SST-004", "pozicioniranje opsega blizu kraja velike tabele", CHILD, SstScenarios::cp1Sst004));
        l.add(new ScenarioDef("CP1-SST-005", "spajanje aktivne i nepromenljive MemTable i više SSTable", CHILD, SstScenarios::cp1Sst005));
        l.add(new ScenarioDef("CP1-SST-006", "oštećenje objavljenih metapodataka skladišta ili referencirane SSTable", CHILD, SstScenarios::cp1Sst006));
        // 29.5 CMP
        l.add(new ScenarioDef("CP1-CMP-001", "sažimanje preklopljenih verzija", CHILD, CompactionScenarios::cp1Cmp001));
        l.add(new ScenarioDef("CP1-CMP-002", "zadržavanje tombstone zapisa tokom compaction-a", CHILD, CompactionScenarios::cp1Cmp002));
        l.add(new ScenarioDef("CP1-CMP-003", "pad posle finalizacije izlaza, pre manifesta", CHILD, CompactionScenarios::cp1Cmp003));
        l.add(new ScenarioDef("CP1-CMP-004", "pad posle manifesta, pre brisanja ulaza", CHILD, CompactionScenarios::cp1Cmp004));
        l.add(new ScenarioDef("CP1-CMP-005", "trka flush-a i izbora ulaza za compaction", CHILD, CompactionScenarios::cp1Cmp005));
        // 29.6 MDL
        l.add(new ScenarioDef("CP1-MDL-001", "test modela mašine stanja sa zadatim seed-om", CHILD, ModelScenarios::cp1Mdl001));
        l.add(new ScenarioDef("CP1-MDL-002", "kampanja padova/failpoint-a sa zadatim seed-om", CHILD, ModelScenarios::cp1Mdl002, CAMPAIGN_BUDGET_MS));
        return List.copyOf(l);
    }
}
