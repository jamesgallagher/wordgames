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
| D34 | **Stars, player name, win/loss animations** (user decisions 2026-12-11): each game starts with **5 stars**; the **first hint-bulb tap** in play cracks one (later opens free), **every wrong guess** cracks one, an "already tried" repeat costs nothing, and a **loss breaks all** (0). Stars + `hintUsed` persist with the game (D30). Guesses-left dots stay. **Name** asked once on first open (no sign-in, not authenticated), kept on the phone in DataStore (`player_name`, ≤20 chars) for "Well done, <name>!" and the later leaderboard. **Win** plays one random celebration (fireworks / thumbs up / pulsing "Solved!"); **loss** plays "Whomp whomp…", a daily quote, "Nice try, <name>" and "Come back tomorrow to try again." |
| D35 | **Family Leaderboard and the puzzle day** (user decisions 2026-12-11): the **puzzle day starts at the scrape hour**, `SCRAPE_HOUR` (Unraid variable, default 3, Melbourne wall clock), not midnight — server `scraper.puzzle_day`, app `puzzleDay`; the app learns the hour from `day_roll_hour` in `/api/games`. A **play clock** counts up only while the game (board or hint) is on screen with the app in front, and stops at the final guess; it persists with the game (`elapsedMs`). Each finished game is sent once to `POST /api/leaderboard/{date}` (only the current day is accepted; first result per player stands) with a random per-install `player_id` (no sign-in, never shown) and the player name. **Ranking**: solvers by stars (most first) then time (fastest first); players who did not solve come last. The board shows only the current day and the scheduled scrape deletes older days. After a fresh finish the result stays **3 s**, then the leaderboard opens; a finished puzzle reopened from the menu shows its result with a **View Family Leaderboard** button. |
| D36 | **Version footer and update re-checks** (user decision 2026-12-11): the games menu ends with the installed version ("Version 0.1.0 (build 1)") and its status — checking, "You have the latest version", "Version X is available" with an **Update now** button (reopens the download offer even after its dialog was dismissed), or "Couldn't check" with a retry. The server is checked **on open and whenever the app comes back to the front, at most every 30 minutes** (`RECHECK_INTERVAL_MS`) — no background timer. A re-check never interrupts a download/install dialog, and does not pop up again an offer the player closed; the footer still shows it. |
| D37 | **Trails: a Strands-style word search with our own puzzles** (user decisions 2026-12-11, built on `feature/strands`): rules and the earned-hint system match the original (6x8 board, every letter used once, 8-way adjacency, 4+ letters, a crossing word touching opposite sides, 3 non-theme words earn a hint: circles, then letter order, shortest unfound word first, crossing word last), but **puzzles are generated by our server from our own theme bank** (original seed themes + family themes in the DB, never in the repo); NYT boards are not scraped or reused, and name/look are our own (working name **Trails**, key `trails`). **Stars (app's own D34 system)**: earned hints are free; the **first lightbulb open in play cracks one star** (later opens free); giving up breaks all (0, not solved). Clock + leaderboard per D35. Dictionary: dwyl `words_alpha` (Unlicense) 4-15 letters, gzipped at `server/app/trails/data/words.txt.gz`, minus `blocklist.txt`. Plan: `research/trails-plan.md`. |
| D33 | **Admin sign-in lasts 30 days** (user decision 2026-12-11): the `wg_admin` browser cookie carries a token for the session valid 30 days (Max-Age 30 d); every path (cookie, bearer, refresh) rejects a session row older than 30 days from its OTP sign-in (`auth.session_active`, injectable clock); refresh rotation keeps the original sign-in time so it never extends past 30 days. JSON bearer tokens stay 15 min. Dashboard has a CSRF-protected **Sign out** (`POST /admin/sign-out`) that revokes the session at once. Cloudflare Access on `/admin*` has its own session duration, set in the Cloudflare dashboard. |
| D32 | **Single published APK, manifest on disk** (user decision 2026-12-11, ScreenTime `kid.json` pattern): `RELEASES_DIR` holds one APK, `wordgames-<versionCode>.apk`, described by `wordgames.json` (`versionCode, versionName, file, sha256, sizeBytes`). The server reads that file on every request (`server/app/releases.py`) for `/api/app/version`, `/download`, `/download/apk` (saved as `WordGames-<versionName>.apk`) and `/releases/{file}` (only the published file). Each publish replaces it — APK first, manifest last, older APKs removed — via `deploy/publish-apk.ps1` or the admin upload (which rejects a lower versionCode). The DB `releases` table is gone (older DBs keep an unused one). |
| D31 | **Admin bootstrap is tied to `ADMIN_EMAIL` and fails closed** (security fix, 2026-12-11): while no admin row exists, only the normalized `ADMIN_EMAIL` may request/verify a code and claim admin; a blank `ADMIN_EMAIL` disables bootstrap entirely. Previously any email could claim admin on first login. |

## Verified technical facts (live-checked 2026-12-09)

- Puzzle JSON: `GET https://www.nytimes.com/svc/connections/v2/YYYY-MM-DD.json` → `{status, id, print_date, editor, categories:[{title, cards:[{content, position}]}], stream, tags}`. **No auth, no cookies.** No difficulty/colour field, but **category order = difficulty** (0=Yellow…3=Purple; verified against archived v1 levels on 2025-06-20/08-15/08-30).
- Companion article: `https://www.nytimes.com/{puzzleDate−1}/crosswords/connections-companion-{N}.html`; N increments daily (anchor: 2026-12-09 ↔ 1277/id 1399; 2026-12-08 ↔ 1276/id 1391). Rendered body paywalled; **full body in `window.__preloadedData`**.
- Hint words: 4 `ExperimentalBlock_Reveal` blocks in difficulty order; `answer` = NYT's exact daily hint word.
- Hint artwork: `https://static01.nyt.com/images/{puzzleDate−1}/crosswords/{DD}connections-art-{id}/{DD}connections-art-{id}-{rendition}.jpg` (`mediumSquareAt3X` = 1800×1800 square, best for the app).
- Game rules: 16 words 4×4, 4 groups of 4; yellow→purple easiest→hardest; 4 mistakes; "One away…" on single-word miss; Shuffle/Deselect; solution revealed at end.
- Archive/latests/bonus endpoints: `/svc/games/v1/archive/connections/{start}/{end}`, `/svc/games/state/connections/latests`, `/svc/connections/v2/bonus/{slug}.json`.
- Reference OSS: `nytimes-games` (Python/MIT), `Eyefyre/NYT-Connections-Answers`.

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
- [ ] Stage C1 — Deploy: Unraid template, Cloudflare hostname, first scrape
- [ ] Stage C2 — Deploy: publish first APK, verify /download + update flow
- [ ] Stage D — Verify: tests + end-to-end manual pass
- [x] Trails T1a — Server: dictionary + blocklist + board engine (`app/trails/board.py`, `app/trails/words.py`; 34 tests) — built in Claude Code on `feature/strands`; card-reviewer not yet run
- [x] Trails T1b — Server: generator (word selection, layout, validation; `app/trails/generator.py`; 23 tests) — card-reviewer not yet run
- [x] Trails T1c — Server: tables, 60-theme seed bank, daily top-up job, low-bank alert (`app/trails/daily.py`; 13 tests) — card-reviewer not yet run
- [x] Trails T1d — Server: public API + lightbulb hint endpoint + registry (v2) + admin theme bank/preview/queue (`app/trails/api.py`, `app/trails/admin.py`; 10 tests). Leaderboard `game` key comes with Wordle's W1b — card-reviewer not yet run
- [x] Trails T3 — App engine `domain/game/TrailsGame.kt` (tracing, outcomes, earned hints, star rule, give up; 15 tests) — built before T2 because it is pure Kotlin; card-reviewer not yet run
- [ ] Trails T2, T4–T6 — App foundation (DTOs, Room, routing), board UI, end flow, release (after Wordle merges)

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

## Testing, mocks & review gate (mandatory for every change)

1. **All code is testable.** Every change ships with tests proving the behaviour it claims. Server: `pytest`. App: `./gradlew test`. Time-sensitive code takes an injectable clock/timezone so the 3 AM roll and DST are testable.
2. **Mock only external boundaries** — NYT HTTP responses, companion-page HTML, Brevo SMTP, image downloads, clock/scheduler triggers. **Never mock our own** parsers, SQLite access, game rules, or API handlers: use a real temp SQLite file and recorded fixtures (`server/tests/fixtures/`). Tests never hit live NYT endpoints.
3. **Every change is validated by the reviewer.** No work is "done" without a `card-reviewer` verdict of PASS. FAIL or UNVERIFIED reopens the card. The reviewer runs the tests itself.
4. Verification is evidence, not assertion: paste real command output. Never claim a check passed unless it ran.
5. **Build loop**: a card is only "done" on a `card-reviewer` **PASS**. On FAIL/UNVERIFIED, send the findings back to `fixer` (scoped) or `builder-heavy` (cross-cutting) to fix, then re-review — the reviewer must re-run the tests, not trust the claim. After **two failed review cycles** on the same card, stop and escalate to the user with the blocking findings instead of retrying a third time.
6. **Fix the class, not the instance**: when fixing a review finding, name the bug class, fix every instance of it (not just the reported one), and add a test that covers the class. (Added 2026-12-10 after B2 cycle 2: a shuffle-only feedback patch left the rejected-tap path exposing the same stale-flash class.)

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
