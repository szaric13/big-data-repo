# Indeks izvoda iz specifikacije (docs/spec)

Ovo su izvodi iz zvanične specifikacije predmeta (Project_Info i Checkpoint 1). Merodavan je original; ovde je samo ono
što je potrebno za rad, bez nagomilanog nastavnog teksta. Fajlovi se ne menjaju.

| Fajl | Sadržaj | Kada ga čitati |
|---|---|---|
| 01_Deo_I_II_semantika_put_get_memtable.md | zadatak, semantika, invarijante, put mutacije, MemTable, GET/SCAN, konkurentnost | osnova engine-a |
| 02_Deo_III_WAL_14-16.md | raspored direktorijuma, binarna pravila, WAL format i oporavak | WAL |
| 03_Deo_III_SSTable_Manifest_17-18.md | SSTable format, manifest, atomska zamena, validacija | SSTable i manifest |
| 04_Deo_IV_Compaction_20_i_invarijante.md | compaction protokol + invarijante I1-I9 | compaction |
| 05_Deo_V_Status_Admin_Logovi_23_24_27.md | ručni flush/compact, status i statistike, logovi | status, admin, logovi |
| 06_Deo_V_Failpoints_26.md | failpoint katalog (21 ime) i zajednički failpoint API | failpoint-i |
| 07_Deo_V_Inspect_25.md | offline inspect, izvod iz testova koji ga koriste | inspector |
| 08_HTTP_API_i_omotac_cvora.md | javni API, omotač greške, health, životni ciklus, portovi | HTTP sloj |
| 09_Infra_Docker_dbctl_testovi.md | Docker topologija, dbctl, izveštaj, pravila testiranja, predaja i rubrika | infrastruktura i testovi |
| tests/10_API.md ... tests/15_MDL.md | pun opis svakog od 33 scenarija (postavka, postupak, kriterijum, ishodi) | pisanje testova, po kategoriji |

Svaki fajl počinje oznakom odeljka originala. Brojevi odeljaka (npr. §26) odnose se na Project_Info ili CP1; vidi zaglavlje.
