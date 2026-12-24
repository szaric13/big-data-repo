# DESIGN.md

`DESIGN.md` beleži trenutne invarijante, arhitektonske odluke i poznata ograničenja. `FORMAT.md` dokumentuje tačan format
bajtova koje tim trajno čuva i proširuje se kako kontrolne tačke dodaju formate dnevnika/oporavka.

**Invarijante** (CP1 §7): **I1** potvrda podrazumeva trajnost WAL-a; **I2** vidljivost nikad ne prethodi trajnosti; **I3** pobeđuje
najveći redni broj; **I4** SSTable objavljuje samo manifest; **I5** objavljeni fajlovi se ne menjaju na mestu; **I6** oporavak je
idempotentan; **I7** oštećenje nije odsustvo; **I8** tombstone je prava verzija; **I9** `READY` samo uz interno konzistentno stanje.

## 1. Granice modula

Jedan Maven modul, četiri paketa. Zavisnosti odgovaraju uvozima u izvornom kodu.

| Paket | Odgovornost | Šta uvozi |
|---|---|---|
| `dlsm.engine` | WAL, MemTable, SSTable, manifest, flush, compaction, oporavak, failpoint registar, status, strukturirani log, `Inspector`. Ništa ne zna o HTTP-u. | ništa iz `dlsm.server`, `dlsm.tools` ni `dlsm.studenttests` |
| `dlsm.server` | omotač čvora i HTTP API (`NodeHost`, `Http`, `ApiError`, `HealthProbe`); poziva `Engine` | samo `dlsm.engine` |
| `dlsm.tools` | offline inspector (`Inspect`, tanak omotač); ne podiže server niti engine | `dlsm.engine.Inspector` (logika je u engine paketu jer su dekoderi paket-privatni) |
| `dlsm.studenttests` | izvršavač i 33 scenarija; pokreće ISTI produkcioni jar kao proces dete ili gađa URL | `dlsm.engine.Json` i `JsonWriter`, refleksija nad `SSTable` (vidi tekst ispod) |

Izvršavač testova u principu ne uvozi produkcione klase, uz sledeće izuzetke: `SstBloomProbe` koristi refleksiju nad
paketno-privatnim `SSTable`/`BloomFilter` (pada glasno ako se imena promene); deset klasa izvršavača uvozi javne
`dlsm.engine.Json` i `JsonWriter`; `InspectTool` poziva `dlsm.tools.Inspect.run` nad KOPIJOM zaustavljenog volumena. Nezavisni graditelji
volumena i `ReferenceModel` računaju formate po specifikaciji, ne klasama engine-a.

## 2. Linearizacija mutacije i redosled WAL force-a

`Engine.mutate` drži `engineLock` write od provere FAILED do kraja primene: **provera → (rotacija) → rezervacija rednog broja →
kodiranje → dopisivanje (korak 6) → force (korak 7) → primena na MemTable (koraci 8-9)**.

- **Tačka linearizacije** je uspešan force WAL okvira. Tek posle njega je mutacija trajna (i sme se potvrditi); u ISTOJ kritičnoj
  sekciji postaje vidljiva. Između force-a i primene postoji samo hook `wal.after-sync.before-memtable`: pad ostavlja trajan, a
  nevidljiv zapis koji oporavak vraća (CP1-WAL-005). Greška pri append-u ili force-u: mutacija nije potvrđena ni primenjena, engine je FAILED.
- **I1/I2:** nijedan čitalac ne vidi mutaciju pre nego što je trajna, jer je cela sekvenca pod jednim write lock-om.
- Kodiranje okvira je pre ikakvog I/O; ako ne uspe, WAL je netaknut (redni broj ostaje rupa). Validacija ulaza je pre brave i ne troši redni broj.
- Cena (prihvaćena zbog jednostavnosti): čitaoci čekaju tokom dopisivanja i force-a (~ms).
- **FAILED** nastaje kad append/force prijavi grešku, primena na MemTable ne uspe ili se iscrpi opseg rednih brojeva. U FAILED se NE
  dopisuje ništa (kraj WAL-a je neizvestan), pisci koji čekaju se bude, izlaz je samo restart. **Čitanja u FAILED su dozvoljena**:
  memorija sadrži samo potvrđene mutacije.

## 3. Vlasništvo nad bravama i redosled brava

| Brava | Šta štiti | Životni vek |
|---|---|---|
| `LOCK` (OS brava nad fajlom, `FileChannel.tryLock`) | samo jedan proces je vlasnik direktorijuma | od `Engine.open` do `close()` |
| `engineLock` (`ReentrantReadWriteLock`) | sve stanje engine-a: aktivni par, nepromenljiva tabela, redni broj, WAL ID, FAILED, zastavica rotacije | po operaciji |
| `maintenanceLock` (`ReentrantLock`) | flush i compaction se izvršavaju jedan po jedan; jedno objavljivanje manifesta u datom trenutku | ceo posao, uključujući izgradnju SSTable; `close()` ga uzima da sačeka posao u toku |
| `Condition writersMayProceed` | backpressure; vezan za write lock istog `engineLock`-a | `await` privremeno oslobađa `engineLock` |

Obe brave su pravedne (fair): čekaoci se opslužuju redom dolaska, pa flush koji već čeka ne gubi prednost pred compaction-om koji stigne posle njega.

**Redosled preuzimanja:** `LOCK` (jednom, pri otvaranju) → `maintenanceLock` → `engineLock`. Klijentska mutacija NIKAD ne uzima
`maintenanceLock`, a održavanje nikad ne čeka na `maintenanceLock` dok drži `engineLock`, pa nema ciklusa. Failpoint registar i status
ne koriste engine brave (admin mora da odgovara dok je upis na PAUSE). `WalWriter` sme da se dodirne samo pod `engineLock` write.

| Operacija | Brava |
|---|---|
| PUT / DELETE (uključujući rotaciju) | write |
| GET / SCAN | read, do kraja čitanja |
| flush: izbor generacije i rezervacija ID-ja; objavljivanje + zamena pogleda | `maintenanceLock` pa write (kratko, dva puta); izgradnja SSTable bez `engineLock`-a |
| compaction: izbor ulaza; revalidacija + objavljivanje + zatvaranje i brisanje zamenjenih tabela | `maintenanceLock` pa write (kratko, dva puta); izgradnja izlaza bez `engineLock`-a |

**Životni vek čitalaca.** `get` i `scan` drže `engineLock` READ lock tokom CELOG čitanja (uključujući čitanje blokova); `scan` vraća
materijalizovanu listu, pa nijedan iterator ne preživljava bravu. Zamenu pogleda i brisanje zamenjenih tabela compaction radi pod
WRITE lock-om, koji se dobija tek kad su svi čitaoci sa starim pogledom završili. Zato nijedan čitalac ne koristi fajl koji se zatvara;
brojač referenci nije potreban.

## 4. MemTable rotacija i backpressure

**Rotaciju** obavlja prva sledeća mutacija posle one koja je dostigla prag, pod write lock-om, pre rezervacije rednog broja:
(1) nov WAL segment do kraja (privremeni fajl → force → atomsko preimenovanje → force `wal/`); (2) tek tada zamrzni staru MemTable;
(3) zameni par `(aktivna MemTable, njen WAL)` novim praznim parom jednom dodelom, stara postaje nepromenljiva; (4) obriši zastavicu
rotacije, zatvori stari segment. Neuspeh koraka 1: stari par ostaje, engine NIJE FAILED, mutacija dobija `RotationFailedException`
bez potrošenog rednog broja, WAL ID je potrošen (praznine su dozvoljene), sledeća mutacija pokušava ponovo.

**Backpressure.** Ako je rotacija potrebna, a nepromenljiva MemTable već postoji (najviše jedna), pisac čeka na
`writersMayProceed.awaitNanos`, koji oslobađa `engineLock` (čitanja teku, a flush može da objavi). Budi ga uklanjanje nepromenljive
tabele, FAILED ili `close()`. Istek: `BackpressureTimeoutException` (503 `NODE_NOT_READY`, fiksnih 5 s) bez rednog broja i bez dodira WAL-a;
istek roka zahteva je 504 `DEADLINE_EXCEEDED`. Vidljivost: status (`writersWaiting`, `backpressureWaits`, `backpressureTimeouts`), režim `BACKPRESSURED`.

## 5. Algoritmi čitanja i spajanja skeniranja

- **Izvori:** aktivna MemTable, nepromenljiva MemTable i sve SSTable iz manifesta. Pobednika uvek određuje najveći redni broj (I3),
  nikad redosled izvora ni ID tabele.
- **GET (rani izlaz):** prvo aktivna, pa nepromenljiva MemTable; prvi pogodak (PUT ili tombstone) odlučuje bez diska. Bezbedno je jer svaki
  zapis u MemTable ima veći redni broj od bilo koje verzije istog ključa u SSTable. Tek ako MemTable nemaju ključ, pretražuju se SSTable;
  one se preklapaju, pa se svi kandidati porede po rednom broju.
- **GET u SSTable:** opseg `[minKey, maxKey]` → Bloom filter → retki indeks (poslednja stavka čiji je prvi ključ ≤ ključ) → jedan blok sa CRC proverom.
  Tombstone je u filteru i vraća NOT_FOUND tek kad pobedi.
- **SCAN:** k-struko spajanje (`MergingScan`) po rastućem ključu nad svim izvorima; za isti ključ pobeđuje najveći redni broj, tombstone
  potiskuje starije vrednosti i ne ulazi u rezultat niti u limit. Iterator SSTable se pozicionira iz indeksa blizu početka opsega i čita samo
  potrebne blokove (bez Bloom konsultacija). Rezultat je potpuno materijalizovan pod read bravom.

## 6. Objavljivanje pri flush-u i compaction-u

**Zajedničko pravilo (I4, I5):** SSTable se piše u `tmp/` → force → atomsko preimenovanje bez zamene u `sst/` → force `sst/` (**finalizacija**,
fajl je još orphan) → nov manifest (`ManifestStore.publish`: tmp → force → ATOMIC_MOVE → force `lsm/`) (**objavljivanje**, tek tu je tabela merodavna).
Manifest se uvek računa nad NAJNOVIJIM manifestom. Hook-ovi stoje neposredno ispred istih force/rename poziva.

**Flush** (`Engine.flushOldestImmutable`): izbor najstarije (jedine) nepromenljive generacije, rezervacija ID-ja, finalizacija, revalidacija pod
`engineLock`-om, manifest sa `flushedThroughSequence` = najveći redni broj generacije, zamena pogleda, TEK ZATIM brisanje pokrivenih WAL segmenata.
- Neuspeh PRE objavljivanja: `FlushFailedException`, izlaz se briše, generacija i WAL ostaju, engine NIJE FAILED; ponovni pokušaj je sledeći
  backpressure ili ručni `flush()`.
- Dvosmisleno objavljivanje (greška posle rename-a, pri force-u `lsm/`): FAILED (`MANIFEST_PUBLISH_AMBIGUOUS`), ništa se ne briše; posle restarta
  važi ono što je sistem fajlova zadržao (stari ili novi KOMPLETAN manifest).
- Neuspeh čišćenja WAL-a posle objave je upozorenje (oporavak preskače pokrivene zapise). Pozadinski radnik je jedna daemon nit; ručni flush ne
  zakazuje radnika. Oporavljena generacija se flush-uje odmah posle `READY` (odeljak 21.3).

**Compaction** (`Engine.compactAll`, major: sažima SVE objavljene tabele, najmanje 2, inače NO_OP):
1. izbor ulaza i rezervacija ID-ja izlaza (`maintenanceLock` + write, kratko); 2. izgradnja izlaza BEZ `engineLock`-a: `countUniqueKeys` pravi PRVI prolaz
   spajanja bez upisa da bi Bloom filter dobio tačnu veličinu, DRUGI prolaz upisuje; 3. revalidacija (isti `TableEntry` za svaki ulaz), manifest = trenutne
   tabele − izabrani ulazi + izlaz, **`flushedThroughSequence` NEPROMENJEN** (nijedan novi WAL podatak nije prošao kroz compaction), zamena pogleda, zatvaranje i
   brisanje ulaza (pod write lock-om), pa force `sst/`.
- Tombstone-ovi se zadržavaju (I8). Flush i compaction se ne preklapaju (`maintenanceLock`).
- Neuspeh pre objave (uključujući oštećen ulaz, I7): `CompactionFailedException`, izlaz se briše, ulazi ostaju, engine ostaje SERVING. Dvosmislena objava: FAILED.
  Greška pri brisanju ulaza posle objave je samo upozorenje (ulazi su orphan fajlovi koje oporavak čisti).
- Okidač: `tables.size() >= compactionThreshold` (podrazumevano 4) posle oporavka, posle svakog objavljivanja i posle uspešnog automatskog posla;
  najviše jedan automatski posao (ista nit kao flush).
- Hook-ovi: `compaction.after-selection.before-output`, `compaction.after-output-finalize.before-manifest`,
  `compaction.after-manifest-publish.before-input-delete`.

## 7. Oporavak i politika oštećenja

**Redosled (`Engine.open`, odeljak 21.1):** `LOCK` i inicijalizacija → manifest i potpuna validacija svake referencirane tabele → `StorageDirectory.cleanup`
(briše privremene fajlove i neobjavljene `.sst`; **alokator ID-jeva se računa PRE čišćenja** da orphan ID ne bude ponovo dodeljen odmah) →
`WalRecovery.recover` čita sve segmente po ID-ju, odseca samo nepotpun završni okvir, a u MemTable primenjuje samo zapise sa `sequence > flushedThroughSequence`
→ sledeći broj = `max(flushedThroughSequence, najveći važeći WAL broj) + 1` → nov aktivni WAL (nikad nastavak starog) → brisanje praznih i potpuno
pokrivenih segmenata → `READY`. Neuspeh bilo kog koraka oslobađa `LOCK`. Stanja: RECOVERING → SERVING ⇄ BACKPRESSURED, bilo koje → FAILED (završno);
jedino mesto prelaza je `Engine.transition`.

**Politika oštećenja (I7, I9).**
- **Torn tail** (nepotpun POSLEDNJI okvir poslednjeg segmenta, nikad potvrđen) se odseca na početak okvira uz force; ponovljeni oporavak ne odseca ponovo.
- **Kompletan okvir sa pogrešnom kontrolnom sumom, oštećeno zaglavlje segmenta, ponovljen ili opadajući redni broj preko segmenata** (kategorije CHECKSUM,
  FRAMING, FORMAT, ORDERING): izričit FAILED sa fajlom, pomerajem i kategorijom; ništa se ne popravlja i ne preskače (SHA-256 fajlova ostaje isti).
- **Oštećen ili nedostajući manifest, nedostajuća ili oštećena referencirana SSTable, neslaganje opisa tabele sa footer-om:** FAILED pri pokretanju
  (`/health/ready` 503, svaki zahtev 503 `NODE_NOT_READY`), nikad zdrava umanjena baza i nikad NOT_FOUND. Čitanje oštećenog bloka u radu daje 500 `STORAGE_IO`, ne 404.
- **Neobjavljeni (orphan) i privremeni fajlovi** nisu merodavni i brišu se; ispravna kontrolna suma ne daje pripadnost manifestu (I4).
- Zaštita pokretanja: drugi proces nad posedovanim direktorijumom se odbija; neprazan volumen bez `node.json` ili sa neodgovarajućim, ili bez manifesta,
  ne sme da se inicijalizuje kao prazan.

## 8. Izbori tima

- **Manifest verzije 2** sa CRC32C sumom nad celim telom.
- **Flush i compaction se serijalizuju** preko `maintenanceLock` (preporučena osnova), compaction je major (svi objavljeni SSTable); nema leveled/size-tiered politike.
- **`MAINTENANCE_CONFLICT` (409) je rezervisan:** engine ga nikad ne baca jer pozivi održavanja čekaju u redu.
- **Istek backpressure-a** daje 503 `NODE_NOT_READY` (5 s), istek roka zahteva 504 `DEADLINE_EXCEEDED`.
- **`X-Request-Id`:** odsutan se generiše, nevažeći daje 400. Van `TEST_MODE` admin test rute daju 404.
- **Ručni flush ne zakazuje pozadinskog radnika** (`rotateLocked(requestId, scheduleWorker)`), da ponovni ručni poziv posle greške vrati `PUBLISHED`, a ne `NO_OP`.
- **Oporavljena generacija** se flush-uje odmah posle `READY`, a ne pre spremnosti (odeljak 21.3).
- **Ponovna upotreba ID-ja:** ID neobjavljene (orphan) tabele može se ponovo dodeliti, jer nikad nije bio u manifestu; specifikacija to ne zabranjuje.

## 9. Poznata ograničenja

- **Hook-ovi `flush.*`, `sstable.*`, `manifest.*` i `compaction.*` ne nose `requestId`** (nose `tableId`, `manifestGeneration` ili `outputTableId`), pa se failpoint-i na njima
  filtriraju po tim poljima, a ne po ID-ju zahteva; ID zahteva ide u trag.
- **Strukturisana dijagnostika pri pokretanju ne razlikuje svih osam uzroka oštećenja** (CP1-SST-006): kategorija `CHECKSUM` je zajednička za indeks, Bloom i footer. Uzroci se
  razlikuju preko izlaza inspector-a i teksta poruke.
- SIGKILL ne gubi keš OS-a, pa se trajnost direktorijuma proverava kroz granice hook-ova, a ne kroz ispad napajanja.
- Ishodi `PUBLISHED_WHILE_PAUSED` i `CONFLICT_THEN_RETRY` u CMP-005 (preklopljena izgradnja) nisu mogući u serijalizovanom engine-u; proveravaju se samo samoproverama oracle-a.
- Docker režim nije proveren u okruženju bez Dockera; tamo su provereni samo `DBCTL_DRY_RUN` i statički testovi.

## 10. Infrastruktura

Isti produkcioni jar se izgrađuje, pokreće i testira kroz `dbctl` (Docker podrazumevan, `DBCTL_LOCAL=1` za razvoj). CP1 koristi jedan čvor
(`config/cluster.json`). Ime projekta za `up/down/status` je stabilno po checkout-u, a po pokretanju testa jedinstveno; `up` čeka `/health/ready` kroz `HealthProbe`.
Izvršavač ima tačno 33 scenarija; svaki neimplementiran scenario prijavljuje se kao `FAILED` sa fazom `NOT_IMPLEMENTED`, nikad kao `SKIPPED`. Čišćenje posle testa je idempotentno i briše samo
sopstvene direktorijume i procese.