# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


## 23. Administrativne operacije

Checkpoint 1 dodaje ove operacije zajedničkom administrativnom API-ju:

| Metod i putanja | Obavezno ponašanje |
|---|---|
| `POST /admin/v1/storage/flush` | Preuzeti ciljni redni broj mutacije, izvršavati flush po FIFO redosledu dok cilj ne bude objavljen i sačekati završetak. |
| `POST /admin/v1/storage/compact` | Preuzeti i sažeti trenutni objavljeni skup SSTable koji ispunjava uslove, pa sačekati završetak. |
| `GET /admin/v1/storage/status` | Vratiti stanje životnog ciklusa, MemTable, WAL-a, manifesta, SSTable, održavanja i backpressure-a. |
| `POST /admin/v1/storage/stats/reset` | Resetovati testne brojače koje je bezbedno resetovati; nikada ne menjati sadržaj baze. |

Dva `POST` endpoint-a za održavanje prihvataju ili prazno telo ili JSON objekat `{}`. Poštuju `X-Request-Timeout-Ms`. Ručni pozivi održavanja su idempotentni u odnosu na logički sadržaj ključ/vrednost: ponavljanje može ponovo promeniti fizičke fajlove, ali ne sme promeniti ono što vraćaju `GET` ili `SCAN`.

**RECOMMENDED BASELINE** serijalizuje konkurentne pozive održavanja. Tim umesto toga može odbiti konkurentni poziv sa HTTP `409` i kodom `MAINTENANCE_CONFLICT`. Nikada ne sme slučajno izvršavati dva objavljivanja manifesta istovremeno. Ostali otkazi koriste zajednički omotač greške i sledeće kodove:

| HTTP status | Administrativno značenje |
|---:|---|
| `400` | `INVALID_REQUEST` za nevažeće telo ili zaglavlje. |
| `409` | `MAINTENANCE_CONFLICT` samo ako tim dokumentuje odbijanje umesto serijalizacije. |
| `500` | `STORAGE_IO` ili `INTERNAL_ERROR`. |
| `503` | `NODE_NOT_READY` dok oporavak nije završen ili je mehanizam u stanju otkaza. |
| `504` | `DEADLINE_EXCEEDED`; pozivalac mora proveriti status jer prihvaćeni posao održavanja možda ipak završi. |

### 23.1 Tačan ugovor ručnog flush-a

Po dobijanju mesta za održavanje i stabilnog pogleda na mehanizam, flush poziv beleži `targetSequence`, najveći redni broj mutacije tada zastupljen u bilo kom validiranom izvoru mehanizma — uključujući tombstone — ili `0` ako nema nijednog zapisa mutacije. Zatim izvršava FIFO flush operacije dok `flushedThroughSequence` manifesta ne bude najmanje jednak tom cilju:

1. prvo izvršiti flush već nepromenljive generacije;
2. ako ciljni zapisi koji nisu prošli flush ostaju u aktivnoj MemTable, rotirati je i izvršiti flush nastale nepromenljive generacije;
3. ponavljati samo koliko je potrebno da se pokrije preuzeti cilj;
4. vratiti odgovor posle objavljivanja odgovarajućeg manifesta i pogleda tokom rada.

Mutacije prihvaćene posle preuzimanja cilja ne proširuju obavezu ovog poziva. Mogu ostati aktivne ili biti uključene u generaciju koja sadrži i ciljne zapise; zato vraćeni `flushedThroughSequence` može biti veći od `targetSequence`. Ovaj fiksni cilj sprečava da intenzivan upis natera jedan ručni poziv da zauvek juri nove upise.

Uspeh koristi HTTP `200` i tačno ova obavezna polja:

```json
{
  "protocolVersion": 1,
  "status": "OK",
  "operation": "FLUSH",
  "result": "PUBLISHED",
  "targetSequence": 42,
  "publishedTableIds": [11],
  "manifestGeneration": 8,
  "flushedThroughSequence": 47
}
```

`result` je `PUBLISHED` ako je poziv objavio najmanje jedan flush manifest, a `NO_OP` ako je preuzeti cilj već bio pokriven. Za `NO_OP`, `publishedTableIds` je prazan, a generacija je nepromenjena. Lista sadrži svaku tabelu koju je ovaj poziv objavio, po redosledu objavljivanja.

### 23.2 Tačan ugovor ručnog compaction-a

Po dobijanju mesta za održavanje, poziv preuzima ID-jeve svih trenutno objavljenih SSTable koje ispunjavaju uslove za major compaction iz Checkpoint 1. Sa manje od dve ulazne tabele vraća `NO_OP`. U suprotnom sažima taj preuzeti skup, ponovo ga validira, objavljuje jedan zamenski izlaz i čeka odgovarajući pogled tokom rada. Dozvoljeni dizajn sa preklapanjem mora očuvati svaku tabelu objavljenu posle izbora; serijalizovana osnova jednostavno sprečava to preklapanje.

Uspeh koristi HTTP `200` i ova obavezna polja:

```json
{
  "protocolVersion": 1,
  "status": "OK",
  "operation": "COMPACTION",
  "result": "PUBLISHED",
  "inputTableIds": [4, 7],
  "outputTableId": 12,
  "manifestGeneration": 9
}
```

Za `NO_OP`, `inputTableIds` sadrži nijedan ili jedan viđeni ID tabele, `outputTableId` je JSON `null`, a generacija je nepromenjena. Ako implementacija sa preklapanjem otkrije da preuzeti ulaz više ne ispunjava uslove, mora ponoviti pokušaj sa novim izborom unutar roka ili vratiti `MAINTENANCE_CONFLICT`; ne sme objaviti zastarelu zamenu.

## 24. Obavezni status i statistike

`GET /admin/v1/storage/status` vraća jedan interno konzistentan dijagnostički snapshot. Nizovi su uređeni po numeričkom identifikatoru da testovi ne bi zavisili od redosleda listanja sistema fajlova. Obavezni oblik prikazan je ispod; timovi mogu dodavati polja, ali ne smeju preimenovati obavezna polja niti menjati njihove tipove.

```json
{
  "protocolVersion": 1,
  "nodeId": "standalone",
  "lifecycle": "READY",
  "engineMode": "SERVING",
  "writeBackpressure": false,
  "backpressuredWriters": 0,
  "lastFatalError": null,
  "nextSequence": 48,
  "activeMemtable": {
    "generation": 6,
    "walSegmentId": 6,
    "entryCount": 5,
    "logicalBytes": 211,
    "minSequence": 41,
    "maxSequence": 47,
    "rotationRequired": false
  },
  "immutableMemtable": null,
  "walSegments": [
    {
      "segmentId": 6,
      "role": "ACTIVE",
      "minSequence": 41,
      "maxSequence": 47,
      "sizeBytes": 684
    }
  ],
  "manifest": {
    "generation": 8,
    "nextTableId": 12,
    "flushedThroughSequence": 40,
    "sstableCount": 1
  },
  "sstables": [
    {
      "tableId": 11,
      "file": "sst-00000000000000000011.sst",
      "minKey": "alpha",
      "maxKey": "omega",
      "minSequence": 1,
      "maxSequence": 40,
      "entryCount": 31,
      "sizeBytes": 28194
    }
  ],
  "maintenance": {
    "operation": "NONE",
    "phase": "IDLE",
    "targetSequence": null,
    "inputTableIds": []
  },
  "stats": {
    "resetEpoch": 0,
    "walAppendAttempts": 47,
    "walAppendsCompleted": 47,
    "walForceAttempts": 47,
    "walForcesSucceeded": 47,
    "walBytesWritten": 5221,
    "flushAttempts": 3,
    "flushPublications": 3,
    "compactionAttempts": 1,
    "compactionPublications": 1,
    "sstableDataBlocksRead": 12,
    "sstableDataBytesRead": 49152,
    "bloomNegativeSkips": 9,
    "bloomPositiveProbes": 14,
    "rangeScanBlocksRead": 4,
    "orphanFilesRemoved": 1,
    "temporaryFilesRemoved": 2,
    "walRecordsReplayed": 7,
    "walTornTailsTruncated": 1
  }
}
```

Pravila polja:

- `engineMode` je `RECOVERING`, `SERVING`, `BACKPRESSURED` ili `FAILED`; dopunjuje zajednički životni ciklus, a ne zamenjuje ga.
- `lastFatalError` je `null` ili objekat sa string poljima `code` i `message`.
- `nextSequence` je sledeći pozitivan broj koji se može dodeliti, ili `null` samo posle iscrpljivanja rednih brojeva.
- `minSequence` i `maxSequence` su `null` za praznu aktivnu MemTable ili WAL segment.
- svaki MemTable/SSTable `entryCount` uključuje tombstone i prazne vrednosti kao sačuvane zapise; nije broj živih ključeva u celoj bazi.
- `immutableMemtable` je `null` kada ne postoji. Kada postoji, ima `generation`, `entryCount`, `logicalBytes`, `minSequence`, `maxSequence` i `walSegmentIds` (rastuće uređen niz jer oporavak može povezati više segmenata sa jednom rekonstruisanom generacijom).
- WAL `role` je `ACTIVE`, `IMMUTABLE` ili `COVERED_PENDING_DELETE`.
- `maintenance.operation` je `NONE`, `FLUSH` ili `COMPACTION`. Njegov `phase` je jedan od `IDLE`, `CAPTURE`, `WRITE_OUTPUT`, `SYNC_OUTPUT`, `FINALIZE_OUTPUT`, `PUBLISH_MANIFEST`, `RETIRE_INPUTS` ili `CLEANUP`.
- `maintenance.targetSequence` nije null samo za flush; `inputTableIds` nije prazan samo za compaction posle izbora.
- svaki brojač je nenegativan broj događaja tokom rada od pokretanja procesa ili poslednjeg resetovanja. Brojači opisuju stvarne događaje u imenovanoj kategoriji; ne smeju se rekonstruisati iz logova.

Granice uvećavanja brojača takođe su standardizovane:

| Brojač | Granica uvećavanja |
|---|---|
| `walAppendAttempts` | Neposredno pre prvog pokušaja upisa u fajl za jedan okvir mutacije. |
| `walAppendsCompleted` | Nakon što je API fajla prihvatio svaki bajt okvira, pre force poziva. |
| `walForceAttempts` / `walForcesSucceeded` | Neposredno pre jednog WAL force poziva / samo nakon što se taj poziv uspešno završi. |
| `walBytesWritten` | Za pozitivan broj bajtova koji vrati svaki WAL write poziv, uključujući bajtove delimičnog dopisivanja koje kasnije ne uspe. |
| `flushAttempts` / `flushPublications` | Kada jedna nepromenljiva generacija počne pokušaj flush-a / nakon objavljivanja njenog manifesta i pogleda tokom rada. Ručni `NO_OP` ne uvećava nijedan. |
| `compactionAttempts` / `compactionPublications` | Kada izabrani skup od najmanje dva ulaza počne izgradnju izlaza / nakon objavljivanja njegovog zamenskog pogleda. `NO_OP` ne uvećava nijedan. |
| `sstableDataBlocksRead` / `sstableDataBytesRead` | Jednom po logičkom učitavanju bloka podataka iz fajla / za fizičke bajtove pročitane za taj uokvireni blok. Validacija pri pokretanju se računa osim ako su brojači posle nje resetovani. |
| `bloomNegativeSkips` / `bloomPositiveProbes` | Jednom po konsultovanoj SSTable čiji filter kaže sigurno odsutan / možda prisutan. Skeniranja opsega ne konsultuju Bloom filtere. |
| `rangeScanBlocksRead` | Jednom po SSTable bloku podataka učitanom za `SCAN`; uključen je i u `sstableDataBlocksRead`. |
| brojači čišćenja/replay-a/završetaka | Jednom po stvarno uklonjenom fajlu, stvarno ponovo primenjenom važećem zapisu ili stvarno odsečenom WAL završetku — ne samo po otkrivenom. |

Status služi posmatranju: druga operacija može promeniti mehanizam odmah posle snapshot-a. Interno nekonzistentne kombinacije unutar jednog odgovora — na primer, `sstableCount` različit od dužine vraćenog objavljenog niza `sstables` — nisu dozvoljene.

Zajednički endpoint `GET /admin/v1/status` takođe uključuje sažet objekat `standaloneStorage` sa poljima `engineMode`, `manifestGeneration`, `flushedThroughSequence`, `activeWalSegmentId`, `sstableCount` i `writeBackpressure`. Njegov obavezni niz `partitions` sadrži tačno sintetičku particiju `0`, sa epohom `0`, tokom Checkpoint 1. Standalone režim koristi `metadataRevision = 0`, `metadataLeaderId = null` i ulogu `PRIMARY`; to su zamenske vrednosti za API kompatibilnost, a ne minijaturni upravljački sloj.

```json
{
  "protocolVersion": 1,
  "nodeId": "standalone",
  "nodeRole": "STORAGE",
  "lifecycle": "READY",
  "metadataRevision": 0,
  "metadataLeaderId": null,
  "partitions": [
    {
      "partitionId": 0,
      "role": "PRIMARY",
      "epoch": 0,
      "ready": true,
      "lastAcceptedSequence": 47,
      "lastDurableSequence": 47
    }
  ],
  "standaloneStorage": {
    "engineMode": "SERVING",
    "manifestGeneration": 8,
    "flushedThroughSequence": 40,
    "activeWalSegmentId": 6,
    "sstableCount": 1,
    "writeBackpressure": false
  }
}
```

U interno konzistentnom `READY` snapshot-u, `lastAcceptedSequence` je najveći redni broj vidljiv u lokalnom mehanizmu, a `lastDurableSequence` najveći redni broj u važećem WAL zapisu nad kojim je force izvršen ili u objavljenoj SSTable. Obično su jednaki jer vidljivost sledi WAL force. Oba su `0` u novoj praznoj bazi.

### 24.1 Resetovanje brojača

`POST /admin/v1/storage/stats/reset` uspostavlja jednu atomsku granicu resetovanja navedenih brojača i uvećava procesno lokalni `resetEpoch`. Ne resetuje brojeve aktiviranja failpoint-a, ID-jeve fajlova, generaciju manifesta, redni broj mutacije ni sadržaj baze. Operacije posle te granice mogu uvećati brojač pre nego što pozivalac sledeći put pročita status.

Uspeh koristi HTTP `200`:

```json
{
  "protocolVersion": 1,
  "status": "OK",
  "resetEpoch": 3
}
```


## 27. Logovi

Strukturirani logovi moraju uključiti, gde je primenljivo:

- ID čvora;
- stanje životnog ciklusa;
- operaciju i redni broj;
- ID WAL segmenta ili SSTable;
- generaciju manifesta;
- fazu održavanja;
- ime i akciju failpoint-a;
- kategoriju oštećenja i offset u fajlu;
- uzrok greške bez ispisivanja sadržaja vrednosti.

Logovi su dijagnostički dokaz. Testovi prvenstveno moraju proveravati rezultate API-ja, stanje fajlova, status i brojače, umesto osetljivih poruka slobodnog teksta.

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
