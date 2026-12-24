# Korak 4b i Deo VI: Docker, Compose, dbctl, izvršavač studentskih testova — izvodi iz specifikacije

Sadrži: Project_Info §15, §23, §24, §25, §26; CP1 §28, §29 (uvod i spisak 33 ID-ja; opisi pojedinačnih scenarija se prilažu posebno), §30-33 i invarijante I1-I9.


## Izvod: Project_Info §15 (interfejsi, portovi, servisi)

## 15. Interfejsi i Docker topologija

### Objašnjenje za učenje

Projekat ima različite ulaze za različite poslove. Javni klijenti ne treba da aktiviraju otkaze, a testni endpoint ne treba da postane skriveni drugi put do podataka. Razdvajanje tih ulaza olakšava razumevanje i dizajna i odbrane.

| Interfejs | Port ili komanda | Koristi se za | Ne sme se koristiti za |
|---|---|---|---|
| Javni klijentski API | `8080` | `PUT`, `GET`, `DELETE` i `SCAN` | Uvid u interno stanje ili kontrolu otkaza |
| Peer/data API | `8081` | Usmeravanje, replikaciju, catch-up, zahteve unutar particije i HTTP servis metapodataka | Prečice za javne klijente ili privatni Raft saobraćaj |
| Admin/test API | `8082` | Proveru rada i spremnosti, status, failpoint-e, mrežna pravila i kontrole specifične za checkpoint | Uobičajeni saobraćaj korisničkih podataka |
| Raft transport | `8083` | Privatnu komunikaciju biblioteke između Raft čvorova metapodataka | Replikaciju podataka koju studenti implementiraju |
| Komanda repozitorijuma | `./dbctl ...` | Izgradnju, životni ciklus, testove, pregled i ponovljivo ocenjivanje | Lažiranje ponašanja servisa za poznati test |

### 15.1 Obavezni servisi

```mermaid
flowchart TB
    C["Klijent ili izvršavač testova"] --> S["Bilo koji spreman ulazni skladišni čvor"]
    S --> D["Primarna replika particije i replike podataka"]
    S --> M["Servis potvrđenih metapodataka"]
    subgraph R["Raft grupa od tri čvora"]
        M1["meta-1"]
        M2["meta-2"]
        M3["meta-3"]
    end
    M --> R
```

| Uloga servisa | Broj | Stalni Compose nazivi | Odgovornost |
|---|---:|---|---|
| Raft čvor metapodataka | 3 | `meta-1`, `meta-2`, `meta-3` | Raft dnevnik i mašina stanja metapodataka klastera |
| Skladišni čvor | 5 | `storage-1` … `storage-5` | Usmeravanje, lokalni mehanizmi particija, replikacija podataka i lokalni oporavak |
| Izvršavač studentskih testova | 1 po potrebi | `student-tests` | Klijenti, modeli, pripremljena testna stanja (fixtures), alati za pregled i provere (assertions) koje tim izrađuje |
| Samostalno skladište | 1 po potrebi | `standalone` | Kontrolna tačka 1 bez distribucije ili Raft-a |

Uobičajeni klaster zato ima osam dugotrajno pokrenutih kontejnera. `student-tests` pokreće se samo na zahtev. `standalone` i pun klaster predstavljaju odvojene Compose profile i uobičajeno se ne pokreću zajedno.

Tri Raft čvora metapodataka čine upravljački sloj: odgovaraju na pitanje „ko je nadležan?“ Pet skladišnih čvorova čine sloj podataka: odgovaraju na pitanje „koji korisnički zapisi su trajno sačuvani i dostupni za čitanje?“ Korisničke vrednosti nikada ne ulaze u Raft dnevnik metapodataka.

### 15.2 Stalan identitet i statičko članstvo

Identiteti svih osam distribuiranih čvorova fiksni su tokom jednog pokretanja testova. Ponovno stvaranje kontejnera čuva konfigurisani identitet i montirani volumen. Dodavanje i uklanjanje čvorova tokom rada i automatska preraspodela van su obima zadatka.

Skladišni čvor koji se vraća sa praznim ili zastarelim volumenom zadržava konfigurisani ID čvora, ali ne dobija odmah merodavnu ulogu. Kontrolna tačka 3 određuje kako nadoknađuje stanje i stiče spremnost. Redosled pokretanja ne sme se koristiti kao pravilo za dodelu nadležnosti.


## Izvod: Project_Info §23 (trajno skladište i životni ciklus)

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


## 24. Pravila repozitorijuma i komandi

### 24.1 Obavezne stavke repozitorijuma

U korenu repozitorijuma:

```text
README.md
DESIGN.md
FORMAT.md
AI_USAGE.md
docker-compose.yml
dbctl
config/cluster.json
reports/
```

`dbctl` je izvršiva POSIX shell komanda za Linux okruženje za ocenjivanje. Može prosleđivati posao Compose-u, Maven-u, Go-u ili skriptama repozitorijuma.

`DESIGN.md` beleži trenutne invarijante, arhitektonske odluke i poznata ograničenja. `FORMAT.md` dokumentuje tačan format bajtova koje tim trajno čuva i proširuje se kako kontrolne tačke dodaju formate dnevnika/oporavka. `AI_USAGE.md` beleži značajnu pomoć alata, obavljeni pregled i poznate slabosti; obim korišćenja AI alata sam po sebi se ne ocenjuje.

### 24.2 Standardne komande

| Komanda | Obavezni efekat |
|---|---|
| `./dbctl build` | Izgrađuje sve obavezne slike kontejnera bez pokretanja servisa. |
| `./dbctl up standalone` | Pokreće standalone profil i čeka spremnost. |
| `./dbctl up cluster` | Pokreće tri čvora metapodataka i pet skladišnih čvorova i čeka spremnost. |
| `./dbctl down` | Zaustavlja kontejnere bez brisanja volumena. |
| `./dbctl reset` | Zaustavlja projekat i briše projektne volumene i privremene izveštaje. |
| `./dbctl status` | Ispisuje mašinski čitljiv status servisa i klastera. |
| `./dbctl logs` | Ispisuje ili prati dnevnike servisa bez promene stanja. |
| `./dbctl test checkpoint-X --seed N` | Pokreće svaki obavezni test za kontrolnu tačku `X`. |
| `./dbctl test checkpoint-X --case ID --seed N` | Pokreće jedan imenovani scenario odbrane. |
| `./dbctl test checkpoint-X --list` | Navodi implementirane stabilne ID-jeve bez pokretanja testova. |
| `./dbctl inspect manifest` | Dekodira manifest zaustavljenog standalone servisa. |
| `./dbctl inspect wal` | Klasifikuje/dekodira standalone WAL segmente bez popravke. |
| `./dbctl inspect sstable <file-or-table-id>` | Proverava/dekodira jednu SSTable tabelu zaustavljenog standalone servisa. |

Komande vraćaju `0` samo pri uspehu. Testna komanda vraća vrednost različitu od nule ako bilo koji izabrani obavezni test ne prođe, nedostaje ili je preskočen bez izričito dozvoljenog razloga.

`--list` za kontrolnu tačku 1 ima tačno 33 ID-ja; za kontrolne tačke 2 i 3 po tačno 30. Kontrolne tačke smeju dodati argumente alatima za pregled ili komande specifične za mehanizam, ali ne smeju preimenovati ovaj zajednički interfejs za životni ciklus i testiranje.

## 25. Pravila izvršavanja testova i dokaza

### Objašnjenje za učenje

Test koji prolazi mora dokazati tvrdnju o bazi, a ne samo pozvati endpoint. Za test otkaza tim treba da ume da kaže:

1. koje trajno stanje je postojalo pre izazvanog otkaza;
2. koji tačno hook ili pravilo za poruke je aktivirano;
3. šta je klijent smeo da opazi;
4. koje stanje je oporavak morao da rekonstruiše ili odbije;
5. koji status, izlaz alata za pregled, trag ili dokaz iz fajla potvrđuje kriterijum ispravnosti;
6. koje blisko povezano svojstvo test **ne** dokazuje.

Broj kategorija u kontrolnoj tački ne znači „šest testova“. Jedan red sa stabilnim ID-jem `CP1-...`, `CP2-...` ili `CP3-...` predstavlja jedan zasebno izvršiv obavezni scenario. Ukupni brojevi su redom 33, 30 i 30.

### 25.1 Obavezni nivoi testiranja

Kroz skupove testova kontrolnih tačaka timovi namenski kombinuju:

1. jedinične testove kodera/dekodera (codecs), komparatora, hash funkcija i čistih prelaza stanja;
2. komponentne testove koji koriste stvarni produkcioni izvršni program i izolovane direktorijume trajnog stanja;
3. black-box testove preko javnih/admin API-ja;
4. testove pada/ponovnog pokretanja pomoću failpoint-a ili spoljašnjeg zaustavljanja procesa;
5. testove mašine stanja sa zadatim seed-om, proverene prema jednostavnom referentnom modelu;
6. testove distribuirane topologije i usmerenih mrežnih otkaza.

Brzi jedinični testovi pomažu razvoju, ali ne zamenjuju obavezni scenario. Svaka kontrolna tačka uz mehanizam čuva tačnu postavku, postupak, kriterijum ispravnosti, dozvoljene/zabranjene ishode, varijacije za nastavno osoblje i pitanja za odbranu. Ne postoji poseban dokument specifikacije studentskih testova.

### 25.2 Izvršavač studentskih testova

Slika `student-tests` sadrži testne klijente, referentne modele, alate za izgradnju testnih stanja, alate za pregled i provere koje izrađuje tim. Izvorni kod testova čuva se u repozitorijumu. Interno se sme koristiti okvir specifičan za jezik, ali ceo scenario uvek može da se pozove preko `dbctl`.

`dbctl` na računaru za ocenjivanje upravlja životnim ciklusom. Sme da stvara izolovane volumene, pokreće/ruši/ponovo stvara servise, izvršava faze testa, kopira volumen zaustavljenog servisa ili, kroz kratkotrajni pomoćni kontejner, obavlja offline izmene dozvoljene kontrolnom tačkom. Sam `student-tests` **ne** dobija Docker socket.

Dozvoljene su dve organizacije testiranja i mogu se kombinovati:

1. **Black-box test kojim upravlja domaćin:** `dbctl` upravlja stvarnim Compose servisom i poziva klijentske faze i faze provere u `student-tests` oko prelaza životnog ciklusa.
2. **Proces dete kojim upravlja izvršavač testova:** komponentni/test pada pokreće isti produkcioni izvršni program servisa kao proces dete unutar `student-tests`, usmeren na jedan izolovan montirani direktorijum.

Oba pristupa moraju izvršavati produkcione tokove WAL-a, SSTable tabela, replikacije, oporavka i servisa koji se odnose na scenario. Memorijska imitacija, poseban testni mehanizam ili neposredno dodeljivanje željenog stanja životnog ciklusa ne ispunjava scenario.

Svaki scenario počinje jedinstvenim praznim volumenom/direktorijumom, osim ako njegov postupak gradi dokumentovano pripremljeno testno stanje. Direktne izmene bajtova i kloniranje volumena obavljaju se samo dok nijedan proces baze ne drži izvor pod svojom kontrolom. Čišćenje sme brisati samo resurse sa generisanim identifikatorom tog pokretanja; široko čišćenje koje može obrisati nepovezane studentske podatke je zabranjeno.

### 25.3 Mašinski čitljiv izveštaj

Svako pokretanje zapisuje:

`reports/<checkpoint>-<seed>.json`

sa najmanje sledećim sadržajem:

```json
{
  "schemaVersion": 1,
  "suite": "checkpoint-1",
  "seed": "123456",
  "selectedCaseIds": ["CP1-WAL-005"],
  "cases": [
    {
      "id": "CP1-WAL-005",
      "status": "PASSED",
      "seed": "123456",
      "durationMs": 842,
      "artifactPaths": [
        "reports/artifacts/CP1-WAL-005/trace.json"
      ]
    }
  ]
}
```

Dozvoljena stanja su `PASSED`, `FAILED` i `SKIPPED`. Preskočen obavezni scenario čini ceo skup neuspešnim. Svaki izabrani ID dobija tačno jednu stavku izveštaja čak i kada priprema ne uspe. Stavka neuspeha beleži i fazu neuspeha, sažetu dijagnostiku i putanje do traga operacija i sačuvanih artefakata pregleda. Izvršavač zapisuje izveštaj pre nego što vrati izlazni kod različit od nule.

Izveštaj služi nastavku dijagnostike, a ne samo potvrdi ocenjivanja: ID određuje pravilo koje se proverava, seed rekonstruiše raspored, faza sužava mesto problema, a artefakti prikazuju dokaze koje kriterijum ispravnosti koristi.

### 25.4 Izvršavač testova nastavnika

Izvršavač nastavnika je zaseban black-box kontejner na Compose mreži. Ne uvozi studentske Java ili Go klase. Sme da poziva objavljene API-je, aktivira objavljene failpoint-e/pravila, zaustavlja ili izoluje kontejnere, ukloni jedan određeni volumen replike, pregleda status/izveštaje/dozvoljene trajne artefakte i menja ključeve, vrednosti, seed-ove, ulazne čvorove, vreme poruka i konkretne tačke otkaza.

Objavljeni scenario ne znači da skriveni testovi koriste isti ključ, particiju, primarnu repliku, redosled zahteva ili tačan trenutak pada.

### 25.5 Pravila determinističkog testiranja

- Svaki randomizovani test prihvata i beleži zadati neoznačeni 64-bitni seed.
- Izveštaj o neuspehu sadrži dovoljno informacija da se ponovi niz operacija i otkaza.
- Testovi periodično proveravaju vidljivo stanje uz ograničene rokove; fiksna čekanja nisu provere ispravnosti.
- Testovi ne pretpostavljaju deterministički raspored Raft izbora ili niti operativnog sistema; čekaju jedan dozvoljeni stabilan ishod.
- Čišćenje je idempotentno i izvršava se i posle uspeha i posle neuspeha kad god kontroler ostane živ.
- Klijentski timeout i gubitak veze tretiraju se kao potencijalno neizvesni ishodi mutacije, osim ako precizan checkpoint kriterijum dokazuje drugačije.


## Izvod: Project_Info §26 (vreme, resursi, bezbednost)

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

## Izvod: CP1 §28-29 (filozofija testiranja i uvod u standardni skup)

## 28. Filozofija testiranja

Ispravnost baze nije dokazana time što je jedan zahtev u idealnom slučaju uspeo. Za studente ovaj skup testova je izvršiva definicija mehanizma: glavna povratna sprega koja pokazuje koja granica trajnosti, prelaz fajlova ili invarijanta čitanja jeste ispravna, a koja nije. Timovi treba da pokreću odgovarajući slučaj dok implementiraju svaki mehanizam, umesto da prvo implementiraju ceo mehanizam, pa na kraju dodaju testove.

Test ove kontrolne tačke mora navesti:

1. početno stanje baze;
2. tačne izvršene operacije;
3. tačan failpoint ili uvedeno oštećenje;
4. da li je svaka klijentska mutacija dobila uspeh, neuspeh ili nije dobila odgovor;
5. očekivane logičke podatke posle restarta;
6. očekivani odnos trajnih fajlova ili stanje životnog ciklusa;
7. invarijantu koja se testira.

### 28.1 Zašto su svakom testu potrebna ovih sedam delova

| Deo | Šta autor testa zapisuje | Koju dvosmislenost uklanja |
|---:|---|---|
| 1 | Opisuje da li je volumen nov ili pripremljen, koja je generacija manifesta trenutna, koji WAL/SSTable fajlovi postoje i koji su ključevi logički vidljivi. Prednost dati izgradnji stanja kroz javne/administrativne operacije, osim ako je predmet namerno oštećenje. | Rezultat otkaza nema značenje ako je početno stanje nepoznato. Ponovna upotreba ostataka drugog testa može učiniti ispravnu implementaciju naizgled pogrešnom ili dozvoliti neispravnoj da prođe. |
| 2 | Navodi operacije redom, uključujući ID-jeve zahteva, vrednosti ili digest-e vrednosti, uloge niti i završene odgovore. | Time se razdvaja ponašanje baze od namere harness-a. U konkurentnim testovima beležiti događaje pozivanja i završetka da bi se navedena linearizacija mogla proveriti. |
| 3 | Aktivira jedan imenovani failpoint sa filterima i brojem pogodaka ili opisuje tačan bajt fajla promenjen dok je proces zaustavljen. Čeka deterministički dokaz aktiviranja. | „Ubij ga posle otprilike 100 ms“ ne identifikuje granicu skladištenja i daje nestabilne rezultate iz kojih se teško uči. Imenovano mesto čini uzročno pitanje ponovljivim. |
| 4 | Klasifikuje odgovor svake mutacije kao uspeh, izričit neuspeh, timeout, gubitak veze ili odsustvo odgovora. | Obaveze trajnosti zavise od onoga što je klijent saznao. Uspešna mutacija mora preživeti; mutacija bez odgovora može biti prisutna ili odsutna; mutacija odbijena pre upisa mora biti odsutna. |
| 5 | Navodi tačan dozvoljeni logički model posle oporavka, uključujući vrednosti, tombstone zapise, redosled i namerno dvosmislen skup operacija. | Sama provera uspešnog pokretanja propušta izgubljene potvrđene podatke, oživljene vrednosti, duplikate i nedozvoljene delimične vrednosti. Za dvosmislen zahtev, oracle treba da dozvoli dva opravdana kompletna ishoda, a ne bilo šta. |
| 6 | Navodi koji manifest sme biti merodavan, koji fajlovi moraju biti referencirani ili orphan, koji WAL opseg sme ponovo da se primeni i da li spremnost mora biti `READY` ili `FAILED`. | Dve implementacije mogu vratiti iste trenutne vrednosti, a da jedna ima neispravan high-water mark koji gubi podatke pri sledećem restartu. Provere fajlova i životnog ciklusa otkrivaju tu skrivenu grešku. |
| 7 | Imenuje konkretnu invarijantu i objašnjava kako bi je opažanja opovrgla. Navodi i jedno blisko svojstvo koje test **ne** dokazuje. | To sprečava mehaničko prepisivanje testova bez razumevanja. Na primer, jedan restart posle uspešnih upisa proverava trajnost na toj granici, ali ne dokazuje obradu prekinutog završetka, otkrivanje grešaka kontrolne sume ili bezbednost compaction operacije. |

#### Razrađen dizajn testa: `CP1-WAL-005`

- **Početno stanje:** čista spremna baza; nema vrednosti za `alpha`.
- **Operacija:** aktivirati `wal.after-sync.before-memtable` sa `CRASH` za zahtev `put-42`, pa poslati `PUT(alpha,A)`.
- **Opaženi rezultat klijenta:** veza se završava bez uspešnog odgovora jer proces staje na hook-u.
- **Logički oracle posle restarta:** `GET(alpha)` mora vratiti `A`; odsustvo je zabranjeno jer je WAL sync već uspeo.
- **Oracle skladišta:** oporavak prijavljuje replay odgovarajućeg rednog broja; nije prijavljen oštećen/prekinut okvir; pre spremnosti postoji nov WAL.
- **Invarijanta:** trajnost u smislu I1/I2 preko granice između trajnog dnevnika i nestalne MemTable.
- **Nije dokazano:** test ne dokazuje da mutacija prekinuta pre sync-a mora biti odsutna, niti da se kompletan okvir sa oštećenom kontrolnom sumom otkriva.

„Proces nije pao“ nije dovoljan oracle. Ni „svi ključevi se mogu pročitati“ nije dovoljno kada test treba da dokaže redosled, brisanje, ograničena čitanja ili trajnost.

### 28.2 Razrađeni deterministički testovi konkurentnosti

Testovima konkurentnosti potrebno je kontrolisano preklapanje, a ne `sleep(100)` i nada. Obavezni failpoint-i i izričiti signali „dostignuto“ služe kao mehanizam kontrole.

#### Redosled istog ključa preko WAL/MemTable granice

1. Aktivirati `wal.after-sync.before-memtable` sa `PAUSE`, filtrirano na zahtev `put-A`.
2. Pokrenuti `PUT(alpha,A)` i sačekati da status failpoint-a bude `TRIGGERED`. U tom trenutku WAL force za A — a time i tačka linearizacije A — završen je, iako A još nije u MemTable i odgovor još nije vraćen.
3. Pozvati `PUT(alpha,B)` iz drugog klijenta. Može čekati iza osnovne brave mehanizma ili nastaviti u konkurentnijem ispravnom dizajnu.
4. Osloboditi failpoint i sačekati oba uspešna odgovora.
5. `GET(alpha)` mora vratiti `B` i mora i dalje vraćati `B` posle restarta.

Test je deterministički jer drugi poziv nastupa tek posle dokaza tačne granice za A. Vraćanje A na kraju značilo bi da je tajming poziva ili kasna primena na MemTable prepisala zapis sa većim rednim brojem. Ovaj test sam po sebi ne dokazuje ponašanje snapshot-a pri skeniranju.

#### Snapshot skeniranja bez nemoguće mešavine

1. Sačuvati `alpha=A` i `gamma=G`.
2. Aktivirati `scan.after-snapshot.before-merge` sa `PAUSE`, filtrirano na ID zahteva skeniranja; pokrenuti `SCAN[alpha,omega)` i sačekati da status failpoint-a bude `TRIGGERED`.
3. Iz drugih niti pozvati `PUT(beta,B)` i `DELETE(gamma)` i zabeležiti da su oba poziva počela.
4. Osloboditi failpoint skeniranja, pa dozvoliti svim operacijama da završe.
5. Pauzirano skeniranje mora vratiti tačno `[(alpha,A),(gamma,G)]`; kasnije skeniranje mora vratiti tačno `[(alpha,A),(beta,B)]`.

Prvi rezultat je preuzeti stari snapshot, a drugi novo stanje. Rezultat kao `[(alpha,A),(beta,B),(gamma,G)]` meša suprotne strane kontrolisane granice i obara test. U preporučenom dizajnu zaključavanja mutacije jednostavno čekaju read lock skeniranja; dizajn sa kopiranjem/brojanjem referenci mora proizvesti iste snapshot-e bez oslanjanja na takvo blokiranje.

### 28.3 Izgradnja nezavisnog referentnog modela

Za sekvencijalne testove modela dovoljan je mali `TreeMap<String, byte[]>`:

- `PUT` čuva zaštitnu kopiju dekodiranih bajtova;
- `DELETE` uklanja ključ iz logičke mape, iako stvarni mehanizam mora zadržati fizički tombstone;
- prazan `byte[0]` ostaje prisutan i nikada se ne predstavlja kao `null`;
- `GET` poredi tačne bajtove ili tačno odsustvo;
- `SCAN` koristi iste poluotvorene granice, ASCII redosled ključeva, logički sadržaj bez tombstone zapisa i ograničenje broja živih stavki;
- `flush`, compaction, uredan restart i resetovanje brojača ne menjaju model.

Ne pozivajte produkcioni kod za razrešavanje zapisa, spajanje skeniranja, WAL dekodiranje ili SSTable iz ovog oracle-a. Deljenje Base64 pomoćne funkcije je bezopasno; deljenje algoritma koji se testira omogućava modelu da ponovi istu grešku.

Za test pada klasifikujte klijentski rezultat pre ažuriranja oracle-a:

| Opažanje klijenta | Postupak u modelu |
|---|---|
| Uspešan odgovor | Primeniti kompletnu mutaciju; svaki dozvoljeni oporavljeni model je sadrži. |
| Izričito odbijanje pre bilo kog dopisivanja | Ostaviti model nepromenjenim. |
| Bez odgovora, gubitak veze ili timeout oko neizvesne granice | Zadržati oba kompletna kandidata: stanje bez mutacije i stanje sa kompletnom mutacijom. Nikada ne dozvoliti delimičnu vrednost. |
| Failpoint dokazuje da je WAL force završen | Zadržati samo kandidat koji sadrži mutaciju, čak i ako odgovor nije stigao. |

**RECOMMENDED BASELINE** harness za pad drži najviše jednu klijentsku mutaciju u toku, pa skup kandidata ima najviše dva stanja. Posle oporavka tačna opažanja `GET`/`SCAN` eliminišu nekonzistentne kandidate. Ako tim namerno izaziva pad sa više konkurentnih operacija u toku, potreban mu je pravi proverivač istorije/linearizabilnosti koji uzima u obzir dozvoljeni redosled operacija; nezavisno uključivanje/isključivanje svake mutacije nije dovoljan oracle.

Svaki randomizovani test mora prihvatati i ispisivati ponovljiv seed, indeks generisane operacije i poslednji prihvaćeni model kandidata kada ne uspe. Izveštaj o grešci iz kog se ne može ponovo generisati isti niz operacija ne omogućava debagovanje na odbrani.

## 29. Obavezni standardni skup testova

**Kako da svaki test koristiš za učenje.** Pre implementacije ili pokretanja pročitaj objašnjenje i predvidi rezultat. Odredi pripremljeno stanje, operaciju ili granicu otkaza, očekivani klijentski rezultat i dokaze koji razlikuju ispravnu implementaciju od naizgled dobrog odgovora. Oracle ovde označava nezavisno određen očekivani rezultat i provere kojima se ocenjuje izvršavanje.

**Priprema za odbranu.** Svaki scenario sada sadrži šta se njime uči, kako se čitaju dokazi, primer uzročnog objašnjenja i granicu tog dokaza. Primer služi učenju: poveži ga sa svojim kodom, konkretnim zapisima, brojačima i tragom izvršavanja, umesto da ga naučiš napamet kao dokaz. Detaljni zahtevi ispod ostaju merodavni; ova objašnjenja ne dodaju testne ID-jeve, poene, obavezne podslučajeve ili politiku implementacije. Kada se na odbrani promeni granica otkaza, izvedi novi ishod iz ugovora umesto da ponoviš primer.

### Objašnjenje za nastavu: šta šest grupa testova pokušava da dokaže

Pojedinačne specifikacije scenarija ispod su merodavne. Ova tabela služi asistentu kao kratko objašnjenje zašto je skup testova podeljen u šest grupa.

| Grupa testova | Pitanje jednostavnim jezikom | Dokazi koje asistent treba da traži |
|---|---|---|
| `CP1-API-*` | Da li baza vraća ispravnu logičku vrednost, brisanje, redosled i snapshot skeniranja? | Tačne dekodirane vrednosti i uređen izlaz skeniranja upoređeni sa nezavisnim modelom u memoriji. |
| `CP1-WAL-*` | Da li potvrđena nedavna mutacija preživljava i da li oporavak razlikuje prekinut završetak od oštećenja? | Ishod klijenta, granica failpoint-a, pregled WAL-a, dokaz replay-a i vrednosti posle restarta. |
| `CP1-FLS-*` | Može li se zaštita bezbedno preneti sa WAL/MemTable na SSTable objavljenu manifestom? | Generacija manifesta, referencirani/orphan fajlovi, zadržani ili uklonjeni WAL segmenti, spremnost i tačno logičko stanje. |
| `CP1-SST-*` | Mogu li nepromenljivi fajlovi, indeksi, Bloom filteri i čitanja više izvora pronaći pravu verziju bez skrivanja oštećenja? | Rezultati pretrage/skeniranja, ograničeni brojači čitanja blokova, Bloom ponašanje i izričit otkaz za oštećene objavljene podatke. |
| `CP1-CMP-*` | Može li mehanizam zameniti preklopljene fajlove bez promene odgovora ili oživljavanja obrisanih vrednosti? | Isti logički model pre/posle, ispravan skup manifesta, zadržani tombstone zapisi i bezbedni ishodi pada. |
| `CP1-MDL-*` | Da li mnogo operacija sa zadatim seed-om i granica otkaza održava ista pravila tokom vremena? | Ponovljiv seed, trag operacija, nezavisan model, ograničeni skup kandidata za ishod i konačno poređenje posle restarta. |

Pri pomoći na času počnite od prvog stabilnog ID-ja scenarija koji ne prolazi. Pročitajte njegovu **Svrhu**, **Postavku**, **Postupak/otkaz** i **Obavezni oracle** pre pregleda koda. Sam završni `GET` nije dovoljan kada scenario zahteva i proveru manifesta, WAL-a, statusa, brojača ili oštećenja.

Timovi implementiraju sva **33** testa ispod. Nastavno osoblje pokretaće iste ID-jeve scenarija, moguće sa drugačijim ključevima, vrednostima, seed-ovima, brojem operacija i brojem aktiviranja failpoint-a.

> **Pravilo brojanja:** ne brojite šest naslova `29.x`; oni su samo kategorije. Brojite redove sa jedinstvenim ID-jem scenarija `CP1-...`. Ukupno ima `5 + 8 + 7 + 6 + 5 + 2 = 33` pojedinačno izvršiva testa.

Svaki ID mora biti nezavisno dostupan za listanje i pokretanje, na primer komandom `./dbctl test checkpoint-1 --case CP1-WAL-005 --seed 12345`. Jedna velika testna metoda koja neformalno sadrži mnogo scenarija ne zadovoljava zahtev osim ako interfejs komande i dalje zasebno izlaže i prijavljuje sva 33 stabilna ID-ja.

Ova 33 ID-ja su scenariji prihvatanja, a ne ograničenje broja običnih unit testova. Od timova se očekuje da dodaju brze testove za enkodere, dekodere, kontrolne sume, komparatore, pretragu indeksa, Bloom heširanje i pomoćne funkcije referentnog modela. Ti pomoćni testovi ne stvaraju dodatne ID-jeve kontrolne tačke i ne zamenjuju nijedan obavezni scenario ili podslučaj ispod.

### Zajednička pravila za svaki scenario — nisu dodatni test

Detaljne specifikacije ispod su normativne. Scenario prolazi samo kada prođe svaki obavezni podslučaj i oracle; „proces je ostao živ“ ili „završni `GET` je delovao ispravno“ nikada nisu zamena za ostale provere.

- Osim ako scenario kaže **pripremljen volumen**, početi sa izolovanim praznim trajnim volumenom, pokrenuti `standalone` i čekati spremnost uz ograničen rok.
- Parametrizovani podslučajevi koji oštećuju podatke ili ruše proces na različitim granicama koriste nezavisne kopije volumena ili ponovo grade propisano početno stanje. Ostaci jednog podslučaja ne smeju uticati na drugi.
- Koristiti jedinstvene determinističke ID-jeve zahteva izvedene iz ID-ja scenarija, seed-a i indeksa operacije. Beležiti pozivanje, odgovor, timeout, gubitak veze i dokaze failpoint-a u izveštaju.
- `eventually` znači ograničeno periodično proveravanje dokumentovanog statusnog/failpoint uslova; nikada ne znači beskonačnu petlju ili fiksno čekanje izabrano zato što „obično radi“.
- Restart uvek koristi nov proces nad istim trajnim volumenom. Korak pada koristi navedenu akciju `CRASH`, ekvivalent `Runtime.halt` ili `SIGKILL`, nikada uredno gašenje.
- Resetovati brojače tokom rada neposredno pre merenog intervala. Proveravati razlike od vraćene epohe resetovanja, a ne istorijske zbirove preostale od pokretanja ili drugog testa.
- Provere javnog API-ja uključuju HTTP status, kod greške gde je primenljiv, vraćeni ID zahteva, tačne dekodirane bajtove i standalone polja `partitionId = 0`, `epoch = 0`.
- Provere logičkog stanja porede tačne rezultate `GET` za obuhvaćene ključeve i tačne uređene rezultate `SCAN`. Fizičke provere koriste status skladišta, dokaze failpoint-a, inspector-e manifesta/WAL-a/SSTable i postojanje fajlova — ne samo poklapanje slobodnog teksta loga.
- Kada je potrebna namerna izmena fajla, prvo zaustaviti proces, promeniti tačno dokumentovane bajtove uz očuvanje svih ostalih i zabeležiti ID fajla, offset, stari/novi bajt i dužinu fajla.
- Posle svakog testa osloboditi/obrisati failpoint-e, zaustaviti procese i ukloniti samo volumen i privremeni izveštaj tog testa. Neuspela provera i dalje mora pokrenuti vremenski ograničeno čišćenje.
- Svaki izveštaj o neuspehu sadrži ID scenarija, seed, konfiguraciju, trag operacija, poslednji uspešni oracle, relevantne ID-jeve/generacije i putanje artefakata dovoljne za ponavljanje.

Svaki detaljni scenario koristi isto tumačenje:

| Polje | Šta određuje |
|---|---|
| Svrha/invarijante | Svojstvo koje se dokazuje, a ne samo funkciju koja se poziva. |
| Postavka | Tačan logički i fizički preduslov. |
| Postupak/otkaz | Uređene akcije i determinističku granicu. |
| Obavezni oracle | Klijentska, logička, fizička, statusna i brojačka opažanja koja moraju važiti. |
| Dozvoljeni ishodi | Namerno ograničen skup samo tamo gde je model trajnosti zaista dvosmislen. |
| Zabranjeni ishodi | Rezultate koji moraju oboriti scenario čak i ako neki konačni ključevi deluju ispravno. |
| Varijacije nastavnog osoblja | Ulaze koje osoblje sme promeniti bez promene svojstva. |
| Pitanja za odbranu | Uzročna pitanja na koja svaki član tima treba da ume da odgovori iz traga izvršavanja. |

### 29.1 API i ponašanje modela

| ID | Scenario | Obavezni oracle |
|---|---|---|
| `CP1-API-001` | Upis, čitanje, prepisivanje i prazna vrednost | Vraćaju se tačni najnoviji bajtovi; prazno nije `NOT_FOUND`. |
| `CP1-API-002` | Brisanje postojećih i nepostojećih ključeva | Oba brisanja uspevaju; čitanja vraćaju `NOT_FOUND`; tombstone je dostupan za pregled. |
| `CP1-API-003` | Ograničeno uređeno skeniranje | Tačna uređena lista živih parova ključ/vrednost u `[start,end)`, sa ispravnim limitom. |
| `CP1-API-004` | Konkurentne mutacije istog ključa | Opaženi rezultat odgovara jednom dozvoljenom potpunom redosledu i uspešne operacije nisu izgubljene. |
| `CP1-API-005` | Skeniranje konkurentno sa mutacijama | Rezultat je jednak jednom važećem lokalnom snapshot-u, a ne nemogućoj mešavini. |


## Izvod: CP1 §30-33 (nastavno osoblje, artefakti, komande, rubrika)

## 30. Šta nastavno osoblje sme da menja

Tokom automatske provere ili odbrane osoblje sme da menja:

- ključeve, uključujući granične prefikse;
- prazne vrednosti i vrednosti maksimalne veličine;
- MemTable prag;
- broj operacija i random seed;
- redno pojavljivanje na kome se failpoint aktivira;
- broj ponovljenih padova;
- broj i obrazac preklapanja SSTable;
- tačno mesto preseka unutar nepotvrđenog WAL završetka stvorenog failpoint-om, dužinu skraćivanja referencirane SSTable ili bajt promenjen u kompletnoj WAL/SSTable strukturi;
- redosled konkurentnih operacija;
- opsege i limite skeniranja.

Ugovor scenarija i invarijante se ne menjaju. Testovi ne smeju zavisiti od jednog unapred snimljenog testnog skupa ili hardkodovanog identifikatora.

## 31. Obavezni artefakti za predaju

Svaki tim predaje:

- izvorni kod i definicije zavisnosti sa fiksiranim verzijama;
- standalone Docker sliku i Compose profil;
- `dbctl` komande za build, životni ciklus, testiranje i pregled;
- sve obavezne testove sa stabilnim ID-jevima scenarija;
- `DESIGN.md`;
- `FORMAT.md`;
- `AI_USAGE.md`;
- generisani izveštaj testova kontrolne tačke;
- tag repozitorijuma ili commit hash prijavljen za odbranu.

### 31.1 `DESIGN.md` mora da objasni

- granice modula;
- linearizaciju mutacije i redosled WAL force-a;
- vlasništvo nad bravama i redosled brava;
- MemTable rotaciju i backpressure;
- algoritme čitanja i spajanja skeniranja;
- objavljivanje pri flush-u i compaction-u;
- oporavak i politiku oštećenja;
- svako namerno odstupanje od preporuke u ovom dokumentu.

### 31.2 `FORMAT.md` mora da objasni

- tačne WAL bajtove, šemu zaštićene dužine okvira/zaglavlja i pokrivenost kontrolne sume;
- tačne SSTable oblasti, zapise, blokove, indeks, filter i footer;
- redosled bajtova celih brojeva i granice dužina;
- polja manifesta;
- ponašanje verzija formata;
- obeležen heksadecimalni ili dekodirani primer jednog WAL zapisa i jedne male SSTable.

### 31.3 `AI_USAGE.md` mora da objasni

- koji alati su korišćeni;
- koje komponente ili testovi su nastali uz AI pomoć;
- kako je generisani kod pregledan i validiran;
- poznate slabosti ili nerešena pitanja.

AI pomoć je dozvoljena. Ne zamenjuje zahtev da svaki član ume da prati, testira, menja i brani predati kod.

## 32. Standardni skup komandi

Najmanje sledeće komande moraju raditi iz čistog checkout-a repozitorijuma:

```bash
./dbctl build
./dbctl up standalone
./dbctl status
./dbctl test checkpoint-1 --list
./dbctl test checkpoint-1 --seed 12345
./dbctl test checkpoint-1 --case CP1-WAL-005 --seed 12345
./dbctl inspect manifest
./dbctl inspect wal
./dbctl inspect sstable 1
./dbctl down
```

`./dbctl test checkpoint-1 --list` mora ispisati tačno 33 stabilna ID-ja iz odeljka 29. `./dbctl test checkpoint-1 --seed N` mora izvršiti sva 33 i emitovati mašinski čitljiv izveštaj koji zahteva File 01, odeljak 25.3, uključujući ID scenarija, rezultat, seed, proteklo vreme i putanje relevantnih artefakata.

## 33. Rubrika ocenjivanja — 25 poena

### 33.1 Ispravnost implementacije — 12 poena

| Oblast | Poeni |
|---|---:|
| API semantika, redosled rednih brojeva i konkurentnost | 2 |
| WAL trajnost, uokvirivanje, stanje greške i oporavak | 3 |
| SSTable format, retki indeks, Bloom filter i skeniranja | 3 |
| MemTable rotacija, flush, objavljivanje manifesta i čišćenje | 2 |
| Major compaction i zamena bezbedna pri padu | 2 |

### 33.2 Provera koju pišu studenti — 6 poena

| Oblast | Poeni |
|---|---:|
| Obavezni standardni scenariji i ispravni oracle-i | 4 |
| Ponovljivost, nezavisan model, dijagnostika i kvalitet testova | 2 |

### 33.3 Odbrana i razumevanje — 7 poena

| Oblast | Poeni |
|---|---:|
| Praćenje podataka i stanja fajlova kroz izabran otkaz | 3 |
| Predviđanje i obrazlaganje ishoda izmenjenog failpoint scenarija | 2 |
| Pronalaženje, objašnjavanje i menjanje relevantnog implementacionog ili testnog koda | 2 |

Tim mora osvojiti najmanje **4 od 7 poena na odbrani** da bi kontrolna tačka bila prihvaćena. U suprotnom nastavni tim može zahtevati ponovnu odbranu čak i ako automatski testovi prolaze.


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
