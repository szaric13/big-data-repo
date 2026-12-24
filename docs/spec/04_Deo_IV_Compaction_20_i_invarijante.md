# Checkpoint 1 — lokalni LSM mehanizam sa garancijom trajnosti


## 20. Compaction protokol

### Objašnjenje za nastavu: zamena fajlova bez promene odgovora

Compaction čita više objavljenih uređenih fajlova, razrešava višestruke verzije i upisuje zamenske fajlove. U ovoj kontrolnoj tački zadržava tombstone zapise. Novi fajlovi postaju merodavni samo kroz zamenski manifest; stari ulazni fajlovi brišu se tek nakon toga.

Asistent može proveriti ideju skeniranjem pre i posle: lista fajlova može da se promeni, ali svaki odgovor `GET` i `SCAN` mora ostati identičan. Pad pre objavljivanja manifesta ostavlja stari skup merodavnim. Pad posle objavljivanja ostavlja novi skup merodavnim čak i ako stari fajlovi još nisu očišćeni.

Checkpoint 1 koristi namerno jednostavan **major compaction**.

### 20.1 Izbor i okidač

- Automatski compaction pokreće se kada su objavljene najmanje četiri SSTable.
- Administrativni API može izričito zatražiti compaction.
- Jedan compaction bira stabilan snapshot svih SSTable objavljenih u trenutku izbora.
- **RECOMMENDED BASELINE:** jedna brava održavanja serijalizuje cele flush i compaction poslove; izgradnje se ne preklapaju.
- **TEAM CHOICE:** izgradnje se mogu preklapati. U tom dizajnu kasniji flush može objaviti tabelu koju tekući compaction nije izabrao.
- **REQUIRED u svakom dizajnu:** objavljivanje manifesta je serijalizovano, a svaki objavljivač učitava najnoviji manifest i ponovo validira pretpostavke o ulazima dok drži zaštitu objavljivanja/mehanizma.

Konkretno, posle oporavka pri pokretanju i posle svakog objavljivanja manifesta, spreman mehanizam proverava broj objavljenih tabela. Ako ih ima najmanje četiri i nijedan automatski compaction već nije u redu ili u toku, stavlja jedan u red. Po završetku tog posla proverava ponovo jer preklopljeni flush može i dalje ostaviti četiri ili više tabela. Okidač ne mora odlagati odgovor mutacije u prvom planu, ali ne sme biti neprimetno zaboravljen; stanje reda/izvršavanja vidljivo je u statusu skladišta. Ručni poziv može sažeti dve ili više tabela iako je automatski prag četiri.

### 20.2 Pravilo spajanja

Compactor obavlja k-struko spajanje izabranih ulaznih tabela:

- za svaki ključ zadržava zapis sa najvećim rednim brojem;
- zadržava tombstone zapise;
- čuva rastući redosled ključeva;
- pravi nov retki indeks i Bloom filter;
- upisuje jednu novu izlaznu SSTable, osim ako je ulazni skup prazan.

Uklanjanje tombstone zapisa (garbage collection) zabranjeno je u Checkpoint 1. Bez zasebno dokazanog pravila pokrivenosti, brisanje tombstone zapisa moglo bi oživeti stariju vrednost iz neizabranog ili kasnije viđenog izvora.

### 20.3 Obavezni redosled objavljivanja

1. Preuzeti identitete izabranih ulaznih tabela pod stabilnim pogledom na manifest.
2. Spojiti ih u jednu privremenu izlaznu SSTable.
3. Izvršiti force nad završenim izlaznim fajlom.
4. Atomski ga preimenovati u konačno SSTable ime.
5. Izvršiti force nad SSTable direktorijumom.
6. Proveriti da izabrani ulazi i dalje mogu biti zamenjeni.
7. Objaviti kompletan nov manifest koji uklanja izabrane ulaze i dodaje izlaz.
8. Objaviti odgovarajuće stanje u memoriji.
9. Obrisati zastarele ulazne fajlove.
10. Izvršiti force nad SSTable direktorijumom posle brisanja.

### 20.4 Prolazak kroz compaction

Compaction menja fizičku predstavu, a ne logički sadržaj. Ako `GET` ili `SCAN` vrati drugačiji rezultat samo zato što je compaction izvršen, razrešavanje verzija ili objavljivanje je neispravno.

| Korak | Šta implementacija radi | Zašto je potrebno |
|---:|---|---|
| 1 | Pod stabilnim pogledom na manifest beleži izabrane ID-jeve ulaza, njihove metapodatke i osnovnu generaciju manifesta. Preuzima bezbedne reference za čitanje tih nepromenljivih fajlova. | Spajanje mora imati definisan ulazni skup. Preuzimanje ID-jeva daje objavljivanju precizan uslov za ponovnu validaciju umesto poređenja neodređenih brojeva tabela. To ostaje korisno čak i kada serijalizacija održavanja u osnovnom dizajnu čini proveru trivijalno uspešnom. |
| 2 | Otvara uređene iteratore izabranih tabela i obavlja k-struko spajanje u privremeni izlaz. Za svaki ključ čuva zapis sa najvećim rednim brojem i zadržava tombstone zapise. | Nadovezivanje bi narušilo redosled i očuvalo sukobljene verzije. Izbor prema starosti tabele umesto prema rednom broju može vratiti zastarele podatke. Izbacivanje tombstone zapisa bez dokazanog pravila pokrivenosti može oživeti stariju vrednost. |
| 3 | Završava kompletnu izlaznu SSTable i izvršava force, uključujući njen nov indeks, filter, metapodatke i kontrolne sume. | Ulazi su i dalje merodavni, pa se pri svakom otkazu izgradnje ili sinhronizacije izlaz može odbaciti bez logičke štete. Izlaz bez izvršenog force poziva ne može bezbedno zameniti trajne ulaze. |
| 4 | Atomski premešta izlaz na njegovo konačno ime tabele. | Time se završen privremeni fajl pretvara u važećeg kandidata sa konačnim imenom. I dalje ostaje orphan dok ga manifest ne referencira. |
| 5 | Izvršava force nad SSTable direktorijumom. | Konačno ime mora biti trajno pre nego što manifest zavisi od njega. To je isti redosled zavisnosti koji koristi flush. |
| 6 | Preuzima zaštitu objavljivanja manifesta/mehanizma, učitava najnoviji trenutni manifest i potvrđuje da je svaki izabrani ulaz još prisutan i još referencira očekivani nepromenljivi fajl. | U osnovnom serijalizovanom modelu ovo treba da uspe. U dizajnu sa preklapanjem, flush ili drugi dozvoljeni objavljivač može promeniti generaciju. Compactor sme da sačuva nepovezane dodatke, ali ne sme ukloniti ulaz na osnovu zastarelih pretpostavki. |
| 7 | Pravi i atomski objavljuje kompletan manifest ponovo izračunat nad najnovijim stanjem: uklanja tačno izabrane ulaze, dodaje izlaz, zadržava svaku nepovezanu trenutnu tabelu i čuva trenutni flushed high-water mark. | Jedan atomski prelaz metapodataka sprečava da oporavak izabere slučajnu mešavinu, kao što su istovremeno nedostajući ulazi i izlaz. Compaction nije prebacio nove WAL podatke kroz flush, pa ne sme samostalno pomerati `flushedThroughSequence`. |
| 8 | Objavljuje isti nov skup tabela novim čitaocima, dok postojeći čitaoci zadržavaju bezbedne reference na prethodni nepromenljivi pogled. | Novi zahtevi treba da prestanu da koriste suvišne ulaze, ali čitalac koji je počeo pre objavljivanja mora moći da završi konzistentno. Nepromenljivi pogledi čine ovu predaju razumljivom. |
| 9 | Kada nijedan čitalac više ne može koristiti stare reference fajlova, briše izabrane ulazne SSTable. | Fizičko brisanje je namerno poslednje. Pad pre brisanja ostavlja bezopasne orphan fajlove; brisanje pre objavljivanja manifesta može uništiti jedinu merodavnu predstavu. |
| 10 | Izvršava force nad SSTable direktorijumom posle brisanja. | Time se čišćenje trajno završava. Ako ne uspe, manifest i dalje štiti ispravnost i oporavak može prepoznati zaostale ulaze kao orphan fajlove. |

#### Razrađen primer: verzije i opciono konkurentni flush

Izabrani ulazi sadrže:

- SSTable 4: `alpha @ 10 = A`, `beta @ 11 = B`;
- SSTable 7: `alpha @ 18 = DELETE`, `gamma @ 19 = G`.

Izlaz compaction operacije zadržava `alpha @ 18 = DELETE`, `beta @ 11 = B` i `gamma @ 19 = G`. U implementaciji sa preklapanjem održavanja, flush može objaviti SSTable 9 sa `delta @ 25 = D` dok to spajanje traje. Pri objavljivanju compaction ponovo računa promenu nad najnovijim manifestom, zamenjuje samo tabele 4 i 7 svojim izlazom i čuva tabelu 9. U preporučenoj serijalizovanoj osnovi flush jednostavno čeka i objavljuje posle toga. Oba ishoda su ispravna. Nijedan dizajn ne poredi ID-jeve tabela da bi odlučio da li je zapis noviji.

Ako su se uslovi za zamenu promenili, odbaciti izlaz kao orphan i pokušati kasnije. Nikada ne objavljujte manifest izračunat na osnovu zastarelih pretpostavki.

### 20.5 Ishodi pada tokom compaction operacije

| Trenutak pada | Merodavno stanje posle oporavka |
|---|---|
| Pre objavljivanja izlaznog manifesta | Stare ulazne SSTable; izlaz je privremen ili orphan. |
| Posle objavljivanja izlaznog manifesta, pre brisanja ulaza | Nova izlazna SSTable; stari ulazi su orphan fajlovi. |
| Tokom brisanja orphan fajlova | Manifest ostaje merodavan; čišćenje se nastavlja. |

Čitaoci koji već koriste stari nepromenljivi pogled na manifest smeju da završe pre fizičkog brisanja njegovih fajlova. Implementacija mora uskladiti životni vek čitalaca ili odložiti brisanje tako da nikada ne ukloni fajl koji je još u aktivnoj upotrebi.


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

