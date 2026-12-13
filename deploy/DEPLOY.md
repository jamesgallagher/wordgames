# Word Games — deployment guide (one command to production)

Every hostname / IP below is a **placeholder** (`app.example.com`, `192.0.2.10`)
per the repository privacy rules — the real values live only in the
git-ignored `deploy/.env.deploy` on the build box and in the Unraid / Cloudflare
GUIs; never commit them, never print them.

## Overview

One command takes `main` to production:

```powershell
pwsh deploy/deploy.ps1
```

It bumps the Android version, builds and signs the release APK, updates the
Unraid container to the pinned server commit, publishes the APK, scrapes
today's puzzles, verifies everything end to end through Cloudflare, and appends
a row to the [Deploy log](#deploy-log) below. If any step from the container
update onwards fails, it **rolls back automatically** (previous image + DB
snapshot + previous release manifest).

The only manual step afterwards is the user tapping **"Update"** on their phone
(the in-app updater offers the new version — D17).

Run `pwsh deploy/deploy.ps1 -DryRun` FIRST whenever anything in the pipeline
(`deploy/`, `server/app/cli.py`, `remote-deploy.sh`, CI workflows) changed
since the last deploy — the newest row of the Deploy log marks it. A dry run
performs every read-only check and changes nothing (no commit, no container
change, no publish, no backup).

## One-time setup (fresh machine)

Do this once per build box / Unraid box. The build box used for the first
deploy already has the key — the steps below document it for a fresh machine.

### (a) Generate the restricted deploy key

```sh
ssh-keygen -t ed25519 -f ~/.ssh/wordgames_deploy -N ""
```

No passphrase (the deploy runs unattended); this key is **restricted** by the
forced-command entry below — it can only run `remote-deploy.sh` verbs.

### (b) Install the forced-command line on Unraid

Append this EXACT line (one line, the public half of the deploy key) to
`/root/.ssh/authorized_keys` on Unraid:

```text
command="/mnt/user/appdata/wordgames/deploy/remote-deploy.sh",no-port-forwarding,no-agent-forwarding,no-X11-forwarding,no-pty <deploy-key-public>
```

`/root/.ssh` is a symlink to the persistent `/boot/config/ssh/root`, so the
entry **survives reboots** (verified live 2026-12-13).

### (c) Install the forced-command script

Copy `deploy/unraid/remote-deploy.sh` to
`/mnt/user/appdata/wordgames/deploy/remote-deploy.sh` and make it executable:

```sh
chmod 755 /mnt/user/appdata/wordgames/deploy/remote-deploy.sh
```

Optionally create `remote-deploy.conf` beside it to override the container
name (`CONTAINER=<name>`); the default is `wordgames`. The script is targeted
by container NAME, never ID (the ID changes on every recreate).

### (d) Fill the local env file

Copy `deploy/.env.deploy.example` to `deploy/.env.deploy` and fill the three
required values (git-ignored by the root `.gitignore`); `WORDGAMES_CONTAINER`
is optional/informational:

| Key | Value |
|---|---|
| `WORDGAMES_SSH_TARGET` | the Unraid box, e.g. `root@192.0.2.10` |
| `WORDGAMES_SSH_KEY` | path to the restricted private key, e.g. `~/.ssh/wordgames_deploy` |
| `WORDGAMES_CONTAINER` | container name, e.g. `wordgames` — OPTIONAL; the name Unraid actually uses lives in `remote-deploy.conf` on the server, `deploy.ps1` never reads it |
| `WORDGAMES_PUBLIC_URL` | the public HTTPS URL, e.g. `https://app.example.com` |

The values are **never committed and never printed** — `deploy.ps1` loads them
into its process environment only, and its error text names key names / line
numbers only, never values.

### (e) Prove the restriction

From the build box, with the restricted key:

```sh
ssh -i ~/.ssh/wordgames_deploy root@192.0.2.10 ping      # must print: ok
ssh -i ~/.ssh/wordgames_deploy root@192.0.2.10 'ls /'    # must NOT list files
```

The second command arrives as `SSH_ORIGINAL_COMMAND="ls /"`; the forced command
rejects the unknown verb with a usage error (exit 2) and prints no file list —
the key can only ever run the eight `remote-deploy.sh` verbs.

## What each deploy.ps1 step checks

The orchestrator runs ten steps in order; any failure prints
`DEPLOY FAILED at step N: <reason>` (the reason never contains the target, the
URL or any env value) and exits 1.

1. **Preflight.** `deploy/.env.deploy` exists and carries the three required
   keys (`WORDGAMES_SSH_TARGET`, `WORDGAMES_SSH_KEY`, `WORDGAMES_PUBLIC_URL`;
   `WORDGAMES_CONTAINER` is OPTIONAL/informational — the container name Unraid
   actually uses lives in `remote-deploy.conf` on the server, and `deploy.ps1`
   never reads the build-box value); `WORDGAMES_PUBLIC_URL` is not still the
   `example.com` placeholder (fail-closed: a config error must fail BEFORE
   anything changes). Branch is `main`; working tree clean; `HEAD ==
   origin/main`; CI green for HEAD (`tests` + `privacy-check`
   completed/success); the deployable server image tag is resolved from the
   NEWEST SUCCESSFUL `Server image` run on `main` (`gh run list --workflow
   server-image.yml --branch main --json headSha,conclusion,status`) — NOT
   from `git log -1 -- server`, which for a merge-commit push would name a
   commit CI never built and tagged. A clear failure is raised when no
   successful server-image run exists. The resolved tag must also COVER HEAD's
   `server/` tree: `git diff --quiet <tag> HEAD -- server` must come back
   empty, otherwise preflight FAILS naming both shas — "server image for HEAD
   is not built yet or failed". This catches the case where HEAD touches
   `server/` and its image build is still running or failed: without the gate
   the deploy would silently pin the OLDER image. A failing git diff command
   also FAILS (a git error is never counted as "no difference"). `.privacy-terms`
   exists (Test-Path only, never read). Restricted-key liveness: the `ping`
   verb answers `ok`.
2. **Version bump.** Reads `versionCode`/`versionName` from
   `android/app/build.gradle.kts`; asks the server (`verify` verb) which
   versionCode it currently serves (null on a first deploy; a NOT-OK day —
   e.g. a morning whose scrape failed — is TOLERATED here, because steps
   5/7 are what repair the day and the hard verify gate is step 7/8; the
   ssh EXIT CODE never poisons the probe — the forced command prints the
   verify JSON even when it exits 1). EMPTY probe output (ssh non-zero with
   no stdout) is a HARD FAILURE at every probe site — steps 2 and 4 included:
   an empty answer is indistinguishable from "no server answered", so only
   VALID JSON counts as an answer (`version: null` inside valid JSON is what
   "first deploy / no previous release" means). The next code is
   `max(served+1, current+1)` so it stays monotonic even if the server
   already publishes a newer build. Patch bump by default
   (`0.4.0` → `0.4.1`), `-Minor` bumps the minor segment. Real run: rewrites
   the gradle file, commits, tags `v<name>`, pushes (the pre-push privacy hook
   runs on every push — never bypassed), then waits up to 30 minutes for CI
   green on the bump commit. `-SkipVersionBump` deploys the current version
   instead. `-DryRun` reports the computed version and changes nothing.
3. **Build + signing checks.** `gradlew :app:assembleRelease`, then:
   `apksigner verify --print-certs` must show DN `CN=WordGames` and the pinned
   SHA-256 fingerprint (below — a different key would break in-app updates,
   D17); `aapt dump badging` versionCode/versionName must equal the pair step 2
   computed (catches a stale/unsigned variant); the generated `BuildConfig.java`
   must NOT still carry the `example.com` placeholder for `SERVER_BASE_URL`
   (boolean check only — the real value never enters any message). `-DryRun`
   skips the build entirely.
4. **Capture current state (record + backup).** `current-image` verb records the
   running image/digest/revision label for rollback. The currently published
   release is captured via the `verify` JSON (`.version` carries exactly what
   `/api/app/version` serves from `wordgames.json`) **plus** a download of the
   PUBLIC `/releases/<file>` APK to a temp dir with a sha256 cross-check against
   the manifest — the forced-command contract has no fetch verb, and the APK is
   a public file, so this is the only way to get rollback bytes (documented
   judgement call). The `verify` probe here obeys the same rule as step 2:
   EMPTY output is a hard failure, a not-ok day (valid JSON, `ok: false`) is
   tolerated — the capture must not abort a deploy that step 7 is supposed to
   repair — and only valid JSON with `version: null` means "no previous
   release". Real run: the `backup` verb takes a consistent SQLite
   snapshot (last 10 kept in `/mnt/user/appdata/wordgames/backups/`).
   `-DryRun` skips the backup (it writes on the server) but still requires
   `verify` ok.
5. **Update the container.** `update <full-sha>` verb (pinned image pull +
   recreate — see [The update mechanism](#the-update-mechanism-documented-deviation));
   the `<full-sha>` is the headSha of the newest successful `Server image` run
   resolved in preflight — the registry tags the image with it by construction,
   and the reply must report `revision=<full-sha>` (proving the image exists
   and the container runs it). The post-update check is then HEALTH-ONLY
   (pure `Test-PostUpdateHealth` in `deploy/deploy-lib.ps1`): the verify
   probe's `health.status` must be `ok`, and the ssh exit code is ignored
   (verify exits 1 on a not-ok day but still prints the JSON). Step 5 does
   NOT require the whole verify `ok`: requiring every game's puzzle day here
   would roll back a release that ADDS a game — or a deploy after a failed
   scrape — BEFORE step 7's scrape-all could repair the day. Empty or
   malformed probe output fails step 5 (an unknown health is never a pass).
   The STRICT gate — every game's today matching `puzzle_day`, plus
   versionCode and sha256 — stays at step 7.
6. **Publish the APK.** The built APK is piped as raw bytes on stdin to the
   `publish` verb (`wordgames-<versionCode>.apk`, versionCode, versionName,
   sha256); the server hashes the upload and refuses a sha mismatch (the
   partial upload is discarded, the old release untouched). APK first, manifest
   last, older APKs removed only after the manifest is live (D32 ordering).
7. **Scrape + verify.** `scrape-all` verb runs `python -m app.cli scrape --all`
   inside the container (exit 0 iff every game has a row for the day); then
   `verify` must report ok, a non-null `puzzle_day`, every game's today matching
   it, and the served release's versionCode/sha256 equal to what was just built
   and published.
8. **End-to-end through Cloudflare.** `GET /api/app/version` and `GET /api/games`
   must answer 200 through the public URL; the published APK must download
   through the public URL with the same sha256 as the local build; `GET /admin`
   must be blocked (30x redirect or 403 — Cloudflare Access in front).
   `-DryRun` runs only these read-only GETs, then prints `DRY RUN PASSED`.
9. **Rollback on failure.** Reached only when a step in 5–8 failed in a real
   (non-DryRun) run — see [Rollback](#rollback) below.
10. **Deploy log.** Appends one row to the [Deploy log](#deploy-log) table
    below (via `Format-DeployLogLine` in `deploy/deploy-lib.ps1`), commits and
    pushes it (privacy hook, never bypassed). `deploy/DEPLOY.md` must exist —
    the script does not create it.

## The update mechanism (documented deviation)

Unraid's own GUI "Update" button is the webGui include
`/usr/local/emhttp/plugins/dynamix.docker.manager/include/CreateDocker.php`
(`?updateContainer=true&ct[]=<name>`). It is **not callable from a CLI shell**
and always pulls the template's `:latest` tag — never a pinned sha.

So `update <full-sha>` does a pinned `docker pull` of
`ghcr.io/jamesgallagher/wordgames-server:<sha>` and recreates the container
preserving the RUNNING config captured from `docker inspect` before the old
container is removed: env, binds, ports, restart policy, network, user, and ALL
labels (including `net.unraid.docker.managed=dockerman`); only the
`org.opencontainers.image.revision` label is re-set to the deployed sha. The
container keeps working with the Unraid Docker tab — Edit/Stop/Start/Update
still function, and template edits still apply via the GUI's own update flow.

## Rollback

**Automatic** (step 9): when a real run fails in steps 5–8, the orchestrator
restores the previous image revision + the DB backup taken in step 4, then
republishes the previous release **whenever one existed** — a safe superset:
the mid-failure publish state is unknowable, so republishing the captured
previous APK/manifest is always safe (if no previous release existed, there was
nothing to republish). It finishes with a `verify` and prints a rollback
report. A not-ok post-rollback `verify` is reported as **"restored, but verify
is NOT ok"** — INFORMATIONAL, never a rollback failure: the restore already
succeeded, and repairing the day is the scrape's job (step 7), not the
rollback's. Only a rollback that actually failed to restore prints what to do
next (run the verbs manually).

**Manual** — the `remote-deploy.sh` verbs, over the restricted key:

```sh
ssh -i ~/.ssh/wordgames_deploy root@192.0.2.10 rollback <full-sha> <backup-name>
ssh -i ~/.ssh/wordgames_deploy root@192.0.2.10 backup
ssh -i ~/.ssh/wordgames_deploy root@192.0.2.10 current-image
```

`rollback` restores the DB snapshot and recreates the container at the given
pinned sha (waiting for health); `backup` takes a fresh snapshot; `current-image`
prints the running image/digest/revision. Backups live in
`/mnt/user/appdata/wordgames/backups/` — the last **10** are kept (older ones
pruned on each backup).

## Troubleshooting

| Symptom | Fix |
|---|---|
| ssh refused / permission denied | Check the `authorized_keys` forced-command line (exact format, one line) and the key file permissions; the restricted key must be the one named in `WORDGAMES_SSH_KEY`. |
| publish sha mismatch | The upload was discarded and the old release is untouched — re-run the deploy. |
| CI red | `gh run view <id> --log-failed` for the failing run. |
| apksigner not found | Set `ANDROID_HOME`/`ANDROID_SDK_ROOT`, or install build-tools under `%LOCALAPPDATA%\Android\Sdk`. |
| BuildConfig placeholder error | Set the `wordgames.serverBaseUrl` gradle property (the real URL is private — never commit it). |
| Container unhealthy after update | `docker logs wordgames` on Unraid, then `rollback <full-sha> <backup-name>`. |

## Release signing certificate (public)

Every release APK must carry the same signing certificate (D17 — the in-app
updater depends on versionCode continuity and a stable key):

- DN: `CN=WordGames`
- SHA-256 fingerprint:
  `29:76:5B:DF:3B:73:F9:69:CD:B3:35:35:D4:8E:8B:A7:BE:C6:D9:BF:62:F3:46:D5:E8:E4:19:39:AA:1B:7F:EE`

`deploy.ps1` step 3 enforces both (a mismatch or an unreadable certificate is
a hard failure, never a pass).

## Deploy log

`deploy/deploy.ps1` step 10 appends one row per real deploy to the table below
(inserted at the end of this section's content, using `Format-DeployLogLine`
from `deploy/deploy-lib.ps1`), then commits and pushes it. There are no rows
yet — the first real deploy adds one.

| Date | Version | Commit | Image digest | APK sha256 |
| --- | --- | --- | --- | --- |
