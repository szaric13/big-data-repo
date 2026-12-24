# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


## 25. Komande za offline pregled

`dbctl` mora podržavati:

```bash
./dbctl inspect manifest
./dbctl inspect wal
./dbctl inspect sstable <file-or-table-id>
```

Komande rade nad standalone volumenom dok je baza zaustavljena ili kroz dokumentovan mehanizam snapshot-a samo za čitanje.

Redosled izlaza je deterministički: WAL segmenti i SSTable uređeni su po numeričkom ID-ju, zapisi po fizičkom položaju u fajlu, a stavke retkog indeksa po ključu. `inspect wal` klasifikuje segment kao `VALID`, `TORN_TAIL` uz tačne offset-e početka okvira/EOF-a ili `CORRUPT` uz tačan offset i razlog greške. Prepoznat popravljiv prekinuti završetak prijavljuje se, ali se ne odseca i računa se kao uspešan pregled, pa `VALID` i `TORN_TAIL` završavaju kodom `0`. Oštećenje, nedostajući traženi objekat ili nepodržana verzija daju izlazni kod komande različit od nule.

Ispisuju najmanje:

- otkriveni format i verziju fajla;
- strukturne metapodatke i status kontrolnih suma;
- zapise sa rednim brojem i vrstom operacije;
- offset-e blokova i stavke indeksa za SSTable;
- jasnu razliku između tombstone zapisa i praznih vrednosti.

Komanda za pregled mora prijaviti oštećenje; ne sme normalizovati, skraćivati, brisati ili na drugi način popravljati fajl osim ako budući zadatak izričito ne doda komandu za popravku. Inspector treba ponovo da koristi dekodere formata, ali nikada ne sme kao sporedni efekat pokrenuti čišćenje koje se obavlja pri pokretanju.


---

## Kako testovi koriste inspector (izvod iz odeljka 29; stavke su citirane samo gde pominju inspector)

- (linija 2857 u originalu) **Obavezni fizički/statusni oracle:** dva DELETE zapisa dobijaju veće redne brojeve od starog PUT-a. Inspector objavljene SSTable pokazuje tombstone za `alpha` i za `ghost`; nijedan ne kodira kao prazan PUT. High-water mark manifesta pokriva oba redna broja brisanja.

- (linija 2966 u originalu) **Postupak/otkaz:** aktivirati `wal.after-record-prefix` sa `CRASH` za `PUT(torn,T)`. Izvršiti najmanje tri važeća `prefixBytes` preseka: unutar zaštićenog zaglavlja dužine, neposredno posle zaštićenog zaglavlja i jedan bajt pre kraja kompletnog okvira. Sačekati završetak kontejnera. Pre oporavka `inspect wal` mora klasifikovati završni segment kao `TORN_TAIL` na početku okvira `L`. Restartovati isti volumen, pa ga restartovati još jednom.

- (linija 2988 u originalu) **Obavezni fizički oracle:** dužina oštećenog fajla se ne smanjuje, nema „best effort“ skeniranja sufiksa i `inspect wal` prijavljuje `CORRUPT` na izmenjenom zapisu ili zaglavlju segmenta. Raniji važeći ključevi ne izlažu se kroz delimično spremnu bazu.

- (linija 3267 u originalu) **Postavka:** upisati najmanje 300 uređenih logičkih ključeva `k0000..k0299` sa različitim binarnim vrednostima, ručno izvršiti flush u jednu SSTable, sačekati čišćenje i restartovati tako da aktivna MemTable bude prazna. Zabeležiti granice tabele i indeks blokova inspector-om.

- (linija 3327 u originalu) **Postavka:** napraviti jednu SSTable sa najmanje 20 000 uređenih ključeva fiksne širine i najmanje 200 blokova podataka. Inspector-om utvrditi kandidat za blok početnog ključa u poslednjih 10% tabele i blokove koji obuhvataju sledećih 20 živih ključeva.

- (linija 3370 u originalu) **Obavezni fizički oracle:** pokretanje identifikuje tačno polje manifesta, nedostajuću tabelu ili referenciranu tabelu/oblast i njen strukturni otkaz/otkaz kontrolne sume. Odgovarajući inspector manifesta/SSTable vraća kod različit od nule. Oporavak niti briše referencirani fajl kao orphan, niti uključuje drugi `.sst` fajl u zamenski skup nabrajanjem, niti pravi prazan/best-effort manifest.

- (linija 3400 u originalu) **Obavezni fizički/statusni oracle:** odgovor navodi sve izabrane ulazne ID-jeve i jedan nov izlazni ID; manifest atomski uklanja tačno te ulaze i dodaje izlaz; high-water je nepromenjen; brojači pokušaja/objavljivanja compaction-a uvećavaju se po jednom. Inspector izlaza pokazuje jedan zapis sa najvećim rednim brojem po ključu, uređen, sa važećim novim indeksom/filterom.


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
