# Sudoku — implementation plan (data layer + app)

Status: **planning + build in progress.** Last updated 2026-12-21.
Owner of this document: the orchestrating session. Front-end agent builds the UI; this plan
covers the scraper, storage, API contract, engine and leaderboard so the UI can be built
against a fixed contract.

## 0. Locked decisions (from the requirements interview, 2026-12-21)

| Topic | Decision |
|---|---|
| **Name / key** | Game is **Sudoku** (standard spelling S‑U‑D‑O‑K‑U). Registry key `sudoku`, table `sudoku_puzzles`, endpoints `/api/sudoku/{date}`. (User first wrote "Suduco", then "Suduko"; the standard spelling "Sudoku" was confirmed back to them and not objected to. Display name can be changed in one place if they ever want a brand name.) |
| **Scrape timing** | Scraped in the **existing daily job at the configured `SCRAPE_HOUR`** (default 03:00 Melbourne), alongside Connections/Wordle/Strands. See §2 — this means our "date D" Sudoku is the source's **date D−1** puzzle. **User explicitly accepts this**: "in our app it will still be a new puzzle … that doesn't matter that we're getting that data late." |
| **Stars — start** | Every game starts at **5 stars**. |
| **Stars — time bands** (D64, replaces the first 5/7/10/14-minute bands) | ≤10 min = **5★**, ≤13 min = **4★**, ≤15 min = **3★**, ≤17 min = **2★**, over 17 min = **1★**. |
| **Stars — hint cost** (D64, replaces the one-time menu star) | Opening the hints/reveals menu is **free**. **Each Hint and each Reveal Cell costs 1★**, with **at most 4 per game** (both kinds together; after that they are refused). Check Cell and Check Puzzle are **free**. |
| **Stars — floor** | A **solved** puzzle never scores below **1★**, regardless of time/hints/mistakes. (Matches D35's leaderboard rule: solved ⇒ 1–5★.) |
| **Reveal puzzle** | = **give up / "did not solve"**: 0★, recorded as **Gave up**, **nothing sent to the leaderboard**, wording copied from Wordle/Strands/Connections (D47/D48). |
| **Reset puzzle** | **NOT in the hints menu** — it is a board control (with erase/undo), and it is **free** (erasing your own progress is not assistance). |
| **Leaderboard** | **ONE Sudoku board** (game key `sudoku`). A player may appear **once per difficulty they completed** (easy / medium / hard) — so up to 3 entries per player-day, each tagged with its level. **Difficulty is a tiebreaker**: at equal stars, the harder level ranks above the easier, "regardless how long they took". |

### Star formula (solved)
```
stars = max(1, time_band(elapsed) − hints_used)
```
`time_band`: ≤600s→5, ≤780s→4, ≤900s→3, ≤1020s→2, else→1.
`hints_used` = Hints + Reveal Cells taken (derived from the revealed cells; D64).
Unsolved / gave up ⇒ 0★ (and not submitted).

> **Open assumption (flagged to user):** Sudoku has no "wrong guess" like Wordle/Connections.
> Wrong entered digits are **not** modelled as a separate per-digit star cost — they slow the
> solve time, which the time bands already capture. If the user wants wrong digits to cost
> stars directly, that is a small engine change. Tracked in §9.

## 1. The source's data — verified live 2026-12-21

One fetch of `GET /puzzles/sudoku` on the configured source (`PUZZLE_SOURCE_URL`) embeds **all three** puzzles in
`window.gameData = {...}` — a **JS object literal** (same D28 parse pattern as Connections'
`__preloadedData`: `json.JSONDecoder().raw_decode`, tolerate a trailing `;`, value-position
`undefined`/`NaN`/`Infinity` → `null`). No auth/cookies; a plain browser-UA request succeeds
(DataDome did not block). The `/easy` `/medium` `/hard` URL variants return the **same** full
object, so **one request covers all three difficulties**.

```jsonc
{
  "displayDate": "December 21, 2026",
  "easy": {
    "puzzle_id": 151879, "version": 0, "day_of_week": "Monday", "difficulty": "Easy",
    "print_date": "2026-12-21", "published": "2026-12-20 13:00:00",
    "puzzle_data": {
      "puzzle":   [ /* 81 ints, 0 = blank (the givens) */ ],
      "solution": [ /* 81 ints — verified a VALID sudoku; givens match it */ ],
      "hints":    [ /* ordered list of every blank cell index, each exactly once */ ]
    }
  },
  "medium": { "puzzle_id": 151880, /* … */ },
  "hard":   { "puzzle_id": 151881, /* … */ }
}
```

Verified facts:
- `puzzle` / `solution` are 81 ints; `solution` is a valid sudoku (rows/cols/boxes 1–9) and the
  givens equal the solution at those cells.
- `hints` is an **ordered permutation of the blank-cell indices** (easy 43, medium 57, hard 58
  blanks today) — the source's **cell-reveal order**. This drives the in-app "hint" (reveal next blank
  in the source's order) and is stored so the order is the source's exact one (parallel to D11).
- All three difficulties ship **together**, dated by the source's `print_date` (an Eastern-Time date).
- There is **no artwork** for Sudoku (no companion/sidekick/review article) — hints are
  grid-based, not image-based. No image download step.

## 2. Timing finding & the accepted offset

The source's Help Center (cross-verified by 6+ independent sources): Sudoku releases **the night before
in Eastern Time** — **10:00 PM ET** for Tue–Sat puzzles, **6:00 PM ET** for Sun–Mon puzzles.
Melbourne is ~15–16 h ahead, so a puzzle date D becomes available at **10:00 (Sun/Mon) or
14:00 (Tue–Sat) Melbourne time on date D** — i.e. **after** our 03:00 day-roll.

Consequence: at 03:00 Melbourne on date D, the page still shows **date D−1**. Our scraper
therefore stores the source's **D−1** puzzle as our **date D**. The user accepts this (§0). The
scraper **validates `print_date`** and retries on mismatch, so it never silently stores a
malformed/empty day; it just means the stored puzzle is the source's previous print date.

> The `published` field ("2026-12-20 13:00") does not match the Help-Center release time in any
> timezone — it appears to be a backend ingestion stamp, not public availability. Exact web
> availability should be confirmed empirically after the first deploy. The `print_date`
> validation + retry makes the scraper robust either way.

## 3. Game rules & scoring (engine contract)

- **Board:** 9×9, 81 cells. Givens are fixed; the player fills blanks 1–9.
- **Inputs:** tap a cell → number pad (1–9) → enter; erase/undo; **reset puzzle** (board
  control, free, clears entered digits only).
- **Hints/reveals menu** (opening costs 1★ once): **hint** (reveal next blank in the source's `hints`
  order), **check cell** (is the digit in the selected cell correct?), **check puzzle** (flag
  any wrong digits), **reveal cell** (reveal a chosen blank), **reveal puzzle** (give up).
  After the menu is opened once, hint/check/reveal-cell are free.
- **Win:** all blanks filled correctly → solved. Stars = §0 formula. Sent to the leaderboard
  for the chosen difficulty.
- **Give up (reveal puzzle):** 0★, "Gave up", not submitted.
- **Difficulty:** easy / medium / hard — the player picks which of the day's three puzzles to
  play. Each completed difficulty is a separate leaderboard entry.
- **Clock:** counts up only while the game is on screen and the app is in front (D35), stops at
  the final digit; persists with the game (`elapsedMs`).

## 4. Server design (Python/FastAPI/SQLite — no MySQL anywhere in this project)

### 4.1 Scraper — `server/app/sudoku.py` (new)
Mirrors `wordle.py` structure. Only the HTTP boundary is mocked in tests (D26).
- `sudoku_page_url()` → `GET /puzzles/sudoku` on the configured source (`PUZZLE_SOURCE_URL`).
- `fetch_sudoku_html(client)` → page HTML; non-2xx → `ScraperError`.
- `parse_game_data(html)` → extract `window.gameData = {...}` via the **D28 preloaded-data
  helper** (`scraper._extract_preloaded_data` or a sibling `raw_decode` walker); return
  `{easy, medium, hard}`.
- `parse_difficulty(obj)` → validate: 81-int `puzzle` + `solution`, `solution` is a valid
  sudoku, givens match solution, `hints` is a permutation of the blank indices. Any violation →
  `PermanentScrapeError` (D55 — invalid published data is final, no retry).
- `scrape_sudoku_date(session, client, puzzle_date, images_dir)` → fetch + parse all three,
  upsert three `SudokuPuzzle` rows (idempotent, like `wordle.py`). **No image download.**
  Note: the stored row's `print_date` is the source's (D−1 at scrape time); the app-facing
  `puzzle_date` is the Melbourne date D. Both are stored.

### 4.2 Storage — `sudoku_puzzles` table (models.py) + migration (db.py)
One row per **(Melbourne puzzle_date, difficulty)**:
```
id PK
puzzle_date   String(10)   -- Melbourne date D (our canonical day)
difficulty    String(10)   -- easy | medium | hard
source_print_date String(10) -- the source's print_date (D−1 at scrape time)
source_id     Integer      -- the source's puzzle_id
version       Integer      -- the source's correction version
givens_json   Text         -- puzzle[81]
solution_json Text         -- solution[81]
hints_json    Text         -- ordered blank-cell reveal order
created_at    datetime
UniqueConstraint(puzzle_date, difficulty)
```
`db.py::_migrate`: `create_all` makes the new table (no ALTER needed). New table only.

### 4.3 Registry + API — `api.py`
- Append to `GAMES_REGISTRY`: `{key:"sudoku", name:"Sudoku", description:"Fill the 9×9 grid …",
  available:False, endpoints:{puzzle:"/api/sudoku/{date}", hint:"/api/sudoku/{date}/hint"}}`.
  `available` stays **False** until the app screens ship (Strands pattern), then flip to True.
- `REGISTRY_VERSION` 4 → **5**.
- `KNOWN_GAMES` derives from the registry, so `sudoku` becomes a valid leaderboard key automatically.
- **API contract** (the front-end agent builds against this):
  - `GET /api/sudoku/{date}` → `{date, difficulty_options:[easy,medium,hard], puzzles:{easy:{givens[81], solution[81], hints[...], source_id, version}, medium:{…}, hard:{…}}, day_roll_hour}`.
    - **Design note:** the solution + hints order are served to the client so the game can run
      **offline** (D7) and power check/reveal/hint locally — this mirrors the source, whose own
      `gameData` ships the solution to the browser. The spoiler **gate is UI-level** (D47): the
      app must not display the solution/reveal until the player confirms give-up or the game ends.
      (Alternative — keep the solution server-side and add check/reveal endpoints — was rejected
      because it breaks offline play.)
  - `GET /api/sudoku/{date}/hint` → the reveal order + per-cell solutions for the hint screen
    (gated client-side), or fold into the puzzle payload if simpler for the front-end.
- 404 shape mirrors the other games (`{"detail": "no puzzle for …"}`).

### 4.4 Leaderboard — single board + difficulty (the invasive change)
Today `LeaderboardEntry` is unique on **(puzzle_date, game, player_id)** — one row per player
per day. Sudoku needs **one row per (player, difficulty)**. Change:
- Add nullable `difficulty String(10)` to `leaderboard_entries` (NULL for all non-Sudoku games).
- Unique constraint becomes **(puzzle_date, game, player_id, difficulty)**. SQLite cannot ALTER a
  constraint → **table-rebuild migration** (rename → drop explicit indexes → recreate from
  metadata → copy rows with `difficulty=NULL` → drop old), exactly the W1a pattern in `db.py`.
- `leaderboard.submit(...)` gains an optional `difficulty`; `board(...)` ranking for `sudoku`
  sorts `(not solved, −stars, −difficulty_rank, seconds, order)` where hard>medium>easy. For
  non-Sudoku games difficulty is NULL so the sort is unchanged.
- `result_problem` unchanged (solved ⇒ 1–5★, unsolved ⇒ 0★).
- **Risk:** this touches a shared table used by all live games → it is its own card (S2) with a
  dedicated review, and the migration must be tested against a copy of the deployed schema.

### 4.5 Jobs wiring — `jobs.py`
- Add `("sudoku", sudoku.scrape_sudoku_date)` to `GAMES`.
- No fallback generator (Sudoku has no theme-bank fallback like Strands); on final failure it is
  the single D8 alert naming the game. `wipe_before` already clears old leaderboard days across
  all games.

## 5. App design (Kotlin/Compose — package `io.github.jamesgallagher.wordgames`)

### 5.1 Engine — `domain/game/SudokuGame.kt` (new, pure Kotlin)
Mirrors `WordleGame`/`StrandsGame`: board state, digit entry, erase/undo/reset, the
hint/check/reveal actions, the **star formula (§0)**, give-up, elapsed clock, win/lose outcome.
`starsFor` is the single source of truth (D39 pattern). Deterministic; injectable clock (D41).

### 5.2 Room + persistence
- Room migration **4 → 5**: add `sudoku_puzzles` cache table (mirror the day's three puzzles) +
  in-progress game state per (date, difficulty) (D30 persistence pattern: selections, entered
  digits, mistakes, revealed cells, stars, elapsedMs, outcome).
- Repository + offline-first cache + background refresh (D7), mirroring the Wordle/Strands repos.
- Registry entry + routing (`/sudoku`), menu tile (D44 home screen; a Sudoku button — the
  designer picks its colour/placement).

### 5.3 UI — based on the source's Sudoku reference (designer analysed the three mockups 2026-12-21)

The three "mockups" are **Android Chrome screenshots of the source's Sudoku web game** — the same Easy
puzzle in three states (#1 a conflicting 3 with red error dots; #2 the `…` menu open; #3 a clean
board with an empty cell selected). No hand-drawn annotations. We match this reference and add our
own chrome (stars, clock, difficulty) that the source's web game does not show.

**Board (9×9):** thick near-black outer border; thick mid-grey `#989898` lines between the 3×3
boxes; thin light-grey lines between cells. Cell states: white `#F8F8F8` (empty), light grey
`#D8D8D8` (filled), pale cream `#F8E8C0` (empty peer of the selected cell), khaki `#D0C0A8`
(filled peer of the selected cell), orange `#FB9F00` (selected cell), darker orange `#E69000`
(same-number highlight), and a small red dot `#C33C00` (bottom-right) marks a conflicting /
duplicate digit. Givens and entered digits look identical (heavy black bold sans) — distinguished
only by background and error marks.

**Controls below the board (source reference):** a `Normal` / `Candidate` segmented toggle (Normal
active = black fill / white text); an `Undo` button; a **5×2 keypad** (row 1 `1 2 3 4 5`, row 2
`6 7 8 9 ✕`) in light-grey `#D8DDE2` rounded keys; a `☐ Auto Candidate Mode` checkbox (the
pencil-mark / notes mechanism). `✕` = erase.

**Hints/reveals menu (the source's `…` overflow):** the source lists six items — Hint, Check Cell, Check Puzzle,
Reveal Cell, Reveal Puzzle, **Reset Puzzle**.
- **Our deviation (locked user decision):** opening our hints/reveals menu costs 1★, so **Reset
  Puzzle is NOT in that menu** — it is a free board control (near Undo/erase). Our menu therefore
  has **five** items: Hint, Check Cell, Check Puzzle, Reveal Cell, Reveal Puzzle. *(Flagged to the
  user: the source reference shows Reset inside the menu; we move it out because of the star cost.
  One-line change if they would rather match the source exactly.)*
- **Reveal Puzzle** = give up (0★, "Gave up", nothing submitted — D47/D48 spoiler gate).

**Our app's additions (not in the source reference):** a top bar with **stars** (5, cracking per §0) +
**elapsed clock** + **difficulty** (easy/medium/hard — the player picks which of the day's three
puzzles to play); our app chrome (back/home, theme per D58). The designer places these consistently
with Connections/Wordle/Strands.

**Open design questions for the designer (A3):** where stars/clock sit in the top bar; how the
difficulty picker works (pre-game choice vs an in-game selector); how `Normal`/`Candidate` +
`Auto Candidate Mode` (pencil marks) map to our engine — **note: candidate notes are NOT yet in the
A2 engine spec; if the user wants them it is an additive engine + UI change**; and the
result/give-up + leaderboard-entry screens.

## 6. Build cards

| Card | Scope | Agent | Depends on |
|---|---|---|---|
| **S1** | Server Sudoku puzzle layer: `sudoku.py` scraper, `sudoku_puzzles` model, registry + `/api/sudoku/{date}`(+hint), `jobs.GAMES` wiring, tests | builder-heavy | — |
| **S2** | Leaderboard single-board + difficulty: schema migration (table rebuild), submit/board/ranking changes, tests vs deployed-schema copy | builder-heavy | S1 (key exists) |
| **A1** | App foundation: Room 4→5, DTOs, repository + cache/refresh, registry + routing | builder-heavy | S1 contract |
| **A2** | App engine `SudokuGame` (pure logic + star formula + tests) | builder-heavy | — |
| **A3** | App UI: board, number pad, hints/reveals menu, difficulty picker, result/give-up, leaderboard entry — **to the mockups** | designer | A1+A2, mockup analysis |
| **A4** | App leaderboard integration (submit per difficulty, single board view) | fixer | S2+A1 |

Every card ends with a **card-reviewer PASS** (D26/D27 gate); FAIL/UNVERIFIED reopens the card;
two failed review cycles ⇒ escalate to the user.

## 7. Tests & review gate (D26)
- Server: `pytest`. Mock **only** the HTTP boundary (`httpx.MockTransport`) + clock. Real SQLite
  (temp file) + recorded fixtures under `server/tests/fixtures/` (sanitised — no real person
  names, per the privacy rules; the puzzle data itself is public source content).
- App: `./gradlew test`. ViewModel tests use `MainDispatcherRule` only (D41); engine tests are
  pure Kotlin. Robolectric for DB-backed tests.
- The leaderboard migration (S2) must be tested by running it against a **copy of the deployed
  schema** (old unique constraint) and asserting old rows survive with `difficulty=NULL`.

## 8. Privacy (public repo)
No real names, domains, IPs, local user paths, or secrets in code/tests/fixtures/docs. The source's
puzzle data (givens/solution/hints) is public content and fine to store. Admin email etc. stay in
git-ignored `.env` / Unraid env vars. Do not bypass the pre-push privacy hook.

## 9. Open items / assumptions to confirm
1. **Wrong-digit star cost:** assumed NOT a separate cost (time bands capture it). **Proceeding
   with this default** (A2 is built this way); flag if you want wrong digits to cost stars directly.
2. **Menu star trigger:** modelled as "opening the menu costs 1★ once" (the §0 locked simple
   model). **Proceeding with charge-on-open** (a mis-tap also costs); say the word if you'd rather
   charge only on first actual use.
3. **Hint endpoint shape:** SETTLED by the build — the server serves hints inside the puzzle
   payload (givens/solution/hints) AND a separate `/api/sudoku/{date}/hint`; A1 consumes the
   payload. No further action.
4. **Display name:** "Sudoku" confirmed; one-line change if a brand name is ever wanted.
5. **Candidate notes (pencil marks):** RESOLVED 2026-12-21 — user chose **"keep v1 lean"**: NO
   pencil-mark notes, NO `Normal`/`Candidate` toggle, NO `Auto Candidate Mode` in v1. The engine
   (A2) does not model them and A3 (UI) must not render them. A follow-up engine + UI card can add
   them later if wanted.

## 10. Review findings (deferred to a batched polish pass)

- **A2 (engine): card-reviewer PASS** (22 tests + full suite 711 green). Non-blocking findings:
  1. **(fix at polish)** `SudokuGameTest` reset test asserts `elapsedMs == 0` without ever starting
     the clock, so the "reset keeps the clock" clause is not truly exercised. Fix: start the clock
     and advance `FakeClock` before `resetPuzzle`, then assert elapsed survives.
  2. (cosmetic) Revealing a cell that had a wrong digit leaves a stale undo step; `undo()` then
     returns true with no visible board change (cell stays locked; outcome/stars unaffected).
  3. (cosmetic) `state.stars` reads `clockElapsedMs` rather than `elapsedMs` — correct for any
     engine-produced state (the clock is paused on win); only a hand-crafted snapshot could differ.

## 11. Build status (living snapshot)

- **A2 engine** — PASS (reviewed). Non-blocking findings in §10.
- **S1 server** (scraper/storage/registry/API/jobs) — **PASS** (re-review verified the fix: both
  instances → retryable `ScraperError`, no regression on genuinely-invalid content, reviewer re-ran
  the suite green — 36 for `test_sudoku.py`, 671/24 full). See §12.
- **A1 app data layer** (Room 4→5/DTOs/repository/state persistence) — **PASS** (reviewer re-ran
  the suite with `--rerun`: 737 tests, 0 failures, 1 pre-existing skip; `assembleDebug` green).
  Builder also ran the standing emulator check (startup migration verified on-device,
  `user_version = 5`). All four flagged deviations adjudicated acceptable (§13).
- **S2 leaderboard** (single board + difficulty) — **PASS** (reviewer re-ran: 69 for the three
  leaderboard files, 694/24 full; migration on a deployed-schema copy, the NULL-uniqueness
  app-guard, and the ranking tiebreaker all verified load-bearing). Partial unique index tracked as
  a follow-up.
- **A3 UI** (game screen + ViewModel + routing + menu tile) — built (780 tests, 0 failures;
  designer verified on the emulator: board/peers/conflict dots, 5-item menu + 1★ crack, give-up,
  difficulty switching, process-death restore, rotation/large-font/offline; cleartext test overlay
  removed). **PASS** (reviewer re-ran 780/0/1; all 7 criteria + 4 deviations acceptable). Flags: live-stars via `starsFor(solved=true,…)` in play (D39 —
  UI calls it, doesn't reimplement); last difficulty not persisted across process death; no
  submission/auto-open (A4 seam).
- **cli/admin integration** (Sudoku into `GAME_ROW_CHECKS` + stale game-list comments) — **PASS**
  (reviewer re-ran: 8 for `test_cli.py`, 695/24 full; mutation-proved the new failure test; row-check
  mirrors the siblings).
- **partial unique index** (leaderboard NULL backstop) — **PASS** (reviewer re-ran: 72 for the three
  files, 698/24 full; verified the partial index, idempotent migration, and the legacy-dedup safety
  net; S2 tests strengthened, none weakened).
- **server cleanup** (stale `leaderboard.py` comment + the two S2 test-polish items) — **PASS**
  (re-review verified all three comment fixes; `submit()` code byte-identical; 698/24). Cosmetic
  follow-up for the final cleanup pass: the same loose "per player-day" wording is pre-existing in
  `test_leaderboard.py:550,553` and `models.py:159-160` (non-blocking).
- **A4 leaderboard integration** — **PASS** (reviewer re-ran 806/0/1 on a fresh daemon; all 8
  criteria + 2 deviations acceptable: per-difficulty auto-open sets, board-retry scan; submit shape,
  once-only guard, engine-final stars, 3 s auto-open, difficulty chips, byte-identical non-Sudoku
  requests all verified load-bearing). Non-blocking notes → polish pass: give-up test lacks the
  `showLeaderboardSoon == false` assertion the siblings have; no Hint/RevealCell win-path test;
  old-date cached-board retry relies on the server 409; no Strands serialization case; the 3 s
  constant is not pinned for Sudoku; `submitSudokuResultLocked` doesn't re-check `matchesPuzzle`
  (same as the sibling pattern). Designer visual check viewed all four A4 screenshots: win result,
  leaderboard with Easy/Medium/Hard chips + "(you)" row, give-up screen all render correctly.
  Polish notes: chip touches the time text (reads "Medium5:05"), give-up empty stars very faint,
  "View Family Leaderboard" below the fold on the give-up screen.
- **RefreshTask wiring** (D7 gap, A1 §13(b)) — **PASS** (reviewer re-ran on a fresh daemon:
  810/0/1, `RefreshTaskTest` 27/0 with the 4 new names confirmed; all 5 criteria + 3 deviations
  acceptable; no-emulator-pass accepted — pure suspend logic behind an unchanged `RefreshWorker`,
  device confirmation of the periodic worker stays on the pre-release emulator checklist).
- **In flight (polish batch):**
  - server card — stale "per player-day" wording (`test_leaderboard.py:550,553`,
    `models.py:159-160`) + registry flip `sudoku available: True` (REGISTRY_VERSION stays 5,
    builder verified the app never acts on `registry_version`) — **PASS** (reviewer re-ran
    698/24; full-dict assertions kept; rename accepted; the three remaining loose shorthands
    verified NULL-difficulty-scoped; keeping 5 adjudicated correct + documented). **Server side
    complete.** Follow-ups: stale Android comments `domain/GameKeys.kt:28-33` +
    `ui/AppScreen.kt:44,93` still say "Coming soon" → fold into the app-polish card;
    pre-existing `server/README.md:3-4` staleness → release prep.
  - UI card — A4 visual nits: leaderboard chip-to-time spacing ("Medium5:05"), faint give-up
    empty stars, "View Family Leaderboard" below the fold on the give-up screen — **PASS**
    (reviewer re-ran 812/0/1; chip gap conditional — non-Sudoku boards identical; star outlines
    WCAG-guarded both themes, no gold-star regression; `EndedContent` verified private to
    `SudokuScreen.kt`, tightening Sudoku-scoped; no scaffolding leaked). Non-blocking → folded
    into the app-polish card: `StarsTest` ignores alpha (translucent-grey regression would slip
    past the contrast guard).
  - queued: app engine/test polish (A2 §10 reset-clock test + stale undo step, A1 §13 clock-fold
    clamp, A4 test additions: give-up `showLeaderboardSoon` assertion, Hint/RevealCell win-path
    test, Strands serialization case) **+ the stale Sudoku "Coming soon" comments
    (`GameKeys.kt:28-33`, `AppScreen.kt:44,93`)** **+ the StarsTest alpha guard** — built
    (fixer; **816/0/1**, +4 tests; undo-purge class fix in engine `reveal()` + codec
    `toEngineState`; no user-visible surface so no emulator pass, stated per the standing rule).
    Builder flagged the same stale-comment class for **Strands** (`GameKeys.kt:20-26`,
    `AppScreen.kt:32-38`, `boardFor`, `AppScreenBackTest.kt:65,127`) → sweep completed by the
    same fixer (rule 6): Strands + adjacent stale routing comments (`MainActivity`,
    `GameStubScreen`, `AppScreen` KDoc) fixed comment-only, 816/0/1 unchanged, test names
    kept; generic "Coming soon" UI text + synthetic-fixture descriptions deliberately left
    (justified). **Review dispatched** over the whole batch.
- **App engine/test polish batch** (A2 §10 reset-clock test, undo-step class fix in engine
  `reveal()` + codec `toEngineState`, A1 §13 clock-fold clamp, A4 test additions, StarsTest
  alpha guard, stale-comment sweep incl. Strands + routing comments) — **PASS** (reviewer re-ran
  816/0/1 on a forced rerun; undo purge verified correct — a revealed cell can never un-reveal;
  Hint-win star arithmetic 5−1=4★ verified against D39; alpha guard fails a `0x33909090`
  regression; comment sweep verified by independent full-tree scan). Non-blocking notes tracked:
  codec `undo()` seam-only note; reset test could re-advance the clock after reset;
  `AppScreenBackTest` KDoc historical note omits Sudoku; `GameKeys.kt` no trailing newline.
- **Release prep:** version bumped **0.4.9→0.5.0, versionCode 13→14**
  (`android/app/build.gradle.kts:105-106`); `server/README.md:3-4` staleness fixed; `AGENTS.md`
  updated (D60 + verified Sudoku fact + stage checklist + file map). Final emulator smoke pass on
  the 0.5.0 APK — **PASS** (designer: `versionCode=14`/`versionName=0.5.0` on device; Sudoku tile
  playable — registry flip end-to-end; version footer "Version 0.5.0 (build 14)"; Christmas menu
  expected (D56); full flow — star crack 5→4, the source's hint order, free hint, give-up → Whomp (stars
  visible, button above fold) → leaderboard (37 px chip gap, "(you)" row, **0 POSTs on give-up**);
  Connections shared-StarRow spot-check; D30 survives process death; logcat 0 FATAL/0 Room; tree
  clean of scaffolding). Release-prep review gate — **PASS** (reviewer re-ran both suites:
  server 698/24, android 816/0/1; D60 cross-checked against code + plan; privacy scan 0 findings;
  tree commit-ready). **Committed on `feature/sudoku`** (4 commits: docs, server, android,
  Release 0.5.0) and **pushed** (pre-push privacy hook: 0 findings). Merge to main, deploy, and
  APK publish remain the user's steps per the D37 precedent.

## 13. A1 review — PASS (2026-12-21)

Card-reviewer re-ran `gradlew :app:testDebugUnitTest --rerun` itself: **62 classes, 737 tests, 0
failures, 0 errors, 1 skipped** (the skip is the pre-existing `ApkInstallIntentTest` FileProvider
case); `assembleDebug` green. Per-class: `SudokuRepositoryTest` 10, `SudokuGameStateCodecTest` 13,
`DatabaseMigrationTest` 4 (incl. v4→v5 rows-survive), `SerializationTest` 20, `SudokuGameTest` 22,
`TestDeterminismGuardTest` 3. Migration test confirmed load-bearing (seeds the exact deployed v4
schema + identity hash, Room performs the real upgrade). Privacy scan: 0 findings. Scope: no
UI/ViewModel/routing/leaderboard/RefreshTask; the ~18 mechanical test diffs are only the two added
DAO constructor args.

Deviations — all **acceptable**:
- **(a)** table `sudoku_game_state` (singular) vs siblings' plural `*_game_states` — minor naming,
  matches the card; camelCase columns match Room/sibling entities.
- **(b)** `RefreshTask` (WorkManager periodic background refresh) NOT wired — acceptable for A1
  (scope forbids it; wiring would alter shared `RefreshOutcome` semantics). **D7 periodic refresh
  for Sudoku is still a gap → follow-up card.** Online loads already cache/refresh.
- **(c)** restore identity = structure fingerprint (givens+solution+hints), no sourceId/version in the
  saved state — semantically complete (content correction fails it; identical-content version bump
  correctly does not).
- **(d)** `fetchedAt` cache column — was in the card's column list; mirrors sibling cache tables.

Non-blocking observations (tracked, not blocking): `toSaved` clock fold can bake a negative stretch
if the wall clock moves backwards (`toEngineState` clamps to 0); `toEngineState` doesn't drop undo
steps targeting a now-revealed cell (corrupt-row only, cosmetic — same class as the A2 §10 note);
no `markSudokuSubmitted` seam yet (A4's job).

## 12. S1 review — FAIL, fix in flight (2026-12-21)

Card-reviewer re-ran the suite itself (`36 passed` for `test_sudoku.py`; full `671 passed,
24 skipped`). Verdict **FAIL** on one blocking finding, plus non-blocking observations.

- **B1 (blocking) — missing/non-string `print_date` misclassified.** `parse_difficulty` raises
  `PermanentScrapeError` when `print_date` is absent/not-a-string, but per criterion 2 and the
  `PermanentScrapeError` contract (`scraper.py:65-70` — never for "not published yet" or a date
  mismatch) it must be a **retryable `ScraperError`**. Consequence: an unpublished-day page would
  stop the daily job after attempt 1 and send a false "not retried" alert.
- **Same class (fix together, AGENTS.md rule 6):** a **missing difficulty object**
  (`parse_sudoku`) also raises `PermanentScrapeError`; a partially-published page can clear on a
  later attempt, so it too must be retryable.
- **Fix scope:** both instances → retryable `ScraperError`; genuinely-invalid published content
  (bad grids, givens≠solution, bad hints, malformed object types) stays `PermanentScrapeError`.
  Move the two affected parametrized cases out of `test_invalid_published_data_is_permanent` and
  add retryable tests mirroring `test_print_date_older_than_window_is_retryable`.
- **Non-blocking, NOT fixed here (tracked):** mixed `print_date` across difficulties not rejected
  (low risk); daytime re-scrape of an already-scraped day swaps that day's puzzle (inherent to the
  {D−1, D} window — remember when A1's persisted state lands); `cli.py` `GAME_ROW_CHECKS` lacks
  `sudoku` and `admin.py` comments still list three games (deferred integration pass).