# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


## 26. Deterministički failpoint-i

### Objašnjenje za nastavu: stati na imenovanoj granici, a ne u nagađanom trenutku

Failpoint je hook samo za testove postavljen na tačan prelaz, kao što je „posle WAL force-a, pre objavljivanja u MemTable“. Može da pauzira, obori proces ili vrati kontrolisanu grešku. Time test može dokazati uzrok i posledicu: zna koja granica je završena pre otkaza.

Asistent ne mora da zna svaki hook napamet. Tražite od studenata da pokažu odgovarajući hook u odeljku 26.1, sačekaju dokaz `TRIGGERED`, pa predvide dozvoljeno stanje posle ponovnog pokretanja pre nego što izvrše test. Test koji koristi samo fiksno čekanje i ubija proces na nepoznatom mestu ne dokazuje navedeno ponašanje pri padu.

API za kontrolu failpoint-a prati File 01, odeljak 21. Failpoint se aktivira kada se dostigne njegov imenovani prelaz, a ne posle proizvoljnog čekanja.

Svaki obavezni failpoint za Checkpoint 1 podržava `PAUSE` i `CRASH`. `IO_ERROR` je obavezan samo za granice skladištenja navedene ispod; tim ga može oglasiti i na dodatnim smislenim mestima. Endpoint kataloga je mašinski čitljiv merodavan izvor podržanih akcija za svako ime.

Imena oblika `component.after-A.before-B` koriste jednu konvenciju:

- dostizanje hook-a dokazuje da se akcija A uspešno završila;
- `PAUSE` blokira pre B i nastavlja sa B tek posle oslobađanja;
- `CRASH` zaustavlja proces pre B;
- gde je `IO_ERROR` podržan, B se ne izvršava, a njegov storage wrapper vraća ubrizgani otkaz.

„Manifest publish“ u imenu hook-a znači da su force pozivi nad manifest fajlom i direktorijumom `lsm/` uspeli i da je odgovarajući pogled tokom rada postavljen. „SSTable/output finalize“ znači da su force pozivi nad izlaznim fajlom i direktorijumom `sst/` uspeli, ali nijedan manifest još ne referencira izlaz.

### 26.1 Obavezni katalog failpoint-a

#### Mutacije i WAL

- `wal.before-append`
- `wal.after-record-prefix`
- `wal.after-append.before-sync`
- `wal.after-sync.before-memtable`
- `memtable.after-apply.before-response`

`wal.after-record-prefix` mora deterministički ostaviti strogi prefiks jednog zapisa kada se koristi sa `CRASH`. Konfigurisani argument bira ili beleži dužinu prefiksa da bi test bio ponovljiv.

#### Rotacija

- `rotation.after-new-wal-sync.before-switch`
- `rotation.after-switch.before-flush`

#### Snapshot-i za čitanje

- `scan.after-snapshot.before-merge`

#### Finalizacija SSTable i objavljivanje manifesta

- `sstable.after-write.before-sync`
- `sstable.after-sync.before-rename`
- `sstable.after-rename.before-directory-sync`
- `manifest.after-temp-sync.before-rename`
- `manifest.after-rename.before-directory-sync`

#### Flush

- `flush.after-sstable-finalize.before-manifest`
- `flush.after-manifest-publish.before-wal-delete`

#### Compaction

- `compaction.after-selection.before-output`
- `compaction.after-output-finalize.before-manifest`
- `compaction.after-manifest-publish.before-input-delete`

#### Oporavak

- `recovery.after-manifest-load`
- `recovery.after-wal-tail-truncate`
- `recovery.after-wal-replay.before-ready`

#### Obavezna `IO_ERROR` mapiranja

| Failpoint | Poziv skladišta koji se prisiljava na otkaz | Obavezni neposredni efekat |
|---|---|---|
| `wal.before-append` | Prvo dopisivanje novog okvira | Ne dopisati nijedan novi bajt zapisa, ne vratiti uspeh mutacije i prebaciti put upisa u `FAILED`. |
| `wal.after-record-prefix` | Nastavak istog dopisivanja | Ostaviti upisani strogi prefiks kao neizvestan završetak, ne vratiti uspeh mutacije i prebaciti put upisa u `FAILED`. |
| `wal.after-append.before-sync` | Force WAL fajla | Ne učiniti zapis vidljivim niti prijaviti uspeh; prebaciti put upisa u `FAILED`. |
| `sstable.after-write.before-sync` | Force privremenog SSTable fajla | Završiti pokušaj održavanja neuspehom; zadržati merodavnost starog WAL-a/manifesta. |
| `sstable.after-sync.before-rename` | Atomsko preimenovanje privremenog u konačni fajl | Završiti pokušaj održavanja neuspehom; zadržati staru merodavnost i ostaviti samo izlaz bezbedan za čišćenje. |
| `sstable.after-rename.before-directory-sync` | Force direktorijuma `sst/` | Ne objaviti manifest; zadržati staru merodavnost i klasifikovati konačni izlaz kao orphan kandidat. |
| `manifest.after-temp-sync.before-rename` | Atomska zamena `MANIFEST.json` | Zadržati stari manifest i sve njegove ulaze; završiti pokušaj održavanja neuspehom. |
| `manifest.after-rename.before-directory-sync` | Force direktorijuma `lsm/` | Ne obrisati nijedan ulaz, preći u `FAILED` i zahtevati restart radi bezbednog izbora kompletnog starog ili novog manifesta. |

Za `wal.after-record-prefix`, telo zahteva za aktiviranje dodaje:

```json
{
  "parameters": {
    "prefixBytes": 17
  }
}
```

`prefixBytes` broji bajtove od početka novog okvira zapisa i mora biti u `1..frameLength-1` za odgovarajuću mutaciju. Sa `CRASH`, upisuje se tačno taj prefiks pre zaustavljanja procesa. Sa `PAUSE`, operacija čeka posle tog prefiksa i nastavlja preostalo dopisivanje nakon oslobađanja. Sa `IO_ERROR`, nastavak ne uspeva i prefiks ostaje za oporavak. Izabrana vrednost i stvarna dužina okvira vidljive su u statusu/log dokazima failpoint-a da bi test mogao ponoviti presek.

### 26.2 Šta svaki failpoint treba da nauči

| Failpoint | Granica koja se ispituje | Pitanje na koje odgovarajući test mora odgovoriti |
|---|---|---|
| `wal.before-append` | Ne postoji nijedan bajt novog zapisa. | Da li pad pre upisa ostavlja sve ranije potvrđeno stanje važećim, a novu mutaciju odsutnom? |
| `wal.after-record-prefix` | Postoji samo strogi prefiks jednog završnog okvira. | Može li oporavak razlikovati prekinut završetak od važećeg zapisa, skratiti do tačne prethodne granice i očuvati ranije okvire? |
| `wal.after-append.before-sync` | Kompletan okvir stigao je do API-ja fajla, ali sync nije uspeo. | Da li test dozvoljava da mutacija bez odgovora bude prisutna ili odsutna, uz zabranu oštećenja i gubitka ranije potvrđenih upisa? |
| `wal.after-sync.before-memtable` | Zapis je trajan, ali nije prisutan u nestalnom stanju za čitanje. | Da li ga oporavak ponovo primenjuje i time pokazuje da sadržaj MemTable nije trajni izvor istine? |
| `memtable.after-apply.before-response` | Postoji trajna i vidljiva mutacija, ali klijent još nije saznao za uspeh. | Da li sistem čuva mutaciju i da li test klasifikuje klijentski rezultat kao nepoznat umesto da je poništi? |
| `rotation.after-new-wal-sync.before-switch` | Važeći prazan novi segment završio je sync fajla i WAL direktorijuma, dok stari par ostaje aktivan. | Može li restart klasifikovati dodatni segment bez gubitka ili dupliranja stare generacije? |
| `rotation.after-switch.before-flush` | Stara generacija je zamrznuta, a nova aktivna, ali SSTable nije izgrađena. | Može li WAL replay rekonstruisati obe generacije iako je razlika aktivno/nepromenljivo u memoriji nestala pri padu? |
| `scan.after-snapshot.before-merge` | Skeniranje je preuzelo i zaštitilo jedan stabilan pogled na izvore, ali još nije preuzelo prvi zapis. | Može li test postaviti mutacije na drugu stranu granice snapshot-a i odbiti nemoguć mešoviti rezultat? |
| `sstable.after-write.before-sync` | Privremeni izlaz je strukturno upisan, ali force nije izvršen. | Da li ga oporavak ignoriše/briše i oslanja se na još merodavni WAL ili compaction ulaze? |
| `sstable.after-sync.before-rename` | Kompletan izlaz nad kojim je force izvršen još ima privremeno ime. | Da li važeći privremeni fajl ostaje nemerodavan i bezbedan za brisanje? |
| `sstable.after-rename.before-directory-sync` | Zatraženo je konačno ime fajla, ali trajnost direktorijuma nije uspostavljena. | Da li je ispravnost očuvana bez obzira na to da li je to konačno orphan ime vidljivo ili odsutno posle restarta? |
| `manifest.after-temp-sync.before-rename` | Kompletan sledeći manifest postoji samo kao privremeni fajl. | Da li stari `MANIFEST.json` ostaje jedini merodavan izvor? |
| `manifest.after-rename.before-directory-sync` | Promena prostora imena se dogodila, ali je njena trajnost neizvesna. | Može li oporavak bezbedno prihvatiti ili kompletan stari ili kompletan novi manifest bez pronalaženja prerano obrisanih ulaza? |
| `flush.after-sstable-finalize.before-manifest` | Postoji konačna SSTable nad kojom je force izvršen, ali je manifest ne referencira. | Da li je oporavak tretira kao orphan i ponovo primenjuje stari WAL umesto da nagađa da je tabela trenutna? |
| `flush.after-manifest-publish.before-wal-delete` | SSTable i high-water mark su merodavni, dok pokriveni WAL ostaje. | Da li replay preskače pokrivene zapise i kasnije čisti suvišan dnevnik bez promene logičkog sadržaja? |
| `compaction.after-selection.before-output` | Izabrani ID-jevi ulaza i osnovni pogled na manifest su fiksirani, ali izgradnja izlaza nije počela. | Može li konkurentni flush ili bezbedno čekati ili objaviti nepovezanu tabelu koju compaction kasnije čuva pri rebase-u? |
| `compaction.after-output-finalize.before-manifest` | Kompletan konačni izlaz postoji, dok ulazi ostaju referencirani. | Da li oporavak zadržava stari ulazni skup i uklanja samo nereferencirani izlaz? |
| `compaction.after-manifest-publish.before-input-delete` | Novi izlaz je referenciran, dok zamenjeni ulazi ostaju na disku. | Da li manifest ima prednost, a stari ulazi se tretiraju kao orphan fajlovi samo za čišćenje, umesto kao duplirani živi izvori? |
| `recovery.after-manifest-load` | Merodavno stanje je pročitano, ali čišćenje i WAL replay nisu završeni. | Može li drugi restart početi od istog manifesta i bezbedno ponoviti klasifikaciju? |
| `recovery.after-wal-tail-truncate` | Force popravke prekinutog završetka je izvršen, ali oporavak nije završen. | Da li sledeći restart vidi isti važeći prefiks bez odsecanja dodatnog kompletnog zapisa? |
| `recovery.after-wal-replay.before-ready` | Važeći WAL sufiks rekonstruisan je samo u nestalnom stanju. | Da li drugi restart jednostavno ponavlja replay bez dopisivanja duplih zapisa oporavka ili izlaganja delimične spremnosti? |

### 26.3 Aktiviranje failpoint-a pri pokretanju i oporavku

Hook-ovi oporavka mogu se izvršiti pre nego što HTTP testni klijent stigne da ih aktivira. Zato u testnom režimu pokretač može postaviti opcionu promenljivu okruženja:

```text
DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64=<standard-Base64 UTF-8 JSON>
```

Dekodirani JSON je niz istih pravila koja prihvata zajednički failpoint API, uz dodatno obavezno polje `token`:

```json
[
  {
    "token": "recovery-crash-1",
    "name": "recovery.after-manifest-load",
    "action": "CRASH",
    "afterHits": 0,
    "maxTriggers": 1,
    "filters": {}
  }
]
```

Proces parsira i aktivira ova pravila pre početka algoritma oporavka. Promenljiva je testna konfiguracija, a ne stanje baze: nikada se ne kopira u trajni volumen, a testni harness je izričito uklanja ili menja za sledeći restart. Neispravna Base64 vrednost, neispravno pravilo, nepoznata obavezna akcija ili upotreba van testnog režima prekidaju pokretanje preciznom greškom testne konfiguracije pre menjanja fajlova baze. Pravila aktivirana pri pokretanju pojavljuju se kroz isti endpoint statusa tokena kada proces ostane živ, a inače imaju potpuno istu semantiku brojanja pogodaka, `PAUSE`, `CRASH`, oslobađanja i logovanja kao pravila aktivirana API-jem.

### 26.4 Pravila bezbednosti failpoint-a

- Failpoint-i su omogućeni samo u testnom režimu.
- Onemogućen failpoint nema uticaja na ponašanje.
- Broj aktiviranja i izabrana akcija vidljivi su kroz administrativni API.
- `IO_ERROR` prolazi kroz istu produkcionu granu obrade greške kao stvaran otkaz mapiranog poziva skladišta; testovi ne smeju koristiti zaseban lažni prelaz stanja koji produkcija nikada ne može dostići.
- `PAUSE` izlaže dostignuto stanje na koje se može čekati i zahteva izričito oslobađanje.
- `CRASH` odmah završava proces bez urednog čišćenja.
- Testovi moraju čekati dokaz dostizanja failpoint-a umesto spavanja pretpostavljeno dovoljno dugo.

Timovi mogu dodavati failpoint-e. Ne smeju preimenovati niti oslabiti obavezne.


---

# Izvod iz Project_Info: odeljak 21 (zajednički failpoint API)

## 21. Deterministički failpoint-i

### Objašnjenje za učenje

Koristan test pada mora da zna koji trajni korak se dogodio pre nego što je proces prestao da radi. Fiksno čekanje to ne može dokazati. **Failpoint** je imenovano mesto za intervenciju (hook) u stvarnom produkcionom toku. Kontrolna tačka projekta određuje gde se taj hook nalazi, a time i šta test sme da zaključi.

Na primer, `wal.after-sync.before-memtable` sme se aktivirati samo nakon što se uobičajeni WAL force uspešno završio i pre uobičajene izmene MemTable tabele. Hook ne sme da se ponaša kao da je force izvršen ako nije.

### 21.1 Zajednički kontrolni API

Svaki servis u testnom režimu izlaže isti failpoint API na portu `8082`.

`GET /admin/v1/failpoints/catalog` navodi svako implementirano ime i podržanu akciju. Odsustvo imena obaveznog za kontrolnu tačku predstavlja neuspeh pri ocenjivanju.

Aktiviranje pravila sa tokenom koji bira pozivalac:

```http
PUT /admin/v1/failpoints/{token}
Content-Type: application/json

{
  "name": "wal.after-append.before-sync",
  "action": "PAUSE",
  "afterHits": 0,
  "maxTriggers": 1,
  "filters": {
    "requestId": "put-001",
    "partitionId": 7
  },
  "errorCode": "INJECTED_IO_ERROR",
  "pauseTimeoutMs": 30000
}
```

`afterHits=0` znači da sledeći dolazak na tačku koji odgovara filterima izaziva aktiviranje. Izostavljeni filteri prihvataju sve vrednosti.

| Akcija | Obavezno ponašanje |
|---|---|
| `PAUSE` | Blokira samo operaciju na hook-u, označava je kao `TRIGGERED` i ostavlja administrativni izvršavač sposobnim da odgovara. |
| `CRASH` | Odmah zaustavlja proces bez shutdown hook-ova ili urednog čišćenja. |
| `IO_ERROR` | Dovodi do toga da imenovana stvarna operacija skladištenja vrati zadatu I/O grešku. |
| `RETURN_ERROR` | Dovodi do toga da odgovarajuća operacija koja nije I/O vrati konfigurisanu internu grešku. |

Za praćenje i čišćenje koriste se:

- `GET /admin/v1/failpoints/{token}` → `ARMED`, `TRIGGERED`, `RELEASED`, `EXHAUSTED` ili `UNKNOWN`;
- `POST /admin/v1/failpoints/{token}/release` za nastavak jedne pauzirane operacije;
- `DELETE /admin/v1/failpoints/{token}` za deaktiviranje jednog pravila;
- `DELETE /admin/v1/failpoints` za uklanjanje svih pravila i oslobađanje pauza tokom čišćenja.

Pauza koja dostigne `pauseTimeoutMs` nastavlja izvršavanje sa deterministički izazvanom timeout greškom; ne sme blokirati zauvek. Scenario `CRASH` posmatra prestanak rada kontejnera umesto da čeka završni odgovor zaustavljenog procesa.

Testovi čekaju vidljivo failpoint stanje ili izlazak procesa uz ograničen rok. `sleep(100)` nije dokaz da je hook dostignut.

### 21.2 Failpoint-i pri pokretanju i oporavku

Neki hook-ovi oporavka izvršavaju se pre dostupnosti HTTP-a. U testnom režimu servisi prihvataju:

`DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64=<standard-Base64 UTF-8 JSON>`

Dekodirani JSON je niz uobičajenih pravila sa dodatnim poljem `token`:

```json
[
  {
    "token": "recovery-crash-1",
    "name": "recovery.after-manifest-load",
    "action": "CRASH",
    "afterHits": 0,
    "maxTriggers": 1,
    "filters": {}
  }
]
```

Pravila se parsiraju i aktiviraju pre početka oporavka ili priključivanja. Ona su testna konfiguracija, a ne trajno stanje baze: nikada se ne kopiraju na volumen, ne repliciraju niti automatski ponovo koriste. Neispravan Base64, JSON, pravilo ili akcija prekidaju pokretanje pre izmene trajnog stanja.

Svaka kontrolna tačka određuje tačna imena failpoint-a, njihov položaj u uzročnom toku, filtere i obavezne ishode otkaza. Ovaj odeljak određuje samo zajedničke mehanizme upravljanja njima.


---

## 7. Invarijante o kojima nema pregovora

Projektovanje i odbranu organizujte oko ovih invarijanti.

### I1 — potvrda podrazumeva trajnost WAL-a

Pre nego što `PUT` ili `DELETE` vrati uspeh, njegov kompletan WAL zapis mora biti prinudno sinhronizovan sa trajnim skladištem.

### I2 — vidljivost nikada ne prethodi trajnosti

Mutacija se ne ubacuje u MemTable i čitanje je ne može videti pre nego što njen WAL force uspe.

### I3 — pobeđuje najveći redni broj

Među aktivnom MemTable, nepromenljivom MemTable i svim objavljenim SSTable fajlovima, zapis sa najvećim rednim brojem za ključ određuje rezultat.

### I4 — SSTable objavljuje samo manifest

Postojanje `.sst` fajla ne čini ga delom baze. Samo trenutni važeći manifest određuje skup objavljenih SSTable fajlova.

### I5 — nepromenljivi fajlovi nikada se ne menjaju na mestu

Posle objavljivanja SSTable se nikada ne uređuje. Flush i compaction stvaraju nove fajlove i atomski objavljuju nov manifest.

### I6 — oporavak je idempotentan

Ponavljani padovi i ponovna pokretanja tokom oporavka ne smeju da udvostruče, ožive ili izgube podatke.

### I7 — oštećenje nije odsustvo

Kompletan zapis ili referencirani fajl sa neispravnom kontrolnom sumom izaziva izričit otkaz. Ne sme se tretirati kao nedostajući ključ niti neprimetno preskočiti.

### I8 — tombstone učestvuje u određivanju redosleda

Tombstone je prava verzija. On se indeksira, uključuje u Bloom filtere, zapisuje kroz flush i zadržava tokom compaction operacije u Checkpoint 1.

### I9 — objavljeno stanje je interno konzistentno

Proces izlaže `READY` samo kada manifest, svaki referencirani SSTable, oporavljeno stanje rednih brojeva i aktivni WAL čine važeće stanje baze.

