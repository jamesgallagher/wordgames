# Strands: research notes and port plan

A word-search game where every letter belongs to a hidden themed word. It plays like the source's daily Strands game, with our own puzzles, name and look.
Created 2026-12-11 · Status: **draft, waiting on the decisions in §11** · Context: `AGENTS.md`, `PLAN.md`

> **2026-12-12 — content source changed (D43).** Strands now serves the source's daily board,
> scraped the same way as Wordle and Connections. §3's "our own puzzles" row, §5
> (the generator) and §5.6/§9's queue work are re-read as: the generator and theme bank
> remain as the **fallback** when a day's scrape fails, and the 7-day top-up is retired.
> Full findings and the new cards (S1–S3): `research/strands-research.md`.

The game is named **Strands** and the game key is `strands` (D62); that name is used below.

---

## 0. Summary

- **Rules port unchanged**: a 6 × 8 letter board, a clue, 5–8 hidden theme words plus one **crossing word** that spans the board and names the theme. Together they use every letter exactly once. Nobody can lose the game.
- **The earned-hint system ports in full (§2)**: every 3 *non-theme* dictionary words you trace earns a hint. The first hint circles a word's letters and a second hint shows their order. Hints go to the shortest unfound word first.
- **Content is our own (§3, §5)**: a server-side **generator** lays out a fresh board each day from a **theme bank**. The bank holds an original seed set plus themes the family writes on the admin page. The source's daily boards are not scraped or reused.
- **It slots into what already exists**: the puzzle day at `SCRAPE_HOUR`, the offline cache, in-progress persistence (D30), stars (D34), the play clock and the Family Leaderboard (D35).
- **Stars use the app's own 5-star system (D34), not anything from the source (§8)**: earned hints are free, the first lightbulb open during play cracks one star, and giving up breaks them all. The clock ranks players who have the same stars.
- **Cards (§9)**: four server cards (T1a–T1d), then four app cards (T2–T5), then the release card (T6). They follow the Wordle W-card pattern.

---

## 1. How the original plays (observed live 2026-12-11)

Sources: the game's How to Play panel, test words played on the live board, the puzzle JSON's structure, and a reading of the game's client code. No puzzle content is copied here.

### 1.1 Board and goal

- **8 rows × 6 columns = 48 letters.** Each letter belongs to exactly one answer. Answers never overlap and they cover the whole board.
- A **clue** sits above the board. It is short, often a pun, and it does not name the theme outright.
- The answers are several **theme words** (one board had 6) plus one **spanning word**. The counter reads "N of M theme words found", and M **includes** the spanning word.
- The spanning word describes the theme. It **touches two opposite sides** of the board: left and right (columns 0 and 5), or top and bottom (rows 0 and 7). It may be a phrase with the spaces removed. Its *ends* do not have to sit on the edges: on the board studied, the first letter was in an inner column, and other letters touched both side columns.
- Every answer is at least **4 letters** long.

### 1.2 Forming words

- Letters connect in **all 8 directions**, including diagonals. A word cannot use the same cell twice.
- **Drag** across letters and release to submit. You can also **tap** letters one by one and **tap the last letter again** to submit.
- In tap mode:
  - Tapping a letter that is **already in the path** cuts the path back to that letter.
  - Tapping the only selected letter again clears the selection.
  - Tapping a letter that is **not adjacent** clears the selection. *(The source clears here; Strands deliberately **starts a new path** from that letter instead — friendlier — per the engine spec §7.1. The engine implements §7.1, so T5 builds on the new-path behaviour.)*
- Once a path has 4 or more letters, the last cell shows a "submit" ring.
- A path longer than **24 letters** is rejected as too long.

### 1.3 What a submission can produce

| Outcome | When | What the player sees | Effect |
|---|---|---|---|
| Too short | fewer than 4 letters | toast | none |
| Too long | more than 24 letters | toast, path cleared | none |
| Not in word list | not in the puzzle's word list | toast | none |
| Already found | this word was already submitted (theme or non-theme) | toast | none, so **repeats don't feed the hint meter** |
| Non-theme word | a valid word that is not an answer | word flashes in a muted colour | **+1 to the hint meter** |
| Theme word | an answer, traced on its own cells | cells fill with the theme colour, joined by a line | locked in, counter +1 |
| Spanning word | the spanning answer | celebratory banner, cells fill with the second colour | locked in, counter +1 |
| Word limit reached | a cap on stored words is hit | toast | none |

- **Letters of found answers can be reused** for non-theme words, and those words still count toward hints. This was verified live: a 4-letter word that used two letters of an answer already found was accepted as a non-theme word, and the meter went from 1/3 to 2/3.
- Duplicate letters can swap. An answer traced over its own cells in a different order (two identical letters exchanged) counts as found.
- The puzzle carries a **list of every valid word that can be traced on that board**: 674 words on the day studied, 4–10 letters, upper-case, including the theme words. "Not in word list" is checked against that list, not a full dictionary.

### 1.4 Finishing, stats and sharing

- The game ends when every answer is found. There are no lives, no timer and no fail state.
- The stats tracked are solve %, games completed, current and longest streak, "found the spanning word first" and "no hints used".
- The share grid has one emoji per event, in order: theme word 🔵, spanning word 🟡, hint used 💡, four per row. Non-theme words don't appear.

---

## 2. The earned-hint system

This section covers the in-board hint system, not a separate hint page. The original has no hint page at all. Our port adds the app's usual lightbulb hint screen on top (§8.3); it is separate from the earned hints described here.

### 2.1 Earning

- Only **non-theme words** earn hints: valid words from the board's word list that are not answers, each counted **once**.
- Every **3** of them earn **one hint**. The Hint button works as a **meter**: it fills in thirds (0/3 → 1/3 → 2/3), then lights up when a hint is ready. Its accessibility label reads "Hint, 1 out of 3 non-theme words found".
- Theme words, repeats, too-short words and non-words earn nothing.

### 2.2 Spending

There is one **active hint** at a time, and it has two levels:

1. **First tap** (no active hint): the letters of one unfound answer get **dashed circles**, with no order shown. This costs 1 hint.
2. **Second tap** (the active hint is still at level 1): the **same word's letter order** is shown, and the word is effectively given away. This costs 1 more hint.
3. **Third tap** (level 2 is already showing): **no hint is spent**. A message says to find the hinted word first.

Finding the hinted word clears the active hint. The next tap then starts a new level-1 hint on another word.

### 2.3 Which word gets hinted

The game takes the **shortest unfound theme word**. When two words tie on length, it uses the order the puzzle lists them in. The **spanning word is hinted only after every theme word is found**. This matters for design: hints never spoil the theme early.

### 2.4 Banking and the cap (from the client's hint arithmetic)

```
nonTheme   = unique non-theme words found
meter      = nonTheme mod 3                         // button fill
earned     = floor(nonTheme / 3) - hintsUsed        // hints in the bank
remaining  = answers not yet found (crossing word included)
cap        = 2 × remaining
             - 1 if a hint is active
             - 1 if that hint is already at level 2
available  = min(earned, cap)                       // button enabled when > 0
```

- Hints **bank up**. Finding 9 non-theme words before tapping gives 3 hints.
- They are capped at what can still be spent: two levels per unfound word, minus what the active hint has already used.
- Each level (circles, then order) adds one 💡 to the share history.

### 2.5 Worked example

1. You find 3 non-theme words. The meter fills and 1 hint is available.
2. You tap Hint. The shortest theme word, a 5-letter one, gets circles. The meter shows 0/3.
3. You find 3 more non-theme words and get another hint. You tap Hint again and the same word's order appears.
4. You find 3 more and a hint is available, but tapping does nothing yet. You find the hinted word and the hint clears.
5. You tap Hint and the next-shortest theme word gets circles.

---

## 3. What we keep and what we change

| Area | Decision |
|---|---|
| Mechanics | **Keep all of §1–§2**: board size, adjacency, tap/drag, outcomes, earned hints (3 per hint), two-level hints, shortest-word-first, crossing word last, no fail state. *(One deliberate exception: tapping a non-adjacent letter starts a new path rather than clearing the selection, per the engine spec §7.1.)* |
| Puzzles | **Our own.** A generator lays out each day's board from a theme bank (§5). The source's daily boards are not scraped, copied or reused. |
| Family themes | Family members write themes on the admin page ("Things in Alex's backpack"). Those themes live **only in the server DB, never in the repo** (privacy rules). |
| Name and terms | **Strands** (D62). The spanning word is called the **crossing word**. |
| Look | The app's own palette (navy `#1E2A4A`, cream `#F4E4C1`, tan `#C9B07E`) and fonts. Theme and crossing colours are set by the designer card, **not** the source's blue and yellow. |
| Stars (D34, the app's own system) | Start with 5. **Earned hints are free.** The **first lightbulb open during play cracks one star**. **Giving up breaks all stars.** Full rule in §8. |
| Lightbulb hint screen | Added by us, the same as the other games: four tap-to-reveal rows (§8.3). |
| Clock, leaderboard (D35) | Same as the other games: the clock runs while the board is on screen and stops at the last word. Ranking is by stars, then time. The leaderboard key is `strands` (§8.4–8.5). |
| Persistence (D30) | Found answers, non-theme words, hint state, hints used, stars and `elapsedMs` are saved per puzzle date. |
| Share grid | Optional. The family leaderboard already does that job. Skip it for v1. |

---

## 4. Puzzle data (server → app)

`GET /api/strands/today` and `GET /api/strands/{date}` (Melbourne puzzle day, D35):

```json
{
  "date": "2026-12-20",
  "number": 9,
  "clue": "Bring a brolly",
  "rows": ["……", "……", "……", "……", "……", "……", "……", "……"],
  "crossing": { "word": "RAINYDAY", "display": "RAINY DAY", "cells": [[3,0],[3,1],[2,2]] },
  "themes": [
    { "word": "PUDDLE", "cells": [[0,0],[0,1],[1,1]] }
  ],
  "valid_words": ["BOOT", "DOOR", "PUDDLE"],
  "author": "Sam"
}
```

- `rows`: 8 strings of 6 upper-case letters. `cells` are `[row, col]`, with row 0 at the top. Cell lists are shortened above.
- `themes` are listed shortest first, which is the hint order (§2.3).
- `valid_words` contains every dictionary word of 4–24 letters that can be traced on the board, including the answers. The app needs **no dictionary of its own**, and play works fully offline from the cached puzzle.
- `author` is optional ("Puzzle by Sam"). Real names stay in the DB only.
- Answers ship to the client, the same as the Wordle and Connections endpoints. That is acceptable for a family app.

`GET /api/strands/{date}/hint` feeds the lightbulb screen (§8.3). It has the same shape as the Wordle hint payload, so the existing hint screen can render it:

```json
{
  "date": "2026-12-20",
  "hints": [
    { "label": "The theme", "answer": "Things for wet weather" },
    { "label": "Crossing word", "answer": "RAINY DAY" },
    { "label": "Word lengths", "answer": "6, 6, 6, 7, 7, 8" },
    { "label": "First letters", "answer": "C, D, P, S, T, U" }
  ],
  "image_url": null
}
```

---

## 5. Puzzle generator (server, Python)

### 5.1 Theme bank entry

```json
{
  "id": "rainy-day",
  "clue": "Bring a brolly",
  "explain": "Things for wet weather",
  "crossing": ["RAINYDAY", "WETWEATHER"],
  "words": ["PUDDLE", "BOOTS", "DRIZZLE", "UMBRELLA", "THUNDER", "RAINCOAT", "SPLASH", "GUTTER", "DROPLET", "CLOUDS"],
  "author": null,
  "status": "ready"
}
```

- `explain` is the plain-language theme for the first lightbulb row (§8.3). The clue stays playful and `explain` says it straight.
- Give a theme **10–14 candidate words**, more than a board needs, so the solver has room. Candidates are 4–10 letters, letters only.
- List 1–3 crossing candidates. A left–right crossing needs at least 6 letters and a top–bottom one at least 8.
- The seed bank is an original set of about 60 themes in `server/app/strands/data/themes.json`. It is written for this project and contains no source puzzles. Family themes are stored in the DB.

### 5.2 Pick the words

Choose one crossing word plus a set of theme words whose lengths **sum to exactly 48**, with 5–8 theme words in total. This is a small subset-sum search over 10–14 candidates. Randomise it, using a seed derived from the date, so it is reproducible.

### 5.3 Lay out the board

1. **Place the crossing word first**: a random self-avoiding walk of its length that touches both opposite sides.
2. **Place theme words** one at a time:
   - Start at the **empty cell with the fewest empty neighbours**, such as corners and pockets.
   - Grow a self-avoiding walk that prefers low-degree cells (the Warnsdorff rule).
   - Pick a random direction, so words don't always start in a corner.
3. **Prune** after each word. Every empty connected region must be at least 4 cells, and its size must be a sum of the remaining word lengths. Otherwise backtrack.
4. **Restart** with a new seed after N failures. The time budget is about 2 s.
5. **Fallback**: take a random Hamiltonian path over all 48 cells, using backbite moves, and cut it into segments of the chosen lengths in random order. Keep the result if the crossing segment touches opposite sides.

### 5.4 Validate (reject the board and retry if any check fails)

1. All 48 cells are used exactly once, every path step is 8-adjacent, and no path reuses a cell.
2. The crossing path touches columns 0 and 5, or rows 0 and 7.
3. **Uniqueness**: each answer can be traced **only on its own cell set**. A different order through the same cells is fine. This rules out "right word, wrong letters", so the app never has to handle it.
4. There are at least 30 non-theme valid words on the board, so hints can actually be earned.
5. Blocklisted words are never accepted or counted. They are **not** a reason to reject a board: with 8-way adjacency, some short rude word can be traced on almost every 48-letter board (measured in T1b).

If an answer can also be traced through a neighbouring identical letter, the generator first retries the same layout with words reversed and same-length words swapped, then draws a new layout. If one seed fails it tries the next (`date`, `date-1`, …). In T1b trials, 14 of 15 seeds worked first time, each in under 0.5 s.

### 5.5 Valid-word list and dictionary

- Run a prefix-pruned DFS from every cell, lengths 4–15, and keep the dictionary words found. This takes well under a second in Python. Then add the answers.
- **Dictionary**: dwyl `words_alpha` (Unlicense, public domain). It is the source already vetted for Wordle W3. Filter it to 4–24 letters, alphabetic only, minus a **family-safe blocklist**.
- `words_alpha` is generous and includes obscure words, which makes hints easier to earn. A curated list can replace it later without any app change.

### 5.6 Schedule and queue

- The existing APScheduler job at `SCRAPE_HOUR` gains a **top-up** step: make sure puzzles exist for today through today + 6.
- Once a day's puzzle has been served it is **frozen**. Only future days can be regenerated or have their theme swapped, from the admin page.
- Theme choice: the oldest-unused "ready" theme, with no reuse within 180 days.
- When fewer than 7 ready themes remain, a **Brevo alert** goes out (D8/D15 mailer). If the bank is empty, the oldest theme is reused with a new layout and the alert still fires.

---

## 6. Server work

- **Tables**:
  - `strands_themes`: id, clue, crossing json, words json, author, status (draft / ready / retired), last_used, created_at.
  - `strands_puzzles`: date (PK), number, theme_id, rows json, crossing json, themes json, valid_words json, seed, generator_version, served_at.
- **Public API**: `/api/strands/today` and `/api/strands/{date}`, with the same rate limits as the other games. Add a `strands` entry to `GAMES_REGISTRY` (bump `REGISTRY_VERSION` to 3). The leaderboard accepts `game: "strands"`.
- **Admin page** (OTP-gated, D14):
  - Theme bank: list, add, edit, retire.
  - **Preview**: generate a board for a theme and show the grid, paths, the valid-word count and any warnings.
  - Queue for the next 7 days, with "regenerate" and "swap theme" for days not yet served.
- **Tests (D26)** use real SQLite and real parsers, with only the clock mocked. For the generator:
  - Property tests run every seed theme with 20 seeds each, and every board must pass §5.4.
  - Hand-built fixture boards test the DFS word finder and the uniqueness check.

---

## 7. App work (Kotlin + Compose)

### 7.1 Engine: `StrandsGame` (pure Kotlin, no Android)

- **State**: puzzle, current path, found answers (in order), non-theme words (a set), active hint (word index plus level 1 or 2), earned hints used, `bulbUsed` (lightbulb opened during play), `gaveUp`, and the event log for a future share grid. Stars are **derived** from these, never stored (§8.2), as in Connections and Wordle.
- **Input API**:
  - `tap(cell)`: extend if adjacent; cut back if the cell is already in the path; submit if it is the last cell; otherwise start a new path from that cell. The source clears the path here; starting a new one is friendlier.
  - `dragTo(cell)`: dragging back onto the previous cell steps back one cell.
  - `release()` submits.
- **Classification order**:
  1. Fewer than 4 letters → TooShort.
  2. More than 24 letters → TooLong.
  3. Path cell set matches an unfound answer → Theme or Crossing.
  4. Word already submitted → AlreadyFound.
  5. Word in `valid_words` → NonTheme.
  6. Otherwise → NotAWord.
- **Letter availability**: found-answer cells stay selectable, because non-theme words may reuse them (§1.3), but they can never be part of a second answer.
- **Hints**: the formula in §2.4, word choice per §2.3, and level handling per §2.2. Finding the hinted word clears the hint.
- **Done** when every answer is found, or when the player gives up. The board then freezes and the clock stops.
- **Tests** cover every outcome, the meter and banking arithmetic, the cap, hint order with ties, the crossing word last, a third tap spending nothing, reuse of found letters, and the star table in §8.2 (earned hints never change stars).

### 7.2 Board UI (designer card)

- A Canvas grid with the selection drawn as a thick connector line. A drag only registers a cell when the finger is within about 35% of a cell's width from its centre, so diagonal drags don't clip neighbours.
- Found words fill with the theme or crossing colour and keep their connector line.
- Hint level 1 is a dashed ring on each letter. Level 2 adds a faint ordered connector line.
- Top bar: the lightbulb (§8.3), the star row and the play clock, placed as in the other games.
- Above the board: the clue card, the current word with a feedback toast, "N of M found", and the **Free hint** button with its three-segment fill and a badge when more than one hint is banked. Calling it "Free hint" keeps it distinct from the lightbulb, which costs a star.
- TalkBack: each cell reads "P, row 1 column 1". Tap mode works without dragging.

### 7.3 Plumbing (mirrors W2)

- DTOs and models, Room **migration 3 → 4** with the new game tables (now `strands_*` after the rename — D62), offline-first repository, refresh task and registry routing.
- State codec and persistence (D30).
- Stars, lightbulb hint screen, give-up, clock and leaderboard submit (all in §8), celebration on finish, and reopening a finished game.

---

## 8. Stars, clock, lightbulb hint and Family Leaderboard

The 5-star system is **the app's own design (D34)**. It is not part of the original game, which has no stars. This section fits it to Strands.

### 8.1 Why Strands needs its own fit

In Connections and Wordle, stars crack for wrong guesses and for the first lightbulb tap. Strands has **no wrong guesses** in that sense:

- A bad trace ("not a word") does nothing in the original.
- A real non-theme word is *rewarded*, because it earns hints.
- There is no way to lose.

So the lightbulb and giving up are the only things that can cost stars.

### 8.2 Star rule (user decision 2026-12-11)

| Event during play | Stars |
|---|---|
| Start of the game | 5 |
| Earning a hint (3 bonus words) | free |
| Spending an earned hint (circles or letter order) | **free** |
| Bad traces: too short, not a word, already found | free |
| **First lightbulb open during play** | **−1** (later opens are free, as in D34) |
| **Giving up** ("Reveal answers", counts as a loss) | **all break, 0** |

```
starsFor(gaveUp, bulbUsed) = if (gaveUp) 0 else 5 - (if (bulbUsed) 1 else 0)
```

- A finished board therefore has **5 or 4 stars**, which is always valid for the server (a solved game needs 1–5).
- Giving up reveals every answer, plays the loss sequence (D34: "Whomp whomp…", quote, "Nice try, <name>") and posts 0 stars, not solved. Without it, a stuck player never finishes and never appears on the leaderboard.
- Stars crack live with the existing `StarRow` animation at the moment the lightbulb opens.
- Opening the lightbulb after the game is over is free (D34).

### 8.3 The lightbulb hint screen

This uses the same screen and rules as the other games (D9): title "Hint", tap a row to reveal it, and all rows can be revealed once the star is paid. There is no image (`image_url: null`, which the Wordle hint payload already allows).

| Row | Reveals | Source |
|---|---|---|
| The theme | the plain-language theme, e.g. "Things for wet weather" | `explain`, written with the theme (§5.1) |
| Crossing word | the crossing word, e.g. "RAINY DAY" | the puzzle |
| Word lengths | lengths of the theme words, shortest first | derived |
| First letters | first letter of each theme word | derived |

The rows run from gentle to strong. A player who only needs a nudge reads the first row. A stuck player reads the crossing word.

### 8.4 The clock (timed games)

- This is the D35 play clock, unchanged:
  - It starts when the board first shows.
  - It counts only while the board or the lightbulb screen is on screen with the app in front, and pauses otherwise.
  - It stops at the last answer or on giving up.
  - It is saved with the game as `elapsedMs`, so restarts don't lose it.
- It is shown in the top bar while playing ("4:05"), and the result says "Solved in 4:05".
- **The clock never cracks a star.** It ranks players who have the same stars.
- Because finished boards score 5 or 4, **time decides most places** on the Strands board. Without the lightbulb, the fastest finisher wins.

### 8.5 Family Leaderboard

This uses the existing per-game daily board (D35), with no server changes for the core:

- Submit with `POST /api/leaderboard/{date}`, `game: "strands"`, stars from §8.2, `solved = !gaveUp`, and seconds from the clock.
- Ranking: finished players first, then most stars, then fastest time. Ties share a rank. Players who gave up come last, fastest first.
- Flow: after a fresh finish the result shows for 3 s, then the board opens. A finished game reopened from the menu shows its result and a **View Family Leaderboard** button.

**Worked example** (ranks produced by `server/app/leaderboard.py`'s `ranked()`):

| Rank | Player | Free hints | Lightbulb | Result | Stars | Time |
|---|---|---|---|---|---|---|
| 1 | Sam | 3 | no | finished | ★★★★★ | 5:45 |
| 2 | Alex | 0 | no | finished | ★★★★★ | 7:10 |
| 3 | Jordan | 0 | yes | finished | ★★★★ | 4:30 |
| 4 | Riley | 2 | yes | gave up | 0 | 12:05 |

- Sam used three free hints and still beat Alex, because free hints cost nothing and Sam was quicker.
- Jordan was fastest of all, but the lightbulb star puts them third.

**Optional extras (decisions in §11):**

- **Details line and badges.** Under each row: "3 free hints · 14 bonus words". Two daily badges: 🧭 for finding the crossing word first and 🔍 for the most bonus words.
  - This needs one additive server change: an optional `details` object on submit (`free_hints`, `bonus_words`, `crossing_first`), stored as nullable JSON and returned with the entries.
  - Other games don't send it, and the deployed app keeps working.
- **Today's family total.** A "Today" tab that adds up each player's stars across all of today's games (Connections, Wordle and Strands, 15 at most), with games played and total time.
  - This needs a server endpoint that groups by `player_id`, because the boards don't expose ids to the app.
  - It stays "today only" (D35), with no weekly history unless older days are kept.

---

## 9. Cards

Cards follow the project loop: builder or fixer builds, then `card-reviewer` must PASS, and every card ships tests. The server cards are new, self-contained modules, so **T1a–T1b can start while Wordle W3–W5 finish**. T2 onward should wait until Wordle merges, because both touch the Room schema and `AppScreen` routing.

| Card | Scope | Persona |
|---|---|---|
| **T1a** | Server: dictionary asset plus blocklist; board engine (adjacency, path validation, trie DFS word finder, uniqueness check) | fixer |
| **T1b** | Server: generator (word selection, layout, fallback, §5.4 validation), seeded and deterministic, with property tests and a time budget | builder-heavy |
| **T1c** | Server: tables and migration, seed theme bank (~60 original themes), daily top-up job, frozen served days, low-bank alert | builder-heavy |
| **T1d** | Server: public API (puzzle and lightbulb hint), registry entry, leaderboard key; admin theme bank (with `explain`), preview and queue | fixer |
| **T2** | App foundation: models, DTOs, Room 3→4, repository, refresh, routing stub | fixer |
| **T3** | App engine `StrandsGame`, state codec, star rule §8.2, give-up (pure unit tests) | builder-heavy |
| **T4** | App board UI: drag and tap, rendering, Free hint button, top bar (lightbulb, stars, clock), toasts, accessibility | designer |
| **T5** | App end flow: lightbulb hint screen (reusing the Wordle hint screen), give-up with the loss sequence, celebration, results, leaderboard, finished-state reopen | designer |
| **T6** | Release: version bump, server image deploy, APK publish, end-to-end manual pass | fixer |
| T7 (later) | Optional: family "write a theme" form in the app, or LLM-assisted theme drafting in admin | — |
| T8 (later) | Optional: leaderboard details line and badges, and the "Today" family total across games (§8.5) | fixer |

---

## 10. Risks

- **Some themes won't lay out.** If no word subset sums to 48, or the layout keeps failing, admin preview flags the theme before it is queued. The generator retries with new seeds and then uses the Hamiltonian-cut fallback.
- **Uniqueness rejects too many boards**, especially with common short words. Mitigation: more retries, and prefer candidates of 5+ letters.
- **Obscure dictionary words** make hints too easy. The dictionary can be swapped server-side later without an app change.
- **Drag precision on small phones**: inner hit radius, a backtrack gesture, and tap mode as a fallback.
- **The theme bank runs dry**: the 7-day queue, the low-bank alert and the reuse fallback cover it.
- **Family themes contain real names**: they stay in the DB only. The seed file and test fixtures use the placeholders Alex, Sam, Jordan and Riley.

---

## 11. Decisions

Decided:

- **Stars** (2026-12-11): earned hints are free, and the lightbulb costs a star. The full rule is in §8.2.

Still needed:

1. **Name**: RESOLVED 2026-12-21 — the game is named **Strands** (D62); the earlier working
   name is deliberately not written anywhere in the repo (privacy rules).
2. **Star spread**: with only the lightbulb costing a star, finished boards score 5 or 4 and time decides most places (§8.4). That fits the "earned hints are free" rule and is the proposal. Two alternatives:
   - every few "not a word" traces crack a star, which punishes misdrags;
   - passing time marks (say 10, 20 and 30 minutes) crack stars, which is hard on younger players.
3. **Give-up button** ("Reveal answers", 0 stars, posts as not solved): include it (proposed)?
4. **Leaderboard extras** (§8.5): the details line and badges, and the "Today" family total. Both are proposed for later (T8), not v1.
5. **Theme source for v1**: a seed bank of about 60 original themes drafted for the project plus family themes on the admin page (proposed). LLM-assisted drafting comes later, if at all.
6. **Author credit**: show "Puzzle by <name>" on family-written days?
7. **Share grid**: skip for v1 (proposed), since the leaderboard covers it.
