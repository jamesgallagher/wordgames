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
            {"key": "trails", "available": True,
             "endpoints": {"puzzle": "/svc/strands/v2/{date}.json"}},
        ],
        "puzzle_day": "2026-12-13",
        "checks": [
            {"game": "connections", "path": "/svc/connections/v2/2026-12-13.json",
             "today": "2026-12-13", "match": True},
            {"game": "wordle", "path": "/svc/wordle/v2/2026-12-13.json",
             "today": "2026-12-13", "match": True},
            {"game": "trails", "path": "/svc/strands/v2/2026-12-13.json",
             "today": "2026-12-13", "match": True},
        ],
        "ok": True,
    }
)

# Mutating remote-deploy.sh verbs: a dry run must NEVER invoke any of them.
MUTATING_VERBS = ("update", "publish", "backup", "scrape-all", "rollback")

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
if /i "%C%"=="log" (echo %DEPLOY_STUB_SHA% & exit /b 0)
echo stub-git: unsupported command %* >&2
exit /b 1
"""

# The gh stub answers BOTH shapes deploy.ps1 uses:
#   * `gh run list --commit <sha> --json workflowName,status,conclusion`
#     (the preflight HEAD CI-green check) -> the workflowName-shaped run list.
#   * `gh run list --workflow server-image.yml --branch main --json headSha,...`
#     (the N1 deployable-image resolution) -> the headSha-shaped run list.
# The discriminator is the literal "--workflow" flag (the other call's JSON
# field list contains "workflowName", never "--workflow").
STUB_GH = """@echo off
>> "%DEPLOY_STUB_LOG%" echo gh %*
echo %*| findstr /i /c:"--workflow" >nul
if %errorlevel%==0 (
    echo [{"headSha":"%DEPLOY_STUB_SHA%","status":"completed","conclusion":"success"}]
) else (
    echo [{"workflowName":"tests","status":"completed","conclusion":"success"},{"workflowName":"privacy-check","status":"completed","conclusion":"success"},{"workflowName":"Server image","status":"completed","conclusion":"success"}]
)
exit /b 0
"""

STUB_SSH = """@echo off
>> "%DEPLOY_STUB_LOG%" echo ssh %*
set "VERB="
:ss_loop
if "%~1"=="" goto :ss_done
set "VERB=%~1"
shift
goto :ss_loop
:ss_done
if /i "%VERB%"=="ping" (echo ok & exit /b 0)
if /i "%VERB%"=="current-image" (
    echo image=ghcr.io/jamesgallagher/wordgames-server:%DEPLOY_STUB_SHA%
    echo digest=sha256:%DEPLOY_STUB_DIGEST%
    echo revision=%DEPLOY_STUB_SHA%
    exit /b 0
)
if /i "%VERB%"=="verify" (echo %DEPLOY_STUB_VERIFY_JSON% & exit /b 0)
echo stub-ssh: mutating verb '%VERB%' must never run in a dry run >&2
exit /b 1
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
    forced command assembles it before exiting) — the served code is read the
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


# --- pure functions: ssh argument construction ------------------------------------------


def test_ssh_invocation_flags_and_verb(tmp_path, pwsh):
    """BatchMode + IdentitiesOnly + -i key, then target, then the verb command as
    ONE argv element. IdentitiesOnly is load-bearing: without it the admin key
    in the agent could silently stand in for the restricted deploy key."""
    r = _lib_json(
        pwsh, tmp_path,
        "New-SshInvocation -Key '/keys/deploy_key' -Target 'root@192.0.2.10' -Command 'current-image'",
    )
    assert r == [
        "-o", "BatchMode=yes",
        "-o", "IdentitiesOnly=yes",
        "-i", "/keys/deploy_key",
        "root@192.0.2.10",
        "current-image",
    ]
    joined = " ".join(r)
    assert "-o BatchMode=yes" in joined
    assert "-o IdentitiesOnly=yes" in joined
    # No secret material: the key PATH is not a secret, but no key CONTENT is
    # ever part of the invocation.
    assert "PRIVATE KEY" not in joined


def test_ssh_invocation_with_verb_args(tmp_path, pwsh):
    r = _lib_json(
        pwsh, tmp_path,
        "New-SshInvocation -Key 'k' -Target 'root@192.0.2.10' -Command 'publish wordgames-5.apk 5 0.4.1 abc'",
    )
    assert r[-1] == "publish wordgames-5.apk 5 0.4.1 abc"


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


def test_container_env_key_is_optional_not_required():
    """N3: WORDGAMES_CONTAINER is informational only — the authoritative
    container name lives in remote-deploy.conf ON UNRAID. deploy.ps1 must NOT
    list it as required (a missing/stale build-box value must never block a
    deploy over dead config)."""
    deploy_ps1, _ = _read_scripts()
    m = re.search(r"\$RequiredEnvKeys\s*=\s*@\(([^)]*)\)", deploy_ps1)
    assert m, "deploy.ps1 has no $RequiredEnvKeys list"
    assert "WORDGAMES_CONTAINER" not in m.group(1), (
        "WORDGAMES_CONTAINER must stay OUT of the required-keys list (N3)"
    )
    # The three real required keys are still enforced.
    for key in ("WORDGAMES_SSH_TARGET", "WORDGAMES_SSH_KEY", "WORDGAMES_PUBLIC_URL"):
        assert key in m.group(1)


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
    the old version:null fixture never exercised)."""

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
            # Cloudflare Access blocks the admin page: 403 (never the app's page).
            self._send(403, "text/plain", b"blocked")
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


def _run_dry_run(tmp_path: Path, pwsh: str, verify_json: str):
    """Set up the temp-tree dry-run world and run deploy.ps1 -DryRun against
    it. Returns (CompletedProcess, stub_log_path). *verify_json* is the canned
    verify JSON the ssh stub answers with — the mismatch test swaps in a
    version whose sha256 disagrees with the served bytes (N5).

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

    port = _free_port()
    server = http.server.ThreadingHTTPServer(("127.0.0.1", port), _StubHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        public_url = f"http://127.0.0.1:{port}"
        key_path = tmp_path / "fake_deploy_key"
        key_path.write_text("not a real key — stub boundary only\n", encoding="utf-8")
        (deploy / ".env.deploy").write_text(
            "# test env — placeholder values only\n"
            f"WORDGAMES_SSH_TARGET={FAKE_SSH_TARGET}\n"
            f"WORDGAMES_SSH_KEY={key_path}\n"
            "WORDGAMES_CONTAINER=wordgames\n"  # optional key (N3): present is fine
            f"WORDGAMES_PUBLIC_URL={public_url}\n",
            encoding="utf-8",
        )

        # --- stub shims ------------------------------------------------------------
        stub_dir = tmp_path / "stub"
        stub_dir.mkdir()
        stub_log = tmp_path / "stub-calls.log"
        for name, content in (("git.bat", STUB_GIT), ("gh.bat", STUB_GH), ("ssh.bat", STUB_SSH)):
            (stub_dir / name).write_bytes(content.replace("\n", "\r\n").encode("utf-8"))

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

        result = subprocess.run(
            [pwsh, "-File", str(deploy / "deploy.ps1"), "-DryRun"],
            capture_output=True, text=True, cwd=str(tmp_path), env=env, timeout=120,
        )
        return result, stub_log
    finally:
        server.shutdown()
        thread.join(timeout=5)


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
        # The remote command is the LAST argv element (see New-SshInvocation).
        verb = line.split()[-1]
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

