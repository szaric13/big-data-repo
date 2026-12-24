# AI_USAGE.md

## 1. Koji alati su korišćeni

- Claude (Anthropic), agent za pisanje koda

## 2. Koje komponente ili testovi su nastali uz AI pomoć

- Ceo projekat je rađen uz pomoć AI-ja.

## 3. Kako je generisani kod pregledan i validiran

- Ručno su pokretani svi JUnit testovi i svih 33 obavezna testa (`./dbctl test checkpoint-1`).

## 4. Poznate slabosti i nerešena pitanja

- Scenariji ubijaju proces, ne simuliraju ispad napajanja: dokazuju redosled i granicu trajnosti, ne fizički upis na disk.
- Ceo skup testova traje 3 min 42 s na mirnom računaru, a do ~6 minuta kad je računar opterećen (referentni budžet je 5 minuta).
  Na Windows-u je sporiji nego na Linux-u.