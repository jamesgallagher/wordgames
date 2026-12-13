# Word Games — deployment (Stage C1)

One FastAPI + SQLite Docker container on Unraid, behind the existing Cloudflare
tunnel. Every hostname / IP below is a **placeholder** (`app.example.com`,
`192.0.2.x`) per the repository privacy rules — enter your real values in the
Unraid GUI and the Cloudflare dashboard only; never commit them.

## What is already done

- CI builds and publishes the image: `ghcr.io/jamesgallagher/wordgames-server:latest` (plus `:<commit-sha>`).
- The Cloudflare tunnel ingress for the hostname is live (it routes to the Unraid box).
- The Unraid template `deploy/unraid/wordgames.xml` is ready and validated by `server/tests/test_deploy_artifacts.py`.

## Steps

1. **Create the appdata tree and fix permissions** (as root on Unraid, once, before the first start). Copy `deploy/unraid/setup-permissions.sh` and `deploy/unraid/backup.sh` to `/mnt/user/appdata/wordgames/`, then run:

   ```sh
   sh /mnt/user/appdata/wordgames/setup-permissions.sh
   ```

   The container runs as a pinned non-root UID/GID `1000`, but dockerMan creates the appdata directories as root, so this chowns `data/ images/ releases/` to `1000:1000`. Re-run it after recreating the appdata directories. Do **not** run the container as root.

2. **Install the template**: Unraid → Docker tab → *Add Template* (paste `deploy/unraid/wordgames.xml`, or use its `TemplateURL`). Image: `ghcr.io/jamesgallagher/wordgames-server`.

3. **Fill the variables** — see [Fields to fill](#fields-to-fill-unraid-gui-template) below. Secret fields are masked in the GUI; enter them in Unraid only, never commit them.

4. **Pull and start** the container on host port **8087**.

5. **Cloudflare dashboard**: confirm the public hostname routes to `http://192.0.2.x:8087` (your Unraid LAN IP) on the existing tunnel.

6. **First admin login**: browse to `https://app.example.com/admin/sign-in` and request the OTP code — the **first verified code creates the admin account** (D14). Only that email address can sign in afterwards.

7. **Validate**: trigger a manual scrape (admin dashboard → *Run scrape now*), or wait for the 03:00 Melbourne job (`SCHEDULER_ENABLED=true`).

## Publishing a new version (the APK on `/download`)

The releases volume (`/mnt/user/appdata/wordgames/releases`) holds **one** APK,
`wordgames-<versionCode>.apk`, and the manifest `wordgames.json` that describes
it (decision D32, the same pattern as ScreenTime's `kid.json`). The server reads
the manifest on every request, so a publish needs no restart:

- `https://app.example.com/download` shows the version and a download button
  (`/download/apk`, saved as `WordGames-<versionName>.apk`);
- installed apps see the new version at `/api/app/version` on their next launch
  and offer the in-app update.

To publish:

1. Raise `versionCode` (must go up) and `versionName` in `android/app/build.gradle.kts`.
2. From the repo root, with your Unraid SSH target (never committed):

   ```powershell
   pwsh -File deploy\publish-apk.ps1 -Ssh root@192.0.2.x
   ```

   Or set `WORDGAMES_SSH_TARGET` in your local session and leave out `-Ssh`.
   The script builds the signed release APK, uploads it, then swaps in
   `wordgames.json`, then deletes the older APK. `-ApkPath <file>` publishes an
   APK that is already built; `-To <folder>` writes to a local folder instead.

The admin page (`/admin/releases`) shows the published APK and can replace it
by upload too — same result; it refuses a lower `versionCode`.

## Fields to fill (Unraid GUI template)

### Required

| Field | What to enter |
|---|---|
| `JWT_SECRET` | 32+ random characters. The server **stops at startup** if this is blank or missing. Masked in the GUI. |

### Pre-filled — leave as-is

| Field | Default |
|---|---|
| `DATABASE_URL` | `sqlite+aiosqlite:////data/wordgames.db` — keep the **four** slashes |
| Database / Artwork / Releases dirs | `/mnt/user/appdata/wordgames/{data,images,releases}` |
| WebUI port | host **8087** → container **8080** |

### For email / OTP / alerts (production)

| Field | What to enter |
|---|---|
| `SMTP_HOST` | Brevo relay host, e.g. `smtp-relay.brevo.com` |
| `SMTP_USER` | Brevo SMTP user |
| `SMTP_PASS` | Brevo SMTP key (masked) |
| `SMTP_FROM` | From email address |
| `SMTP_FROM_NAME` | Display name for OTP / alert mail |
| `ADMIN_EMAIL` | Scrape-failure alert recipient **and** the first admin login identity |

### To enable the daily scrape

| Field | What to enter |
|---|---|
| `SCHEDULER_ENABLED` | `true` |

### Optional — built-in defaults, no edit needed

| Field | Default |
|---|---|
| `SMTP_PORT` | `587` (blank falls back to 587) |
| `PUZZLE_TIMEZONE` | `Australia/Melbourne` |
| `SCRAPE_MAX_ATTEMPTS` | `5` |
| `SCRAPE_RETRY_DELAYS` | default backoff sequence |
| `SCRAPE_HOUR` | `3` — the scrape hour; the puzzle day and Family Leaderboard roll over then |
| `TRUSTED_PROXIES` | `172.17.0.1` (Docker's bridge gateway) — the address the Cloudflare tunnel connects from; if the server log shows public traffic from another address, enter that, or all visitors share one rate limit |

### Outside Unraid

- **Cloudflare dashboard**: public hostname (your real domain) → `http://192.0.2.x:8087` (your Unraid LAN IP).
- **`setup-permissions.sh`** run once as root (step 1).

### Recommended: Cloudflare Access on `/admin*` (optional)

The `/admin` page is already protected by OTP + JWT + CSRF (see `deploy/README.md` §6 and `server/app/auth.py`). However, you can add a **second layer** with Cloudflare Access for defense-in-depth:

1. **Cloudflare dashboard → Access → Applications → Add an application**
2. **Application domain**: `app.example.com` (your real domain)
3. **Application path**: `/admin*` (protects only `/admin` and `/admin/*`)
4. **Policies → Add a policy**
   - **Include → Email**: your email address (one-time PIN authentication)
   - **Exclude**: none (the `/admin*` path is the only protected route)

**What this does:**
- `/admin/*` → requires Cloudflare Access (email one-time PIN) **before** reaching the server's OTP login
- `/api/*` and `/download` → **unaffected** (the Android app uses these freely, no auth)

**What the app needs:**
- `/api/*` — puzzle data, games registry (no auth)
- `/download` — APK download (no auth)
- `/v1/auth/*` — OTP auth endpoints (used by the admin UI, not the app)

**Nothing the Android app needs lives under `/admin`**, so Cloudflare Access on `/admin*` does not interfere with the app.

**Why optional:**
- The server's OTP + JWT + CSRF already provide strong authentication for `/admin`
- Cloudflare Access adds a second layer (defense-in-depth) but is not required
- If you prefer SSO (Google/GitHub/etc.) or IP-based allowlisting, Cloudflare Access is the way to do it

> Secrets (`JWT_SECRET`, `SMTP_PASS`, and the SMTP/admin values) belong in the
> Unraid GUI only — never in this repository. The placeholders above follow the
> AGENTS.md privacy conventions (`example.com`, `192.0.2.x`).