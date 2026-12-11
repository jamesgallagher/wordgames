# Word Games — Android app

Kotlin + Jetpack Compose app (decisions D4/D23/D29 in `AGENTS.md`). Package
`io.github.jamesgallagher.wordgames`, minSdk 26 (Android 8.0). Distribution is
sideloaded: the app checks the server for a newer release on launch and offers
an in-app update (decision D17, Stage B4).

## Building

```
cd android
.\gradlew.bat assembleDebug     # debug build (debug signing — always works)
.\gradlew.bat assembleRelease   # release build (REQUIRES signing setup below)
.\gradlew.bat test               # unit tests
```

## Release signing (one-time setup — decision D17)

The release keystore and its passwords must stay **out of the repo** (local or
CI secret only), must be **backed up by the maintainer outside this repo and
outside this machine**, and the **same signing key must be used for every
release**. The build enforces all three:

- The keystore and passwords live only in git-ignored local config.
- `assembleRelease` **fails loudly** when the properties are absent — it never
  generates a keystore automatically (a generated key would differ per
  machine/build and break the "same key for every release" guarantee, which
  the in-app updater relies on via versionCode continuity).
- `android/keystore/` and `android/local.properties` are git-ignored.

### 1. Generate the keystore (once, locally)

With JDK 25 (`$env:JAVA_HOME`), generate an RSA 2048 key valid ~10000 days
under the git-ignored `android/keystore/` folder. Feed the passwords via
environment variables so they never appear on a command line:

```powershell
New-Item -ItemType Directory -Force android\keystore | Out-Null
$bytes = New-Object byte[] 24
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$pass = -join ($bytes | ForEach-Object { $_.ToString('x2') })
$env:WG_STORE_PASS = $pass; $env:WG_KEY_PASS = $pass
& "$env:JAVA_HOME\bin\keytool.exe" -genkeypair `
    -keystore android\keystore\release.jks -storetype PKCS12 `
    -keyalg RSA -keysize 2048 -validity 10000 -alias wordgames-release `
    -storepass:env WG_STORE_PASS -keypass:env WG_KEY_PASS `
    -dname "CN=WordGames"
Remove-Item Env:WG_STORE_PASS, Env:WG_KEY_PASS
```

### 2. Store the properties in git-ignored local config

Add these four properties to `android/local.properties` (the same file that
holds `sdk.dir`; git-ignored) — or to `~/.gradle/gradle.properties`, or pass
them with `-P`:

```properties
wordgames.storeFile=keystore/release.jks
wordgames.storePassword=<the store password>
wordgames.keyAlias=wordgames-release
wordgames.keyPassword=<the key password>
```

`wordgames.storeFile` may be relative to the `android/` directory or absolute.

### 3. Backup policy

Back the keystore file **and** both passwords up **outside this repo and
outside this machine** — e.g. a password manager entry plus an encrypted
offline copy. Record the actual backup location in the git-ignored
`android/LOCAL-NOTES.md` (never in the public repo). If the keystore
is ever lost, restore it from that backup — **never generate a new one**:
every released APK must carry the same signing key, or installed users cannot
update in place.

### 4. Publish a release

Raise `versionCode` and `versionName` in `app/build.gradle.kts`, then run
`deploy/publish-apk.ps1` (repo root): it runs `gradlew :app:assembleRelease`,
reads versionCode/versionName, computes sha256 + size, and publishes the APK
as `wordgames-<versionCode>.apk` plus its `wordgames.json` manifest to the
server's releases directory over SSH, replacing the previous APK (D32). See
`deploy/README.md` → *Publishing a new version*. Publishing stays a local step (decision D24/A5) — there is no CI signing.

## The in-app update flow (Stage B4 / D17)

On launch the app calls `GET {SERVER_BASE_URL}/api/app/version` and compares
the server `version_code` with the installed `BuildConfig.VERSION_CODE`:

- **Newer release** → dialog ("Word Games {version} is available — download?")
  → download from `/releases/{file}` with a progress indicator → the download
  is verified against the manifest **sha256 with a real digest** (a mismatch
  rejects and deletes the file) → the system installer is offered the verified
  APK through a FileProvider `content://` URI.
- **No release yet (404)**, **rate-limited (429)**, up-to-date, or a failed
  check → **silent**: no dialog, no error. An update check never interrupts
  gameplay.
- Installing outside the store needs the "install unknown apps" permission;
  when it is missing the app shows plain guidance and a button to the system
  settings page (no dark patterns) and re-checks when the user returns.
- Downloads land in the app's cache directory (`cacheDir/downloads`) and are
  deleted when verification fails. A failed download offers a user-initiated
  retry — there is no automatic retry loop.

Server base URL: Gradle property `wordgames.serverBaseUrl` (committed default
is the `example.com` placeholder; the real value belongs in git-ignored local
config per the repo privacy rules).

## Tests

`.\gradlew.bat test` — unit tests only; no live network is ever touched.
Fakes sit exclusively at external boundaries (HTTP, WorkManager, clock,
package manager); parsers, Room, the game rules and the update logic run for
real (AGENTS.md D26).

Known platform note: androidx.core's FileProvider matches paths with a
hardcoded `/` separator, so the real end-to-end FileProvider URI test is
skipped on Windows (Robolectric) and runs on Linux; the manifest wiring, the
paths XML and the install-intent construction are covered on every platform,
and device-level verification happens in the Stage C2/D manual pass.