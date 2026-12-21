# Connections — Research Findings

Project: **Word Games** (Android app) · Last updated: 2026-12-09 · Status: research + interview complete; implementation per `../PLAN.md`

---

## Decisions recorded

| # | Decision | Detail |
|---|----------|--------|
| D1 | **Content source: proceed with direct scraping of the daily puzzle source, personal/non-commercial use only** | User accepts ToS risk. Pipeline built around the source's public JSON endpoints. No commercial use, no redistribution. |
| D2 | **Scrape schedule: 3:00 AM Melbourne daily; each puzzle served for 24 hours** | App "day" = 3 AM Melbourne → 3 AM Melbourne. Verified feasible: the source pre-uploads puzzle + companion ~10 PM Melbourne the night before (see §4/§5). |
| D3 | **Hint image = the source's daily Connections Companion artwork** | Downloaded daily with the puzzle (see §5). |
| D4 | **Android stack: Kotlin + Jetpack Compose** | User choice. |
| D5 | **Category colours derived from JSON category order** | Verified live across 3 dates (2025-06-20, 2025-08-15, 2025-08-30): v2 JSON `categories[]` order matches archived v1 `level` 0→3 exactly. Index 0 = Yellow, 1 = Green, 2 = Blue, 3 = Purple. No extra source needed. |
| D6 | **Server stack: Python + FastAPI** in the single Docker container (API + daily 3 AM Melbourne scrape/scheduler). |
| D7 | **Offline: cache + background refresh** — app caches current puzzle + hint image locally, playable offline, refreshes when online. |
| D8 | **Scrape-failure handling: email the admin** — if the daily scrape fails, send a "scrape failed" message to the configurable admin email (env var), after retries are exhausted. |
| D9 | **Hint screen design (final)**: title **"Hint"**, below it the **hint image** (updated daily), then **4 coloured hint words** (updated daily). **No boilerplate paragraph.** Tapping a colour reveals only that colour's word; **all 4 can be revealed each day, no penalty**. |
| D10 | **Failure mail delivery: server config + transactional email API** — provider resolved to **Brevo** (D12), configured through Unraid template env variables. |
| D11 | **Daily hint words = the source's own, parsed from the companion page** (verified, §5c). No approximation allowed — user requires exact parity with the source's revealed words. |
| D12 | **Email provider: Brevo** — user has an account and an existing implementation to reference. Credentials supplied as Unraid env variables (`SMTP_USER` / `SMTP_PASS` = Brevo SMTP key). |
| D13 | **Game-registry-ready architecture from day one** (Connections = first registry entry; server API + app menu designed for Wordle/Strands/Spelling Bee later). |
| D14 | **Backend admin page with OTP login** — pattern from ScreenTime (`server/src/auth/routes.ts`: request/verify, hashed codes, rate limits, JWT + refresh). **First login sets up the admin user** (no admin exists yet → first OTP sign-in creates the admin account). |
| D15 | **Email via Brevo SMTP relay** — pattern from ScreenTime's `mailer.ts` (SMTP STARTTLS, `smtp-relay.brevo.com:587`); Brevo details as **Unraid template env variables** (`SMTP_HOST/PORT/USER/PASS/FROM/FROM_NAME`). Scrape-failure alerts use the same mailer's alert function. |
| D16 | **Deploy on Unraid** at `/mnt/user/appdata/wordgames/`; hostname **wordgames.example.com**. (Superseded in form by D24: GUI template XML, not compose.) |
| D17 | **APK distribution + self-update, no Play Store**: APK downloadable at **wordgames.example.com/download**; app checks version on open; if not latest, user can initiate an in-app update (download APK → sha256 verify → install prompt). |
| D18 | **ScreenTime = pattern reference only, NOT verbatim reuse** (user clarification): its OTP/Brevo/release/updater designs guide our implementation, written idiomatically in our own stack (Kotlin app, Python server). |
| D19 | **Server stays Python/FastAPI** (user reconfirmed). Kotlin is app-only. ScreenTime logic is ported, not reused. |
| D20 | **App API is open — no login**: the Android app fetches puzzles/hints without authenticating (personal deployment). Only the backend admin page uses OTP (first login = admin setup). |
| D21 | **Unraid port 8087** (verified free on 192.0.2.10 alongside 40+ used ports; 8086=ScreenTime, 8080=qBittorrent). **No reverse proxy** (user correction): the existing **Cloudflare tunnel** (remotely-managed, config in Cloudflare dashboard) routes `wordgames.example.com` directly to `http://192.0.2.10:8087` — a dashboard deploy step. |
| D22 | **Storage: SQLite in the single container**: puzzles, hints, OTP codes, admin user, sessions, release metadata + image/APK files on Docker volumes under `/mnt/user/appdata/wordgames/`. No separate DB/backup services. |
| D23 | **Branding confirmed**: package `io.github.jamesgallagher.wordgames`, min Android 8.0 (API 26). **App icon = designed asset** used for both the Android adaptive icon and the Unraid Docker GUI icon. Two concepts: (A) 2×2 connected coloured tiles, (B) four-quadrant light bulb. |
| D24 | **Deployment = Unraid GUI docker template XML** (e.g. `wordgames.xml`), not docker-compose: Repository=ghcr image, HostPort 8087→ContainerPort 8080, Config paths under `/mnt/user/appdata/wordgames/` (data/images/releases), **EnvVariable entries for Brevo SMTP + ADMIN_EMAIL + JWT_SECRET** (filled via Unraid GUI), WebUI link. |

## 1. Game overview (official rules)

Sources: the source's Help Center and press release, Tom's Guide, Reader's Digest.

- 16 words; find **4 groups of 4** sharing a hidden theme; exactly one solution per puzzle.
- Categories deliberately tricky — words often fit multiple categories.
- Curated by the source's editors using the Oxford Dictionary. Launched **2023-06-12**. Free, no account.
- Released **daily at midnight US Eastern** (= 3–4 PM Melbourne).

## 2. Layout & mechanics (to re-create)

- **4×4 grid** of word tiles; select exactly 4 → **Submit**.
- Correct group → coloured banner above grid with category name + words; tiles removed.
- Difficulty colours, easiest → hardest: **Yellow, Green, Blue, Purple** (purple = wordplay/obscure).
- Wrong guess → lose 1 of **4 mistakes**; exactly-one-word-wrong flashes **"One away…"**.
- **Shuffle**, **Deselect All**, tap-to-remove selection.
- End: win (all 4 found) or loss (4th mistake); solution revealed; results/stats shown. No timer pressure.

## 3. Puzzle data endpoint (verified live 2026-12-09)

`GET /svc/connections/v2/{YYYY-MM-DD}.json` on the configured source (`PUZZLE_SOURCE_URL`) — **no auth/cookies needed**.

Verified responses:
- `2026-12-08` → `{"status":"OK","id":1391,"print_date":"2026-12-08","editor":"Sam","categories":[{"title":"EXTEND WITH EFFORT","cards":[{"content":"CRANE","position":0},…]},…],"stream":"daily","tags":["variant:4x4"]}`
- `2026-12-09` → `id:1399`, categories GLIMPSE / SCUBA GEAR / ZODIAC SYMBOLS / SILLY ___ .

Fields: `id` (puzzle number), `print_date`, `editor`, `categories[].title` (hidden category), `categories[].cards[].content` (tile word), `.position` (starting board cell 0–15).

⚠️ **No difficulty/colour field** (v1's `level` was removed ~Sept 2025) — but **category order in the JSON encodes difficulty** (verified, D5): index 0=Yellow … 3=Purple.
Other endpoints: archive `/svc/games/v1/archive/connections/{start}/{end}`, latests `/svc/games/state/connections/latests`, bonus `/svc/connections/v2/bonus/{slug}.json`.

## 4. Timing model (verified)

- The source's puzzle for date D is published as JSON ~**11:00 UTC on D−1** (= 10 PM Melbourne D−1) and goes **live midnight ET on D** (3–4 PM Melbourne D).
- Companion article for puzzle D published same time (~10 PM Melbourne D−1).
- ⇒ At **3 AM Melbourne on D**, both the D puzzle JSON and D companion page/image are already available. The D2 decision (scrape 3 AM, serve 24 h) works.
- Consequence accepted by user: between 3 AM and 3–4 PM Melbourne the app shows a puzzle the source hasn't switched to yet (early), and the app's day rolls at 3 AM, not the source's 3–4 PM.
- **Failure mode**: if the source ever stops pre-uploading, the 3 AM fetch 404s → retry with backoff, then admin alert (D8).

## 5. Connections Companion — hint images (verified live)

- URL pattern: `/{YYYY/MM/DD}/crosswords/connections-companion-{N}.html` on the configured source, where the URL date = **puzzle date − 1** and N = companion number. **Canonical form uses slashes** (live-verified 2026-12-09: slash form → 200; the hyphen form `2026-12-08` → 301 redirect). The fixture's `canonical`/`og:url`/internal `pathname` all use the slash form. (The puzzle JSON endpoint separately keeps hyphens: `/svc/connections/v2/YYYY-MM-DD.json` → 200.)
- Verified mapping: No. **1276** (URL date 2026-12-07) ↔ puzzle **2026-12-08** (`id 1391`); No. **1277** (URL date 2026-12-08) ↔ puzzle **2026-12-09** (`id 1399`). N increments by 1 per day.
- **Artwork image URL is derivable from the puzzle JSON** without fetching the article — on the source's image CDN:
  `images/{pubDate}/crosswords/{DD}connections-art-{id}/{DD}connections-art-{id}-{rendition}.jpg`
  where `pubDate` = puzzle date − 1, `DD` = day-of-month of puzzle date, `id` = puzzle JSON `id`; renditions include `facebookJumbo`, `videoSixteenByNine3000`, `videoSixteenByNineJumbo1600`, `googleFourByThree`, `mediumSquareAt3X` (1800×1800 square — good for app hint). Credit line available in ld+json (placeholdered in recorded fixtures per the privacy rules).
- The rendered article body is metered/paywalled (`data-paywall-inert`); metadata (og:image, JSON-LD) is public, and the full body is available in `window.__preloadedData` (§5c).

## 5b. Hint widget UI (from user screenshots, Dec 2026)

The companion page contains a **"Need a Hint?"** panel (plain white page, serif type, left-aligned, no chrome):

- Heading: **"Need a Hint?"**
- Body paragraph (verbatim): *"In Connections, each category has a different difficulty level. Yellow is the simplest, and purple is the most difficult. Click or tap each level to reveal one of the words in that category."* — **static boilerplate**, same every day. (We do not ship it; see D9.)
- **Four stacked rows**, each = rounded colour swatch + clickable label:
  - Yellow (~#F0A81E) → label **"Straightforward"** (underlined blue link)
  - Green (~#4CAA5A) → icon-only in the screenshot
  - Blue (~#3D6FD4) → icon-only in the screenshot
  - Purple (~#9B7BD4) → label **"Tricky"**
- **Click behaviour**: clicking a row draws a thin blue focus rectangle around it and injects **one word from that category** in black ALL-CAPS beneath the row (example: yellow → "GLANCE" from GLIMPSE). No category name, no other words. Other rows unchanged.

## 5c. Hint words — verified extraction (live, 2026-12-09 puzzle)

The companion page's `window.__preloadedData` script contains the **full article body including the hint widget**, even though the rendered body is paywall-truncated. The widget = 4 `UnstructuredBlock`/`ExperimentalBlock_Reveal` blocks in difficulty order (yellow→purple), each with:

```json
{"type":"ExperimentalBlock_Reveal","content":[...],"clue":" ??  Straightforward","answer":"GLANCE","isUnstructured":true}
```

Verified for 2026-12-09 (id 1399): answers = **GLANCE** (yellow/GLIMPSE), **REGULATOR** (green/SCUBA GEAR), **SCALES** (blue/ZODIAC SYMBOLS), **STRING** (purple/SILLY ___). Clue labels: yellow "Straightforward", purple "Tricky", green/blue icon-only.

**Scrape recipe (per day):**
1. `GET /svc/connections/v2/{date}.json` → 16 words, categories, positions, `id`.
2. `GET` companion page → parse `window.__preloadedData` → extract the 4 `ExperimentalBlock_Reveal.answer` values (= the source's exact daily hint words) **and** the `og:image`/ld+json artwork URL (download the square rendition).
3. Colours = category order (D5). Hint words must come from step 2 (D11) — never approximated.
4. Companion number: increments daily; anchor 2026-12-09 ↔ No. 1277; verify fetched page title contains the puzzle date, else fall back to the spotlight page `/spotlight/connections-companion` to locate it.

## 6. Hint feature — agreed design

- Light-bulb/hint button in game → hint screen: title **"Hint"**, the daily companion artwork, then the **4 colour options**. Tapping a colour reveals that category's single hint word (the source's exact word). All 4 revealable each day, no penalty.
- Picture source: D3 (companion artwork). Words: D11 (§5c).

## 7. Bot protection & legal landscape (context for D1)

- The source's site: Fastly + **DataDome** + **Cloudflare Bot Management** (main site challenges unknown agents). The `/svc/connections` JSON endpoints and companion pages fetched **successfully with plain GETs, no cookies, no auth** during this research (2026-12-09).
- robots.txt prohibits automated data mining, cached datasets, commercial use; ToS: personal non-commercial only; licensing via the source's licensing site. User accepted risk for personal use (D1).
- Etiquette for the pipeline: ~2–3 requests/day, realistic browser User-Agent, gentle retries, no parallel hammering.

## 8. Open questions — all resolved

All interview questions are closed and captured as decisions D1–D24 above. Anything that surfaces during the build becomes a new decision in `../AGENTS.md`.

## 9. Sources

- Live-verified 2026-12-09: `/svc/connections/v2/2026-12-08.json`, `/svc/connections/v2/2026-12-09.json`, companion pages 1276 & 1277 (HTML metadata + `__preloadedData`).
- The source's Help Center "About Connections"; the source's tips (2023-11-06); press release (2023-08-28); Leonhardt (2023-08-27).
- Tom's Guide; Reader's Digest; Beebom.
- theneo.io API docs; public reference scraper implementations and answer archives (their project names embed the source's domain, so they are not named here — privacy rules).
- mathewsachin.github.io (2026-04-07); the source's robots.txt; walledweb/crawlerpulse/seethestack/heade.rs (DataDome, Cloudflare BM).
