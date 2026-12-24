# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


# Deo III — ugovor o trajnim fajlovima

## 14. Obavezni raspored direktorijuma

Trajni volumen koristi ovaj raspored:

```text
/var/lib/dlsm/
├── LOCK
├── node.json
└── lsm/
    ├── MANIFEST.json
    ├── wal/
    │   └── wal-00000000000000000001.log
    ├── sst/
    │   └── sst-00000000000000000001.sst
    └── tmp/
```

Pravila:

- Identifikatori fajlova su nenegativni decimalni brojevi sa 20 cifara, dopunjeni nulama sleva.
- Privremeni i konačni fajlovi moraju biti na istom montiranom sistemu fajlova.
- `tmp/` nikada nije izvor objavljenog stanja.
- Samo jedan proces sme biti vlasnik direktorijuma baze. Mora da preuzme `LOCK` ili prekine pokretanje sa greškom.
- `node.json` sadrži stabilan lokalni identitet i informacije o formatu, a ne tekući sadržaj LSM-a.
- Svaki tim mora da dostavi `FORMAT.md` koji opisuje tačan izabrani binarni format.

Testovi mogu da pregledaju, skraćuju, oštećuju, kopiraju ili uklanjaju fajlove dok je proces baze zaustavljen.

### 14.1 Identitet i brava direktorijuma

`node.json` ima ovu minimalnu logičku šemu:

```json
{
  "formatVersion": 1,
  "nodeId": "standalone"
}
```

`nodeId` potiče iz konfigurisanog identiteta servisa. Pri prvoj inicijalizaciji upisuje se istom disciplinom privremenog fajla, sinhronizacije fajla, atomskog preimenovanja i sinhronizacije direktorijuma koja se koristi za ostale male trajne metapodatke. Pri svakom kasnijem pokretanju, nedostajući/neispravan identitet u nepraznoj bazi ili vrednost različita od konfigurisanog ID-ja čvora izaziva `FAILED`; ne sme se neprimetno ponovo napraviti.

`LOCK` je stabilna putanja fajla za zaključavanje, a ne logička zastavica. **RECOMMENDED osnovni pristup u Javi:** otvoriti ga kroz `FileChannel`, pozvati `tryLock()`, održavati i kanal i bravu aktivnim tokom celog životnog veka procesa i prekinuti pokretanje ako se brava ne može dobiti. Samo postojanje fajla ne znači da drugi proces radi, a fajl ne mora biti obrisan pri gašenju; operativni sistem oslobađa držanu bravu kada proces završi.

### 14.2 Vrednosti pri prvoj inicijalizaciji

Dokazano nov prazan volumen koristi ove početne vrednosti da bi svaki tim i test nastavnog osoblja videli iste granične oznake:

| Stavka | Početna vrednost | Značenje |
|---|---:|---|
| Redni broj mutacije | `1` | Prva mutacija; redni broj `0` nikada nije verzija zapisa. |
| `flushedThroughSequence` | `0` | Efekat nijedne mutacije još nije objavljen u SSTable. |
| Generacija manifesta | `0` | Početni kompletan prazan manifest. |
| `nextTableId` | `1` | Prvi ID SSTable koji se može rezervisati. |
| ID WAL segmenta | `1` | Prvi aktivni segment pri potpuno čistoj inicijalizaciji. |
| Generacija MemTable | `1` | Prva generacija memorije lokalna za proces kada nema nepromenljive tabele nastale ponovnom primenom. |

Početni manifest je zato logički:

```json
{
  "formatVersion": 1,
  "generation": 0,
  "nextTableId": 1,
  "flushedThroughSequence": 0,
  "sstables": []
}
```

Prva inicijalizacija koristi ovaj redosled trajnog upisa:

1. preuzeti `LOCK`, napraviti `lsm/`, `wal/`, `sst/` i `tmp/`, pa izvršiti force nad obuhvaćenim roditeljskim direktorijumima;
2. atomski upisati i objaviti `node.json`;
3. atomski upisati i objaviti prazan manifest generacije 0;
4. stvoriti i trajno finalizovati prvi aktivni WAL protokolom stvaranja segmenta iz odeljka 16;
5. postaviti praznu aktivnu MemTable i postati spreman.

Ovaj redosled određuje jedina delimična stanja inicijalizacije iz kojih je dozvoljen nastavak. Ako postoje direktorijumi, ali nema konačnog `node.json`, može se ponovo krenuti od koraka 1. Uz važeći odgovarajući `node.json`, bez manifesta i bez WAL/SSTable fajlova, može se nastaviti od koraka 3. Uz važeći čvor i prazan manifest, bez upotrebljivog aktivnog WAL-a, može se dodeliti i prinudno sinhronizovati nov segment. Nasuprot tome, manifest bez `node.json`, bilo koji WAL/SSTable bez manifesta, nedostajući obavezni direktorijum nakon objavljivanja stabilnih metapodataka ili neispravan/neodgovarajući identitet nisu „nova prazna baza“; pokretanje se prekida sa greškom umesto ponovnog stvaranja dokaza. Zaostali privremeni fajlovi metapodataka nikada ne nadjačavaju važeći konačni fajl i smeju se ukloniti tek posle ove klasifikacije.

Generacija MemTable služi dijagnostici i lokalna je za proces: posle ponovnog pokretanja procesa može opet početi od `1` i nikada ne sme odlučivati o svežini zapisa. Ako oporavak izgradi nepromenljivu MemTable od ponovo primenjenih WAL zapisa, ta oporavljena tabela dobija procesno lokalnu generaciju `1`, a nova aktivna MemTable dobija generaciju `2`. Nasuprot tome, trajni WAL i SSTable ID-jevi dodeljuju se iznad svakog relevantnog ID-ja pronađenog na disku; pad zato može stvoriti bezopasne praznine.

## 15. Zajednička pravila binarnog formata

Tačan raspored bajtova WAL-a i SSTable je **TEAM CHOICE** unutar obaveznih logičkih rasporeda ispod. Moraju zadovoljiti sva sledeća pravila:

- fiksni magic bajtovi identifikuju vrstu fajla;
- prisutna je eksplicitna verzija formata;
- kodiranje celih brojeva i redosled bajtova su dokumentovani;
- svakom polju promenljive dužine prethodi ograničena dužina;
- neispravne dužine odbijaju se pre dodele memorije;
- kontrolne sume pokrivaju precizno dokumentovane bajtove;
- reader-i odbijaju nepodržane verzije;
- reader-i nikada ne veruju offset-ima ili dužinama van stvarnog fajla;
- fajl se može pregledati bez pokretanja servera baze.

Nenegativni celi brojevi fiksne širine u big-endian redosledu bajtova i CRC32C kontrolne sume predstavljaju **RECOMMENDED BASELINE**. Svi identifikatori i redni brojevi koji se ocenjuju staju u pozitivan opseg označenog 64-bitnog broja. Druga kontrolna suma može se koristiti samo ako je dostupna u oba podržana jezička okruženja, deterministička i dokumentovana.

Ne koristite izvornu Java serijalizaciju objekata, Go `gob` niti format koji zavisi od rasporeda klase u memoriji. Format na disku mora ostati eksplicitno verzionisan i pogodan za pregled.

## 16. Dnevnik prethodnog upisa (write-ahead log)

### Objašnjenje za nastavu: WAL je dokaz za oporavak

WAL je niz pojedinačno uokvirenih zapisa mutacija u koji se samo dopisuje. Okvir sadrži dovoljno informacija o dužini, vrsti, identitetu, sadržaju i kontrolnoj sumi da se utvrdi da li je kompletan i važeći. Postoji da bi se nedavna potvrđena mutacija mogla obnoviti kada memorija nestane.

Razlika koju treba naglasiti:

- **nepotpun završni okvir** može biti obična posledica pada tokom dopisivanja, pa oporavak sme da odseče taj strogo ograničeni završetak;
- **kompletan okvir sa lošom kontrolnom sumom** dokaz je oštećenja, pa čvor mora izričito da prijavi otkaz umesto da se ponaša kao da mutacije nije bilo;
- uspešan običan poziv za upis nije granica trajnosti — to je obavezni force/sync poziv.

Asistent ne mora da pamti offset-e okvira. Za pitanja na nivou bajtova koristite odeljke 16.2–16.4 i tražite od studenata da pokažu povratno kodiranje/dekodiranje i test oštećenja.

### 16.1 Životni ciklus segmenta

Svaka normalna aktivna MemTable generacija poseduje jedan aktivni WAL segment. Pri pokretanju zapisi ponovo primenjeni iz jednog ili više starih WAL segmenata formiraju oporavljenu nepromenljivu generaciju; novi upisi posle oporavka koriste zasebnu praznu aktivnu MemTable i nov WAL.

- Zaglavlje segmenta upisuje se i nad njim se izvršava force pre nego što segment prihvati zapise.
- Zapisi se samo dopisuju.
- Postojeći bajtovi nikada se ne prepisuju tokom normalnog rada.
- Rotacija zatvara stari segment tek kada je novi upotrebljiv.
- Zastareli segmenti brišu se tek kada njihov sadržaj pokrije high-water mark objavljenog manifesta.

Stvaranje segmenta je i samo mali protokol objavljivanja. Upišite kompletno zaglavlje u privremeni fajl jedinstvenog imena na istom volumenu, izvršite force nad fajlom, atomski ga premestite na rezervisanu konačnu WAL putanju i izvršite force nad `lsm/wal/`. Tek nakon tih koraka mehanizam sme da veže segment za aktivnu MemTable ili dopiše mutaciju. Pad pre finalizacije ostavlja privremeni fajl koji se može ukloniti; pad posle finalizacije može ostaviti važeći prazan konačni segment koji oporavak može klasifikovati i bezbedno povući. Postojeće konačno odredište je greška dodele/skladišta i nikada se ne prepisuje.

WAL ID-jevi koriste sinhronizovani alokator odvojen od SSTable ID-jeva. Pri pokretanju, pre čišćenja, njegova sledeća vrednost je `max(1, 1 + greatest syntactically valid WAL ID found in wal/ or tmp/)`. Vraća trenutnu vrednost i uvećava je. ID-jevi smeju imati praznine i uređuju samo generacije segmenata; svežinu vrednosti i dalje određuje redni broj mutacije.

### 16.2 Obavezno logičko zaglavlje segmenta

Zaglavlje sadrži najmanje:

- WAL magic;
- verziju formata;
- identifikator segmenta;
- kontrolnu sumu zaglavlja.

### 16.3 Obavezni logički okvir zapisa

Svaki zapis sadrži najmanje:

| Polje | Svrha |
|---|---|
| Zaštićena ukupna dužina okvira | Omogućava ograničeno uokvirivanje i otkrivanje završnog zapisa; uključuje komplement dužine, kontrolnu sumu zaglavlja ili ekvivalentnu zaštitu od oštećenog polja dužine. |
| Verzija zapisa | Omogućava budući razvoj formata. |
| Vrsta operacije | `PUT` ili `DELETE`. |
| Redni broj | Uspostavlja redosled mutacija. |
| Dužina ključa | Ograničena pre dodele memorije. |
| Dužina vrednosti | Nula/odsutna za tombstone; ograničena pre dodele memorije. |
| Bajtovi ključa | Tačni bajtovi korisničkog ključa. |
| Bajtovi vrednosti | Tačna vrednost za `PUT`. |
| Kontrolna suma | Otkriva kompletan, ali oštećen okvir. |

Kontrolna suma mora da pokriva operaciju, redni broj, dužine, ključ i vrednost. Da li pokriva i prefiks dužine jeste **TEAM CHOICE**, dokumentovan u `FORMAT.md`.

Zaštita dužine okvira/zaglavlja obavezna je čak i ako završna kontrolna suma zapisa pokriva i te bajtove. Oporavak mora razlikovati sledeće slučajeve pre nego što poveruje deklarisanoj veličini za dodelu memorije:

- fizički EOF preseca zaštićeno zaglavlje → nepotpun završni zapis;
- kompletno zaštićeno zaglavlje je važeće, ali njegov ograničeni deklarisani okvir prelazi EOF → nepotpun završni zapis;
- kompletno zaštićeno zaglavlje ne prolazi zaštitnu proveru → oštećenje, uključujući slučaj kada je poslednji zapis;
- važeći kompletan okvir ne prolazi proveru završne kontrolne sume → oštećenje.

Duplirana dužina u obliku bitovskog komplementa ili mali CRC zaglavlja prihvatljivi su dizajni. Tačan raspored je **TEAM CHOICE**, prikazan u `FORMAT.md`.

#### 16.3.1 Konkretan preporučeni WAL raspored

Timovi koji ne žele da projektuju drugačije kodiranje mogu tačno usvojiti ovaj **RECOMMENDED BASELINE**. Svi celi brojevi su big-endian. `u16` i `u32` označavaju nenegativan bitovski obrazac sačuvan u dva ili četiri bajta; Java kod ih po potrebi proširuje pre aritmetičkih operacija.

Preporučeno zaglavlje segmenta od 24 bajta:

| Offset | Veličina | Polje | Validacija |
|---:|---:|---|---|
| `0` | `8` | ASCII magic `LSMWAL01` | Tačno poklapanje bajtova. |
| `8` | `2` | verzija formata fajla `1` (`u16`) | Odbiti svaku nepodržanu vrednost. |
| `10` | `2` | rezervisana nula | Odbiti vrednost različitu od nule u verziji 1. |
| `12` | `8` | pozitivan ID segmenta | Mora odgovarati ID-ju u imenu fajla. |
| `20` | `4` | CRC32C zaglavlja | Pokriva bajtove `0..19`. |

Preporučeni okvir zapisa promenljive dužine, gde su `k` i `v` dekodirane dužine ključa/vrednosti u bajtovima:

| Offset | Veličina | Polje | Validacija |
|---:|---:|---|---|
| `0` | `4` | `totalFrameLength` (`u32`) | Tačno `30 + k + v`; ograničeno javnim maksimumima ključa/vrednosti pre dodele memorije. |
| `4` | `4` | bitovski komplement `totalFrameLength` | Mora biti jednak `totalFrameLength XOR 0xFFFFFFFF`. |
| `8` | `2` | verzija zapisa `1` (`u16`) | Odbiti nepodržane vrednosti. |
| `10` | `1` | vrsta | `1 = PUT`, `2 = DELETE`. |
| `11` | `1` | rezervisana nula | Odbiti vrednost različitu od nule u verziji 1. |
| `12` | `8` | pozitivan redni broj mutacije | Mora rasti u redosledu skeniranja WAL-a. |
| `20` | `2` | dužina ključa `k` (`u16`) | `1..128`, zatim važeći bajtovi ključa projekta. |
| `22` | `4` | dužina vrednosti `v` (`u32`) | `0..262144` za `PUT`; tačno `0` za `DELETE`. |
| `26` | `k` | bajtovi ključa | Obavezni ASCII/UTF-8 bajtovi. |
| `26 + k` | `v` | bajtovi vrednosti | Prisutni za `PUT`; prazan PUT ima nula bajtova. |
| `26 + k + v` | `4` | CRC32C zapisa | Pokriva bajtove `8..(25 + k + v)`, od verzije zapisa do poslednjeg bajta ključa/vrednosti. |

Najmanji važeći zapis projekta ima `31` bajt jer ključ ima najmanje jedan bajt; najveći ima `262302` bajta. Dekoder najpre čita osmobajtno zaštićeno zaglavlje dužine, proverava komplement i granice, pa tek onda dodeljuje memoriju za ostatak okvira ili ga čita. Zatim proverava da unutrašnje dužine tačno objašnjavaju `totalFrameLength`, validira pravila vrste/ključa i na kraju proverava CRC. Upravo taj redosled razlikuje „nepotpun završetak“ od „kompletnog oštećenog okvira“.

Ova osnova je namerno jednostavna, a ne prostorno optimalna. Tim koji bira drugačiji raspored preuzima odgovornost da dokaže iste granice i razlike između otkaza i prikaže tačne bajtove u `FORMAT.md`.

### 16.4 Pravila validacije WAL-a

Pri oporavku:

- zapisi moraju imati strogo rastuće redne brojeve u redosledu skeniranja;
- nepotpun završni okvir na fizičkom EOF-u sme se odseći do početka okvira samo kada EOF preseca zaštićeno zaglavlje ili kada kompletno važeće zaštićeno zaglavlje deklarisani ograničeni okvir proteže preko EOF-a;
- potpuno prisutan okvir sa neispravnom kontrolnom sumom jeste oštećenje i prekida pokretanje;
- nevažeći okvir u unutrašnjosti segmenta prekida pokretanje;
- bajtovi posle oštećenog ili nepotpunog unutrašnjeg okvira nikada se ne smeju neprimetno preskočiti;
- nepoznate vrste ili verzije zapisa prekidaju pokretanje;
- identifikator segmenta koji nije usaglašen sa njegovim validiranim zaglavljem prekida pokretanje.

Samo nepotpun završni okvir podleže automatskom odsecanju. „Kontrolna suma je pogrešna blizu EOF-a“ nije dovoljan razlog da se odseče kompletan okvir.

Ovo pravilo se oslanja na podržanu pretpostavku o skladištu: bajtovi uspešno završenog sync poziva kasnije ne nestaju. Završetak nastao padom tokom nepotvrđenog dopisivanja može se oporaviti. Namerno odsecanje bajtova iz prethodno potvrđenog završnog WAL okvira ne može se posmatranjem razlikovati od takvog prekinutog dopisivanja ako ne postoji druga trajna kopija; zato Checkpoint 1 ne tvrdi da obezbeđuje uspešan oporavak od tog jačeg oblika oštećenja. Kasnija replikacija daje dodatne kopije, ali ne menja pravilo lokalnog parsera.

### 16.5 Evidencija WAL poziva za trajnost

Mehanizam izlaže brojače za:

- pokušaje dopisivanja zapisa;
- završena dopisivanja zapisa;
- pokušaje WAL force poziva;
- uspešne WAL force pozive;
- upisane WAL bajtove;
- zapise ponovo primenjene pri oporavku;
- odsečene prekinute završetke.

Ovi brojači su dokaz za testove, a ne metrike performansi.

