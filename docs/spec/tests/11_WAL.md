# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


# Standardni skup testova CP1: izvod iz odeljka 29 (WAL)

#### `CP1-WAL-001` — prekid posle potvrđenih mutacija

**Šta se ovde uči.** Uspešan odgovor predstavlja obećanje trajnosti. Naglo gašenje procesa uklanja mogućnost da se podaci naknadno spasu tokom urednog gašenja i uništava njegovu nestalnu MemTable. WAL već mora da sadrži sve što je potrebno za oporavak potvrđenog logičkog stanja.

**Kako čitati dokaze.** Poveži završene klijentske odgovore, priraštaje brojača uspešnih force operacija, trag ponovne primene i rekonstruisani model. Dodatna mutacija posle oporavka proverava da se dodela rednih brojeva nastavlja posle oporavljene istorije, a ne samo da su vrednosti ponovo čitljive.

**Na odbrani — primer obrazloženja.** „U trenutku gašenja, poslednju potvrđenu mutaciju štiti njen WAL zapis za koji je force uspeo. Sam povratak iz baferovanog upisa ne bi uspostavio tu garanciju. Oporavak proverava dnevnik, rekonstruiše stanje i bira redni broj koji se ne sudara sa zadržanim zapisima.“ Pokaži taj zapis i novi redni broj.

**Granica dokaza.** Ovde se proverava nagli pad procesa u okviru ugovora o skladištenju ove kontrolne tačke. Ne simulira se gubitak celog volumena niti uređaj koji lažno prijavljuje uspešan force.

- **Svrha/invarijante:** neposredno dokazati I1 i I6: svaki uspešan odgovor ostaje važeći kada nestane nestalno stanje procesa.
- **Postavka:** čist volumen sa MemTable pragom dovoljno velikim da zapisi testa ne izazovu automatsku rotaciju. Napraviti nezavisan referentni model. Resetovati brojače.
- **Postupak/otkaz:** izvršiti najmanje 25 sekvencijalnih uspešnih mutacija sa PUT operacijama, prepisivanjima, brisanjima, brisanjem nepostojećeg ključa, praznom vrednošću i binarnim vrednostima. Proveravati izabrana čitanja tokom izvršavanja. Potvrditi da su svi odgovori mutacija završeni, pa poslati `SIGKILL` bez flush-a ili urednog gašenja. Restartovati isti volumen.
- **Obavezni klijentski/logički oracle:** posle spremnosti, svaki generisani ključ i nekoliko ograničenih skeniranja tačno odgovaraju referentnom modelu. Svako potvrđeno brisanje ostaje odsutno, a svaka potvrđena prazna vrednost ostaje prisutna.
- **Obavezni fizički/statusni oracle:** interval pre pada izbrojao je jedan uspešan WAL force po potvrđenoj mutaciji. Oporavak prijavljuje replay svakog važećeg zapisa iznad high-water granice, stvara nov aktivni WAL pre spremnosti i postavlja `nextSequence` iznad najvećeg važećeg zapisa. Jedna dodatna uspešna mutacija dobija taj sledeći redni broj i preživljava drugi prekid/restart.
- **Dozvoljeni ishodi:** oporavak sme izvršiti flush ponovo primenjene nepromenljive MemTable pre spremnosti ili odmah posle nje; raspored fajlova sme se razlikovati, ali logičko stanje ne sme.
- **Zabranjeni ishodi:** gubitak bilo koje potvrđene mutacije, oživljavanje, delimična vrednost, ponovna upotreba/sudar rednog broja, spremnost pre replay-a ili oslanjanje na uredno gašenje radi prolaska.
- **Varijacije nastavnog osoblja:** broj mutacija, mešavina operacija, prostor ključeva, vrednosti, prekid posle bilo kog potvrđenog odgovora i manji prag koji izaziva flush nekih ranijih generacija.
- **Pitanja za odbranu:** Koji trajni objekat štiti poslednju potvrđenu operaciju u trenutku prekida? Zašto je uspešan odgovor jači dokaz od „write poziv se završio“?

#### `CP1-WAL-002` — nepotpun završni okvir na više mesta preseka

**Šta se ovde uči.** Nepotpuni završetak dnevnika, odnosno torn tail, nastaje kada se dodavanje poslednjeg okvira prekine pre njegovog završetka. Raniji potpuni okviri ostaju upotrebljivi. Popravka uklanja samo taj nepotpuni sufiks; nije dozvola da se odbaci bilo koji zapis koji oporavak teško dekodira.

**Kako čitati dokaze.** Sačuvani pomeraj `L` određuje tačnu granicu popravke nezavisno od oporavka. Pregledaj fajl pre pokretanja, pa poveži popravljenu dužinu, brojač popravki, očuvane početne vrednosti i drugi restart. Uklanjanje fajla posle kasnijeg objavljivanja ne treba pomešati sa dodatnim skraćivanjem.

**Na odbrani — primer obrazloženja.** „Ubačeni prekid dokazuje da je poslednji okvir samo pravi prefiks. Skraćujem fajl do početka tog okvira i radim force popravke, tako da novi pad ne zahteva postepeno uklanjanje ranijih zapisa. Za potpun okvir sa pogrešnim kontrolnim zbirom nemam takvo opravdanje i oporavak mora da prijavi neuspeh.“ Pokaži granice okvira.

**Granica dokaza.** Rezultat obuhvata nepotpune završne okvire na ispitanim mestima prekida. Ne dozvoljava prećutnu popravku oštećenja u sredini fajla ili potpunog oštećenog okvira, čak ni blizu kraja fajla.

- **Svrha/invarijante:** dokazati usko pravilo prekinutog završetka: odseca se samo strogo nepotpun završni okvir, a svaki raniji kompletan okvir ostaje nepromenjen.
- **Postavka:** za svaki podslučaj napraviti nov volumen, potvrditi `PUT(base1,V1)` i `PUT(base2,V2)`, zabeležiti ID aktivnog WAL-a i tačnu dužinu u bajtovima `L` i nezavisno znati kodiranu dužinu sledećeg testnog okvira.
- **Postupak/otkaz:** aktivirati `wal.after-record-prefix` sa `CRASH` za `PUT(torn,T)`. Izvršiti najmanje tri važeća `prefixBytes` preseka: unutar zaštićenog zaglavlja dužine, neposredno posle zaštićenog zaglavlja i jedan bajt pre kraja kompletnog okvira. Sačekati završetak kontejnera. Pre oporavka `inspect wal` mora klasifikovati završni segment kao `TORN_TAIL` na početku okvira `L`. Restartovati isti volumen, pa ga restartovati još jednom.
- **Obavezni klijentski/logički oracle:** `base1` i `base2` ostaju tačni; `torn` je `NOT_FOUND` posle oba restarta jer kompletan okvir nije postojao.
- **Obavezni fizički/statusni oracle:** prvi oporavak skraćuje tačno na `L`, izvršava force popravke i jednom uvećava brojač prekinutih završetaka. Ne prijavljuje oštećenje. Kasniji oporavak ne uklanja nijedan dodatni kompletan okvir i ostaje idempotentan; ako popravljeni stari segment još postoji, njegov važeći kraj ostaje `L`.
- **Dozvoljeni ishodi:** čišćenje sme kasnije obrisati popravljeni stari segment nakon bezbednog objavljivanja njegovih zapisa. ID-jevi fajlova smeju imati praznine zbog stvaranja novog WAL-a.
- **Zabranjeni ishodi:** prihvatanje delimične mutacije, brisanje bilo kog osnovnog zapisa, skraćivanje na offset različit od početka nepotpunog okvira, tretiranje strogog prefiksa kao važećeg praznog/podrazumevanog zapisa ili ponovljeno skraćivanje WAL-a.
- **Varijacije nastavnog osoblja:** svako važeće mesto preseka, vrsta okvira, dužina ključa/vrednosti, ID segmenta i broj ponavljanja pada.
- **Pitanja za odbranu:** Koji dokaz dozvoljava bezbedno odbacivanje ovog završetka? Zašto bi kompletan okvir sa lošom kontrolnom sumom zahtevao drugačiji ishod?

#### `CP1-WAL-003` — oštećenje kompletnog okvira

**Šta se ovde uči.** Potpun oštećen zapis može da sadrži već potvrđenu mutaciju. Njegovo odbacivanje moglo bi da poništi obećanje dato klijentu. Zaštićeno uokviravanje i kontrolni zbirovi razlikuju strukturno oštećenje od usko definisanog nepotpunog sufiksa koji sme da se popravi.

**Kako čitati dokaze.** Očuvanje dužine fajla uz promenu jednog poznatog bajta čini ovo eksperimentom sa oštećenjem podataka. Kasniji potpun okvir sprečava da se ceo preostali sufiks proglasi običnim prekinutim dodavanjem. Dijagnostika mora da odredi oštećenje bez skraćivanja fajla ili izlaganja delimične baze.

**Na odbrani — primer obrazloženja.** „Blizina kraja fajla ne znači da zapis sme da se odbaci. Okvir je potpun, ili je njegovo zaštićeno zaglavlje neispravno, pa oporavak ne može da dokaže da skraćivanje čuva potvrđene upise. Prijavljujem pomeraj i odbijam spremnost umesto da nagađam.“ Pokaži promenjeni bajt i odgovarajuću proveru.

**Granica dokaza.** Eksplicitni neuspeh baze ovde je očekivani ispravan ishod testa. Scenario proverava detekciju i odbijanje posluživanja nepouzdanog stanja; ne zahteva popravku ili rekonstrukciju oštećenih potvrđenih podataka.

- **Svrha/invarijante:** dokazati I7 i obezbediti da oštećeno uokvirivanje ne može biti prikazano kao običan prekinut završetak.
- **Postavka:** napraviti i potvrditi najmanje tri mutacije koje postoje samo u WAL-u, tako da iza izabranog kompletnog ciljnog okvira postoji kompletan zapis. Naglo zaustaviti proces, pa klonirati pripremljeni volumen za nezavisne podslučajeve. Zabeležiti ciljni fajl, granice okvira i izvornu dužinu fajla.
- **Postupak/otkaz:** dok je proces zaustavljen, promeniti tačno jedan bajt i očuvati dužinu fajla. Obavezni podslučajevi menjaju: (a) bajtove operacije/ključa/vrednosti pokrivene kontrolnom sumom; (b) sačuvanu kontrolnu sumu zapisa; (c) zaštićenu dužinu/zaglavlje zapisa ili njegovu zaštitu; i (d) magic zaglavlja segmenta, identitet/verziju ili kontrolnu sumu zaglavlja. Pokrenuti čvor posle svake nezavisne izmene.
- **Obavezni klijentski/lifecycle oracle:** spremnost ostaje `503`; životni ciklus prelazi u `FAILED` sa dijagnostikom uokvirivanja/kontrolne sume i offset-om fajla. Javni KV saobraćaj se ne opslužuje.
- **Obavezni fizički oracle:** dužina oštećenog fajla se ne smanjuje, nema „best effort“ skeniranja sufiksa i `inspect wal` prijavljuje `CORRUPT` na izmenjenom zapisu ili zaglavlju segmenta. Raniji važeći ključevi ne izlažu se kroz delimično spremnu bazu.
- **Dozvoljeni ishodi:** precizna kategorija greške može biti `WAL_FRAME`, `WAL_LENGTH_GUARD` ili `CHECKSUM`, prema izmenjenom polju, pod uslovom da je izričita i stabilna.
- **Zabranjeni ishodi:** odsecanje kompletnog oštećenog okvira kao prekinutog završetka, preskakanje i primena kasnijih okvira, pokretanje kao prazne/delimično čitljive baze ili neprimetna popravka bajtova.
- **Varijacije nastavnog osoblja:** položaj ciljnog okvira, polje zaglavlja segmenta, izmenjeno zaštićeno polje, bit maska, PUT naspram DELETE i to da li je oštećeni okvir unutrašnji ili fizički poslednji, ali potpuno prisutan.
- **Pitanja za odbranu:** Zašto „blizu EOF-a“ ne dozvoljava odsecanje loše kontrolne sume? Koji bajtovi omogućavaju parseru da zna da je samo kompletno zaglavlje oštećeno?

#### `CP1-WAL-004` — ubrizgane greške dopisivanja i force-a

**Šta se ovde uči.** Prijavljena I/O greška razdvaja ono što tekući proces sme da prikaže od onoga što kasniji oporavak može da pronađe. Neuspešan force ne daje garanciju trajnosti, ali ni ne dokazuje da su svi dodati bajtovi nestali. Nastavak upisivanja iza takvog neizvesnog završetka vezao bi kasnije zapise za nepouzdano uokviravanje.

**Kako čitati dokaze.** Uporedi slučajeve bez bajtova, sa pravim prefiksom i sa potpunim okvirom bez uspešnog force-a. U svim slučajevima tekući proces mora da uskrati uspeh i vidljivost i odbije naredni upis. Samo slučaj potpunog okvira dopušta potpuno prisustvo posle restarta.

**Na odbrani — primer obrazloženja.** „Zaustavljam put upisivanja jer ne mogu bezbedno da dodajem iza ove granice neuspeha. Kandidat nikada nije objavljen tekućim čitanjima. Posle restarta, provereni potpuni bajtovi mogu da ga rekonstruišu, ali delimični prefiks ne može da postane vrednost.“ Poveži svaki ishod sa ubačenom greškom na stvarnom I/O putu.

**Granica dokaza.** Prisustvo tokom oporavka posle greške force operacije ne opravdava uspešan odgovor pre restarta. To su različita opažanja sa različitim dokazima; ranije potvrđena početna vrednost sve vreme ostaje obavezna.

- **Svrha/invarijante:** dokazati I2 i pravilo fatalnog otkaza puta upisa: nijedna mutacija sa neuspelim I/O ne postaje vidljiva u živom procesu i nijedno kasnije dopisivanje ne postavlja se iza neizvesnog završetka.
- **Postavka:** svaki podslučaj počinje čistim volumenom sa potvrđenim `PUT(base,V)` i resetovanom epohom brojača.
- **Postupak/otkaz:** izvršiti tri nezavisna podslučaja: (a) `IO_ERROR` na `wal.before-append`; (b) `IO_ERROR` na `wal.after-record-prefix` sa važećim strogim prefiksom; (c) `IO_ERROR` na `wal.after-append.before-sync`. Poslati `PUT(candidate,C)`, posmatrati odgovor, pokušati `GET(candidate)` ako su čitanja i dalje omogućena, pa pokušati još jednu mutaciju. Ubiti/restartovati mehanizam u otkazu i proveriti stanje.
- **Obavezni klijentski/statusni oracle:** `candidate` nikada ne dobija uspeh i nikada nije vidljiv pre restarta. Režim mehanizma postaje `FAILED` za upise; kasnija mutacija odbija se neuspešnom storage/not-ready greškom i ne dopisuje zapis iza neuspelog završetka.
- **Obavezni fizički oracle:** podslučaj (a) ne dopisuje nijedan bajt kandidata; (b) ostavlja strogi završetak koji oporavak odseca i kandidat je odsutan; (c) broji završeno dopisivanje i pokušaj force-a, ali ne i uspešan force. Posle podslučaja (c) oporavak sme dati tačno jedan od dva kompletna modela — kandidat je odsutan ili je tačno `C` — jer je kompletan okvir bez force-a imao nepoznat ishod trajnosti.
- **Dozvoljeni ishodi:** posle otkaza puta upisa čitanja smeju biti odbijena ili nastaviti da opslužuju poslednji trajni čitljivi pogled. Za otkaz force-a posle restarta dozvoljeni su samo potpuno odsustvo ili potpuno prisustvo.
- **Zabranjeni ishodi:** uspešan odgovor, vidljivost kandidata pre restarta, delimična vrednost, nastavak kasnijih WAL dopisivanja, tretiranje podslučaja delimičnog prefiksa kao oštećenja umesto oporavljivog završetka ili dozvoljavanje proizvoljnog stanja posle restarta.
- **Varijacije nastavnog osoblja:** redni poziv upisa koji otkazuje, dužina prefiksa, force naspram dopisivanja, ključevi/vrednosti i to da li je sledeća odbijena operacija PUT ili DELETE.
- **Pitanja za odbranu:** Zašto prijavljena force greška znači neizvestan završetak? Zašto je prelazak u `FAILED` bezbedniji od prostog ponavljanja dopisivanja u isti segment?

#### `CP1-WAL-005` — pad posle force-a, pre objavljivanja u MemTable

**Šta se ovde uči.** Trajnost, vidljivost u memoriji i klijentovo saznanje predstavljaju odvojene trenutke. Na ovom hook-u WAL force je uspeo, iako MemTable nije ažurirana i uspešan odgovor nije stigao klijentu. Oporavak zato ima jednoznačnu obavezu.

**Kako čitati dokaze.** Hook dokazuje više nego što bi sam izostanak odgovora mogao. Pronađi potpun zapis za koji je force uspeo i njegovu ponovnu primenu, pa proveri tačnu vrednost posle oba restarta i odsustvo novih WAL kopija nastalih ponovnom primenom.

**Na odbrani — primer obrazloženja.** „Klijent ne zna ishod, ali WAL zapis za koji je force uspeo znači da je mutacija već trajno prihvaćena u okviru ovog ugovora. Oporavak mora da je vrati iako nije stigla do stare MemTable. Ponovna primena čita postojeći merodavni zapis; ne podnosi novu mutaciju.“ Pokaži to razdvajanje u kodu.

**Granica dokaza.** Obavezno prisustvo proizlazi iz dokaza o uspešnom force-u. Ne prenosi ovaj zaključak na svaki zahtev bez odgovora; susedni scenario pre force-a namerno ima drugačije dozvoljene ishode.

- **Svrha/invarijante:** izdvojiti granicu trajnosti između merodavnog WAL-a i nestalnog stanja za čitanje prema I1/I2.
- **Postavka:** čist čvor bez `alpha`; aktivirati `wal.after-sync.before-memtable` sa `CRASH`, filtrirano na zahtev `CP1-WAL-005-put`.
- **Postupak/otkaz:** poslati `PUT(alpha,A)`. Sačekati završetak procesa, zabeležiti da uspešan odgovor nije završen i restartovati isti volumen. Pročitati `alpha`, pregledati brojače/status oporavka, pa restartovati još jednom.
- **Obavezni klijentski/logički oracle:** `GET(alpha)` vraća tačno `A` posle oba restarta. Odsustvo nije dozvoljen dvosmislen ishod jer hook dokazuje uspešan force.
- **Obavezni fizički/statusni oracle:** oporavak validira i ponovo primenjuje sinhronizovani zapis, ne dopisuje kopiju oporavka, postavlja sledeći redni broj iznad njega i stvara nov aktivni WAL pre spremnosti.
- **Dozvoljeni ishodi:** klijent sme videti gubitak veze ili odsustvo odgovora; ne sme dobiti izmišljen odgovor greške pre naglog zaustavljanja.
- **Zabranjeni ishodi:** nedostajući `alpha`, duple verzije nastale dopisivanjem tokom replay-a, ponovna upotreba rednog broja, prijava prekinutog/oštećenog okvira ili prijavljivanje spremnosti pre nego što `alpha` može da se rekonstruiše.
- **Varijacije nastavnog osoblja:** PUT/DELETE, ključ/vrednost, raniji potvrđeni zapisi, broj aktiviranja i drugi pad na `recovery.after-wal-replay.before-ready`.
- **Pitanja za odbranu:** Zašto je ova operacija bez odgovora ipak obavezna posle oporavka? Gde je bila njena jedina merodavna kopija neposredno posle force-a?

#### `CP1-WAL-006` — pad posle kompletnog dopisivanja, pre force-a

**Šta se ovde uči.** Završetak append operacije i garantovanje trajnosti predstavljaju različite granice. Pre uspešnog force-a okruženje za skladištenje može da zadrži potpun okvir ili da ga izgubi. Test mora da prihvati upravo te alternative, bez ublažavanja zaštite ranije potvrđenih podataka.

**Kako čitati dokaze.** Izvedi moguće modele pre oporavka: samo stari model, ili taj model sa potpunom kandidatskom mutacijom. Uporedi celo oporavljeno stanje sa jednim kandidatom, pa proveri da kasnija potvrđena mutacija opstaje bez sudara rednih brojeva.

**Na odbrani — primer obrazloženja.** „Uspešan force nije dokazan, pa ne mogu da zahtevam ni prisustvo ni odsustvo. Mogu da zahtevam celovitu vrednost ako postoji i očuvanje svih ranijih potvrda. Naredni redni broj mora da bude veći od rednih brojeva svih ispravnih zadržanih okvira, uključujući ovaj ako je opstao.“ Pokaži zatečenu zadržanu istoriju.

**Granica dokaza.** Izvršavanje u kojem bajtovi ostanu demonstrira jedan dozvoljen ishod; ne čini njihovo zadržavanje obaveznim u budućim izvršavanjima. Neizvesnost nikada ne dozvoljava delimične vrednosti, gubitak početnog stanja ili proizvoljan neuspeh oporavka.

- **Svrha/invarijante:** objasniti namerno dvosmislen ishod pre force-a bez slabljenja obaveza prema starijim potvrđenim podacima.
- **Postavka:** čist čvor sa potvrđenim `PUT(base,V)`; aktivirati `wal.after-append.before-sync` sa `CRASH` za zahtev `CP1-WAL-006-put`.
- **Postupak/otkaz:** poslati `PUT(candidate,C)`, sačekati završetak/odsustvo odgovora i restartovati. Pročitati oba ključa i zabeležiti oporavljeni model kandidata. Poslati `PUT(after,R)`, ponovo restartovati i proveriti sve rezultate/redne brojeve.
- **Obavezni oracle:** `base=V` i kasnije potvrđeni `after=R` uvek preživljavaju. Neposredno posle prvog restarta kandidat je ili tačno `C` ili potpuno odsutan; drugi bajtovi/vrednosti nisu dozvoljeni. Sledeći redni broj veći je od svakog važećeg okvira koji je oporavak stvarno zadržao, pa kasnija mutacija nikada ne pravi sudar.
- **Dozvoljeni ishodi:** oba kompletna modela `{base}` i `{base,candidate=C}` su ispravna jer je dopisivanje završeno, ali force nije.
- **Zabranjeni ishodi:** gubitak base, delimičan/oštećen kandidat predstavljen kao podatak, proizvoljan neuspeh pokretanja za inače važeći kompletan okvir, tvrdnja da kandidat mora biti odsutan ili ponovna upotreba rednog broja već prisutnog u zadržanom okviru.
- **Varijacije nastavnog osoblja:** to da li okruženje slučajno zadržava bajtove bez force-a, vrsta/veličina zapisa, broj prethodnih segmenata i ponovljeni restart.
- **Pitanja za odbranu:** Zašto test ne sme insistirati na odsustvu? Kako oporavak bira `nextSequence` ako je kompletan okvir bez force-a prisutan?

#### `CP1-WAL-007` — replay više WAL segmenata redom

**Šta se ovde uči.** Identifikatori segmenata uređuju fajlove dnevnika, dok redni brojevi mutacija određuju redosled verzija zapisa. Praznine među identifikatorima fajlova su bezopasne; ponovljeni ili opadajući redni brojevi zapisa krše ugovor dnevnika. Oporavak proverava postojeću istoriju umesto da sortiranjem neispravnog ulaza izmisli neku moguću istoriju.

**Kako čitati dokaze.** Prati prepisivanja i brisanje preko granica segmenata, pa pregledaj nezavisno izračunati naredni redni broj i identifikator novog segmenta. Kopijom sa neispravnim redosledom pokaži da pojedinačno ispravni kontrolni zbirovi ne dokazuju globalno ispravnu istoriju.

**Na odbrani — primer obrazloženja.** „Obilazim segmente po identifikatoru i pri dekodiranju proveravam strogo rastuće redne brojeve mutacija. Najveći redni broj određuje vrednost. Sortiranje neispravne istorije rednih brojeva sakrilo bi kršenje pravila skladištenja umesto da ga otkrije.“ Odredi prvu neispravnu granicu u pripremljenom ulazu.

**Granica dokaza.** Postavka proverava i dozvoljene praznine i neispravan redosled zapisa. Ne dozvoljava da se veći identifikator segmenta ili tabele koristi umesto poređenja rednih brojeva zapisa.

- **Svrha/invarijante:** dokazati globalnu validaciju rednih brojeva i razrešavanje po najvećem rednom broju preko granica segmenata, umesto po redosledu listanja sistema fajlova.
- **Postavka:** napraviti pripremljen važeći volumen koristeći dokumentovani format i nezavisan graditelj testnih podataka: prazan manifest generacije 0; ID-jevi WAL segmenata `2`, `5` i `9`; segment 2 ima redne brojeve `1: PUT(alpha,A1)`, `2: PUT(beta,B1)`; segment 5 ima `3: PUT(alpha,A2)`, `4: DELETE(beta)`; segment 9 ima `5: PUT(gamma,G)`, `6: PUT(alpha,A3)`. Izvršiti force nad svakim pripremljenim fajlom. Nijedna SSTable ne pokriva ove zapise.
- **Postupak:** pokrenuti važeći pripremljeni skup, sačekati spremnost, pročitati sve ključeve, pregledati status, poslati `PUT(delta,D)`, ubiti/restartovati i ponovo pročitati. U nezavisnom podslučaju pripremljenog volumena očuvati važeće uokvirivanje/kontrolne sume, ali kodirati dupliran ili opadajući redni broj mutacije preko granice segmenta, pa pokušati pokretanje.
- **Obavezni klijentski/logički oracle:** posle oporavka `alpha=A3`, `beta=NOT_FOUND` i `gamma=G`; posle nove mutacije i drugog restarta i `delta=D`.
- **Obavezni fizički/statusni oracle:** u važećem pripremljenom skupu ponovo se primenjuje tačno šest zapisa po redosledu rednih brojeva; `nextSequence` je `7` pre delta; ID novog aktivnog WAL-a veći je od `9`; replay ne stvara duple WAL kopije. Praznine u ID-jevima segmenata i redosled listanja direktorijuma ne utiču na redosled vrednosti. Pripremljeni skup sa nevažećim redosledom ostaje nespreman, prijavljuje stabilnu dijagnostiku redosleda sa tačnim problematičnim segmentom/offset-om i ne sortira niti primenjuje zapise u nagađanom redosledu.
- **Dozvoljeni ishodi:** oporavak važećeg skupa sme objaviti rekonstruisanu nepromenljivu generaciju pre ili ubrzo posle spremnosti i zatim ukloniti pokrivene pripremljene segmente. Skup sa nevažećim redosledom nema zdrav ishod.
- **Zabranjeni ishodi:** izbor A2/A1 po imenu/listi segmenata, oživljavanje beta, dodela rednog broja `<=6`, ponovna upotreba WAL ID-ja `9` ili logička ponovna primena istog fizičkog zapisa više puta.
- **Varijacije nastavnog osoblja:** neuzastopni ID-jevi segmenata, raspodela zapisa po segmentima, prepisivanja/tombstone zapisi na granicama, prazni segmenti i mesto/vrsta obavezne varijante nevažećeg redosleda.
- **Pitanja za odbranu:** Šta uspostavlja redosled ID-jeva segmenata, a šta redni broj mutacije? Zašto su to odvojeni prostori imena?

#### `CP1-WAL-008` — ponavljani padovi tokom oporavka

**Šta se ovde uči.** I sam oporavak može da se prekine padom. Idempotentnost znači da njegovo ponavljanje čuva isti logički rezultat, bez ponovljenog skraćivanja ispravnih podataka ili stvaranja novih mutacija ponovnom primenom. Fizičko čišćenje i dodela identifikatora ipak mogu da ostave različite, bezopasne identifikatore fajlova.

**Kako čitati dokaze.** Kopija oporavljena bez pada daje kontrolni rezultat iz istog prekinutog volumena. Poredi logički sadržaj i efekte popravke i ponovne primene; ne zahtevaj identičan spisak fajlova. Ponavljani prekid pre spremnosti nikada ne sme da izloži delimično rekonstruisan mehanizam.

**Na odbrani — primer obrazloženja.** „Skraćivanje popravlja precizan sufiks i čini popravku trajnom. Ponovna primena rekonstruiše memoriju iz postojećih zapisa bez njihovog ponovnog dodavanja. Ponavljanje tih koraka ne sme da skrati još jedan ispravan okvir ili umnoži istoriju.“ Pokaži ispravan kraj fajla i trag ponovne primene kroz pokretanja.

**Granica dokaza.** Idempotentan oporavak ne zahteva da direktorijumi budu identični bajt po bajt posle svakog pokušaja. Pravljenje novog praznog WAL-a i čišćenje mogu da promene raspored fajlova uz očuvanje svih obaveznih logičkih pravila i pravila merodavnosti.

- **Svrha/invarijante:** dokazati I6 pokazujući da učitavanje manifesta, popravka završetka i replay mogu pojedinačno da se ponavljaju bez gomilanja sporednih efekata.
- **Postavka:** potvrditi nekoliko osnovnih mutacija, pa napraviti jedan strogo prekinut završni okvir pomoću `wal.after-record-prefix` i `CRASH`. Pre bilo kog oporavka klonirati volumen posle pada: jedna kopija je kontrola bez pada, a druga kopija za višestruko prekidani test.
- **Postupak/otkaz:** normalno oporaviti kontrolnu kopiju i zabeležiti njen logički model. Na testnoj kopiji uzastopno pokretati proces sa bootstrap `CRASH` pravilima na: (1) `recovery.after-manifest-load`; (2) `recovery.after-wal-tail-truncate`; (3) `recovery.after-wal-replay.before-ready`; i (4) još jednom na replay hook-u. Konačno pokrenuti bez bootstrap pravila.
- **Obavezni klijentski/logički oracle:** konačan sadržaj testne kopije tačno odgovara kontroli bez pada; svaka potvrđena osnovna mutacija prisutna je prema svom konačnom modelu, a nepotpuna mutacija je odsutna.
- **Obavezni fizički/statusni oracle:** popravka završetka nikada ne uklanja više od tog jednog strogog prefiksa; posle popravke kasnija pokretanja vide isti važeći WAL kraj. Replay nikada ne dopisuje kopije oporavljenih zapisa. Čišćenje privremenih/orphan fajlova može se ponavljati, a konačno pokretanje stvara jedan upotrebljiv aktivni WAL i dostiže spremnost.
- **Dozvoljeni ishodi:** ID-jevi fajlova/segmenata smeju sadržati dodatne praznine zbog prekinutog stvaranja ili čišćenja; suvišni prazni fajlovi smeju opstati samo dok ih normalna klasifikacija oporavka ne ukloni.
- **Zabranjeni ishodi:** rast WAL-a pri svakom replay-u, ponovljeno odsecanje kompletnih zapisa, duplirana logička primena, gubitak potvrđenog stanja, spremnost tokom međukoraka oporavka ili zavisnost od jednog konkretnog redosleda padova.
- **Varijacije nastavnog osoblja:** redosled hook-ova, broj ponavljanja, broj WAL/SSTable ulaza, prisustvo/odsustvo prekinutog završetka i seed kontrole bez pada.
- **Pitanja za odbranu:** Koji koraci oporavka smeju menjati disk? Zašto je replay namerno odvojen od dopisivanja u nov aktivni WAL?

### 29.3 Flush i objavljivanje manifesta

| ID | Scenario | Obavezni oracle |
|---|---|---|
| `CP1-FLS-001` | Ručni flush, pa restart | Podaci se čitaju iz objavljene SSTable; manifest i high-water mark se slažu. |
| `CP1-FLS-002` | Pad pre force-a ili preimenovanja SSTable | WAL oporavlja sve potvrđene podatke; privremeni izlaz se uklanja. |
| `CP1-FLS-003` | Pad posle preimenovanja SSTable, pre manifesta | Stari manifest i WAL ostaju merodavni; orphan izlaz se uklanja. |
| `CP1-FLS-004` | Pad posle objavljivanja manifesta, pre brisanja WAL-a | Nijedan ključ nije izgubljen niti dupliran; pokriveni WAL zapisi se preskaču; zastareli WAL se čisti. |
| `CP1-FLS-005` | Ubrizgana greška pre atomskog preimenovanja manifesta | Stari manifest ostaje merodavan i svi potvrđeni podaci mogu da se oporave. |
| `CP1-FLS-006` | Pad/greška posle preimenovanja manifesta, pre sinhronizacije direktorijuma | Oporavak vidi ili stari ili novi kompletan manifest; oba daju isti logički sadržaj i nijedan ulaz nije prerano obrisan. |
| `CP1-FLS-007` | Rotacija blokirana sporim flush-om | Upisi vidljivo podležu backpressure-u i nastavljaju bez gubitka posle završetka flush-a. |
