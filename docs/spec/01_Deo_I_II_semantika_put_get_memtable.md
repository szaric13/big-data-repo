# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


## Prvo pročitajte: dve konvencije koje važe kroz ceo dokument

Ovo je prva implementaciona specifikacija projekta. Lokalni mehanizam napravljen ovde nije prototip za odbacivanje: svaki skladišni čvor uveden u kasnijim kontrolnim tačkama ugrađivaće upravo ovaj mehanizam.

Ovo je priručnik, a ne tekst koji treba zapamtiti odjednom. Izaberite redosled čitanja prema poslu koji trenutno obavljate.

### „Mutacija“ znači jednu operaciju `PUT` ili `DELETE`

U ovom projektu **mutacija (mutation)** je jedna klijentska operacija koja pokušava da promeni logičko stanje baze:

- `PUT(key,value)` je mutacija jer stvara ili zamenjuje vrednost;
- `DELETE(key)` je mutacija jer stvara oznaku brisanja (tombstone), čak i kada ključ prethodno nije postojao;
- `GET` i `SCAN` su **čitanja**, a ne mutacije;
- flush i compaction su **operacije održavanja**, a ne mutacije: menjaju fizičke fajlove skladišta, ali ne smeju promeniti logički rezultat ključ/vrednost;
- ponovno izvođenje pri oporavku (recovery replay) ne stvara novu mutaciju: rekonstruiše već postojeću iz njenog WAL zapisa i ne sme dodeliti novi redni broj niti dodati drugu kopiju.

Svaka mutacija koja stigne do dodele rednog broja u odeljku 9 dobija jedan redni broj mutacije, a sledeći korak za nju kodira tačno jedan predviđeni okvir WAL zapisa (record frame). Uspeh operacije potvrđuje se tek posle prinudne sinhronizacije tog okvira sa trajnim skladištem (force). Kada dokument govori o „toku mutacije“, „redosledu mutacija“, „mutaciji sa potvrđenim uspehom“ ili „trajnosti mutacije“, misli se na zajedničko ponašanje `PUT` i `DELETE`.

| Operacija | Mutacija? | Dodeljuje redni broj mutacije? | Dodaje WAL zapis? |
|---|---|---|---|
| `PUT(alpha,A)` | Da | Da | Da |
| `DELETE(alpha)` | Da | Da | Da, sa tombstone oznakom |
| `GET(alpha)` | Ne — čitanje | Ne | Ne |
| `SCAN[alpha,omega)` | Ne — čitanje | Ne | Ne |
| Flush ili compaction | Ne — održavanje | Ne | Nema novog zapisa mutacije |
| Recovery replay | Ne — oporavak stare mutacije | Ne | Nema druge kopije |

Primer: `PUT(alpha,A)` može dobiti redni broj mutacije `42`; kasniji `GET(alpha)` nema redni broj mutacije; `DELETE(alpha)` može dobiti broj `43` i učiniti ključ logički odsutnim.

### Postoje 33 obavezna testa, raspoređena u šest kategorija

Šest pododeljaka odeljka 29 predstavljaju **kategorije testova**, a ne šest testova. Jedan red sa ID-jem scenarija poput `CP1-WAL-005` predstavlja jedan obavezni test. Obavezni ukupan broj je:

| Kategorija | Pojedinačni testovi |
|---|---:|
| Ponašanje API-ja i modela | 5 |
| Trajnost WAL-a i oporavak | 8 |
| Flush i objavljivanje manifesta | 7 |
| SSTable, indeks, Bloom filter i scan | 6 |
| Compaction | 5 |
| Provera sa stanjem i randomizovana provera | 2 |
| **Ukupno** | **33** |

Merodavan spisak pojedinačnih scenarija nalazi se u [odeljku 29](#29-obavezni-standardni-skup-testova). Odeljci 28.1 i 28.2 sadrže razrađene primere projektovanja nekih testova; ne zamenjuju 33 obavezna scenarija.


# Deo I — zadatak i ugovor sistema

## 1. Cilj zadatka

Napravite trajnu bazu podataka ključ–vrednost na jednom čvoru, čiji je mehanizam skladištenja zasnovan na strukturi Log-Structured Merge tree.

Na kraju ove kontrolne tačke baza mora da:

- potvrdi mutaciju tek kada je ona trajno sačuvana;
- oporavi sve potvrđene mutacije posle naglog pada procesa;
- nikada ne vrati delimično upisanu vrednost;
- podržava čitanje pojedinačnog ključa i uređeno pretraživanje opsega;
- pretvara stanje iz memorije u nepromenljive SSTable fajlove;
- koristi retki indeks i Bloom filter pri traženju pojedinačnog ključa;
- sažima nepromenljive fajlove bez promene sadržaja baze vidljivog korisniku;
- otkriva oštećenje podataka umesto da neprimetno izmišlja ili gubi podatke;
- izlaže dovoljno informacija o stanju da se svaki važan prelaz može objasniti i testirati.

Glavni cilj je ispravnost u prisustvu otkaza, a ne propusna moć. Jednostavna implementacija sa jasno obrazloženim redosledom mutacija ima prednost nad optimizacijom čije ponašanje pri otkazu tim ne ume da objasni.

## 2. Šta se ponovo koristi kasnije

Sledeće komponente moraju biti projektovane kao moduli za ponovnu upotrebu, a ne kao kod HTTP handlera:

- WAL writer i reader;
- aktivne i nepromenljive MemTable;
- SSTable writer, reader, retki indeks i Bloom filter;
- upravljač manifestom;
- upravljač operacijama flush i compaction;
- postupak oporavka;
- lokalne operacije `PUT`, `GET`, `DELETE` i `SCAN`;
- statistike skladišta i alati za pregled fajlova.

U kontrolnim tačkama 2 i 3 oko ovog lokalnog mehanizma biće dodati mrežna komunikacija, rutiranje particija, replikacija i metapodaci upravljačkog sloja. Te distribuirane funkcije izričito su van opsega ovog zadatka.

### 2.1 Granica ponovne upotrebe

Mehanizam iz Checkpoint 1 upravlja jednim uređenim prostorom ključeva. Režim standalone mapira taj prostor na sintetičku particiju `0`, sa epohom `0`, ali jezgro skladištenja ne sme u svojim WAL/SSTable algoritmima da ima ugrađena HTTP pravila rutiranja, nazive Docker servisa, heširanje ili pravila izbora lidera.

Jezgro treba da izloži interni interfejs ekvivalentan operacijama mutacije, čitanja pojedinačnog ključa, čitanja opsega, flush, compaction, statusa i oporavka, uz direktorijum podataka zadat konfiguracijom. Kasniji storage čvor može da napravi instance ovog mehanizma ili da mu razdvoji prostore imena za particije koje čuva. Checkpoint 2 će definisati dodatnu epohu particije i identitet operacije replikacije; ova kontrolna tačka ne sme prerano izmišljati ta pravila, niti njihovu kasniju integraciju usloviti prepisivanjem algoritama za trajno čuvanje.

## 3. Obavezni profil izvršavanja

Checkpoint 1 pokreće se kroz Docker Compose profil `standalone`, definisan u dokumentu File 01, odeljak 16.4.

- Pokreće se jedan proces baze.
- Njegov trajni direktorijum montiran je na `/var/lib/dlsm`.
- Javni i administrativni HTTP interfejsi prate zajednički API projekta.
- Nema Raft procesa, rutera particija, protokola replika ni distribuiranih metapodataka.
- Svi važeći ključevi pripadaju lokalnom mehanizmu.
- Test može da zaustavi proces signalom `SIGKILL` i pokrene nov proces nad istim volumenom.

Uredno gašenje mora da radi, ali ono nije mehanizam za obezbeđivanje trajnosti. Testovi će prvenstveno koristiti nagli prekid.

Granica trajnosti koja se ocenjuje jeste ugovor operativnog sistema o trajnom skladištenju, dostupan kroz obavezne force/sync pozive na montiranom lokalnom sistemu fajlova. Nestanak napajanja hosta nakon što uređaj netačno prijavi uspešan flush, neispravan firmware skladišta i gubitak celog volumena ostaju van podržanog modela otkaza.

## 4. Vidljiva semantika podataka

Lokalni mehanizam implementira:

- `PUT(key, value)`: ubacivanje ili zamenu trenutne vrednosti;
- `GET(key)`: vraćanje trenutne vrednosti ili `NOT_FOUND`;
- `DELETE(key)`: stvaranje tombstone zapisa za ključ;
- `SCAN(startInclusive, endExclusive, limit)`: vraćanje živih zapisa u rastućem redosledu ključeva.

Dodatna pravila:

- Za ključeve važe ograničenja iz dokumenta File 01, odeljak 18.1.
- Vrednosti su proizvoljni nizovi bajtova koji se kroz JSON prenose u Base64 obliku.
- Prazna vrednost razlikuje se od nepostojećeg ključa.
- Brisanje nepostojećeg ključa uspeva i ostavlja tombstone.
- `SCAN` koristi poluotvoreni interval `[startInclusive, endExclusive)`.
- Rezultat sadrži najviše `limit` živih zapisa.
- Nema transakcija nad više ključeva.
- Fizičko vreme ne sme odlučivati koja je verzija novija.

## 5. Ugovor o konzistentnosti

Standalone mehanizam obezbeđuje:

- **linearizabilne operacije** za `PUT`, `GET` i `DELETE`;
- **jedan lokalni snapshot** za svaki `SCAN`;
- čitanje sopstvenih upisa (read-your-writes) nakon uspešnog odgovora na mutaciju;
- oporavak svake potvrđene mutacije nakon pada.

Jednostavna implementacija može da drži read lock, referencu na snapshot ili ekvivalentan stabilan pogled tokom čitavog skeniranja. Konkretna strategija zaključavanja je **TEAM CHOICE**, ali skeniranje ne sme spajati nemoguću mešavinu stanja.

### 5.1 Konzistentnost kroz konkretan vremenski tok

**Linearizabilno** ne znači „operacije se dešavaju u istoj CPU instrukciji“. To znači da se njihovo spolja vidljivo ponašanje može objasniti kao da je svaka stupila na snagu u jednom trenutku unutar intervala svog zahteva i odgovora.

- `PUT` ili `DELETE` linearizuje se pri uspešnom WAL force pozivu. Čitanja su sinhronizovana tako da nijedno ne može da prođe kroz kratak interni interval između tog force poziva i objavljivanja u MemTable.
- `GET` se linearizuje dok drži ili preuzima stabilan pogled na mehanizam i pronalazi najveći redni broj za svoj ključ.
- `SCAN` preuzima jedan lokalni pogled i vraća tačno ono što bi njegovo spajanje proizvelo iz tog pogleda. To nije transakcija sa više operacija i ne rezerviše to stanje posle odgovora.
- „Read-your-writes“ pretpostavlja da posle toga ne pobedi neka kasnija ili konkurentna mutacija. Ako drugi klijent konkurentno obriše ključ, a to brisanje se linearizuje kasnije, naredno čitanje ispravno vidi brisanje.

Primer: pisac W izvršava force za `PUT(alpha,A)` i još drži zaštitu za pisanje u mehanizam. Čitalac R već je pozvao `GET(alpha)`, ali ne može da dobije zaštitu za čitanje. W objavljuje zapis u MemTable i oslobađa zaštitu; R zatim nastavlja i vraća `A`. Nijedan čitalac ne može da vidi stanje „W je potvrđen, ali ga nema ni u jednom izvoru dostupnom za čitanje“.

## 6. Osnovni interni zapis

Svaka sačuvana verzija logički je predstavljena sledećim poljima:

| Polje | Značenje |
|---|---|
| `key` | Korisnički ključ. |
| `sequence` | Monotono rastući pozitivan 64-bitni logički redni broj u opsegu `1..2^63-1`. |
| `kind` | `PUT` ili `DELETE`. |
| `value` | Niz bajtova za `PUT`; odsutan za `DELETE`. |

Za jedan ključ merodavan je zapis sa najvećim rednim brojem. Ako je taj zapis tombstone, ključ nije vidljiv.

Mehanizam mora da uspostavi jedan potpuni redosled prihvaćenih lokalnih mutacija. Jedan mutex za mutacije prihvatljiv je i preporučen za ovu kontrolnu tačku.

Redni brojevi:

- počinju od `1` za novu bazu;
- koriste Java `long` / Go `int64` i serijalizuju se kao nenegativan 8-bajtni ceo broj;
- dodeljuju se unutar kritične sekcije koja određuje redosled mutacija;
- strogo rastu u redosledu WAL-a;
- trajno se čuvaju kroz WAL i SSTable;
- mogu imati praznine nakon neuspelih ili dvosmislenih operacija;
- mogu biti ponovo iskorišćeni posle ponovnog pokretanja samo ako pokušani broj ne postoji ni u jednom važećem trajnom zapisu;
- nikada ne smeju da se prelivaju; kada iscrpi opseg, alokator prelazi u `FAILED` i više ne potvrđuje nijednu mutaciju;
- nikada se ne izvode iz vremenskih oznaka.

Iscrpljivanje rednih brojeva ne očekuje se pri ocenjivanju. Izričito pravilo postoji da Java timovima ne bi bili potrebni `BigInteger` ili poređenje neoznačenih brojeva i da prekoračenje nikada ne bi pretvorilo nov zapis u naizgled star.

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

# Deo II — put podataka i konkurentnost

## 8. Obavezna arhitektura

```mermaid
flowchart TD
    API["Lokalni API"] --> MUT["Određivanje redosleda mutacija"]
    MUT --> WAL["Aktivni WAL segment"]
    WAL --> MEM["Aktivna MemTable"]
    MEM --> IMM["Nepromenljiva MemTable"]
    IMM --> FLUSH["Flush"]
    FLUSH --> SST["Objavljene SSTable"]
    SST --> COMPACT["Major compaction"]
    READ["GET / SCAN"] --> MEM
    READ --> IMM
    READ --> SST
    MAN["Manifest"] --> SST
```

*Mapa arhitekture — lokalni mehanizam ima jedan uređen tok mutacija, dve generacije u memoriji, nepromenljive objavljene fajlove i put čitanja koji usklađuje sve trenutno vidljive izvore. Manifest imenuje merodavan skup na disku.*

### Kako čitati mapu arhitekture

Ovo je mapa komponenti, a ne potpun graf poziva. Počnite od puta upisa na vrhu: lokalni API ulazi u određivanje redosleda mutacija, dopisuje aktivni WAL i izvršava force, pa tek onda ažurira aktivnu MemTable. Kada se aktivna generacija rotira, postaje nepromenljiva MemTable; flush pretvara tu generaciju u kandidata za SSTable, a objavljivanje ga dodaje u živi skup.

Sada pogledajte tri strelice koje polaze od `GET / SCAN`. Čitanje ne prolazi kroz WAL, flush ili compaction. Ono direktno konsultuje preuzete izvore iz aktivne i nepromenljive MemTable i objavljenih SSTable fajlova, pa primenjuje pravilo razrešavanja verzija sa slike 4. WAL je dokaz za oporavak, a ne indeks za redovno čitanje.

Strelica manifesta znači da su objavljeni SSTable fajlovi merodavni samo zato što ih trenutni manifest referencira. Compaction uzima izabrane objavljene tabele, stvara zamenske tabele i objavljuje zamenski skup kroz nov manifest; povratna strelica izostavljena je iz dijagrama da pregled ne bi postao ciklus.

**Ideja ispravnosti.** Svaki blok ima jednu glavnu odgovornost: WAL obezbeđuje trajnost pre objavljivanja, MemTable obezbeđuju trenutno uređeno stanje u memoriji, SSTable obezbeđuju nepromenljivo stanje na disku, a manifest objavljuje koji fajlovi pripadaju tom stanju.

**Posledica po implementaciju.** Održite ove granice vidljivim u kodu čak i ako više klasa deli pomoćne funkcije. Konkretno, HTTP validacija pripada sloju iznad mehanizma, dok redosled za obezbeđivanje trajnosti, snapshot-i i oporavak moraju ostati ispravni i kada testovi direktno pozivaju mehanizam.

**Česta pogrešna interpretacija.** „Nepromenljiva MemTable“ znači da mehanizam više ne prihvata nove mutacije u tu generaciju. To ne znači da je Java kopirala ili čarobno učinila nepromenljivim svaki sadržani bajt; implementacija mora da obezbedi da nijedan pisac ne menja tu generaciju posle rotacije.

API sloj može da obavlja validaciju i serijalizaciju, ali ispravnost skladištenja mora da bude obezbeđena ispod njega. Obavezni testovi treba da mogu da proveravaju mehanizam i direktno i kroz HTTP.

### 8.1 Preporučena polazna osnova za Java 21

Java je polazni jezik predmeta, pa timovi ne moraju da izmišljaju skup niskonivojskih pomoćnih alata pre nego što počnu da proučavaju bazu. Sledeće predstavlja **RECOMMENDED BASELINE**, a ne obavezan dijagram klasa niti dozvolu da mehanizam skladištenja zamenite bibliotekom za bazu podataka.

| Problem | Jednostavan izbor u Javi | Važan detalj |
|---|---|---|
| Logički zapis | Mali nepromenljivi `record` ili final klasa sa ključem, rednim brojem, vrstom i zaštitnom kopijom bajtova vrednosti | Prazan `byte[0]` jeste vrednost; `null` predstavlja odsustvo vrednosti samo za tombstone ili nedostajući rezultat. |
| Uređena MemTable | `TreeMap<String, InternalRecord>` pod dokumentovanom bravom mehanizma | Prirodni redosled Java `String` vrednosti odgovara obaveznom redosledu bajtova jer ključevi projekta sadrže samo dozvoljene ASCII znakove. |
| Binarno kodiranje | `ByteBuffer` sa `ByteOrder.BIG_ENDIAN` ili eksplicitne pomoćne funkcije za upis bajtova | Izričito postavite redosled i proverite svaku dekodiranu dužinu pre dodele memorije. |
| Pristup fajlovima | `FileChannel` | Ponavljajte dok ceo bafer ne bude upisan ili pročitan; jedan poziv `write` ili `read` ne garantuje kompletan okvir. |
| Granica trajnosti fajla | `FileChannel.force(true)` | Najpre ispraznite sve bafere višeg nivoa. Sam uspešan običan `write` nije granica trajnosti ove kontrolne tačke. |
| Kontrolne sume | `java.util.zip.CRC32C` | Precizno definišite koji bajtovi ulaze u kontrolnu sumu i koristite istu definiciju u writer-u, reader-u, inspector-u i testovima oštećenja. |
| Brave za MemTable i objavljivanje | Pravedni `ReentrantReadWriteLock` uz `ReentrantLock` opisan u odeljku 13 | Čuvajte jednu napisanu tabelu redosleda brava u `DESIGN.md`; ne preuzimajte isti par u suprotnim redosledima. |
| Radnik za održavanje | Jedan jednonični `ExecutorService` | Jedan radnik prirodno odgovara serijalizovanom osnovnom dizajnu za flush/compaction. Mora da prijavi otkaze umesto da neprimetno izgubi zadatak. |
| Spajanje više izvora | `PriorityQueue` sa jednom trenutnom stavkom po uređenom iteratoru | Grupisati sve jednake ključeve pre izbora najvećeg rednog broja. |
| Bloom bitovi | Namerno definisana serijalizacija `byte[]` | Zadajte numerisanje bitova i redukciju heša. Ne oslanjajte se na nedokumentovanu predstavu objekta `BitSet` na disku. |
| Atomska promena putanje | `Files.move` sa `ATOMIC_MOVE` i opcijama koje zahteva odeljak 18 | Finalizacija SSTable i zamena manifesta imaju različita očekivanja u pogledu prepisivanja; nepodržano atomsko premeštanje tretirajte kao grešku. |
| Vlasništvo nad direktorijumom | `FileChannel.tryLock()` nad `LOCK` | Kanal i dobijenu bravu održavajte aktivnim tokom celog životnog veka procesa. |
| Testovi | JUnit 5 za testove mehanizma/komponenti i black-box testovi kroz Docker | Privremeni direktorijumi izoluju testove stanja fajlova; ponovna pokretanja kontejnera i dalje su obavezna za put pada koji se ocenjuje. |

Minimalna pomoćna funkcija za dopisivanje ima sledeći oblik. Ovo je pseudokod: produkcionoj verziji i dalje su potrebni klasifikacija grešaka, brojači, failpoint-i i zaključavanje.

```java
void appendFullyAndForce(FileChannel wal, ByteBuffer completeFrame) throws IOException {
    while (completeFrame.hasRemaining()) {
        int written = wal.write(completeFrame);
        if (written <= 0) {
            throw new IOException("WAL append made no progress");
        }
    }
    wal.force(true);
}
```

Analogni obrazac za trajno objavljivanje glasi „upiši svaki bajt privremenog fajla → izvrši force nad privremenim fajlom → atomski preimenuj → izvrši force nad roditeljskim direktorijumom“. Taj izraz sa četiri koraka ponavlja se zato što su sadržaj fajla i promene imena u direktorijumu odvojene obaveze trajnosti.

## 9. Put mutacije: `PUT` i `DELETE`

### Objašnjenje za nastavu: redosled koji štiti svaki upis

Asistent može da objasni ovaj odeljak bez razmatranja binarnog kodiranja:

> `PUT` i `DELETE` koriste isti tok. Baza najpre određuje redosled operacije, upisuje jedan kompletan WAL zapis i izvršava force nad tim dnevnikom. Tek tada sme da smesti zapis u MemTable, dozvoli čitaocima da ga vide i vrati uspeh. Pad posle force poziva mora sačuvati operaciju čak i ako klijent nikada nije video odgovor.

Tražite od studenata da pokažu tačan red svog koda koji izvršava WAL force i tačan red koji objavljuje zapis u MemTable. Ako drugi može da se izvrši prvi, implementacija krši centralno pravilo. Ako student pita šta znači određeni pad, pronađite ga na slici 5 i klasifikujte poslednju završenu granicu pre nego što pogledate kod.

Ovde **mutacija znači tačno jedan zahtev `PUT` ili jedan zahtev `DELETE`**. Oba koriste isti put obezbeđivanja trajnosti naveden ispod; `GET`, `SCAN`, flush i compaction ga ne koriste. Deset koraka izvršava se jednom za svaku prihvaćenu klijentsku mutaciju.

Sledeći redosled je obavezan:

1. Validirati ključ i vrednost.
2. Ući u lokalnu kritičnu sekciju za određivanje redosleda mutacija.
3. Odbiti zahtev ako je mehanizam u stanju otkaza ili bezbedno čekati/isteći rok ako su upisi pod backpressure-om.
4. Dodeliti sledeći redni broj.
5. Kodirati jedan kompletan WAL zapis.
6. Dopisati sve bajtove zapisa u aktivni WAL segment.
7. Izvršiti force nad WAL fajlom do trajnog skladišta.
8. Primeniti zapis na aktivnu MemTable.
9. Učiniti mutaciju vidljivom čitaocima.
10. Napustiti kritičnu sekciju i vratiti uspeh.

```mermaid
flowchart LR
    V["Validiraj"] --> O["Odredi redosled + dodeli redni broj"]
    O --> E["Kodiraj + dopiši WAL okvir"]
    E --> F["Force WAL"]
    F --> M["Objavi zapis u MemTable (Publish MemTable record)"]
    M --> R["Vrati uspeh (Return success)"]

    C0["Pad pre bajtova:\nmutacija odsutna"] -.-> V
    C1["Nepotpun završni okvir:\nodseci završetak; mutacija odsutna"] -.-> E
    C2["Kompletan okvir pre force-a:\nmutacija može biti odsutna ili prisutna"] -.-> F
    C3["Posle uspešnog force-a:\nmutacija mora preživeti kroz replay"] -.-> M
    C4["Posle MemTable, pre odgovora:\ntrajna mutacija; ishod klijenta nepoznat"] -.-> R

    classDef ordinary fill:#e2e8f0,stroke:#475569,color:#0f172a;
    classDef durable fill:#ccfbf1,stroke:#0f766e,color:#0f172a,stroke-width:3px;
    classDef visible fill:#dbeafe,stroke:#2563eb,color:#0f172a;
    classDef failure fill:#ffe4e6,stroke:#be123c,color:#0f172a;
    class V,O,E,R ordinary;
    class F durable;
    class M visible;
    class C0,C1,C2,C3,C4 failure;
```

*Slika 5 — uspešan WAL force predstavlja granicu trajnosti i logičkog potvrđivanja. Objavljivanje u MemTable uspostavlja vidljivost, a kasniji odgovor menja samo ono što klijent zna. Testovi klasifikuju pad prema poslednjoj dokazanoj granici.*

### Kako čitati sliku 5

Pune strelice prikazuju normalan redosled jedne mutacije. Isprekidane napomene o padu opisuju šta oporavak sme ili mora da zaključi na svakoj granici:

1. Pre nego što postoji ijedan WAL bajt, mutacija je odsutna.
2. Dok je završni okvir nepotpun, oporavak odseca samo taj dozvoljeni završetak i tretira mutaciju kao odsutnu.
3. Kompletan okvir čiji force nije uspeo ima neizvestan fizički ishod: bajtovi mogu, ali ne moraju, preživeti pad, pa testovi prihvataju bilo koje kompletno stanje kada klijent nije dobio uspeh.
4. Kada force prijavi uspeh, oporavak mora ponovo da primeni kompletan okvir čak i ako proces padne pre objavljivanja u MemTable.
5. Kada je zapis objavljen u MemTable, čitanja ga mogu videti. Pad pre odgovora i dalje ostavlja trajnu, potvrđenu mutaciju, dok klijent ne zna da li je završena.

Naglašeni blok `Force WAL` zato je granica trajne odluke; `Publish MemTable record` je granica vidljivosti; `Return success` je granica klijentovog saznanja. Namerno su u pitanju tri različita trenutka.

**Posledica po implementaciju.** Održite redosled mutacija tokom WAL dopisivanja, force poziva i objavljivanja u MemTable. Ako druga operacija može da prođe između tih koraka, redosled rednih brojeva, vidljivosti i ponovne primene mogu se razlikovati.

**Česta pogrešna interpretacija.** „Ishod za klijenta je nepoznat“ ne znači da mehanizam sme da poništi mutaciju. To znači da ponovljeni pokušaj mora da podnese mogućnost da je prvi pokušaj već prisutan.

Implementacija mora da obradi kratke upise: ne pretpostavlja se da jedan poziv za upis u fajl upisuje ceo bafer.

Za Javu je osnovna operacija za trajnost `FileChannel.force(true)`. Za Go je to `File.Sync()`. Baferovani izlaz na nivou jezika mora se isprazniti pre force poziva nad fajlom.

### 9.1 Prolazak kroz put mutacije

| Korak | Šta implementacija radi | Zašto korak postoji i zašto je na ovom mestu |
|---:|---|---|
| 1 | Parsira i validira zahtev pre dodirivanja stanja rednih brojeva ili fajlova. Proverava sintaksu ključa, dužinu dekodirane vrednosti, vrstu operacije i ograničenja zahteva. | Odbijen zahtev ne sme imati sporedni efekat na skladište. Ako bi dodela rednog broja ili upis u WAL nastupili ranije, neispravan saobraćaj mogao bi da stvori praznine, besmislene zapise ili mutaciju za koju je klijentu rečeno da je nevažeća. |
| 2 | Ulazi u mutex ili ekvivalentan mehanizam koji uređuje sve lokalne mutacije. Zadržava operaciju u tom redosledu kroz WAL force i primenu na MemTable. | Dva pisca ne smeju dobiti isti redni broj, isprepletati bajtove u WAL-u ili postati vidljiva u redosledu različitom od WAL redosleda. Jedan globalni mutex namerno je prihvatljiv jer se ocenjuje ispravnost, a ne maksimalni paralelizam upisa. |
| 3 | Proverava režim mehanizma dok drži zaštitu redosleda. Mehanizam u stanju `FAILED` odbija mutaciju. Pisac pod backpressure-om čeka na uslovu koji atomski oslobađa i kasnije ponovo preuzima zaštitu redosleda, ili vraća definisani timeout kada rok zahteva istekne. | Posle neizvesne WAL I/O greške, dalje dopisivanje moglo bi da postavi važeće zapise iza nepouzdanog završetka. Pisac tokom čekanja ne sme držati bravu potrebnu objavljivaču flush rezultata, jer bi backpressure postao deadlock. Backpressure takođe ne sme postati dozvola da se upis odbaci ili da se bez ograničenja stvaraju dodatne MemTable. |
| 4 | Čita i rezerviše sledeći logički redni broj, pa pomera alokator u memoriji. Rezervisani broj vezuje samo za ovu operaciju. | Redni broj predstavlja redosled verzija u bazi. Dodela unutar iste kritične sekcije usklađuje WAL redosled, MemTable redosled i vidljivi redosled mutacija. Rezervisani broj može postati bezopasna praznina ako operacija kasnije ne uspe; ponovna upotreba u istom procesu nije potrebna i otežava obrazlaganje. |
| 5 | Gradi kompletan uokviren WAL zapis u memoriji, sa ograničenim dužinama i kontrolnom sumom, pre dopisivanja. | Kodiranje unapred razdvaja izgradnju logičkog zapisa od I/O operacija nad fajlom. Ako sama serijalizacija ne uspe, WAL ostaje netaknut. Oporavak time dobija i jednoznačnu dužinu okvira i oblast za kontrolnu sumu. |
| 6 | Dopisuje okvir na trenutni kraj WAL-a, ponavljajući upise dok svaki bajt ne bude upisan ili ne nastane greška. Beleži početni offset za dijagnostiku i testove prekinutog završetka. | API-ji za fajlove smeju da izvrše kratak upis. Pretpostavka da je jedan poziv upisao ceo bafer može stvoriti delimičan zapis i tokom inače normalnog rada, ne samo pri padu. Još ništa nije vidljivo, pa neuspešno dopisivanje ne može procuriti kroz čitanja. |
| 7 | Prazni sve aplikativne bafere i izvršava force nad WAL fajlom do podržane granice trajnog skladištenja. Prijavljenu grešku tretira kao neizvestan završetak i prebacuje pisca u `FAILED`. | Ovo je granica trajnosti. Običan poziv za upis može stići samo do keša operativnog sistema. Primena na MemTable pre ovog koraka omogućila bi čitaocu, a možda i klijentu, da vidi vrednost koja nestaje pri ponovnom pokretanju. |
| 8 | Ubacuje tačan zapis u aktivnu MemTable koristeći njegov redni broj i vrstu. Ako noviji zapis za isti ključ već postoji, koristi poređenje rednih brojeva umesto vremena poziva. | WAL sada može da rekonstruiše zapis, pa je bezbedno napraviti brzu predstavu u memoriji. Ako ovaj korak katastrofalno otkaže posle sync poziva, klijent ne dobija uspeh, a oporavak pri ponovnom pokretanju ponovo primenjuje trajni zapis. |
| 9 | Objavljuje promenu MemTable čitaocima kao jedan prelaz stanja, dok sinhronizacija mutacija i čitanja još sprečava posmatranje međustanja. | „Primenjeno na privatnu strukturu podataka“ i „vidljivo kroz `GET`“ ne moraju biti isti red koda. Implementacija mora da identifikuje tačku posle koje konkurentno čitanje može vratiti novu verziju i obezbedi da je ta tačka posle WAL sync poziva. |
| 10 | Oslobađa resurse za određivanje redosleda i formira uspešan odgovor. Vraća isti ID zahteva i zajedničke standalone metapodatke. | Oslobađanje brave omogućava naredne operacije. Ako proces ili mreža otkaže pre dolaska odgovora, već sinhronizovana mutacija ostaje potvrđena; to je predviđeni nepoznati ishod za klijenta, a ne zahtev za poništavanje. |

#### Razrađen primer: jedan uspešan `PUT`

Pretpostavimo da je sledeći redni broj `42` i da klijent šalje `PUT(alpha, "A")`.

1. Mehanizam validira `alpha` i vrednost.
2. Rezerviše redni broj `42` i kodira WAL okvir kao što je `(PUT, 42, alpha, A, checksum)`.
3. Dopisuje ceo okvir i uspešno izvršava force nad WAL-om.
4. Čuva `(alpha, 42, PUT, A)` u aktivnoj MemTable.
5. Tek sada `GET(alpha)` sme vratiti `A`, i tek sada `PUT` sme vratiti uspeh.

Ako proces stane između koraka 3 i 4, klijent možda neće dobiti odgovor, ali oporavak pronalazi redni broj `42` u WAL-u i rekonstruiše MemTable. Ako proces stane pre završetka koraka 3, redni broj `42` može biti odsutan ili prisutan posle ponovnog pokretanja, ali klijentu nikada nije obećan uspeh.

### 9.2 Tačka linearizacije

U ovoj kontrolnoj tački mutacija postaje logički potvrđena kada se njen uspešan WAL force završi. Primena na MemTable sledi odmah, dok je operacija još uređena u odnosu na čitanja.

### 9.3 Neuspele ili dvosmislene mutacije

Ishodi otkaza namerno su strogo definisani:

| Mesto otkaza | Odgovor klijentu | Može se pojaviti posle ponovnog pokretanja? | Obavezno ponašanje |
|---|---|---:|---|
| Pre upisa ijednog WAL bajta | Neuspeh/bez odgovora | Ne | Postojeće stanje ostaje važeće. |
| Tokom dopisivanja WAL zapisa | Neuspeh/bez odgovora | Ne, ako je zapis nepotpun | Oporavak odseca samo nepotpuni završetak. |
| Posle kompletnog dopisivanja, pre uspešnog force poziva | Neuspeh/bez odgovora | Da ili ne | Oba ishoda su dozvoljena; oporavak mora proizvesti važeće stanje. |
| Posle uspešnog force poziva, pre primene na MemTable | Neuspeh/bez odgovora | Da | Oporavak ponovo primenjuje mutaciju. |
| Posle primene na MemTable, pre odgovora | Neuspeh/bez odgovora | Da | Mutacija ostaje trajna i vidljiva posle oporavka. |
| Posle uspešnog odgovora | Uspeh | Da | Gubitak znači pad kontrolne tačke. |

Ako dopisivanje ili force prijavi I/O grešku, mehanizam mora preći u `FAILED` za nove mutacije. Ne sme nastaviti dopisivanje iza neizvesnog završetka WAL-a. Čitanja takođe mogu biti odbijena; tim mora da dokumentuje svoj izbor. Obavezan je oporavak kroz čisto ponovno pokretanje.

HTTP odgovor ne sme tvrditi da je operacija uspela posle I/O greške, čak i ako zapis kasnije slučajno može da se oporavi.

### 9.4 Group commit

Group commit nije obavezan i ne preporučuje se za Checkpoint 1. Tim koji ga implementira mora da očuva iste garancije potvrđivanja, redosleda, vidljivosti i otkaza i doda testove za sve pisce koji učestvuju.

## 10. MemTable

Mehanizam ima:

- tačno jednu aktivnu MemTable;
- nijednu ili jednu nepromenljivu MemTable koja čeka flush ili je flush u toku.

MemTable moraju biti uređene po ključu. Mogu se koristiti uređene mape iz standardne biblioteke ili dobro testirane biblioteke kolekcija; studenti ne moraju da implementiraju balansirano stablo.

Unutar jedne MemTable dovoljno je zadržati samo zapis sa najvećim rednim brojem za svaki ključ.

Logičko računanje veličine MemTable standardizovano je da bi konfiguracija i testovi imali isto značenje:

```text
entryBytes = 32 + keyByteLength + storedValueByteLength
```

- `storedValueByteLength` je nula za tombstone i za praznu vrednost;
- zamena ključa oduzima logičke bajtove starog zapisa i dodaje logičke bajtove novog zapisa;
- fiksna 32 bajta služe za obračun pri ocenjivanju i nisu tvrdnja o stvarnoj veličini JVM/Go objekta na heap-u;
- status prijavljuje ovaj logički zbir kao `activeMemtable.logicalBytes` (i isti obračun kao `immutableMemtable.logicalBytes` kada ona postoji).

Obavezna konfiguracija:

- `MEMTABLE_MAX_BYTES`, podrazumevano `1 MiB`;
- mora biti podržana manja vrednost za testove;
- mora biti podržan i ručni flush.

Pošto je mutacija trajno primenjena, ako je aktivni logički zbir veći od ili jednak `MEMTABLE_MAX_BYTES`, mehanizam označava da je rotacija potrebna. Ta mutacija može normalno da se završi. Pre nego što neka naredna mutacija počne dopisivanje, obavezna rotacija mora da se završi ili ta naredna mutacija čeka/ističe joj rok kroz backpressure.

Time okidač postaje deterministički, a uspeh mutacije ne zavisi od nepovezanog stvaranja novog WAL-a. Jedan zapis veći od konfigurisanog praga prihvata se u praznu aktivnu MemTable, pa izaziva rotaciju te generacije; ograničenje veličine nikada ne deli niti odbija inače važeću vrednost.

Pri rotaciji:

1. novi WAL segment se potpuno stvara, nad njim se izvršava force, atomski se finalizuje i sinhronizuje njegov direktorijum;
2. aktivna MemTable i njena prethodna WAL generacija postaju nepromenljive;
3. nova prazna aktivna MemTable vezuje se za novi WAL;
4. nepromenljiva MemTable stavlja se u red za flush.

### 10.1 Prolazak kroz rotaciju

| Korak | Šta implementacija radi | Zašto je redosled važan |
|---:|---|---|
| 1 | Dodeljuje ID novog WAL segmenta i završava protokol stvaranja iz odeljka 16: upis privremenog fajla, force fajla, atomsko preimenovanje i force WAL direktorijuma, pre nego što novi segment sme primiti mutaciju. | Rotacija ne sme ostaviti mehanizam bez bezbednog imenovanog mesta za sledeći upis. Ako stvaranje ili sync ne uspe, stari aktivni WAL i MemTable ostaju upareni i ostaju trenutna generacija. Prazan, potpuno finalizovan novi segment koji ostane posle pada može se bezbedno klasifikovati pri oporavku. |
| 2 | Zamrzava staru aktivnu MemTable i beleži njenu generaciju, najveći redni broj i pridruženi stari WAL segment. Nijedna kasnija mutacija ne sme je menjati. | Flush-u je potreban stabilan uređen ulaz. Kada bi pisci mogli da nastave izmene MemTable dok SSTable writer prolazi kroz nju, izlaz i njegov high-water mark mogli bi opisivati različite podatke. Veza starog WAL-a sa zamrznutom generacijom čuva njenu trajnost do objavljivanja. |
| 3 | Atomski postavlja novu praznu aktivnu MemTable uparenu sa novim WAL-om nad kojim je force već izvršen. Pisci koji dolaze posle ove promene koriste samo novi par. | Par mora da se promeni zajedno. Izlaganje nove MemTable sa starim WAL-om ili novog WAL-a sa starom promenljivom tabelom onemogućava odluku koji WAL sme da se obriše posle flush-a. Ova zamena je tačka linearizacije rotacije. |
| 4 | Predaje zamrznutu generaciju flush radniku i izlaže njeno stanje kroz status. | Rotacija samo menja uloge podataka u memoriji; ne čini SSTable trajnom. Zato je stari WAL i dalje neophodan dok flush ne objavi manifest koji pokriva nepromenljivu generaciju. Vidljivo stanje reda omogućava testovima da pauziraju flush bez oslanjanja na tajming. |

#### Primer backpressure-a

Pretpostavimo da je generacija `7` već nepromenljiva i da je njen flush pauziran. Generacija `8` je aktivna i dostiže granicu veličine. Mehanizam ne može da stvori drugu nepromenljivu generaciju jer kontrolna tačka dozvoljava najviše jednu. Nove mutacije zato čekaju uz poštovanje rokova zahteva, dok se čitanja nastavljaju iz aktivne generacije `8`, nepromenljive generacije `7` i SSTable fajlova. Kada generacija `7` bude objavljena i povučena, generacija `8` može da se rotira, a mutacije koje čekaju da nastave. Ni u jednom trenutku se generacija iz memorije ne odbacuje.

Ako bi druga rotacija bila potrebna dok nepromenljiva MemTable još postoji, zahtevi mutacija podležu backpressure-u dok flush ne napreduje. Mehanizam ne sme neprimetno dozvoliti neograničen broj nepromenljivih tabela i ne sme odbacivati upise.

Rotacija i flush su različite operacije. Rotacija stvara novu aktivnu generaciju za upis; flush trajno objavljuje staru.

## 11. Put čitanja pojedinačnog ključa: `GET`

`GET(key)` pretražuje izvore od najnovijeg ka najstarijem:

1. aktivnu MemTable;
2. nepromenljivu MemTable, ako postoji;
3. objavljene SSTable čiji opsezi ključeva mogu sadržati ključ.

Mehanizam može da stane čim dokaže da nijedan preostali izvor ne može sadržati veći redni broj. Alternativno, može prikupiti kandidate i izabrati najveći redni broj. Ispravnost je važnija od konkretne optimizacije.

Identifikator SSTable ili mesto u listi manifesta nije zamena za redni broj zapisa. Flush i compaction mogu da proizvedu tabele koje se preklapaju, pa prva SSTable koja sadrži ključ nije automatski merodavna.

### 11.1 Prolazak kroz redosled izvora

| Izvor | Šta se tu može naći | Kako razmišljati o tome |
|---:|---|---|
| 1 — aktivna MemTable | Mutacije prihvaćene od poslednje rotacije. | Proverava se prva jer obično sadrži najnoviju lokalnu aktivnost. Poklapanje je kandidat, ali implementacija i dalje koristi njegov redni broj umesto da veruje samo mestu u memoriji. |
| 2 — nepromenljiva MemTable | Zamrznuta generacija koja trenutno čeka flush ili je flush u toku. | Rotacija uklanja generaciju iz aktivne mape, ali je ne uklanja logički. Njeno izostavljanje stvara privremenu rupu u čitanju: potvrđeni podaci postoje u WAL-u i memoriji, ali ih `GET` ne može pronaći. |
| 3 — objavljene SSTable | Svaka generacija koju je manifest već učinio merodavnom, uključujući preklopljene rezultate flush i compaction operacija. | Opsezi ključeva mogu isključiti tabele, ali svi preostali odgovarajući zapisi predstavljaju verzije istog ključa. Pobednika bira redni broj zapisa, a ne ID tabele. Najnoviji tombstone uspešno razrešava rezultat u `NOT_FOUND`; nije razlog da se nastavi traženje starije vrednosti. |

Za svaku razmatranu SSTable normalan put pretrage je:

1. odbaciti je prema opsegu ključeva tabele ako je moguće;
2. proveriti Bloom filter;
3. ako je Bloom filter negativan, ne čitati blok podataka;
4. koristiti retki indeks u memoriji za pronalaženje kandidata za blok;
5. pročitati kandidat za blok i proveriti kontrolnu sumu;
6. potražiti ključ u bloku.

### 11.2 Prolazak kroz pretragu jedne SSTable

| Korak | Šta reader radi | Obrazovna svrha i izbegnuti otkaz |
|---:|---|---|
| 1 | Poredi traženi ključ sa validiranim najmanjim i najvećim ključem tabele. | Ključ van sačuvanog opsega ne može biti u fajlu. Ovo jeftino odbacivanje izbegava i rad Bloom filtera i disk I/O i pokazuje da su metapodaci fajla deo algoritma čitanja, a ne ukras u statusu. |
| 2 | Proverava ključ u Bloom filteru tabele koji je u memoriji. | Filter odgovara „sigurno odsutan“ ili „možda prisutan“. On je samo optimizacija: pozitivan odgovor nikada ne dokazuje postojanje i nikada ne određuje vraćenu vrednost. |
| 3 | Pri negativnom Bloom rezultatu uvećava brojač preskakanja i prekida pretragu te tabele bez čitanja bloka podataka. | Bloom filteri su korisni zato što su lažno negativni rezultati zabranjeni. Ako stvarno sačuvan ključ da negativan odgovor, baza logički gubi podatak; zato testovi ubacuju poznate ključeve i proveravaju svaki od njih. |
| 4 | Pri mogućem poklapanju binarno pretražuje retki indeks za poslednji početni ključ bloka koji nije veći od traženog ključa. Validira dobijeni offset i dužinu. | Retki indeks sužava pretragu na jedan kandidat za blok bez držanja svih ključeva u memoriji. Validacija offset-a sprečava da oštećeni metapodaci izazovu dodelu van opsega ili proizvoljno pozicioniranje u fajlu. |
| 5 | Čita ograničeni kandidat za blok i proverava njegovu kontrolnu sumu pre parsiranja zapisa. | Kratko čitanje ili nepoklapanje kontrolne sume je greška skladišta. Vraćanje `NOT_FOUND` ovde bi pogrešno pretvorilo oštećenje u legitimno odsustvo i moglo izložiti stariju, potisnutu verziju iz druge tabele. |
| 6 | Pretražuje uređene zapise unutar validiranog bloka i vraća odgovarajuću verziju ili odsustvo kandidata iz ove tabele. | Rezultat na nivou tabele i dalje je samo jedan kandidat. Mehanizam poredi njegov redni broj sa kandidatima iz drugih izvora pre razrešavanja rezultata vidljivog korisniku. |

#### Razrađen primer: nedostajući ključ

Za `GET(kappa)`, SSTable A ima opseg `[alpha, delta]`, SSTable B opseg `[epsilon, omega]`, a SSTable C opseg `[beta, zulu]`.

- A se odbacuje prema opsegu.
- Bloom filter tabele B daje negativan rezultat, pa se ne čita nijedan blok podataka iz B.
- Bloom filter tabele C daje pozitivan rezultat, pa njen retki indeks bira jedan blok; provereni blok ne sadrži `kappa`, što je dozvoljen lažno pozitivan Bloom rezultat.

Ako kandidat iz MemTable ne postoji, konačan rezultat je `NOT_FOUND`. Test može dokazati da je optimizacija zaista korišćena tako što resetuje brojače i proveri jedno Bloom preskakanje i samo jedno čitanje kandidata za blok.

Normalna pretraga pojedinačnog ključa ne sme skenirati celu SSTable i ne sme učitati ceo odeljak podataka u memoriju.

Konačan rezultat:

- najnoviji zapis je `PUT` → vratiti njegove tačne bajtove;
- najnoviji zapis je `DELETE` → vratiti `NOT_FOUND`;
- nijedan zapis ne postoji → vratiti `NOT_FOUND`.

## 12. Put čitanja opsega: `SCAN`

`SCAN(startInclusive, endExclusive, limit)` najpre preuzima jedno stabilno lokalno stanje i stvara uređen iterator za svaki relevantan izvor:

- aktivnu MemTable;
- nepromenljivu MemTable;
- svaku objavljenu SSTable koja se preklapa sa opsegom.

Zatim obavlja sledeće k-struko spajanje:

1. preuzeti stabilan pogled na aktivnu/nepromenljivu MemTable i manifest i zaštititi njegov životni vek;
2. pozicionirati svaki iterator na prvi mogući zapis na ili posle `startInclusive`;
3. staviti trenutni zapis svakog nepraznog iteratora u min-heap uređen po korisničkom ključu;
4. ukloniti i prikupiti **sve** trenutne zapise sa najmanjim ključem, uključujući više verzija iz različitih izvora;
5. izabrati prikupljeni zapis sa najvećim rednim brojem;
6. emitovati ključ i vrednost samo ako je pobednički zapis `PUT`;
7. pomeriti svaki iterator koji je doprineo tom ključu i ponovo ubaciti njegov sledeći zapis unutar opsega;
8. stati kada je emitovano `limit` živih vrednosti, kada je heap prazan ili kada njegov najmanji ključ dostigne `endExclusive`.

### 12.1 Prolazak kroz spajanje pri skeniranju

| Korak | Šta implementacija uspostavlja | Zašto je naizgled jednostavnija alternativa pogrešna |
|---:|---|---|
| 1 | Pod dokumentovanom bravom za čitanje/stanje preuzima pogled na aktivnu i nepromenljivu MemTable i trenutne nepromenljive reference na manifest/SSTable. Ili zadržava tu bravu tokom skeniranja ili kopira snapshot/uvećava broj njegovih referenci pre oslobađanja brave. | Kopiranje samo referenci na tabele uz nastavak iteriranja kroz aktivnu mapu koja se menja nije snapshot. Isto tako, compaction ne sme obrisati preuzetu SSTable. Jednostavna implementacija može blokirati lokalne mutacije tokom ograničenog skeniranja; konkurentnija mora dokazati ekvivalentnu bezbednost životnog veka. |
| 2 | Svaki iterator počinje blizu donje granice. MemTable koriste pozicioniranje uređene mape; SSTable koriste retki indeks, pa pozicioniranje unutar bloka. | Početak svake SSTable od prvog bloka daje ispravne male primere, ali ograničeno skeniranje pri kraju velike tabele pretvara u skeniranje celog fajla. Brojači čitanja opsega omogućavaju otkrivanje toga. |
| 3 | Heap sadrži najviše jednu trenutnu stavku iz svakog iteratora i izlaže globalno najmanji trenutni ključ. | Nadovezivanje izvora ne bi bilo globalno uređeno. Sortiranje svih zapisa nakon učitavanja trošilo bi memoriju srazmernu celoj skeniranoj istoriji umesto broju izvora i ograničenju rezultata. |
| 4 | Sve verzije najmanjeg ključa uklanjaju se kao jedna grupa pre bilo kakve odluke. | Emitovanje prve pronađene verzije može proizvesti duplikate ili zastarelu vrednost. Pomeranje samo jednog iteratora može dovesti do ponovnog razmatranja istog ključa i njegovog dvostrukog emitovanja. |
| 5 | Poređenje rednih brojeva razrešava grupu nezavisno od toga da li je zapis došao iz memorije, nedavnog flush-a ili compaction operacije. | Položaj izvora i identifikator tabele predstavljaju istoriju skladištenja, a ne verziju vrednosti. Najveći logički redni broj je jedini dozvoljeni pobednik. |
| 6 | Pobednički tombstone obrađuje ključ bez emitovanja; pobednički `PUT` emituje tačno jednu stavku. | Ignorisanje tombstone zapisa pre izbora verzije može oživeti stariju vrednost. Uračunavanje tombstone zapisa u `limit` vratilo bi manje živih stavki nego što je traženo i kada su dostupni dodatni živi ključevi. |
| 7 | Svaki izvor koji je dao obrađeni ključ pomera se napred, posle čega se njegova nova trenutna stavka vraća u heap. | Time se održava invarijanta heap-a i garantuje napredak. Ako se ne pomere svi učesnici, može nastati beskonačna petlja ili duplirani izlaz. |
| 8 | Uslov za kraj proverava se prema broju emitovanih živih stavki i poluotvorenoj gornjoj granici, pa se oslobađaju sve zadržane reference čitalaca ili brave. | `limit` se primenjuje posle uklanjanja duplikata i filtriranja tombstone zapisa. Sam `endExclusive` nikada ne sme da se pojavi, čak i ako ga iterator izvora može vratiti. Oslobađanje zaštite životnog veka neophodno je da čišćenje posle compaction operacije i pisci koji čekaju mogu napredovati. |

#### Razrađen primer: spajanje više verzija

Pretpostavimo da skeniranje opsega `[alpha, omega)` vidi:

- aktivna MemTable: `beta @ 12 = DELETE`, `delta @ 13 = D`;
- nepromenljiva MemTable: `alpha @ 8 = A2`, `beta @ 9 = B`;
- SSTable 7: `alpha @ 3 = A1`, `gamma @ 6 = G`.

Heap najpre grupiše obe verzije ključa `alpha` i emituje `A2` jer pobeđuje redni broj `8`. Zatim grupiše obe verzije ključa `beta` i ne emituje ništa jer je redni broj `12` tombstone. Emituje `delta` i `gamma` po redosledu ključeva. Rezultat je zato `[(alpha,A2), (delta,D), (gamma,G)]`, bez dupliranog `alpha` i bez oživljenog `beta`.

Obavezna svojstva:

- rezultati su strogo rastući po ključu;
- ključ se pojavljuje najviše jednom;
- ključevi obrisani tombstone zapisom su odsutni;
- ključevi van poluotvorenog intervala su odsutni;
- `limit` broji emitovane žive ključeve, a ne tombstone ili potisnute verzije;
- skeniranje se zasniva na jednom stabilnom lokalnom stanju.

SSTable iterator mora da koristi retki indeks za pozicioniranje blizu `startInclusive`, a zatim da čita uzastopne blokove. Ne sme za svako ograničeno skeniranje počinjati od prvog bloka.

## 13. Model konkurentnosti

Implementacija mora da dokumentuje svoje brave i redosled njihovog preuzimanja u `DESIGN.md`.

### 13.1 Preporučeni osnovni dizajn zaključavanja

Sledeći namerno konzervativan dizajn u Javi je dovoljan. To je **RECOMMENDED BASELINE**, a ne cilj performansi.

| Resurs | Osnovno ponašanje zaključavanja |
|---|---|
| `engineLock` | Jedan pravedni `ReentrantReadWriteLock`. |
| `PUT` / `DELETE` | Držati write lock od provere stanja kroz dodelu rednog broja, WAL append/sync, objavljivanje u MemTable i svako potrebno ažuriranje oznaka stanja. |
| `GET` | Držati read lock tokom preuzimanja/pretraživanja kompletnog lokalnog pogleda na izvore. |
| `SCAN` | Držati read lock tokom ograničenog skeniranja. To može odložiti mutacije i prihvatljivo je. |
| Rotacija/zamena referenci | Držati write lock. |
| `maintenanceLock` | Jedan `ReentrantLock` drži se tokom celog flush ili compaction posla i serijalizuje održavanje u osnovnom dizajnu. |
| Izgradnja SSTable | Dok se drži `maintenanceLock`, preuzeti ulaze pod `engineLock`, osloboditi `engineLock`, pa izvršiti skupu izgradnju fajla tako da obični upisi mogu da se nastave u aktivnoj generaciji. |
| Objavljivanje manifesta/stanja u memoriji | Ponovo preuzeti engine write lock, ponovo validirati preuzete pretpostavke, trajno objaviti, zameniti pogled, signalizirati piscima pod backpressure-om, pa osloboditi. |
| Čekanje zbog backpressure-a | Uslov povezan sa engine write lock-om; `await` oslobađa tu bravu dok održavanje napreduje i ponovo je preuzima pre nego što pisac ponovo proveri stanje. |

Osnovni redosled brava uvek je `maintenanceLock` → `engineLock` kada su potrebne obe. Klijentska mutacija nikada ne preuzima `maintenanceLock`, a održavanje nikada ne čeka na `maintenanceLock` dok drži `engineLock`. Time se izbegava najočigledniji ciklus u redosledu brava.

Osnovni dizajn blokira `GET` dok mutacija izvršava WAL sync i serijalizuje izgradnju pri flush-u sa izgradnjom pri compaction-u. To je prihvatljivo: nema ciljne propusne moći.

### 13.2 Konkurentniji izbori tima

**TEAM CHOICE:** tim može koristiti poseban mutex za mutacije, bravu stanja, reference čitalaca/brojanje referenci i preklapanje izgradnje pri flush i compaction operacijama. U tom slučaju mora očuvati iste garancije linearizacije, životnog veka čitalaca, objavljivanja, backpressure-a i redosleda brava, uz dodatne testove novih trka. Složenost sama po sebi ne donosi poene.

Obavezno ponašanje:

- konkurentne mutacije istog ključa su linearizabilne;
- čitalac nikada ne vidi zapis u MemTable čiji WAL force nije uspeo;
- čitalac vidi ili stari objavljeni skup fajlova ili novi, nikada delimičnu mešavinu;
- održavanje ne menja fajlove koje koriste postojeći čitaoci;
- deadlock i neograničeno izgladnjivanje pri zaključavanju znače pad testa;
- backpressure je vidljiv u statusu i logovima.

U ovoj kontrolnoj tački nema ciljne propusne moći niti nagrade za složen lock-free kod.

---

