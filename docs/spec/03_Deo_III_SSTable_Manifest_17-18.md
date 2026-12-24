# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


## 17. Format SSTable

### Objašnjenje za nastavu: jedan nepromenljiv uređen fajl na disku

SSTable je diskovna predstava uređenog skupa internih zapisa. Sadrži podatke i dovoljno metapodataka da se fajl validira i da se izbegne skeniranje od početka pri svakoj pretrazi. Retki indeks sužava pretragu na malu oblast. Bloom filter može reći „sigurno nije ovde“ ili „možda je ovde“; pozitivan odgovor i dalje mora da se proveri nad stvarnim podacima.

Najvažnija razlika za nastavu jeste između **finalizovanog** i **objavljenog**. Kompletan `.sst` fajl može bezbedno postojati posle pada, ali ne utiče na odgovore baze dok ga manifest ne navede. Studenti treba da mogu da pokažu asistentu validaciju zaglavlja/footer-a, jednu kontrolnu sumu bloka, jednu pretragu retkog indeksa i put lažno pozitivnog Bloom rezultata koji i dalje vraća ispravan rezultat.

SSTable je nepromenljiva i uređena po korisničkom ključu. Flush zapisuje najviše jedan zapis po ključu iz svoje nepromenljive MemTable. Izlaz compaction operacije takođe sadrži najviše jedan trenutni zapis po ključu među izabranim ulazima.

### 17.1 Obavezne logičke oblasti

```mermaid
flowchart LR
    H["Zaglavlje"] --> D["Blokovi podataka sa kontrolnim sumama"]
    D --> I["Retki indeks"]
    I --> B["Bloom filter"]
    B --> F["Footer sa kontrolnom sumom"]
```

*Mapa oblasti SSTable — jedna SSTable sastoji se od uređenih blokova podataka sa kontrolnim sumama, iza kojih slede ili ih na drugi način prate metapodaci koji sužavaju čitanja i omogućavaju fajlu da validira sopstvenu strukturu. Strelice prikazuju logičko pronalaženje oblasti, a ne obaveznu susednost bajtova.*

### Kako čitati mapu oblasti SSTable

Čitajte lanac kao listu odgovornosti:

1. Zaglavlje identifikuje fajl i format pre nego što reader poveruje dekodiranim poljima.
2. Blokovi podataka sadrže stvarne interne zapise po redosledu korisničkih ključeva. Svaki blok ima svoju kontrolnu sumu, tako da se ograničeno čitanje može nezavisno validirati.
3. Retki indeks mapira reprezentativne prve ključeve na offset-e i dužine blokova podataka. Sužava pretragu na kandidat za blok.
4. Bloom filter daje jeftinu proveru „sigurno odsutan / možda prisutan“ za ključeve zastupljene u tabeli, uključujući tombstone zapise.
5. Footer beleži dovoljno offset-a, dužina, brojača, opsega i kontrolnih suma da se ostale oblasti pronađu i validiraju. Footer fiksne veličine je praktičan jer ga reader može pronaći na osnovu dužine fajla.

Tačan raspored bajtova sme da se razlikuje od crteža samo ako je predati format i dalje deterministički, samoopisujući, ograničen, zaštićen kontrolnim sumama i dokumentovan u `FORMAT.md`.

**Ideja ispravnosti.** Metapodaci su deo pouzdanog puta čitanja. Oštećenje indeksa, filtera, offset-a ili footer-a može sakriti stvarne podatke ili uputiti na pogrešno mesto jednako pouzdano kao oštećenje bloka vrednosti.

**Posledica po implementaciju.** Gradite fajl iz kompletnog uređenog ulaza, beležite stvarne offset-e dok se bajtovi upisuju, izvršite force nad kompletnim kandidatom i validirajte sve oblasti pri otvaranju objavljene tabele. Nikada ne izvodite neproveren offset iz rasporeda Java objekta ili formata izvorne serijalizacije.

**Česta pogrešna interpretacija.** Strelice ne zahtevaju pet zasebnih fajlova, niti znače da Bloom filter sadrži vrednosti. Ovo su logičke oblasti jednog nepromenljivog SSTable fajla.

Tačan redosled može se razlikovati, ali fajl mora sadržati ekvivalentne samoopisujuće metapodatke.

### 17.2 Zaglavlje i footer

Zajedno identifikuju i lociraju najmanje:

- magic fajla i verziju formata;
- identifikator tabele;
- oblast podataka;
- oblast retkog indeksa;
- oblast Bloom filtera;
- najmanji i najveći ključ;
- najmanji i najveći redni broj;
- broj logičkih zapisa;
- kontrolne sume metapodataka potrebnih za pronalaženje drugih oblasti.

Preporučuje se footer fiksne veličine kako bi reader mogao da pronađe metapodatke jednim ograničenim čitanjem.

`entryCount` znači broj fizički sačuvanih logičkih zapisa u toj jednoj tabeli, uključujući tombstone zapise. Pošto važeći izlaz flush/compaction operacije zadržava najviše jedan zapis po ključu, to je i broj različitih ključeva zastupljenih u toj SSTable; nije broj trenutno živih korisničkih vrednosti u celoj bazi.

### 17.3 Blokovi podataka

- Zapisi unutar bloka uređeni su po ključu.
- Svaki blok podataka ima kontrolnu sumu.
- Ciljna veličina bloka je približno `4 KiB`.
- Pojedinačni zapis veći od ciljne veličine formira sopstveni veći blok.
- Granice i dužine blokova validiraju se pre dodele memorije ili pozicioniranja.
- Oštećen blok mora proizvesti izričitu grešku skladišta i ne sme biti protumačen kao `NOT_FOUND`.

Svaki zapis podataka sadrži ključ, redni broj, vrstu i vrednost kada je primenljiva.

**RECOMMENDED BASELINE pravilo pakovanja:** koristiti `DATA_BLOCK_TARGET_BYTES = 4096` za kodirani sadržaj zapisa. Pre dodavanja zapisa, ako trenutni blok nije prazan i novi kodirani zapis bi podigao njegov sadržaj iznad 4096 bajtova, završiti trenutni blok i staviti zapis u sledeći. Bajtovi okvira/kontrolne sume bloka mogu učiniti fizički blok neznatno većim. Jedan kodirani zapis iznad 4096 bajtova formira jedan uvećani blok. Ocenjuje se ograničen indeksirani pristup, a ne tačna fizička granica fajla od četiri kibibajta.

**REQUIRED politika pokretanja:** pre prijavljivanja `READY`, mehanizam prolazi strimovanjem kroz svaku SSTable referenciranu manifestom i validira njenu kompletnu fizičku strukturu: zaglavlje, okvir/kontrolnu sumu svakog bloka podataka i redosled ključeva, retki indeks, metapodatke/kontrolnu sumu Bloom filtera, footer, granice oblasti i slaganje sa metapodacima manifesta. Ovaj izbor u Checkpoint 1 ima složenost O(ukupno objavljenih bajtova) i služi jednostavnoj semantici oštećenja; nije preporuka za produkcione performanse pokretanja. Validacija se obavlja strimovanjem i ne sme zadržavati sve blokove podataka u memoriji.

Čitanja i dalje validiraju svaki kandidat za blok pri pristupu, jer oštećenje može nastati posle validacije pri pokretanju ili buduća implementacija može ponovo otvoriti fajl.

### 17.4 Retki indeks

Retki indeks mapira najmanje prvi ključ svakog bloka podataka na offset i dužinu tog bloka.

Obavezno ponašanje:

- indeks se učitava u memoriju pri otvaranju SSTable;
- pretraga pojedinačnog ključa koristi binarnu ili ekvivalentnu logaritamsku pretragu stavki indeksa;
- uspešna ili neuspešna pretraga u jednoj SSTable normalno čita najviše jedan kandidat za blok podataka; dva čitanja su prihvatljiva za dokumentovan dizajn granica;
- iteriranje opsega pozicionira se na prvi mogući blok i nastavlja redom.

Pun indeks svih ključeva u memoriji izvan je namere vežbe i ne zadovoljava zahtev za retkim indeksom.

### 17.5 Bloom filter

Svaka SSTable sadrži Bloom filter nad svim ključevima u tabeli, uključujući ključeve sa tombstone zapisima.

Obavezna svojstva:

- nema lažno negativnih rezultata;
- lažno pozitivni rezultati su dozvoljeni;
- dodeliti `m = max(64, 10 * n)` bitova, zaokruženo naviše na cele sačuvane bajtove, gde je `n` broj izlaznih zapisa;
- izvođenje heševa i broj proba su dokumentovani;
- metapodaci filtera zaštićeni su kontrolnom sumom;
- negativan odgovor sprečava čitanje bloka podataka.

**RECOMMENDED BASELINE:** koristiti `k = 7` proba i izvesti ih iz dva stabilna heša. Jednostavan Java izbor bez dodatnih zavisnosti jeste heširanje UTF-8 ključa algoritmom SHA-256, tumačenje prva dva osmobajtna dela digest-a kao `long` vrednosti `h1` i `h2`, postavljanje `h2` na neparnu vrednost i izvođenje probe `i` izrazom sa prelivanjem `h1 + i*h2`. Pretvorite rezultat u položaj bita pomoću `Long.remainderUnsigned(combined, m)`; ne koristite označeni `% m` nad potencijalno negativnom vrednošću. Sačuvajte mali identifikator algoritma/verzije heša u Bloom metapodacima da reader i inspector reprodukuju isto pravilo. Ovaj kriptografski heš izabran je radi jasnoće implementacije, a ne zato što Bloom filteri zahtevaju kriptografiju; dokumentovana stabilna alternativa je **TEAM CHOICE**.

Flush zna `n` iz nepromenljive MemTable. Compactor može napraviti prolaz za brojanje, baferovati samo izlazne metapodatke ili izračunati veličinu iz zbira brojeva zapisa izabranih ulaza; poslednja opcija može dodeliti više od 10 bitova po stvarnom izlaznom ključu i prihvatljiva je. Prazni ulazi ne proizvode SSTable i zato im nije potreban Bloom filter.

Standardni deterministički testni skup mora zabeležiti najviše 5% lažno pozitivnih rezultata među probama odsutnih ključeva. To je funkcionalna zaštita od zamenskog filtera koji uvek odgovara pozitivno, a ne univerzalna probabilistička garancija.

### 17.6 Prolazak kroz izgradnju SSTable

Flush i compaction pozivaju isti SSTable builder. Njihovi ulazni iteratori se razlikuju, ali algoritam izgradnje fajla ne treba da zna da li zapisi dolaze iz MemTable ili spajanja.

| Korak | Šta builder radi | Zašto se radi tako |
|---:|---|---|
| 1 | Stvara nov privremeni fajl i upisuje samoidentifikujuće zaglavlje sa samo već poznatim vrednostima, kao što su magic, verzija formata i ID tabele. Inicijalizuje statistike tabele, praznu listu retkog indeksa i Bloom builder veličine prema očekivanom broju zapisa. | Putanja je privremena jer fajl nije kompletan. Još nepoznati offset-i ne smeju se nagađati; mogu biti u konačnom footer-u ili bezbedno prepisanom zaglavlju pre objavljivanja, prema dokumentovanom formatu. Objavljene SSTable nikada se ne prepisuju. |
| 2 | Preuzima zapise ulaznog iteratora u strogo rastućem redosledu ključeva. Odbija duplirane izlazne ključeve ili opadajući ulaz umesto da neprimetno proizvede neispravnu tabelu. | I flush i compaction obećavaju najviše jednu izabranu verziju po ključu. Provera ulaza builder-a otkriva grešku spajanja blizu njenog izvora i garantuje da binarna pretraga i iteriranje opsega ostanu važeći. |
| 3 | Kodira svaki logički zapis sa ograničenim dužinama ključa/vrednosti, rednim brojem, vrstom i bajtovima vrednosti kada postoje. Dodaje svaki ključ, uključujući tombstone, u Bloom builder. | Zapisi na disku moraju očuvati informacije o verziji i brisanju, a ne samo korisničke vrednosti. Izostavljanje tombstone ključeva iz Bloom filtera može stvoriti lažno negativne rezultate koji otkrivaju potisnute starije vrednosti. |
| 4 | Skuplja kodirane zapise u trenutnom bloku podataka dok sledeći zapis ne bi premašio ciljnu veličinu. Ako blok nije prazan, prvo ga završava; pojedinačno veliki zapis postaje blok sa jednim zapisom. | Granice blokova daju čitanjima pojedinačnog ključa ograničenu I/O jedinicu. Posebno pravilo za veliki zapis neophodno je jer dozvoljena veličina vrednosti može premašiti uobičajeni cilj `4 KiB`. Zapis se nikada ne deli dvosmisleno preko blokova sa nezavisnim kontrolnim sumama. |
| 5 | Pri završavanju bloka beleži prvi ključ, offset u fajlu i kodiranu dužinu u retkom indeksu; upisuje okvir, sadržaj i kontrolnu sumu bloka; ažurira najmanji/najveći ključ, opseg rednih brojeva, broj zapisa i statistike bajtova. | Indeks mora opisivati stvarne konačne offset-e, pa stavke nastaju u trenutku raspoređivanja blokova. Validacija kontrolne sume po bloku omogućava reader-u da razlikuje oštećenje od odsustva bez čitanja celog fajla. |
| 6 | Posle poslednjeg bloka podataka serijalizuje retki indeks i računa njegovu kontrolnu sumu, pa serijalizuje kompletan Bloom filter i računa njegovu kontrolnu sumu, uz broj bitova, broj proba, metapodatke heša/verzije i broj zapisa. | Reader-ima je potrebno dovoljno metapodataka da tačno reprodukuju writer-ovo tumačenje filtera i indeksa. Kontrolne sume ovih oblasti sprečavaju da oštećena optimizacija neprimetno preskoči važeće podatke ili se pozicionira na proizvoljan offset. |
| 7 | Upisuje footer fiksne veličine ili na drugi način direktno lociran footer sa offset-ima i dužinama oblasti, kompletnim statistikama tabele, verzijom formata i kontrolnom sumom footer-a. Validira da je svaka oblast unutar stvarnog fajla i da nema nedozvoljenog preklapanja. | Reader počinje od footer-a, pa je footer mapa fajla. Njegova ograničena veličina i kontrolna suma izbegavaju skeniranje od nultog bajta samo da bi se pronašao indeks. |
| 8 | Završava fajl, nad privremenim izlazom pokreće isti strukturni reader koji se koristi pri pokretanju i vraća validirane metapodatke pozivaocu flush/compaction operacije. Pozivalac zatim izvršava obaveznu sinhronizaciju fajla, preimenovanje, sinhronizaciju direktorijuma i objavljivanje manifesta. | Samoprovera writer-a otkriva neusaglašene pretpostavke writer-a i reader-a pre objavljivanja. To nije korak trajnosti: tek kasniji sync i protokol manifesta koje izvršava pozivalac čine izlaz merodavnim. Ponovna upotreba produkcionog reader-a proverava i granicu formata, dok nezavisni testovi i dalje proveravaju njegovu ispravnost. |

#### Mali primer rasporeda

Pretpostavimo da uređeni zapisi `alpha`, `beta` i `gamma` formiraju dva bloka: blok 0 počinje sa `alpha`, a blok 1 sa `gamma`. Retki indeks sadrži dve stavke, ne tri: `(alpha → block 0)` i `(gamma → block 1)`. Pretraga za `beta` binarnom pretragom dolazi do stavke `alpha` i čita blok 0. Pretraga za `delta` takođe bira blok 0 ili može biti odbačena validiranim granicama/filterom, zavisno od metapodataka; nikada ne zahteva skeniranje oba bloka samo zato što `delta` ne postoji.

## 18. Manifest

### Objašnjenje za nastavu: manifest je zvanična lista fajlova

Direktorijum može sadržati privremene fajlove, stare fajlove ili potpuno upisane orphan SSTable fajlove. Oporavak ne sme zaključivati o merodavnosti na osnovu imena fajlova. Čita jedan važeći manifest, a taj manifest navodi tačan objavljeni skup SSTable fajlova i opseg rednih brojeva koji je tamo već zaštićen.

Rečenica koju vredi napisati na tabli glasi:

> Finalizacija SSTable čini fajl kompletnim; zamena manifesta čini fajl delom baze.

Atomska zamena sprečava da pad izloži polovinu stare liste fajlova i polovinu nove. Tačna polja manifesta i pozivi za trajnost ostaju u ugovoru ispod; asistent treba samo da jasno održi ideju „zvanične liste“.

`MANIFEST.json` je potpun opis trenutnog objavljenog skupa SSTable fajlova. Nije istorija u koju se samo dopisuje.

Sadrži najmanje:

```json
{
  "formatVersion": 1,
  "generation": 7,
  "nextTableId": 12,
  "flushedThroughSequence": 812,
  "sstables": [
    {
      "tableId": 11,
      "file": "sst-00000000000000000011.sst",
      "minKey": "customer:0001",
      "maxKey": "customer:0999",
      "minSequence": 401,
      "maxSequence": 812,
      "entryCount": 377,
      "sizeBytes": 28194
    }
  ]
}
```

Ovo je logička šema. Timovi mogu dodavati polja. Ključevi projekta koriste standardizovan bezbedan ASCII alfabet, pa su `minKey` i `maxKey` obični JSON stringovi; binarni korisnički ključevi nisu deo ovog projekta.

Obavezna značenja:

- `generation` raste pri svakoj objavljenoj zameni manifesta;
- `nextTableId` je veći od svakog identifikatora tabele rezervisanog pre serijalizacije tog manifesta;
- `flushedThroughSequence = H` znači da je logički efekat svakog **važećeg trajnog zapisa mutacije** sa rednim brojem `<= H` ugrađen u objavljeno SSTable stanje;
- `sstables` je ceo merodavni skup, a ne razlika u odnosu na prethodno stanje.

„Ugrađen“ ne znači da se svaki istorijski WAL zapis i dalje pojavljuje kao zaseban SSTable zapis. Ako posle `PUT(alpha,A)` sa rednim brojem `5` sledi `PUT(alpha,B)` sa rednim brojem `9` u istom objavljenom prefiksu, zadržavanje `alpha @ 9 = B` ispravno ugrađuje i zamenjuje redni broj `5`. Tvrdnja high-water mark-a odnosi se na konačni logički efekat celog prefiksa, a ne na WAL arhivu identičnu bajt po bajt.

Redni brojevi mogu sadržati praznine. Praznina nije mutacija koja nije prošla flush. Na primer, važeći zapisi mogu imati redne brojeve `31`, `33` i `34` zato što pokušani redni broj `32` nikada nije postao važeći trajni okvir. Kada efekti sva tri važeća zapisa budu objavljeni, high-water mark može napredovati do `34`. Oporavak preskače važeće zapise `<= 34`; ne zahteva zapis za svaki ceo broj.

### 18.1 Atomska zamena manifesta

Za objavljivanje novog stanja:

1. serijalizovati kompletan sledeći manifest u `tmp/MANIFEST-<generation>.tmp`;
2. izvršiti force nad privremenim fajlom;
3. atomski ga preimenovati preko `lsm/MANIFEST.json` na istom sistemu fajlova;
4. izvršiti force nad direktorijumom `lsm/`;
5. tek tada objaviti novo stanje u memoriji i obrisati zastarele fajlove.

Tri bliska termina namerno su različita:

- **finalizovana SSTable:** njen kompletan privremeni fajl sinhronizovan je, preimenovan u konačno `.sst` ime i direktorijum `sst/` je sinhronizovan; to je trajan važeći orphan kandidat, ali još nije živo stanje baze;
- **trajno objavljen manifest:** kompletan sledeći manifest sinhronizovan je, atomski preimenovan u `MANIFEST.json` i direktorijum `lsm/` je sinhronizovan; oporavak sada tretira skup koji on referencira kao merodavan;
- **objavljen pogled tokom rada:** pokrenuti proces zamenio je reference na manifest/tabele u memoriji tako da odgovaraju trajno objavljenom manifestu.

Osim ako je izričito drugačije kvalifikovano, „objaviti SSTable“ u ovom dokumentu znači učiniti je merodavnom kroz trajno objavljen manifest, a ne samo dati njenom fajlu konačno ime.

#### Prolazak kroz objavljivanje

| Korak | Šta implementacija radi | Koje svojstvo bezbednosti stvara |
|---:|---|---|
| 1 | Polazi od najnovijeg validiranog manifesta, primenjuje planiranu promenu skupa tabela u memoriji, uvećava generaciju i serijalizuje **celo** sledeće stanje u privremeni fajl jedinstvenog imena. | Stari manifest ostaje netaknut tokom izgradnje novog. Upis kompletnog snapshot-a čini oporavak nezavisnim od nepotpunog lanca razlika metapodataka. Implementacija treba da validira kandidata pre bilo kog preimenovanja. |
| 2 | Izvršava force nad privremenim manifestom nakon upisa svih bajtova. | Atomsko preimenovanje menja samo ime; ne može učiniti trajnim neupisan ili samo keširan sadržaj fajla. Posle ovog koraka bajtovi kandidata kompletni su na podržanoj granici skladištenja, ali on još nije merodavan. |
| 3 | Atomski preimenuje privremeni fajl preko `MANIFEST.json` na istom sistemu fajlova. | Ovo je promena prostora imena: čitalac te putanje vidi ili kompletan stari ili kompletan novi fajl, nikada poluprepisanu mešavinu. Kopiranje praćeno brisanjem ne daje isto svojstvo. |
| 4 | Izvršava force nad roditeljskim direktorijumom `lsm/`. | Stavke direktorijuma su metapodaci sistema fajlova. Force samo nad fajlom ne uspostavlja obaveznu trajnost samog preimenovanja. Posle pada na toj granici oporavak može prihvatiti onaj kompletan manifest koji je sistem fajlova zadržao, pa oba moraju biti bezbedna. |
| 5 | Zamenjuje odgovarajući pogled na manifest u memoriji, pa povlači i na kraju briše objekte koji se više ne referenciraju. | Brisanje starih WAL ili SSTable ulaza pre nego što je novi manifest trajan može ostaviti obe predstave neupotrebljivim posle pada. Objavljivanje u memoriji posle trajnog objavljivanja takođe sprečava da pokrenuti proces opslužuje skup fajlova koji oporavak ne bi prepoznao. |

#### Razrađen primer: objavljivanje generacije 8

Generacija `7` referencira SSTable `{4, 9}`. Flush je potpuno izgradio SSTable `11`, pa kandidat generacije `8` referencira `{4, 9, 11}`. Dok se nad privremenim manifestom ne izvrši force i on ne bude preimenovan, generacija `7` ostaje merodavna, a SSTable `11` je samo orphan kandidat. Posle objavljivanja generacija `8` je merodavna. Ako stari WAL još nije obrisan, on je suvišan, ali bezbedan jer `flushedThroughSequence` govori oporavku koje zapise da preskoči.

Obavezni sistem fajlova Linux kontejnera mora podržavati atomsko preimenovanje. Java zamena manifesta koristi `Files.move(temp, manifest, ATOMIC_MOVE, REPLACE_EXISTING)`. Finalizacija SSTable koristi `ATOMIC_MOVE` na novorezervisanu konačnu putanju i tretira već postojeće odredište kao grešku dodele ID-ja/skladišta umesto da ga prepiše. Ako atomsko premeštanje nije podržano, operacija ne uspeva; ne sme neprimetno preći na kopiranje/brisanje ili neatomsku zamenu.

Mehanizam za force direktorijuma zavisi od platforme i mora biti implementiran i testiran u obaveznoj Linux slici. Java tim može otvoriti direktorijum kroz `FileChannel` koji to okruženje podržava; Go tim može otvoriti direktorijum i pozvati `Sync`. „Poziv za preimenovanje se završio“ nije zamena za obavezni force direktorijuma.

Ako pad nastupi posle preimenovanja, ali pre force poziva nad direktorijumom, oporavak može videti ili stari ili novi kompletan manifest. Oba stanja moraju biti bezbedna jer nijedan zastareli ulaz nije obrisan pre završetka objavljivanja.

### 18.2 Validacija manifesta

Pokretanje se prekida pre `READY` ako:

- JSON nije ispravan ili nedostaju obavezna polja;
- verzija formata nije podržana;
- generacije ili identifikatori krše dokumentovane granice;
- dve stavke navode isti fajl ili identifikator tabele;
- nedostaje referencirana SSTable;
- zaglavlje, blok podataka, redosled ključeva, indeks, Bloom filter, footer, kontrolna suma ili granica oblasti bilo koje referencirane SSTable ne prolaze validaciju;
- identitet SSTable ili deklarisani metapodaci protivreče manifestu;
- high-water mark vrednosti rednih brojeva nisu konzistentne.

Proces ne sme praviti „best effort“ manifest nabrajanjem sadržaja SSTable direktorijuma.

### 18.3 Dodela identifikatora tabela

Flush i compaction dobijaju identifikatore tabela iz jednog sinhronizovanog alokatora tokom rada. Isti identifikator nikada se konkurentno ne dodeljuje dvama izlazima.

Pri pokretanju, pre brisanja privremenih ili orphan tabela, izračunati:

```text
runtimeNextTableId = max(
    manifest.nextTableId,
    1 + greatest syntactically valid table ID found in sst/ or tmp/
)
```

Ako nijedno ime fajla ne sadrži ID, drugi član je `1`. Alokator vraća trenutni `runtimeNextTableId`, pa ga uvećava. Zato početni manifest sa `nextTableId = 1` zaista dodeljuje tabelu `1`, dok orphan tabela `12` pomera sledeću dodelu na najmanje `13`. Prekoračenje izaziva izričit otkaz umesto ponovne upotrebe ID-ja.

To sprečava sudar sa izlazom stvorenim pre pada, ali neobjavljenim. Preskakanje identifikatora je bezopasno. Identifikatori tabela identifikuju fajlove; ne uređuju zapise i ne smeju se koristiti kao zamena za redne brojeve zapisa.

---

