# deploy-lib.ps1 — PURE helper functions for deploy/deploy.ps1 (card DEPLOY-1b).
#
# WHY this file exists: every piece of deploy logic that can be decided without
# touching the machine (version maths, signing-fingerprint comparison, BuildConfig
# placeholder detection, env-file parsing, ssh argument construction, deploy-log
# line formatting) lives here as a function with NO side effects, so the server
# test suite can exercise it on any platform with plain pwsh — no SSH, no git,
# no gradle. deploy.ps1 dot-sources this file and keeps ALL orchestration (git,
# gh, ssh, gradle, HTTP, rollback, error handling) to itself.
#
# RULE for this file: only function definitions at the top level. Any statement
# that runs at dot-source time (setting env vars, writing files, calling
# external commands) would break the "pure, testable anywhere" contract and is
# checked for by server/tests/test_deploy_ps1.py via an AST walk.

# Get-NextVersion — the versionCode/versionName pair the next release must carry.
#
# versionCode rule (card DEPLOY-1b step 2): new code = max(served+1, current+1).
# The served code comes from the live server (/api/app/version via the verify
# verb); taking the max keeps versionCode monotonic even when the server already
# publishes a build NEWER than this checkout (in-app updater continuity, D17).
# versionName: patch bump by default (0.4.0 -> 0.4.1); -Minor bumps the minor
# segment and zeroes the patch (0.4.0 -> 0.5.0).
#
# -ServedCode: the versionCode the server currently serves, or -1 when there is
# no published release yet (verify JSON .version is null on a first deploy).
function Get-NextVersion {
    param(
        [Parameter(Mandatory)][int]$CurrentCode,
        [Parameter(Mandatory)][string]$CurrentName,
        [int]$ServedCode = -1,
        [switch]$Minor
    )

    $code = $CurrentCode + 1
    if ($ServedCode -ge 0 -and ($ServedCode + 1) -gt $code) {
        $code = $ServedCode + 1
    }

    $parts = $CurrentName.Split('.')
    if ($parts.Count -lt 2) {
        throw "versionName '$CurrentName' is not a dotted X.Y[.Z] version"
    }
    # Pad a two-segment name to three so the patch bump always has a slot.
    if ($parts.Count -eq 2) { $parts += '0' }
    foreach ($p in $parts[0..2]) {
        if ($p -notmatch '^\d+$') {
            throw "versionName '$CurrentName' is not a dotted numeric version"
        }
    }

    if ($Minor) {
        $name = '{0}.{1}.0' -f [int]$parts[0], ([int]$parts[1] + 1)
    } else {
        $name = '{0}.{1}.{2}' -f [int]$parts[0], [int]$parts[1], ([int]$parts[2] + 1)
    }
    return @{ code = $code; name = $name }
}

# Compare-SigningFingerprint — one of 'match' | 'mismatch' | 'missing'.
#
# Every release APK must carry the SAME signing certificate (decision D17: the
# in-app updater compares versionCode continuity, and a different key would
# break updates). apksigner prints the certificate's SHA-256 fingerprint; we
# compare it against the pinned constant. 'missing' covers an APK apksigner
# cannot fingerprint at all (unsigned / unreadable cert) — treated as a failure,
# never as a pass.
#
# BOTH sides are normalised before comparing (colons AND whitespace stripped,
# case-insensitive): apksigner's output form differs between build-tools
# versions — older ones print a colon-separated "29:76:5B:..." fingerprint,
# build-tools 36.0.0 prints a bare lowercase-hex "certificate SHA-256 digest:
# 29765bdf..." — while the pinned constant in deploy.ps1 stays colon-form.
# The value is the same certificate either way, so the comparison must accept
# either form (review finding B1: the old colon-only comparison could never
# match the real 36.0.0 output).
function Compare-SigningFingerprint {
    param(
        [AllowNull()][string]$Actual,
        [Parameter(Mandatory)][string]$Expected
    )
    if ([string]::IsNullOrWhiteSpace($Actual)) {
        return 'missing'
    }
    $a = $Actual -replace '[\s:]', ''
    $e = $Expected -replace '[\s:]', ''
    if ($a.Equals($e, [StringComparison]::OrdinalIgnoreCase)) {
        return 'match'
    }
    return 'mismatch'
}

# Parse-ApksignerCerts — extract the signer DN + SHA-256 digest/fingerprint
# from `apksigner verify --print-certs` output. Returns @{ dn; fingerprint }
# with $null members when a line is absent.
#
# WHY a parser instead of a grep in the orchestrator: apksigner's LABEL TEXT
# varies across build-tools versions. Real build-tools 36.0.0 output (verified
# against this repo's release APK, review finding B1):
#     Signer #1 certificate DN: CN=WordGames
#     Signer #1 certificate SHA-256 digest: 29765bdf3b73f969...aa1b7fee
# (bare lowercase hex, NO colons). Older versions printed
#     Signer #1 certificate SHA-256 fingerprint: 29:76:5B:...
# Both label forms and both value forms are accepted here; Compare-Signing-
# Fingerprint normalises the value forms, so the pinned colon-form constant
# keeps working. Returns nulls (never throws) so the caller decides.
function Parse-ApksignerCerts {
    param(
        [AllowNull()][string]$Output
    )
    $dn = $null
    $fp = $null
    if (-not [string]::IsNullOrWhiteSpace($Output)) {
        foreach ($line in ($Output -split "`r?`n")) {
            if (-not $dn) {
                $m = [regex]::Match($line, 'certificate DN:\s*(.+?)\s*$')
                if ($m.Success) { $dn = $m.Groups[1].Value }
            }
            if (-not $fp) {
                $m = [regex]::Match($line, 'SHA-256 (?:digest|fingerprint):\s*(.+?)\s*$')
                if ($m.Success) { $fp = $m.Groups[1].Value }
            }
        }
    }
    return @{ dn = $dn; fingerprint = $fp }
}

# Test-BuildConfigPlaceholder — BOOLEAN: does the generated BuildConfig.java
# still carry the committed example.com placeholder for SERVER_BASE_URL?
#
# WHY boolean and never the value: BuildConfig.java embeds the server URL, and
# the REAL url is private (repo privacy rules). The function may only answer
# yes/no — deploy.ps1 turns "yes" into a fixed failure message that names the
# gradle property to set, never the value.
#
# Fail-closed: a missing SERVER_BASE_URL field counts as "placeholder present"
# — if the field is not there, we cannot prove the real URL made it in, so the
# build must not ship.
function Test-BuildConfigPlaceholder {
    param(
        [AllowNull()][string]$Content,
        [string]$Placeholder = 'wordgames.example.com'
    )
    if ([string]::IsNullOrWhiteSpace($Content)) {
        return $true
    }
    $m = [regex]::Match($Content, 'SERVER_BASE_URL\s*=\s*"([^"]*)"')
    if (-not $m.Success) {
        return $true
    }
    return $m.Groups[1].Value.Contains($Placeholder)
}

# Read-DeployEnvFile — parse a KEY=VALUE env file (deploy/.env.deploy contract,
# see deploy/.env.deploy.example) into a hashtable. Blank lines and '#' comment
# lines are skipped; values are whitespace-trimmed but otherwise verbatim.
#
# Privacy: a malformed line throws with the LINE NUMBER ONLY — never the line
# content — because a malformed line could carry a value (the SSH target, a key
# path) that must not reach any output.
function Read-DeployEnvFile {
    param(
        [Parameter(Mandatory)][string]$Path
    )
    if (-not (Test-Path -LiteralPath $Path)) {
        throw "env file not found: $Path"
    }
    $result = @{}
    $lineNo = 0
    foreach ($line in Get-Content -LiteralPath $Path) {
        $lineNo++
        $t = $line.Trim()
        if (-not $t -or $t.StartsWith('#')) {
            continue
        }
        $m = [regex]::Match($t, '^([A-Za-z_][A-Za-z0-9_]*)=(.*)$')
        if (-not $m.Success) {
            throw "deploy env file line ${lineNo}: expected KEY=VALUE (line content is never echoed)"
        }
        $result[$m.Groups[1].Value] = $m.Groups[2].Value.Trim()
    }
    return $result
}

# Get-MissingEnvKeys — the required keys that are absent or blank. Returns an
# array (possibly empty); callers throw with the KEY NAMES only — key names are
# not secrets, values are.
function Get-MissingEnvKeys {
    param(
        [Parameter(Mandatory)][hashtable]$Env,
        [Parameter(Mandatory)][string[]]$Required
    )
    $missing = @()
    foreach ($k in $Required) {
        if (-not $Env.ContainsKey($k) -or [string]::IsNullOrWhiteSpace($Env[$k])) {
            $missing += $k
        }
    }
    return ,$missing
}

# Test-PublicUrl — BOOLEAN: is this URL safe to deploy against? False when the
# URL is blank or still carries the example.com placeholder (the committed
# default in build.gradle.kts / .env.deploy.example). A placeholder URL would
# send the end-to-end checks (and the phone's update flow) at a domain that is
# not the real Cloudflare tunnel hostname.
function Test-PublicUrl {
    param(
        [AllowNull()][string]$Url
    )
    if ([string]::IsNullOrWhiteSpace($Url)) {
        return $false
    }
    return -not ($Url -like '*example.com*')
}

# Get-UnsafeVerbToken — the FIRST verb/argument token that is NOT safe to place
# inside the remote single-quoted SSH_ORIGINAL_COMMAND value, or $null when
# every token is safe (decision D46).
#
# WHY this gate exists: deploy.ps1 invokes the installed script with
#   ssh <target> "SSH_ORIGINAL_COMMAND='<verb> <args>' <script path>"
# as ONE argv element. The remote shell word-splits the env var's value, so a
# token containing a single quote, space, ';', '$', '&', '|', '/' or any other
# shell metacharacter could break out of the remote quoting and inject a
# command. Every token the deploy ever passes (commit shas, wordgames-<code>.apk,
# versionCode digits, versionName like 0.4.0, backup names, the verbs
# current-image/scrape-all) matches [A-Za-z0-9._-]+, so the gate only rejects
# the impossible — and it fails closed BEFORE ssh is ever invoked. deploy.ps1
# wires this into Invoke-SshRaw, the ONE funnel every verb call passes through.
function Get-UnsafeVerbToken {
    param(
        [Parameter(Mandatory)][string]$Verb,
        [string[]]$VerbArgs = @()
    )
    foreach ($token in (@($Verb) + @($VerbArgs))) {
        # [string] coercion: a $null token must count as UNSAFE (empty string
        # fails the 1+ char rule), never slip through as "no offending token".
        $t = [string]$token
        if ($t -notmatch '^[A-Za-z0-9._-]+$') {
            return $t
        }
    }
    return $null
}

# New-SshInvocation — the ssh argv for one remote-deploy.sh verb call (D46).
#
#   with key set:    ssh -o BatchMode=yes -o IdentitiesOnly=yes -i <key> <target> <command>
#   key blank/absent: ssh -o BatchMode=yes <target> <command>
#
# WORDGAMES_SSH_KEY is OPTIONAL (decision D46): blank/absent omits BOTH -i and
# -o IdentitiesOnly=yes so ssh uses the maintainer's normal default key. When
# set, the key is used as before and IdentitiesOnly stays load-bearing —
# without it ssh may silently try the agent's other keys and the deploy would
# run as a different identity than intended. BatchMode=yes is ALWAYS kept: any
# password/host-key prompt must be a hard failure instead of a hang (the deploy
# runs unattended). <command> is the ONE argv element the caller builds (see
# Invoke-SshRaw in deploy.ps1: the SSH_ORIGINAL_COMMAND='<verb> <args>' <script>
# form); remote-deploy.sh's dispatch reads it from $SSH_ORIGINAL_COMMAND and is
# unchanged.
function New-SshInvocation {
    param(
        [AllowNull()][string]$Key,
        [Parameter(Mandatory)][string]$Target,
        [Parameter(Mandatory)][string]$Command
    )
    $argv = @('-o', 'BatchMode=yes')
    if (-not [string]::IsNullOrWhiteSpace($Key)) {
        $argv += @('-o', 'IdentitiesOnly=yes', '-i', $Key)
    }
    $argv += @($Target, $Command)
    return ,$argv
}

# Format-DeployLogLine — one row of the "## Deploy log" table in deploy/DEPLOY.md:
#
#   | date | version | commit | image digest | apk sha256 |
#
# WHY these five columns and no others: the log must prove WHAT was deployed
# (version, the server commit it pins, the image digest that ran, the APK bytes
# published) WITHOUT carrying any private address — no IP, no domain, no
# hostname can enter the row from these inputs (date/version/sha values only),
# which is what keeps the committed DEPLOY.md clean under the privacy rules.
function Format-DeployLogLine {
    param(
        [Parameter(Mandatory)][string]$Date,
        [Parameter(Mandatory)][string]$Version,
        [Parameter(Mandatory)][string]$Commit,
        [Parameter(Mandatory)][string]$Digest,
        [Parameter(Mandatory)][string]$Sha256
    )
    return "| $Date | $Version | $Commit | $Digest | $Sha256 |"
}

# Join-LfLines — join lines with EXPLICIT LF newlines, no trailing newline.
#
# WHY: deploy.ps1 step 10 rewrites deploy/DEPLOY.md on every real deploy.
# Set-Content writes PLATFORM newlines (CRLF on the Windows build box), and
# DEPLOY.md is NOT in .gitattributes' eol=lf list — a CRLF rewrite would churn
# every line of the file in the deploy-log commit (review finding N6). The
# caller joins with this and writes via [IO.File]::WriteAllText, which emits
# exactly the bytes given.
function Join-LfLines {
    param(
        [AllowNull()][string[]]$Lines
    )
    if (-not $Lines -or $Lines.Count -eq 0) {
        return ''
    }
    return ($Lines -join "`n")
}

# Resolve-DeployableServerSha — the headSha of the NEWEST successful
# server-image run, or $null when no run succeeded.
#
# WHY gh-runs and not `git log -1 -- server` (review finding N1): the server-
# image workflow tags the image with the RUN's headSha. For a fast-forward or
# squash merge those coincide, but for a MERGE-commit push M, `git log -1 --
# server` names the branch tip the merge brought in while CI tagged M — the
# deploy would then pin an image tag that was never built. `gh run list
# --workflow server-image.yml --branch main` lists runs NEWEST-FIRST, so the
# first completed/success run IS the image the registry holds by construction.
# $Runs: the parsed JSON array from that gh invocation (headSha/status/
# conclusion fields); an empty/missing list yields $null (the caller throws).
function Resolve-DeployableServerSha {
    param($Runs)
    foreach ($run in @($Runs)) {
        if ($null -eq $run) { continue }
        if ($run.status -eq 'completed' -and $run.conclusion -eq 'success' -and $run.headSha) {
            return $run.headSha
        }
    }
    return $null
}

# Get-ServedVersionCode — the versionCode the server currently serves, or -1
# when there is no published release (verify JSON .version null/absent) or the
# probe returned nothing parseable.
#
# WHY a helper (review finding N2): step 2 must read the served code WITHOUT
# aborting on a not-ok server — a morning whose scrape failed is exactly when
# you deploy a fix, and verify exits 1 in that case. The tolerant parse lives
# here so both platforms test it as a pure function. $VerifyJson: the parsed
# verify JSON (PSCustomObject/hashtable) or $null.
function Get-ServedVersionCode {
    param($VerifyJson)
    if ($null -eq $VerifyJson) {
        return -1
    }
    $version = $VerifyJson.version
    if ($null -eq $version) {
        return -1
    }
    $code = $version.version_code
    if ($null -eq $code) {
        return -1
    }
    return [int]$code
}

# Test-PostUpdateHealth — step 5's gate (card DEPLOY-1 cycle 3, finding B):
# @{ ok; reason } from a post-update verify probe (@{ ExitCode; StdOut }, as
# Invoke-SshRaw returns).
#
# WHY health-only: step 5 must prove the CONTAINER UPDATE itself worked —
# health.status == "ok" — and nothing more. Requiring the whole verify `ok`
# (every game's puzzle day matching today) here would roll back a release that
# ADDS a game, or a deploy after a failed scrape, BEFORE step 7's scrape-all
# could repair the day — and it would defeat the N2 tolerance that steps 2/4
# already carry. The strict per-game gate stays at step 7.
#
# WHY the ssh EXIT CODE is ignored: remote-deploy.sh's verify verb exits 1 on a
# not-ok day but ALWAYS prints the JSON first (N2), and health can be ok on
# such a day — the exit code says nothing about the container's health.
#
# WHY empty/malformed output FAILS (finding D): an empty probe (ssh non-zero,
# no stdout) is indistinguishable from "no server answered" — it must never be
# mistaken for a healthy update. Only parsed JSON with health.status ok passes.
function Test-PostUpdateHealth {
    param($Result)
    $text = ''
    if ($Result -and $Result.StdOut) { $text = $Result.StdOut.Trim() }
    if (-not $text) {
        $exit = ''
        if ($Result) { $exit = " (ssh exit $($Result.ExitCode))" }
        return @{
            ok     = $false
            reason = "post-update verify probe produced no output$exit — cannot prove the updated container is healthy"
        }
    }
    try {
        $json = $text | ConvertFrom-Json
    } catch {
        return @{
            ok     = $false
            reason = 'post-update verify probe is not valid JSON — cannot prove the updated container is healthy'
        }
    }
    $status = $null
    if ($json.health) { $status = $json.health.status }
    if ($status -ne 'ok') {
        return @{
            ok     = $false
            reason = "post-update verify: health status is '$status' (expected 'ok')"
        }
    }
    return @{ ok = $true; reason = '' }
}

# Format-RollbackVerifyLine — the rollback report's post-rollback verify line
# (card DEPLOY-1 cycle 3, finding B, same-class fix): @{ } -> the report line.
#
# WHY the restore verdict is separated from the verify verdict: the rollback
# has ALREADY restored the previous image + DB snapshot by the time verify
# runs, and remote-deploy.sh's verify verb exits 1 on a not-ok day — the old
# Invoke-Ssh THREW there, so a successful restore was reported as "Rollback
# failed". After a rollback a not-ok day is INFORMATIONAL (repairing the day
# is step 7's scrape job, not the rollback's). So: ok -> "verify: ok.";
# anything else (not-ok JSON, empty probe, malformed output) -> "restored, but
# verify is NOT ok" — the restore stands, the not-ok day is flagged for
# investigation. The probe's exit code is ignored for the same N2 reason as
# Test-PostUpdateHealth.
function Format-RollbackVerifyLine {
    param($ProbeResult)
    $json = $null
    if ($ProbeResult -and $ProbeResult.StdOut -and $ProbeResult.StdOut.Trim()) {
        try {
            $json = $ProbeResult.StdOut.Trim() | ConvertFrom-Json
        } catch {
            $json = $null   # unusable probe output: same informational line
        }
    }
    if ($json -and $json.ok -eq $true) {
        return 'Post-rollback verify: ok.'
    }
    return 'The rollback restored the previous image and database, but the post-rollback verify is NOT ok — investigate before retrying.'
}

# Test-ServerImageFresh — the preflight stale-image gate (card DEPLOY-1 cycle 3,
# finding C): @{ ok; reason } from `git diff --quiet <serverSha> HEAD -- server`'s
# EXIT CODE.
#
# WHY exit-code semantics matter: git diff --quiet exits 0 when the server/
# trees are IDENTICAL, 1 when they DIFFER (a perfectly normal answer, NOT an
# error), and anything else when git itself failed (bad object, corrupt repo).
# A git error must NEVER be counted as "no difference" — an unproven image is
# a failed image (fail closed, like the rest of preflight).
#
# WHY this gate exists: Resolve-DeployableServerSha names the newest SUCCESSFUL
# server-image run, which is an OLDER commit whenever HEAD touches server/ and
# its image build is still running or failed. Deploying that older tag would
# silently ship a stale server; the diff proves the tag covers HEAD's server/
# tree before anything changes. The reason names BOTH shas so the operator
# sees exactly which commit's image is missing.
function Test-ServerImageFresh {
    param(
        [Parameter(Mandatory)][int]$DiffExitCode,
        [Parameter(Mandatory)][string]$ServerSha,
        [Parameter(Mandatory)][string]$HeadSha
    )
    if ($DiffExitCode -eq 0) {
        return @{ ok = $true; reason = '' }
    }
    if ($DiffExitCode -eq 1) {
        return @{
            ok     = $false
            reason = "server image for HEAD is not built yet or failed: server/ differs between $ServerSha (the deployable image tag) and HEAD $HeadSha"
        }
    }
    return @{
        ok     = $false
        reason = "git diff --quiet $ServerSha HEAD -- server failed (exit $DiffExitCode) — cannot prove the server image covers HEAD"
    }
}
