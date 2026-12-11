# Publishes the Word Games APK plus its wordgames.json manifest (D17, D32).
# The releases folder holds ONE APK, wordgames-<versionCode>.apk: each publish
# replaces it, and the server's /download page, /api/app/version and in-app
# updater all read wordgames.json. Raise versionCode and versionName in
# android\app\build.gradle.kts first. From the repo root, with pwsh:
#   pwsh -File deploy\publish-apk.ps1                       build with gradlew (Stage B) and publish to Unraid
#   pwsh -File deploy\publish-apk.ps1 -ApkPath <file>       publish an already-built APK (manual / Stage C2)
#   pwsh -File deploy\publish-apk.ps1 -To <folder>          copy to a local folder instead of the server
# The APK goes first, its manifest next and older APKs are removed last, so the
# page never offers a file that is not there yet. Remote mode needs the Unraid SSH target, which is
# deliberately never committed (repo privacy rules, AGENTS.md): pass -Ssh
# root@<host> on the command line, or set the WORDGAMES_SSH_TARGET environment
# variable in your local session. SshDir defaults to the releases volume.
param(
    [string]$ApkPath,
    [string]$To,
    [string]$VersionCode,
    [string]$VersionName,
    [string]$Ssh,
    [string]$SshDir = '/mnt/user/appdata/wordgames/releases'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot

function Resolve-Version([string]$code, [string]$name) {
    if ($code -and $name) { return @($code, $name) }
    # Stage B has not landed yet: fall back to the gradle build file when present.
    $gradleFile = Join-Path $root 'android\app\build.gradle.kts'
    if (Test-Path -LiteralPath $gradleFile) {
        $gradle = Get-Content -LiteralPath $gradleFile -Raw
        $gradleCode = [regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value
        $gradleName = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
        if (-not $code) { $code = $gradleCode }
        if (-not $name) { $name = $gradleName }
    }
    if (-not $code -or -not $name) {
        throw 'Cannot determine versionCode/versionName: pass -VersionCode and -VersionName, or run after Stage B lands (they are then read from android\app\build.gradle.kts).'
    }
    return @($code, $name)
}

if ($VersionCode -and $VersionCode -notmatch '^\d+$') {
    throw '-VersionCode must be a positive integer.'
}

# --- Resolve the APK ---------------------------------------------------------
if ($ApkPath) {
    if (-not (Test-Path -LiteralPath $ApkPath)) { throw "APK not found: $ApkPath" }
    $apk = (Resolve-Path -LiteralPath $ApkPath).Path
    $code, $name = Resolve-Version $VersionCode $VersionName
} else {
    $gradleFile = Join-Path $root 'android\app\build.gradle.kts'
    if (-not (Test-Path -LiteralPath $gradleFile)) {
        throw 'android\app\build.gradle.kts is not present - the Android app (Stage B) has not landed yet. Build the APK another way and pass -ApkPath <file>.'
    }
    # Fail fast on a missing version before a long build.
    $code, $name = Resolve-Version $VersionCode $VersionName
    Push-Location (Join-Path $root 'android')
    try { & .\gradlew.bat :app:assembleRelease --quiet } finally { Pop-Location }
    if ($LASTEXITCODE -ne 0) { throw 'The Android app did not build.' }
    $built = Get-ChildItem (Join-Path $root 'android\app\build\outputs\apk\release') -Filter *.apk -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (-not $built) { throw 'No APK found in android\app\build\outputs\apk\release after the build.' }
    $apk = $built.FullName
}

# One published APK, named by its build number (see app/releases.py).
$file = "wordgames-$code.apk"
$sha256 = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
$sizeBytes = (Get-Item -LiteralPath $apk).Length
$manifest = [ordered]@{
    versionCode = [int]$code
    versionName = $name
    file        = $file
    sha256      = $sha256
    sizeBytes   = $sizeBytes
}
$json = $manifest | ConvertTo-Json -Compress

# --- Publish: file first, manifest last ---------------------------------------
if ($To) {
    New-Item -ItemType Directory -Force -Path $To | Out-Null
    Copy-Item -LiteralPath $apk -Destination (Join-Path $To $file) -Force
    Write-Output "Copied $file to $To"
    $tmpManifest = Join-Path $To 'wordgames.json.new'
    [IO.File]::WriteAllText($tmpManifest, $json)
    Move-Item -LiteralPath $tmpManifest -Destination (Join-Path $To 'wordgames.json') -Force
    Write-Output 'Wrote manifest wordgames.json'
    Get-ChildItem -LiteralPath $To -Filter *.apk -File | Where-Object Name -ne $file | Remove-Item -Force
} else {
    # Remote target: -Ssh wins, else the WORDGAMES_SSH_TARGET env var (local
    # session only - never committed, per the repo privacy rules in AGENTS.md).
    $target = $Ssh
    if (-not $target) { $target = $env:WORDGAMES_SSH_TARGET }
    if (-not $target) {
        throw 'Remote mode needs the Unraid SSH target: pass -Ssh root@<host> or set the WORDGAMES_SSH_TARGET environment variable (kept locally; never committed).'
    }
    $tmpJson = Join-Path ([IO.Path]::GetTempPath()) 'wordgames-manifest.json'
    [IO.File]::WriteAllText($tmpJson, $json)
    & ssh $target "mkdir -p '$SshDir'"
    if ($LASTEXITCODE -ne 0) { throw 'Cannot reach the server over SSH.' }
    # Upload as .new then move, so re-publishing the same build never leaves
    # a half-copied APK where the manifest points.
    & scp -q $apk "${target}:$SshDir/$file.new"
    if ($LASTEXITCODE -ne 0) { throw "Copying $file failed." }
    & ssh $target "mv '$SshDir/$file.new' '$SshDir/$file'"
    if ($LASTEXITCODE -ne 0) { throw "Moving $file into place failed." }
    # Manifest lands atomically: upload as .new, then move over the live manifest.
    & scp -q $tmpJson "${target}:$SshDir/wordgames.json.new"
    if ($LASTEXITCODE -ne 0) { throw 'Uploading the manifest failed.' }
    & ssh $target "mv '$SshDir/wordgames.json.new' '$SshDir/wordgames.json'"
    if ($LASTEXITCODE -ne 0) { throw 'Publishing the manifest failed.' }
    # Only the published APK stays: remove older ones.
    & ssh $target "find '$SshDir' -maxdepth 1 -type f -name '*.apk' ! -name '$file' -delete"
    if ($LASTEXITCODE -ne 0) { Write-Warning 'Published, but removing older APKs failed.' }
    Write-Output "Published $($name) ($code): $file, $sizeBytes bytes"
}
