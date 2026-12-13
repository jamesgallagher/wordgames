# AGENTS.md — Word Games

Project memory for every agent/session working in `C:\Users\dev\OpenCode\Testing\WordGames`.
Read this first. Keep the decision log and stage checklist current as work lands.

## Project snapshot

- **App:** "Word Games" — Android app re-creating NYT Games; first game: **Connections**; games menu on app open.
- **Content:** the same daily puzzle as NYT Connections.
- **Architecture:** Kotlin + Jetpack Compose app → **one Python/FastAPI Docker container** on Unraid (SQLite, port 8087), reachable at `wordgames.example.com` through the existing Cloudflare tunnel.
- **Hint feature:** light-bulb → "Hint" screen with the daily companion artwork + 4 colour rows; each tap reveals NYT's exact daily hint word for that category (all 4, no penalty).
- **Distribution:** one sideloaded APK at `/download`, replaced on each publish (D32); launch-time version check with sha256-verified in-app update. Not on Play Store.
- **Plan:** `PLAN.md` (also saved in OpenChamber project knowledge).

## Decisions

| # | Decision |
|---|----------|
| D1 | Scrape NYT directly; **personal/non-commercial use only**, user accepts ToS risk (robots.txt/ToS prohibit scraping; site behind DataDome + Cloudflare BM). No commercial use/redistribution. |
| D2 | Scrape daily **3:00 AM Melbourne**; puzzle served for **24 h** (app day rolls at 3 AM Melbourne, not NYT's 3–4 PM switch). Verified feasible: NYT pre-uploads puzzle+companion ~10 PM Melbourne prior evening. |
| D3 | Hint image = **Connections Companion daily artwork**, downloaded per puzzle. |
| D4 | Android stack: **Kotlin + Jetpack Compose**. |
| D5 | Category colours = **JSON category order** (index 0=Yellow, 1=Green, 2=Blue, 3=Purple) — verified live on 3 dates against archived v1 level data. |
| D6 | Server: **Python + FastAPI** in the single Docker container. |
| D7 | Offline: **cache + background refresh** in the app. |
| D8 | Scrape failure → **email the configurable admin address**, after retries are exhausted. |
| D9 | Hint screen: **title "Hint" + daily image + 4 daily colour-reveal words**; no paragraph. Tap a colour → that colour's word; all 4 revealable daily, no penalty. |
| D10 | Failure mail: server config + transactional email API (provider: Brevo). |
| D11 | Daily hint words = **NYT's exact words**, parsed from companion page `__preloadedData` → `ExperimentalBlock_Reveal.answer` (verified: GLANCE/REGULATOR/SCALES/STRING for 2026-12-09). Never approximate. |
| D12 | Email provider: **Brevo** (user's existing account; credentials via Unraid env vars). |
| D13 | **Game-registry-ready architecture** from day one (Connections first; Wordle/Strands/Spelling Bee later). |
| D14 | Backend admin page: **OTP login** (pattern from ScreenTime `auth/routes.ts`); **first login sets up the admin user**. |
| D15 | Email: **Brevo SMTP relay** (`smtp-relay.brevo.com:587`, STARTTLS), details as Unraid template env vars; scrape alerts use the same mailer. |
| D16 | Deploy on Unraid under `/mnt/user/appdata/wordgames/`; hostname `wordgames.example.com`. |
| D17 | **APK at /download + launch version-check + in-app update** (download → sha256 verify → install); no Play Store. |
| D18 | **ScreenTime = pattern reference only, not verbatim reuse** — patterns guide our own idiomatic implementation (Kotlin app, Python server). |
| D19 | Server: **Python/FastAPI** (port ScreenTime logic; Kotlin is app-only). |
| D20 | **App API open, no login**; backend admin page = OTP, first login sets up admin. |
| D21 | Unraid **port 8087** (verified free on 192.0.2.10); **Cloudflare tunnel routes the hostname directly — no reverse proxy** (dashboard public-hostname = deploy step). |
| D22 | **SQLite, single container** (puzzles/hints/auth/releases + image & APK files on volumes under `/mnt/user/appdata/wordgames/`). |
| D23 | Branding: package **`io.github.jamesgallagher.wordgames`**, min Android **8.0 (API 26)**; icon = **letter-tile design** (user-supplied, `design/icon/`): two cream W/G tiles on navy `#1E2A4A`, tile `#F4E4C1`, shadow `#C9B07E`. Three SVG layers → vector drawables (`ic_launcher_{foreground,background,monochrome}.xml`, monochrome mask-free evenodd) + adaptive icons + legacy PNGs; Unraid `<Icon>` = `design/icon/png/unraid-512.png`. Replaces the earlier Concept B (four-quadrant light bulb). |
| D24 | Deployment: **Unraid GUI docker template XML** (e.g. `wordgames.xml`), not compose. Env vars (Brevo SMTP, ADMIN_EMAIL, JWT_SECRET) as template EnvVariable entries; port 8087→8080. |
| D25 | **Project-scoped agent setup**: `.opencode/oh-my-opencode-slim.json` (preset `wordgames` — explorer/designer/fixer on `local-r9700/Qwen4-35B-A3B#low`; others unchanged), `opencode.jsonc` (build/plan/builder-heavy on the same local model), `.opencode/agents/card-reviewer.md` (project reviewer), `.opencode/oh-my-opencode-slim/wordgames/*_append.md` (routing + test rules). Global config untouched. |
| D26 | **Testing & review gate**: all code testable; mock only external boundaries (NYT HTTP, companion HTML, Brevo SMTP, image downloads, clock); never mock parsers/SQLite/game rules/API handlers; every change validated by `card-reviewer` (PASS required; FAIL/UNVERIFIED reopens the card). |
| D27 | **Companion URL uses NYT's canonical slash form** `/YYYY/MM/DD/crosswords/connections-companion-{N}.html` (live-verified: slash → 200, hyphen → 301). Puzzle JSON endpoint keeps hyphens `/svc/connections/v2/YYYY-MM-DD.json`. Research doc §5 corrected. |
| D28 | **`__preloadedData` is a JS object literal, not strict JSON**: value-position `undefined`/`NaN`/`Infinity` → `null`, parsed with `json.JSONDecoder().raw_decode` (tolerates the trailing `;`). Reveal blocks found by document-order tree walk on `dataType == "ExperimentalBlock_Reveal"`; fewer than 4 → error. |
| D29 | **B1 app stack + toolchain**: manual constructor-injection DI (no Hilt); kotlinx.serialization; Room+KSP; DataStore preferences; WorkManager periodic background refresh; Robolectric for DB-backed unit tests. Build machine has only JDK 25 → Gradle wrapper 9.1.x + AGP 9.0.x; compileSdk/targetSdk 34 (SDK has only android-34 + android-37.0; AGP 9.0 caps at API 36.1; no sdkmanager to add platforms); pin library versions compatible with compileSdk 34. |
| D30 | **In-progress game state persistence — scheduled for B3/B4, NOT B2** (user decision 2026-12-10): Connections engine state — selection, **mistakes count**, solved groups, outcome — persisted per puzzle date (Melbourne) so it survives process death. B2 ships with activity-scoped state (the deferral flagged in its build report); persistence lands in a B3/B4 card. |
| D34 | **Stars, player name, win/loss animations** (user decisions 2026-12-11): each game starts with **5 stars**; the **first hint-bulb tap** in play cracks one (later opens free), **every wrong guess** cracks one, an "already tried" repeat costs nothing, and a **loss breaks all** (0); a **solved game keeps at least 1 star** (the star rule's win branch is floored at 1, so a late win never scores zero — the leaderboard server requires 1–5 stars for a solved game). Stars + `hintUsed` persist with the game (D30). Guesses-left dots stay. **Name** asked once on first open (no sign-in, not authenticated), kept on the phone in DataStore (`player_name`, ≤20 chars) for "Well done, <name>!" and the later leaderboard. **Win** plays one random celebration (fireworks / thumbs up / pulsing "Solved!"); **loss** plays "Whomp whomp…", a daily quote, "Nice try, <name>" and "Come back tomorrow to try again." |
| D35 | **Family Leaderboard and the puzzle day** (user decisions 2026-12-11): the **puzzle day starts at the scrape hour**, `SCRAPE_HOUR` (Unraid variable, default 3, Melbourne wall clock), not midnight — server `scraper.puzzle_day`, app `puzzleDay`; the app learns the hour from `day_roll_hour` in `/api/games`. A **play clock** counts up only while the game (board or hint) is on screen with the app in front, and stops at the final guess; it persists with the game (`elapsedMs`). Each finished game is sent once to `POST /api/leaderboard/{date}` (only the current day is accepted; first result per player stands) with a random per-install `player_id` (no sign-in, never shown) and the player name. **Ranking**: solvers by stars (most first) then time (fastest first); players who did not solve come last. The board shows only the current day and the scheduled scrape deletes older days. After a fresh finish the result stays **3 s**, then the leaderboard opens; a finished puzzle reopened from the menu shows its result with a **View Family Leaderboard** button. |
| D36 | **Version footer and update re-checks** (user decision 2026-12-11): the games menu ends with the installed version ("Version 0.1.0 (build 1)") and its status — checking, "You have the latest version", "Version X is available" with an **Update now** button (reopens the download offer even after its dialog was dismissed), or "Couldn't check" with a retry. The server is checked **on open and whenever the app comes back to the front, at most every 30 minutes** (`RECHECK_INTERVAL_MS`) — no background timer. A re-check never interrupts a download/install dialog, and does not pop up again an offer the player closed; the footer still shows it. |
| D33 | **Admin sign-in lasts 30 days** (user decision 2026-12-11): the `wg_admin` browser cookie carries a token for the session valid 30 days (Max-Age 30 d); every path (cookie, bearer, refresh) rejects a session row older than 30 days from its OTP sign-in (`auth.session_active`, injectable clock); refresh rotation keeps the original sign-in time so it never extends past 30 days. JSON bearer tokens stay 15 min. Dashboard has a CSRF-protected **Sign out** (`POST /admin/sign-out`) that revokes the session at once. Cloudflare Access on `/admin*` has its own session duration, set in the Cloudflare dashboard. |
| D32 | **Single published APK, manifest on disk** (user decision 2026-12-11, ScreenTime `kid.json` pattern): `RELEASES_DIR` holds one APK, `wordgames-<versionCode>.apk`, described by `wordgames.json` (`versionCode, versionName, file, sha256, sizeBytes`). The server reads that file on every request (`server/app/releases.py`) for `/api/app/version`, `/download`, `/download/apk` (saved as `WordGames-<versionName>.apk`) and `/releases/{file}` (only the published file). Each publish replaces it — APK first, manifest last, older APKs removed — via `deploy/publish-apk.ps1` or the admin upload (which rejects a lower versionCode). The DB `releases` table is gone (older DBs keep an unused one). |
| D31 | **Admin bootstrap is tied to `ADMIN_EMAIL` and fails closed** (security fix, 2026-12-11): while no admin row exists, only the normalized `ADMIN_EMAIL` may request/verify a code and claim admin; a blank `ADMIN_EMAIL` disables bootstrap entirely. Previously any email could claim admin on first login. |
| D37 | **Wordle is the second game** (user decision 2026-12-12): scraped in the **same daily job** as Connections on the same Melbourne puzzle day; NYT Wordle rules verbatim with the same daily solution; game-registry key `wordle` (D13 pays off). Server: `server/app/wordle.py` + `wordle_puzzles` table (migration 2→3); puzzle JSON `/svc/wordle/v2/YYYY-MM-DD.json`, hints/artwork from the Wordle Review article (`wordle-review-{days_since_launch}.html`, URL date = puzzle date − 1, slash form per D27). Branch `feature/wordle`, merge to `main` on user confirmation. |
| D38 | **Wordle valid-guess dictionary is bundled, not NYT-derived**: `android/app/src/main/assets/wordle/valid-guesses.txt` = dwyl/english-words `words_alpha.txt` filtered to `^[a-z]{5}$` (**The Unlicense**, public domain), **15,920 words** after one entry was removed pre-push for matching a privacy term (the term is not recorded here). **Hard rule:** the day's solution is always accepted even when absent from the dictionary — `GuessValidator` checks the solution before the dictionary. |
| D39 | **Wordle stars follow D34 with a single source of truth**: `WordleGame.starsFor` owns the star rule (first hint tap cracks one, wrong guess cracks one, repeat free, loss breaks all, **solved keeps ≥ 1**) (wrong-guess cost changed by D50) so the persisted star row and the submitted leaderboard result can never disagree. |
| D40 | **Per-game leaderboards**: results are submitted per game and the board is keyed by game — `leaderboardViewModelKey(gameKey)` is the single source of truth for the ViewModel store key; the board shows only the current day for the selected game (D35 ranking unchanged). |
| D41 | **Deterministic async tests** (user mandate 2026-12-12): `MainDispatcherRule` (StandardTestDispatcher + ViewModelStore; drain→clear→drain→resetMain) is the **only** mechanism for ViewModel tests — no `Thread.sleep`, no deadline polling; use `runTest` + `advanceUntilIdle`. Optional executor params on `WordGamesDatabase.inMemory`; injectable IO dispatcher (default `Dispatchers.IO`) in `ArtworkCache` / `UpdateDownloader` / `ArtworkSection`. `TestDeterminismGuardTest` enforces the discipline; CI runs the ViewModel-test step **×5** (`.github/workflows/tests.yml`). **No retries, no `forkEvery`, no longer timeouts** — fix the root cause. Production behaviour unchanged: the seams are optional and their defaults keep production identical. |
| D42 | **Trails: a Strands-style word search with our own puzzles** (user decisions 2026-12-11, built on `feature/strands`): rules and the earned-hint system match the original (6x8 board, every letter used once, 8-way adjacency, 4+ letters, a crossing word touching opposite sides, 3 non-theme words earn a hint: circles, then letter order, shortest unfound word first, crossing word last), but **puzzles are generated by our server from our own theme bank** (original seed themes + family themes in the DB, never in the repo); NYT boards are not scraped or reused, and name/look are our own (working name **Trails**, key `trails`). **Stars (app's own D34 system)**: earned hints are free; the **first lightbulb open in play cracks one star** (later opens free); giving up breaks all (0, not solved). Clock + leaderboard per D35. Dictionary: dwyl `words_alpha` (Unlicense) 4-15 letters, gzipped at `server/app/trails/data/words.txt.gz`, minus `blocklist.txt`. Plan: `research/trails-plan.md`. **Content-source clause superseded by D43 (2026-12-12).** |
| D43 | **Trails serves NYT's daily Strands board** (user decisions 2026-12-12, supersedes D42's content-source clause; the rest of D42 stands): the daily job scrapes `GET https://www.nytimes.com/svc/strands/v2/YYYY-MM-DD.json` (no auth; unpublished dates → 404 + `status: ERROR`; NYT publishes ≥1 day ahead, so the 3 AM Melbourne scrape always finds the day) and serves `startingBoard` / `themeWords`+`themeCoords` / `spangram`+`spangramCoords` / `clue` / `solutions` through the **existing** board payload (`rows`, `themes` sorted shortest-first with a stable NYT-order tie-break, `crossing`, `valid_words` = `solutions` unfiltered), `number` = 1 + days since the 2024-03-04 launch (verified against NYT's Sidekick numbering; the JSON `id` is internal and non-monotonic). **Generator = fallback**: on final scrape failure that day is generated from the theme bank and the admin is alerted (D8); the 7-day `trails-top-up` job is retired. **Lightbulb hints**: Strands Sidekick artwork (best-effort, `image_url: null` when the article is missing) + four derived rows gentle→strong (word count, word lengths, first letters, crossing word); generated fallback days keep their own rows including "The theme". **Credits** (editor/constructors) parsed and discarded — never stored or shown; fixtures sanitised to placeholders. **Spangram display**: concatenated, as shipped (NYT never renders a spaced form). Cards S1–S3; research: `research/strands-research.md`. |
| D44 | **Vivid home screen** (user request 2026-12-13): the games menu has one bright look in light and dark mode — violet-to-magenta backdrop with a sunburst, confetti and bobbing letter tiles, a letter-tile title whose W and G are the app icon's own tiles (D23), and a chunky 3D button per game (Connections yellow, Wordle green, Trails blue; unknown registry keys get pink or orange; unavailable games are muted). Colours live in `ui/menu/HomeColours.kt`; `HomeColoursTest` enforces WCAG AA text contrast. |
| D45 | **Rate limits count visitors, not the tunnel** (user request 2026-12-13): all public traffic arrives from the Cloudflare tunnel's one address, so the per-IP limits (public API, OTP requests) key on `CF-Connecting-IP`, believed only from peers in `TRUSTED_PROXIES` (default Docker's bridge gateway) and per /64 for IPv6 (`server/app/client_ip.py`). Phones on one Wi-Fi still share an address, so the public limit is per household. |
| D46 | **Deploy over the maintainer's existing SSH key — no restricted forced-command deploy key** (user decision 2026-12-13, replaces DEPLOY-1's key strategy): `deploy.ps1` connects with the normal default SSH key; `WORDGAMES_SSH_KEY` in `deploy/.env.deploy` is OPTIONAL — blank/absent omits `-i` and `-o IdentitiesOnly=yes` (`BatchMode=yes` kept), when set the key is used as before. The remote verb runs the installed script directly: `SSH_ORIGINAL_COMMAND='<verb args>' /mnt/user/appdata/wordgames/deploy/remote-deploy.sh` (the script's dispatch is unchanged). Every verb/argument token must match `[A-Za-z0-9._-]+` or `deploy.ps1` refuses it (nothing breaks out of the remote quotes); publish still streams the APK through ssh stdin. Unraid's `authorized_keys`/sshd config is never modified by the pipeline; the restricted key `~/.ssh/wordgames_deploy` is no longer used. |
| D47 | **Seeing the Wordle answer means giving up** (user decision 2026-12-13): while today's game is in play, the spoiler card on the hint screen warns first ("Give up and see the answer?"). Confirming ends the game as **Gave up** (loss, 0 stars, `gaveUp` in the saved JSON) and **nothing is sent to the leaderboard**. After the game is over the answer is free; with no game loaded for the hint's date it is locked (`spoilerGate`). Trails follows the same pattern (D48). |
| D48 | **Trails give-up follows Wordle's** (user decision 2026-12-13, supersedes D42's "giving up is sent as not solved"): no Give up button on the board; a spoiler card under the hints warns with the same wording (shared `ui/hint/GiveUp.kt`), then ends the game as **Gave up** (0 stars), lists the missed answers, draws the completed board and sends **nothing to the leaderboard**. The card also shows when the hints failed to load, so a stuck player can always give up. After a finished game both cards stay and say so (Trails: nothing left to reveal; Wordle: safe to look), because a missing card or warning looked like a fault. |
| D49 | **One-tap updates through Screen Time** (user decision 2026-12-13): on a device managed by Screen Time's kid app (`au.screentime.kid` is Device Owner and offers its `partnerinstall` provider) **Update** downloads, verifies and hands the APK to that app, which installs it without asking and reopens Word Games (`ScreenTimeInstaller.kt`). It accepts only this package, signed with the **release key**, and a higher versionCode. Everywhere else, or when it says no, the system installer flow (D17) is unchanged. |
| D50 | **Wordle stars by solving row** (user decision 2026-12-13, replaces D34's and D39's wrong-guess cost for Wordle only): solved on row 1 or 2 = 5 stars, row 3 = 4, row 4 = 3, row 5 = 2, row 6 = 1 (the first wrong guess is free). The first hint tap still costs one, but a **solve never earns less than 1**. A loss or giving up is still 0. `WordleGame.starsFor` stays the single source of truth. |

## Verified technical facts (live-checked 2026-12-09; Strands bullets 2026-12-12)

- Puzzle JSON: `GET https://www.nytimes.com/svc/connections/v2/YYYY-MM-DD.json` → `{status, id, print_date, editor, categories:[{title, cards:[{content, position}]}], stream, tags}`. **No auth, no cookies.** No difficulty/colour field, but **category order = difficulty** (0=Yellow…3=Purple; verified against archived v1 levels on 2025-06-20/08-15/08-30).
- Companion article: `https://www.nytimes.com/{puzzleDate−1}/crosswords/connections-companion-{N}.html`; N increments daily (anchor: 2026-12-09 ↔ 1277/id 1399; 2026-12-08 ↔ 1276/id 1391). Rendered body paywalled; **full body in `window.__preloadedData`**.
- Hint words: 4 `ExperimentalBlock_Reveal` blocks in difficulty order; `answer` = NYT's exact daily hint word.
- Hint artwork: `https://static01.nyt.com/images/{puzzleDate−1}/crosswords/{DD}connections-art-{id}/{DD}connections-art-{id}-{rendition}.jpg` (`mediumSquareAt3X` = 1800×1800 square, best for the app).
- Game rules: 16 words 4×4, 4 groups of 4; yellow→purple easiest→hardest; 4 mistakes; "One away…" on single-word miss; Shuffle/Deselect; solution revealed at end.
- Archive/latests/bonus endpoints: `/svc/games/v1/archive/connections/{start}/{end}`, `/svc/games/state/connections/latests`, `/svc/connections/v2/bonus/{slug}.json`.
- Reference OSS: `nytimes-games` (Python/MIT), `Eyefyre/NYT-Connections-Answers`.
- Wordle puzzle JSON: `GET https://www.nytimes.com/svc/wordle/v2/YYYY-MM-DD.json` → `{solution, print_date, days_since_launch, …}`; **no `status` field on success** — an unpublished date comes back HTTP 200 with `{"status": "ERROR"}`, so that and a missing/invalid `solution` are scrape errors. `days_since_launch` is the Wordle Review article number.
- Wordle Review article: `https://www.nytimes.com/{puzzleDate−1}/crosswords/wordle-review-{days_since_launch}.html` (canonical slash form per D27); hints = (clue, answer) pairs in document order, plus the spoiler paragraph and the artwork.
- Strands puzzle JSON: `GET https://www.nytimes.com/svc/strands/v2/YYYY-MM-DD.json` → `{status, id, printDate, themeWords, themeCoords, spangram, spangramCoords, clue, startingBoard, solutions, themeEmojis, editor, constructors, makeFree}`. **No auth.** Unpublished dates → HTTP 404 + `{"status":"ERROR"}`. NYT publishes ≥1 day ahead (verified 2026-12-12: the next day's board was already live). `solutions` = every traceable word (includes theme words, excludes the spangram, 4+ letters). `id` is an internal catalogue key, **not** the daily number; the daily number = 1 + days since the 2024-03-04 launch.
- Strands Sidekick article: `https://www.nytimes.com/{puzzleDate−1 slash form}/crosswords/strands-sidekick-{number}.html`, number = the daily puzzle number (hyphen form 404s; slash form per D27). Publishes ~22:00 Melbourne on D−1 (~5 h before the 03:00 scrape). Artwork includes the `mediumSquareAt3X` JSON-LD + `og:image`; **no** `ExperimentalBlock_Reveal` blocks; reader comments load client-side (absent from the initial HTML).

## Stage checklist

- [x] Stage 0 — Research (live-verified endpoints) → `research/connections-research.md`
- [x] Stage 1 — Requirements interview → decisions D1–D24
- [x] Stage 2 — Implementation plan → `PLAN.md`
- [x] Stage C1 — Deploy: Unraid template, Cloudflare hostname, first scrape — **done** (2026-12-11): container deployed on Unraid port 8087, Cloudflare Access on `/admin*` (email one-time PIN), Brevo OTP email working, admin sign-in verified, manual scrape returned today's puzzle, data persists across container restart. **Deliberate choice**: backup.sh not scheduled for now (user decision, not a pending step).
- [x] Stage A1 — Server: repo layout + SQLite schema — **done** (builder-heavy build + fixer cascade fix; card-reviewer PASS, commit `902199c`)
- [x] Stage A2 — Server: scraper — **done** (builder-heavy build + fixer string-scanner fix; card-reviewer PASS after one fix cycle; 47 tests)
- [x] Stage A3 — Server: scheduler + Brevo alerts + retry/spotlight fallback — **done** (3 review cycles; final PASS; commit `64b6375`; 76 tests)
- [x] Stage A4 — Server: OTP auth (first-login admin) + public API + games registry — **done** (2 review cycles; PASS; 118 tests)
- [x] Stage A4b — Server: admin page (OTP-gated: scrape status/log, manual trigger, puzzle browser, release upload) — **done** (2 review cycles; PASS; 151 tests)
- [x] Stage A5 — Server: Dockerfile + CI image + Unraid template XML + APK publish script — **done** (4 review cycles; final PASS; 244 tests)
- [x] Stage B1 — Android: project setup + games menu (registry-ready) + offline cache — **done** (2 review cycles; final PASS; commit `bb1b1be`; 41 tests; D29 toolchain: Gradle 9.1.0 + AGP 9.0.1 + Kotlin 2.2.21, compileSdk/targetSdk 34)
- [x] Stage B2 — Android: Connections game screen (NYT-parity mechanics) — **done** (3 review cycles; final PASS; commit `c9b1e42`; 73 tests; engine owns feedback lifecycle + shuffle per user-directed design; D30 persistence deferred to B3/B4)
- [x] Stage B3 — Android: hint screen (image + 4 colour-reveal words) — **done** (2 review cycles; final PASS; commit `8e5f36c`; 113 tests; includes D30 in-progress persistence per user scheduling; follow-up card done: LoadGuard error states + structure-fingerprint puzzle integrity — review PASS, 147 tests, commit `5fc5fbe`)
- [x] Stage B4 — Android: version check + in-app update + app icon asset — **done** (card-reviewer PASS on engineering, icon/test-isolation, and CI-fix cards; commits `19b4f41` + `cb12ddb` + `901071a`; server 248 tests, android 183 tests; letter-tile icon per D23; launch version-check updater + sha256-verified in-app update + release signing CN=WordGames; CI tests workflow green)
- [x] Stage W1 — Server: Wordle data layer + daily-job wiring (W1a/W1b) — **done** on `feature/wordle` (379 server tests); pending merge to `main`
- [x] Stage W2 — Android: Wordle foundation (registry entry, Room tables, migration 2→3) — **done** (commit `fded48d`)
- [x] Stage W3 — Android: engine + guess validator + state persistence — **done** (commit `9c6a660`, rewritten from `70a58e2` by the privacy-gate word-list fix; star floor lives in `WordleGame.starsFor` per D39)
- [x] Stage W4+W5 — Android: Wordle game + hint screens, per-game leaderboard key, deterministic tests — **done** (commit `b3b4883`; B1 leaderboard-keying fix; MainDispatcherRule conversions + CI ×5 step per D41; card-reviewer PASS over the whole card)
- [x] Stage W6 — Merge `feature/wordle` → `main`, bump version — **done** (2026-12-12): fast-forward `1610f97` → `39f4e25`, versionCode 3 / versionName 0.3.0; CI green on main (tests, privacy-check, Server image `ghcr.io/jamesgallagher/wordgames-server:latest` + `:39f4e25`). Publishing 0.3.0 (DB backup, container update, release upload) is the user's step.
- [ ] Stage C1 — Deploy: Unraid template, Cloudflare hostname, first scrape
- [ ] Stage C2 — Deploy: publish first APK, verify /download + update flow
- [ ] Stage D — Verify: tests + end-to-end manual pass
- [x] Trails T1a — Server: dictionary + blocklist + board engine (`app/trails/board.py`, `app/trails/words.py`; 34 tests) — built in Claude Code on `feature/strands`; card-reviewer PASS
- [x] Trails T1b — Server: generator (word selection, layout, validation; `app/trails/generator.py`; 23 tests) — card-reviewer PASS
- [x] Trails T1c — Server: tables, 60-theme seed bank, daily top-up job, low-bank alert (`app/trails/daily.py`; 13 tests) — card-reviewer PASS
- [x] Trails T1d — Server: public API + lightbulb hint endpoint + registry (v3 after the Wordle merge) + admin theme bank/preview/queue (`app/trails/api.py`, `app/trails/admin.py`; 10 tests). Leaderboard `game` key comes with Wordle's W1b — card-reviewer PASS
- [x] Trails T3 — App engine `domain/game/TrailsGame.kt` (tracing, outcomes, earned hints, star rule, give up; 16 tests) — built before T2 because it is pure Kotlin; **baseline card-reviewer PASS** (engine fit for T5; N6 resolved — the engine is correct per §7.1's deliberate divergence from NYT, trails-plan §1.2/§3 reconciled in `b1731f7`); **polish `cf7873e` review PASS** — findings 2-4 closed (shortest-unfound + identical-letter-swap engine tests, defensive `hintCells` firstOrNull), TrailsGameTest 16→19, and the N4 comment class fix completed
- [x] Trails merge — `feature/strands` merged into `main` (2026-12-12) with the server side and engine; the registry lists Trails as not available ("Coming soon") until the app screens ship
- [x] Trails T2 — App foundation: DTOs, Room 3→4, offline-first repository + refresh, routing stub, D30 state codec (commit `43c9029`; 476 tests; card-reviewer PASS; hardening follow-up `1389184` review PASS — N2 restore-loop-acts / N3 cell-range validation / N4 comment truth)
- [x] Trails T4 — Board UI: Canvas grid, drag/tap input, earned-hint meter, play clock, chrome (commit `6550e0e` + review fix `2e30c84`; 560 tests; card-reviewer PASS cycle 2; N2 loss quote deferred to T5, N6 tap semantics deferred to T3 baseline)
- [x] Trails T5 — End flow + hint screen: Sidekick artwork fetch (T2-N1), loss quote (T4-N2), give-up reveals answers (§8.2), leaderboard submit (D39 engine stars) + 3 s auto-open, per-game routing (commit `a9b7108` + review fix `1050dc1`; 615 tests; card-reviewer PASS cycle 2)
- [ ] Trails T6 — Release prep: version bump done + card-reviewer PASS (`e7ecc4d`; 0.4.0 / versionCode 4; branch release-ready — server 504/1, android 618/0/1, registry serves Trails `available: True`). Remaining — APK build/publish (`deploy/publish-apk.ps1`), merge to `main`, Unraid deploy — are the user's steps.
- [x] Home screen restyle (D44) — **done** for 0.4.0 (commit `bf820ce`; 624 android tests; card-reviewer PASS). Non-blocking notes: long game names may break mid-word at large font sizes on narrow phones; the sunburst path could be cached.
- [x] Visitor rate limits (D45) — **done** for 0.4.0 (commits `6d6d5f2`, `8e11765`; 614 server tests; independent review PASS). Non-blocking notes: an IPv4-mapped `TRUSTED_PROXIES` entry is accepted but never matches; two app comments still say ~120 requests an hour. After deploy: confirm that public traffic reaches the server from a trusted proxy address.
- [x] Whomp alignment fix — **done** for 0.4.0 (commit `c9595ad`; 631 android tests; independent review PASS). Non-blocking note: text fitting and animations-off have no automated test.
- [x] Wordle give-up warning (D47) + board title fix (Wordle/Trails no longer show the lowercase key after Back) — **done** for 0.4.1 (versionCode 5); give-up flow checked on the emulator. The version is already bumped, so deploy with `-SkipVersionBump`.
- [x] Trails give-up moved to the hint screen (D48) + completed board after giving up + finished boards scroll — **done** for 0.4.2; flow checked on the emulator.
- [x] Stage DEPLOY-1 — Deploy pipeline (cli + remote-deploy.sh + deploy.ps1 + docs) — **done** on `feature/deploy-pipeline` (head `f623d22`; card-reviewer PASS cycle 3 after cycles 1–2 FAIL→fix; server 598/24 Windows, 601/21 ubuntu; reviewer executed three real-run traces of steps 5–9: new-game-with-no-puzzle, scrape-failed-before-deploy, /admin-302). Non-blocking follow-ups recorded: step-8 `$true` stdout leak, unreachable per-game message at step 7, "no HTTP status" message edge at `deploy.ps1:328`, `deploy.ps1` missing trailing newline, harness green-path/DEPLOY.md-copy gap (future card). Remaining — merge to `main`, one-time Unraid setup, `-DryRun`, first `-SkipVersionBump` deploy — gated on user confirmation.
- [x] Trails S1 — Server: Strands scrape module (`server/app/strands.py`: URLs, fetch+validate, parse→payload, Sidekick artwork, `source` column) + sanitised fixtures + tests — done (cycle-2 review confirmed the code); privacy-cleanup follow-up closed: `d6aad95` quick-confirmation review PASS (fresh-DB `source` default pinned via `PRAGMA dflt_value` + raw insert, load-bearing — reviewer verified by mutation), `206f01a` placeholder-sanitised fixtures; the sanitised names were already public in `main` (introduced pre-`e46d2cb`), the branch commits only remove them, and the current tree is clean — pushing exposes no new real names
- [x] Trails S2 — Server: `trails` in `jobs.GAMES` (retry/backoff/ScrapeRun/D8 alert), generator fallback on final failure, retire the 7-day top-up, admin surface — done (commit `13b545e`; 500 tests; card-reviewer PASS; N1–N5 follow-up `386beaa`; 503 tests; review PASS)
- [x] Trails S3 — Server: registry `available: True` + REGISTRY_VERSION 3→4 when the app screens ship; API/leaderboard checks (commit `0bf9af8`; 504 tests; card-reviewer PASS — leaderboard-isolation test valid per D34, load-bearing, D26-clean)
- [x] Trails fix card — T1a–T1d review findings (commit `9cf157f`; pushed to `origin/feature/trails-nyt`): card-reviewer PASS — re-ran the suite (**509 passed / 1 skipped**) and mutation-proved F1/F2/F5 load-bearing (each targeted test failed on revert, restored clean). Fixed **F1** atomic regenerate (snapshot the day's row before delete; restore on `created=False`/crash — `admin.py`), **F2** day-roll race (`api.py` `_scrape_settled`: a generated row freezes only after the day's trails scrape reaches a terminal state; NYT rows still freeze on serve), **F4** malformed-date → 404 (`admin.py`), **F5** concurrent first-ever `ensure_day` idempotent (`daily.py`: `IntegrityError`→rollback→reload the winner) + docs **3** (`blocklist.txt`/`README.md`: a traced blocklist word is not a reason to reject a board) & **7** (`words.py`: `blocked_words_on_board` is a diagnostic, not a gate) + a seed-exhaustion test (`generate_any` exhausts all 8 seeds) + removed the flaky wall-clock assertion (D41). **Findings 6 & 8 deferred → OpenChamber backlog todos.** Reviewer's non-blocking cosmetic notes (restore drops `created_at`/fresh row id; broad `IntegrityError` catch; unfrozen generated row if no scrape ever runs; no perf guard) are recorded in the review.

## ScreenTime reference project (`C:\Users\dev\OpenCode\Testing\ScreenTime`) — read-only pattern source

- Stack: pnpm monorepo; server = Node/TS (Hono + zod-openapi + Drizzle + Postgres); web = Vite/React; android = Kotlin/Gradle modules.
- OTP auth (`server/src/auth/routes.ts`): request/verify, hash with server secret, 10-min TTL, 5 attempts, 5 codes/email/hr, IP rate limits, access + rotating refresh tokens (web refresh in HttpOnly cookie).
- Mailer (`server/src/mailer.ts`): SMTP STARTTLS to `smtp-relay.brevo.com:587`; env `SMTP_HOST/PORT/USER/PASS/FROM/FROM_NAME`; sign-in code + generic alert; logs codes when SMTP unset (dev).
- Unraid deploy (`deploy/unraid/`): appdata dir + `.env`, port 8086→8080, tunnel hostname pattern.
- APK pipeline (`android/publish-kid.ps1`, `deploy/publish-downloads.ps1`): build release, read versionCode/Name, sha256 + size, scp APK + JSON manifest (`kid.json`) to releases dir; the server reads that manifest from disk (`server/src/downloads/routes.ts`, `appupdate/offer.ts`) — mirrored here by D32.
- App update (`android/app-parent/.../ParentUpdater.kt`): check on launch → offer → download → sha256 verify → install.
- Do not modify ScreenTime. Do not copy verbatim — reimplement in our stack (D18).

## Conventions

- Server: Python 3.12, FastAPI, SQLAlchemy + aiosqlite, APScheduler (`Australia/Melbourne`), pytest.
- App: Kotlin, Jetpack Compose, Retrofit/OkHttp, Room, DataStore; package `io.github.jamesgallagher.wordgames`; minSdk 26.
- Time: all puzzle dates are **Melbourne calendar dates**. Never use server local time for the app's "today".
- Scraping: realistic browser User-Agent, ~2–3 requests per day, retries with backoff, never parallel hammering.
- **Branch scope**: an agent works only on the branch it was assigned for the task. Other branches and git worktrees (including anything under `.claude/worktrees/`) are out of scope: do not read, edit, commit to, or mention them unless the user explicitly asks.

## Deploy

When the user says "deploy" (or runs `/deploy`):

- Run `pwsh deploy/deploy.ps1` from the repo root on `main` (clean tree, equal to `origin/main` — the script's preflight enforces this).
- Run `pwsh deploy/deploy.ps1 -DryRun` FIRST if anything in the pipeline (`deploy/`, `server/app/cli.py`, `remote-deploy.sh`, CI workflows) changed since the last deploy — the newest line of the Deploy log in `deploy/DEPLOY.md` marks it.
- Follow `deploy/DEPLOY.md`; never improvise steps; never bypass the pre-push privacy hook or use `--no-verify`.

## Testing, mocks & review gate (mandatory for every change)

1. **All code is testable.** Every change ships with tests proving the behaviour it claims. Server: `pytest`. App: `./gradlew test`. Time-sensitive code takes an injectable clock/timezone so the 3 AM roll and DST are testable.
2. **Mock only external boundaries** — NYT HTTP responses, companion-page HTML, Brevo SMTP, image downloads, clock/scheduler triggers. **Never mock our own** parsers, SQLite access, game rules, or API handlers: use a real temp SQLite file and recorded fixtures (`server/tests/fixtures/`). Tests never hit live NYT endpoints.
3. **Every change is validated by the reviewer.** No work is "done" without a `card-reviewer` verdict of PASS. FAIL or UNVERIFIED reopens the card. The reviewer runs the tests itself.
4. Verification is evidence, not assertion: paste real command output. Never claim a check passed unless it ran.
5. **Build loop**: a card is only "done" on a `card-reviewer` **PASS**. On FAIL/UNVERIFIED, send the findings back to `fixer` (scoped) or `builder-heavy` (cross-cutting) to fix, then re-review — the reviewer must re-run the tests, not trust the claim. After **two failed review cycles** on the same card, stop and escalate to the user with the blocking findings instead of retrying a third time.
6. **Fix the class, not the instance**: when fixing a review finding, name the bug class, fix every instance of it (not just the reported one), and add a test that covers the class. (Added 2026-12-10 after B2 cycle 2: a shuffle-only feedback patch left the rejected-tap path exposing the same stale-flash class.)
7. **Deterministic async tests (D41)**: ViewModel tests use `MainDispatcherRule` as their only timing mechanism — no `Thread.sleep`, no deadline polling, no retries, no `forkEvery`, no lengthened timeouts; drive time with `runTest` + `advanceUntilIdle`. `TestDeterminismGuardTest` guards the discipline (no `Dispatchers.setMain` outside the rule, no sleeping in tests) and CI runs the ViewModel-test step **×5**. A long-lived Gradle daemon can degrade over many builds: run `gradlew --stop` before long proof loops (the 20/20 green proof was on fresh daemons).

## Persona routing (project config: `.opencode/`)

| Work | Persona |
|---|---|
| Scrape pipeline, FastAPI endpoints, scheduler, OTP auth, SQLite schema, Docker/Unraid template | `fixer` (one scoped card) · `builder-heavy` (cross-cutting/ambiguous) |
| Codebase scouting, NYT endpoint research, dependency questions | `explorer` |
| Architecture, debugging, simplification | `oracle` |
| Compose UI: games menu, board, hint screen, icon/layout | `designer` |
| Acceptance review of any completed card | `card-reviewer` (project agent, read-only) |

Model assignments live in `.opencode/oh-my-opencode-slim.json` (preset `wordgames`) and `opencode.jsonc`; routing and test rules in `.opencode/oh-my-opencode-slim/wordgames/*_append.md`.


## Repo & CI

- Remote: `https://github.com/jamesgallagher/wordgames.git`, branch **`main`** (pushed 2026-12-09; was `master` locally, renamed before first push).
- CI follows ScreenTime's `.github/workflows/server-image.yml` pattern (Stage A5): push to `main` touching `server/**` → docker buildx → `ghcr.io/jamesgallagher/wordgames-server:latest` + `:<sha>`, `cache-from/to: type=gha`, `permissions: packages: write`.
- **Tests CI** (`.github/workflows/tests.yml`, added B4): every push/PR runs server `pytest` (Python 3.12, `pip install -e ".[test]"`) + Android `./gradlew test` (temurin 21, android-34 + build-tools 36.0.0 via `android-actions/setup-android@v4`, gradle cache) — catches Windows-vs-Linux environment gaps (sqlite3 on PATH, `.bat` execution, Robolectric FileProvider paths) that Windows-only local runs miss.
- APK publishing stays a local PowerShell step over SSH to Unraid (`publish-apk.ps1`, Stage A5) — no CI runner needed for sideloaded builds.

## File map

- `AGENTS.md` — this file (project memory)
- `PLAN.md` — implementation plan (ordered stages)
- `research/connections-research.md` — findings, decisions, verified endpoints, sources
- `research/trails-plan.md` — Trails rules research, earned-hint system, generator design, stars/leaderboard, cards
- `research/strands-research.md` — Strands scrape research (D43): endpoint + payload mapping, Sidekick artwork, cards S1–S3
- `server/app/trails/` — Trails board engine, dictionary and blocklist (T1a)
- `opencode.jsonc` — project OpenCode config (build/plan/builder-heavy models)
- `.opencode/oh-my-opencode-slim.json` — project persona preset `wordgames`
- `.opencode/oh-my-opencode-slim/wordgames/{orchestrator,fixer}_append.md` — routing + test rules
- `.opencode/agents/card-reviewer.md` — project-scoped reviewer agent
- `server/` — FastAPI app (built — Stages A1–A5)
- `android/` — Kotlin/Compose app (Stages B1–B4 built: project + games menu + offline cache + Connections game screen + hint screen + in-progress persistence + launcher icon + version-check updater + release signing)
- `design/icon/` — user-supplied launcher icon artwork (SVG layers + PNG exports; B4)
- `deploy/unraid/wordgames.xml` — Unraid GUI docker template (built — Stage A5)
- `deploy/publish-apk.ps1` — build + publish the single APK and `wordgames.json` (D32)
- `server/app/releases.py` — reads/writes the published release manifest (D32)

## Privacy rules (this repository is public)

Never write any of the following into code, tests, fixtures, docs, commit messages, or pull request and issue text:

- Real names of family members or any other real person, apart from the maintainer's GitHub username.
- Real device or computer names, real usage or viewing history, schedules, ages or locations.
- The maintainer's home domain or its subdomains, personal email addresses, LAN IP addresses, host names or local user paths (such as `C:\Users\<name>`).
- Secrets of any kind: API keys, tokens, passwords, cookies.

Use placeholders instead: people **Alex, Sam, Jordan, Riley**; domain **`example.com`** (for example `app.example.com`); IP addresses **`192.0.2.x`**; paths **`C:\Users\dev`**. Real values belong in local, git-ignored settings (`.env`, `~/.gradle/gradle.properties`), never in the repository.

A CI check (`privacy-check`) rejects pushes that add known private terms. If it fails, remove the detail and rewrite the commit. Don't work around the check, and don't add the terms to any file.

**Never bypass the pre-push privacy hook.** Do not use `git push --no-verify`, do not delete or rename `.githooks/pre-push`, and do not set `core.hooksPath` to a directory without the hook. The hook is the local enforcement of the privacy rules above; bypassing it defeats the purpose. If the hook blocks a legitimate push (e.g. a false positive), fix the commit or adjust the terms file — do not skip the hook.
