# Stardew Farm Editor

Editor web per visualizzare e modificare i salvataggi della fattoria e delle piantagioni di **Stardew Valley 1.6** direttamente nel browser.

## Demo live
https://r-liciotti.github.io/stardew-farm-editor/

## Funzionalità principali
- **Interfaccia in stile Stardew Valley ("Study")**: cornici in legno, pannelli in pergamena, font pixel (`Pixelify Sans` e `VT323`), icone pixelate e modalità giorno/sera.
- **Asset reali del gioco (1.6)**:
  - **Edifici reali** (`houses.png`, `Greenhouse.png`, `Barn`, `Big/Deluxe Barn`, `Coop`, `Big/Deluxe Coop`, `Shed`, `Big Shed`, `Silo`, `Well`, `Mill`, `Stable`, `Fish Pond`, `Junimo Hut`, `Shipping Bin`, `Gold Clock`, Obelischi, `Pet Bowl`, Cabins).
  - **Colture e semi reali** da `TileSheets/crops.png`, `Maps/springobjects.png` e `TileSheets/Objects_2.png` (inclusi Carota, Zucca estiva, Broccolo e Melone polveroso 1.6).
  - **Terreno zappato auto-tile** (`hoeDirt.png` / `hoeDirtSnow.png`) asciutto e bagnato, più alberi stagionali, alberi da frutto, irrigatori, spaventapasseri, casse e macchinari.
- **Modifica completa dell'orto**: strumenti Pennello e Area, semina, maturazione istantanea, annaffiatura/asciugatura, ripristino a seme, zappatura, rimozione pianta/zolla, azioni rapide su tutta la mappa e Undo/Redo (`Ctrl+Z` / `Ctrl+Y`).
- **100% client-side**: il salvataggio viene letto e riscritto interamente nel browser con verifica del tag finale `</SaveGame>`.

> **Nota:** fai sempre un backup del tuo file di salvataggio originale prima di sostituirlo con quello esportato.

## Crediti e licenza
- Stile UI e asset di cornice/icone ispirati a [colecrouter/stardew-save-editor](https://github.com/colecrouter/stardew-save-editor) (licenza MIT).
- Sprite ed elementi grafici di *Stardew Valley* © ConcernedApe (usati per fini fan / fair use non commerciale; non coperti da licenza MIT).
