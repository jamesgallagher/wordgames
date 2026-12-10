# WordGames app icon (Concept A: letter tiles)

Two cream letter tiles, W and G, on navy `#1E2A4A`. Tiles `#F4E4C1`, tile shadow `#C9B07E`.
All artwork is drawn on Android's 108 × 108 adaptive-icon grid. Letters are outlined paths, so no fonts are needed.

## Source SVGs
- `icon-master.svg`: full-bleed square (background + tiles). The source of truth.
- `icon-foreground.svg`: adaptive-icon foreground layer (tiles only, transparent).
- `icon-background.svg`: adaptive-icon background layer (solid navy).
- `icon-monochrome.svg`: Android 13+ themed-icon layer (single colour, letters cut out).
- `icon-rounded.svg`, `icon-round.svg`: pre-masked variants for legacy launchers and other uses.

## PNGs (`png/`)
- `ic_launcher_foreground|background|monochrome-<density>.png`: adaptive layers at 108dp (mdpi 108 … xxxhdpi 432 px).
- `ic_launcher-<density>.png`, `ic_launcher_round-<density>.png`: legacy 48dp icons (48 … 192 px).
- `play-store-512.png`: full square, 512 px (stores apply their own mask).
- `unraid-512.png`: rounded square, 512 px, for the Unraid Docker template icon.
- `icon-1024.png`: full square, 1024 px.

## Suggested Android wiring
Preferred: convert the three layer SVGs to vector drawables (`drawable/ic_launcher_foreground.xml`, `ic_launcher_background.xml`, `ic_launcher_monochrome.xml`) and reference them from `mipmap-anydpi-v26/ic_launcher.xml` and `ic_launcher_round.xml` (`<adaptive-icon>` with `<background>`, `<foreground>`, `<monochrome>`). Use the legacy PNGs for `mipmap-<density>/` as the pre-API-26 fallback.
