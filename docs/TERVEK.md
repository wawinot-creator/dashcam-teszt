# Tervek / megbeszélés alatt (nincs még megépítve)

Ez az ág NEM indít buildet (csak a `main` épít).

## Piszkozat a kódban (ezen az ágon)
- km/h a videón a dátum mellé, egy sorban (RecorderService.overlayText)
- zoom gomb átalakítása (rövidebb felirat, lent középen) – a felhasználó szerint a zoom gomb elhagyható

## Megbeszélés alatt
- Minőségi fokozatok gombokkal (S21, 40 GB keret):
  - Takarékos: Full HD, 8 Mbit/s (~120 MB/2 perc)
  - Közepes: Full HD, 12 Mbit/s (~180 MB/2 perc)
  - Magas: 4K, 40 Mbit/s (a mostani) – vagy 4K 24 Mbit/s
  - Ultra: 4K, 55 Mbit/s (az S21 saját appnak nem ad 60 fps-t és 8K-t)
  - Váltáskor ~1–2 mp kiesés; a többi beállítás (záridő, éjszakai fényerő stb.) marad, a részletesek "Haladó" alá
- km/h a videón: be/ki kapcsoló és/vagy külön feliratfájl (.srt) – még nincs döntés
- Szembesütő nap / kiégés: fénymérés az út felől (alsó rész, középre súlyozva), csúcsfény-védelem javítása (nappali pulzálás)
- Ultraszéles gomb: egyelőre nem kell

## Nyitott kérdések a felhasználónak
1. Fokozatok: 8/12/40/55, vagy Magas = 4K 24, Ultra = 4K 40?
2. Négy gomb egymás mellett, vagy egy gomb, ami lépked?
3. Takarékos módban azonnal sötét képernyő?
4. 40 GB keret marad? (S21-en kevés szabad hely volt)
5. km/h döntés
6. Melyik build van az S21-en?

## Éjszakai fényerő / kiégő rendszámok (felhasználói visszajelzés)
- Este -1 EV és max ISO 2500 kell, mégis kicsit kiégnek a táblák; finomabb EV-lépés kellene (pl. -1,2)
- Ötletek: finomabb EV lista; az "Éjszakai fényerő" listát lejjebb (40/50/60), hogy nappal ne sötétedjen;
  éjszakai rendszám-védelem (kis fényes foltokra érzékeny, lassú visszaengedés);
  tónusgörbe, ami a csúcsfényeket lágyan összenyomja (tesztelni kell az S21-en)
- Válaszok: EV-t este kézzel -1-re, reggel 0-ra állítja (→ Éjszakai fényerő lista lejjebb, hogy ne kelljen);
  3200 ISO-n sok volt a zaj (→ S21-en 2500 marad a plafon); a tónusgörbe tetszik (→ kipróbálni)

## Állóképek elemzése (2026-12-30 esti S21 felvételek, Full HD, ~242 MB/2 perc)
- A km/h MÁR RAJTA VAN a videón (jobb felül); a Galéria "Részletek" nézete levágja a kép tetejét, ezért nem látszott
- Rendszámok többsége olvasható (SZD-250, IKX-420, PJY-686); kiég: közeli fehér autó tábláján, saját fényszóróban
- Szembejövő fényszóró: nagy csillag/köd – szélvédő (ablaktörlő-ívek, belső film), nem beállítás
- Javaslat: tónusgörbe kapcsoló a beállításokban (ki / enyhe / erős), hogy egy úton össze lehessen hasonlítani

## Videó: dashcam_20261230_214130 (1,8 mp, szembejövő autó)
- A szembejövő fényszóró miatt az egész kép sötétebb lesz, majd visszavilágosodik, és közben a színek is elcsúsznak
  (kékes ↔ narancs). Ok: a csúcsfény-védelem a fényszóró foltjára reagál + az automatikus fehéregyensúly a kék LED-re
- Javaslat: nagy, egyedi fényforrás (fényszóró) ne sötétítse az egész képet (rendszám-védelem csak kis foltokra, lassú
  változás); éjjel a fehéregyensúly rögzítése (AWB lock) vagy lassítása
- Parkoló autók táblái 47 km/h-nál oldalt elmosódnak (1/100 s) – ez várható

## 7 vágott esti klip (2026-12-30 18:49–19:45, Full HD)
- A Galéria vágása újrakódolta őket ~11 Mbit/s-ra (mind pontosan ennyi) – mégis jól néznek ki → a "Közepes" Full HD ~12 Mbit/s reális
- Közeli tábla éles, olvasható (AO·MG-491, IKX-420); kiégés csak közeli fehér autó alsó részén (lökhárító) a saját fényszórótól
- Pulzálás nem látszik; a kép egyensúlya jó (út látszik, ég sötét). Fényes lámpák körül csillag = szélvédő

## Döntések (2026-12-31, egy része hívásból, megerősítendő)
- 40 GB keret marad; km/h marad a videón (hívásból)
- 4 fokozat-gomb egymás mellett, oldalt, nem a képen (hívásból)
- Bitráta: 8 kevés; legkisebb 12, ALAP ~16 (a mostani Full HD = beállított 20, a telefon ténylegesen ~16-ot ír), feljebb szép tájakhoz
  Javaslat: Takarékos FHD ~12 | Normál (alap) FHD = mostani | Szép 4K 40 | Ultra 4K 55
- Éjszakai mód: KÉZI GOMB (be/ki), nem automatikus: -1 EV + tónusgörbe (+ rögzített fehéregyensúly). Nappal semmi változás.
- Nappal minden jó; egyedül a szembesütő nap: ötlet kell (képek jönnek)

## build-19 (elkészült)
- 4 fokozat-gomb (Takarékos FHD 15 → ~12 | Normál FHD 20 → ~16, alap | Szép 4K 40 | Ultra 4K 55), az app megjegyzi
- Nagy Éjszaka gomb (a sötét képernyőn is): éjszakai EV (alap -1,0) + tónusgörbe (enyhe/erős) + színek rögzítése
  szembejövő fénynél; reggel 8-kor magától kikapcsol; éjszakai módban a csúcsfény-védelem nem sötétít
- Szembefény-kompenzáció nappal: ha >5% kiégett és az út sötét, az expozíció az útra igazodik
- Zoom gomb kivéve; finomabb EV-lista; Éjszakai fényerő lista lejjebb (40-től); melegedéskor 1080p-n max 20 Mbps
- A piszkozat ág kódja (km/h áthelyezése, zoom gomb átalakítása) NEM került be: a km/h marad jobb felül
