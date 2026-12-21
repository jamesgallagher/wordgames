# Word Games — Implementation Plan

Android app re-creating the daily puzzle source's Connections, with a single Python/FastAPI Docker container on Unraid.
Created: 2026-12-09 · Context: `AGENTS.md`, `research/connections-research.md`

## Steps

- [x] Stage A1 — Server: repo layout + SQLite schema
- [x] Stage A2 — Server: scraper (puzzle JSON + companion reveal blocks + artwork)
- [x] Stage A3 — Server: 3 AM Melbourne scheduler + Brevo failure alerts
- [x] Stage A4 — Server: OTP auth (first-login admin setup) + public API + admin page
- [x] Stage A5 — Server: Dockerfile + CI image + Unraid GUI template XML + APK publish script
- [x] Stage B1 — Android: project setup + games menu (registry-ready) + offline cache
- [x] Stage B2 — Android: Connections game screen (full source-parity mechanics)
- [x] Stage B3 — Android: hint screen (image + 4 colour-reveal words)
- [x] Stage B4 — Android: launch version check + in-app update + app icon asset
- [x] Stage C1 — Deploy: install Unraid template, Cloudflare hostname, first scrape — **done** (2026-12-11): template installed, Cloudflare Access on `/admin*`, Brevo OTP working, admin sign-in verified, manual scrape successful, data persists across restart. backup.sh not scheduled (deliberate choice).
- [ ] Stage C2 — Deploy: publish first APK, verify /download + update flow
- [ ] Stage D — Verify: tests + end-to-end manual pass

## 1. Overview

- **App**: "Word Games" (Android, Kotlin + Jetpack Compose). Games menu on open; first game: **Connections** (4×4 grid, 16 words, 4 categories of 4, Yellow→Purple difficulty, 4 mistakes, "One away…" feedback, Shuffle/Deselect, solution reveal). **Game-registry-ready** (D13) for future games from the source.
- **Content**: same daily puzzle as the source, scraped at **3:00 AM Melbourne**, served **24 h**.
- **Server**: one **Python/FastAPI** container on Unraid (192.0.2.10), **SQLite**, port **8087**, at **wordgames.example.com** via the existing **Cloudflare tunnel** (no reverse proxy). Deployed via an **Unraid GUI docker template XML** (D24).
- **Hint feature**: "Hint" title + daily companion **artwork** + **4 colour rows**; each tap reveals the source's exact daily hint word (all 4, no penalty).
- **Backend admin page**: OTP login (Brevo); **first login creates the admin user**. App API **open** (no login).
- **Distribution**: sideload only. APK at **/download**; app checks version on open and offers an in-app update.
- **ScreenTime project** is a **pattern reference only** (D18) — not copied verbatim.

## 2. Decisions

Full detail in `AGENTS.md` / `research/connections-research.md`. Summary: D1 personal-use scraping · D2 3 AM Melbourne, 24 h serving · D3 companion artwork · D4 Kotlin/Compose · D5 colours from JSON order · D6/D19 Python/FastAPI · D7 cache + refresh · D8 Brevo failure alert · D9 hint screen · D11 the source's exact hint words · D13 registry-ready · D14 OTP + first-login admin · D17 /download + in-app update · D20 open app API · D21 port 8087 + Cloudflare tunnel · D22 SQLite · D23 package/minSdk/icon · D24 Unraid template XML.

## 3. Data pipeline (verified)

1. `GET /svc/connections/v2/{YYYY-MM-DD}.json` on the configured source (`PUZZLE_SOURCE_URL`) → `{id, print_date, editor, categories:[{title, cards:[{content, position}]}]}`. No auth. Colours = category order.
2. Companion page `/{puzzleDate−1}/crosswords/connections-companion-{N}.html` on the configured source (N increments daily; anchor 2026-12-09 ↔ 1277; **verify page title contains puzzle date**, else fall back to `/spotlight/connections-companion`). Parse `window.__preloadedData` → 4 `ExperimentalBlock_Reveal` blocks → `answer` = hint words; `og:image`/ld+json → artwork URL.
3. Artwork: `.../{puzzleDate−1}/crosswords/{DD}connections-art-{id}/{DD}connections-art-{id}-mediumSquareAt3X.jpg` → download.
4. Etiquette: ~2–3 requests/day, realistic browser UA, gentle retries.

## 4. Work breakdown

### Stage A — Server (Python/FastAPI, single container)

1. **Layout**: `server/` (FastAPI app), `deploy/unraid/wordgames.xml`, `android/`, `research/`, `AGENTS.md`, `PLAN.md`, `.github/workflows/`.
2. **SQLite schema** (SQLAlchemy/aiosqlite): `puzzles` (date, source id, editor, raw json), `categories` (puzzle_id, title, colour index, words), `hint_words` (category_id, word), `images` (puzzle_id, path), `scrape_runs` (status, timings, error), `admins`, `otp_codes`, `sessions`. (Releases are not in the DB: `RELEASES_DIR/wordgames.json`, D32.)
3. **Scraper**: puzzle JSON for Melbourne-today → companion page → reveal blocks + artwork → download + store. Companion anchor in DB; title verification + spotlight fallback.
4. **Scheduler**: APScheduler, `Australia/Melbourne`, cron 03:00; retry with backoff (~5 attempts over 30 min); final failure → Brevo alert to admin; every run logged. Admin-only "run scrape now" endpoint.
5. **Mailer**: SMTP STARTTLS `smtp-relay.brevo.com:587`; env `SMTP_HOST/PORT/USER/PASS/FROM/FROM_NAME`, `ADMIN_EMAIL`; sign-in code + alert; log when unconfigured (dev).
6. **Auth**: `POST /v1/auth/otp/request` + `/verify`; hashed codes, 10-min TTL, 5 attempts/code, 5 codes/email/hr, IP rate limits; access token + rotating refresh; **first verified OTP login creates the admin**, afterwards only that email signs in.
7. **Public API**: `/api/puzzle/today`, `/api/puzzle/{date}`, `/api/hint/{date}`, `/api/app/version`, `/download` page, static images. Open, lightly rate-limited.
8. **Admin page**: scrape status/log, manual trigger, puzzle browser, published APK + upload that replaces it (D32).
9. **Docker + Unraid template**: `Dockerfile` (python:3.12-slim) → CI → ghcr; `deploy/unraid/wordgames.xml` (Repository, 8087→8080, appdata config paths, EnvVariables for Brevo/ADMIN_EMAIL/JWT_SECRET, WebUI, restart policy); nightly SQLite backup via Unraid user script.
10. **APK publish** (D32): `publish-apk.ps1` → `gradlew assembleRelease`, versionCode/Name, sha256+size, scp `wordgames-<versionCode>.apk` then the `wordgames.json` manifest to `/mnt/user/appdata/wordgames/releases` over existing root SSH, then remove older APKs. The server reads `wordgames.json` from disk — one APK, replaced on every publish.

### Stage B — Android app (Kotlin + Compose)

1. **Project**: single app module, `io.github.jamesgallagher.wordgames`, minSdk 26, Compose + Retrofit/OkHttp + Room + DataStore.
2. **Icon**: letter-tile design (user-supplied, `design/icon/`; D23) → vector drawables (`ic_launcher_{foreground,background,monochrome}.xml`) + adaptive-icon layers + mipmap PNGs; `unraid-512.png` for the Unraid Docker GUI.
3. **Games menu**: `GameEntry` registry (Connections first), server-driven so future games appear without an app update.
4. **Connections**: 16-word board, select ≤4, submit, 4 mistakes, one-away feedback, shuffle, deselect-all, coloured solved banners, results screen; puzzle identity = Melbourne date; Room cache + background refresh (offline playable).
5. **Hint screen**: "Hint" + artwork + 4 colour rows; tap reveals that category's stored daily word (persistent per day, all 4, no penalty).
6. **Updater**: on launch `/api/app/version`; newer → dialog → download with progress → sha256 verify → install intent (`REQUEST_INSTALL_PACKAGES` + unknown-sources guidance).

### Stage C — Deploy

1. Install `wordgames.xml` via Unraid Docker GUI; fill env vars; pull image; start on 8087.
2. Cloudflare dashboard: public hostname `wordgames.example.com` → `http://192.0.2.10:8087` on the existing tunnel.
3. First admin login → setup; manual scrape to validate.
4. Publish first APK + manifest; verify `/download` and the app update flow.

### Stage D — Verify

Scraper contract tests on recorded fixtures; scheduler DST behaviour; auth tests (rate limits, first-login setup); API tests; app unit tests (game logic, update verifier); manual E2E: scrape → play → hint → offline → update.

## 5. Areas affected

- New repo content in this folder (server, android, deploy, research, workflows).
- Unraid: template installed via Docker GUI + `/mnt/user/appdata/wordgames/` directories.
- Cloudflare dashboard: one public hostname.
- ScreenTime: read-only reference, untouched.

## 6. Risks

- **Source endpoints/bot protection change**: unofficial; DataDome/Cloudflare could tighten → realistic UA, low volume, retries, alert email, quick-fix loop.
- **Companion structure drift**: if reveal blocks move, hint words break → alert fires; fallback keeps the puzzle playable.
- **Companion numbering drift**: anchor + title check + spotlight fallback.
- **ToS/legal**: accepted for personal non-commercial use; licensing path exists if that changes.
- **Single container**: nightly SQLite backup + restart policy; releases dir survives rebuilds.
- **Sideload updates**: users must allow unknown sources; sha256 protects integrity.
- **DST**: `Australia/Melbourne` zone handles AEST/AEDT.

## 7. Assumptions

1. **Admin page scope**: scrape status/logs, manual trigger, puzzle browser, release upload/listing.
2. **CI**: GitHub Actions → ghcr image; APK published by PowerShell over SSH (root@192.0.2.10).
3. **Cloudflare hostname step**: user does it in the dashboard unless they ask otherwise.
4. **"Today" = Melbourne date**; the source's pre-uploaded puzzle for that date is used.
5. **Template filename**: `wordgames.xml` in repo; installed name is the user's choice.
