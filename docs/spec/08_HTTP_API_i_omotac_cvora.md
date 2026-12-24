# Poslednji deo CP1: omotač čvora, HTTP API i kontrolna suma manifesta — izvodi iz specifikacije

Ovaj fajl sadrži samo odeljke koji su potrebni za HTTP/omotač čvora (izvodi iz Project_Info i CP1) i invarijante I1-I9.
Odeljak o kontrolnoj sumi manifesta NIJE u specifikaciji; to je odluka tima (vidi prompt).


## Izvod: CP1 odeljak 3 (obavezni profil izvršavanja)


Checkpoint 1 pokreće se kroz Docker Compose profil `standalone`, definisan u dokumentu File 01, odeljak 16.4.

- Pokreće se jedan proces baze.
- Njegov trajni direktorijum montiran je na `/var/lib/dlsm`.
- Javni i administrativni HTTP interfejsi prate zajednički API projekta.
- Nema Raft procesa, rutera particija, protokola replika ni distribuiranih metapodataka.
- Svi važeći ključevi pripadaju lokalnom mehanizmu.
- Test može da zaustavi proces signalom `SIGKILL` i pokrene nov proces nad istim volumenom.

Uredno gašenje mora da radi, ali ono nije mehanizam za obezbeđivanje trajnosti. Testovi će prvenstveno koristiti nagli prekid.

Granica trajnosti koja se ocenjuje jeste ugovor operativnog sistema o trajnom skladištenju, dostupan kroz obavezne force/sync pozive na montiranom lokalnom sistemu fajlova. Nestanak napajanja hosta nakon što uređaj netačno prijavi uspešan flush, neispravan firmware skladišta i gubitak celog volumena ostaju van podržanog modela otkaza.



## Izvod: Project_Info odeljak 15 (interfejsi i portovi)

## 15. Interfejsi i Docker topologija

### Objašnjenje za učenje

Projekat ima različite ulaze za različite poslove. Javni klijenti ne treba da aktiviraju otkaze, a testni endpoint ne treba da postane skriveni drugi put do podataka. Razdvajanje tih ulaza olakšava razumevanje i dizajna i odbrane.

| Interfejs | Port ili komanda | Koristi se za | Ne sme se koristiti za |
|---|---|---|---|
| Javni klijentski API | `8080` | `PUT`, `GET`, `DELETE` i `SCAN` | Uvid u interno stanje ili kontrolu otkaza |
| Peer/data API | `8081` | Usmeravanje, replikaciju, catch-up, zahteve unutar particije i HTTP servis metapodataka | Prečice za javne klijente ili privatni Raft saobraćaj |
| Admin/test API | `8082` | Proveru rada i spremnosti, status, failpoint-e, mrežna pravila i kontrole specifične za checkpoint | Uobičajeni saobraćaj korisničkih podataka |

## Izvod: Project_Info odeljak 16.4 i 16.6 (standalone i testni režim)

### 16.4 Standalone režim

Kontrolna tačka 1 pokreće jedan servis `standalone` sa jednim trajnim volumenom, bez Raft grupe metapodataka i bez replikacije podataka. Mora koristiti isti kod lokalnog mehanizma koji će kasnije biti ugrađen u svaku repliku particije.

Samo radi kompatibilnosti zajedničkog API-ja, standalone zahtevi prijavljuju veštačke vrednosti `partitionId=0` i `epoch=0`. Standalone scan prijavljuje tu jednu veštačku particiju. Ove vrednosti ne znače da je kontrolna tačka 1 implementirala particionisanje ili izabrala primarnu repliku.


### 16.6 Testni režim

Failpoint-i, deterministička mrežna pravila i administrativne kontrole koje menjaju stanje omogućeni su samo uz `TEST_MODE=true`. Pri ocenjivanju testni režim je uključen. Ponašanje produkcionog koda nikada ne sme zavisiti od prepoznavanja poznatog ID-ja testnog scenarija.


## 17. Portovi i zajednička pravila zahteva

### 17.1 Interni portovi

| Port | Protokol | Uloga |
|---:|---|---|
| `8080` | HTTP/1.1 sa UTF-8 JSON-om | Javni API na standalone i skladišnim čvorovima |
| `8081` | HTTP/1.1 sa UTF-8 JSON-om | Peer/data RPC koji studenti implementiraju i HTTP servis metapodataka |
| `8082` | HTTP/1.1 sa UTF-8 JSON-om | Provera rada i spremnosti, status, kontrola pregleda, failpoint-i i mrežna pravila |
| `8083` | Specifičan za Raft biblioteku | Privatni Raft transport metapodataka |

Ocenjuju se samo interni nazivi servisa i portovi. Preslikavanje portova na računar domaćina tim prilagođava svojim potrebama. Kontejner poziva `http://standalone:8080`, čak i ako razvojni laptop preslikava taj servis na `localhost:18080`.

### 17.2 Identifikator zahteva

Svaki javni zahtev sadrži:

`X-Request-Id: <identifier>`

Identifikator sadrži 1–64 znaka iz skupa `[A-Za-z0-9._:-]`. Vraća se u odgovoru i prosleđuje kroz usmeravanje, replikaciju, dnevnike, tragove i failpoint filtere.

ID zahteva služi za povezivanje događaja, a ne kao obećanje izvršavanja tačno jednom (exactly-once). Replikacioni protokol definiše sopstveni identitet operacije; neizvesnost pri ponavljanju zahteva ne rešava se poređenjem samo `X-Request-Id`.

### 17.3 Relativni timeout

Klijent može poslati:

`X-Request-Timeout-Ms: <100..10000>`

Podrazumevana vrednost je `5000` milisekundi. Vrednost predstavlja relativno trajanje mereno monotonim časovnikom. Svako prosleđivanje i ponavljanje troši prvobitni vremenski budžet; ne sme ponovo da postavi rok. Istek roka može ostaviti klijentski ishod mutacije nepoznatim.

### 17.4 Pravila sadržaja

- JSON koristi UTF-8.
- Nepoznata polja mogu se ignorisati radi kompatibilnosti sa budućim proširenjima.
- Nedostajuća obavezna polja, nevažeći ključevi, nevažeći Base64 i vrednosti van opsega vraćaju `400` bez promene logičkog stanja ili stanja protokola.
- Odgovori ne smeju otkrivati tragove steka (stack traces) ili apsolutne putanje računara domaćina.
- Javni odgovori sadrže `Cache-Control: no-store`.
- TLS, autentikacija i kompresija van su obima unutar izolovane mreže predmeta.


## 18. Ključ, vrednost, uređivanje i javni API

### 18.1 Ključevi i vrednosti

| Stavka | Tačno zajedničko pravilo |
|---|---|
| Dužina ključa | 1–128 ASCII znakova |
| Skup znakova ključa | `[A-Za-z0-9._~-]` |
| Poređenje ključeva | Leksikografsko poređenje ASCII bajtova kao neoznačenih vrednosti, uz razlikovanje velikih i malih slova |
| Značenje vrednosti | Bajtovi čiji sadržaj baza ne tumači; prazan niz bajtova je važeći i razlikuje se od odsustva |
| Najveća vrednost | 262 144 dekodirana bajta (256 KiB) |
| JSON prikaz | Standardni Base64 sa dopunom; jedan bajt `A` je `"QQ=="`, a prazan niz bajtova je `""` |

Unicode normalizacija se ne izvršava. `null` nije drugi način zapisivanja prazne vrednosti.

`SCAN` koristi poluotvoreni interval `[startKey,endKey)`. Obe granice moraju biti važeće, `startKey` mora u poređenju biti strogo manji od `endKey`, a `limit` je obavezan i mora biti u opsegu `1..1000`. Paginacija je van obima.

### 18.2 Gde je API dostupan

Sve javne rute dostupne su na `standalone:8080` u kontrolnoj tački 1 i na svakom `storage-N:8080` u klasterskom režimu. Primeri u nastavku prikazuju klasterski kontekst. U standalone režimu koristite `partitionId=0` i `epoch=0` kad god je taj veštački kontekst poznat, uključujući `NOT_FOUND` za važeći ključ.

### 18.3 PUT

```http
PUT /v1/kv/{key}
Content-Type: application/json
X-Request-Id: put-001

{"value":"SGVsbG8="}
```

Uspešan HTTP `200` odgovor sadrži zajednička polja:

```json
{
  "status": "OK",
  "requestId": "put-001",
  "partitionId": 7,
  "epoch": 3
}
```

Uspeh je dozvoljen tek kada su ispunjeni uslovi trajnosti i nadležnosti odgovarajuće kontrolne tačke.

### 18.4 GET

```http
GET /v1/kv/{key}
X-Request-Id: get-001
```

```json
{
  "status": "OK",
  "requestId": "get-001",
  "key": "alpha",
  "value": "SGVsbG8=",
  "partitionId": 7,
  "epoch": 3
}
```

Ključ koji ne postoji ili je označen tombstone zapisom vraća HTTP `404` sa kodom `NOT_FOUND`. Prazna vrednost vraća HTTP `200` sa `"value":""`.

### 18.5 DELETE

```http
DELETE /v1/kv/{key}
X-Request-Id: delete-001
```

Uspešno brisanje koristi isti zajednički format uspešnog odgovora kao `PUT`. Brisanje nepostojećeg ključa je uspešno i ipak stvara dokaz o redosledu potreban da spreči ponovno pojavljivanje starije vrednosti.

### 18.6 SCAN

```http
GET /v1/scan?start=alpha&end=omega&limit=100
X-Request-Id: scan-001
```

```json
{
  "status": "OK",
  "requestId": "scan-001",
  "items": [
    {"key":"alpha","value":"QQ=="},
    {"key":"beta","value":"Qg=="}
  ],
  "count": 2,
  "observedPartitions": [
    {"partitionId":0,"epoch":1},
    {"partitionId":1,"epoch":1}
  ]
}
```

Standalone režim prijavljuje jednu opaženu veštačku particiju `(0,0)`. Klasterski režim prijavljuje tačno jednu proverenu stavku za svaku od 16 logičkih particija. Stavke su globalno sortirane, bez duplikata i bez ključeva obrisanih tombstone zapisima, a limit se primenjuje tek posle spajanja.

Uspešan odgovor je po principu sve ili ništa (all-or-nothing). Ako jedna potrebna particija nedostaje, nije važeća, zastarela je za zabeleženi pokušaj ili kasni preko prvobitnog roka, zahtev vraća grešku bez delimičnog niza `items`. Kontrolna tačka 3 određuje tačan postupak ponavljanja celog pokušaja i provere nadležnosti pri čitanju.

### 18.7 Omotač greške

Svaka greška, uključujući `NOT_FOUND`, koristi ovaj zajednički format:

```json
{
  "status": "ERROR",
  "code": "NO_QUORUM",
  "message": "A data quorum is not currently available.",
  "requestId": "put-001",
  "retryable": true,
  "partitionId": 7,
  "epoch": 3
}
```

`partitionId` i `epoch` izostavljaju se samo kada nisu poznati. Kontrolne tačke proširuju skup kodova, ali ne uvode drugi omotač.

| HTTP status | Zajednički kodovi |
|---:|---|
| `400` | `INVALID_REQUEST`, `VALUE_TOO_LARGE` |
| `404` | `NOT_FOUND` |
| `409` | `STALE_EPOCH`, `NOT_PRIMARY` kada bezbedno interno osvežavanje/ponavljanje ne može da se završi |
| `500` | `STORAGE_IO`, `INTERNAL_ERROR` |
| `503` | `NODE_NOT_READY`, `METADATA_UNAVAILABLE`, `NO_QUORUM`, `PARTITION_UNAVAILABLE`, `REPLICA_RECOVERING` |
| `504` | `DEADLINE_EXCEEDED` |

Ulazni čvor obično interno obrađuje `NOT_PRIMARY` i `STALE_EPOCH` osvežavanjem potvrđenih metapodataka i ponavljanjem u okviru prvobitnog roka. Nijedna grana obrade greške ne sme da izmisli uspeh.


## 20. Provera rada, status i strukturirani dnevnici

### Objašnjenje za učenje

„Proces ima socket koji prihvata veze“ i „čvor sme bezbedno da obavlja svoju ulogu“ različite su tvrdnje. Provera da li proces radi (liveness) odgovara na prvo pitanje; provera spremnosti (readiness) na drugo. Testovi periodično proveravaju vidljivo stanje uz rok, umesto da samo sačekaju i nadaju se.

### 20.1 Endpoint-i za proveru rada i spremnosti

`GET /health/live` na portu `8082` vraća `200` kada proces i administrativni server rade. Proces može biti živ dok se oporavlja ili čeka metapodatke.

`GET /health/ready` vraća `200` tek kada su završeni obavezni lokalni oporavak i preduslovi za ulogu. U suprotnom vraća `503` sa trenutnim stanjem životnog ciklusa.

Zajednička stanja životnog ciklusa su:

`STARTING`, `RECOVERING`, `JOINING`, `READY`, `DEGRADED`, `FAILED`, `STOPPING`.

Checkpoint dokumenti dodaju preciznija stanja particije, održavanja, oporavka i nadležnosti. Ta proširenja nisu druga imena za `READY`: replika može biti živa dok joj je zabranjeno da se računa u kvorum.

### 20.2 Zajednički status

`GET /admin/v1/status` na portu `8082` vraća snimak stanja nezavisan od programskog jezika. Skladišni čvor prijavljuje najmanje verziju protokola, identitet čvora, ulogu, životni ciklus, reviziju/lidera metapodataka kada su poznati, a za svaku particiju ulogu, epohu, spremnost i trajno zabeležen napredak zahtevan kontrolnom tačkom. Čvor metapodataka prijavljuje najmanje identitet, životni ciklus, Raft ulogu/term, indeks potvrđivanja (commit index), indeks poslednje primene (last applied index), lidera i reviziju metapodataka.

Status je dokaz za dijagnostiku, a ne alternativni protokol. Klijent ne sme iz jednog dijagnostičkog odgovora da zaključi ko je nadležan kada kontrolna tačka zahteva čitanje potvrđenog stanja, sertifikat ili barrier proveru.

`GET /admin/v1/metadata` vraća trenutni pogled čvora na metapodatke sa skupovima replika particija, primarnim replikama, epohama i revizijom i navodi da li potiče iz linearizabilnog čitanja sa lidera ili samo iz lokalno primenjenog pogleda.

Kontrolna tačka 1 dodaje tačan endpoint za status skladištenja i brojače. Kontrolne tačke 2 i 3 proširuju zajednički status dokazima o replikaciji, oporavku, fencing-u, catch-up-u i nadležnosti.

### 20.3 Dnevnici u formatu JSON Lines

Svaki servis ispisuje jedan JSON objekat po redu na standardni izlaz. Svaki događaj sadrži najmanje:

- dijagnostički `timestamp`, `level`, stabilan simbolički `event` i `nodeId`;
- `requestId` za klijentsku operaciju;
- `partitionId`, `epoch` i redni broj operacije kada su poznati;
- `peerId` i `messageId` za komunikaciju između čvorova kada su poznati;
- stabilan kod greške i sažetu poruku za neuspehe.

Vremenske oznake zidnog sata pomažu da se rekonstruiše izvršavanje, ali nikada ne odlučuju koja je vrednost novija. Pune vrednosti i Base64 payload ne treba podrazumevano upisivati u dnevnike.


## 23. Trajno skladištenje i životni ciklus

### 23.1 Korenski direktorijum trajnog stanja

Svaki servis sa stanjem montira jedan volumen u koji može da piše na putanju:

`/var/lib/dlsm`

Skladišni čvorovi tu čuvaju stalan identitet i lokalno LSM/replikaciono stanje. Čvorovi metapodataka tu čuvaju stalan identitet i stanje Raft dnevnika/snimaka. Privremeni fajlovi koje oporavak može proveriti ili odbaciti takođe se nalaze ispod ovog korenskog direktorijuma. Kontrolna tačka 1 fiksira precizan raspored lokalnog skladišta i formate bajtova.

Kontejner je zamenljivo izvršno pakovanje; njegov montirani volumen je trajni dokaz. Zato:

- ponovno pokretanje/stvaranje nad istim volumenom mora sačuvati stanje;
- `docker compose down` ne sme obrisati volumene;
- `./dbctl reset` namerno briše projektne volumene i stvara novu bazu;
- test sme ukloniti tačno jedan određeni volumen skladišne replike za scenario obnove iz praznog stanja;
- izvorni kod, rezultati izgradnje i izveštaji ne pripadaju volumenima baze.

### 23.2 Identitet i pokretanje

Trajni identitet na volumenu mora odgovarati konfigurisanom identitetu servisa. Čvor pokrenut sa volumenom drugog čvora ulazi u `FAILED` i izričito prijavljuje nepodudaranje umesto da obrađuje zahteve.

Ispravnost ne sme zavisiti od toga da Compose pokrene servise određenim redom. Servisi koriste ograničena ponavljanja, prikazuju napredak životnog ciklusa i postaju spremni tek po ispunjenju preduslova. `depends_on` može olakšati rad; nije mehanizam ispravnosti.

Oporavak i catch-up moraju moći da se ponovo pokrenu. Drugi pad tokom tih tokova mora ostaviti trajne dokaze koji se pri sledećem pokretanju mogu bezbedno klasifikovati.


## Izvod: Project_Info odeljak 26 (vreme, resursi, bezbednost)

### 26.1 Referentni vremenski budžeti

| Aktivnost | Najduže očekivano trajanje |
|---|---:|
| Izgradnja uz već popunjen keš | 5 minuta |
| Dostizanje standalone spremnosti | 20 sekundi |
| Dostizanje spremnosti celog klastera | 45 sekundi |
| Uobičajen pojedinačni test na odbrani | 90 sekundi |
| Ceo skup testova kontrolne tačke 1 | 5 minuta |
| Ceo skup testova kontrolne tačke 2 | 8 minuta |
| Ceo skup testova kontrolne tačke 3 | 12 minuta |

Proširene randomizovane kampanje smeju koristiti vremenski budžet odgovarajućeg celog skupa testova i mogu se pokrenuti pre usmenog dela; kratko ponavljanje na odbrani ne zamenjuje predatu punu kampanju.

Klaster treba približno da se uklopi u 4 CPU jezgra, 4 GiB RAM-a i 2 GiB projektnih podataka, ne računajući izgradnju. Ovo nije takmičenje u performansama. Timeout izazvan uzajamnim blokiranjem (deadlock), neograničenim ponavljanjem ili pretragom celog fajla tamo gde je obavezan indeks i dalje predstavlja grešku ispravnosti.

### 26.2 Bezbednosna pravila

- Admin/test API-ji su bez autentikacije samo unutar izolovane mreže predmeta.
- Studentski servisi i `student-tests` ne smeju montirati Docker socket.
- Servisi ne smeju pregledati ili menjati fajlove izvršavača testova nastavnika.
- Nijedan servis tokom ocenjivanja ne komunicira sa javnom mrežom.
- Implementacija ne sme prepoznati ID testa i izmisliti njegov rezultat.
- Dnevnici, status, alati za pregled i izveštaji opisuju stvarno izvršeno ponašanje.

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

---
