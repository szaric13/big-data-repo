# FORMAT.md — binarni format trajnih fajlova

Odeljci 14, 15 i 16.3 specifikacije zahtevaju da svaki tim dostavi tačan izabrani format. Ovaj projekat
usvaja **RECOMMENDED BASELINE iz odeljka 16.3.1 bez izmena**.

## Zajednička pravila (odeljak 15)

- Svi celi brojevi su **big-endian**. `u16` i `u32` su nenegativni bitovski obrasci u 2 odnosno 4 bajta.
- Kontrolna suma je **CRC32C** (`java.util.zip.CRC32C`), sačuvana kao `u32`.
- Redni brojevi i ID-jevi segmenata su pozitivni 64-bitni označeni brojevi (`1..2^63-1`).
- Svako polje promenljive dužine ima ograničenu dužinu koja se proverava PRE dodele memorije ili čitanja tela.
- Reader odbija nepodržane verzije i nikad ne veruje dužini van stvarnog fajla.
- Fajl se može pregledati bez servera baze: `WalSegmentScanner` ne zavisi od `Engine`-a.

## Imena i raspored (odeljak 14)

```text
<dataDir>/LOCK
<dataDir>/node.json                    {"formatVersion":1,"nodeId":"..."}
<dataDir>/lsm/MANIFEST.json            početni prazan manifest generacije 0 (upravljanje: Deo IV)
<dataDir>/lsm/wal/wal-<20 cifara>.log  konačni WAL segment
<dataDir>/lsm/sst/                     (prazno u ovom koraku)
<dataDir>/lsm/tmp/wal-<20 cifara>.<jedinstveno>.tmp   privremeni fajl pri stvaranju segmenta
```

ID segmenta je decimalan, 20 cifara, dopunjen nulama sleva. Ime mora odgovarati ID-ju u zaglavlju.
Sledeći ID: `max(1, 1 + najveći sintaksno važeći ID u wal/ ili tmp/)`, izračunat pri pokretanju PRE čišćenja `tmp/`.

## Zaglavlje WAL segmenta — 24 bajta (odeljak 16.2)

| Offset | Veličina | Polje | Validacija |
|---:|---:|---|---|
| 0 | 8 | ASCII `LSMWAL01` | tačno poklapanje |
| 8 | 2 | verzija formata fajla = `1` (`u16`) | svaka druga vrednost se odbija |
| 10 | 2 | rezervisano = `0` | različito od 0 se odbija |
| 12 | 8 | ID segmenta (pozitivan) | mora biti jednak ID-ju iz imena fajla |
| 20 | 4 | CRC32C bajtova `0..19` | mora se poklapati |

## Okvir WAL zapisa — `30 + k + v` bajtova (odeljak 16.3)

`k` = dužina ključa, `v` = dužina vrednosti.

| Offset | Veličina | Polje | Validacija |
|---:|---:|---|---|
| 0 | 4 | `totalFrameLength` (`u32`) | `31 ≤ total ≤ 262302`, tačno `30 + k + v` |
| 4 | 4 | `totalFrameLength XOR 0xFFFFFFFF` | mora se poklapati (zaštita dužine) |
| 8 | 2 | verzija zapisa = `1` | druga vrednost = oštećenje |
| 10 | 1 | vrsta: `1` = PUT, `2` = DELETE | druga vrednost = oštećenje |
| 11 | 1 | rezervisano = `0` | različito od 0 = oštećenje |
| 12 | 8 | redni broj (pozitivan) | strogo rastući kroz ceo WAL u redosledu skeniranja |
| 20 | 2 | `k` | `1..128`, bajtovi ključa iz `[A-Za-z0-9._~-]` |
| 22 | 4 | `v` | `0..262144`; za DELETE tačno `0` |
| 26 | k | bajtovi ključa (ASCII) | |
| 26+k | v | bajtovi vrednosti | prazan PUT ima 0 bajtova |
| 26+k+v | 4 | CRC32C | pokriva bajtove `8 .. 25+k+v` |

### TEAM CHOICE iz odeljka 16.3: pokrivenost kontrolne sume

CRC32C pokriva **verziju zapisa, vrstu, rezervisani bajt, redni broj, obe dužine, ključ i vrednost**
(bajtovi `8..25+k+v`). **Ne pokriva** prefiks dužine (bajtovi `0..7`): njega štiti bitovski komplement.
Time je dužina zaštićena i kada je okvir poslednji, a kontrola oštećenja ne zavisi od pročitanog tela.

### Redosled provera dekodera (odeljak 16.3.1, 16.4)

1. Preostalo bajtova do EOF < 8 → **nepotpun završetak** (EOF preseca zaštićeno zaglavlje).
2. Komplement ≠ `~total` → **oštećenje** (i kada je okvir poslednji).
3. `total` van `[31, 262302]` → **oštećenje** (nema ograničenog deklarisanog okvira, pa nema „nepotpunog“).
4. `total` > preostalo do EOF → **nepotpun završetak** (važeće zaštićeno zaglavlje, ograničen okvir prelazi EOF).
5. Tek sada se čita ceo okvir i proverava: verzija, vrsta, rezervisano, redni broj, `k`, `v`, `total == 30+k+v`,
   bajtovi ključa; na kraju CRC. Svaki neuspeh = **oštećenje**.

Nepotpun završetak se odseca (i fajl se fizički skraćuje i forsira) samo iz poslednjeg segmenta koji uopšte ima sadržaj.
Sve ostalo prekida pokretanje (`WalCorruptionException`); nijedan bajt iza oštećenog okvira se ne preskače.

## Brojači (odeljak 16.5)

Pokušaji dopisivanja, završena dopisivanja, pokušaji force-a, uspešni force-ovi, upisani bajtovi **okvira zapisa**
(bez 24 bajta zaglavlja), zapisi ponovo primenjeni pri oporavku, odsečeni prekinuti završeci.

## Primer WAL zapisa (bajtovi, hex)

`PUT(alpha, "A")` sa rednim brojem 1 u segmentu 1 (generisano iz koda, `WalFormat.encodeFrame` / `encodeHeader`):

```text
zaglavlje segmenta (24 B):
4c 53 4d 57 41 4c 30 31  00 01  00 00  00 00 00 00 00 00 00 01  e8 56 78 a9
 L  S  M  W  A  L  0  1  ver=1  rsv   segmentId=1               CRC32C(0..19)

okvir (36 B = 30 + k(5) + v(1)):
00 00 00 24  ff ff ff db  00 01  01  00  00 00 00 00 00 00 00 01  00 05  00 00 00 01  61 6c 70 68 61  41  f2 20 f3 d8
 totalLen=36  ~totalLen   ver=1 PUT rsv  sequence=1               k=5    v=1          "alpha"        "A"  CRC32C(8..)
```

## SSTable (odeljak 17)

Svi celi brojevi su big-endian, kontrolna suma je CRC32C. Fajl je tačno popločan oblastima, bez rupa i preklapanja:

```text
zaglavlje (24) | blokovi podataka | retki indeks | Bloom oblast | footer (360)
```

### Zaglavlje (24 B, odeljak 17.2)

| Offset | Veličina | Polje | Validacija |
|---:|---:|---|---|
| 0 | 8 | magic `LSMSST01` | tačno poklapanje |
| 8 | 2 | verzija formata `1` | odbiti ostalo |
| 10 | 2 | rezervisano `0` | odbiti ≠ 0 |
| 12 | 8 | `tableId` > 0 | mora se poklapati sa imenom fajla i manifestom |
| 20 | 4 | CRC32C bajtova `0..19` | |

### Blok podataka (odeljak 17.3)

`u32 payloadLength | u32 entryCount | zapisi | u32 CRC32C(prva dva polja + zapisi)`; ukupno `12 + payloadLength`.
Zapis: `u8 kind (1=PUT, 2=DELETE) | u64 sequence (>0) | u16 keyLen (1..128) | u32 valueLen (0..262144; DELETE: 0) | ključ | vrednost`
(15 fiksnih bajtova). Ključevi u bloku su strogo rastući. Cilj je 4096 B sadržaja: zapis koji bi premašio cilj u
neprazan blok zatvara taj blok; veći pojedinačan zapis dobija sopstveni blok. Dužina bloka se proverava (min 28,
max `12 + max(4096, 15 + 128 + 262144)`) **pre** alokacije; CRC se proverava pre parsiranja zapisa.

### Retki indeks (odeljak 17.4)

`u32 blockCount | stavke | u32 CRC32C`; stavka je `u16 keyLen | u64 offset | u32 length | prvi ključ bloka`.
Jedna stavka po bloku, ne po ključu. Učitava se u memoriju pri otvaranju. Reader proverava da svaka stavka pokazuje
tačno na blok čiji je prvi ključ taj ključ.

### Bloom oblast (odeljak 17.5)

`u16 hashAlgorithm=1 | u16 probes=7 | u64 bitCount | u64 entryCount | bitovi | u32 CRC32C(svi prethodni bajtovi)`.
`bitCount = 8 * ceil(max(64, 10n) / 8)`. Heš: SHA-256 ključa (ASCII); `h1` = bajtovi 0..7, `h2` = bajtovi 8..15
(big-endian `long`), `h2 |= 1`; proba `i`: `Long.remainderUnsigned(h1 + i*h2, bitCount)`. Bit `p` je bit `p & 7`
(od najmanje značajnog) bajta `p >>> 3`. Sadrži sve ključeve, uključujući tombstone.

### Footer (360 B, odeljak 17.2)

| Offset | Veličina | Polje |
|---:|---:|---|
| 0 | 8 | magic `LSMSFT01` |
| 8 / 10 | 2 / 2 | verzija `1` / rezervisano `0` |
| 12 | 8 | `tableId` |
| 20, 28 | 8, 8 | `dataOffset`, `dataLength` |
| 36, 44 | 8, 8 | `indexOffset`, `indexLength` |
| 52, 60 | 8, 8 | `bloomOffset`, `bloomLength` |
| 68 | 8 | `entryCount` (fizički zapisi, uključujući tombstone) |
| 76 | 4 | `blockCount` |
| 80, 88 | 8, 8 | `minSequence`, `maxSequence` |
| 96, 98 | 2, 2 | dužina `minKey`, `maxKey` |
| 100 | 128 | `minKey` (ASCII, dopunjen nulama) |
| 228 | 128 | `maxKey` (ASCII, dopunjen nulama) |
| 356 | 4 | CRC32C bajtova `0..355` |

Footer se čita jednim ograničenim čitanjem sa kraja fajla. Reader pri otvaranju strimuje ceo fajl i odbija: pogrešan
magic/verziju/CRC, oblasti van fajla ili koje se preklapaju ili ostavljaju rupu, blok sa lošim CRC-om ili
neuređenim ključevima, indeks koji ne pokazuje na stvarne blokove, statistike footera koje protivreče podacima i
Bloom filter koji bi dao lažno negativan odgovor za neki sačuvan ključ.

### Primer: `alpha@1 = "A"` i `beta@2 = DELETE` (495 B, generisano iz koda)

```text
zaglavlje  4c 53 4d 53 53 54 30 31 00 01 00 00 00 00 00 00 00 00 00 01 33 3e af bb
blok (52)  00 00 00 28 00 00 00 02
           01 00 00 00 00 00 00 00 01 00 05 00 00 00 01 61 6c 70 68 61 41        <- PUT alpha@1 "A"
           02 00 00 00 00 00 00 00 02 00 04 00 00 00 00 62 65 74 61              <- DELETE beta@2
           f3 ae 8d 4d
indeks(27) 00 00 00 01  00 05 00 00 00 00 00 00 00 18 00 00 00 34  61 6c 70 68 61  43 44 31 bd
bloom (32) 00 01 00 07 00 00 00 00 00 00 00 40 00 00 00 00 00 00 00 02
           08 08 05 60 20 16 c0 81  4f c8 a4 f2
footer     dataOffset=24 dataLength=52 indexOffset=76 indexLength=27 bloomOffset=103 bloomLength=32 entryCount=2
           blockCount=1 minSeq=1 maxSeq=2 minKey="alpha" maxKey="beta"
```

## MANIFEST.json (odeljak 18)

UTF-8 JSON, kompletan snapshot (ne istorija). **`formatVersion` je 2** i manifest nosi CRC32C kontrolnu sumu
(odluka tima, nije u specifikaciji; razlog: promenjena cifra u `flushedThroughSequence` koja ostane važeći JSON bi
tiho preskočila WAL zapise, protivno I7). Obavezna polja: `formatVersion` (2), `generation` (≥ 0, raste za tačno 1 pri
svakom objavljivanju), `nextTableId` (> svaki `tableId`), `flushedThroughSequence` (≥ 0; vrednost > 0 bez ijedne tabele se odbija; `maxSequence` nijedne tabele ne sme je premašiti), `sstables[]` sa
`tableId`, `file` (kanonsko `sst-<20 cifara>.sst`), `minKey`, `maxKey` (1..128 vidljivih ASCII znakova; specifikacija
u primeru koristi `:`), `minSequence`, `maxSequence`, `entryCount`, `sizeBytes`, i POSLEDNJE polje `checksum`.
Dodatna polja su dozvoljena i ignorišu se (ali ih suma pokriva, vidi dole).

### Kontrolna suma manifesta (verzija 2)

Fajl je tačno `TELO` + `REP`:

- `TELO`: sve do (i uključujući) `",\n"` posle niza `sstables` (`  ],\n` ili `  "sstables": [],\n`).
- `REP` (fiksne dužine, 27 B): `  "checksum": "xxxxxxxx"\n}\n`, gde je `xxxxxxxx` osam MALIH heksadecimalnih cifara.
- `xxxxxxxx` = CRC32C (`java.util.zip.CRC32C`, Castagnoli) **svih bajtova TELA, bajt po bajt**, kako stoje u fajlu.

**Šta suma pokriva i zašto tako:** pokriva SVAKI bajt fajla ispred poslednjeg reda, pa tako i razmake, redosled polja i
nepoznata dodatna polja. Odluka: izmena BILO KOG bajta tela, uključujući „nepovezan“ razmak ili promenu redosleda
polja koja ostaje važeći JSON, daje `MISMATCH`. Manifest piše samo mašina (`toJson`, deterministički), pa dozvoljena
varijacija ne postoji, a bajt-tačna suma nema rupu koju bi imala suma nad kanonskom ponovnom serijalizacijom (npr. dodato
polje koje serijalizacija ne zna). Izmena same sume (ili njenog reda) takođe se otkriva: rep mora tačno odgovarati
obliku, inače je manifest odbijen.

**Redosled provere (pre nego što se ijedno polje smatra pouzdanim):**

1. Poslednjih 27 bajtova mora biti ispravan `REP` (prefiks, 8 malih hex cifara, sufiks). Ako jeste, CRC32C bajtova
   ispred njega mora biti jednak upisanoj sumi; inače `CHECKSUM` (`problem.field = "checksum"`). JSON se tada još
   NE tumači.
2. Tek kad se suma slaže, tekst se parsira i primenjuju se postojeće provere (polja, granice, high-water, tabele).
   Ako je `formatVersion` pri tome različit od 2, to je `UNSUPPORTED_VERSION`.
3. Fajl BEZ ispravnog repa: ako je JSON sa `formatVersion` 1, to je `UNSUPPORTED_VERSION` (bez migracije, bez
   pokušaja čitanja); ako je JSON sa `formatVersion` 2, rep je izgubljen ili oštećen pa je to `CHECKSUM`
   (`field = "checksum"`); ostalo (nije UTF-8, nije JSON, nepoznata verzija) zadržava postojeće kategorije
   (`MANIFEST_INVALID`, odnosno `UNSUPPORTED_VERSION`). Verzija se u ovoj grani čita samo da bi se izabrala kategorija
   greške, nikad da bi se nešto prihvatilo.

Otkaz sume pri pokretanju vodi u `FAILED` sa dijagnostikom (`category: CHECKSUM`, `file: MANIFEST.json`).

Objavljivanje: `tmp/MANIFEST-<generation>.tmp` (sa sumom) → force fajla → `ATOMIC_MOVE + REPLACE_EXISTING` →
force `lsm/` → zamena pogleda u memoriji. Kandidat se pre bilo kog preimenovanja ponovo učitava istim kodom (uključujući
sumu). Ako atomsko preimenovanje nije podržano, objavljivanje ne uspeva (nema kopiranja ni zamene koja nije atomska).
Početni manifest generacije 0 koristi isti `toJson` (dakle i sumu) i UUID ime privremenog fajla.

Primer (prazan manifest generacije 0):

```json
{
  "formatVersion": 2,
  "generation": 0,
  "nextTableId": 1,
  "flushedThroughSequence": 0,
  "sstables": [],
  "checksum": "<8 hex>"
}
```

Verzija 1 (bez sume) se NE čita i ne migrira: `UNSUPPORTED_VERSION`.
