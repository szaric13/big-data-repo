# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


# Standardni skup testova CP1: izvod iz odeljka 29 (CMP)

#### `CP1-CMP-001` — sažimanje preklopljenih verzija

**Šta se ovde uči.** Compaction uklanja zastarele fizičke verzije uz očuvanje odgovora baze. Spaja zapise po ključu i zadržava zapis sa najvećim rednim brojem, pa objavljuje zamenski skup fajlova. Smanjenje broja fajlova korisno je samo ako ova transformacija čuva logičko stanje.

**Kako čitati dokaze.** Uporedi čitanja pre objavljivanja, posle objavljivanja i posle restarta, pa pregledaj izlazne zapise i promenu manifesta. Samo podudaranje opsežnog čitanja ne bi pokazalo da li su zadržane zastarele verzije ili pogrešno uklonjeni nepovezani ulazi.

**Na odbrani — primer obrazloženja.** „Spajanje grupiše sve verzije ključa i zadržava zapis sa njegovim najvećim rednim brojem. Compaction reorganizuje već objavljene podatke, pa samostalno ne pomera `flushedThroughSequence`. Stari fajlovi mogu da se uklone tek posle objavljivanja i obezbeđivanja bezbednog završetka postojećih čitanja.“ Prođi jedan ključ sa preklapanjem i izabrani skup fajlova.

**Granica dokaza.** Scenario proverava očuvanje značenja podataka i zahtevanu fizičku zamenu. Ne dokazuje odnos kompresije, dobitak u propusnosti niti dozvolu za odbacivanje tombstone zapisa.

- **Svrha/invarijante:** dokazati da major compaction menja samo predstavu, bira najveće redne brojeve i atomski zamenjuje tačno izabrani skup.
- **Postavka:** napraviti tri objavljene SSTable: T1 iz `alpha=A1, beta=B1, delta=D1`; T2 iz kasnijih `alpha=A2, gamma=G2`; T3 iz kasnijih `beta=B3, delta=D3, epsilon=E3`. Aktivnu/nepromenljivu MemTable držati praznim. Preuzeti tačan GET/SCAN model pre compaction-a i izabrane ID-jeve tabela.
- **Postupak:** resetovati brojače, pozvati ručni compaction, sačekati `PUBLISHED` i mirovanje održavanja, ponoviti sva čitanja/skeniranja, pregledati manifest/izlaz, ubiti/restartovati i ponoviti.
- **Obavezni klijentski/logički oracle:** pre, neposredno posle i posle restarta tačno stanje je `alpha=A2, beta=B3, delta=D3, epsilon=E3, gamma=G2` u uređenim skeniranjima.
- **Obavezni fizički/statusni oracle:** odgovor navodi sve izabrane ulazne ID-jeve i jedan nov izlazni ID; manifest atomski uklanja tačno te ulaze i dodaje izlaz; high-water je nepromenjen; brojači pokušaja/objavljivanja compaction-a uvećavaju se po jednom. Inspector izlaza pokazuje jedan zapis sa najvećim rednim brojem po ključu, uređen, sa važećim novim indeksom/filterom.
- **Dozvoljeni ishodi:** stari fizički ulazi smeju kratko ostati dok se reference čitalaca ne oslobode, pa postaju namenjeni samo čišćenju; ID/blokovi izlazne tabele razlikuju se.
- **Zabranjeni ishodi:** logička promena, očuvanje zastarelih verzija u izlazu, poređenje ID-jeva tabela umesto rednih brojeva, pomeranje high-water granice, objavljivanje i izlaza i izabranih ulaza kao živih ili brisanje ulaza pre objavljivanja/bezbednosti čitalaca.
- **Varijacije nastavnog osoblja:** broj/opsezi tabela, izvor pobednika, prazne vrednosti, veličine blokova, aktivni nepovezani upisi i ponovljeni compaction sa manje od dve tabele (`NO_OP`).
- **Pitanja za odbranu:** Zašto compaction ne pomera `flushedThroughSequence`? Pokažite kako k-struko spajanje grupiše jedan preklopljeni ključ.

#### `CP1-CMP-002` — zadržavanje tombstone zapisa tokom compaction-a

**Šta se ovde uči.** Oznaka brisanja ostaje značajna i kada obična čitanja ne vraćaju vrednost. Uklanjanje oznake je zasebna odluka o prikupljanju suvišnih zapisa, odnosno garbage collection, koja zahteva dokaz da starija vrednost ne može da postane vidljiva iz bilo kog relevantnog izvora. Ova kontrolna tačka namerno ne daje takvo pravilo uklanjanja.

**Kako čitati dokaze.** Pregledaj fizičke zapise izlaza i filter, a ne samo rezultate odsustva pri GET upitima. U ovoj zatvorenoj postavci odbacivanje oznake moglo bi da ostavi vidljiv rezultat nepromenjenim, a da ipak prekrši izričit ugovor o zadržavanju.

**Na odbrani — primer obrazloženja.** „Pobednički tombstone zapisi ostaju uređeni zapisi u izlazu, a njihovi ključevi ostaju uključeni u Bloom filter. Da bih jedan bezbedno odbacio, bio bi mi potreban zaseban dokaz o pokrivenosti i vidljivosti koji isključuje svaki izvor starije vrednosti. Ta optimizacija je ovde zabranjena.“ Pokaži zadržane oznake.

**Granica dokaza.** Prolazak dokazuje zadržavanje za pripremljenu postavku. Ne dokazuje opšti algoritam uklanjanja tombstone zapisa, a bilo bi netačno tvrditi da odbacivanje svake oznake nužno odmah vraća vrednost u ovom konkretnom zatvorenom skupu ulaza.

- **Svrha/invarijante:** dokazati I8 i zabranu uklanjanja tombstone zapisa u Checkpoint 1.
- **Postavka:** objaviti T1 sa `alpha=A1, beta=B1`; objaviti kasniju T2 sa `DELETE(alpha)`, `DELETE(ghost)` i `PUT(beta,B2)`. Potvrditi da su pre compaction-a alpha/ghost odsutni, a beta je B2.
- **Postupak:** sažeti dve tabele, pregledati izlazne zapise/filter, čitati i skenirati, restartovati, pa ponovo čitati/skenirati.
- **Obavezni klijentski/logički oracle:** `alpha` i `ghost` ostaju `NOT_FOUND`; `beta=B2`; skeniranja sadrže samo beta u relevantnom opsegu.
- **Obavezni fizički oracle:** compaction izlaz fizički zadržava tombstone zapise sa najvećim rednim brojem za alpha i ghost i uključuje oba ključa u Bloom filter; za beta zadržava B2. Broj zapisa uključuje sva tri zapisa.
- **Dozvoljeni ishodi:** vreme čišćenja T1/T2 i tačan izlazni raspored se razlikuju.
- **Zabranjeni ishodi:** izbacivanje bilo kog tombstone zapisa, oživljavanje A1, tretiranje brisanja ghost kao nepotrebnog, predstavljanje tombstone zapisa kao praznog PUT-a ili izostavljanje tombstone ključeva iz Bloom filtera.
- **Varijacije nastavnog osoblja:** redosled brisanja/vrednosti, brisanje nepostojećeg ključa, dodatni neizabrani/povezani izvori u budućem izmenjenom scenariju i broj restarta.
- **Pitanja za odbranu:** Koji dokaz pokrivenosti bi bio neophodan za uklanjanje tombstone zapisa? Zašto taj dokaz ovde namerno ne postoji?

#### `CP1-CMP-003` — pad posle finalizacije izlaza, pre manifesta

**Šta se ovde uči.** Compaction može da završi zamenski fajl bez potvrđivanja zamene. Do objavljivanja manifesta, izabrane stare tabele i dalje štite bazu. Trajno konačno ime izlaza samo po sebi ne nalaže zamenu tih ulaza.

**Kako čitati dokaze.** Zabeleži stari skup referenci i završen izlaz pre restarta. Oporavak mora da zadrži izabrane ulaze kao merodavne i očisti izlaz kao orphan. Ovo prati pouku flush testa pre objavljivanja, ali ovde podatke štite objavljeni SSTable fajlovi.

**Na odbrani — primer obrazloženja.** „Sinhronizovanje izlaza i njegovog direktorijuma čini kandidatski fajl trajnim. Samo objavljeni manifest može da prenese merodavnost na njega. Ako bih na ovom hook-u obrisao izabrane ulaze, mogao bih da uništim fajlove koje preživeli manifest zahteva.“ Odredi upravo te reference.

**Granica dokaza.** Napušteni izlaz može da sadrži ispravne podatke, ali oporavak ne sme iz njega da zaključi da je operacija završena. Kasnije ponavljanje je novi pokušaj objavljivanja i može da koristi drugi identifikator.

- **Svrha/invarijante:** dokazati da je compaction izlaz orphan dok stari izabrani ulazi ostaju jedini merodavni izvor.
- **Postavka:** najmanje dve preklopljene objavljene SSTable i preuzet stari manifest `M`; aktivirati `compaction.after-output-finalize.before-manifest` sa `CRASH`.
- **Postupak/otkaz:** pokrenuti ručni compaction, izazvati pad na hook-u, dok je proces zaustavljen zabeležiti konačan nereferencirani izlaz i još prisutne ulaze, restartovati, sačekati čišćenje i uporediti kompletan logički model.
- **Obavezni logički oracle:** stanje tačno odgovara modelu pre compaction-a.
- **Obavezni fizički/statusni oracle:** oporavak bira nepromenjen `M`, zadržava svaki izabrani ulaz, klasifikuje/uklanja finalizovani izlaz kao orphan i ne uvećava/ne tvrdi uspešno compaction objavljivanje za operaciju prekinutu padom.
- **Dozvoljeni ishodi:** rezervisani izlazni ID se preskače; ponovni pokušaj sme kasnije proizvesti drugi izlaz.
- **Zabranjeni ishodi:** učitavanje orphan fajla kao živog, brisanje bilo kog izabranog ulaza, pravljenje hibridnog manifesta, logičko dupliranje/gubitak ili neuspeh pokretanja zbog postojanja važećeg nereferenciranog izlaza.
- **Varijacije nastavnog osoblja:** broj/opsezi ulaza, veličina izlaza, aktiviranje pada, prethodna nepovezana tabela i ponovni pokušaj posle oporavka.
- **Pitanja za odbranu:** Koji fajlovi štite logičko stanje na hook-u? Zašto uspešna sinhronizacija direktorijuma izlaza nije dovoljna za merodavnost?

#### `CP1-CMP-004` — pad posle manifesta, pre brisanja ulaza

**Šta se ovde uči.** Posle objavljivanja, stari compaction ulazi su suvišni za nova čitanja. Bezbedno je da ostanu na disku jer manifest, a ne nabrajanje direktorijuma, bira aktivne izvore. Postojećim čitaocima starog pogleda i dalje treba zaštita životnog veka fajlova do završetka.

**Kako čitati dokaze.** Pregledaj novi skup referenci i klasifikuj stare ulaze kao fajlove namenjene samo čišćenju. Ponovljen oporavak mora da nastavi da koristi izlaz bez vraćanja starih verzija. Samo postojanje fajla ne govori da li je tabela aktivna ili tek čeka bezbedno čišćenje.

**Na odbrani — primer obrazloženja.** „Novi manifest je potvrdio zamenu. Novi čitaoci koriste njegov izlaz, dok stari čitalac zadržava zaštićene handle objekte svojih uhvaćenih fajlova do završetka. Brisanje sledi i objavljivanje i to pravilo životnog veka.“ Pokaži mehanizam oslobađanja u svom rešenju.

**Granica dokaza.** Nagli pad procesa prekida čitaoce tog procesa. Opažanje pri restartu proverava merodavnost i čišćenje; objašnjenje bezbednosti čitalaca pre pada dodatno zahteva prikaz implementiranih brava ili mehanizma životnog veka handle objekata.

- **Svrha/invarijante:** dokazati da novi manifest ima prednost, a stari kompletni ulazi postaju bezopasni orphan fajlovi posle atomske zamene.
- **Postavka:** najmanje dve preklopljene tabele i aktiviran `compaction.after-manifest-publish.before-input-delete` sa `CRASH`.
- **Postupak/otkaz:** pokrenuti ručni compaction, izazvati pad na hook-u, restartovati, uporediti model, sačekati čišćenje i ponovo restartovati.
- **Obavezni logički oracle:** tačno stanje pre compaction-a posle oba restarta, sa jednom vidljivom verzijom po ključu i zadržanim tombstone zapisima.
- **Obavezni fizički/statusni oracle:** novi manifest referencira izlaz i nijedan izabrani ulaz. Oporavak validira izlaz, tretira stare ulaze kao orphan fajlove samo za čišćenje, uklanja ih tek kada je bezbedno za čitaoce i nikada ih ponovo ne dodaje nabrajanjem direktorijuma. High-water je nepromenjen.
- **Dozvoljeni ishodi:** stari ulazni fajlovi smeju kratko postojati posle spremnosti ako je čišćenje zbog životnog veka čitalaca odloženo; nikada nisu u merodavnom skupu.
- **Zabranjeni ishodi:** izbor starih ulaza posle potpuno objavljenog manifesta, brojanje oba skupa kao živih, brisanje izlaza, oživljavanje starih verzija ili zahtev za ručnom popravkom.
- **Varijacije nastavnog osoblja:** ponovljeni pad tokom čišćenja, aktivni čitaoci pre otkaza, broj ulaza, tombstone zapisi i ID izlazne tabele.
- **Pitanja za odbranu:** Zašto je ostavljanje starih nepromenljivih ulaza bezbedno? Kako čitalac koji je preuzeo stari pogled završava bez korišćenja obrisanog fajla?

#### `CP1-CMP-005` — trka flush-a i izbora ulaza za compaction

**Šta se ovde uči.** Operacija koja napravi manifest iz starog snapshot-a može slučajno da izbriše nepovezanu tabelu objavljenu u međuvremenu. Bezbedno objavljivanje ili serijalizuje održavanje ili uključuje promene nastale u međuvremenu uz zamenu samo izabranih ulaza.

**Kako čitati dokaze.** Zabeleži identitete izabranih ulaza i poslati flush zahtev, pa dozvoli da se obe operacije završe prema dopuštenoj politici raspoređivanja. Uporedi konačni skup referenci i vrednost novog ključa. Zahtev da flush završi dok je compaction pauziran pogrešno bi odbacio dozvoljeno serijalizovano rešenje.

**Na odbrani — primer obrazloženja.** „Compaction sme da ukloni samo ulaze koje je izabrao i ponovo proverio. Novija generacija manifesta i dalje može da bude upotrebljiva ako su ti ulazi nepromenjeni, a nepovezani dodaci sačuvani. Učitavam aktuelni pogled pod zaštitom objavljivanja umesto da ga prepišem spiskom iz trenutka izbora.“ Isprati tabelu sa novim ključem.

**Granica dokaza.** Ovaj scenario proverava očuvanje pri konstruisanoj trci. Ne zahteva preklopljenu izgradnju fajlova niti daje prednost konkurentnosti nad ispravnom serijalizacijom ili dokumentovanom politikom prijave konflikta i ponavljanja.

- **Svrha/invarijante:** dokazati bezbednost rebase-a/serijalizacije: objavljivač sme zameniti samo svoje izabrane ulaze i mora očuvati nepovezanu tabelu koju je stvorio flush.
- **Postavka:** objaviti dve SSTable sa starim logičkim modelom; zatim ostaviti `PUT(newcomer,N)` u aktivnoj MemTable bez flush-a. Aktivirati `compaction.after-selection.before-output` sa `PAUSE` za jedno aktiviranje.
- **Postupak/otkaz:** pokrenuti ručni compaction i sačekati `TRIGGERED`, uz beleženje izabranih ID-jeva ulaza. Asinhrono pozvati ručni flush dok je compaction pauziran i zabeležiti da je poziv poslat. Još ne zahtevati njegov završetak. Osloboditi compaction. Ako dozvoljena politika vrati `409 MAINTENANCE_CONFLICT`, ponoviti odbijenu operaciju kada se aktivni poziv održavanja završi; inače sačekati njen tekući/uspešan odgovor. Sačekati da obe logičke operacije uspeju i održavanje miruje, pa pregledati konačni manifest, pročitati/skenirati sve stare ključeve i newcomer i restartovati.
- **Obavezni logički oracle:** konačno stanje i stanje posle restarta jednaki su uniji logičkog stanja pre compaction-a i `newcomer=N`.
- **Obavezni fizički/statusni oracle:** izabrani stari ulazi zamenjuju se tačno jednom. U serijalizovanoj osnovi prvo objavljuje compaction, pa flush dodaje svoju tabelu. Pri preklopljenoj izgradnji flush sme objaviti prvi, a compaction radi rebase uz očuvanje nove nepovezane tabele. Konačni manifest je kompletan i referencira svaki potreban izlaz, bez izgubljene tabele.
- **Dozvoljeni ishodi:** flush ostaje blokiran do oslobađanja compaction-a, objavljuje dok je on pauziran ili vraća dokumentovani konflikt i uspeva pri obaveznom ponovnom pokušaju. Redosled generacija manifesta i ID-jevi izlaza se razlikuju.
- **Zabranjeni ishodi:** compaction objavljuje zastareo manifest koji uklanja flush tabelu, flush ponovo uvodi izabrane ulaze, deadlock, dupliran/izgubljen newcomer, zamena tabele van izabranog skupa ili korišćenje jednakosti generacije manifesta kao jedinog pravila ponovne validacije.
- **Varijacije nastavnog osoblja:** broj izabranih tabela, preklapanje opsega ključeva flush-a, operacija koja prva počinje, dodatno nepovezano objavljivanje i serijalizovan ili preklopljen dizajn tima.
- **Pitanja za odbranu:** Identifikujte tačno koje ID-jeve compaction sme ukloniti. Zašto viša generacija manifesta i dalje dozvoljava bezbedan rebase umesto automatskog prekida?

### 29.6 Provera sa stanjem i randomizovana provera

| ID | Scenario | Obavezni oracle |
|---|---|---|
| `CP1-MDL-001` | Najmanje 10 000 nasumičnih operacija sa zadatim seed-om, uz periodični flush, compaction i restart | Svaki `GET`/`SCAN` i konačno stanje odgovaraju referentnom modelu u memoriji. |
| `CP1-MDL-002` | Raspored padova sa zadatim seed-om nad obaveznim failpoint-ima | Svaka potvrđena operacija preživljava; dvosmislene operacije poštuju dozvoljeni skup; baza se uvek oporavlja ili izričito otkriva ubrizgano oštećenje. |
