# Strands content: scraping the source's daily board

Research notes for the change that makes **Strands serve the source's daily board**,
the same way Connections and Wordle are scraped. Decision: **D43** (supersedes D42's
content-source clause; the rest of D42 stands). Generator plan: `research/strands-plan.md`.

All endpoint facts below were verified live on **2026-12-12** against the public
endpoints. No puzzle content is reproduced beyond what is needed to document a field.

---

## 1. The endpoint

```
GET /svc/strands/v2/YYYY-MM-DD.json
```

- **On the configured source** (`PUZZLE_SOURCE_URL`; D63 — no domain literal in the repo).
- **No authentication and no cookies.** Same class of endpoint as
  `/svc/connections/v2/…` and `/svc/wordle/v2/…`.
- **`YYYY-MM-DD` is the puzzle day** (the date the source prints on the game screen).
- The source also exposes `/svc/games/state/strands/latests` (a player's own saved games,
  needs the source's signed-in session cookie) and `/svc/strands/v2/bonus/{slug}.json` (bonus puzzles).
  **Neither is used.**
- The older `/games-assets/strands/{date}.json` path on the source is retired
  (third-party re-implementations still note it as dead); do not use it.

### 1.1 Availability and error shapes

| Case | Response |
|---|---|
| Published date | `200` + `{"status": "OK", …}` |
| Unpublished date (e.g. 2024-01-01, before launch) | `404` + `{"status": "ERROR", "errors": [...], "results": [...]}` |

**This differs from Wordle**, which returns `200` with `{"status": "ERROR"}` for an
unpublished date. The scraper must treat both **non-2xx** and **`status != "OK"`** as a
scrape failure, and the failure path is the existing retry → admin alert (D8).

### 1.2 Pre-publication (why the 3 AM scrape always finds the day)

Probed on 2026-12-12: the **next** day's puzzle (`2026-12-13`) already returned `200`
with a full board. The source loads the upcoming board before the day rolls for users whose
time zone is ahead of US Eastern. **D2's finding for Connections holds for Strands.**
This is why the retired 7-day pre-queue is not needed (§6).

Out-of-order `id` values on adjacent days (`1217`, `1225`, `1223` for Dec 11–13) show
`id` is an internal catalogue key, **not** the daily number.

---

## 2. Payload fields

Verified on 2026-12-11, 2026-12-12 and 2026-12-13.

| Field | Type | Meaning | Used? |
|---|---|---|---|
| `status` | string | `"OK"` | yes — validation |
| `printDate` | `YYYY-MM-DD` | puzzle day | yes — must equal the requested date |
| `startingBoard` | 8 strings × 6 letters | the board, row 0 = top | yes → `rows` |
| `themeWords` | string[] | 5–8 theme answers, upper case | yes → `themes` |
| `themeCoords` | `{word: [[row, col], …]}` | each word's cells **in spelling order** | yes → `themes[].cells` |
| `spangram` | string | the spanning word, **concatenated** | yes → `crossing.word` |
| `spangramCoords` | `[[row, col], …]` | its cells, in spelling order | yes → `crossing.cells` |
| `clue` | string | the clue shown above the board | yes → `clue` |
| `solutions` | string[] | **every** valid word traceable on the board (~690–1,360), 4+ letters | yes → `valid_words` |
| `editor`, `constructors` | string | the source's staff credits | **no — parsed and discarded (D43)** |
| `id` | int | internal catalogue key, not monotonic | no |
| `themeEmojis` | `{word: emoji}` | share-grid emojis | no |
| `makeFree` | bool | the source's promo flag | no |

### 2.1 Shape checks enforced by the scraper

Every one of these was verified true on the three sampled days, and each is a
rejection if it fails (a wrong board must never be served):

1. `startingBoard` is 8 rows of exactly 6 letters, A–Z.
2. Each `themeCoords[word]` spells that word, step by step, and consecutive cells are
   8-adjacent (diagonals allowed), never repeating a cell.
3. `spangramCoords` spells `spangram` under the same rule.
4. The spangram **touches two opposite sides**: rows 0 and 7, or columns 0 and 5.
   (2026-12-12: rows 0→7, columns 2→3 — its ends are not on the column edges.)
5. Answers **tile the board**: answers + spangram cover all 48 cells exactly once
   (verified: `len(answers ∪ spangram) == 48`, no overlap).
6. `solutions` is non-empty, every entry is 4+ letters, and **every theme word is in
   `solutions`** while **the spangram is not** (verified, both days). The engine checks
   answer cells before the word list, so the spangram's absence is harmless.
   **Not a rejection rule (D55):** on 2026-12-16 the theme word `PENNYSAVER` was missing
   from the source's `solutions`, and the strict check failed every attempt. A missing theme word
   is now appended to `valid_words` with a warning; rules 2–5 already prove the board.
7. `printDate` equals the requested date.

### 2.2 `solutions` is the app's whole dictionary

794–1,363 words per board. It includes every dictionary word traceable on the board
(obscure ones too — the same behaviour the generator's `words_alpha` list produces), so:

- the app needs **no dictionary** (already true of the stored payload), and
- classification matches the source's exactly, with **no blocklist filtering** on source days.

The blocklist stays relevant only to fallback-generated boards (§6).

---

## 3. Puzzle number

`number` = **1 + (puzzle_date − 2024-03-04).days**. Strands #1 is 2024-03-04.

Cross-checks: 2026-01-22 → 690 (the source's own article is "Strands Sidekick No. 690"),
2026-12-11 → 1013, 2026-12-12 → 1014. The `id` field is **not** used.

---

## 4. Hints

Strands has **two** hint layers. Only one is scraped.

### 4.1 Earned hints — no scraping, already implemented

Every **3 unique non-theme words** earn one hint; two levels per hint (circle the
letters, then show their order); shortest unfound theme word first, ties in the puzzle's
own `themeWords` order, spangram last; hints bank and are capped at what can still be
spent. This is the source's mechanic ("Every 3 non-theme words will unlock a hint!" — the
source's help page) and is **already in `StrandsGame.kt`** (card T3, 15 tests) and documented in
`research/strands-plan.md` §2.

**One ordering note:** the current generator sorts themes shortest-first with
*alphabetical* ties (handover doc, "How the daily letters are stored"). For source days the
tie-break must be **the source's `themeWords` order**, i.e. a stable sort of `themeWords` by
length. That is what the source's own hint targeting follows (plan §2.3).

**Fidelity check on classification:** the engine treats an answer word traced on
*different* cells as `NotAWord` (the generator guaranteed answers are traceable only on
their own cells). The source's `solutions` list contains every traceable word, so such a trace
may be in `solutions` on a source board. Sampled boards do not show this happening, but it
is **not guaranteed**. Open item O1 (§9).

### 4.2 Lightbulb screen — Sidekick artwork + derived rows

The source publishes a daily **"Strands Sidekick"** column: hints plus a comments thread.

```
/{puzzle_date − 1, slash form}/crosswords/strands-sidekick-{number}.html
```

- **Slash date form only** (`/2026/12/11/…` → 200). The hyphen form (`/2026-12-11/…`)
  **404s** and redirects to the archive host; same rule as D27.
- Article date = **puzzle date − 1**; article number = **puzzle number** (`#1014` ↔
  published 2026-12-11 11:00 UTC = **22:00 Melbourne**, i.e. ~5 h before the 03:00
  Melbourne scrape, so it is always available in the same daily run).
- **Artwork:** the page carries the usual image-CDN set `images/.../<slug>-{rendition}.jpg`
  on the configured source, including **`mediumSquareAt3X`** (1800×1800 square) as JSON-LD `contentUrl` plus an
  `og:image`. The existing `_artwork_from_ld_json` / `_og_image` / `download_image`
  helpers in `app/scraper.py` handle it unchanged — artwork is **best-effort**: if the
  article is missing or malformed the puzzle is still stored, with `image_url: null`.
- **Its own hints are NOT parsed.** The page has `__preloadedData` but **no
  `ExperimentalBlock_Reveal` blocks**; its hints are "first letter or direction of travel
  of up to three theme words", which is not a structured field. User decision: the four
  lightbulb rows are **derived** (below).
- **Privacy:** the page embeds reader comments with real names. The recorded test
  fixture must be **stripped of the comments and any staff credits**, and the puzzle JSON
  fixture gets placeholder credits (the Connections fixture already uses `"editor": "Sam"`).

Derived rows, **gentle → strong** (user decision):

| Row | Source | Example |
|---|---|---|
| Word count | `len(themeWords) + 1` | "6 theme words plus the crossing word" |
| Word lengths | theme word lengths, shortest first | "4, 5, 5, 6, 8, 10" |
| First letters | first letters, sorted A–Z | "A, D, E, L, P, T" |
| Crossing word | `spangram` | "HIGHANDDRY" |

There is no "The theme" row on source days because the JSON ships no plain-language theme
explanation (`explain` exists only on generated themes). Fallback-generated days keep
today's four rows, which include "The theme".

### 4.3 Spangram display

The source's own screen never renders a spaced form: the solved spangram is highlighted on the
board (yellow) under a **"SPANGRAM!"** banner, and no word text is shown. So
`crossing.display` = the concatenated `spangram` (`HIGHANDDRY`). The app's own look and
colours are unchanged (D42).

---

## 5. Mapping to our storage

The scraped board maps 1:1 onto the existing payload, so **the app contract does not
change** — engine T3 and the planned T2/T4/T5 screens are unaffected.

| Ours (`board_json`) | Source |
|---|---|
| `clue` | `clue` |
| `rows` | `startingBoard` |
| `crossing.word` | `spangram` |
| `crossing.display` | `spangram` (no spaces exist in the source) |
| `crossing.cells` | `spangramCoords` |
| `themes[]` | `themeWords` sorted by length, stable (source order breaks ties) |
| `themes[].cells` | `themeCoords[word]` |
| `valid_words` | `solutions` (unfiltered) |
| `author` | `null` (credits not stored, D43) |

`strands_puzzles` needs one small schema change (SQLite `ADD COLUMN`, the pattern already
in `app/db.py::_migrate`):

- **`source`** `VARCHAR(10) NOT NULL DEFAULT 'generated'`; scraped rows store `'scraped'`
  (the sentinel value was renamed with the source scrub — D63).
- `theme_slug`, `seed`, `generator_version` are NOT NULL and meaningless for scraped rows, so
  scraped rows store sentinels (`theme_slug = 'scraped'`, `seed = <date>`, `generator_version = 0`).
  A nullable rebuild is the alternative; sentinels avoid rebuilding a live table.

Retention: a served day is frozen (existing rule). An **unserved** generated fallback row
must be replaceable by a later successful scrape for the same date.

---

## 6. Daily flow and fallback

```
03:00 Melbourne (SCRAPE_HOUR)
  ├── connections scrape        (unchanged)
  ├── wordle scrape             (unchanged)
  └── strands:
        scrape the source's JSON → validate (§2.1) → Sidekick artwork (best effort) → upsert
        on final failure → generate that day from the theme bank (fallback) → alert (D8)
```

- `strands` joins `jobs.GAMES`, so retry/backoff, one `ScrapeRun` row and the failure
  alert come for free; the admin manual trigger covers it automatically.
- **The 7-day theme-bank top-up job is retired** (it pre-generated 7 days). The theme
  bank, generator, admin pages and their tests stay: they are the fallback, and they run
  on demand.
- The fallback daily board is generated and then served exactly like a normal board, so
  the day is never empty. The alert names the failed day and says a fallback was served.

---

## 7. Why not mimic the source's construction

The source's boards are built by credited human constructors with internal tooling; the
algorithm is not public. (The attribution fields are parsed and discarded, so no source-staff
names enter the repository.) We consume the finished JSON, which is exactly the
Connections/Wordle pattern and satisfies D1's personal/non-commercial acceptance.

---

## 8. Decisions (D43)

1. **Content:** scrape the source's daily Strands board; the generator is the fallback when a day's
   scrape fails. The 7-day pre-queue is retired.
2. **Hints:** Sidekick artwork (best effort) + four derived rows (word count, lengths,
   first letters, crossing word).
3. **Credits:** not stored, not shown; fixtures sanitised.
4. **Spangram display:** concatenated, as shipped.

---

## 9. Open items

- **O1 — answer traced on other cells.** If an answer word is also traceable on
  different cells on a source board, `solutions` will list it, and our engine currently
  answers `NotAWord` for that trace. Decide at app-card review whether to accept a
  same-spelling word as the answer (source-like) or keep the current strict cell match.
  Needs a scan of several real boards first; not blocking the server work.
- **O2 — schema style.** Sentinels on the three NOT NULL columns vs a nullable rebuild
  (§5). Decided in S1 after review.
- **O3 — name.** RESOLVED 2026-12-21 (D62): the game is named **Strands**; the previous
  working name is deliberately not written anywhere in the repo (privacy rules).

---

## 10. Cards

| Card | Scope |
|---|---|
| **S1** | Server: scrape module — now `app/strands/scraper.py` in the `app/strands/` package (merged there by D62): URLs, fetch+validate, parse, artwork, persist + sanitised fixtures + tests |
| **S2** | Server: `strands` in `jobs.GAMES`, generator fallback on failure, retire the top-up job, admin surface |
| **S3** | Server: registry `available: True` + version bump when the app screens ship; API/leaderboard checks |
| **T2, T4–T6** | App: data layer, board, end flow, release (unchanged from `strands-plan.md` §9) |
