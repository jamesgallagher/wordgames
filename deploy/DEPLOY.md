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

Run `pwsh deploy/deploy.ps1 -DryRun` FIRST whenever any part of the pipeline
(`deploy/`, `server/app/cli.py`, `remote-deploy.sh`, CI workflows) changed
since the last deploy — the newest row of the Deploy log marks it. A dry run
performs every read-only check and changes nothing (no commit, no container
change, no publish, no backup).

## One-time setup (fresh machine)

Do this once per build box / Unraid box. The deploy runs over the
maintainer's **existing SSH access** to Unraid (decision D46): the normal
default key and `root@<box>`. There is **no restricted deploy key**, and the
pipeline NEVER modifies Unraid's `authorized_keys` or sshd configuration —
the script itself is the only thing to install there.

### (a) Install the deploy script on Unraid

Copy `deploy/unraid/remote-deploy.sh` to `/mnt/user/appdata/wordgames/deploy/`
(create the folder first). On Unraid, as root:

```sh
mkdir -p /mnt/user/appdata/wordgames/deploy
# copy deploy/unraid/remote-deploy.sh into /mnt/user/appdata/wordgames/deploy/, then:
chown root:root /mnt/user/appdata/wordgames/deploy /mnt/user/appdata/wordgames/deploy/remote-deploy.sh
chmod 755 /mnt/user/appdata/wordgames/deploy/remote-deploy.sh
```

Requirements: folder + script **root-owned**, script mode **755**, **LF** line
endings (the repo `.gitattributes` forces `*.sh` to LF), and the installed
file's sha256 must match the committed file (`sha256sum
deploy/unraid/remote-deploy.sh` on the build box vs `sha256sum` on Unraid
after copying).

Optionally create `remote-deploy.conf` beside it to override the container
name (`CONTAINER=<name>`); the default is `wordgames`. The script is targeted
by container NAME, never ID (the ID changes on every recreate).

### (b) Fill the local env file

Copy `deploy/.env.deploy.example` to `deploy/.env.deploy` and fill the values
(git-ignored by the root `.gitignore`):

| Key | Value |
|---|---|
| `WORDGAMES_SSH_TARGET` | REQUIRED — the Unraid box, e.g. `root@192.0.2.10` |
| `WORDGAMES_SSH_KEY` | OPTIONAL — path to a private key; **blank/absent → ssh uses the normal default key**. When set it is used with `-i` + `IdentitiesOnly` (see the example file's comments) |
| `WORDGAMES_CONTAINER` | OPTIONAL; the name Unraid actually uses lives in `remote-deploy.conf` on the server, `deploy.ps1` never reads it |
| `WORDGAMES_PUBLIC_URL` | REQUIRED — the public HTTPS URL, e.g. `https://app.example.com` |

The values are **never committed and never printed** — `deploy.ps1` loads them
into its process environment only, and its error text names key names / line
numbers only, never values.

### (c) Prove the SSH path

From the build box, over the existing SSH access (default key — no `-i`):

```sh
ssh root@192.0.2.10 "SSH_ORIGINAL_COMMAND='ping' /mnt/user/appdata/wordgames/deploy/remote-deploy.sh"   # must print: ok
```

If `WORDGAMES_SSH_KEY` is set, add `-i <path> -o IdentitiesOnly=yes` to the
same command.

## Remote invocation (decision D46)

`deploy.ps1` drives Unraid by invoking the installed script **directly** over
the existing SSH connection — no restricted key, and nothing to install in
Unraid's ssh configuration beyond the script itself. Each remote verb is ONE
ssh argv element:

```text
SSH_ORIGINAL_COMMAND='<verb> <args>' /mnt/user/appdata/wordgames/deploy/remote-deploy.sh
```

The remote shell parses the `SSH_ORIGINAL_COMMAND='...'` prefix as an env
assignment and runs the script; the script's `$SSH_ORIGINAL_COMMAND` dispatch
is unchanged. **Every verb and argument token must match `[A-Za-z0-9._-]+`** —
`deploy.ps1` refuses any other token BEFORE invoking ssh, so nothing can break
out of the remote single quotes. Real tokens all fit: commit shas,
`wordgames-4.apk`, versionCode digits, versionName `0.4.0`, backup names,
verbs `current-image`/`scrape-all`. `publish` still streams the APK as raw
bytes through ssh stdin (the binary-safe stdin path is unchanged).

## What each deploy.ps1 step checks

The orchestrator runs ten steps in order; any failure prints
`DEPLOY FAILED at step N: <reason>` (the reason never contains the target, the
URL or any env value) and exits 1.

1. **Preflight.** `deploy/.env.deploy` exists and carries the two required
   keys (`WORDGAMES_SSH_TARGET`, `WORDGAMES_PUBLIC_URL`; `WORDGAMES_SSH_KEY`
   is OPTIONAL — blank/absent means ssh uses the normal default key, D46;
   `WORDGAMES_CONTAINER` is OPTIONAL/informational — the container name Unraid
   actually uses lives in `remote-deploy.conf` on the server, and `deploy.ps1`
   never reads the build-box value); `WORDGAMES_PUBLIC_URL` is not still the
   `example.com` placeholder (fail-closed: a config error must fail BEFORE
   any change). Branch is `main`; working tree clean; `HEAD ==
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
   exists (Test-Path only, never read). SSH liveness over the existing key
   (D46): the `ping` verb answers `ok`.
2. **Version bump.** Reads `versionCode`/`versionName` from
   `android/app/build.gradle.kts`; asks the server (`verify` verb) which
   versionCode it currently serves (null on a first deploy; a NOT-OK day —
   e.g. a morning whose scrape failed — is TOLERATED here, because steps
   5/7 are what repair the day and the hard verify gate is step 7/8; the
   ssh EXIT CODE never poisons the probe — the script prints the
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
   the manifest — remote-deploy.sh has no fetch verb, and the APK is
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

**Manual** — the `remote-deploy.sh` verbs over the existing SSH access (D46,
same invocation form as the pipeline):

```sh
ssh root@192.0.2.10 "SSH_ORIGINAL_COMMAND='rollback <full-sha> <backup-name>' /mnt/user/appdata/wordgames/deploy/remote-deploy.sh"
ssh root@192.0.2.10 "SSH_ORIGINAL_COMMAND='backup' /mnt/user/appdata/wordgames/deploy/remote-deploy.sh"
ssh root@192.0.2.10 "SSH_ORIGINAL_COMMAND='current-image' /mnt/user/appdata/wordgames/deploy/remote-deploy.sh"
```

`rollback` restores the DB snapshot and recreates the container at the given
pinned sha (waiting for health); `backup` takes a fresh snapshot; `current-image`
prints the running image/digest/revision. Backups live in
`/mnt/user/appdata/wordgames/backups/` — the last **10** are kept (older ones
pruned on each backup).

## Troubleshooting

| Symptom | Fix |
|---|---|
| ssh refused / permission denied | Check SSH access itself — host reachability, root login, and the key (the default key, or `WORDGAMES_SSH_KEY` when set). There is no special deploy key and no `authorized_keys` entry to fix (D46). |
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
| 2026-12-13 | 0.4.0 | 88ccd348ee170e3f18f3770a5244009ab89f8e60 | sha256:1849834ce4fa0bf7911eb50f1d6b28d4362c92347f142b2dba9c2118fc8e6c72 | 683c2a29801b3e7202fda8ebc999d0187b2e3d82c9f9477366d79ac7a08b95fe |
| 2026-12-13 | 0.4.1 | 9fba71fbfeb6d6b337a7756d3eb96a407377f8d7 | sha256:1849834ce4fa0bf7911eb50f1d6b28d4362c92347f142b2dba9c2118fc8e6c72 | c158934458a2582bab19d9c9e34bd08f6f89d0f137ebc829e6ad97220ef99e0e |
| 2026-12-13 | 0.4.2 | ca67ad153017a0560f6c92e507f93d0b34b6e865 | sha256:1849834ce4fa0bf7911eb50f1d6b28d4362c92347f142b2dba9c2118fc8e6c72 | e253daf947a42476007c1c86e230f9f62011ce3c78a8e8d8f528966799dba75c |
| 2026-12-13 | 0.4.3 | 47ffa3a560b65606c1d4ae121c344b1f0f18cf18 | sha256:1849834ce4fa0bf7911eb50f1d6b28d4362c92347f142b2dba9c2118fc8e6c72 | 3c34371c96c5a9560d77fd4f2d462c990934a4c1de9890db232d30244c076b9d |
| 2026-12-14 | 0.4.4 | 10c74add6b2573f25f405de87dc9c307c7c3ced1 | sha256:1849834ce4fa0bf7911eb50f1d6b28d4362c92347f142b2dba9c2118fc8e6c72 | 06847172f64687217eb6fccf16f457a027312f13444ec196477b40a791d10b3a |
| 2026-12-14 | 0.4.5 | 5cc05f55b49d14f83bd7a4c43b39570bdc3cefcf | sha256:1849834ce4fa0bf7911eb50f1d6b28d4362c92347f142b2dba9c2118fc8e6c72 | c239acfffb8986e875a2deeb714442e77571bfee484038c7664e4f6e6caa3dc3 |
| 2026-12-16 | 0.4.6 | 7051143a0bc72c3ed1075e4b9755ebd9990d2557 | sha256:1849834ce4fa0bf7911eb50f1d6b28d4362c92347f142b2dba9c2118fc8e6c72 | ea0722402d877fc9b47435f59baa4bbbbc2a30aad228411f1f755f264446350f |
| 2026-12-18 | 0.4.7 | 43131d2235010d344ee309b43baf7d59aa773f99 | sha256:29bcacd8c36eadce3005223497c1bcd1a83c5129657d482faa10c80caeee4b03 | 567af8f0ac263c77b6843c63bf141466b3ff83a490f2e64904037e8842f786af |
| 2026-12-21 | 0.4.8 | 1f232ea0633c6e89db758e98d78cf9ead341505a | sha256:29bcacd8c36eadce3005223497c1bcd1a83c5129657d482faa10c80caeee4b03 | a5af5044330bbc67e3f47e79bc9aee4562f1d07cef4f521612c584134ac3e77f |
| 2026-12-21 | 0.4.9 | 47975533f80730ccc74c11249f7941b724467798 | sha256:29bcacd8c36eadce3005223497c1bcd1a83c5129657d482faa10c80caeee4b03 | 152502b5ce93723960cefbc4a5d7b306300fe59d5edbd65bf54c711abf1efeae |
| 2026-12-21 | 0.5.0 | 35fc02ae996546d0ca82fa8f17b1c56b55488ab7 | sha256:dd62c4f369c4970f593815ab3d38bd4434ed63e0c42ebba3adee0a0a9636c49e | 3f31371b982b5b3c41489e1868b2dce3533db9bec4af8b9b334ee844a60039ac |
| 2026-12-21 | 0.5.1 | 120ad523a51827d438a996e346af77ee66a705e6 | sha256:f3a765c0d621e44a854e74df3b796aa37ef462b0569b4b1381dddbd36d2f69d7 | f08e195a2027ed6ee2e764964c599a41fc5c0f02e86159267fa2954c33a5d545 |
| 2026-12-22 | 0.5.2 | 252febbb9f3036fc8be3f86f455d57110434646f | sha256:f3a765c0d621e44a854e74df3b796aa37ef462b0569b4b1381dddbd36d2f69d7 | e9b94d7ef313ded86a0c99412b4dec01fbc8fde3086ed673b10311e095101f43 |
| 2026-12-22 | 0.5.3 | b7b7375aa29f2c15b9688f0a731f6953c54881de | sha256:f3a765c0d621e44a854e74df3b796aa37ef462b0569b4b1381dddbd36d2f69d7 | 1f0f98d7d5820610046863a09a7c0f41f3ff183f3f5e69afd52b4b985a345732 |
