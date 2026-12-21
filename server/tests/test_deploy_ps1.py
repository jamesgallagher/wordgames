"""``deploy/deploy.ps1`` + ``deploy/deploy-lib.ps1`` tests (card DEPLOY-1b).

Three layers, mirroring ``test_publish_apk.py``:

1. PURE-FUNCTION tests — ``deploy/deploy-lib.ps1`` holds the decision logic
   (version bump, signing-fingerprint comparison, BuildConfig placeholder
   detection, env-file parsing, ssh argument construction, deploy-log line
   formatting) as side-effect-free functions, so they are exercised here with
   plain pwsh on BOTH platforms. No git, no gh, no ssh, no network.

2. STATIC checks — the committed scripts carry no private address (no RFC1918
   LAN prefix, no domain beyond the sanctioned ``example.com`` placeholder
   form), reference the ``WORDGAMES_*`` env contract, never bypass the pre-push
   privacy hook, and pin the release signing fingerprint.
   ``deploy-lib.ps1`` must contain ONLY function definitions at the top level
   (AST walk) so dot-sourcing it can never have side effects.

3. ``-DryRun`` EXECUTION test, gated ``sys.platform == "win32"`` (deploy runs
   from a Windows build box by design, D24/C2): a BYTE-IDENTICAL temp-tree copy
   of the scripts, with ``git``/``gh``/``ssh`` stubbed as ``.bat`` shims in a
   stub dir prepended to PATH — the shims mock the EXTERNAL boundaries only
   (allowed under D26; the deploy logic under test is the real script bytes).
   The stub call log must show NO mutating verb (update/publish/backup/
   scrape-all/rollback): a dry run checks everything and changes nothing. A
   loopback HTTP server stands in for Cloudflare for the step-8 read-only GETs,
   so the test never touches the live network.
"""

from __future__ import annotations

import hashlib
import http.server
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parents[2]
DEPLOY_DIR = REPO_ROOT / "deploy"
SCRIPT_SOURCE = DEPLOY_DIR / "deploy.ps1"
LIB_SOURCE = DEPLOY_DIR / "deploy-lib.ps1"

# Sanctioned placeholders only (AGENTS.md privacy rules): 192.0.2.x for IPs,
# example.com for domains, loopback for the local test server.
FAKE_SSH_TARGET = "root@192.0.2.10"
FAKE_PUBLIC_URL_PLACEHOLDER = "https://app.example.com"
TEST_SHA = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4"
TEST_DIGEST = "deadbeef" * 8  # 64 hex chars
TEST_APK_SHA = hashlib.sha256(b"fake apk bytes for the dry-run test").hexdigest()

# The PREVIOUS release the loopback server serves at /releases/wordgames-3.apk
# (N5): step 4 of the dry run downloads it and cross-checks its sha256 against
# the verify JSON's .version.sha256 — the bytes and the claimed sha must agree,
# or the run fails. The old VERIFY_JSON carried version:null, so this download
# path never ran in the dry-run test — which is how B2 (the -OutFile status
# check) stayed hidden.
PREVIOUS_APK_BYTES = b"previous published apk bytes for the dry-run test"
PREVIOUS_APK_SHA = hashlib.sha256(PREVIOUS_APK_BYTES).hexdigest()
PREVIOUS_VERSION = {
    "version_code": 3,
    "version_name": "0.3.0",
    "file": "wordgames-3.apk",
    "sha256": PREVIOUS_APK_SHA,
    "size_bytes": len(PREVIOUS_APK_BYTES),
}

# The canned verify JSON the ssh stub returns: a healthy server WITH a
# published release (version_code 3), so the dry run exercises the full check
# path INCLUDING the step-4 previous-release download + sha cross-check (N5).
VERIFY_JSON = json.dumps(
    {
        "health": {"status": "ok", "version": "1.0.0"},
        "version": PREVIOUS_VERSION,
        "games": [
            {"key": "connections", "available": True,
             "endpoints": {"puzzle": "/svc/connections/v2/{date}.json"}},
            {"key": "wordle", "available": True,
             "endpoints": {"puzzle": "/svc/wordle/v2/{date}.json"}},
            {"key": "strands", "available": True,
             "endpoints": {"puzzle": "/svc/strands/v2/{date}.json"}},
        ],
        "puzzle_day": "2026-12-13",
        "checks": [
            {"game": "connections", "path": "/svc/connections/v2/2026-12-13.json",
             "today": "2026-12-13", "match": True},
            {"game": "wordle", "path": "/svc/wordle/v2/2026-12-13.json",
             "today": "2026-12-13", "match": True},
            {"game": "strands", "path": "/svc/strands/v2/2026-12-13.json",
             "today": "2026-12-13", "match": True},
        ],
        "ok": True,
    }
)

# Mutating remote-deploy.sh verbs: a dry run must NEVER invoke any of them.
MUTATING_VERBS = ("update", "publish", "backup", "scrape-all", "rollback")

# Where remote-deploy.sh lives on Unraid (deploy.ps1's $RemoteDeployScript,
# decision D46): every ssh call must invoke the installed script DIRECTLY via
# the ONE argv element SSH_ORIGINAL_COMMAND='<verb> <args>' <script path>.
REMOTE_SCRIPT_PATH = "/mnt/user/appdata/wordgames/deploy/remote-deploy.sh"

TEMP_GRADLE_KTS = (
    "android {\n"
    "    defaultConfig {\n"
    "        versionCode = 4\n"
    '        versionName = "0.4.0"\n'
    "    }\n"
    "}\n"
)

# --- batch stubs (external boundaries: git / gh / ssh) -----------------------------
# CRLF line endings (cmd.exe convention), written via write_bytes after
# replacing \n — same pattern as test_publish_apk.py's STUB_GRADLEW.

STUB_GIT = """@echo off
>> "%DEPLOY_STUB_LOG%" echo git %*
set "C=%~1"
if /i "%C%"=="rev-parse" (
    if /i "%~2"=="--abbrev-ref" (echo main & exit /b 0)
    if /i "%~2"=="HEAD" (echo %DEPLOY_STUB_SHA% & exit /b 0)
    if /i "%~2"=="origin/main" (echo %DEPLOY_STUB_SHA% & exit /b 0)
)
if /i "%C%"=="status" exit /b 0
if /i "%C%"=="fetch" exit /b 0
if /i "%C%"=="diff" exit /b %DEPLOY_STUB_DIFF_EXIT%
if /i "%C%"=="log" (echo %DEPLOY_STUB_SHA% & exit /b 0)
if /i "%C%"=="add" exit /b 0
if /i "%C%"=="commit" exit /b 0
if /i "%C%"=="tag" exit /b 0
if /i "%C%"=="push" exit /b 0
echo stub-git: unsupported command %* >&2
exit /b 1
"""

# The gh stub answers BOTH shapes deploy.ps1 uses:
#   * `gh run list --commit <sha> --json workflowName,status,conclusion`
#     (the preflight HEAD CI-green check) -> the workflowName-shaped run list.
#   * `gh run list --workflow server-image.yml --branch main --json headSha,...`
#     (the N1 deployable-image resolution) -> the headSha-shaped run list.
# The discriminator is the literal "--workflow" flag (the other call's JSON
# field list contains "workflowName", never "--workflow"). DEPLOY_STUB_SERVER_SHA
# lets a test resolve an OLDER image tag (finding C: stale-server-image gate).
STUB_GH = """@echo off
>> "%DEPLOY_STUB_LOG%" echo gh %*
echo %*| findstr /i /c:"--workflow" >nul
if %errorlevel%==0 (
    echo [{"headSha":"%DEPLOY_STUB_SERVER_SHA%","status":"completed","conclusion":"success"}]
) else (
    echo [{"workflowName":"tests","status":"completed","conclusion":"success"},{"workflowName":"privacy-check","status":"completed","conclusion":"success"},{"workflowName":"Server image","status":"completed","conclusion":"success"}]
)
exit /b 0
"""

# The ssh stub: one remote-deploy.sh verb per call. The remote command arrives
# as the LAST argv element (see New-SshInvocation), in the D46 form
#   SSH_ORIGINAL_COMMAND='<verb> <args>' <script path>
# so VERB ends up being that whole string; the stub extracts the verb from
# inside the SSH_ORIGINAL_COMMAND='...' value.
#
# verify is counter-driven (finding D): DEPLOY_STUB_EMPTY_AT names the verify
# call number that must return EMPTY output (with DEPLOY_STUB_VERIFY_EXIT as
# its exit code) — an empty probe must hard-fail steps 2/4/5. Every other
# verify call echoes DEPLOY_STUB_VERIFY_JSON and exits DEPLOY_STUB_VERIFY_EXIT
# (1 = the real script behaviour on a not-ok day: JSON first, exit 1
# after — the N2 tolerance the probe readers must carry).
#
# Mutating verbs answer only when DEPLOY_STUB_ALLOW_MUTATING=1 (real-run
# harness); a dry run still must never invoke them (the dry-run tests assert
# the stub log).
STUB_SSH = """@echo off
>> "%DEPLOY_STUB_LOG%" echo ssh %*
set "VERB="
:ss_loop
if "%~1"=="" goto :ss_done
set "VERB=%~1"
shift
goto :ss_loop
:ss_done
rem VERB is the whole remote command (last argv element) in the D46 form
rem   SSH_ORIGINAL_COMMAND='<verb> <args>' <scriptpath>
rem Split at the first '=' (SSH_ORIGINAL_COMMAND), drop the single quotes,
rem then take the FIRST word = the verb. cmd has no quote-stripping primitive,
rem hence the for-f + substring steps.
set "V1=%VERB%"
for /f "tokens=1,* delims==" %%a in ("%V1%") do set "V1=%%b"
set "V1=%V1:'=%"
for /f "tokens=1" %%v in ("%V1%") do set "V1=%%v"
if /i "%V1%"=="ping" (echo ok & exit /b 0)
if /i "%V1%"=="current-image" (
    echo image=ghcr.io/jamesgallagher/wordgames-server:%DEPLOY_STUB_SHA%
    echo digest=sha256:%DEPLOY_STUB_DIGEST%
    echo revision=%DEPLOY_STUB_SHA%
    exit /b 0
)
if /i "%V1%"=="verify" goto :ss_verify
if "%DEPLOY_STUB_ALLOW_MUTATING%"=="1" goto :ss_mutating
echo stub-ssh: mutating verb '%VERB%' must never run in a dry run >&2
exit /b 1
:ss_mutating
if /i "%V1%"=="update" (echo revision=%DEPLOY_STUB_SERVER_SHA% & exit /b 0)
if /i "%V1%"=="publish" (echo published %V1% ok & exit /b 0)
if /i "%V1%"=="backup" (echo backup wordgames-test-backup.db & exit /b 0)
if /i "%V1%"=="scrape-all" (echo scraped all games & exit /b 0)
if /i "%V1%"=="rollback" (echo rolled back restored=1 & exit /b 0)
echo stub-ssh: unknown verb '%VERB%' >&2
exit /b 1
:ss_verify
set "VN=0"
if exist "%DEPLOY_STUB_LOG%.verifycount" set /p VN=<"%DEPLOY_STUB_LOG%.verifycount"
set /a VN+=1
>"%DEPLOY_STUB_LOG%.verifycount" echo %VN%
if not "%DEPLOY_STUB_EMPTY_AT%"=="%VN%" echo %DEPLOY_STUB_VERIFY_JSON%
exit /b %DEPLOY_STUB_VERIFY_EXIT%
"""


@pytest.fixture(scope="module")
def pwsh() -> str:
    exe = shutil.which("pwsh")
    if not exe:
        pytest.fail("pwsh is required to run the deploy script tests")
    return exe


def _run_ps(pwsh: str, body: str, tmp_path: Path) -> subprocess.CompletedProcess[str]:
    """Dot-source deploy-lib.ps1 and run *body*, via a temp .ps1 file.

    A file avoids the -Command quoting minefield on both platforms; the lib is
    dot-sourced from the COMMITTED file (live repo) because pure functions have
    no tree-dependent state.
    """
    script = tmp_path / "lib-call.ps1"
    lib = str(LIB_SOURCE).replace("'", "''")
    script.write_text(f". '{lib}'\n{body}\n", encoding="utf-8")
    return subprocess.run(
        [pwsh, "-NoProfile", "-File", str(script)],
        capture_output=True, text=True, timeout=60,
    )


def _lib_json(pwsh: str, tmp_path: Path, expr: str):
    """Run ``ConvertTo-Json -InputObject (<expr>)`` and parse the result."""
    result = _run_ps(pwsh, f"ConvertTo-Json -InputObject ({expr}) -Compress", tmp_path)
    assert result.returncode == 0, result.stdout + result.stderr
    return json.loads(result.stdout)


def _lib_out(pwsh: str, tmp_path: Path, expr: str) -> str:
    result = _run_ps(pwsh, expr, tmp_path)
    assert result.returncode == 0, result.stdout + result.stderr
    return result.stdout.strip()


def _ps_single_quote(value: str) -> str:
    """A PowerShell single-quoted string literal for *value* (embedded ' doubled).
    Single-quoted literals may span lines, so real multi-line tool output (the
    apksigner fixture below) survives verbatim into the .ps1 body."""
    return "'" + value.replace("'", "''") + "'"


# --- pure functions: version bump ---------------------------------------------------


def test_version_bump_patch(tmp_path, pwsh):
    """0.4.0 -> 0.4.1; versionCode = max(served+1, current+1)."""
    r = _lib_json(pwsh, tmp_path,
                  "Get-NextVersion -CurrentCode 4 -CurrentName '0.4.0' -ServedCode 3")
    assert r == {"code": 5, "name": "0.4.1"}


def test_version_bump_served_code_wins_when_higher(tmp_path, pwsh):
    """The server already serves code 10 (newer than this checkout): the bump
    must stay monotonic — max(10+1, 4+1) = 11."""
    r = _lib_json(pwsh, tmp_path,
                  "Get-NextVersion -CurrentCode 4 -CurrentName '0.4.0' -ServedCode 10")
    assert r == {"code": 11, "name": "0.4.1"}


def test_version_bump_current_code_wins_when_higher(tmp_path, pwsh):
    r = _lib_json(pwsh, tmp_path,
                  "Get-NextVersion -CurrentCode 12 -CurrentName '0.4.0' -ServedCode 3")
    assert r == {"code": 13, "name": "0.4.1"}


def test_version_bump_no_served_release(tmp_path, pwsh):
    """First deploy: verify JSON .version is null -> ServedCode -1 -> current+1."""
    r = _lib_json(pwsh, tmp_path, "Get-NextVersion -CurrentCode 4 -CurrentName '0.4.0'")
    assert r == {"code": 5, "name": "0.4.1"}


def test_version_bump_minor(tmp_path, pwsh):
    """-Minor: 0.4.0 -> 0.5.0 (patch zeroed); code still max(served+1, current+1)."""
    r = _lib_json(pwsh, tmp_path,
                  "Get-NextVersion -CurrentCode 4 -CurrentName '0.4.0' -ServedCode 3 -Minor")
    assert r == {"code": 5, "name": "0.5.0"}
    r2 = _lib_json(pwsh, tmp_path,
                   "Get-NextVersion -CurrentCode 4 -CurrentName '0.4.0' -ServedCode 9 -Minor")
    assert r2 == {"code": 10, "name": "0.5.0"}


def test_version_bump_rejects_non_numeric_name(tmp_path, pwsh):
    result = _run_ps(pwsh, "Get-NextVersion -CurrentCode 4 -CurrentName 'abc' | Out-Null", tmp_path)
    assert result.returncode != 0


# --- pure functions: signing fingerprint ---------------------------------------------

# The EXACT real output of `apksigner verify --print-certs` on this repo's
# release APK with build-tools 36.0.0 (review finding B1 — the reviewer ran it
# and pasted the result): the digest is BARE LOWERCASE HEX with NO colons, and
# the label is "certificate SHA-256 digest:", not "SHA-256 fingerprint:". The
# old grep could never match this, so step 3's fingerprint check could never
# pass. These tests feed the real bytes, not an idealised fixture.
REAL_APKSIGNER_OUTPUT = (
    "Signer #1 certificate DN: CN=WordGames\r\n"
    "Signer #1 certificate SHA-256 digest: "
    "29765bdf3b73f969cdb33535d48e8ba7bec6d9bf62f346d5e8e41939aa1b7fee\r\n"
)
# The pinned colon-form constant (deploy.ps1 / DEPLOY.md) — the SAME
# certificate as the bare-hex digest above.
PINNED_FINGERPRINT = (
    "29:76:5B:DF:3B:73:F9:69:CD:B3:35:35:D4:8E:8B:A7:BE:C6:D9:BF:"
    "62:F3:46:D5:E8:E4:19:39:AA:1B:7F:EE"
)


def test_fingerprint_parse_real_apksigner_output(tmp_path, pwsh):
    """B1 load-bearing: the parser extracts DN + digest from the REAL
    build-tools 36.0.0 output, and the comparison accepts the bare-hex digest
    against the pinned colon-form constant. Reverting either half (the parser
    or the colon normalisation) fails this test."""
    r = _lib_json(
        pwsh, tmp_path,
        "Parse-ApksignerCerts -Output " + _ps_single_quote(REAL_APKSIGNER_OUTPUT),
    )
    assert r["dn"] == "CN=WordGames"
    assert r["fingerprint"] == (
        "29765bdf3b73f969cdb33535d48e8ba7bec6d9bf62f346d5e8e41939aa1b7fee"
    )
    # The parsed (no-colon) digest vs the pinned (colon-form) constant: match.
    assert _lib_out(
        pwsh, tmp_path,
        "Compare-SigningFingerprint -Actual " + _ps_single_quote(r["fingerprint"])
        + " -Expected " + _ps_single_quote(PINNED_FINGERPRINT),
    ) == "match"


def test_fingerprint_real_output_wrong_digest_mismatches(tmp_path, pwsh):
    """B1: a different certificate digest parsed from the same real output
    shape is 'mismatch' — never a pass."""
    wrong = (
        "Signer #1 certificate DN: CN=WordGames\n"
        "Signer #1 certificate SHA-256 digest: "
        "00005bdf3b73f969cdb33535d48e8ba7bec6d9bf62f346d5e8e41939aa1b7fee\n"
    )
    r = _lib_json(pwsh, tmp_path, "Parse-ApksignerCerts -Output " + _ps_single_quote(wrong))
    assert _lib_out(
        pwsh, tmp_path,
        "Compare-SigningFingerprint -Actual " + _ps_single_quote(r["fingerprint"])
        + " -Expected " + _ps_single_quote(PINNED_FINGERPRINT),
    ) == "mismatch"


def test_fingerprint_missing_line_is_missing(tmp_path, pwsh):
    """B1: output without the digest line (unsigned / unreadable cert) parses
    to a null fingerprint -> 'missing', never a pass."""
    no_digest = "Signer #1 certificate DN: CN=WordGames\n"
    r = _lib_json(pwsh, tmp_path, "Parse-ApksignerCerts -Output " + _ps_single_quote(no_digest))
    assert r["fingerprint"] is None
    assert _lib_out(
        pwsh, tmp_path,
        "Compare-SigningFingerprint -Actual $null -Expected "
        + _ps_single_quote(PINNED_FINGERPRINT),
    ) == "missing"


def test_fingerprint_colon_and_no_colon_forms_equivalent(tmp_path, pwsh):
    """B1: the comparison is robust to EITHER value form — colon-form vs
    bare-hex, either direction, any case/spacing — same certificate."""
    bare = "29765bdf3b73f969cdb33535d48e8ba7bec6d9bf62f346d5e8e41939aa1b7fee"
    # bare actual vs colon expected
    assert _lib_out(
        pwsh, tmp_path,
        "Compare-SigningFingerprint -Actual " + _ps_single_quote(bare)
        + " -Expected " + _ps_single_quote(PINNED_FINGERPRINT),
    ) == "match"
    # colon actual vs bare expected
    assert _lib_out(
        pwsh, tmp_path,
        "Compare-SigningFingerprint -Actual " + _ps_single_quote(PINNED_FINGERPRINT)
        + " -Expected " + _ps_single_quote(bare),
    ) == "match"
    # upper-case bare vs colon expected
    assert _lib_out(
        pwsh, tmp_path,
        "Compare-SigningFingerprint -Actual " + _ps_single_quote(bare.upper())
        + " -Expected " + _ps_single_quote(PINNED_FINGERPRINT),
    ) == "match"


def test_fingerprint_match_and_mismatch(tmp_path, pwsh):
    expected = PINNED_FINGERPRINT
    assert _lib_out(pwsh, tmp_path,
                    "Compare-SigningFingerprint -Actual " + _ps_single_quote(expected)
                    + " -Expected " + _ps_single_quote(expected)) == "match"
    # Case/whitespace differences are the SAME certificate.
    spaced = expected.replace(":", ": ").lower()
    assert _lib_out(pwsh, tmp_path,
                    "Compare-SigningFingerprint -Actual " + _ps_single_quote(spaced)
                    + " -Expected " + _ps_single_quote(expected)) == "match"
    other = "00" + expected[2:]
    assert _lib_out(pwsh, tmp_path,
                    "Compare-SigningFingerprint -Actual " + _ps_single_quote(other)
                    + " -Expected " + _ps_single_quote(expected)) == "mismatch"


def test_fingerprint_missing(tmp_path, pwsh):
    """No fingerprint at all (unsigned / unreadable cert) is 'missing', never a pass."""
    expected = "29:76:5B:DF"
    assert _lib_out(pwsh, tmp_path, "Compare-SigningFingerprint -Actual '' -Expected 'x'") == "missing"
    assert _lib_out(pwsh, tmp_path, "Compare-SigningFingerprint -Actual $null -Expected 'x'") == "missing"
    assert _lib_out(pwsh, tmp_path, "Compare-SigningFingerprint -Actual '   ' -Expected 'x'") == "missing"


# --- pure functions: server-image tag resolution (N1) -----------------------------------


def _runs_json(*runs: dict) -> str:
    """A PowerShell expression building the gh-run object array (newest first,
    exactly as `gh run list --json headSha,conclusion,status` returns it)."""
    items = ", ".join(
        "[pscustomobject]@{headSha=%s; status=%s; conclusion=%s}"
        % (_ps_single_quote(r.get("headSha") or ""), _ps_single_quote(r.get("status") or ""),
           _ps_single_quote(r.get("conclusion") or ""))
        for r in runs
    )
    return "@(" + items + ")"


def test_server_sha_resolution_newest_success_wins(tmp_path, pwsh):
    """N1: gh lists runs NEWEST-FIRST; the deployable tag is the headSha of the
    newest COMPLETED/SUCCESS run — a newer failed/in-progress run above it is
    skipped, and older successes below it lose."""
    expr = (
        "Resolve-DeployableServerSha -Runs "
        + _runs_json(
            {"headSha": "f" * 40, "status": "completed", "conclusion": "failure"},
            {"headSha": "e" * 40, "status": "in_progress", "conclusion": ""},
            {"headSha": "d" * 40, "status": "completed", "conclusion": "success"},
            {"headSha": "c" * 40, "status": "completed", "conclusion": "success"},
        )
    )
    assert _lib_out(pwsh, tmp_path, expr) == "d" * 40


def test_server_sha_resolution_newest_success_first(tmp_path, pwsh):
    """The common case: the newest run succeeded — its headSha is the tag."""
    expr = (
        "Resolve-DeployableServerSha -Runs "
        + _runs_json(
            {"headSha": "b" * 40, "status": "completed", "conclusion": "success"},
            {"headSha": "a" * 40, "status": "completed", "conclusion": "success"},
        )
    )
    assert _lib_out(pwsh, tmp_path, expr) == "b" * 40


def test_server_sha_resolution_no_success_is_null(tmp_path, pwsh):
    """N1: no successful server-image run -> $null (the caller throws a clear
    failure; deploying an un-built tag must be impossible)."""
    expr = (
        "Resolve-DeployableServerSha -Runs "
        + _runs_json(
            {"headSha": "f" * 40, "status": "completed", "conclusion": "failure"},
            {"headSha": "e" * 40, "status": "queued", "conclusion": ""},
        )
    )
    r = _lib_json(pwsh, tmp_path, expr)
    assert r is None


def test_server_sha_resolution_empty_list_is_null(tmp_path, pwsh):
    expr = "Resolve-DeployableServerSha -Runs @()"
    assert _lib_json(pwsh, tmp_path, expr) is None


# --- pure functions: tolerant served-version parse (N2) ----------------------------------


def test_served_version_code_ok_json(tmp_path, pwsh):
    """N2: a healthy verify JSON with a published release -> its version_code."""
    expr = (
        "Get-ServedVersionCode -VerifyJson (ConvertFrom-Json "
        + _ps_single_quote('{"ok": true, "version": {"version_code": 3, "file": "wordgames-3.apk"}}')
        + ")"
    )
    assert _lib_out(pwsh, tmp_path, expr) == "3"


def test_served_version_code_not_ok_json(tmp_path, pwsh):
    """N2: verify exits 1 on a not-ok day BUT still prints the JSON (the
    script assembles it before exiting) — the served code is read the
    same way; only the hard gates (step 7/8) care about ok."""
    expr = (
        "Get-ServedVersionCode -VerifyJson (ConvertFrom-Json "
        + _ps_single_quote('{"ok": false, "version": {"version_code": 7}}')
        + ")"
    )
    assert _lib_out(pwsh, tmp_path, expr) == "7"


def test_served_version_code_null_or_absent_version(tmp_path, pwsh):
    """N2: .version null (first deploy) or absent, or the probe returned
    nothing parseable ($null) -> -1, never a crash."""
    expr_null = (
        "Get-ServedVersionCode -VerifyJson (ConvertFrom-Json "
        + _ps_single_quote('{"ok": true, "version": null}')
        + ")"
    )
    assert _lib_out(pwsh, tmp_path, expr_null) == "-1"
    expr_absent = (
        "Get-ServedVersionCode -VerifyJson (ConvertFrom-Json "
        + _ps_single_quote('{"ok": true}')
        + ")"
    )
    assert _lib_out(pwsh, tmp_path, expr_absent) == "-1"
    assert _lib_out(pwsh, tmp_path, "Get-ServedVersionCode -VerifyJson $null") == "-1"


# --- pure functions: step-5 health gate + rollback verify line (finding B) --------------


def _probe_result_expr(std_out: str, exit_code: int = 0) -> str:
    """A PowerShell expression building the @{ ExitCode; StdOut } shape
    Invoke-SshRaw returns. PARENTHESISED on purpose: in command mode an
    inline ``-Param [pscustomobject]@{...}`` literal binds an EMPTY object
    (verified empirically — the members vanish), so every literal handed to a
    function parameter needs its own parentheses."""
    return "([pscustomobject]@{ExitCode=%d; StdOut=%s})" % (
        exit_code, _ps_single_quote(std_out),
    )


def test_post_update_health_ok_with_missing_puzzle_day(tmp_path, pwsh):
    """Finding B load-bearing: health ok but the whole verify NOT ok (a game's
    puzzle day missing) -> step 5's gate PASSES. Requiring `ok` here would
    roll back a release that ADDS a game — or a deploy after a failed scrape —
    BEFORE step 7's scrape-all could repair the day (and would defeat N2)."""
    probe = _probe_result_expr(json.dumps({"health": {"status": "ok"}, "ok": False}))
    r = _lib_json(pwsh, tmp_path, "Test-PostUpdateHealth -Result " + probe)
    assert r["ok"] is True


def test_post_update_health_ignores_exit_code(tmp_path, pwsh):
    """N2 + finding B: verify exits 1 on a not-ok day but prints the JSON;
    health ok + exit 1 -> the gate still passes (the exit code says nothing
    about the container's health)."""
    probe = _probe_result_expr(
        json.dumps({"health": {"status": "ok"}, "ok": False}), exit_code=1,
    )
    r = _lib_json(pwsh, tmp_path, "Test-PostUpdateHealth -Result " + probe)
    assert r["ok"] is True


def test_post_update_health_unhealthy_fails(tmp_path, pwsh):
    """Finding B: health NOT ok -> step 5 FAILS with the actual status named
    (an unhealthy container after the update is a real failure)."""
    probe = _probe_result_expr(json.dumps({"health": {"status": "degraded"}, "ok": False}))
    r = _lib_json(pwsh, tmp_path, "Test-PostUpdateHealth -Result " + probe)
    assert r["ok"] is False
    assert "degraded" in r["reason"]


def test_post_update_health_missing_health_field_fails(tmp_path, pwsh):
    """No health section at all -> fail closed (an unknown health is never a
    pass)."""
    probe = _probe_result_expr(json.dumps({"ok": True}))
    r = _lib_json(pwsh, tmp_path, "Test-PostUpdateHealth -Result " + probe)
    assert r["ok"] is False


def test_post_update_health_empty_output_fails(tmp_path, pwsh):
    """Finding D: empty probe output (ssh non-zero, no stdout) -> FAIL. An
    empty answer is indistinguishable from 'no server answered'."""
    probe = _probe_result_expr("", exit_code=1)
    r = _lib_json(pwsh, tmp_path, "Test-PostUpdateHealth -Result " + probe)
    assert r["ok"] is False
    assert "no output" in r["reason"]


def test_post_update_health_malformed_output_fails(tmp_path, pwsh):
    """Finding D: non-empty but unparseable output -> FAIL (never a pass)."""
    probe = _probe_result_expr("ssh: broken pipe", exit_code=1)
    r = _lib_json(pwsh, tmp_path, "Test-PostUpdateHealth -Result " + probe)
    assert r["ok"] is False


def test_rollback_verify_line_ok(tmp_path, pwsh):
    probe = _probe_result_expr(json.dumps({"ok": True}))
    line = _lib_out(pwsh, tmp_path,
                    "Format-RollbackVerifyLine -ProbeResult " + probe)
    assert line == "Post-rollback verify: ok."


def test_rollback_verify_line_not_ok_is_informational(tmp_path, pwsh):
    """Finding B same-class fix: a NOT-OK day after a SUCCESSFUL restore must
    report 'restored, but verify is NOT ok' — the old Invoke-Ssh threw on the
    exit-1 verify and reported 'Rollback failed' for a restore that WORKED."""
    probe = _probe_result_expr(json.dumps({"ok": False}), exit_code=1)
    line = _lib_out(pwsh, tmp_path,
                    "Format-RollbackVerifyLine -ProbeResult " + probe)
    assert "restored" in line
    assert "NOT ok" in line
    assert "Rollback failed" not in line


def test_rollback_verify_line_empty_or_malformed_probe(tmp_path, pwsh):
    """Same informational line for an unusable probe: the restore already
    succeeded; only the verify verdict is unknown."""
    empty = _lib_out(pwsh, tmp_path,
                     "Format-RollbackVerifyLine -ProbeResult "
                     + _probe_result_expr("", exit_code=1))
    malformed = _lib_out(pwsh, tmp_path,
                         "Format-RollbackVerifyLine -ProbeResult "
                         + _probe_result_expr("not json", exit_code=1))
    for line in (empty, malformed):
        assert "restored" in line
        assert "NOT ok" in line


# --- pure functions: preflight stale-image gate (finding C) --------------------------------


def test_server_image_fresh_same_tree_passes(tmp_path, pwsh):
    """Finding C: empty diff (server/ identical between the resolved tag and
    HEAD) -> the gate passes."""
    sha = "a" * 40
    expr = (
        "Test-ServerImageFresh -DiffExitCode 0 "
        "-ServerSha '" + sha + "' -HeadSha '" + sha + "'"
    )
    r = _lib_json(pwsh, tmp_path, expr)
    assert r["ok"] is True


def test_server_image_fresh_different_trees_fails_naming_both_shas(tmp_path, pwsh):
    """Finding C: non-empty diff (HEAD touches server/ but the image build is
    not the resolved tag) -> FAIL with 'not built yet or failed', naming BOTH
    shas. The older image must never be deployed."""
    server_sha, head_sha = "f" * 40, "a" * 40
    expr = (
        "Test-ServerImageFresh -DiffExitCode 1 "
        "-ServerSha '" + server_sha + "' -HeadSha '" + head_sha + "'"
    )
    r = _lib_json(pwsh, tmp_path, expr)
    assert r["ok"] is False
    assert "not built yet or failed" in r["reason"]
    assert server_sha in r["reason"]
    assert head_sha in r["reason"]


def test_server_image_fresh_git_error_fails(tmp_path, pwsh):
    """Finding C: a FAILING git diff command is never counted as 'no
    difference' — an unproven image is a failed image (fail closed)."""
    expr = (
        "Test-ServerImageFresh -DiffExitCode 128 "
        "-ServerSha '" + "f" * 40 + "' -HeadSha '" + "a" * 40 + "'"
    )
    r = _lib_json(pwsh, tmp_path, expr)
    assert r["ok"] is False
    assert "failed (exit 128)" in r["reason"]


# --- pure functions: LF-joined deploy-log content (N6) ------------------------------------


def test_join_lf_lines_is_lf_only(tmp_path, pwsh):
    """N6: the step-10 rewrite joins with EXPLICIT LF — no CR anywhere — so
    DEPLOY.md (not in .gitattributes' eol=lf list) cannot churn to CRLF."""
    expr = "Join-LfLines -Lines @('line one', 'line two', 'line three')"
    out = _lib_out(pwsh, tmp_path, expr)
    assert "\r" not in out
    assert out == "line one\nline two\nline three"
    # empty input -> empty string (never throws)
    assert _lib_out(pwsh, tmp_path, "Join-LfLines -Lines @()") == ""
    assert _lib_out(pwsh, tmp_path, "Join-LfLines -Lines $null") == ""


# --- pure functions: BuildConfig placeholder detection --------------------------------


def test_placeholder_detection_boolean_only(tmp_path, pwsh):
    """BOOLEAN answer; the URL value must never be returned (privacy)."""
    placeholder_content = 'public static final String SERVER_BASE_URL = "https://wordgames.example.com";'
    real_content = 'public static final String SERVER_BASE_URL = "https://wordgames.test";'
    out_ph = _lib_out(pwsh, tmp_path,
                      f"Test-BuildConfigPlaceholder -Content '{placeholder_content}'")
    out_real = _lib_out(pwsh, tmp_path, f"Test-BuildConfigPlaceholder -Content '{real_content}'")
    assert out_ph == "True"
    assert out_real == "False"
    # The function returned a boolean and nothing else — the real value never leaks.
    assert "wordgames.test" not in out_real
    assert "SERVER_BASE_URL" not in out_real


def test_placeholder_detection_fail_closed(tmp_path, pwsh):
    """Missing field / null content counts as 'placeholder present' (fail closed)."""
    assert _lib_out(pwsh, tmp_path, "Test-BuildConfigPlaceholder -Content 'package x;'") == "True"
    assert _lib_out(pwsh, tmp_path, "Test-BuildConfigPlaceholder -Content $null") == "True"
    assert _lib_out(pwsh, tmp_path, "Test-BuildConfigPlaceholder -Content ''") == "True"


# --- pure functions: env-file parsing --------------------------------------------------


def test_env_file_parsing_comments_blanks(tmp_path, pwsh):
    env_file = tmp_path / "env"
    env_file.write_text(
        "# comment line\n"
        "\n"
        "  \n"
        "WORDGAMES_SSH_TARGET=root@192.0.2.10\n"
        "WORDGAMES_CONTAINER=wordgames\n"
        "# trailing comment\n",
        encoding="utf-8",
    )
    path = str(env_file).replace("'", "''")
    r = _lib_json(pwsh, tmp_path, f"Read-DeployEnvFile -Path '{path}'")
    assert r == {"WORDGAMES_SSH_TARGET": "root@192.0.2.10", "WORDGAMES_CONTAINER": "wordgames"}


def test_env_file_missing_file_fails(tmp_path, pwsh):
    path = str(tmp_path / "nope").replace("'", "''")
    result = _run_ps(pwsh, f"Read-DeployEnvFile -Path '{path}' | Out-Null", tmp_path)
    assert result.returncode != 0
    assert "not found" in (result.stdout + result.stderr)


def test_env_file_malformed_line_never_echoes_content(tmp_path, pwsh):
    """A malformed line could carry a secret value: the error must name the LINE
    NUMBER only, never the line content."""
    secret = "TOPSECRET-VALUE-9f3a"
    env_file = tmp_path / "env"
    env_file.write_text(f"this is not a pair {secret}\n", encoding="utf-8")
    path = str(env_file).replace("'", "''")
    result = _run_ps(pwsh, f"Read-DeployEnvFile -Path '{path}' | Out-Null", tmp_path)
    assert result.returncode != 0
    combined = result.stdout + result.stderr
    assert secret not in combined
    assert "line" in combined.lower()


def test_missing_env_keys(tmp_path, pwsh):
    r = _lib_json(
        pwsh, tmp_path,
        "Get-MissingEnvKeys -Env @{WORDGAMES_SSH_TARGET='x'; WORDGAMES_CONTAINER=''} "
        "-Required @('WORDGAMES_SSH_TARGET','WORDGAMES_CONTAINER','WORDGAMES_SSH_KEY')",
    )
    # Empty value counts as missing; present+non-empty does not.
    assert sorted(r) == ["WORDGAMES_CONTAINER", "WORDGAMES_SSH_KEY"]


def test_public_url_check(tmp_path, pwsh):
    assert _lib_out(pwsh, tmp_path,
                    f"Test-PublicUrl -Url '{FAKE_PUBLIC_URL_PLACEHOLDER}'") == "False"
    assert _lib_out(pwsh, tmp_path, "Test-PublicUrl -Url 'https://deploy.test'") == "True"
    assert _lib_out(pwsh, tmp_path, "Test-PublicUrl -Url ''") == "False"
    assert _lib_out(pwsh, tmp_path, "Test-PublicUrl -Url $null") == "False"


# --- pure functions: ssh argument construction (D46) ----------------------------------------


def test_ssh_invocation_with_key(tmp_path, pwsh):
    """D46: WORDGAMES_SSH_KEY set -> -i + IdentitiesOnly=yes as before, plus
    BatchMode=yes; the remote command is then ONE argv element (the
    SSH_ORIGINAL_COMMAND='...' form Invoke-SshRaw builds). IdentitiesOnly is
    load-bearing when a key IS set: without it ssh may silently try the
    agent's other keys and deploy as a different identity than intended."""
    command = ("SSH_ORIGINAL_COMMAND='current-image' "
               "/mnt/user/appdata/wordgames/deploy/remote-deploy.sh")
    r = _lib_json(
        pwsh, tmp_path,
        "New-SshInvocation -Key '/keys/deploy_key' -Target 'root@192.0.2.10' -Command "
        + _ps_single_quote(command),
    )
    assert r == [
        "-o", "BatchMode=yes",
        "-o", "IdentitiesOnly=yes",
        "-i", "/keys/deploy_key",
        "root@192.0.2.10",
        command,
    ]
    joined = " ".join(r)
    assert "-o BatchMode=yes" in joined
    assert "-o IdentitiesOnly=yes" in joined
    # No secret material: the key PATH is not a secret, but no key CONTENT is
    # ever part of the invocation.
    assert "PRIVATE KEY" not in joined


def test_ssh_invocation_without_key_uses_default(tmp_path, pwsh):
    """D46 load-bearing: blank/absent WORDGAMES_SSH_KEY omits BOTH -i and
    -o IdentitiesOnly=yes — ssh uses the maintainer's normal default key —
    while BatchMode=yes is KEPT (any password/host-key prompt must be a hard
    failure, never a hang; the deploy runs unattended). Reverting the builder
    to always add -i/IdentitiesOnly fails this test."""
    command = ("SSH_ORIGINAL_COMMAND='ping' "
               "/mnt/user/appdata/wordgames/deploy/remote-deploy.sh")
    # blank, whitespace-only, $null, and the parameter omitted entirely.
    for key_expr in ("''", "'   '", "$null", None):
        if key_expr is None:
            expr = ("New-SshInvocation -Target 'root@192.0.2.10' -Command "
                    + _ps_single_quote(command))
        else:
            expr = ("New-SshInvocation -Key " + key_expr
                    + " -Target 'root@192.0.2.10' -Command "
                    + _ps_single_quote(command))
        r = _lib_json(pwsh, tmp_path, expr)
        assert r == ["-o", "BatchMode=yes", "root@192.0.2.10", command]
        assert "-i" not in r
        assert "IdentitiesOnly" not in " ".join(r)


def test_ssh_invocation_with_verb_args(tmp_path, pwsh):
    """The multi-token publish verb travels whole inside the ONE argv element
    (the remote shell word-splits it inside remote-deploy.sh's dispatch)."""
    command = ("SSH_ORIGINAL_COMMAND='publish wordgames-5.apk 5 0.4.1 abc' "
               "/mnt/user/appdata/wordgames/deploy/remote-deploy.sh")
    r = _lib_json(
        pwsh, tmp_path,
        "New-SshInvocation -Key 'k' -Target 'root@192.0.2.10' -Command "
        + _ps_single_quote(command),
    )
    assert r[-1] == command


# --- pure functions: verb-token validation (D46) -----------------------------------------------


def test_verb_token_gate_accepts_real_tokens(tmp_path, pwsh):
    """Every token the deploy actually passes fits [A-Za-z0-9._-]+: the verbs,
    commit shas, wordgames-<code>.apk, versionCode digits, versionName 0.4.0,
    sha256 hex and backup names — the gate must return $null for all of them."""
    assert _lib_json(pwsh, tmp_path, "Get-UnsafeVerbToken -Verb 'ping'") is None
    assert _lib_json(pwsh, tmp_path, "Get-UnsafeVerbToken -Verb 'scrape-all'") is None
    assert _lib_json(
        pwsh, tmp_path,
        "Get-UnsafeVerbToken -Verb 'publish' -VerbArgs @('wordgames-5.apk', '5', "
        "'0.4.1', '" + TEST_APK_SHA + "')",
    ) is None
    assert _lib_json(
        pwsh, tmp_path,
        "Get-UnsafeVerbToken -Verb 'update' -VerbArgs @('" + TEST_SHA + "')",
    ) is None
    assert _lib_json(
        pwsh, tmp_path,
        "Get-UnsafeVerbToken -Verb 'rollback' -VerbArgs @('" + TEST_SHA
        + "', 'wordgames-20261213-030000.db')",
    ) is None


def test_verb_token_gate_rejects_quote_breakers(tmp_path, pwsh):
    """D46 load-bearing: a token containing a single quote, space, ';', '$',
    '&', '|', '/' or any other shell metacharacter could break out of the
    remote SSH_ORIGINAL_COMMAND single-quoted value — the gate must RETURN it
    (never $null) so deploy.ps1 refuses BEFORE invoking ssh. Reverting the
    gate to 'always safe' fails this test."""
    bad_tokens = (
        "ok'", "a b", "a;b", "a$b", "a&b", "a|b", "a/b", "a`b", "a\\b", 'a"b',
        "", "a*b", "a>b", "a<b", "a(b", "a{b", "a!b", "a~b", "a#b", "a%b",
        "a^b", "a,b", "a:b", "a=b", "a+b", "a?b", "a[b", "a\tb", "a\nb",
    )
    for bad in bad_tokens:
        r = _lib_json(
            pwsh, tmp_path,
            "Get-UnsafeVerbToken -Verb 'ping' -VerbArgs @("
            + _ps_single_quote(bad) + ")",
        )
        assert r is not None, f"token {bad!r} must be rejected"
    # The VERB itself is validated too (a verb is just the first token).
    assert _lib_json(
        pwsh, tmp_path,
        "Get-UnsafeVerbToken -Verb " + _ps_single_quote("ping; rm -rf /"),
    ) is not None


# --- pure functions: deploy-log line ------------------------------------------------------


def test_deploy_log_line_format(tmp_path, pwsh):
    line = _lib_out(
        pwsh, tmp_path,
        "Format-DeployLogLine -Date '2026-12-13' -Version '0.4.1' -Commit '"
        + TEST_SHA + "' -Digest 'sha256:" + TEST_DIGEST + "' -Sha256 '" + TEST_APK_SHA + "'",
    )
    assert line == f"| 2026-12-13 | 0.4.1 | {TEST_SHA} | sha256:{TEST_DIGEST} | {TEST_APK_SHA} |"
    cells = [c.strip() for c in line.strip("|").split("|")]
    assert len(cells) == 5
    # The formatter adds nothing beyond the five inputs: no IP, no domain can
    # enter the row (only date/version/sha values are passed by deploy.ps1).
    assert "192.168" not in line
    assert "example.com" not in line


# --- static checks on the committed scripts ------------------------------------------------


def _read_scripts() -> tuple[str, str]:
    return SCRIPT_SOURCE.read_text(encoding="utf-8"), LIB_SOURCE.read_text(encoding="utf-8")


def test_scripts_contain_no_private_address():
    """No RFC1918 LAN prefix, and no domain beyond the sanctioned placeholder
    form: every domain-shaped token must end in example.com (or be the public
    github.com repo / localhost). File-extension tokens (remote-deploy.sh,
    build.gradle.kts) are not domains and are skipped.

    The LAN prefix is built by concatenation: the pre-push privacy hook flags
    the literal in ANY added line (a false positive for an absence-check
    test), and AGENTS.md says fix the commit — never bypass the hook.
    """
    lan_prefix = "192" + ".168."
    file_extensions = {
        "sh", "ps1", "py", "kts", "kt", "json", "md", "yml", "yaml", "xml",
        "bat", "cmd", "txt", "java", "sql", "db", "apk", "gradle", "properties",
        "conf", "log", "ts", "js", "css", "html", "toml", "ini", "env",
    }
    deploy_ps1, lib_ps1 = _read_scripts()
    for text in (deploy_ps1, lib_ps1):
        assert lan_prefix not in text
        # Domain-shaped tokens with a known-TLD shape.
        for m in re.finditer(
            r"\b[A-Za-z0-9][A-Za-z0-9-]*(?:\.[A-Za-z0-9-]+)*\.(?:com|net|org|io|dev|app|xyz|site|online|tech|cloud|co|uk|us|eu|me|sh|gg|ai)\b",
            text,
        ):
            token = m.group(0).lower()
            if token.rsplit(".", 1)[-1] in file_extensions:
                continue  # a file name, not a host
            assert token.endswith("example.com") or token in ("github.com", "localhost"), token


def test_scripts_reference_env_contract():
    deploy_ps1, _ = _read_scripts()
    for key in ("WORDGAMES_SSH_TARGET", "WORDGAMES_SSH_KEY", "WORDGAMES_PUBLIC_URL"):
        assert key in deploy_ps1, f"deploy.ps1 does not reference {key}"


def test_ssh_key_is_optional_target_and_url_required():
    """D46: WORDGAMES_SSH_KEY is OPTIONAL — blank/absent means ssh uses the
    maintainer's normal default key, so deploy.ps1 must NOT list it as
    required. WORDGAMES_CONTAINER stays optional too (N3: the authoritative
    container name lives in remote-deploy.conf ON UNRAID). The two real
    required keys are still enforced."""
    deploy_ps1, _ = _read_scripts()
    m = re.search(r"\$RequiredEnvKeys\s*=\s*@\(([^)]*)\)", deploy_ps1)
    assert m, "deploy.ps1 has no $RequiredEnvKeys list"
    for optional_key in ("WORDGAMES_SSH_KEY", "WORDGAMES_CONTAINER"):
        assert optional_key not in m.group(1), (
            f"{optional_key} must stay OUT of the required-keys list (D46/N3)"
        )
    for key in ("WORDGAMES_SSH_TARGET", "WORDGAMES_PUBLIC_URL"):
        assert key in m.group(1)


def test_deploy_ps1_gates_verb_tokens_before_ssh():
    """D46 wiring anchor: Invoke-SshRaw — the ONE funnel every verb invocation
    passes through — must call Get-UnsafeVerbToken and refuse BEFORE building
    the ssh argv, and must invoke the installed script directly in the
    SSH_ORIGINAL_COMMAND='...' form. No call site can bypass the gate."""
    deploy_ps1, lib_ps1 = _read_scripts()
    assert "function Get-UnsafeVerbToken" in lib_ps1
    assert "Get-UnsafeVerbToken" in deploy_ps1
    # Inside Invoke-SshRaw the gate runs BEFORE New-SshInvocation builds argv.
    seg = deploy_ps1.split("function Invoke-SshRaw", 1)[1].split("function Invoke-Ssh {", 1)[0]
    assert "Get-UnsafeVerbToken" in seg
    assert seg.index("Get-UnsafeVerbToken") < seg.index("New-SshInvocation")
    # The D46 invocation form: the remote command is the env-var prefix + the
    # installed script path (never a bare "<verb> <args>" forced command).
    assert "SSH_ORIGINAL_COMMAND='" in deploy_ps1
    assert "/mnt/user/appdata/wordgames/deploy/remote-deploy.sh" in deploy_ps1


def test_step3_uses_the_apksigner_parser():
    """B1 static anchor: step 3 parses the certificate output through
    Parse-ApksignerCerts — the old grep for the literal label
    'SHA-256 fingerprint:' could never match build-tools 36.0.0's real
    'certificate SHA-256 digest:' output."""
    deploy_ps1, _ = _read_scripts()
    assert "Parse-ApksignerCerts" in deploy_ps1
    assert "Select-String -Pattern 'SHA-256 fingerprint:'" not in deploy_ps1


def test_step10_writes_deploy_md_with_lf():
    """N6 static anchor: step 10 rewrites DEPLOY.md with Join-LfLines +
    WriteAllText (explicit LF), never Set-Content (platform CRLF on the
    Windows build box would churn the whole file)."""
    deploy_ps1, _ = _read_scripts()
    assert "Join-LfLines" in deploy_ps1
    assert "[System.IO.File]::WriteAllText($deployMd" in deploy_ps1
    assert "Set-Content -LiteralPath $deployMd" not in deploy_ps1


def test_scripts_never_bypass_privacy_hook():
    deploy_ps1, lib_ps1 = _read_scripts()
    for text in (deploy_ps1, lib_ps1):
        assert "--no-verify" not in text
        assert "-no-verify" not in text


def test_scripts_pin_signing_fingerprint():
    deploy_ps1, _ = _read_scripts()
    fingerprint = ("29:76:5B:DF:3B:73:F9:69:CD:B3:35:35:D4:8E:8B:A7:BE:C6:D9:BF:"
                   "62:F3:46:D5:E8:E4:19:39:AA:1B:7F:EE")
    assert fingerprint in deploy_ps1


def test_deploy_lib_ends_with_trailing_newline():
    """Finding E (byte-verified): deploy-lib.ps1 ends with a newline — the
    file's last byte is LF, not '}'."""
    assert LIB_SOURCE.read_bytes().endswith(b"\n")


def test_lib_has_no_side_effects_at_dot_source(pwsh, tmp_path):
    """AST walk: every top-level statement of deploy-lib.ps1 must be a function
    definition — dot-sourcing it can never run code, set env vars or touch files."""
    script = tmp_path / "ast-check.ps1"
    lib = str(LIB_SOURCE).replace("'", "''")
    script.write_text(
        "$tokens = $null\n"
        "$errors = $null\n"
        f"$ast = [System.Management.Automation.Language.Parser]::ParseFile('{lib}', [ref]$tokens, [ref]$errors)\n"
        "if ($errors.Count -gt 0) { 'PARSE-ERRORS'; exit 1 }\n"
        "foreach ($s in $ast.EndBlock.Statements) {\n"
        "    if ($s -isnot [System.Management.Automation.Language.FunctionDefinitionAst]) {\n"
        "        'NON-FUNCTION-STATEMENT: ' + $s.GetType().Name; exit 1\n"
        "    }\n"
        "}\n"
        "'PURE'\n",
        encoding="utf-8",
    )
    result = subprocess.run(
        [pwsh, "-NoProfile", "-File", str(script)],
        capture_output=True, text=True, timeout=60,
    )
    assert result.returncode == 0, result.stdout + result.stderr
    assert result.stdout.strip() == "PURE"


# --- -DryRun execution test (Windows only; the deploy platform) -----------------------------


class _StubHandler(http.server.BaseHTTPRequestHandler):
    """Loopback stand-in for Cloudflare + the public app: the step-8 read-only
    GETs AND the step-4 previous-release APK download (N5 — the download path
    the old version:null fixture never exercised).

    ``admin_status`` (class attribute, set per test before the server starts)
    drives the /admin answer — finding A needs EVERY block shape (301/302/303/
    307/308/403) and the unblocked shapes (200/500) exercised against the real
    Test-AdminBlocked function, the way the cycle-2 reviewer reproduced the
    pwsh 7.6.11 30x throw."""

    admin_status = 403

    def do_GET(self):  # noqa: N802
        if self.path == "/api/app/version":
            body = json.dumps(PREVIOUS_VERSION).encode()
            self._send(200, "application/json", body)
        elif self.path == "/api/games":
            body = json.dumps({"games": []}).encode()
            self._send(200, "application/json", body)
        elif self.path == "/releases/" + PREVIOUS_VERSION["file"]:
            # The currently published APK: step 4 downloads it and cross-checks
            # the sha256 against the verify JSON's .version.sha256.
            self._send(200, "application/octet-stream", PREVIOUS_APK_BYTES)
        elif self.path == "/admin":
            status = type(self).admin_status
            if status == "reset":
                # Connection-level failure stand-in (finding A): accept the
                # request then close WITHOUT any response — Invoke-RestMethod
                # throws with NO status captured, the same code path as
                # connection-refused / DNS failure (a closed-port URL would
                # fail earlier, at step 4's APK download or step 8's
                # /api/app/version, before /admin is ever reached).
                self.close_connection = True
                return
            if 300 <= status < 400:
                # Cloudflare Access redirect to the login page.
                self.send_response(status)
                self.send_header("Location", "/login")
                self.send_header("Content-Length", "0")
                self.end_headers()
            else:
                # 403 (Access deny) / 200 (app page exposed) / 500 (broken).
                self._send(status, "text/plain", b"admin answer")
        else:
            self._send(404, "text/plain", b"not found")

    def _send(self, status: int, ctype: str, body: bytes):
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):  # silence per-request logging
        pass


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def _run_deploy(
    tmp_path: Path,
    pwsh: str,
    verify_json: str,
    *,
    dry_run: bool = True,
    admin_status: int | str = 403,
    extra_env: dict[str, str] | None = None,
    fake_sdk: Path | None = None,
    omit_ssh_key: bool = False,
):
    """Set up the temp-tree world and run deploy.ps1 against it.

    Returns (CompletedProcess, stub_log_path). *verify_json* is the canned
    verify JSON the ssh stub answers with; *dry_run=False* runs the REAL flow
    (version bump commit, build, capture, update, publish, scrape — all stubbed
    at the external boundaries only), which is the only way to exercise steps
    5-7 (finding B). *admin_status* drives the loopback /admin answer (finding
    A: every block shape + the unblocked shapes + "reset" for the
    no-captured-status failure). *extra_env* drives the stubs (verify exit
    code / empty-at call number / diff exit / older server sha /
    mutating-verb permission). *fake_sdk* (real runs) points ANDROID_HOME at
    the compiled apksigner/aapt stubs. *omit_ssh_key=True* leaves
    WORDGAMES_SSH_KEY out of .env.deploy AND out of the inherited environment
    (D46: the optional-key path — ssh would use its default key).

    TEMP/TMP point INSIDE tmp_path so the script's step-4 rollback temp dir
    (built from [IO.Path]::GetTempPath()) stays inside the test tree."""
    deploy = tmp_path / "deploy"
    deploy.mkdir()
    shutil.copyfile(SCRIPT_SOURCE, deploy / "deploy.ps1")
    shutil.copyfile(LIB_SOURCE, deploy / "deploy-lib.ps1")

    app = tmp_path / "android" / "app"
    app.mkdir(parents=True)
    (app / "build.gradle.kts").write_text(TEMP_GRADLE_KTS, encoding="utf-8")

    # .privacy-terms: Test-Path only in the script — the stub file just needs to
    # EXIST. Placeholder content, never real terms.
    (tmp_path / ".privacy-terms").write_text("# placeholder terms for tests\n", encoding="utf-8")

    _StubHandler.admin_status = admin_status
    port = _free_port()
    server = http.server.ThreadingHTTPServer(("127.0.0.1", port), _StubHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    public_url = f"http://127.0.0.1:{port}"
    try:
        key_path = tmp_path / "fake_deploy_key"
        key_path.write_text("not a real key — stub boundary only\n", encoding="utf-8")
        key_line = "" if omit_ssh_key else f"WORDGAMES_SSH_KEY={key_path}\n"
        (deploy / ".env.deploy").write_text(
            "# test env — placeholder values only\n"
            f"WORDGAMES_SSH_TARGET={FAKE_SSH_TARGET}\n"
            + key_line
            + "WORDGAMES_CONTAINER=wordgames\n"  # optional key (N3): present is fine
            + f"WORDGAMES_PUBLIC_URL={public_url}\n",
            encoding="utf-8",
        )

        # --- stub shims ------------------------------------------------------------
        stub_dir = tmp_path / "stub"
        stub_dir.mkdir()
        stub_log = tmp_path / "stub-calls.log"
        for name, content in (("git.bat", STUB_GIT), ("gh.bat", STUB_GH), ("ssh.bat", STUB_SSH)):
            (stub_dir / name).write_bytes(content.replace("\n", "\r\n").encode("utf-8"))

        if not dry_run:
            # Real-run harness (finding B): the build's external tools. The APK
            # bytes are pre-seeded; gradlew.bat "builds" by copying them into
            # the release output dir the script scans.
            apk_bytes = tmp_path / "stub-apk.bin"
            apk_bytes.write_bytes(b"stub release apk bytes for the real-run harness")
            gradlew = tmp_path / "android" / "gradlew.bat"
            gradlew.write_bytes(
                '@echo off\r\n'
                'mkdir "%~dp0app\\build\\outputs\\apk\\release" 2>nul\r\n'
                'copy /y "%DEPLOY_STUB_APK%" "%~dp0app\\build\\outputs\\apk\\release\\app-release.apk" >nul\r\n'
                'exit /b 0\r\n'.encode("utf-8")
            )
            # BuildConfig.java with a NON-placeholder URL (the step-3 boolean
            # check must pass; the value is stub-world only).
            bc = (
                tmp_path / "android" / "app" / "build" / "generated" / "source"
                / "buildConfig" / "release" / "io" / "github" / "jamesgallagher"
                / "wordgames" / "BuildConfig.java"
            )
            bc.parent.mkdir(parents=True)
            bc.write_text(
                "package io.github.jamesgallagher.wordgames;\n"
                "public final class BuildConfig {\n"
                '    public static final String SERVER_BASE_URL = "https://app.example.com";\n'
                "}\n",
                encoding="utf-8",
            )
            assert fake_sdk is not None, "real runs need the fake_sdk fixture (apksigner + aapt)"
            # The gradle stub (4) + served code 3 -> deployed 5 / 0.4.1; the
            # compiled aapt.exe prints exactly that badging line.
            assert fake_sdk.joinpath("build-tools", "36.0.0", "aapt.exe").exists()

        temp_dir = tmp_path / "temp"
        temp_dir.mkdir()
        env = dict(os.environ)
        env["PATH"] = str(stub_dir) + os.pathsep + env["PATH"]
        env["TEMP"] = str(temp_dir)
        env["TMP"] = str(temp_dir)
        env["DEPLOY_STUB_LOG"] = str(stub_log)
        env["DEPLOY_STUB_SHA"] = TEST_SHA
        env["DEPLOY_STUB_DIGEST"] = TEST_DIGEST
        env["DEPLOY_STUB_VERIFY_JSON"] = verify_json
        # Stub controls with safe defaults: image tag == HEAD, no diff, verify
        # exits 0, no empty probe, mutating verbs forbidden (dry run).
        env["DEPLOY_STUB_SERVER_SHA"] = TEST_SHA
        env["DEPLOY_STUB_DIFF_EXIT"] = "0"
        env["DEPLOY_STUB_VERIFY_EXIT"] = "0"
        env["DEPLOY_STUB_ALLOW_MUTATING"] = "0"
        # D46: the optional-key path must also be immune to an inherited
        # WORDGAMES_SSH_KEY from the build box's own environment.
        env.pop("WORDGAMES_SSH_KEY", None)
        if extra_env:
            env.update(extra_env)
        if not dry_run:
            env["DEPLOY_STUB_ALLOW_MUTATING"] = "1"
            env["DEPLOY_STUB_APK"] = str(tmp_path / "stub-apk.bin")
            env["ANDROID_HOME"] = str(fake_sdk)

        argv = [pwsh, "-File", str(deploy / "deploy.ps1")]
        if dry_run:
            argv.append("-DryRun")
        result = subprocess.run(
            argv,
            capture_output=True, text=True, cwd=str(tmp_path), env=env, timeout=180,
        )
        return result, stub_log
    finally:
        if server is not None:
            server.shutdown()
            thread.join(timeout=5)


def _run_dry_run(tmp_path: Path, pwsh: str, verify_json: str):
    """The dry-run harness (unchanged contract for the existing tests)."""
    return _run_deploy(tmp_path, pwsh, verify_json, dry_run=True)


@pytest.fixture(scope="module")
def fake_sdk(tmp_path_factory) -> Path:
    """Fake Android SDK for the REAL-RUN harness (finding B): ANDROID_HOME with
    build-tools/36.0.0 holding apksigner.bat + aapt.exe.

    WHY a compiled aapt.exe: deploy.ps1 probes ONLY for aapt.exe/aapt2.exe, and
    a batch file named .exe is not a valid Win32 application (verified: pwsh
    throws "The specified executable is not a valid application"). The .NET
    Framework csc.exe ships with Windows, so the stub is compiled ONCE per
    module: it prints the badging line for the deployed version every real-run
    test computes (gradle 4 + served 3 -> versionCode 5 / 0.4.1). apksigner.bat
    prints the REAL build-tools 36.0.0 certificate output (REAL_APKSIGNER_OUTPUT).
    """
    csc = (
        Path(os.environ.get("WINDIR", r"C:\Windows"))
        / "Microsoft.NET" / "Framework64" / "v4.0.30319" / "csc.exe"
    )
    if not csc.exists():
        pytest.fail("csc.exe (.NET Framework 4) not found — cannot build the aapt.exe test stub")
    sdk = tmp_path_factory.mktemp("fake-sdk")
    bt = sdk / "build-tools" / "36.0.0"
    bt.mkdir(parents=True)
    signer_lines = "".join(
        "echo " + line + "\r\n" for line in REAL_APKSIGNER_OUTPUT.splitlines() if line
    )
    (bt / "apksigner.bat").write_bytes(
        ('@echo off\r\n' + signer_lines + 'exit /b 0\r\n').encode("utf-8")
    )
    src = sdk / "aapt.cs"
    src.write_text(
        'using System;class P{static void Main(){Console.WriteLine('
        '"versionCode=\'5\' versionName=\'0.4.1\'");}}',
        encoding="utf-8",
    )
    out = bt / "aapt.exe"
    r = subprocess.run(
        [str(csc), "/nologo", "/out:" + str(out), str(src)],
        capture_output=True, text=True, timeout=120,
    )
    assert r.returncode == 0 and out.exists(), r.stdout + r.stderr
    return sdk


@pytest.mark.skipif(
    sys.platform != "win32",
    reason=(
        "deploy.ps1 is a Windows build-box orchestrator (D24/C2): it drives "
        "gradlew.bat and the Windows ssh client; the stub shims are batch files"
    ),
)
def test_dry_run_checks_everything_and_changes_nothing(tmp_path, pwsh):
    """The whole -DryRun path against stubbed external boundaries.

    Byte-identical copies of the committed scripts in a temp tree (the scripts
    derive their repo root from ``$PSScriptRoot``, so the copy's tree IS their
    world — live-repo state cannot leak in, rule-6 fix pattern from
    test_publish_apk.py). git/gh/ssh are external-boundary stubs (D26); the
    deploy logic under test is the real, unmodified script bytes. A loopback
    HTTP server stands in for Cloudflare so no live network is touched.

    N5: the verify JSON carries a REAL published release (version_code 3), so
    step 4's previous-release download + sha256 cross-check actually runs —
    the old version:null JSON hid that path (and with it B2)."""
    result, stub_log = _run_dry_run(tmp_path, pwsh, VERIFY_JSON)

    assert result.returncode == 0, result.stdout + result.stderr
    assert "DRY RUN PASSED" in result.stdout
    # The computed version is reported: gradle 0.4.0/4 + served 3 -> 0.4.1/5.
    assert "0.4.1" in result.stdout
    # N5: step 4 captured the previous release — downloaded it from the public
    # URL and cross-checked its sha256 against the manifest.
    assert "previous release captured: wordgames-3.apk" in result.stdout

    # --- the stub call log: read-only verbs only ------------------------------------
    assert stub_log.exists(), "the external-command stubs were never called"
    ssh_lines = [l for l in stub_log.read_text(encoding="utf-8").splitlines() if l.startswith("ssh ")]
    assert ssh_lines, "no ssh calls recorded"
    called_verbs = set()
    for line in ssh_lines:
        # D46: the remote command is the LAST argv element (see New-SshInvocation),
        # in the form SSH_ORIGINAL_COMMAND='<verb> <args>' <script path> — the
        # verb is inspected INSIDE the SSH_ORIGINAL_COMMAND value.
        m = re.search(r"SSH_ORIGINAL_COMMAND='([^']*)'", line)
        assert m, f"ssh call is not in the D46 invocation form: {line}"
        assert REMOTE_SCRIPT_PATH in line, (
            f"ssh call does not invoke the installed script directly: {line}"
        )
        verb = m.group(1).split()[0]
        called_verbs.add(verb)
        assert verb not in MUTATING_VERBS, f"dry run invoked mutating verb '{verb}'"
    # Every read-only check the card demands actually ran.
    assert {"ping", "current-image", "verify"} <= called_verbs

    # No mutating git either (no commit/tag/push in a dry run): the git stub log
    # must contain only the preflight read commands.
    git_lines = [l for l in stub_log.read_text(encoding="utf-8").splitlines() if l.startswith("git ")]
    for line in git_lines:
        assert not any(v in line for v in ("commit", "tag", "push", "add")), line


@pytest.mark.skipif(
    sys.platform != "win32",
    reason=(
        "deploy.ps1 is a Windows build-box orchestrator (D24/C2): it drives "
        "gradlew.bat and the Windows ssh client; the stub shims are batch files"
    ),
)
def test_dry_run_without_ssh_key_uses_default_key(tmp_path, pwsh):
    """D46 end-to-end: WORDGAMES_SSH_KEY absent from deploy/.env.deploy (and
    from the inherited environment) -> every ssh call omits BOTH -i and
    -o IdentitiesOnly=yes (ssh uses the maintainer's normal default key) while
    BatchMode=yes is KEPT — and the dry run still passes. Reverting
    New-SshInvocation to always add -i/IdentitiesOnly fails this test."""
    result, stub_log = _run_deploy(tmp_path, pwsh, VERIFY_JSON, omit_ssh_key=True)
    assert result.returncode == 0, result.stdout + result.stderr
    assert "DRY RUN PASSED" in result.stdout

    ssh_lines = [l for l in stub_log.read_text(encoding="utf-8").splitlines() if l.startswith("ssh ")]
    assert ssh_lines, "no ssh calls recorded"
    for line in ssh_lines:
        tokens = line.split()
        assert "-i" not in tokens, f"ssh call must not name a key: {line}"
        assert "IdentitiesOnly" not in line, f"ssh call must not pin identities: {line}"
        assert "-o" in tokens and "BatchMode=yes" in tokens, (
            f"BatchMode=yes must be kept even without a key: {line}"
        )
        # The D46 invocation form still holds with the default key.
        m = re.search(r"SSH_ORIGINAL_COMMAND='([^']*)'", line)
        assert m and REMOTE_SCRIPT_PATH in line, f"unexpected ssh form: {line}"


@pytest.mark.skipif(
    sys.platform != "win32",
    reason=(
        "deploy.ps1 is a Windows build-box orchestrator (D24/C2): it drives "
        "gradlew.bat and the Windows ssh client; the stub shims are batch files"
    ),
)
def test_dry_run_previous_release_sha_mismatch_fails(tmp_path, pwsh):
    """N5: when the downloaded APK's sha256 disagrees with the manifest the
    verify JSON claims, step 4 must FAIL the run — a corrupt rollback copy is
    never captured. This exercises the real download path (the old
    version:null fixture never did, which is how B2 hid)."""
    wrong = json.loads(VERIFY_JSON)
    wrong["version"] = dict(wrong["version"], sha256="0" * 64)  # served bytes disagree
    result, _ = _run_dry_run(tmp_path, pwsh, json.dumps(wrong))

    assert result.returncode != 0
    combined = result.stdout + result.stderr
    assert "DEPLOY FAILED at step 4" in combined
    assert "sha256" in combined
    # The URL must never leak into the failure message (privacy rules).
    assert "127.0.0.1" not in combined


# --- finding A: Test-AdminBlocked against every Cloudflare-Access answer shape ------------

_WIN_ONLY = dict(
    reason=(
        "deploy.ps1 is a Windows build-box orchestrator (D24/C2): it drives "
        "gradlew.bat and the Windows ssh client; the stub shims are batch files"
    ),
)


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
@pytest.mark.parametrize("admin_status", [301, 302, 303, 307, 308, 403])
def test_dry_run_admin_blocked_statuses_pass(tmp_path, pwsh, admin_status):
    """Finding A load-bearing: EVERY block shape passes — including all five
    30x codes. On pwsh 7.x (reproduced on 7.6.11) a 30x under
    -MaximumRedirection 0 THROWS InvalidOperationException ("Operation is not
    valid due to the current state of the object.") — a message with NO
    'redirection' word — while -StatusCodeVariable has ALREADY captured the
    code. The real function must treat the CAPTURED status as blocked; the old
    exception-message match never fired and failed a healthy deploy.

    NOTE: in a DRY RUN the dry-run step 8 assigns the function's result
    ($adminBlocked = Test-AdminBlocked ...), so the function's Write-Output
    line is captured, not printed — the PASS itself (returncode 0 + DRY RUN
    PASSED with a 30x/403 /admin) is the proof the blocked path ran; a
    non-blocked verdict would have failed the run at step 8."""
    result, _ = _run_deploy(tmp_path, pwsh, VERIFY_JSON, admin_status=admin_status)
    assert result.returncode == 0, result.stdout + result.stderr
    assert "DRY RUN PASSED" in result.stdout
    assert "127.0.0.1" not in result.stdout + result.stderr


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
@pytest.mark.parametrize("admin_status", [200, 500])
def test_dry_run_admin_unblocked_fails_with_actual_status(tmp_path, pwsh, admin_status):
    """Finding A: a 200 (admin page exposed) or 500 must FAIL, and the message
    states the ACTUAL status (the old 'returned a success status' wording was
    wrong for 404/500 — and for 200 it was the only true case). No URL may
    appear in any error text."""
    result, _ = _run_deploy(tmp_path, pwsh, VERIFY_JSON, admin_status=admin_status)
    assert result.returncode != 0
    combined = result.stdout + result.stderr
    assert "DEPLOY FAILED at step 8" in combined
    assert f"HTTP {admin_status}" in combined
    assert "must be blocked" in combined
    assert "127.0.0.1" not in combined


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
def test_dry_run_admin_connection_refused_fails(tmp_path, pwsh):
    """Finding A: NO captured status (the connection-level failure shape —
    connection refused, DNS failure; the loopback handler stands in by closing
    /admin WITHOUT any response, because a dead-URL harness would fail earlier
    at step 4's APK download or step 8's /api/app/version) is a real failure,
    never 'blocked': an unknown outcome must not pass. The URL must not leak
    into the error text."""
    result, _ = _run_deploy(tmp_path, pwsh, VERIFY_JSON, admin_status="reset")
    assert result.returncode != 0
    combined = result.stdout + result.stderr
    assert "DEPLOY FAILED at step 8" in combined
    assert "no HTTP status" in combined
    assert "127.0.0.1" not in combined


# --- finding C: stale server image fails preflight (dry run reaches step 1) ---------------


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
def test_dry_run_same_tree_preflight_passes(tmp_path, pwsh):
    """Finding C: empty diff (the server image covers HEAD) -> preflight
    passes and the run completes."""
    result, _ = _run_deploy(tmp_path, pwsh, VERIFY_JSON)
    assert result.returncode == 0, result.stdout + result.stderr
    assert "preflight ok" in result.stdout


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
def test_dry_run_stale_server_image_fails_preflight(tmp_path, pwsh):
    """Finding C load-bearing: HEAD touches server/ but the resolved image tag
    is an OLDER commit (its build is still running or failed) -> preflight
    FAILS naming BOTH shas; the older image is never deployed."""
    older_sha = "f" * 40
    result, _ = _run_deploy(
        tmp_path, pwsh, VERIFY_JSON,
        extra_env={"DEPLOY_STUB_SERVER_SHA": older_sha, "DEPLOY_STUB_DIFF_EXIT": "1"},
    )
    assert result.returncode != 0
    combined = result.stdout + result.stderr
    assert "DEPLOY FAILED at step 1" in combined
    assert "not built yet or failed" in combined
    assert older_sha in combined
    assert TEST_SHA in combined


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
def test_dry_run_git_diff_error_fails_preflight(tmp_path, pwsh):
    """Finding C: a FAILING git diff command is never counted as 'no
    difference' — preflight fails closed."""
    result, _ = _run_deploy(
        tmp_path, pwsh, VERIFY_JSON,
        extra_env={"DEPLOY_STUB_DIFF_EXIT": "128"},
    )
    assert result.returncode != 0
    combined = result.stdout + result.stderr
    assert "DEPLOY FAILED at step 1" in combined
    assert "failed (exit 128)" in combined


# --- finding D: empty verify probe is a hard failure at steps 2 and 4 ----------------------


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
def test_dry_run_empty_verify_probe_fails_step2(tmp_path, pwsh):
    """Finding D load-bearing: the step-2 probe empty (ssh non-zero, no
    stdout) -> HARD FAILURE at step 2. Empty output is indistinguishable from
    'no server answered'; only VALID JSON counts as an answer."""
    result, _ = _run_deploy(
        tmp_path, pwsh, VERIFY_JSON,
        extra_env={"DEPLOY_STUB_EMPTY_AT": "1", "DEPLOY_STUB_VERIFY_EXIT": "1"},
    )
    assert result.returncode != 0
    combined = result.stdout + result.stderr
    assert "DEPLOY FAILED at step 2" in combined
    assert "no output" in combined


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
def test_dry_run_valid_json_exit1_tolerated_then_empty_fails_step4(tmp_path, pwsh):
    """Finding D + N2 in one run: verify call 1 (step 2) = VALID JSON + exit 1
    -> TOLERATED (parsed normally, the note is printed, the run continues);
    call 2 (step 4) = EMPTY -> HARD FAILURE at step 4. The ssh stub can now
    exit 1, which is the real script behaviour on a not-ok day."""
    result, _ = _run_deploy(
        tmp_path, pwsh, VERIFY_JSON,
        extra_env={"DEPLOY_STUB_EMPTY_AT": "2", "DEPLOY_STUB_VERIFY_EXIT": "1"},
    )
    assert result.returncode != 0
    combined = result.stdout + result.stderr
    assert "note: verify reports not-ok (exit 1)" in combined  # step 2 tolerated
    assert "DEPLOY FAILED at step 4" in combined
    assert "no output" in combined


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
def test_dry_run_valid_json_exit1_whole_run_tolerated(tmp_path, pwsh):
    """Finding D: valid JSON + exit 1 at EVERY probe -> tolerated everywhere
    (step 2 reads the served code, step 4 captures, the dry-run verify check
    sees ok:true) and the run completes. The exit code alone never poisons a
    probe — the JSON does."""
    result, _ = _run_deploy(
        tmp_path, pwsh, VERIFY_JSON,
        extra_env={"DEPLOY_STUB_VERIFY_EXIT": "1"},
    )
    assert result.returncode == 0, result.stdout + result.stderr
    assert "note: verify reports not-ok (exit 1)" in result.stdout
    assert "DRY RUN PASSED" in result.stdout


# --- finding B: step 5 health-only gate + step 7 strict gate (REAL run) ---------------------


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
def test_real_run_missing_puzzle_passes_step5_fails_step7(tmp_path, pwsh, fake_sdk):
    """Finding B load-bearing, through the REAL function the same way the
    cycle-2 reviewer runs it: a healthy server (health ok) whose day is
    MISSING a puzzle (ok:false, verify exits 1 like the real script)
    — step 5 must PASS (the container update worked; step 7's scrape-all is
    what repairs the day) and step 7 must FAIL. The old gate ('verify must be
    ok') rolled back BEFORE the scrape could repair it. The rollback report
    must say 'restored, but verify is NOT ok' — NOT 'Rollback failed' (the
    restore worked; the not-ok day is informational)."""
    vj = json.loads(VERIFY_JSON)
    vj["ok"] = False
    vj["checks"][0]["match"] = False   # connections' today is missing
    vj["checks"][0]["today"] = None
    result, _ = _run_deploy(
        tmp_path, pwsh, json.dumps(vj),
        dry_run=False,
        extra_env={"DEPLOY_STUB_VERIFY_EXIT": "1"},
        fake_sdk=fake_sdk,
    )
    combined = result.stdout + result.stderr
    assert result.returncode != 0
    assert "container now runs revision" in combined   # step 5 PASSED
    assert "DEPLOY FAILED at step 7" in combined       # step 7 is the strict gate
    assert "note: verify reports not-ok (exit 1)" in combined  # N2 tolerated at step 2
    assert "--- rollback report ---" in combined
    assert "restored" in combined and "NOT ok" in combined   # same-class fix
    assert "Rollback failed" not in combined
    assert "127.0.0.1" not in combined               # no URL in any error text


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
def test_real_run_unhealthy_health_fails_step5(tmp_path, pwsh, fake_sdk):
    """Finding B: health NOT ok after the update -> step 5 FAILS (an unhealthy
    container is a real failure — unlike a missing puzzle day, which step 7
    repairs). The reason names the actual health status."""
    vj = json.loads(VERIFY_JSON)
    vj["ok"] = False
    vj["health"]["status"] = "degraded"
    result, _ = _run_deploy(
        tmp_path, pwsh, json.dumps(vj),
        dry_run=False,
        extra_env={"DEPLOY_STUB_VERIFY_EXIT": "1"},
        fake_sdk=fake_sdk,
    )
    combined = result.stdout + result.stderr
    assert result.returncode != 0
    assert "DEPLOY FAILED at step 5" in combined
    assert "degraded" in combined
    assert "--- rollback report ---" in combined


@pytest.mark.skipif(sys.platform != "win32", **_WIN_ONLY)
def test_real_run_empty_probe_fails_step5(tmp_path, pwsh, fake_sdk):
    """Finding D + B: the step-5 probe empty (verify call 3, ssh exit 1) ->
    step 5 FAILS — an unknown health is never a pass. Calls 1-2 (steps 2/4)
    returned valid JSON + exit 1 and were tolerated, proving the empty probe
    at call 3 is what fails, not the exit code."""
    result, _ = _run_deploy(
        tmp_path, pwsh, VERIFY_JSON,
        dry_run=False,
        extra_env={"DEPLOY_STUB_EMPTY_AT": "3", "DEPLOY_STUB_VERIFY_EXIT": "1"},
        fake_sdk=fake_sdk,
    )
    combined = result.stdout + result.stderr
    assert result.returncode != 0
    assert "DEPLOY FAILED at step 5" in combined
    assert "no output" in combined
    assert "--- rollback report ---" in combined

