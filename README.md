# dlsm-engine: kontrolna tačka 1 (standalone LSM baza ključ-vrednost)

Jedan proces baze (`dlsm.server.Main`) sa trajnim direktorijumom, javnim API-jem na 8080 i admin/test API-jem na 8082.
Klaster nije deo ove kontrolne tačke (vidi `config/cluster.json` i `DESIGN.md`). Specifikacija je merodavna; ovde je samo
ono što je potrebno da se projekat izgradi, pokrene, testira i pregleda.

## Zahtevi

- Docker režim (podrazumevan): Docker sa `docker compose` (Docker Desktop ili Docker Engine) i POSIX `sh`.
- Razvojni režim bez Dockera: JDK 21 i Maven (ili `./mvnw`), POSIX `sh`.
- **`docker build` traži internet**: Maven preuzima plugin-e i zavisnosti (JUnit je samo test zavisnost), a osnovne slike dolaze
  sa Docker Hub-a. Bez interneta se slika ne može izgraditi.
- **Windows:** `dbctl` pokreći iz **Git Bash-a ili WSL-a**. Skripta mora imati LF završetke redova (`.gitattributes` to
  nameće: `dbctl text eol=lf`, `*.sh text eol=lf`); CRLF lomi `#!/bin/sh`.
- **Izvršni bit:** `dbctl` mora biti izvršiv u repozitorijumu. Ako nije (npr. posle kopiranja preko Windowsa):
  `git update-index --chmod=+x dbctl` (na Linuxu/macOS-u i `chmod +x dbctl`).

## Brzi početak (Docker)

```sh
./dbctl build                                   # gradi obe slike (standalone i student-tests), ne pokreće servise
./dbctl up standalone                           # pokreće servis, čeka /health/ready (najviše 20 s)
./dbctl status                                  # JSON status (uključuje polje health)
./dbctl test checkpoint-1 --list                # 33 stabilna ID-ja
./dbctl test checkpoint-1 --seed 12345 --case CP1-API-001
./dbctl test checkpoint-1 --seed 12345          # sva 33 scenarija
./dbctl down                                    # zaustavlja; volumeni OSTAJU
./dbctl reset                                   # briše volumene ovog projekta i privremene izveštaje
```

## Razvojni lokalni režim (`DBCTL_LOCAL=1`, bez Dockera)

Isti interfejs komandi, ali se jar pokreće direktno (`java -cp target/classes ...`) nad direktorijumom `.dbctl-local/data`.
Namenjen je razvoju; **ocenjivanje koristi Docker režim**.

```sh
export DBCTL_LOCAL=1
./dbctl build                      # mvn package (bez testova)
./dbctl up standalone              # 127.0.0.1:18080 (javni), 127.0.0.1:18082 (admin)
./dbctl test checkpoint-1 --seed 7 --case CP1-WAL-001
./dbctl down && ./dbctl inspect wal
./dbctl reset
```

## Komande `dbctl`

| Komanda | Efekat |
|---|---|
| `build` | gradi sve obavezne slike bez pokretanja servisa (lokalno: `mvn package`) |
| `up standalone` | pokreće profil `standalone`; periodično ispituje `/health/ready` do 20 s i ispisuje napredak; zatim čeka (najviše 10 s) da Docker prijavi `healthy` (upozorenje ako ne stigne; izlazni kod zavisi samo od sopstvene provere) |
| `up cluster` | nije deo ove kontrolne tačke: poruka i izlazni kod različit od nule |
| `down` | zaustavlja kontejnere; volumeni se ne brišu |
| `reset` | briše volumene projekta (samo sa oznakom ovog `dlsm-*` projekta) i `reports/artifacts`, `reports/checkpoint-*.json` |
| `status` | JSON: `mode`, `project`, `running`, `health`, `services` (izlaz `docker compose ps -a`) |
| `logs [-f]` | ispisuje (ili prati) dnevnike; ne menja stanje |
| `test checkpoint-1 [--seed N] [--case ID]... [--list] [--url]` | izvršavač studentskih testova kao jednokratni kontejner (`run --rm`), `reports/` montiran; vraća izlazni kod izvršavača |
| `inspect manifest\|wal [--frames]\|sstable <id-ili-fajl> [--records]` | offline inspector nad volumenom (samo za čitanje, bez mreže) |

Povratna vrednost je `0` samo pri uspehu; `2` je greška upotrebe. `test` vraća `0` samo ako su SVI izabrani scenariji PASSED.

- `--url`: scenariji koji to podržavaju idu black-box prema servisu `standalone` (`http://standalone:8080`, `:8082`); `dbctl`
  ga prethodno pokreće sa `TEST_MODE=true`. Traži čist volumen (`./dbctl reset` pre toga).
- `inspect`: pokreće inspector nad volumenom servisa. Ako servis radi, na stderr se ispisuje upozorenje i pregled se ipak
  izvršava samo za čitanje (rezultat može biti nedosledan); pouzdan pregled je posle `./dbctl down`. U Docker režimu je
  `<fajl>` putanja unutar volumena (`/var/lib/dlsm/lsm/sst/...`), a najlakše je navesti ID tabele.
- Svaki `test` pokreće sopstveni Compose projekat (`<projekat>-t<vreme>-<pid>`) koji se posle toga ruši bez brisanja
  volumena; ostale komande dele stabilno ime projekta po checkout-u (`dlsm-<cksum putanje>`; `DBCTL_PROJECT` ga menja, ali
  mora početi sa `dlsm-`).

## Portovi

| Šta | U kontejneru | Na računaru (samo 127.0.0.1) |
|---|---|---|
| javni API | 8080 | `127.0.0.1:18080` (`DLSM_PUBLIC_HOST_PORT`) |
| admin/test API | 8082 | `127.0.0.1:18082` (`DLSM_ADMIN_HOST_PORT`) |

Unutar Compose mreže servis je `standalone` (`http://standalone:8080`, `http://standalone:8082`). Docker socket se nikad ne
montira. Admin API nema autentikaciju: sme da radi samo u izolovanoj mreži.

## Promenljive okruženja

| Promenljiva | Podrazumevano | Značenje |
|---|---|---|
| `NODE_ID` | `standalone` | identitet čvora; mora odgovarati `node.json` na volumenu, inače `FAILED` |
| `DATA_DIR` | `/var/lib/dlsm` | koren trajnog stanja |
| `TEST_MODE` | `false` | `true` uključuje failpoint-e, ručni flush/compact i reset brojača; `dbctl test` ga uključuje |
| `PUBLIC_PORT` / `ADMIN_PORT` | `8080` / `8082` | portovi u procesu (`0` = slučajan, za testove) |
| `MEMTABLE_MAX_BYTES` | `1048576` | prag MemTable (≥ 1) |
| `COMPACTION_THRESHOLD` | `4` | broj tabela koji pokreće compaction (≥ 2) |
| `DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64` | nepostavljeno | Base64 JSON pravila failpoint-a primenjenih pre oporavka; samo uz `TEST_MODE=true` |

Postavljena a prazna ili nevažeća promenljiva je greška pokretanja (ne pogađa se). Compose prosleđuje `MEMTABLE_MAX_BYTES`,
`COMPACTION_THRESHOLD` i bootstrap failpoint-e samo ako su postavljeni u okruženju.

`dbctl` promenljive:

| Promenljiva | Značenje |
|---|---|
| `DBCTL_LOCAL=1` | razvojni lokalni režim (bez Dockera) |
| `DBCTL_DRY_RUN=1` | umesto izvršavanja ispisuje docker komande (samo Docker režim) |
| `DBCTL_PROJECT` | ime Compose projekta; mora počinjati sa `dlsm-` |
| `DBCTL_UID`, `DBCTL_GID` | korisnik kontejnera `student-tests` (vlasnik `reports/`). Na **Linuxu** podrazumevano uid/gid korisnika koji pokreće `dbctl`; na **Windowsu/macOS-u** podrazumevano `10001:10001` (uid iz Git Bash-a slika ne poznaje). Ako se pojavi greška o pravima nad `reports/`, postavi ih na `10001` (`export DBCTL_UID=10001 DBCTL_GID=10001`) |
| `DLSM_PUBLIC_HOST_PORT`, `DLSM_ADMIN_HOST_PORT` | host portovi (podrazumevano 18080, 18082) |
| lokalni režim | `DBCTL_LOCAL_DIR`, `DBCTL_LOCAL_PUBLIC_PORT`, `DBCTL_LOCAL_ADMIN_PORT`, `DBCTL_REPORTS_DIR`, `DBCTL_CLASSPATH`, `DBCTL_JAVA`, `DBCTL_MVN` |

## Raspored volumena (`/var/lib/dlsm`, formati u `FORMAT.md`)

```text
LOCK                          OS brava: samo jedan proces vlasnik direktorijuma
node.json                     {"formatVersion":1,"nodeId":"..."}
lsm/MANIFEST.json             jedini izvor skupa objavljenih SSTable (manifest v2 sa CRC32C)
lsm/wal/wal-<20 cifara>.log   WAL segmenti
lsm/sst/sst-<20 cifara>.sst   SSTable (objavljuje ih samo manifest)
lsm/tmp/                      privremeni fajlovi (oporavak ih proverava/odbacuje)
```

Izvorni kod, izgradnja i izveštaji ne pripadaju volumenu baze.

## Izveštaj i ponavljanje scenarija

Svako pokretanje piše `reports/checkpoint-1-<seed>.json` (pre izlaza različitog od nule):

```json
{ "schemaVersion": 1, "suite": "checkpoint-1", "seed": "12345", "selectedCaseIds": ["CP1-API-001"],
  "cases": [ { "id": "CP1-API-001", "status": "PASSED", "seed": "12345", "durationMs": 1042,
               "mode": "CHILD_PROCESS", "artifactPaths": ["reports/artifacts/CP1-API-001/trace.json", "..."] } ] }
```

- `seed` je **string** (neoznačeni 64-bitni, `0 .. 18446744073709551615`); nevažeći seed je greška upotrebe (izlaz 2).
  Bez `--seed` izvršavač generiše seed, ispisuje ga na stderr i upisuje u izveštaj.
- Svaki izabrani ID ima tačno jednu stavku; `FAILED` stavka nosi `failurePhase` (npr. `SETUP`, `LOGICAL_ORACLE`,
  `NOT_IMPLEMENTED`), `diagnostic` i `tracePath`. `SKIPPED` ili `NOT_IMPLEMENTED` ne daju izlaz `0`.
- `reports/artifacts/<ID>/trace.json`: trag zahteva, odgovora, procesa i faza (vrednosti korisnika se ne upisuju, samo
  dužina i SHA-256); uz njega su dnevnici procesa dece (`node-N.log`).
- **Ponavljanje:** isti `--seed` i isti `--case` daju isti niz operacija (ID-jevi zahteva, ključevi, vrednosti):
  `./dbctl test checkpoint-1 --seed 12345 --case CP1-WAL-001`.
- Trenutno je implementirano svih 33 scenarija (`CP1-API-001`..`005`, `CP1-WAL-001`..`008`, `CP1-FLS-001`..`007`, `CP1-SST-001`..`006`, `CP1-CMP-001`..`005`, `CP1-MDL-001`, `CP1-MDL-002`; `CP1-FLS-005` prolazi uz ispravku engine-a, vidi DESIGN.md 14.10); neimplementiran scenario bi vraćao `FAILED` sa fazom `NOT_IMPLEMENTED`.

## Inspector

Radi nad zaustavljenim volumenom, samo za čitanje (detalji i šema izlaza: `INSPECT.md`):

```sh
./dbctl down
./dbctl inspect manifest
./dbctl inspect wal --frames
./dbctl inspect sstable 1 --records
```

Izlazni kodovi inspector-a: 0 ispravno, 1 I/O greška, 2 pogrešna upotreba, 3 oštećenje, 4 nedostaje objekat, 5 nepodržana verzija.

## Testovi i poznata ograničenja

- Jedinični/komponentni testovi: `./mvnw test`. Testovi pravog procesa i `dbctl` skripte su `@DisabledOnOs(OS.WINDOWS)`.
- **Force direktorijuma na Windowsu:** Java ne može da otvori direktorijum za force, pa se taj korak tamo preskače. Garancija
  trajnosti koja se ocenjuje važi za Linux (Docker kontejner); Windows je samo razvojna platforma.
- Pri prekidu `SIGKILL` (ocenjivani način) trajnost se ne oslanja na uredno gašenje; `SIGTERM` daje izlazni kod 0.
