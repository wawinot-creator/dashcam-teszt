# Dashcam kamerateszt (1. lépés)

Egyképernyős Android-app (Kotlin, Camera2), amely felméri a telefon kameráit,
mielőtt a tényleges fedélzeti kamera app elkészül.

## Mit csinál?

- **Kamerainfó** (indításkor magától lefut): minden kamera (listázott, rejtett, fizikai),
  lencse iránya, gyújtótáv, szenzorméret, hardverszint, videóméretek és fps-ek,
  H.265 támogatás, kézi expozíció (záridő, ISO), stabilizálás, gyári videóprofilok,
  és hogy elméletben használható-e két hátsó kamera egyszerre.
- **Tesztfelvétel (10 mp)**: minden hátsó kamerával felvesz 10 másodpercet a legnagyobb
  felbontásban (ha nem megy, 1920x1080-ban újrapróbálja), majd ellenőrzi a fájlt.
- **Két kamera egyszerre**: kipróbálja a két hátsó kamerás felvételt (logikai kamerán
  belül két fizikai streammel, illetve két külön megnyitott kamerával).
- **Másolás**: a teljes eredményszöveget vágólapra teszi.

A tesztvideók a **Galéria → Movies / DashcamTeszt** mappába kerülnek (fekvő tájolással).

## Építés

Minden `main` ágra küldött változásnál a GitHub Actions megépíti a debug APK-t, és
közzéteszi a repository **Releases** oldalán (`build-N` néven).

## Telepítés a telefonra

1. A telefon böngészőjében nyisd meg: `https://github.com/<felhasználónév>/<repo>/releases`
2. A legfelső (legújabb) kiadásnál koppints a `dashcam-teszt-N.apk` fájlra → letöltés.
   Ha a böngésző figyelmeztet („ártalmas lehet”), válaszd a **Letöltés mindenképp** lehetőséget.
3. Nyisd meg a letöltött fájlt (értesítésből, vagy a **Saját fájlok → Letöltések** mappából).
4. Ha felugrik, hogy „biztonsági okokból nem telepíthet ismeretlen alkalmazásokat”:
   **Beállítások** → kapcsold be: **Engedélyezés ebből a forrásból** → vissza.
   (Kézzel: Beállítások → Alkalmazások → a böngésző (pl. Chrome / Samsung Internet)
   → Ismeretlen alkalmazások telepítése → Engedélyezés.)
5. **Telepítés**. Ha a Google Play Protect rákérdez: **További részletek → Telepítés mindenképp**.
6. Indítsd el a „Dashcam teszt” appot, és engedélyezd a kamerát.

Frissítésnél ugyanígy telepítsd az újabb APK-t: a régi verziót nem kell előtte törölni.

---

# Dashcam app (a végleges fedélzeti kamera)

Külön app („Dashcam”, `dashcam-N.apk`). A tesztapp mellett telepíthető.

## Működés
- A fő hátsó kamerával vesz fel, a legnagyobb felbontásban (A15: 2336x1080), 30 fps, H.265, állandó bitráta (alap: 20 Mbps).
- 2 perces fájlok a **Movies/Dashcam** mappába (Galériában látszik). Ha a fájlok elérik a keretet (alap: 40 GB), a legrégebbi törlődik.
- A felvétel a töltő csatlakoztatására indul, leválasztás után 5 mp + utófelvétel (alap: 30 mp) múlva áll le.
- Expozíció: rögzített záridő (alap: 1/100 s, éles rendszámokhoz), az ISO-t az app állítja (max. 3200). Sötétben, ha az ISO a maximumon van, a záridő 1/50 s-ig nőhet.
- Hang nincs.

## Első beállítás (egyszer)
1. Telepítsd a `dashcam-N.apk`-t, és nyisd meg. Engedélyezd a kamerát és az értesítéseket.
2. Nyomd meg: **Akkumulátor-optimalizálás kikapcsolása** → Engedélyezés.
3. Nyomd meg: **Indulás bekapcsoláskor: engedély** → kapcsold be: „Megjelenítés más alkalmazások felett”.
4. Samsung: Beállítások → Akkumulátor → Háttérhasználat korlátai → **Soha nem alvó alkalmazások** → add hozzá a Dashcamet.
5. Az előnézeten állítsd be a telefon helyzetét. Fekve, a telefon teteje balra. Ha fordítva rögzíted: Beállítások → Kép elforgatása 180°.

Ezután az appot be lehet zárni. Az értesítési sávban látszik, hogy fut. Teljesen leállítani a **Kilépés** gombbal lehet.
