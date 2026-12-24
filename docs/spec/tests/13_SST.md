# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


# Standardni skup testova CP1: izvod iz odeljka 29 (SST)

#### `CP1-SST-001` — čitanje prvog, srednjeg, poslednjeg i odsutnih ključeva

**Šta se ovde uči.** Tačkasto čitanje sužava pretragu po fazama: opseg tabele, Bloom filter, retki indeks, pa provereni kandidatski blokovi i tačno poređenje ključa. Svaka faza ima drugačiju ulogu. Pozitivan rezultat filtera samo dozvoljava nastavak pretrage; ne dokazuje da ključ postoji.

**Kako čitati dokaze.** Odvojeno uporedi priraštaje brojača za prisutne ključeve, odsutne ključeve unutar opsega i ključeve izvan opsega. Isti odgovor o odsustvu može da nastane različitim ispravnim putevima. Prvi i poslednji ključ proveravaju i granične proračune koje bi čitanje srednjeg ključa moglo da propusti.

**Na odbrani — primer obrazloženja.** „Odbacivanje po opsegu može potpuno da preskoči filter. Negativan Bloom rezultat izbegava čitanje blokova podataka, dok pozitivan i dalje zahteva indeks, proveru bloka i tačno poređenje ključa. Ako provera bloka ne uspe, prijavljujem oštećenje podataka umesto odsustva.“ Prati jedan upit kroz ove odluke.

**Granica dokaza.** Ovi upiti proveravaju osnovnu ispravnost i ograničen broj čitanja za pripremljenu postavku. Ne mere odnos lažno pozitivnih rezultata niti iscrpno proveravaju pozicioniranje u velikoj tabeli; to rade naredni scenariji.

- **Svrha/invarijante:** dokazati osnovni lanac SSTable pretrage — opseg, Bloom, retki indeks, ograničeno čitanje bloka, kontrolna suma, tačno poređenje ključa — i semantiku greške iz I7.
- **Postavka:** upisati najmanje 300 uređenih logičkih ključeva `k0000..k0299` sa različitim binarnim vrednostima, ručno izvršiti flush u jednu SSTable, sačekati čišćenje i restartovati tako da aktivna MemTable bude prazna. Zabeležiti granice tabele i indeks blokova inspector-om.
- **Postupak:** nezavisno resetovati brojače i izvršiti GET za `k0000`, `k0150`, `k0299`, odsutan ključ unutar opsega kao `k0150x` i ključ van opsega. Zabeležiti odgovor i razliku brojača za svaki.
- **Obavezni klijentski/logički oracle:** tri prisutna ključa vraćaju tačne bajtove; oba odsutna ključa vraćaju `404 NOT_FOUND`.
- **Obavezni fizički/brojački oracle:** svaka pretraga prisutnog ključa unutar opsega konsultuje Bloom/indeks i učitava najviše dva validirana kandidata za blok. Odsutan ključ unutar opsega daje ili Bloom negativan rezultat i nula čitanja blokova ili dozvoljeni lažno pozitivan rezultat i najviše dva čitanja. Ključ van opsega ne čita blok i ne mora konsultovati Bloom.
- **Dozvoljeni ishodi:** odsutan ključ unutar opsega sme biti Bloom-negativan ili lažno pozitivan; odsustvo se utvrđuje samo posle dozvoljenog puta.
- **Zabranjeni ishodi:** skeniranje/učitavanje celog fajla posle resetovanja brojača, više od dva kandidata za blok po tabeli, vraćanje `NOT_FOUND` pri grešci kontrolne sume/kratkog čitanja, neuspeh za granični ključ ili približni/bajtovi izmenjeni string konverzijom.
- **Varijacije nastavnog osoblja:** veličina tabele, pakovanje blokova, prvi/poslednji ključevi, položaj odsutnog ključa, vrednosti uključujući praznu i fizički ključ sa tombstone zapisom.
- **Pitanja za odbranu:** Zašto Bloom prethodi I/O čitanju indeksiranog bloka? Zašto tačno poređenje i dalje mora slediti pozitivan Bloom rezultat?

#### `CP1-SST-002` — lažno negativni i lažno pozitivni rezultati Bloom filtera

**Šta se ovde uči.** Bloom filter prihvata povremena nepotrebna čitanja u zamenu za jeftino odbacivanje sigurno odsutnih ključeva. Lažno negativni rezultati sakrili bi stvarne zapise. I tombstone ključevi moraju da uđu u filter jer skriveno brisanje može da omogući starijoj vrednosti da pobedi pri pretrazi drugih izvora.

**Kako čitati dokaze.** Poznatim skupom fizičkih ključeva proveri da nijedan sačuvan zapis nije odbačen. Zasebno generisanim odsutnim skupom unutar granica tabele izmeri lažno pozitivne rezultate. Odbacivanje izvan opsega ne sme da se računa kao učinak filtera, a stalno vraćanje pozitivnog rezultata mora da obori test.

**Na odbrani — primer obrazloženja.** „Lažno pozitivan rezultat košta čitanje kandidatskog bloka i završava se tačnom proverom odsustva ključa. Lažno negativan preskače stvarnu verziju, možda tombstone, pa može da promeni odgovor. Naši brojači povezuju pozitivne upite sa stvarnim čitanjima blokova.“ Pokaži odnos i negativan put bez čitanja.

**Granica dokaza.** Izmereni odnos važi za ovaj deterministički uzorak i zadatu granicu. Prolazak ne znači da lažno pozitivnih rezultata nikada nema, a logičko odsustvo pri GET upitu samo po sebi ne dokazuje da su tombstone ključevi uključeni u filter.

- **Svrha/invarijante:** dokazati da je Bloom pravi ograničeni probabilistički filter, nikada merodavni izvor koji može sakriti sačuvanu vrednost/tombstone.
- **Postavka:** napraviti jednu SSTable sa najmanje `N=2,000` fizički sačuvanih različitih ključeva, uključujući PUT zapise, prazne vrednosti i tombstone zapise. Generisati najmanje `M=10,000` determinističkih odsutnih ključeva strogo unutar min/max opsega tabele. Generisani očekivani skupovi nezavisni su od produkcionog Bloom koda.
- **Postupak:** na nivou komponente proveriti produkcioni Bloom reader za svaki fizički sačuvan ključ poznatog pripremljenog skupa. Zatim resetovati brojače i poslati pojedinačne GET zahteve za svih `M` odsutnih ključeva normalnim putem mehanizma.
- **Obavezni klijentski/logički oracle:** svaki GET odsutnog ključa vraća `NOT_FOUND`; direktna proba filtera vraća „možda prisutan“ za svaki sačuvan ključ, uključujući tombstone zapise.
- **Obavezni brojački/statistički oracle:** `bloomNegativeSkips + bloomPositiveProbes = M` za jednu konsultovanu tabelu. `bloomPositiveProbes / M <= 0.05`. Negativne probe ne izazivaju učitavanje bloka, što se pokazuje sa `sstableDataBlocksRead <= 2 * bloomPositiveProbes`; filter koji uvek odgovara pozitivno pada na odnosu.
- **Dozvoljeni ishodi:** bilo koji deterministički lažno pozitivan podskup unutar granice od 5%; pozitivna proba odsutnog ključa sme pročitati jedan ili dokumentovani granični maksimum od dva bloka.
- **Zabranjeni ishodi:** bilo koji lažno negativan rezultat, izostavljanje tombstone zapisa pri izgradnji, nasumičan procesni seed koji menja rezultate između izvršavanja, čitanje blokova posle negativnog rezultata, zamenski filter koji uvek odgovara pozitivno ili brojanje odbacivanja van opsega kao Bloom negativnog rezultata.
- **Varijacije nastavnog osoblja:** seed, `N`, `M`, raspodela ključeva, udeo tombstone zapisa, metapodaci verzije heša i broj tabela uz očuvanje zasebno merljive ciljne tabele.
- **Pitanja za odbranu:** Zašto lažno negativan rezultat može izgubiti podatke, dok lažno pozitivan samo košta I/O? Zašto ključevi sa tombstone zapisima moraju ući u filter?

#### `CP1-SST-003` — ograničena pretraga retkim indeksom u velikoj tabeli

**Šta se ovde uči.** Retki indeks čuva podatke za pronalaženje blokova umesto potpune memorijske kopije svakog zapisa. Njegova svrha je da pronađe mali kandidatski region čak i kada se traženi ključ nalazi blizu kraja velike tabele.

**Kako čitati dokaze.** Posle resetovanja brojača poveži izabrani prethodnički unos indeksa sa njegovim pomerajem u fajlu i stvarno traženim blokovima. Validacija pri pokretanju je zaseban interval. Pogodak u kešu operativnog sistema ne uklanja logički zahtev mehanizma za čitanje bloka.

**Na odbrani — primer obrazloženja.** „Binarna pretraga bira najveći indeksni ključ koji nije veći od traženog, prema našem dokumentovanom graničnom pravilu. Pozicioniram se na njegov pomeraj i proveravam kandidatski blok umesto da prolazim kroz sve prethodne podatke.“ Prođi izabrani ključ koristeći stvarne unose indeksa.

**Granica dokaza.** Ovo je dokaz ograničenog obima rada pri čitanju, a ne merenje štopericom. Brz keš celog fajla ili izmišljeni nulti brojač ne bi dokazali zahtevani put pristupa kroz retki indeks.

- **Svrha/invarijante:** dokazati da retki indeks — a ne puno skeniranje ili potpuna kopija podataka u memoriji — bira ograničen kandidat za blok.
- **Postavka:** izgraditi i objaviti flush-om jednu SSTable sa najmanje 10 000 ključeva i dovoljno bajtova vrednosti da nastane najmanje 100 blokova podataka. Restartovati, pregledati broj blokova/stavki indeksa i proveriti da nijedan ključ nije ostao u aktivnoj/nepromenljivoj memoriji.
- **Postupak:** za prisutne ključeve blizu početka, sredine i kraja koje izabere nastavno osoblje, resetovati brojače pre svakog GET-a i zabeležiti razlike blokova/bajtova podataka. Ponoviti jednu pretragu prisutnog ključa posle još jednog restarta.
- **Obavezni klijentski/logički oracle:** svaka pretraga vraća tačne očekivane bajtove.
- **Obavezni fizički/brojački oracle:** svaka pretraga izvršava jedno čitanje kandidata za blok ili najviše dva za dokumentovan raspored granica; pročitani bajtovi ograničeni su tim uokvirenim blokovima, a ne veličinom tabele. Čitanja validacije pri pokretanju nastupaju pre resetovanja i ne mogu se koristiti za lažiranje pretrage.
- **Dozvoljeni ishodi:** jedno ili dva čitanja blokova prema dokumentovanom pravilu granica indeksa; ponašanje OS page cache-a nije važno jer brojači logičkih čitanja fajla i dalje beleže tražene blokove.
- **Zabranjeni ishodi:** početak od nultog bloka, skeniranje mnogo blokova, učitavanje/keširanje cele oblasti podataka kao strukture za pretragu, pun indeks svih ključeva u memoriji ili vraćanje podataka bez validacije kandidata za blok tokom rada.
- **Varijacije nastavnog osoblja:** ciljni ključ/blok, veličine zapisa, cilj bloka, veličina tabele, restart i ključ tačno jednak prvom indeksnom ključu bloka.
- **Pitanja za odbranu:** Pokažite računanje prethodnika binarnom pretragom za izabrani ključ. Koja stavka indeksa i offset fajla su korišćeni u tragu?

#### `CP1-SST-004` — pozicioniranje opsega blizu kraja velike tabele

**Šta se ovde uči.** Efikasno opsežno čitanje kombinuje početno pozicioniranje preko indeksa sa sekvencijalnim obilaskom potrebne oblasti. Početak blizu kraja velike tabele olakšava razlikovanje implementacije koja uvek kreće od početka od ispravnog pozicioniranja.

**Kako čitati dokaze.** Izračunaj potreban raspon blokova pomoću inspektora pre izvršavanja čitanja. Uporedi to predviđanje sa izmerenim priraštajima brojača opsežnog čitanja i tačnim prisutnim rezultatima. Tombstone zapisi mogu da zahtevaju prolazak kroz dodatne poznate blokove, ali ne smeju da troše limit prisutnih rezultata.

**Na odbrani — primer obrazloženja.** „Prethodnički unos indeksa dovodi iterator blizu donje granice. Unutar tog bloka preskačem ključeve ispod početka, pa nastavljam redom do limita prisutnih rezultata ili isključive gornje granice. Brojači pokazuju da prethodna oblast nije obilažena.“ Odredi prvi i poslednji potreban blok.

**Granica dokaza.** Granica zavisi od pripremljenog rasporeda i poznatih tombstone zapisa. To nije univerzalan fiksni broj blokova za svaki opseg, niti dozvola da se opsežno čitanje zameni ponovljenim tačkastim upitima.

- **Svrha/invarijante:** dokazati da se SCAN pozicionira kroz retki indeks, pa prolazi samo neophodan uzastopni interval blokova.
- **Postavka:** napraviti jednu SSTable sa najmanje 20 000 uređenih ključeva fiksne širine i najmanje 200 blokova podataka. Inspector-om utvrditi kandidat za blok početnog ključa u poslednjih 10% tabele i blokove koji obuhvataju sledećih 20 živih ključeva.
- **Postupak:** resetovati brojače; poslati ograničeno skeniranje koje počinje unutar tog kandidata za blok, završava se ubrzo posle dvadesetog očekivanog ključa i ima `limit=20`. Uporediti sa nezavisnim uređenim modelom i razlikama brojača.
- **Obavezni klijentski/logički oracle:** tačno 20 uređenih stavki ključ/vrednost, ispravan poluotvoren kraj, bez duplikata i sa ispravnim brojem.
- **Obavezni fizički/brojački oracle:** `rangeScanBlocksRead` nije veći od pregledom utvrđenog raspona blokova potrebnih za te rezultate plus jedan dokumentovan granični blok, uključen je i u ukupan broj čitanja blokova podataka i znatno je manji od broja blokova cele tabele. Čitanja ne prolaze kroz veliku prethodnu oblast.
- **Dozvoljeni ishodi:** jedan dodatni granični blok i dodatni blokovi potrebni zbog poznatih tombstone zapisa kada ih osoblje doda; ta očekivanja računaju se iz pripremljenog skupa pre izvršavanja.
- **Zabranjeni ishodi:** iteriranje od početka fajla, materijalizacija/sortiranje cele tabele, uračunavanje tombstone zapisa u limit, prekoračenje krajnje granice ili upotreba pojedinačnog GET-a za svaki vraćeni ključ.
- **Varijacije nastavnog osoblja:** procenat blizine kraja, početak unutar/na granici bloka, limit, tombstone zapisi, veličine vrednosti i interval preko više blokova.
- **Pitanja za odbranu:** Koji prethodnik u indeksu locira prvi blok? Kako brojači dokazuju da prethodni blokovi nisu čitani?

#### `CP1-SST-005` — spajanje aktivne i nepromenljive MemTable i više SSTable

**Šta se ovde uči.** Ključ može istovremeno da ima verzije u više memorijskih i fajl izvora. Logičku svežinu određuje redni broj mutacije, a ne položaj izvora ili identifikator fajla. Održavanje pomera zapise između izvora bez promene pobedničke verzije.

**Kako čitati dokaze.** Odvojeno prati `alpha`, `beta`, `delta` i `epsilon`: njihove pobedničke verzije proveravaju različite izvore i ponašanje brisanja. Poredi isti logički model dok je flush pauziran, posle objavljivanja i posle compaction operacije. Ova opažanja otkrivaju i prazninu tokom zamene izvora.

**Na odbrani — primer obrazloženja.** „Prikupljam kandidatske verzije ključa i poredim redne brojeve pre tumačenja pobednika. Ako je pobednik tombstone, završavam odsustvom umesto da nastavim do starije vrednosti. Premeštanje pobednika iz immutable memorije u tabelu ne može da promeni to pravilo.“ Pokaži jedan ceo lanac verzija.

**Granica dokaza.** Zadata kombinacija izvora daje ciljanu pokrivenost, a ne dokaz da je uvek dovoljno prvo pogledati aktivni izvor. Implementaciji su i dalje potrebna opšta pravila razrešavanja verzija i zaštićenog pogleda.

- **Svrha/invarijante:** neposredno proveriti I3/I8 kroz svaki lokalni izvor čitanja i dokazati da položaj izvora/ID tabele nikada ne zamenjuje poređenje rednih brojeva.
- **Postavka:** objaviti SSTable 1 iz `alpha=A1, beta=B1, epsilon=E1`; objaviti SSTable 2 iz kasnijih `alpha=A2, gamma=G2, delta=D2`. Zatim primeniti `DELETE(beta)` i `PUT(delta,D3)`. Aktivirati `sstable.after-write.before-sync` sa jednim `PAUSE`, asinhrono pokrenuti ručni flush i čekati dok ta dva zapisa ne budu u nepromenljivoj generaciji i izgradnja izlaza ne bude pauzirana. U novoj aktivnoj generaciji primeniti kasnije `PUT(alpha,A4)`, `DELETE(gamma)` i `PUT(zeta,Z4)`.
- **Postupak:** dok je flush pauziran, izvršiti GET za svaki imenovani ključ i skenirati `[alpha,zzzz)`. Osloboditi flush, sačekati objavljivanje, ponoviti. Zatim pokrenuti ručni compaction objavljenih tabela i ponoviti još jednom.
- **Obavezni klijentski/logički oracle u sve tri tačke:** tačno živo stanje je `[(alpha,A4),(delta,D3),(epsilon,E1),(zeta,Z4)]`; beta i gamma su `NOT_FOUND`.
- **Obavezni fizički oracle:** tokom pauze status pokazuje aktivnu i nepromenljivu MemTable i najmanje dve objavljene SSTable. Pobednici koriste najveći redni broj mutacije: aktivna za alpha/gamma, nepromenljiva za beta/delta, starija SSTable za epsilon. Posle flush-a/compaction-a fizički izvori se menjaju, ali logički rezultati ne.
- **Dozvoljeni ishodi:** ID-jevi/redosled objavljenih tabela i ID compaction izlaza razlikuju se; osnovni dizajn sme serijalizovati održavanje posle oslobađanja.
- **Zabranjeni ishodi:** A2/A1 prema redosledu tabela, oživljeni beta/gamma, duplirani ključevi skeniranja, izgubljen epsilon, D2 umesto D3 ili rupa u čitanju tokom objavljivanja nepromenljive generacije.
- **Varijacije nastavnog osoblja:** izvor svakog pobednika, preklopljeni opsezi, tombstone/prazne vrednosti, broj tabela i limit/granice skeniranja.
- **Pitanja za odbranu:** Pratite jedan ključ kroz sve izvore i objasnite izbor pobednika. Zašto se tombstone mora razmotriti pre odluke da se pretraga nastavi?

#### `CP1-SST-006` — oštećenje objavljenih metapodataka skladišta ili referencirane SSTable

**Šta se ovde uči.** Spremnost obećava da je celo objavljeno stanje upotrebljivo. Oštećen indeks, filter, oblast podataka ili referenca manifesta krše to obećanje čak i ako klijent nikada ne zatraži oštećeni ključ. Odsustvo ključa i nemogućnost da se veruje skladištu predstavljaju različite ishode.

**Kako čitati dokaze.** Koristi nezavisne zdrave kopije tako da svaka izmena ima jedan poznat uzrok. Poveži izmenjeni region ili polje sa dijagnostikom pri pokretanju i neuspehom inspektora. Drugi ispravan fajl negde u direktorijumu ne dokazuje da predstavlja nedostajuće merodavne podatke.

**Na odbrani — primer obrazloženja.** „Pri pokretanju plaćamo cenu provere svih referenciranih bajtova pre posluživanja baze. Proverene granice regiona ograničavaju pozicioniranje i alokacije; kontrolni zbirovi i slaganje metapodataka proveravaju sadržaj i identitet. Odbijam spremnost umesto da prećutno poslužujem samo zdrav podskup.“ Pokaži neuspešnu proveru i neizmenjene dokaze.

**Granica dokaza.** Ovaj scenario proverava detekciju, a ne automatsku popravku. Odbijanje rada uz zahtevanu dijagnostiku je ispravno; uspešno pokretanje manje baze sakrilo bi upravo gubitak koji test treba da otkrije.

- **Svrha/invarijante:** dokazati potpunu validaciju pri pokretanju i I4/I7/I9: neispravni merodavni metapodaci, nedostajući referencirani objekat i oštećenje unutar referenciranog objekta jesu otkazi baze — nisu odsutan ključ, orphan za uklanjanje niti poziv da se manifest rekonstruiše iz imena fajlova.
- **Postavka:** napraviti SSTable sa više blokova, objaviti je, zabeležiti metapodatke manifesta, zaustaviti proces i klonirati važeći pripremljeni volumen za nezavisne izmene.
- **Postupak/otkaz:** obavezni nezavisni podslučajevi: (a) promeniti bajt referenciranog sadržaja/kontrolne sume bloka podataka; (b) promeniti bajtove retkog indeksa; (c) promeniti Bloom metapodatke/bitove/kontrolnu sumu; (d) promeniti bajtove footer-a; (e) skratiti SSTable unutar referencirane oblasti; (f) ukloniti SSTable referenciranu manifestom; (g) učiniti `MANIFEST.json` neispravnim uz očuvanje putanje; i (h) zadržati važeći JSON, ali promeniti jedan identitet referencirane tabele, granicu rednih brojeva, broj zapisa ili polje veličine fajla tako da se ne slaže sa stvarnom važećom SSTable. Zabeležiti tačan fajl/offset/stari/novi bajt, uklanjanje, dužinu skraćivanja ili izmenjeno polje, pa pokrenuti svaku kopiju.
- **Obavezni klijentski/lifecycle oracle:** svaki podslučaj ostaje nespreman i prijavljuje `FAILED`; ne izlaže se delimično GET/SCAN opsluživanje.
- **Obavezni fizički oracle:** pokretanje identifikuje tačno polje manifesta, nedostajuću tabelu ili referenciranu tabelu/oblast i njen strukturni otkaz/otkaz kontrolne sume. Odgovarajući inspector manifesta/SSTable vraća kod različit od nule. Oporavak niti briše referencirani fajl kao orphan, niti uključuje drugi `.sst` fajl u zamenski skup nabrajanjem, niti pravi prazan/best-effort manifest.
- **Dozvoljeni ishodi:** stabilna dijagnostička kategorija razlikuje se po uzroku (`MANIFEST_INVALID`, `REFERENCED_FILE_MISSING`, `MANIFEST_TABLE_MISMATCH`, `DATA_BLOCK`, `INDEX`, `BLOOM`, `FOOTER` ili `TRUNCATED_REGION`), ali svaki uzrok je fatalan. Ekvivalentna dokumentovana imena kategorija prihvataju se ako mašinski čitljiv izveštaj razlikuje uzroke.
- **Zabranjeni ishodi:** uspešno pokretanje zato što oštećeni ključ nije tražen, Bloom lažno negativan rezultat koji skriva oštećenje, tretiranje referenciranog fajla kao orphan, listanje direktorijuma radi obnove merodavnog stanja, vraćanje `NOT_FOUND`, neprimetna obnova indeksa/filtera iz podataka ili opsluživanje neoštećenog podskupa.
- **Varijacije nastavnog osoblja:** polje manifesta, nedostajuća tabela, oblast, offset, bit, dužina skraćivanja, položaj/broj tabela i oštećenje posle urednog restarta.
- **Pitanja za odbranu:** Zašto Checkpoint 1 plaća O(ukupno SSTable bajtova) pri pokretanju? Zašto važeća nereferencirana tabela ne može zameniti nedostajuću referenciranu? Koje granice metapodataka sprečavaju da oštećen offset izazove proizvoljnu dodelu memorije/pozicioniranje?

### 29.5 Compaction

| ID | Scenario | Obavezni oracle |
|---|---|---|
| `CP1-CMP-001` | Sažimanje preklopljenih verzija | Logički sadržaj je nepromenjen; po ključu ostaje jedan zapis sa najvećim rednim brojem. |
| `CP1-CMP-002` | Sažimanje vrednosti i tombstone zapisa | Obrisani ključevi ostaju obrisani, a tombstone zapisi ostaju u izlazu. |
| `CP1-CMP-003` | Pad posle finalizacije izlaza, pre objavljivanja manifesta | Stari ulazi ostaju merodavni; izlaz se čisti kao orphan. |
| `CP1-CMP-004` | Pad posle manifesta, pre brisanja ulaza | Novi izlaz je merodavan; stari ulazi bezbedno se čiste. |
| `CP1-CMP-005` | Konkurentno pokretanje flush-a i compaction-a oko izbora compaction ulaza; implementacija sme serijalizovati, odbiti-pa-ponoviti ili dozvoliti preklapanje izgradnje | Kada obe operacije na kraju uspeju, konačni manifest referencira važeću logičku uniju: svaka nepovezana novoobjavljena flush tabela je očuvana, izabrani compaction ulazi zamenjeni su tačno jednom i nijedna tabela nije izgubljena. |
