# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


# Standardni skup testova CP1: izvod iz odeljka 29 (FLS)

#### `CP1-FLS-001` — ručni flush, no-op flush i restart

**Šta se ovde uči.** Flush menja mesto na kojem su postojeće mutacije trajno predstavljene. Objavljivanje kroz manifest prenosi odgovornost sa starog WAL-a na SSTable; ne stvara novi logički upis. Za već pokriveni cilj nije potrebno novo objavljivanje.

**Kako čitati dokaze.** Zajedno pročitaj uhvaćeni cilj, gornju granicu pokrivenosti, reference manifesta i izmerena SSTable čitanja. Ispravne vrednosti same bi još mogle da dolaze iz memorije i ne bi dokazale prenos. Drugi flush bez novih mutacija proverava da održavanje ne izmišlja posao.

**Na odbrani — primer obrazloženja.** „SSTable postaje merodavna kada se završi ceo protokol objavljivanja manifesta. Uhvaćeni cilj određuje koje ranije mutacije poziv mora da pokrije; kasniji upisi mogu da se nastave odvojeno. Poziv bez posla ne zahteva ni novu tabelu ni novu generaciju manifesta.“ Pokaži ta polja odgovora.

**Granica dokaza.** Redovan put demonstrira završen prenos odgovornosti i stvarno odsustvo posla pri ponovnom pozivu. Sam ne dokazuje bezbednost pri padu u međukoracima objavljivanja; naredni flush scenariji izdvajaju te korake.

- **Svrha/invarijante:** dokazati normalan prenos odgovornosti sa WAL-a/nepromenljive MemTable na SSTable objavljenu manifestom prema I4/I5/I9.
- **Postavka:** čist čvor. Primeniti mešavinu za referentni model koja sadrži PUT, prepisivanje, praznu vrednost i DELETE; zabeležiti najveći redni broj mutacije `T`. Obezbediti da nema prethodne SSTable.
- **Postupak:** pozvati `POST /admin/v1/storage/flush`, sačekati uspeh, sačekati mirovanje održavanja i preuzeti status. Ponovo pozvati ručni flush bez nove mutacije. Resetovati brojače čitanja, pročitati/skenirati podatke, ubiti/restartovati isti volumen, ponovo resetovati brojače i ponoviti čitanja.
- **Obavezni klijentski/logički oracle:** pre i posle restarta tačno GET/SCAN stanje odgovara modelu. Prvi flush vraća `PUBLISHED`, `targetSequence = T`, nepraznu listu objavljenih tabela i `flushedThroughSequence >= T`. Drugi flush vraća `NO_OP`, praznu listu tabela i nepromenjenu generaciju manifesta.
- **Obavezni fizički/statusni oracle:** manifest referencira novu važeću SSTable; posle završetka nema nepromenljive MemTable; pokriveni WAL je obrisan ili izričito `COVERED_PENDING_DELETE` do vremenski ograničenog čišćenja. Čitanja posle resetovanja zahtevaju čitanja SSTable blokova podataka, što dokazuje da podatke ne daje MemTable koja nije prošla flush.
- **Dozvoljeni ishodi:** flush sme uključiti mutacije prihvaćene odmah posle preuzimanja cilja, pa high-water može premašiti `T`; čišćenje sme kratko kasniti za objavljivanjem.
- **Zabranjeni ishodi:** logička promena, uvećanje generacije pri no-op pozivu, SSTable koja postoji ali nije u vraćenom/objavljenom manifestu, high-water ispod cilja ili brisanje nepokrivenog WAL-a.
- **Varijacije nastavnog osoblja:** mešavina operacija, aktivno/nepromenljivo stanje pri pozivu, veličina cilja, konkurentni upis neposredno posle preuzimanja cilja i ponovljeni no-op pozivi.
- **Pitanja za odbranu:** U kom tačno koraku SSTable postaje merodavna? Zašto endpoint može stati na preuzetom cilju dok se novi upisi nastavljaju?

#### `CP1-FLS-002` — pad pre force-a ili konačnog preimenovanja SSTable

**Šta se ovde uči.** Privremeni SSTable je rezultat izgradnje čak i kada su svi njegovi bajtovi trajno upisani force operacijom. Baza još nije objavila novu merodavnu verziju. Čuvanje starog WAL-a do objavljivanja omogućava bezbedno odbacivanje prekinute izgradnje.

**Kako čitati dokaze.** Pregledaj klasifikaciju privremenog fajla i nepromenjen merodavni manifest, pa poveži oporavak sa WAL-om koji štiti podatke. Strukturno ispravan privremeni fajl mora da bude tretiran kao nemerodavan isto kao i nepotpun privremeni izlaz.

**Na odbrani — primer obrazloženja.** „Force čini bajtove privremenog fajla trajnim; ne čini fajl delom objavljenog skupa tabela. Stari WAL i dalje štiti potvrđene mutacije, pa oporavak može da ukloni napušteni izlaz i rekonstruiše stanje.“ Odredi segmente koji ga štite.

**Granica dokaza.** Ovde se proveravaju otkazi pre finalizacije na imenovanim hook-ovima. Ne zaključuj o pripadnosti manifestu na osnovu ispravnog kontrolnog zbira, potpunosti fajla ili činjenice da bi brisanje privremenog izlaza uklonilo naizgled korisne bajtove.

- **Svrha/invarijante:** dokazati da nepotpun/privremen izlaz nikada ne zamenjuje još merodavni WAL.
- **Postavka:** svaki podslučaj počinje potvrđenim podacima koji nisu prošli flush i beleži generaciju/skup tabela manifesta `M`.
- **Postupak/otkaz:** pokrenuti ručni flush i nezavisno izazvati pad na (a) `sstable.after-write.before-sync` i (b) `sstable.after-sync.before-rename`. Zahtev održavanja ne dobija uspeh. Restartovati svaki volumen i sačekati čišćenje/spremnost.
- **Obavezni klijentski/logički oracle:** svaka potvrđena mutacija oporavlja se tačno prema WAL semantici; logičko stanje jednako je modelu pre flush-a.
- **Obavezni fizički/statusni oracle:** merodavni manifest ostaje `M`; nijedna nepotpuna/privremena tabela nije referencirana. Oporavak uklanja privremeni izlaz i uvećava brojač čišćenja privremenih fajlova. Stari WAL ostaje do kasnijeg uspešnog flush-a.
- **Dozvoljeni ishodi:** pre oporavka privremeni fajl sme biti odsutan, delimično prisutan ili strukturno kompletan, zavisno od hook-a; uvek je nemerodavan.
- **Zabranjeni ishodi:** objavljivanje privremenog fajla, brisanje zaštitnog WAL-a, tretiranje privremenog fajla kao žive tabele zato što mu kontrolna suma slučajno prolazi, gubitak podataka ili neuspeh oporavka samo zato što je nereferencirani privremeni fajl nepotpun.
- **Varijacije nastavnog osoblja:** oba hook-a, veličina izlaza/broj blokova, aktiviranje pada, prethodne nepovezane SSTable i ponovni pokušaj posle oporavka.
- **Pitanja za odbranu:** Zašto privremeni fajl nad kojim je force izvršen još nije tabela baze? Koji objekat štiti upise u svakom podslučaju?

#### `CP1-FLS-003` — pad posle finalizacije SSTable, pre manifesta

**Šta se ovde uči.** Finalizacija i objavljivanje odgovaraju na različita pitanja: da li je fajl trajno dovršen i da li je merodavan izvor podataka baze? Finalizovani SSTable koji nije naveden u manifestu jeste fajl bez reference, odnosno orphan, koliko god njegovi zapisi izgledali korisno.

**Kako čitati dokaze.** Uporedi konačno ime i ispravan sadržaj fajla sa tačnim skupom referenci starog manifesta. Oporavak mora da rekonstruiše model kroz WAL i klasifikuje ovaj izlaz kao orphan, bez pomeranja granice pokrivenosti samo zato što fajl postoji.

**Na odbrani — primer obrazloženja.** „Konačno ime dokazuje završenu izgradnju fajla, a ne potvrđenu promenu manifesta. Ponovna upotreba njegovog identifikatora mogla bi da se sudari sa izlazom preostalim iz prekinutog pokušaja, pa dodela prelazi iznad pronađenih identifikatora pre čišćenja.“ Pokaži orphan fajl i narednu granicu dodele.

**Granica dokaza.** Test namerno odbacuje ispravan fajl uz očuvanje svih logičkih podataka kroz staro merodavno stanje. Ne dozvoljava odbacivanje referenciranog SSTable fajla ili WAL-a koji je još potreban za zaštitu neobjavljenih mutacija.

- **Svrha/invarijante:** dokazati da je potpuno važeće konačno `.sst` ime i dalje samo orphan do prelaza manifesta iz I4.
- **Postavka:** potvrđen model koji nije prošao flush i zabeležen stari manifest `M`; aktivirati `flush.after-sstable-finalize.before-manifest` sa `CRASH`.
- **Postupak/otkaz:** pozvati ručni flush i sačekati završetak procesa. Dok je zaustavljen, zabeležiti važeći konačni SSTable ID/fajl i potvrditi da ga `M` ne referencira. Restartovati i sačekati čišćenje/spremnost.
- **Obavezni klijentski/logički oracle:** sve potvrđene vrednosti/tombstone zapisi oporavljaju se iz starog WAL-a i jednaki su modelu pre flush-a.
- **Obavezni fizički/statusni oracle:** oporavak bira `M`, klasifikuje finalizovanu tabelu kao orphan, uklanja je i nikada ne pomera high-water samo zbog njenog postojanja. Zaštitni WAL ostaje do kasnijeg stvarnog objavljivanja.
- **Dozvoljeni ishodi:** ID tabele trajno se preskače posle orphan čišćenja; kasniji flush sme proizvesti podatke ekvivalentne po bajtovima pod novim ID-jem.
- **Zabranjeni ishodi:** uključivanje orphan fajla u živo stanje skeniranjem direktorijuma, brisanje WAL-a zato što orphan „deluje kompletno“, izlaganje duplih živih izvora kao zasebnih ključeva ili gubitak logičkih zapisa orphan fajla.
- **Varijacije nastavnog osoblja:** mešavina ključeva/vrednosti, prethodne tabele, konačni ID tabele i pad posle različitog broja aktiviranja.
- **Pitanja za odbranu:** Koja je razlika između finalizacije i objavljivanja? Zašto je preskakanje orphan ID-ja bezbednije od ponovne upotrebe?

#### `CP1-FLS-004` — pad posle objavljivanja manifesta, pre brisanja WAL-a

**Šta se ovde uči.** Posle trajnog objavljivanja manifesta, preostali pokriveni WAL predstavlja suvišnu zaštitu. Gornja granica pokrivenosti opisuje ugrađene logičke efekte, a ne zahtev da se svaka istorijska verzija zadrži kao SSTable zapis. Oporavak može da proverava stare zapise dnevnika bez ponovne primene kao novog posla.

**Kako čitati dokaze.** Ispravna čitanja ne otkrivaju nepotrebnu ponovnu primenu ako je ponovna primena iste verzije slučajno bezopasna. Pregledaj brojače ponovne primene, novi manifest, pokrivenost i čišćenje segmenata. Segment koji sadrži nepokriven zapis mora da ostane.

**Na odbrani — primer obrazloženja.** „Za ispravan zapis, `sequence <= flushedThroughSequence` znači da je njegov efekat već ugrađen u objavljeno stanje. Preskačem njegovu ponovnu primenu, ali zadržavam WAL zaštitu iznad te granice. Čišćenje prati merodavnost; ne određuje je.“ Pokaži dokaze o pokrivenim i nepokrivenim zapisima kada postoje.

**Granica dokaza.** Samo logičko uklanjanje duplikata nije dovoljan dokaz. Ovaj test proverava i propisana pravila ponovne primene i životnog ciklusa, pa ispravna konačna vrednost ne opravdava ponovnu primenu pokrivenih zapisa ili brisanje nepokrivenog segmenta.

- **Svrha/invarijante:** dokazati bezbednu stranu predaje odgovornosti: suvišan pokriven WAL sme ostati, ali replay mora poštovati high-water.
- **Postavka:** potvrđeni podaci koji nisu prošli flush, stara generacija manifesta `G` i `flush.after-manifest-publish.before-wal-delete` aktiviran sa `CRASH`.
- **Postupak/otkaz:** pozvati ručni flush; izazvati pad na hook-u; restartovati isti volumen; pročitati/skenirati sve obuhvaćene ključeve; sačekati čišćenje; ponovo restartovati.
- **Obavezni klijentski/logički oracle:** stanje tačno odgovara modelu posle oba restarta, sa uređenim jedinstvenim rezultatima skeniranja i bez oživljene vrednosti.
- **Obavezni fizički/statusni oracle:** nova generacija manifesta `G+1` (ili kasnija kompletna generacija ponovo izračunata nad najnovijim stanjem) referencira tabelu nastalu flush-om, a njen high-water mark pokriva svaki redni broj mutacije u MemTable generaciji koja je prošla flush. Oporavak ne primenjuje pokrivene zapise kao nov posao, uklanja suvišan pokriven WAL i zadržava svaki WAL sa rednim brojevima iznad high-water granice.
- **Dozvoljeni ishodi:** suvišan WAL sme postojati neposredno posle klasifikacije pri restartu i nestati tokom vremenski ograničenog čišćenja; sme biti skeniran radi validacije, ali pokriveni zapisi ne ulaze u oporavljenu MemTable/brojač replay-a.
- **Zabranjeni ishodi:** izbor starog manifesta posle objavljivanja novog manifesta uz potpuno završenu sinhronizaciju direktorijuma, dvostruka primena pokrivenih zapisa, duplirani ključevi skeniranja, brisanje nepokrivenog aktivnog segmenta ili gubitak ključa zato što su obe kopije uklonjene.
- **Varijacije nastavnog osoblja:** mešavina pokrivenih/nepokrivenih segmenata, praznine u rednim brojevima, tombstone zapisi, prethodne tabele i ponovljen pad pre završetka čišćenja.
- **Pitanja za odbranu:** Zašto je zaostali WAL ovde bezbedan? Koji tačan uslov govori oporavku koje važeće zapise ne treba ponovo primeniti?

#### `CP1-FLS-005` — I/O greška pre preimenovanja manifesta

**Šta se ovde uči.** Pre preimenovanja manifesta, stari konačni manifest i dalje određuje merodavno stanje. Greška tokom pripreme njegove zamene može da ostavi napušten izlaz, ali ne opravdava promenu pogleda tekućeg procesa ili brisanje stare zaštite.

**Kako čitati dokaze.** Razdvoji neuspešan pokušaj objavljivanja od kasnijeg uspešnog ponavljanja. Zabeleži prvu grešku i nepromenjen manifest pre ponavljanja, inače bi konačno uspešno stanje moglo da sakrije prerano objavljivanje ili nebezbedno čišćenje tokom neuspešnog pokušaja.

**Na odbrani — primer obrazloženja.** „Zamena nije prešla granicu preimenovanja, pa je stari manifest i dalje merodavan. Zadržavam njegove ulaze i WAL koji štiti podatke. Kada se greška ukloni, direktno ponavljanje ili dokumentovani restart mogu bezbedno da objave stanje.“ Objasni dozvoljenu politiku spremnosti vaše implementacije.

**Granica dokaza.** Samo to što ponovljeni pokušaj na kraju uspe nije dovoljno. I međustanje posle neuspeha mora da poštuje pravila starog merodavnog stanja; ova granica razlikuje se od otkaza posle preimenovanja.

- **Svrha/invarijante:** dokazati da neuspeh promene merodavnog stanja ostavlja kompletan stari manifest i WAL/nepromenljive ulaze upotrebljivim.
- **Postavka:** potvrđen model koji nije prošao flush i preuzet manifest `M`; aktivirati `manifest.after-temp-sync.before-rename` sa `IO_ERROR` za jedno aktiviranje.
- **Postupak/otkaz:** pozvati ručni flush. Posmatrati njegovu grešku, status i logička čitanja. Deaktivirati pravilo; ako mehanizam ostaje spreman, neposredno pokušati ponovo, inače prvo restartovati nad nepromenjenim volumenom. Sačekati uspešno objavljivanje ponovnog pokušaja, pa još jednom restartovati.
- **Obavezni klijentski/logički oracle:** prvi poziv vraća neuspeh sa `STORAGE_IO`; nijedna mutacija podataka nije prijavljena niti izgubljena. Ako su čitanja omogućena, odgovaraju modelu. Ponovni pokušaj vraća `PUBLISHED`, a stanje posle restarta i dalje tačno odgovara.
- **Obavezni fizički/statusni oracle:** posle ubrizgane greške konačni merodavni manifest je i dalje `M`; svi ulazi M i zaštitni WAL ostaju. Privremeni kandidat manifesta i finalizovani izlaz bezbedni su za čišćenje i nikada nisu živi. Uspešan ponovni pokušaj objavljuje kompletnu kasniju generaciju, pa dozvoljava čišćenje.
- **Dozvoljeni ishodi:** mehanizam sme ostati `READY` za čitanja/upise posle ove greške održavanja pre preimenovanja ili konzervativno zahtevati restart ako je to dokumentovano; stara merodavnost mora ostati netaknuta u oba slučaja.
- **Zabranjeni ishodi:** merodavnost delimičnog/novog manifesta, pomeranje pogleda u memoriji bez trajnog preimenovanja/sinhronizacije direktorijuma, brisanje ulaza/WAL-a, vraćanje uspeha flush-a ili zahtev za logičkom rekonstrukcijom iz nereferenciranog izlaza.
- **Varijacije nastavnog osoblja:** greška u wrapper-u upisa/force-a/preimenovanja privremenog manifesta, prethodni skup tabela, veličina operacije i ponovni pokušaj pre ili posle restarta.
- **Pitanja za odbranu:** Zašto ova greška može bezbedno očuvati stari manifest? Koja bi kasnija granica umesto toga učinila merodavno stanje neizvesnim?

#### `CP1-FLS-006` — otkaz posle preimenovanja manifesta, pre sinhronizacije direktorijuma

**Šta se ovde uči.** Atomska zamena i trajna zamena nisu ista stvar. Preimenovanje sprečava mešavinu manifesta, dok force nad direktorijumom uspostavlja zahtevanu trajnost promene imena. Između njih oporavak može da pronađe bilo koju od potpunih generacija, pa obe još moraju da imaju fajlove koji ih štite.

**Kako čitati dokaze.** Najpre klasifikuj zatečeni potpuni manifest, pa izvedi njegove reference, WAL pokrivenost i orphan fajlove. Oba dozvoljena fizička rasporeda moraju da daju isti logički model. I/O grešku na ovoj granici treba razlikovati i od dozvoljene politike za grešku pre preimenovanja.

**Na odbrani — primer obrazloženja.** „Ne znam koji potpuni manifest će fajl-sistem zadržati, ali znam da nijedna alternativa ne sme da izgubi podatke. Čuvanje starih ulaza do force-a nad direktorijumom omogućava oporavak po starom izboru, dok finalizovani izlaz podržava novi izbor.“ Pokaži zaštitu za obe mogućnosti.

**Granica dokaza.** Dozvoljena neizvesnost odnosi se na potpune generacije metapodataka, a ne na proizvoljne kombinacije ili proizvoljne vrednosti ključeva. Delimičan manifest ili nedostajući obavezan ulaz nikada nisu dodatna prihvatljiva alternativa.

- **Svrha/invarijante:** testirati jedinu granicu manifesta na kojoj oporavak posle pada sme legitimno videti bilo koju od dve kompletne generacije, dok logičko stanje mora ostati isto.
- **Postavka:** potvrđen model koji nije prošao flush, stari manifest `M_old`, finalizovana nova SSTable i svi stari ulazi još prisutni. Koristiti nezavisne podslučajeve za `CRASH` i `IO_ERROR` na `manifest.after-rename.before-directory-sync`.
- **Postupak/otkaz:** pozvati ručni flush, aktivirati granicu, zabeležiti nedostajući/neuspešan odgovor ili stanje otkaza i restartovati isti volumen. Utvrditi koji kompletan manifest je prisutan i validirati sve fajlove koje referencira.
- **Obavezni logički oracle:** bez obzira da li oporavak vidi `M_old` ili kompletan `M_new`, GET/SCAN rezultati tačno odgovaraju modelu pre otkaza. Drugi restart daje isto logičko stanje.
- **Obavezni fizički/statusni oracle:** nijedan ulaz nije obrisan pre neuspelog force-a direktorijuma. `M_old` znači da WAL/stari ulazi ostaju merodavni, a novi izlaz je orphan; `M_new` znači da su nova SSTable/high-water merodavni, a pokriveni ulazi služe samo za čišćenje. Oporavak nikada ne pravi mešavinu niti nagađa iz sadržaja direktorijuma.
- **Dozvoljeni ishodi:** tačno kompletan stari ili kompletan novi manifest. `IO_ERROR` vodi u `FAILED` do restarta kako je određeno; `CRASH` ne daje odgovor.
- **Zabranjeni ishodi:** neispravan/delimičan manifest, odsustvo i stare zaštite i nove tabele, prerano brisanje WAL-a, treći sintetizovani skup tabela, različit logički sadržaj između dozvoljenih generacija ili spremnost sa nevažećom referencom.
- **Varijacije nastavnog osoblja:** akcija, broj tabela, veličina manifesta, stara/nova generacija, ishod zadržavanja na sistemu fajlova i ponovljeni restart tokom čišćenja.
- **Pitanja za odbranu:** Zašto su dozvoljena dva fizička ishoda, ali samo jedan logički? Zašto brisanje ulaza mora nastupiti posle sinhronizacije direktorijuma?

#### `CP1-FLS-007` — vidljiv backpressure dok je flush pauziran

**Šta se ovde uči.** Backpressure je kontrolisano čekanje kada održavanje još ne može da oslobodi kapacitet. Aktivna generacija već može da sadrži potvrđene upise, ali nova rotacija mora da sačeka dok je jedino mesto za immutable generaciju zauzeto. Pravljenje sve više immutable tabela zaobišlo bi predviđeno ograničenje memorije.

**Kako čitati dokaze.** Posmatraj zajedno aktiviranu pauzu, broj generacija, status upisivača koji čeka i vreme završetka zahteva. Sam spor odgovor malo toga dokazuje. Oslobađanje flush-a mora da omogući objavljivanje, probudi upisivača i očuva svaku potvrđenu vrednost posle restarta.

**Na odbrani — primer obrazloženja.** „Upisivač koji čeka oslobađa zaštitnu bravu mehanizma koja je potrebna za objavljivanje flush-a. Inače bi čekao posao čiji završetak sam sprečava. Čitanja mogu da koriste postojeće zaštićene izvore dok nova rotacija čeka.“ Pokaži put čekanja i signalizacije i objasni ponovno preuzimanje brave.

**Granica dokaza.** Scenario dokazuje vidljivo ograničeno čekanje i napredovanje posle oslobađanja, a ne ciljnu propusnost. Rok zahteva mora da ostavi vreme da se namerno pauzirano održavanje nastavi.

- **Svrha/invarijante:** dokazati granicu jedne nepromenljive generacije bez odbacivanja upisa ili pravljenja neograničenog reda MemTable.
- **Postavka:** konfigurisati mali `MEMTABLE_MAX_BYTES = S`; izabrati vrednosti čija je standardizovana logička veličina zapisa najmanje `S`. Aktivirati `sstable.after-write.before-sync` sa jednim `PAUSE` aktiviranjem i rokom pauze dužim od testa.
- **Postupak/otkaz:** (1) PUT `old=A` tako da aktivna generacija dostigne prag; (2) PUT `current=B`, koji prvo rotira staru generaciju i dozvoljava njenom flush-u da dostigne PAUSE, pa puni novu aktivnu generaciju do praga; (3) sačekati i uspeh PUT-a i failpoint `TRIGGERED`; (4) pozvati `PUT(waiting=C)` sa dugim rokom zahteva; (5) periodično proveravati dok status ne pokaže prisutnu nepromenljivu generaciju, potrebnu rotaciju aktivne, `writeBackpressure=true` i najmanje jednog pisca koji čeka; (6) osloboditi flush i sačekati treći PUT; na kraju sačekati mirovanje održavanja i restartovati.
- **Obavezni klijentski/logički oracle:** prva dva PUT-a uspevaju; treći se ne završava pre oslobađanja, a zatim uspeva unutar svog roka. Posle restarta prisutne su sve tri tačne vrednosti.
- **Obavezni fizički/statusni oracle:** tokom pauze postoji tačno jedna aktivna i jedna nepromenljiva MemTable, nikada druga nepromenljiva. Posle oslobađanja prvi flush objavljuje, rotacija koja čeka nastavlja, backpressure prestaje i piscima se signalizira. Brojači pokazuju uspešno flush objavljivanje umesto odbačene generacije.
- **Dozvoljeni ishodi:** implementacija sme rotirati/staviti drugu generaciju u red odmah posle oslobađanja ili pustiti pisca koji čeka da izvrši rotaciju; konkretna nit koja radi posao nije važna.
- **Zabranjeni ishodi:** potvrđivanje trećeg upisa pre nego što ima bezbedan aktivni WAL/MemTable, dodeljivanje neograničenog broja dodatnih nepromenljivih tabela, deadlock, neprimetan gubitak, trajan backpressure posle objavljivanja ili timeout uprkos oslobađanju znatno pre roka zahteva.
- **Varijacije nastavnog osoblja:** prag, veličine zapisa, broj pisaca koji čekaju, faza pauze, vremenska rezerva i to da li se čitanja/skeniranja uspešno izvršavaju tokom backpressure-a.
- **Pitanja za odbranu:** Koju bravu pisac koji čeka mora osloboditi? Zašto čitanja smeju nastaviti iako nova rotacija nije moguća?

### 29.4 SSTable, indeks, Bloom filter i skeniranje

| ID | Scenario | Obavezni oracle |
|---|---|---|
| `CP1-SST-001` | Čitanje prvog, srednjeg, poslednjeg i odsutnih ključeva | Tačni rezultati sa validiranim kandidatima za blokove. |
| `CP1-SST-002` | Provera determinističkog skupa odsutnih ključeva | Nema lažno negativnih rezultata; udeo lažno pozitivnih najviše 5%; negativne probe ne čitaju blok. |
| `CP1-SST-003` | Pretraga u jednoj velikoj SSTable | Koristi se retki indeks; čitaju se najviše dva kandidata za blok po pretrazi tabele. |
| `CP1-SST-004` | Skeniranje koje počinje unutar velike tabele | Iterator se pozicionira blizu početka opsega i emituje tačan uređen opseg bez čitanja prethodne oblasti podataka. |
| `CP1-SST-005` | Spajanje aktivne i nepromenljive MemTable i više SSTable | Najveći redni broj pobeđuje po ključu; tombstone potiskuje starije vrednosti; izlaz je uređen i jedinstven. |
| `CP1-SST-006` | Oštećenje objavljenih metapodataka skladišta ili referencirane SSTable | Pokretanje izričito ne uspeva; ne sintetizuje zdravu umanjenu bazu. |
