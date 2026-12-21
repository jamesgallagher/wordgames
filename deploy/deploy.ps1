#Requires -Version 7.0
<#
.SYNOPSIS
    Word Games deployment orchestrator (card DEPLOY-1b).

.DESCRIPTION
    Drives the Unraid box over SSH through deploy/unraid/remote-deploy.sh (the
    deploy script from card DEPLOY-1): invoked DIRECTLY over the maintainer's
    EXISTING SSH access — no restricted key, no Unraid ssh-config change
    (decision D46). Preflight gates, version bump, release build + signing
    checks, container update to the pinned server commit, APK publish, scrape,
    verification, an end-to-end pass through Cloudflare, the deploy-log row,
    and automatic rollback on any failure in steps 5-8.

    Runs from the repo root on the Windows build box (pwsh 7+):
        pwsh -File deploy\deploy.ps1                 full deploy
        pwsh -File deploy\deploy.ps1 -DryRun         run every check, change nothing
        pwsh -File deploy\deploy.ps1 -SkipVersionBump  deploy the current gradle version
        pwsh -File deploy\deploy.ps1 -Minor          bump the minor version segment

    Privacy (repo rules, AGENTS.md): the SSH target, the public URL and every
    deploy/.env.deploy value are NEVER printed or embedded in error text. ssh
    stderr is deliberately discarded (it can carry the hostname); git/gh errors
    are safe (the remote is the public github.com repo).

.NOTES
    Pure logic lives in deploy/deploy-lib.ps1 (dot-sourced below) so the server
    test suite can exercise it on any platform; this file keeps the
    orchestration, the external calls and ALL error handling.
#>
param(
    [switch]$DryRun,
    [switch]$SkipVersionBump,
    [switch]$Minor
)
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'deploy-lib.ps1')

$root = Split-Path $PSScriptRoot

# --- constants -------------------------------------------------------------------
# The release signing identity every APK must carry (decision D17 / Stage B4).
$SigningDn = 'CN=WordGames'
$SigningFingerprint = '29:76:5B:DF:3B:73:F9:69:CD:B3:35:35:D4:8E:8B:A7:BE:C6:D9:BF:62:F3:46:D5:E8:E4:19:39:AA:1B:7F:EE'
# The committed placeholder server URL (build.gradle.kts default). The string
# itself is the SANCTIONED placeholder form, not a private value.
$ServerUrlPlaceholder = 'wordgames.example.com'
# Where remote-deploy.sh lives on Unraid (one-time setup installs it there;
# decision D46). deploy.ps1 invokes it DIRECTLY — the verb travels in
# SSH_ORIGINAL_COMMAND, the script's dispatch is unchanged.
$RemoteDeployScript = '/mnt/user/appdata/wordgames/deploy/remote-deploy.sh'

# Required deploy/.env.deploy keys (decision D46): the SSH target and the
# public URL. WORDGAMES_SSH_KEY is OPTIONAL — blank/absent means ssh uses the
# maintainer's normal default key (BatchMode=yes still turns any prompt into a
# hard failure); when set it is used with -i + IdentitiesOnly as before.
# WORDGAMES_PUBLIC_URL is checked at env-load time (fail-closed) even though
# the spec places its use at step 8: a missing or placeholder URL discovered
# AFTER the container update would trigger a rollback for a configuration
# error, so it must fail before anything changes.
# WORDGAMES_CONTAINER is deliberately NOT required (review finding N3): the
# authoritative container name lives in remote-deploy.conf ON UNRAID (default
# "wordgames"); the build-box value is informational only and deploy.ps1 never
# uses it — requiring it would fail deploys over dead config.
$RequiredEnvKeys = @('WORDGAMES_SSH_TARGET', 'WORDGAMES_PUBLIC_URL')

# --- step tracking + failure reporting ---------------------------------------------
# $step is the step currently executing; every failure prints
# "DEPLOY FAILED at step N: <reason>" where <reason> is one of the messages
# thrown below — none of them can contain the target, the URL or env values.
$step = 0
$rollbackAvailable = $false
$prevRevision = $null      # image revision label running before the update
$prevDigest = $null
$prevImage = $null
$backupName = $null        # DB snapshot taken in step 4
$prevRelease = $null       # @{code;name;file;sha;apkPath} of the release before publish
$deployedCode = $null
$deployedName = $null
$apkPath = $null
$apkSha = $null
$serverSha = $null

function Fail-Deploy {
    param([int]$Step, [string]$Reason)
    Write-Output "DEPLOY FAILED at step ${Step}: $Reason"
    exit 1
}

# --- external-command helpers -------------------------------------------------------
# git / gh: stdout+stderr captured; non-zero exit throws with the captured text.
# Safe to surface: these commands never touch the SSH target or deploy secrets
# (the git remote is the public github.com repo).
function Invoke-Git {
    param([Parameter(Mandatory)][string[]]$Arguments)
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'   # native stderr must not throw records
    $out = & git @Arguments 2>&1
    $code = $LASTEXITCODE
    $ErrorActionPreference = $saved
    if ($code -ne 0) {
        $tail = ($out | Select-Object -Last 3) -join ' | '
        throw "git $($Arguments -join ' ') failed (exit $code): $tail"
    }
    return $out
}

# git diff --quiet seam (card DEPLOY-1 cycle 3, finding C). Unlike Invoke-Git,
# a NON-ZERO exit is NOT an error here: `git diff --quiet` exits 1 when the
# trees DIFFER (a perfectly normal answer) and >1 only when git itself failed.
# The raw exit code is returned and the decision lives in the pure
# Test-ServerImageFresh helper (deploy-lib.ps1), so a git error can never be
# counted as "no difference" and the stubbed git in tests can drive all three
# outcomes (0 / 1 / error).
function Invoke-GitDiffQuiet {
    param(
        [Parameter(Mandatory)][string]$Base,
        [Parameter(Mandatory)][string]$Rev,
        [Parameter(Mandatory)][string]$PathSpec
    )
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'   # native stderr must not throw records
    $null = & git diff --quiet $Base $Rev -- $PathSpec 2>&1
    $code = $LASTEXITCODE
    $ErrorActionPreference = $saved
    return $code
}

function Invoke-Gh {
    param([Parameter(Mandatory)][string[]]$Arguments)
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $out = & gh @Arguments 2>&1
    $code = $LASTEXITCODE
    $ErrorActionPreference = $saved
    if ($code -ne 0) {
        $tail = ($out | Select-Object -Last 3) -join ' | '
        throw "gh $($Arguments -join ' ') failed (exit $code): $tail"
    }
    return ($out | Out-String)
}

# ssh: ONE remote-deploy.sh verb per call, via System.Diagnostics.Process so the
# APK can be piped as RAW BYTES on stdin (step 6). The pwsh pipeline mangles
# binary; a process with a stdin stream does not.
#
# ssh's stderr is read but NEVER surfaced or thrown: connection error text can
# contain the target hostname (privacy rules). Only the verb name and the exit
# code reach any message.
#
# Invoke-SshRaw NEVER throws on a non-zero exit: it returns @{ ExitCode;
# StdOut } so the caller decides. That is deliberate (review finding N2):
# remote-deploy.sh's verify verb exits 1 when the day's state is not-ok, and a
# PRE-update probe must tolerate that (a morning whose scrape failed is exactly
# when you deploy a fix — steps 5/7 are what repair the day). Invoke-Ssh keeps
# the old throw-on-non-zero contract for every other call site.
function Invoke-SshRaw {
    param(
        [Parameter(Mandatory)][string]$Verb,
        [string[]]$VerbArgs = @(),
        [string]$StdinFile
    )
    # D46 gate: every verb/argument token must match [A-Za-z0-9._-]+ BEFORE
    # ssh is invoked — the remote command is wrapped in single quotes
    # (SSH_ORIGINAL_COMMAND='<verb> <args>' <script>), and a token containing a
    # quote or shell metacharacter could break out of that quoting. Real tokens
    # (shas, wordgames-<code>.apk, version digits/names, backup names, verbs)
    # all fit; anything else is refused here, at the ONE funnel every verb call
    # passes through. The offending token is deploy metadata (sha/name/version)
    # — never a target, URL or secret — so naming it in the message is safe.
    $unsafe = Get-UnsafeVerbToken -Verb $Verb -VerbArgs $VerbArgs
    if ($null -ne $unsafe) {
        throw "deploy verb '$Verb' refused: token '$unsafe' is not [A-Za-z0-9._-] — refusing to invoke ssh"
    }
    # D46 invocation form: ONE argv element. The remote shell parses the
    # SSH_ORIGINAL_COMMAND='...' prefix as an env assignment and runs the
    # installed script; the script's $SSH_ORIGINAL_COMMAND dispatch is
    # UNCHANGED (remote-deploy.sh is byte-identical to the DEPLOY-1 card).
    $command = "SSH_ORIGINAL_COMMAND='" + ((@($Verb) + $VerbArgs) -join ' ') + "' " + $RemoteDeployScript
    $argv = New-SshInvocation -Key $env:WORDGAMES_SSH_KEY -Target $env:WORDGAMES_SSH_TARGET -Command $command
    $psi = [System.Diagnostics.ProcessStartInfo]::new()
    # Resolve via PowerShell's command discovery (honours PATHEXT) so a stubbed
    # ssh.bat in tests is found exactly as a real ssh.exe would be. FIRST match
    # only: Get-Command can return BOTH the stub and the system ssh.exe, and
    # .Source on two results would member-enumerate into an invalid filename.
    $sshCommand = Get-Command ssh -CommandType Application -ErrorAction Stop | Select-Object -First 1
    $psi.FileName = $sshCommand.Source
    foreach ($a in $argv) { $psi.ArgumentList.Add($a) }
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    if ($StdinFile) { $psi.RedirectStandardInput = $true }
    $p = [System.Diagnostics.Process]::Start($psi)
    if ($StdinFile) {
        $fs = [System.IO.File]::OpenRead($StdinFile)
        try {
            $fs.CopyTo($p.StandardInput.BaseStream)
        } finally {
            $fs.Dispose()
            $p.StandardInput.Close()
        }
    }
    # No stdin redirect for non-publish verbs: $p.StandardInput is null there,
    # so there is deliberately nothing to close.
    $stdout = $p.StandardOutput.ReadToEnd()
    # Read (and discard) stderr AFTER stdout so a small stderr cannot deadlock
    # the pipe; the content never leaves this function.
    $null = $p.StandardError.ReadToEnd()
    $p.WaitForExit()
    return @{ ExitCode = $p.ExitCode; StdOut = $stdout }
}

function Invoke-Ssh {
    param(
        [Parameter(Mandatory)][string]$Verb,
        [string[]]$VerbArgs = @(),
        [string]$StdinFile
    )
    $result = Invoke-SshRaw -Verb $Verb -VerbArgs $VerbArgs -StdinFile $StdinFile
    if ($result.ExitCode -ne 0) {
        throw "ssh '$Verb' failed (exit $($result.ExitCode))"
    }
    return $result.StdOut
}

# Read-VerifyProbe — parse a verify-probe result (from Invoke-SshRaw) into JSON.
#
# Tolerant of EXIT CODES (review finding N2): the remote script ALWAYS prints
# the verify JSON before exiting 1 on a not-ok day, so "valid JSON + exit 1"
# parses normally — a morning whose scrape failed is exactly when you deploy a
# fix. NOT tolerant of EMPTY output (card DEPLOY-1 cycle 3, finding D): empty
# output (ssh non-zero with no stdout — a broken path, not a not-ok day) is
# indistinguishable from "no previous release" and would let a deploy proceed
# without its rollback capture, so it is a HARD FAILURE here. Only VALID JSON
# with version:null (a parsed 404-shaped response) means "first deploy / no
# previous release". Malformed output throws via ConvertFrom-Json — failing
# loudly there is correct.
function Read-VerifyProbe {
    param($Result)
    $text = $Result.StdOut.Trim()
    if (-not $text) {
        throw "verify probe produced no output (ssh exit $($Result.ExitCode)) — a not-ok day still prints the verify JSON; empty output means the probe never ran"
    }
    return ($text | ConvertFrom-Json)
}

# Native tool calls that must not throw on stderr under $ErrorActionPreference=Stop
# (gradlew, apksigner, aapt): capture everything, check the exit code, and throw
# a message WITHOUT the tool's stderr when that stderr could carry local paths
# or values (apksigner/aapt output is cert metadata only — safe to surface).
function Invoke-Native {
    param(
        [Parameter(Mandatory)][string]$File,
        [Parameter(Mandatory)][string[]]$Arguments,
        [switch]$SurfaceOutput
    )
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $out = & $File @Arguments 2>&1
    $code = $LASTEXITCODE
    $ErrorActionPreference = $saved
    if ($code -ne 0) {
        throw "$([System.IO.Path]::GetFileName($File)) failed (exit $code)"
    }
    if ($SurfaceOutput) { return ($out | Out-String) }
    return $null
}

# --- CI helpers ----------------------------------------------------------------------
# gh run list --json workflowName,status,conclusion for one commit.
function Get-CiRuns {
    param([Parameter(Mandatory)][string]$Sha)
    $json = Invoke-Gh @('run', 'list', '--commit', $Sha, '--json', 'workflowName,status,conclusion')
    return ($json | ConvertFrom-Json)
}

# Workflow names are matched loosely (lowercased, non-alphanumerics stripped) so
# both the workflow `name:` ("Server image") and file-style names ("server-image")
# compare equal.
function Normalize-WorkflowName {
    param([AllowNull()][string]$Name)
    if (-not $Name) { return '' }
    return ($Name -replace '[^A-Za-z0-9]', '').ToLowerInvariant()
}

function Test-CiGreen {
    param($Runs, [Parameter(Mandatory)][string[]]$RequiredNormalized)
    foreach ($name in $RequiredNormalized) {
        $hit = $Runs | Where-Object {
            (Normalize-WorkflowName $_.workflowName) -eq $name -and
            $_.status -eq 'completed' -and $_.conclusion -eq 'success'
        }
        if (-not $hit) { return $false }
    }
    return $true
}

# --- step 8 HTTP helper ----------------------------------------------------------------
# Every public-URL request goes through here. Invoke-RestMethod/Invoke-WebRequest
# exception text CONTAINS the URI, so the exception is swallowed and replaced
# with a message naming only the endpoint PATH (never the URL host).
#
# Status is read via -StatusCodeVariable (PS 7.x), NOT from the cmdlet's return
# value (review finding B2, class fix): Invoke-WebRequest -OutFile returns $null
# on PS 7.6, so a status inspected off the return value reads 0 and "throws HTTP
# 0" on a healthy 200. -StatusCodeVariable fills a variable reliably for every
# status, verified on pwsh 7.6.11 against 200/302/403 (HTML body included).
# Returns the int status; the body is irrelevant for these checks.
function Invoke-PublicGet {
    param(
        [Parameter(Mandatory)][string]$Url,
        [Parameter(Mandatory)][string]$Label
    )
    $status = $null
    try {
        $null = Invoke-RestMethod -Uri $Url -SkipHttpErrorCheck -TimeoutSec 60 -StatusCodeVariable 'status'
    } catch {
        throw "public end-to-end check failed for GET $Label"
    }
    return [int]$status
}

# Test-AdminBlocked — GET /admin must be blocked by Cloudflare Access: a 30x
# redirect to the login page or a 403. A 200 means the app's admin page is
# publicly reachable, which must never pass. The URL is never printed: the
# function only reports booleans/status codes.
function Test-AdminBlocked {
    param([Parameter(Mandatory)][string]$PublicUrl)
    $blocked = $false
    try {
        # -MaximumRedirection 0 + -SkipHttpErrorCheck + -StatusCodeVariable:
        # inspect the status instead of following the redirect to the Cloudflare
        # login page (B2 class fix — status read off the variable, never off a
        # possibly-$null return value).
        $status = $null
        $null = Invoke-RestMethod -Uri ($PublicUrl + '/admin') -MaximumRedirection 0 -SkipHttpErrorCheck -TimeoutSec 60 -StatusCodeVariable 'status'
        $blocked = [int]$status -in @(301, 302, 303, 307, 308, 403)
    } catch {
        # pwsh 7.x does NOT raise a "redirection"-worded exception here: with
        # $ErrorActionPreference=Stop, a 30x answer under -MaximumRedirection 0
        # throws InvalidOperationException ("Operation is not valid due to the
        # current state of the object.") — empirically reproduced on pwsh
        # 7.6.11 — BUT -StatusCodeVariable has ALREADY set $status to the 30x
        # code BEFORE the throw. So a captured 30x/403 status IS "blocked by
        # Cloudflare Access". NO captured status (connection refused, DNS
        # failure) is a real failure — an unknown outcome must never count as
        # blocked. The exception text may contain the URL, so it is never
        # surfaced.
        if ($status -in @(301, 302, 303, 307, 308, 403)) {
            $blocked = $true
        } else {
            throw 'public end-to-end check failed for GET /admin (no HTTP status received — the request never reached the server)'
        }
    }
    if (-not $blocked) {
        throw "GET /admin returned HTTP $status — /admin must be blocked (30x redirect or 403) by Cloudflare Access"
    }
    Write-Output '  GET /admin is blocked (redirect/403) — Cloudflare Access is in front'
    return $true
}

# --- rollback (step 9) ------------------------------------------------------------------
# Reached only when a step in 5..8 failed in a real (non-DryRun) run. Restores
# the previous image + DB snapshot, republishes the previous release when one
# existed (that is why step 4 captured it), verifies, and reports exactly what
# was restored. Never throws out of this function: a failed deploy must still
# end with a clear report.
function Invoke-Rollback {
    $report = @()
    try {
        if ($prevRevision -match '^[0-9a-f]{40}$' -and $backupName) {
            $out = Invoke-Ssh -Verb 'rollback' -VerbArgs @($prevRevision, $backupName)
            $report += "Rolled back the container to the previous image revision and restored the database from backup $backupName."
            if ($out -notmatch 'restored=') {
                $report += 'WARNING: the rollback reply did not confirm the restore.'
            }
        } else {
            $report += 'Image rollback not possible: the previous revision label or backup name was not captured. The DB backup is still on the server.'
        }

        if ($prevRelease) {
            if ($prevRelease.apkPath -and (Test-Path -LiteralPath $prevRelease.apkPath)) {
                $null = Invoke-Ssh -Verb 'publish' `
                    -VerbArgs @($prevRelease.file, $prevRelease.code, $prevRelease.name, $prevRelease.sha) `
                    -StdinFile $prevRelease.apkPath
                $report += "Republished the previous release: $($prevRelease.file) (manifest restored)."
            } else {
                $report += 'The previous release manifest was captured but its APK bytes are unavailable locally, so it was NOT republished.'
            }
        } else {
            $report += 'No previous release existed (this was the first publish), so there was nothing to republish.'
        }

        # Same-class fix (card DEPLOY-1 cycle 3, finding B): remote-deploy.sh's
        # verify verb EXITS 1 on a not-ok day, and the old Invoke-Ssh THREW
        # there — so a restore that WORKED was reported as "Rollback failed".
        # At this point the restore has already succeeded; a not-ok day is
        # informational (repairing the day is step 7's scrape job, not the
        # rollback's). Invoke-SshRaw never throws on the exit code; the report
        # line comes from the pure Format-RollbackVerifyLine helper.
        $report += Format-RollbackVerifyLine -ProbeResult (Invoke-SshRaw -Verb 'verify')
    } catch {
        $report += "Rollback failed: $($_.Exception.Message)"
        $report += 'The server may be in a mixed state — run the remote-deploy.sh verbs manually to recover.'
    }
    Write-Output '--- rollback report ---'
    foreach ($line in $report) { Write-Output $line }
    Write-Output '-----------------------'
}

# ======================================================================================
# Main flow
# ======================================================================================
try {
    # --- Step 1: preflight (env loading is part of preflight: fail before anything
    #     else, so a configuration error never triggers a rollback later) -----------
    $step = 1
    Write-Output 'Step 1: preflight'

    $envFile = Join-Path $PSScriptRoot '.env.deploy'
    if (-not (Test-Path -LiteralPath $envFile)) {
        throw 'deploy/.env.deploy is missing — copy deploy/.env.deploy.example to deploy/.env.deploy and fill in the real values.'
    }
    $envParsed = Read-DeployEnvFile -Path $envFile
    # Into the PROCESS environment only; values are never printed.
    foreach ($k in $envParsed.Keys) {
        Set-Item -Path "Env:$k" -Value $envParsed[$k]
    }
    $missing = Get-MissingEnvKeys -Env $envParsed -Required $RequiredEnvKeys
    if ($missing.Count -gt 0) {
        throw "deploy/.env.deploy is missing required keys: $($missing -join ', ')"
    }
    if (-not (Test-PublicUrl -Url $envParsed['WORDGAMES_PUBLIC_URL'])) {
        throw 'WORDGAMES_PUBLIC_URL still carries the placeholder — set the real public URL in deploy/.env.deploy (the value is never printed).'
    }

    # Branch must be main.
    $branch = (Invoke-Git @('rev-parse', '--abbrev-ref', 'HEAD') | Select-Object -Last 1).Trim()
    if ($branch -ne 'main') {
        throw "deploy must run on branch main (currently on '$branch')"
    }
    # Clean tree.
    $dirty = Invoke-Git @('status', '--porcelain')
    if ($dirty | Where-Object { $_ }) {
        throw 'the working tree is not clean — commit or stash everything before deploying'
    }
    # HEAD == origin/main.
    Invoke-Git @('fetch', 'origin', 'main') | Out-Null
    $headSha = (Invoke-Git @('rev-parse', 'HEAD') | Select-Object -Last 1).Trim()
    $originSha = (Invoke-Git @('rev-parse', 'origin/main') | Select-Object -Last 1).Trim()
    if ($headSha -ne $originSha) {
        throw 'HEAD is not origin/main — pull or push before deploying'
    }
    # CI green for HEAD: tests + privacy-check completed/success.
    $headRuns = Get-CiRuns -Sha $headSha
    if (-not (Test-CiGreen -Runs $headRuns -RequiredNormalized @('tests', 'privacycheck'))) {
        throw "CI is not green for HEAD ($headSha): 'tests' and 'privacy-check' must be completed/success"
    }
    # Server image tag (review finding N1): resolved from the NEWEST SUCCESSFUL
    # server-image run on main via gh — NOT from `git log -1 -- server`. The
    # workflow tags the image with the run's headSha, and for a MERGE-commit
    # push M those diverge: `git log -1 -- server` would name the branch tip
    # the merge brought in while CI tagged M, so the deploy would pin an image
    # tag that was never built (preflight would abort, and `docker pull :tag`
    # in step 5 would miss). The run's headSha IS the tag by construction;
    # step 5's revision-label check still proves the image exists and runs.
    # $serverSha is kept for step 5 and the dry-run report.
    $serverRuns = Invoke-Gh @('run', 'list', '--workflow', 'server-image.yml', '--branch', 'main', '--json', 'headSha,conclusion,status') | ConvertFrom-Json
    $serverSha = Resolve-DeployableServerSha -Runs $serverRuns
    if (-not $serverSha) {
        throw "no successful 'Server image' run on main (workflow server-image.yml) — cannot determine the image tag to deploy"
    }
    # Stale-image gate (card DEPLOY-1 cycle 3, finding C): the resolved tag must
    # COVER HEAD's server/ tree. Resolve-DeployableServerSha names the newest
    # SUCCESSFUL image build, which is an OLDER commit whenever HEAD touches
    # server/ and its image build is still running or failed — deploying that
    # tag would silently pin a stale server. `git diff --quiet` must come back
    # empty; a non-empty diff or a failing git command both FAIL preflight
    # (never "no difference" — see Invoke-GitDiffQuiet / Test-ServerImageFresh).
    $imageFresh = Test-ServerImageFresh `
        -DiffExitCode (Invoke-GitDiffQuiet -Base $serverSha -Rev $headSha -PathSpec 'server') `
        -ServerSha $serverSha -HeadSha $headSha
    if (-not $imageFresh.ok) {
        throw $imageFresh.reason
    }
    # .privacy-terms must exist — Test-Path ONLY, never read (it holds private terms).
    if (-not (Test-Path -LiteralPath (Join-Path $root '.privacy-terms'))) {
        throw '.privacy-terms is missing — the pre-push privacy hook cannot run without it'
    }
    # SSH liveness over the EXISTING key (D46): the installed script answers
    # ping with 'ok'. No restricted key and no ssh-config change — plain ssh
    # (default key, or WORDGAMES_SSH_KEY when set) running the script verb.
    $ping = (Invoke-Ssh -Verb 'ping').Trim()
    if ($ping -ne 'ok') {
        throw "ssh ping did not return 'ok' (got: '$ping') — check SSH access to the target (key, reachability, root login); see deploy/DEPLOY.md troubleshooting"
    }
    Write-Output "  preflight ok (HEAD $headSha, server image tag $serverSha)"

    # --- Step 2: version -----------------------------------------------------------
    $step = 2
    Write-Output 'Step 2: version'
    $gradleFile = Join-Path $root 'android\app\build.gradle.kts'
    if (-not (Test-Path -LiteralPath $gradleFile)) {
        throw 'android\app\build.gradle.kts is not present — cannot read or bump the version'
    }
    $gradle = Get-Content -LiteralPath $gradleFile -Raw
    $currentCode = [regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value
    $currentName = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
    if (-not $currentCode -or -not $currentName) {
        throw 'cannot read versionCode/versionName from android\app\build.gradle.kts'
    }

    if ($SkipVersionBump) {
        # Deploy the CURRENT gradle version; no bump commit, no tag, no CI wait.
        $deployedCode = [int]$currentCode
        $deployedName = $currentName
        Write-Output "  version bump skipped — deploying current $deployedName (versionCode $deployedCode)"
    } else {
        # Served versionCode from the verify JSON (.version is null on a first
        # deploy). Tolerant probe (review finding N2): verify exits 1 when the
        # day's state is not-ok — a morning whose scrape failed is exactly when
        # you deploy a fix — so this probe must NOT abort: it reads .version
        # only (Get-ServedVersionCode -> -1 when null/absent). The HARD verify
        # gate stays at step 7 (post-update) and step 8 (end-to-end).
        $verifyRes = Invoke-SshRaw -Verb 'verify'
        $servedCode = Get-ServedVersionCode -VerifyJson (Read-VerifyProbe -Result $verifyRes)
        if ($verifyRes.ExitCode -ne 0) {
            Write-Output "  note: verify reports not-ok (exit $($verifyRes.ExitCode)) — continuing; the hard gate is step 7/8"
        }
        $next = Get-NextVersion -CurrentCode ([int]$currentCode) -CurrentName $currentName -ServedCode $servedCode -Minor:$Minor
        $deployedCode = $next.code
        $deployedName = $next.name

        if ($DryRun) {
            # DryRun changes NOTHING: no rewrite, no commit, no tag, no push, no
            # CI wait — the computed version is reported at the end instead.
            Write-Output "  would bump to $deployedName (versionCode $deployedCode) — no commit/tag/push in dry run"
        } else {
            $newGradle = $gradle -replace 'versionCode\s*=\s*(\d+)', "versionCode = $deployedCode"
            $newGradle = $newGradle -replace 'versionName\s*=\s*"[^"]*"', "versionName = `"$deployedName`""
            Set-Content -LiteralPath $gradleFile -Value $newGradle -NoNewline -Encoding utf8NoBOM
            Invoke-Git @('add', 'android/app/build.gradle.kts') | Out-Null
            Invoke-Git @('commit', '-m', "Release $deployedName (versionCode $deployedCode)") | Out-Null
            Invoke-Git @('tag', "v$deployedName") | Out-Null
            # The pre-push privacy hook runs on every push — no bypass flag is
            # ever used (the repo privacy rules forbid it, AGENTS.md).
            Invoke-Git @('push', 'origin', 'main') | Out-Null
            Invoke-Git @('push', 'origin', "v$deployedName") | Out-Null
            $headSha = (Invoke-Git @('rev-parse', 'HEAD') | Select-Object -Last 1).Trim()
            # Wait for CI green on the bump commit: tests + privacy-check (the
            # bump touches android/ only, so no server-image run is expected).
            $deadline = (Get-Date).AddMinutes(30)
            while ($true) {
                $runs = Get-CiRuns -Sha $headSha
                if (Test-CiGreen -Runs $runs -RequiredNormalized @('tests', 'privacycheck')) {
                    break
                }
                if ((Get-Date) -gt $deadline) {
                    throw "CI did not go green within 30 minutes for the release commit $headSha"
                }
                Start-Sleep -Seconds 30
            }
            Write-Output "  bumped to $deployedName (versionCode $deployedCode), commit $headSha, CI green"
        }
    }

    # --- Step 3: build (DryRun: skipped entirely — no gradle in a dry run) ---------
    $step = 3
    if ($DryRun) {
        Write-Output 'Step 3: build — skipped in dry run'
    } else {
        Write-Output 'Step 3: build'
        Push-Location (Join-Path $root 'android')
        try {
            Invoke-Native -File '.\gradlew.bat' -Arguments @(':app:assembleRelease', '--quiet') | Out-Null
        } finally {
            Pop-Location
        }
        $built = Get-ChildItem (Join-Path $root 'android\app\build\outputs\apk\release') -Filter *.apk -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if (-not $built) {
            throw 'no APK found in android\app\build\outputs\apk\release after the build'
        }
        $apkPath = $built.FullName
        $apkSha = (Get-FileHash -LiteralPath $apkPath -Algorithm SHA256).Hash.ToLowerInvariant()

        # (a) apksigner — resolved WITHOUT reading local.properties (which holds
        # keystore passwords): ANDROID_HOME / ANDROID_SDK_ROOT first, then the
        # standard SDK location under LOCALAPPDATA. Newest build-tools version.
        $sdkRoot = $env:ANDROID_HOME
        if (-not $sdkRoot) { $sdkRoot = $env:ANDROID_SDK_ROOT }
        if (-not $sdkRoot) { $sdkRoot = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
        $buildTools = Join-Path $sdkRoot 'build-tools'
        if (-not (Test-Path -LiteralPath $buildTools)) {
            throw 'Android SDK build-tools not found — set ANDROID_HOME or ANDROID_SDK_ROOT, or install build-tools under %LOCALAPPDATA%\Android\Sdk'
        }
        $newestTools = Get-ChildItem -LiteralPath $buildTools -Directory |
            Sort-Object { [version]($_.Name -replace '[^0-9\.]', '') } -Descending |
            Select-Object -First 1
        if (-not $newestTools) {
            throw "no build-tools version directories under the SDK build-tools folder"
        }
        $apksigner = Join-Path $newestTools.FullName 'apksigner.bat'
        if (-not (Test-Path -LiteralPath $apksigner)) {
            throw "apksigner.bat not found under $($newestTools.Name) build-tools"
        }
        $certs = Invoke-Native -File $apksigner -Arguments @('verify', '--print-certs', $apkPath) -SurfaceOutput
        # Parse via the shared helper (review finding B1): build-tools 36.0.0
        # prints "Signer #1 certificate SHA-256 digest: <bare lowercase hex>" —
        # the old grep for "SHA-256 fingerprint:" matched NOTHING on that
        # output, so the fingerprint check could never pass. Parse-ApksignerCerts
        # accepts both label forms; Compare-SigningFingerprint normalises both
        # value forms (colon / no-colon) against the pinned colon-form constant.
        $certsParsed = Parse-ApksignerCerts -Output $certs
        if (-not $certsParsed.dn -or $certsParsed.dn -notmatch [regex]::Escape($SigningDn)) {
            throw "APK signing DN is not $SigningDn — the release key changed (decision D17)"
        }
        $fpResult = Compare-SigningFingerprint -Actual $certsParsed.fingerprint -Expected $SigningFingerprint
        if ($fpResult -ne 'match') {
            throw "APK signing certificate fingerprint is '$fpResult' — the release signing key is not the pinned one (decision D17)"
        }

        # (b) aapt/aapt2 badging: the APK's versionCode+versionName must equal
        # the pair step 2 computed (catches a stale/unsigned build variant).
        $aapt = $null
        foreach ($tool in @('aapt.exe', 'aapt2.exe')) {
            $candidate = Join-Path $newestTools.FullName $tool
            if (Test-Path -LiteralPath $candidate) { $aapt = $candidate; break }
        }
        if (-not $aapt) {
            throw 'aapt/aapt2 not found in build-tools — cannot verify the APK version'
        }
        $badging = Invoke-Native -File $aapt -Arguments @('dump', 'badging', $apkPath) -SurfaceOutput
        $verMatch = [regex]::Match($badging, "versionCode='(\d+)'\s+versionName='([^']+)'")
        if (-not $verMatch.Success -or
            [int]$verMatch.Groups[1].Value -ne $deployedCode -or
            $verMatch.Groups[2].Value -ne $deployedName) {
            throw 'APK badging versionCode/versionName do not match the expected release version'
        }

        # (c) BuildConfig server URL: BOOLEAN placeholder check on the GENERATED
        # file. The value is never read into any message — only yes/no.
        $buildConfig = Join-Path $root 'android\app\build\generated\source\buildConfig\release\io\github\jamesgallagher\wordgames\BuildConfig.java'
        if (-not (Test-Path -LiteralPath $buildConfig)) {
            throw 'generated BuildConfig.java not found — did the release build actually run?'
        }
        $bcContent = Get-Content -LiteralPath $buildConfig -Raw
        if (Test-BuildConfigPlaceholder -Content $bcContent -Placeholder $ServerUrlPlaceholder) {
            throw 'BuildConfig still carries the example.com placeholder — set the wordgames.serverBaseUrl gradle property'
        }
        Write-Output "  built $([System.IO.Path]::GetFileName($apkPath)) ($deployedName, versionCode $deployedCode), signing + version + BuildConfig checks ok"
    }

    # --- Step 4: capture state (DryRun: current-image + verify, NO backup) ----------
    $step = 4
    Write-Output 'Step 4: capture current state'
    $current = Invoke-Ssh -Verb 'current-image'
    # Split on \r?\n and trim: ssh output on Windows carries \r\n, and a stray \r
    # would poison the revision/digest values compared later.
    $currentLines = @($current -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    $prevImage = ($currentLines | Where-Object { $_ -match '^image=' } | Select-Object -First 1) -replace '^image=', ''
    $prevDigest = ($currentLines | Where-Object { $_ -match '^digest=' } | Select-Object -First 1) -replace '^digest=', ''
    $prevRevision = ($currentLines | Where-Object { $_ -match '^revision=' } | Select-Object -First 1) -replace '^revision=', ''
    Write-Output "  current image captured (digest $prevDigest, revision $prevRevision)"

    # The CURRENT published release, for rollback safety. remote-deploy.sh has
    # no file-fetch verb, so the manifest content comes from the verify JSON
    # (.version is exactly what /api/app/version serves from wordgames.json —
    # same fields), and the APK bytes come over the PUBLIC url's /releases/<file>
    # (the same path the in-app updater downloads from). Judgement call, flagged
    # in the card report: fetching the APK "over ssh" is impossible — the script
    # has no fetch verb (card DEPLOY-1a).
    #
    # Tolerant probe (same class as step 2, review finding N2): a not-ok day
    # still carries .version, and the capture must not abort a deploy that
    # step 7 is supposed to repair. The DryRun gate below still requires ok.
    $verifyJson = Read-VerifyProbe -Result (Invoke-SshRaw -Verb 'verify')
    if ($verifyJson -and $verifyJson.version) {
        $prevDir = Join-Path ([IO.Path]::GetTempPath()) ("wordgames-deploy-rollback-" + (Get-Date -Format 'yyyyMMddHHmmss'))
        New-Item -ItemType Directory -Force -Path $prevDir | Out-Null
        $prevApkPath = Join-Path $prevDir $verifyJson.version.file
        try {
            # B2 class fix: NO -SkipHttpErrorCheck and NO status inspection off
            # the return value — Invoke-WebRequest -OutFile returns $null on
            # PS 7.6, so the old "[int]$dl.StatusCode -ne 200" check read 0 and
            # threw "HTTP 0" on a healthy 200. Invoke-WebRequest throws on
            # 4xx/5xx by default, so "no throw" IS the success condition; the
            # sha256 cross-check below validates the content anyway.
            $null = Invoke-WebRequest -Uri ($env:WORDGAMES_PUBLIC_URL + '/releases/' + $verifyJson.version.file) -OutFile $prevApkPath -TimeoutSec 120
            $dlSha = (Get-FileHash -LiteralPath $prevApkPath -Algorithm SHA256).Hash.ToLowerInvariant()
            if ($dlSha -ne $verifyJson.version.sha256) {
                throw 'the currently published APK does not match its manifest sha256 — refusing to capture a corrupt rollback copy'
            }
        } catch {
            # The URL must not reach the message: Invoke-WebRequest errors carry
            # it. Only the URL-free sha256 message passes through; every other
            # download failure becomes a path-only message.
            if ($_.Exception.Message -match 'sha256') { throw $_.Exception.Message }
            throw "could not download the currently published APK for rollback capture (GET /releases/$($verifyJson.version.file))"
        }
        $prevRelease = @{
            code   = [string]$verifyJson.version.version_code
            name   = [string]$verifyJson.version.version_name
            file   = [string]$verifyJson.version.file
            sha    = [string]$verifyJson.version.sha256
            apkPath = $prevApkPath
        }
        Write-Output "  previous release captured: $($prevRelease.file) (manifest sha $($prevRelease.sha.Substring(0, 12))...)"
    } else {
        Write-Output '  no previous release published (first deploy) — nothing to capture for rollback'
    }

    if ($DryRun) {
        # backup WRITES on the server — skipped in dry run.
        Write-Output '  backup skipped in dry run'
    } else {
        $backupOut = Invoke-Ssh -Verb 'backup'
        # Invoke-Ssh returns ONE string; split it so '^' anchors each line. The
        # script prints "pruned old backup: ..." lines BEFORE "backup <name>"
        # once more than 10 backups exist (first seen deploying 0.4.8).
        $backupLine = ($backupOut -split '\r?\n') | Select-String -Pattern '^backup\s+(\S+)' | Select-Object -First 1
        if (-not $backupLine) {
            throw 'backup did not report a backup name'
        }
        $backupName = $backupLine.Matches[0].Groups[1].Value
        Write-Output "  backup taken: $backupName"
    }
    # DryRun's verify check: the day's state must be ok before we would deploy.
    if ($DryRun -and $verifyJson.ok -ne $true) {
        throw 'dry-run verify check failed: the server reports not-ok (health/puzzle_day/checks)'
    }

    if ($DryRun) {
        # --- Step 8 (read-only GETs only; steps 5-7 change the server) --------------
        $step = 8
        Write-Output 'Step 8: end-to-end checks through Cloudflare (read-only)'
        $publicUrl = $env:WORDGAMES_PUBLIC_URL
        $versionStatus = Invoke-PublicGet -Url ($publicUrl + '/api/app/version') -Label '/api/app/version'
        if ($versionStatus -ne 200) {
            throw "GET /api/app/version returned HTTP $versionStatus"
        }
        $gamesStatus = Invoke-PublicGet -Url ($publicUrl + '/api/games') -Label '/api/games'
        if ($gamesStatus -ne 200) {
            throw "GET /api/games returned HTTP $gamesStatus"
        }
        $adminBlocked = Test-AdminBlocked -PublicUrl $publicUrl
        Write-Output "  dry run passed all checks — nothing was changed"
        Write-Output "DRY RUN PASSED — would deploy $deployedName from $serverSha"
        exit 0
    }

    # --- Step 5: update the container to the pinned server image ---------------------
    $step = 5
    Write-Output 'Step 5: update container'
    $updateOut = Invoke-Ssh -Verb 'update' -VerbArgs @($serverSha)
    # One string from Invoke-Ssh: split so '^' anchors each line (see backup).
    $revLine = ($updateOut -split '\r?\n') | Select-String -Pattern '^revision=(\S+)' | Select-Object -First 1
    if (-not $revLine -or $revLine.Matches[0].Groups[1].Value -ne $serverSha) {
        throw 'update did not report the expected revision label'
    }
    # Health-only gate (card DEPLOY-1 cycle 3, finding B): step 5 proves the
    # CONTAINER UPDATE worked — the revision label above plus health.status ok.
    # Requiring the whole verify `ok` (every game's puzzle day matching today)
    # here would roll back a release that ADDS a game, or a deploy after a
    # failed scrape, BEFORE step 7's scrape-all could repair the day — and it
    # would defeat the N2 tolerance steps 2/4 carry. Invoke-SshRaw never throws
    # on exit 1 (verify exits 1 on a not-ok day but still prints the JSON); the
    # decision lives in the pure Test-PostUpdateHealth helper. The STRICT gate
    # (every game's today == puzzle_day + versionCode + sha256) stays at step 7.
    $postUpdate = Invoke-SshRaw -Verb 'verify'
    $health = Test-PostUpdateHealth -Result $postUpdate
    if (-not $health.ok) {
        throw $health.reason
    }
    Write-Output "  container now runs revision $serverSha and health is ok"

    # --- Step 6: publish the new APK (binary-safe, via stdin) -------------------------
    $step = 6
    Write-Output 'Step 6: publish APK'
    $publishFile = "wordgames-$deployedCode.apk"
    $publishOut = Invoke-Ssh -Verb 'publish' `
        -VerbArgs @($publishFile, [string]$deployedCode, $deployedName, $apkSha) `
        -StdinFile $apkPath
    if ($publishOut -notmatch 'published') {
        throw 'publish did not confirm the release'
    }
    Write-Output "  published $publishFile (versionCode $deployedCode)"

    # --- Step 7: scrape everything, then verify ---------------------------------------
    $step = 7
    Write-Output 'Step 7: scrape + verify'
    Invoke-Ssh -Verb 'scrape-all' | Write-Output
    $v = Invoke-Ssh -Verb 'verify' | ConvertFrom-Json
    if ($v.ok -ne $true) {
        throw 'verify reports not-ok after the scrape'
    }
    if (-not $v.puzzle_day) {
        throw 'verify: puzzle_day is null after the scrape'
    }
    foreach ($c in $v.checks) {
        if ($c.match -ne $true) {
            throw "verify: game '$($c.game)' does not match the puzzle day"
        }
    }
    if (-not $v.version) {
        throw 'verify: no published release after publish'
    }
    if ([int]$v.version.version_code -ne $deployedCode) {
        throw "verify: served versionCode $($v.version.version_code) is not the deployed $deployedCode"
    }
    if ($v.version.sha256 -ne $apkSha) {
        throw 'verify: served APK sha256 does not match the locally built APK'
    }
    Write-Output '  scrape done; verify ok on every game'

    # --- Step 8: end-to-end through Cloudflare ----------------------------------------
    $step = 8
    Write-Output 'Step 8: end-to-end checks through Cloudflare'
    $publicUrl = $env:WORDGAMES_PUBLIC_URL
    # Invoke-PublicGet returns the int status via -StatusCodeVariable (B2 class
    # fix — never a status inspected off a possibly-$null return value).
    $versionStatus = Invoke-PublicGet -Url ($publicUrl + '/api/app/version') -Label '/api/app/version'
    if ($versionStatus -ne 200) {
        throw "GET /api/app/version returned HTTP $versionStatus"
    }
    $gamesStatus = Invoke-PublicGet -Url ($publicUrl + '/api/games') -Label '/api/games'
    if ($gamesStatus -ne 200) {
        throw "GET /api/games returned HTTP $gamesStatus"
    }
    $e2eDir = Join-Path ([IO.Path]::GetTempPath()) ('wordgames-deploy-e2e-' + (Get-Date -Format 'yyyyMMddHHmmss'))
    New-Item -ItemType Directory -Force -Path $e2eDir | Out-Null
    $e2eApk = Join-Path $e2eDir $publishFile
    try {
        # B2 class fix (same as step 4): no -SkipHttpErrorCheck, no status off
        # the $null return value — Invoke-WebRequest throws on 4xx/5xx by
        # default, so "no throw" IS the success condition; the sha256 check
        # below validates the bytes anyway.
        $null = Invoke-WebRequest -Uri ($publicUrl + '/releases/' + $publishFile) -OutFile $e2eApk -TimeoutSec 300
    } catch {
        # Invoke-WebRequest error text carries the URL — name only the path.
        throw "could not download the published APK through the public URL (GET /releases/$publishFile)"
    }
    $e2eSha = (Get-FileHash -LiteralPath $e2eApk -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($e2eSha -ne $apkSha) {
        throw 'the APK served through the public URL does not match the published APK (sha256)'
    }
    Test-AdminBlocked -PublicUrl $publicUrl
    Write-Output '  end-to-end ok: version + games + APK download verified, /admin blocked by Cloudflare Access'

    # --- Step 10: deploy log ------------------------------------------------------------
    $step = 10
    Write-Output 'Step 10: deploy log'
    $deployMd = Join-Path $PSScriptRoot 'DEPLOY.md'
    if (-not (Test-Path -LiteralPath $deployMd)) {
        throw 'deploy/DEPLOY.md is missing — the docs card (DEPLOY-1c) creates it; this script does NOT create it. Run the docs card first.'
    }
    $mdLines = @(Get-Content -LiteralPath $deployMd)
    $sectionIdx = -1
    for ($i = 0; $i -lt $mdLines.Count; $i++) {
        if ($mdLines[$i] -match '^##\s+Deploy log') { $sectionIdx = $i; break }
    }
    if ($sectionIdx -lt 0) {
        throw 'deploy/DEPLOY.md has no "## Deploy log" section — the docs card (DEPLOY-1c) defines it'
    }
    # End of the section: the next '## ' heading, or end of file.
    $sectionEnd = $mdLines.Count
    for ($i = $sectionIdx + 1; $i -lt $mdLines.Count; $i++) {
        if ($mdLines[$i] -match '^##\s') { $sectionEnd = $i; break }
    }
    # Insert at the end of the section's content (skip trailing blank lines).
    $insertAt = $sectionEnd
    while ($insertAt -gt ($sectionIdx + 1) -and [string]::IsNullOrWhiteSpace($mdLines[$insertAt - 1])) {
        $insertAt--
    }
    # New image digest for the log row: re-read the running container (read-only).
    $newCurrent = Invoke-Ssh -Verb 'current-image'
    $newDigest = (@($newCurrent -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ -match '^digest=' }) | Select-Object -First 1) -replace '^digest=', ''
    $logLine = Format-DeployLogLine -Date (Get-Date -Format 'yyyy-MM-dd') -Version $deployedName -Commit $headSha -Digest $newDigest -Sha256 $apkSha
    $before = @(); if ($insertAt -gt 0) { $before = @($mdLines[0..($insertAt - 1)]) }
    $after = @(); if ($insertAt -lt $mdLines.Count) { $after = @($mdLines[$insertAt..($mdLines.Count - 1)]) }
    # N6: write with EXPLICIT LF newlines — Set-Content writes platform newlines
    # (CRLF on the Windows build box), and deploy/DEPLOY.md is NOT in
    # .gitattributes' eol=lf list, so a CRLF rewrite would churn every line of
    # the file in the deploy-log commit. Join-LfLines + WriteAllText emit
    # exactly the bytes given; DEPLOY.md ends with a single LF (which
    # Get-Content strips), so one trailing LF is re-added to stay byte-stable.
    $newContent = (Join-LfLines -Lines (@($before + @($logLine) + $after))) + "`n"
    [System.IO.File]::WriteAllText($deployMd, $newContent, [System.Text.UTF8Encoding]::new($false))
    Invoke-Git @('add', 'deploy/DEPLOY.md') | Out-Null
    Invoke-Git @('commit', '-m', "Deploy log: $deployedName (versionCode $deployedCode)") | Out-Null
    # The pre-push privacy hook runs on every push — no bypass flag is ever
    # used (the repo privacy rules forbid it, AGENTS.md).
    Invoke-Git @('push', 'origin', 'main') | Out-Null
    Write-Output "  deploy log updated for $deployedName"

    Write-Output "Deployed $deployedName. Open the app on your phone; it should offer the update."
} catch {
    $reason = $_.Exception.Message
    if ($step -ge 5 -and $step -le 8 -and -not $DryRun) {
        # A real change was made (update/publish/scrape): roll it back, report.
        Write-Output "DEPLOY FAILED at step ${step}: $reason"
        Invoke-Rollback
        exit 1
    }
    Fail-Deploy $step $reason
}