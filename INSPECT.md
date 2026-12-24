# INSPECT.md — offline inspector (CP1 odeljak 25, Deo V korak 3)

Alat za pregled manifesta, WAL-a i SSTable fajlova. **Strogo samo za čitanje**: ne pokreće engine, ne uzima `LOCK`,
ne pravi fajl ni direktorijum, ne briše orphan/privremene fajlove, ne odseca WAL i ništa ne normalizuje. Radi nad
volumenom zaustavljene baze i nad kopijom (snapshot) samo za čitanje. Ovo je samo Java ulazna tačka; `./dbctl inspect ...`
je zaseban korak koji će je pozivati.

## Poziv

```
java -cp <classes> dlsm.tools.Inspect manifest [--data-dir <dir>]
java -cp <classes> dlsm.tools.Inspect wal      [--frames]  [--data-dir <dir>]
java -cp <classes> dlsm.tools.Inspect sstable  <table-id-or-file> [--records] [--data-dir <dir>]
```

- `--data-dir` je koren volumena (sadrži `lsm/`); podrazumevano trenutni direktorijum.
- `sstable <x>`: ako su svi znakovi cifre, `x` je ID tabele (`lsm/sst/sst-<20 cifara>.sst`), inače je putanja fajla
  (radi i za orphan tabelu koja nije u manifestu; `--data-dir` tada nije potreban).
- `--frames` (samo `wal`) i `--records` (samo `sstable`) dodaju detaljan spisak; bez njih je polje `frames`/`records` `null`.
- Programski: `dlsm.tools.Inspect.run(String[] args, PrintStream out, PrintStream err)` vraća izlazni kod.

## Izlazni kodovi

| kod | značenje |
|---|---|
| 0 | `VALID` ili `TORN_TAIL` (prepoznat popravljiv prekinuti završetak se prijavljuje, ali se ne odseca; uspešan pregled) |
| 1 | neočekivana I/O greška (opis na stderr, `status: IO_ERROR` na stdout) |
| 2 | pogrešna upotreba komande (uputstvo na stderr, **ništa** na stdout) |
| 3 | oštećenje (`CORRUPT`, neslaganje metapodataka manifesta i tabele, neispravan manifest) |
| 4 | nedostajući traženi objekat (`MISSING`, `MISSING_TABLE`): direktorijum, `MANIFEST.json`, `wal/`, tabela |
| 5 | nepodržana verzija formata (`UNSUPPORTED_VERSION`) |

Kodovi 2, 3, 4 i 5 su međusobno različiti i različiti od nule. Kada postoji više problema, kod određuje prvi problem
u redosledu opisanom uz svaku komandu.

## Opšta pravila izlaza

Tačno jedan JSON dokument na stdout (uvlačenje 2 razmaka, završava se novim redom), fiksan redosled polja, bez
vremena i bez apsolutnih putanja (osim u `error.path` za nedostajući objekat, gde se ponavlja ono što je korisnik
uneo). Nepoznata/nedostupna vrednost je `null`. WAL segmenti i SSTable su uređeni po NUMERIČKOM ID-ju (2 pre 10),
okviri/zapisi po fizičkom položaju, stavke retkog indeksa po ključu. Dva uzastopna pokretanja daju bajt-identičan izlaz.
Ključevi se ispisuju; vrednosti korisnika nikada (samo `valueLength`). Svaki dokument počinje sa
`command`, `status`, `exitCode`.

## `inspect wal`

```
{
  "command": "wal",
  "status": "VALID" | "TORN_TAIL" | "CORRUPT" | "UNSUPPORTED_VERSION" | "MISSING" | "IO_ERROR",
  "exitCode": 0,
  "directory": "lsm/wal",
  "segmentCount": 1,
  "recovery": {
    "outcome": "STARTS" | "FAILS",          // šta bi oporavak uradio nad ovim fajlovima
    "error": null | { "kind", "category", "file", "offset", "reason" },   // prva greška koju bi oporavak prijavio
    "truncatesTail": null | { "file", "atOffset", "bytes" }               // šta bi oporavak odsekao (inspector NE odseca)
  },
  "segments": [ { ...segment... } ]
}
```

Segment (samo konačni `wal-<20 cifara>.log`, isto nabrajanje kao oporavak):

| polje | značenje |
|---|---|
| `file`, `id` | ime fajla i numerički ID |
| `header` | `null` ako je fajl kraći od 24 bajta; inače `magic`, `version`, `segmentId` i `checksum` (`OK` \| `MISMATCH`) zaglavlja |
| `sizeBytes` | veličina fajla |
| `classification` | `VALID` \| `TORN_TAIL` \| `CORRUPT` |
| `recordCount`, `minSequence`, `maxSequence` | važeći okviri (kod `CORRUPT`: važeći okviri PRE oštećenja); min/max su `null` kada ih nema |
| `validLength` | offset do kog je segment važeći (`null` kod `CORRUPT`) |
| `tornTail` | samo kod `TORN_TAIL`: `frameStartOffset` (početak nepotpunog okvira), `eofOffset`, `incompleteBytes`, `cut` (`INSIDE_LENGTH_HEADER` = EOF unutar zaštićenog 8-bajtnog zaglavlja dužine; `INSIDE_FRAME_BODY` = zaštićena dužina važi, okvir prelazi EOF), `declaredFrameLength` (`null` kad se dužina ne može pročitati) |
| `corruption` | samo kod `CORRUPT`: `kind` (`CORRUPTION` \| `UNSUPPORTED_VERSION`), `category` (`FRAMING`, `FORMAT`, `CHECKSUM`, `ORDERING`, `CONSISTENCY`), `file`, `offset` (tačan offset okvira ili 0 za zaglavlje segmenta), `reason` |
| `frames` | samo sa `--frames`: okviri po fizičkom položaju: `offset`, `totalLength`, `sequence`, `kind` (`PUT`\|`DELETE`), `key`, `keyLength`, `valueLength`, `checksum` (`OK` \| `MISMATCH` \| `NOT_VERIFIABLE`), `damaged` |

Klasifikacija je ista kao u oporavku: nepotpun završetak je `TORN_TAIL` samo u poslednjem segmentu koji uopšte ima
sadržaj (pravilo `WalTailRule`); u svakom drugom slučaju je `CORRUPT` sa `category: FRAMING` na početku okvira.
Oštećeni (kompletan) okvir se u `frames` pojavljuje kao poslednji, sa `damaged: true` i sirovim poljima; iza
oštećenja se ništa ne skenira. `status` dokumenta je prvi problem koji bi oporavak prijavio (greške skeniranja po
rastućem ID-ju, pa pogrešno mesto završetka), inače `TORN_TAIL` ako ga ima, inače `VALID`.

## `inspect manifest`

```
{
  "command": "manifest",
  "status": "VALID" | "CORRUPT" | "UNSUPPORTED_VERSION" | "MISSING_TABLE" | "MISSING" | "IO_ERROR",
  "exitCode": 0,
  "file": "MANIFEST.json",
  "sizeBytes": 338,
  "format": "dlsm-manifest",
  "formatVersion": 2,                       // null kada manifest ne može da se parsira
  "checksum": { "status": "OK" | "MISMATCH" | "NOT_APPLICABLE" | "NOT_VERIFIED",
                "algorithm": "CRC32C", "stored": "<8 hex>" | null, "computed": "<8 hex>" | null, "reason": null | "..." },
  "generation", "nextTableId", "flushedThroughSequence", "tableCount",   // null kada se ne parsira
  "tables": [ {...} ] | null,
  "validation": {
    "structure": "OK" | "FAILED",
    "referencedTablesPresent": true | false | null,
    "referencedTablesValid": true | false | null,
    "metadataMatches": true | false | null,
    "valid": true | false,
    "problem": null | { "kind", "category", "field", "table", "reason" }
  }
}
```

**Kontrolna suma manifesta (verzija 2, FORMAT.md):** `checksum.status` je `OK` (rep ispravan i CRC32C tela se slaže) ili
`MISMATCH` (suma se ne slaže, ili rep nedostaje/nije u propisanom obliku u fajlu verzije 2; tada je `problem.category`
`CHECKSUM`, `problem.field` `checksum`, izlazni kod 3). Stanje nema suštinskog značenja samo kod fajla koji suma ne
može da oceni: `NOT_APPLICABLE` za manifest verzije 1 (nema sume; `status: UNSUPPORTED_VERSION`, izlazni kod 5) i
`NOT_VERIFIED` kada fajl nije UTF-8, nije JSON ili ima nepoznatu verziju. `stored` i `computed` su upisana i izračunata
suma (`null` kada se ne mogu odrediti). Provera je ista kao pri pokretanju i vrši se pre tumačenja ijednog polja:
kada je suma `MISMATCH`, `generation`, `nextTableId`, `flushedThroughSequence` i `tables` su `null` jer se ne smatraju
pouzdanim. Kontrolna suma REFERENCIRANE tabele ostaje zasebna (`tables[].checksum`, `problem.category: CHECKSUM`).

Stavka `tables[]` (uređena po numeričkom `tableId`): `tableId`, `file`, `minKey`, `maxKey`, `minSequence`, `maxSequence`,
`entryCount`, `sizeBytes` (iz manifesta), zatim `exists`, `actualSizeBytes`, `status` (`OK` \| `MISSING` \| `CORRUPT` \|
`UNSUPPORTED_VERSION` \| `METADATA_MISMATCH`), `checksum` (`OK` \| `MISMATCH` \| `NOT_VERIFIED` \| `NOT_CHECKED`),
`mismatchedFields` (imena polja manifesta koja se ne slažu sa tabelom), `problem`. Svaka tabela se ispituje do kraja
(isti potpuni validator kao pri pokretanju); pregled se ne prekida na prvoj grešci.

`problem.field` je tačno mesto: `generation`, `nextTableId`, `flushedThroughSequence`, `formatVersion`,
`sstables[i].<polje>` (npr. `sstables[1].minKey`, `sstables[0].entryCount`), a za nedostajuću/neispravnu tabelu
`sstables[i].file`; `null` kada greška nije vezana za jedno polje (npr. nevažeći JSON). `problem.table` je ID tabele.
Kod: neispravan manifest 3; nepodržana verzija 5; nedostajuća tabela 4; oštećena tabela ili neslaganje metapodataka 3;
`exitCode` prati prvi problem po rastućem `tableId`.

## `inspect sstable`

```
{
  "command": "sstable", "status": "VALID" | "CORRUPT" | "UNSUPPORTED_VERSION" | "MISSING" | "IO_ERROR", "exitCode": 0,
  "file", "tableId", "sizeBytes",
  "format": "LSMSST01", "formatVersion": 1,
  "header":  { "magic", "version", "tableId", "checksum" },                 // null ako je fajl kraći od 24 bajta
  "footer":  { "offset", "length", "magic", "version", "tableId", "entryCount", "blockCount",
               "minKey", "maxKey", "minSequence", "maxSequence", "checksum" },   // null dok se footer ne dekodira
  "regions": { "header", "data", "index", "bloom", "footer": { "offset", "length" } },
  "bloom":   { "algorithm": "SHA256_DOUBLE", "algorithmId", "probes", "bitCount", "entryCount", "regionLength" },
  "index":   [ { "firstKey", "offset", "length" } ],                        // po ključu; jedna stavka po bloku
  "checksums": { "header", "footer", "index", "bloom": "OK|MISMATCH|NOT_VERIFIED|NOT_CHECKED",
                 "blocks": { "total", "verified", "status" } },
  "entries": { "total", "puts", "tombstones" } | null,                       // samo kod VALID
  "problem": null | { "kind": "CORRUPTION|UNSUPPORTED_VERSION", "category", "stage", "offset", "reason" },
  "records": null | [ { "offset", "blockOffset", "key", "sequence", "kind", "valueLength", "tombstone" } ]
}
```

- Polja koja validator još nije dekodirao su `null`, a `checksums` pokazuje dokle je stigao: `OK` (prošla), `MISMATCH`
  (otkaz kontrolne sume u toj oblasti), `NOT_VERIFIED` (strukturni otkaz u toj oblasti, nezavisno od sume),
  `NOT_CHECKED` (validator nije stigao dotle). Blokovi se proveravaju redom i pregled staje na prvom oštećenom bloku;
  `problem.stage` je `header`, `footer`, `regions`, `index`, `bloom`, `index-layout`, `block@<offset>` ili `statistics`,
  a `problem.offset` je tačan offset oštećenog bloka/oblasti (`null` kada otkaz nije vezan za jedan offset).
- `records[]` (samo sa `--records`) su po fizičkom položaju. `offset` je početak zapisa u fajlu, `blockOffset` početak
  njegovog bloka. **Tombstone i prazna vrednost su različiti:** tombstone je `kind: DELETE`, `tombstone: true`,
  `valueLength: 0`; prazna vrednost je `kind: PUT`, `tombstone: false`, `valueLength: 0`. Kod oštećenja `records`
  sadrži zapise blokova koji su prošli proveru.
- Odgovor na pitanje „koji blok pokriva početni ključ K i sledećih N živih ključeva“ izvodi se iz izlaza:
  kandidat blok je stavka `index` sa najvećim `firstKey <= K`; blokovi su skup `blockOffset` zapisa od K nadalje dok se ne
  prebroji N zapisa sa `kind: PUT`.

## Primeri (stvarni izlazi)

Volumen: `put alpha, beta(prazna vrednost), gamma; flush; delete alpha; put delta`.

`inspect wal --frames` (kod 0, skraćeno na prvi okvir):

```
{ "command": "wal", "status": "VALID", "exitCode": 0, "directory": "lsm/wal", "segmentCount": 1,
  "recovery": { "outcome": "STARTS", "error": null, "truncatesTail": null },
  "segments": [ { "file": "wal-00000000000000000002.log", "id": 2, "sizeBytes": 98, "classification": "VALID",
      "recordCount": 2, "minSequence": 4, "maxSequence": 5, "validLength": 98,
      "frames": [ { "offset": 24, "totalLength": 35, "sequence": 4, "kind": "DELETE", "key": "alpha",
                    "keyLength": 5, "valueLength": 0, "checksum": "OK", "damaged": false }, ... ] } ] }
```

Isti volumen sa 5 dopisanih bajtova prefiksa okvira (kod 0, WAL ostaje 103 bajta):

```
"status": "TORN_TAIL", "exitCode": 0,
"recovery": { "outcome": "STARTS", "error": null, "truncatesTail": { "file": "wal-00000000000000000002.log", "atOffset": 98, "bytes": 5 } },
"classification": "TORN_TAIL",
"tornTail": { "frameStartOffset": 98, "eofOffset": 103, "incompleteBytes": 5, "cut": "INSIDE_LENGTH_HEADER", "declaredFrameLength": null }
```

Izmenjen bajt u drugom okviru (kod 3):

```
"status": "CORRUPT", "exitCode": 3,
"corruption": { "kind": "CORRUPTION", "category": "FORMAT", "file": "wal-00000000000000000002.log", "offset": 59,
                "reason": "reserved record byte is not zero" }
```

Obrisana referencirana tabela (kod 4):

```
"status": "MISSING_TABLE", "exitCode": 4,
"validation": { "structure": "OK", "referencedTablesPresent": false, "referencedTablesValid": true, "metadataMatches": true,
  "valid": false, "problem": { "kind": "MISSING_TABLE", "category": "MANIFEST_REFERENCE", "field": "sstables[0].file",
  "table": 1, "reason": "referenced SSTable is missing: sst-00000000000000000001.sst" } }
```

`inspect sstable 1 --records` (kod 0, zapisi): `alpha seq 1 PUT valueLength 3`, `beta seq 2 PUT valueLength 0`
(prazna vrednost), `gamma seq 3 PUT valueLength 5`; `bloom: SHA256_DOUBLE, probes 7, bitCount 64`; `regions.data = 24+79`.

Pogrešna upotreba (kod 2, stdout prazan, stderr):

```
inspect: unknown command frobnicate
usage: ...
```
