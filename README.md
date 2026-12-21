# Word Games

Daily puzzle Connections for Android, with a single self-hosted server.

- **App** (`android/`): Kotlin + Jetpack Compose. Games menu → Connections; offline cache; daily hint; launch version-check + in-app update.
- **Server** (`server/`): Python + FastAPI + SQLite. Scrapes the daily puzzle (03:00 Melbourne), serves the app, an OTP-gated admin page and the `/download` APK page. One Docker container on Unraid behind a Cloudflare tunnel.

Project memory, decisions and the staged plan live in [`AGENTS.md`](AGENTS.md) and [`PLAN.md`](PLAN.md). This repository is **public** — read the privacy rules there before contributing.

## Development setup

### Pre-push privacy hook

This repository is public, and a CI `privacy-check` rejects any push that adds a private term (real names, home domains, LAN IP addresses, local user paths, secrets). That catches things **after** they are already public. To stop them **locally, before you push**, a git `pre-push` hook runs the same detector (`.github/privacy-check.py`) against a local terms file.

**Setup (once per clone):**

1. Create the terms file at the repository root. It is **git-ignored**, so it is never committed:

   ```
   .privacy-terms
   ```

   One case-insensitive regex per line; blank lines and lines starting with `#` are ignored. Fill in **your own** private patterns — for example your domain, your LAN IP range, or personal/family names. The format matches CI's `PRIVACY_TERMS` secret, so the local and CI checks agree. Never commit this file.

2. Point git at the committed hook directory:

   ```sh
   git config core.hooksPath .githooks
   ```

3. Done. From now on `git push` runs the check automatically. A push that would add a private term is **blocked**; the hook prints which commit / file / line matched (it never prints the term itself). Fix the commit (e.g. `git commit --amend`) and push again.

**Notes**

- The hook scans only the commits you are pushing (`remote..local`), not already-pushed history.
- **Fail closed:** if `.privacy-terms` is missing or has no active lines, the hook **blocks** the push. This prevents accidentally pushing without privacy protection. To explicitly skip the check (e.g. on a fresh clone before you fill the file), set `WG_ALLOW_NO_PRIVACY_TERMS=1`.
- An **unreadable** terms file (e.g. permissions error) always blocks — this is a read error and cannot be overridden.
- When the hook blocks, it prints only the commit, file, line number and pattern number — **never the matched text or the term itself**.
- To keep the terms file somewhere else (or to test the hook), set `WG_PRIVACY_TERMS_FILE=/path/to/terms`.
- The hook needs Python 3 on PATH (`python3` or `python`); `.github/privacy-check.py` uses the standard library only.

## Tests

- Server: `cd server && pip install -e ".[test]" && python -m pytest -q`.
- Android: `cd android && ./gradlew test`.
- CI runs both suites on every push (`.github/workflows/tests.yml`), on Ubuntu and — for the server suite — Windows, so the Windows-only publish tests are exercised too.