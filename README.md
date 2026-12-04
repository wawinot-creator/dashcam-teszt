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
