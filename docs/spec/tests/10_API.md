# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


# Standardni skup testova CP1: izvod iz odeljka 29 (API)

#### `CP1-API-001` — upis, čitanje, prepisivanje i prazna vrednost

**Šta se ovde uči.** Ključ ima jednu trenutnu logičku vrednost iako se u njegovoj istoriji pojavljuje više mutacija. Prazan niz bajtova i dalje je sačuvana vrednost; brisanje je druga vrsta zapisa. Zato baza čuva i bajtove i vrstu operacije, umesto da postojanje ključa zaključuje iz dužine vrednosti.

**Kako čitati dokaze.** Posle svakog prepisivanja uporedi dekodirane bajtove, pa poveži istoriju u WAL-u sa jednim zadržanim zapisom u MemTable. Brojači append i force operacija pokazuju da zamena zapisa u memoriji nije zaobišla put koji obezbeđuje trajnost.

**Na odbrani — primer obrazloženja.** „WAL čuva prihvaćene mutacije potrebne za oporavak; MemTable treba da zadrži samo pobedničku verziju ovog ključa. Čitanje poslednje, prazne vrednosti uspeva zato što je njen zapis PUT, a ne tombstone.“ U svom tragu izvršavanja pokaži vrstu zapisa i odgovor.

**Granica dokaza.** Ovaj scenario proverava redovno upisivanje i čitanje. Brojači uspešnih force operacija podržavaju proveru redosleda, ali preživljavanje naglog restarta proveravaju WAL scenariji.

- **Svrha/invarijante:** dokazati tačno očuvanje bajtova, pravilo pobede najvećeg rednog broja i razliku između prazne vrednosti i odsutnog ključa. Ovo prvenstveno proverava I1–I3 bez pada.
- **Postavka:** čist volumen, podrazumevani MemTable prag, spreman čvor. Resetovati brojače skladišta. Koristiti ključ `alpha`; neka `A` sadrži najmanje jedan netekstualni bajt, `B` drugačije bajtove, a `E` niz bajtova nulte dužine.
- **Postupak:** `PUT(alpha,A)` → `GET(alpha)` → `PUT(alpha,B)` → `GET(alpha)` → `PUT(alpha,E)` → `GET(alpha)` → `SCAN[alpha,alphb)` sa limitom većim od jedan. Koristiti različit ID zahteva za svaki poziv.
- **Obavezni klijentski/logički oracle:** sva tri PUT poziva vraćaju `200`; GET pozivi vraćaju redom tačno `A`, `B` i `E`; završno skeniranje sadrži tačno jednu stavku `(alpha,E)`. Prazan Base64 dekodira se u nula bajtova i i dalje koristi HTTP `200`, nikada `404`.
- **Obavezni fizički/statusni oracle:** potrošena su tačno tri redna broja mutacija; pri čistom izvršavanju `nextSequence = 4`, `lastAcceptedSequence = lastDurableSequence = 3`, a razlike brojača pokazuju tri završena WAL dopisivanja i tri uspešna WAL force poziva. Aktivna MemTable zadržava jedan zapis za `alpha`, a ne tri.
- **Dozvoljeni ishodi:** nema dozvoljene logičke dvosmislenosti. Tim definiše fizičke detalje WAL baferovanja i tačne veličine okvira.
- **Zabranjeni ishodi:** UTF-8/string konverzija proizvoljnih bajtova, zastareli `A`/`B`, `NOT_FOUND` za `E`, više od jedne stavke skeniranja za `alpha` ili uspešan PUT bez uvećanja njegovog force brojača.
- **Varijacije nastavnog osoblja:** ključ, binarni obrasci bajtova, broj prepisivanja, položaj prazne vrednosti i vrednosti do javnog maksimuma.
- **Pitanja za odbranu:** Zašto je prazno različito od tombstone zapisa? Zašto MemTable sme zadržati jedan zapis iako WAL sadrži tri?

#### `CP1-API-002` — brisanje postojećih i nepostojećih ključeva

**Šta se ovde uči.** Brisanje ostavlja verzionisanu oznaku brisanja, odnosno tombstone. Samo uklanjanje ključa iz memorije ne bi poručilo kasnijem čitanju da potisne stariju sačuvanu vrednost. Brisanje nepostojećeg ključa prati isti ugovor o redosledu mutacija, iako se njegovo vidljivo stanje već vodi kao odsutno.

**Kako čitati dokaze.** Sam rezultat da ključ ne postoji ne razlikuje ispravan tombstone od prećutno ignorisane DELETE operacije. Pregledaj objavljene zapise i njihove redne brojeve, uz odgovore pre i posle restarta.

**Na odbrani — primer obrazloženja.** „Brisanje dobija redni broj jer učestvuje u redosledu verzija. Pobednički tombstone nalaže čitaocu da vrati odsustvo umesto da nastavi do starijeg PUT zapisa. Po našem ugovoru, i brisanje nepostojećeg ključa mora da ostavi ovu oznaku.“ Pokaži obe oznake u inspektoru.

**Granica dokaza.** Ova postavka proverava semantiku brisanja i njegovo fizičko čuvanje. Ne konstruiše svaki mogući raspored starijih vrednosti u više SSTable fajlova; scenariji spajanja izvora i compaction operacije proširuju tu proveru.

- **Svrha/invarijante:** dokazati da je DELETE mutacija, da brisanje nepostojećeg ključa uspeva i da tombstone zapisi ostaju pravi uređeni zapisi prema I3/I8.
- **Postavka:** čist spreman čvor. Uspešno sačuvati `PUT(alpha,A)`; potvrditi `GET(alpha)=A`.
- **Postupak:** poslati `DELETE(alpha)`, pa `GET(alpha)`; poslati `DELETE(ghost)` za nikada stvoren ključ, pa `GET(ghost)`; zatražiti ručni flush i sačekati objavljivanje; restartovati nad istim volumenom.
- **Obavezni klijentski/logički oracle:** oba DELETE poziva vraćaju `200`. Oba GET poziva pre i posle restarta vraćaju standardni omotač `404 NOT_FOUND`. Skeniranje koje pokriva oba ključa i ima dovoljno veliki limit ne emituje nijedan od njih.
- **Obavezni fizički/statusni oracle:** dva DELETE zapisa dobijaju veće redne brojeve od starog PUT-a. Inspector objavljene SSTable pokazuje tombstone za `alpha` i za `ghost`; nijedan ne kodira kao prazan PUT. High-water mark manifesta pokriva oba redna broja brisanja.
- **Dozvoljeni ishodi:** stari PUT za `alpha` možda više ne postoji u tabeli nastaloj flush-om jer ga je noviji tombstone zamenio unutar iste MemTable generacije.
- **Zabranjeni ishodi:** vraćanje `404` iz samog DELETE-a, izostavljanje tombstone zapisa nepostojećeg ključa, predstavljanje DELETE-a kao prazne vrednosti ili oživljavanje `A` posle flush-a/restarta.
- **Varijacije nastavnog osoblja:** imena postojećeg/nepostojećeg ključa, broj ponovljenih brisanja, prethodna prepisivanja i pregled pre ili posle restarta.
- **Pitanja za odbranu:** Zašto brisanje nepostojećeg ključa i dalje mora dodeliti redni broj? Kako bi izbacivanje tombstone zapisa moglo otkriti stariju vrednost iz SSTable?

#### `CP1-API-003` — ograničeno uređeno skeniranje

**Šta se ovde uči.** Opsežno čitanje odgovara na pitanje o trenutno prisutnim ključevima, a ne o svakom fizičkom zapisu na koji naiđe. Najpre razrešava verzije i brisanja, pa broji emitovane rezultate. Poluotvorene granice omogućavaju da se susedni opsezi dodiruju bez dvostrukog uključivanja zajedničke granične vrednosti.

**Kako čitati dokaze.** Prati zašto `beta` ne daje rezultat, zašto `epsilon` ipak daje praznu vrednost i zašto je `omega` isključena iz `[alpha,omega)`. Manji limit mora da skrati već razrešenu listu prisutnih ključeva, umesto da broji obrisani ključ.

**Na odbrani — primer obrazloženja.** „Biram najnoviju verziju svakog ključa, odbacujem pobednički tombstone i tek onda prisutan rezultat brojim prema `limit`. Donja granica je uključena, a gornja isključena, pa naredni susedni opseg može tu da počne bez dupliranja.“ Pokaži to na očekivanim listama.

**Granica dokaza.** Tačne liste dokazuju zadatu semantiku opsega za ovu postavku. Ne dokazuju efikasno pozicioniranje u velikom fajlu niti bezbednost snapshot-a tokom konkurentnih izmena; za to postoje zasebni scenariji.

- **Svrha/invarijante:** dokazati poluotvorene granice, redosled neoznačenih ASCII bajtova, uklanjanje duplikata, filtriranje tombstone zapisa, očuvanje praznih vrednosti i primenu limita posle filtriranja.
- **Postavka:** na čistom čvoru napraviti `a=A`, `alpha=A1`, `beta=B`, `delta=D1`, `epsilon=empty`, `omega=O` i `zulu=Z`; prepisati `delta=D2`; obrisati `beta`.
- **Postupak:** izvršiti: (a) `SCAN[alpha,omega), limit=100`; (b) isti opseg sa `limit=2`; (c) `SCAN[a,alpha), limit=100`; i (d) `SCAN[omega,zulu), limit=100`.
- **Obavezni klijentski/logički oracle:** (a) je tačno `[(alpha,A1),(delta,D2),(epsilon,empty)]`; (b) su tačno prve dve stavke te liste; (c) je tačno `[(a,A)]`; (d) je tačno `[(omega,O)]`. Svaka lista je strogo uređena, nema duplirane ključeve, prijavljuje tačan broj i sadrži samo sintetičku opaženu particiju `(0,0)`.
- **Dozvoljeni ishodi:** nijedan izvan tačnih lista. Interni redosled iteratora nije važan ako se spoljašnji rezultat poklapa.
- **Zabranjeni ishodi:** uključivanje `omega` u prvi opseg, uračunavanje obrisanog `beta` u limit, izostavljanje praznog `epsilon`, vraćanje `D1`, vraćanje duplikata ili sortiranje po redosledu ubacivanja.
- **Varijacije nastavnog osoblja:** granični prefiksi, vrednosti, obrisani ključevi, mesta prepisivanja, krajevi opsega i limiti iz `1..1000`.
- **Pitanja za odbranu:** Zašto je gornja granica isključiva? U kojoj fazi se primenjuje `limit` u odnosu na izbor verzije i tombstone zapise?

#### `CP1-API-004` — konkurentne mutacije istog ključa

**Šta se ovde uči.** Konkurentnim zahtevima potreban je definisan logički redosled čak i kada se izvršavanje niti odloži. Uspešan WAL force predstavlja tačku linearizacije mutacije. Ovde pauza dokazuje da je raniji zahtev prošao tu tačku pre nego što je kasniji zahtev uopšte pozvan.

**Kako čitati dokaze.** Aktivirani hook i vremenski sled zahteva određuju obavezni redosled; redosled završavanja odgovora ga ne određuje. Poveži rastuće redne brojeve u WAL-u sa konačnom pobedničkom verzijom u memoriji i posle restarta. I dozvoljena implementacija koja blokira kasniji zahtev proverava predviđeni ugovor.

**Na odbrani — primer obrazloženja.** „Raniji zahtev je već linearizovan pri force operaciji. Kasniji zahtev zato mora da dobije veći redni broj i pobedi za ovaj ključ. Odložena primena u MemTable ne može da pretvori stariji redni broj u noviju verziju.“ Pokaži sinhronizaciju i poređenje koji to obezbeđuju u vašoj implementaciji.

**Granica dokaza.** Ovo kontrolisano preplitanje otkriva konkretnu grešku u redosledu. Ne dokazuje svaku moguću konkurentnu istoriju niti zahteva da kasniji upis završi dok je raniji još pauziran.

- **Svrha/invarijante:** dokazati jedan dozvoljeni potpuni redosled mutacija, force pre vidljivosti i razrešavanje prema rednom broju kada je primena na MemTable namerno odložena.
- **Postavka:** čist čvor; resetovati brojače. Aktivirati `wal.after-sync.before-memtable` sa `PAUSE`, filtrirano na zahtev `CP1-API-004-A`.
- **Postupak/otkaz:** pokrenuti `PUT(alpha,A)` i sačekati stanje failpoint-a `TRIGGERED`. Tek tada pozvati `PUT(alpha,B)` iz drugog klijenta. Zabeležiti pozivanje, osloboditi pauziranu operaciju i čekati oba odgovora uz ograničene rokove. Pročitati `alpha`, naglo ubiti proces, restartovati isti volumen i ponovo pročitati.
- **Obavezni klijentski/logički oracle:** oba PUT poziva vraćaju `200`. Pošto je force za A završen pre pozivanja B, B mora dobiti kasniji redni broj; GET pre pada i posle restarta vraća tačno `B`.
- **Obavezni fizički/statusni oracle:** postoje dva kompletna uspešna WAL okvira u strogo rastućem redosledu rednih brojeva i izbrojana su dva uspešna force poziva. Pobednik u MemTable/SSTable je B čak i ako se odložena primena A izvrši posle dela rada koji pripada B.
- **Dozvoljeni ishodi:** B sme blokirati do oslobađanja A ili nastaviti u konkurentnijem dizajnu. Ne ocenjuje se redosled završetka odgovora, već logički redosled rednih brojeva.
- **Zabranjeni ishodi:** konačni `A`, izgubljena uspešna mutacija, jednaki/obrnuti redni brojevi, isprepletani WAL bajtovi, deadlock ili izbor pobednika prema poslednjoj niti koja je pozvala `Map.put`.
- **Varijacije nastavnog osoblja:** vrednosti, ključ, zahtev koji se pauzira, raspoređivanje niti i dodatni treći pisac posle oslobađanja.
- **Pitanja za odbranu:** Zašto je A već linearizovan na pauzi? Zašto poređenje rednih brojeva štiti od kasne primene na MemTable?

#### `CP1-API-005` — skeniranje konkurentno sa mutacijama

**Šta se ovde uči.** Snapshot fiksira stanje koje jedno opsežno čitanje posmatra. Kasnije mutacije mogu da promene bazu, ali ne mogu naknadno da promene taj uhvaćeni pogled. Zaštita pogleda podrazumeva i da njegovi memorijski izvori i fajlovi ostanu upotrebljivi do završetka čitanja.

**Kako čitati dokaze.** Koristi snapshot hook da razdvojiš uhvaćeno staro stanje od kasnijeg stanja posle obe mutacije. Čak i lista koja bi mogla da postoji u nekom drugom trenutku nije ispravna za ovaj već uhvaćeni snapshot. Blokiranje upisa je dozvoljeno; test ne sme da čeka njihov završetak pre oslobađanja čitanja.

**Na odbrani — primer obrazloženja.** „Pauzirano čitanje zadržava stari pogled, pa uključuje ranije prisutan ključ i isključuje kasnije dodati ključ. Naredno čitanje vidi obe završene mutacije. Naša brava ili snapshot handle objekti sprečavaju i promenu uhvaćenih podataka i brisanje fajlova koje pogled još koristi.“ Pokaži njihov životni vek u kodu.

**Granica dokaza.** Ovde se proverava lokalni snapshot jednog opsežnog čitanja, a ne transakcija koja obuhvata više klijentskih zahteva. Prolazak testa ne obećava da sva odvojena kasnija čitanja vide isto staro stanje.

- **Svrha/invarijante:** dokazati da SCAN koristi jedan zaštićeni lokalni snapshot umesto spajanja stanja izvora koja nikada nisu istovremeno postojala.
- **Postavka:** čist čvor sa `alpha=A` i `gamma=G`. Aktivirati `scan.after-snapshot.before-merge` sa `PAUSE`, filtrirano na zahtev `CP1-API-005-scan`.
- **Postupak/otkaz:** pokrenuti `SCAN[alpha,omega)` i sačekati `TRIGGERED`, što dokazuje da je pogled preuzet. Pozvati `PUT(beta,B)` i `DELETE(gamma)` iz drugih klijenata, pa osloboditi skeniranje. Sačekati skeniranje i obe mutacije, pa ponovo poslati isto skeniranje. Restartovati i ponoviti završno skeniranje.
- **Obavezni klijentski/logički oracle:** pauzirano skeniranje je tačno `[(alpha,A),(gamma,G)]`. Posle uspeha obe mutacije, kasnije skeniranje i skeniranje posle restarta su tačno `[(alpha,A),(beta,B)]`.
- **Dozvoljeni ishodi:** dok je prvo skeniranje pauzirano, mutacije smeju blokirati iza njegovog read lock-a ili završiti uz zasebno zaštićen snapshot. Obe implementacije su važeće.
- **Zabranjeni ishodi:** nemoguća mešavina kao `[(alpha,A),(beta,B),(gamma,G)]`, dupliran ključ, upotreba posle brisanja/greška fajla, deadlock ili gubitak mutacije posle restarta.
- **Varijacije nastavnog osoblja:** ključevi na granicama blokova/tabela, ubačeni/obrisani ključ, opseg i limit i to da li održavanje objavi nepovezanu tabelu dok se snapshot zadržava.
- **Pitanja za odbranu:** Koji objekat ili brava štiti preuzeti pogled? Kada compaction sme obrisati fajlove koje koristi pauzirano skeniranje?

### 29.2 Trajnost WAL-a i oporavak

| ID | Scenario | Obavezni oracle |
|---|---|---|
| `CP1-WAL-001` | Prekid posle potvrđenih mutacija | Svaka potvrđena mutacija prisutna je posle restarta. |
| `CP1-WAL-002` | Pad na `wal.after-record-prefix`, uz promenu preseka unutar zaštićenog zaglavlja i tela | Pokretanje odseca samo nepotpun završetak; raniji zapisi ostaju; nepotpuna mutacija je odsutna. |
| `CP1-WAL-003` | Oštećenje jednog bajta kompletnog WAL okvira, uključujući izvršavanje koje menja njegovu zaštićenu dužinu/zaglavlje | Pokretanje ostaje nespremno i prijavljuje oštećenje uokvirivanja ili kontrolne sume; ne klasifikuje pogrešno kompletan okvir kao prekinut završetak. |
| `CP1-WAL-004` | `IO_ERROR` tokom dopisivanja ili force poziva | Mutacija nije prijavljena kao uspešna niti učinjena vidljivom; mehanizam odbija kasnije upise do oporavka. |
| `CP1-WAL-005` | Pad posle force-a, pre MemTable | Mutacija se ponovo primenjuje i vidljiva je posle restarta uprkos odsustvu odgovora. |
| `CP1-WAL-006` | Pad posle dopisivanja, pre force-a | Mutacija sme biti prisutna ili odsutna; stanje je važeće, nema delimične vrednosti i ranije potvrđeni podaci ostaju. |
| `CP1-WAL-007` | Oporavak više rotiranih segmenata | Redosled replay-a i sledeći redni broj ispravni su preko granica segmenata. |
| `CP1-WAL-008` | Ponavljani padovi tokom oporavka | Konačan sadržaj odgovara oporavku bez pada; replay je idempotentan. |
