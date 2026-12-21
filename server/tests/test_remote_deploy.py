"""Execution tests for ``deploy/unraid/remote-deploy.sh`` (card DEPLOY-1).

POSIX-only module (see ``pytestmark`` below): the script under test is a POSIX
forced-command shell script, and Windows Git Bash execution quirks (PATH
shadowing, un-stubbable curl/sha256sum) make local execution unreliable — the
Ubuntu CI runner is the executor.

The script is shipped deploy logic, so it is exercised for real through a
POSIX shell (the system bash on the ubuntu CI runner), driven exactly the way
SSH drives a forced command: the verb arrives in ``SSH_ORIGINAL_COMMAND`` and
the APK (for ``publish``) arrives on stdin.

External boundaries are stubbed or served for real (AGENTS.md D26 — mock only
external boundaries):

* ``docker`` and ``sqlite3`` are stub scripts in a temp bin dir. They log every
  invocation (tab-separated) and emit canned output; ``docker inspect`` returns
  a realistic inspect fixture (the live container's shape, incl. the real
  ``HostConfig.RestartPolicy`` nesting — review finding B3).
* ``jq`` is NOT stubbed: the tests run the REAL jq binary (preinstalled on the
  Ubuntu CI runner; the system PATH stays available while the stub dir is
  prepended for the docker/sqlite3 stubs). Mocking the script's own jq programs
  with a Python reimplementation was a D26 violation (review finding B4) — it
  hid B3, because the stand-in pattern-matched filter text instead of
  executing the committed filters against the fixture. The committed
  ``CONFIG_FILTER``/``IMAGE_FILTER``/``REGISTRY_FILTER``/``ASSEMBLY_FILTER``
  now execute for real, and the assertions below check their real outputs.
* ``curl`` is NOT stubbed: a real local HTTP server serves the canned
  endpoints and ``HEALTH_URL`` points at it — the real curl (present on the CI
  runner and Unraid) hits it. ``sha256sum`` is likewise the real tool; the
  publish tests compute the expected hash with ``hashlib``.

The script's own logic — argv construction, ordering, secret handling, exit
codes, JSON assembly — is the real, unmodified committed bytes.

The ``backup`` fallback branch (no host sqlite3) is pinned with a PATH that
contains the docker stub but no sqlite3, so the branch is deterministic.
"""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest

# POSIX-only: remote-deploy.sh is a POSIX forced-command shell script. Windows
# Git Bash execution quirks (coreutils prepended to PATH, curl/sha256sum that
# cannot be stubbed) make local execution unreliable; the Ubuntu CI runner is
# the executor (mirrors the chmod-based skip in test_prepush_hook.py).
pytestmark = pytest.mark.skipif(
    sys.platform == "win32",
    reason=(
        "remote-deploy.sh is a POSIX forced-command shell script; Windows "
        "Git Bash execution quirks make it unreliable locally, Ubuntu CI is "
        "the executor"
    ),
)

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "deploy" / "unraid" / "remote-deploy.sh"

# A realistic inspect fixture (the live container's shape, verified 2026-12-13
# and against the Docker Engine API reference — review finding B3): the restart
# policy lives at HostConfig.RestartPolicy{Name, MaximumRetryCount} — NOT a
# "Restart" key, which the old fixture copied from the script's own wrong path
# (that is how B3 slipped through the suite). The revision label is the current
# public commit; the update/rollback tests deploy/restore a DIFFERENT sha and
# assert the revision label tracks it. Cmd is present as on a real inspect but
# is deliberately NOT captured (the image supplies it).
INSPECT_REVISION = "e46d2cb1336d3ec0dfa69eae49617034f5fdeacf"
INSPECT_IMAGE = "ghcr.io/jamesgallagher/wordgames-server:latest"
INSPECT_DIGEST = "ghcr.io/jamesgallagher/wordgames-server@sha256:" + "a" * 64
INSPECT_IMAGE_ID = "sha256:" + "b" * 64
# Secret-looking env values: the script must NEVER echo these to stdout/stderr,
# but must pass them through to docker run (asserted via the stub log).
SECRET_JWT = "super-secret-jwt-value-do-not-log"
SECRET_SMTP = "smtp-pass-do-not-log"
INSPECT_FIXTURE = {
    "Config": {
        "Image": INSPECT_IMAGE,
        "User": "1000:1000",
        "Env": [
            "PATH=/usr/local/bin:/usr/local/sbin:/usr/bin:/bin",
            "DATABASE_URL=sqlite+aiosqlite:////data/wordgames.db",
            "JWT_SECRET=" + SECRET_JWT,
            "SMTP_PASS=" + SECRET_SMTP,
            "SMTP_FROM_NAME=Word Games Admin",  # a value with spaces
            "ADMIN_EMAIL=admin@example.com",
            "SCHEDULER_ENABLED=true",
        ],
        "Cmd": ["/usr/local/bin/python", "-m", "uvicorn", "app.main:app"],
        "Labels": {
            "net.unraid.docker.managed": "dockerman",
            "org.opencontainers.image.revision": INSPECT_REVISION,
            "org.opencontainers.image.source": "https://github.com/jamesgallagher/wordgames",
            "org.opencontainers.image.title": "wordgames",
        },
    },
    "HostConfig": {
        "Binds": [
            "/mnt/user/appdata/wordgames/data:/data",
            "/mnt/user/appdata/wordgames/images:/images",
            "/mnt/user/appdata/wordgames/releases:/releases",
        ],
        "PortBindings": {"8080/tcp": [{"HostIp": "", "HostPort": "8087"}]},
        "RestartPolicy": {"Name": "unless-stopped", "MaximumRetryCount": 0},
        "NetworkMode": "bridge",
    },
    "RepoDigests": [INSPECT_DIGEST],
    "Image": INSPECT_IMAGE_ID,
}

IMAGE_REPO = "ghcr.io/jamesgallagher/wordgames-server"
NEW_SHA = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0"
OLD_SHA = INSPECT_REVISION

PUZZLE_DAY = "2026-12-13"
WRONG_DAY = "2026-12-12"
VERSION_SHA = "d" * 64
GAMES_JSON = json.dumps(
    {
        "registry_version": 4,
        "games": [
            {"key": "connections", "name": "Connections",
             "endpoints": {"puzzle": "/api/puzzle/{date}"}},
            {"key": "wordle", "name": "Wordle",
             "endpoints": {"puzzle": "/api/wordle/{date}"}},
            {"key": "strands", "name": "Strands",
             "endpoints": {"puzzle": "/api/strands/{date}"}},
        ],
        "day_roll_hour": 3,
    }
)
VERSION_JSON = json.dumps(
    {
        "version_code": 5,
        "version_name": "0.5.0",
        "file": "wordgames-5.apk",
        "sha256": VERSION_SHA,
        "size_bytes": 123,
    }
)

FAKE_APK = b"PK\x03\x04" + b"fake apk payload for remote-deploy tests" * 8
# The real sha256sum the publish tests hand the script (the real tool hashes the
# uploaded bytes; the CI runner ships sha256sum so it is not stubbed).
FAKE_APK_SHA = hashlib.sha256(FAKE_APK).hexdigest()


# --- stub scripts (written with LF endings; the POSIX shell runs them via shebang) -----

DOCKER_STUB = """#!/bin/sh
verb="$1"
[ $# -gt 0 ] && shift
{
  printf 'docker\\t%s' "$verb"
  for a in "$@"; do printf '\\t%s' "$a"; done
  printf '\\n'
} >> "$STUB_LOG"
case "$verb" in
  inspect)
    cat "$DOCKER_INSPECT_FIXTURE"
    ;;
  cp)
    # docker cp <container>:<src> <dest>. DOCKER_CP_FAIL emulates a FAILED copy
    # (non-zero exit, no dest file) so the backup copy-verification branch (N4)
    # is testable. On success the dest gets NON-EMPTY content: a real docker cp
    # copies the container's backup bytes, and remote-deploy.sh's backup verb
    # verifies the copy exists and is non-empty before reporting a name.
    if [ -n "${DOCKER_CP_FAIL:-}" ]; then
      exit 1
    fi
    dest="$2"
    [ -n "$dest" ] && printf '%s' "${DOCKER_CP_CONTENT:-container-backup-bytes}" > "$dest"
    ;;
  exec)
    # Emulate the container CLI's output + exit code so scrape-all propagation
    # is testable.
    [ -n "${DOCKER_EXEC_OUTPUT:-}" ] && printf '%s\\n' "$DOCKER_EXEC_OUTPUT"
    exit "${DOCKER_EXEC_EXIT:-0}"
    ;;
esac
exit 0
"""

SQLITE3_STUB = """#!/bin/sh
{
  printf 'sqlite3'
  for a in "$@"; do printf '\\t%s' "$a"; done
  printf '\\n'
} >> "$STUB_LOG"
# Emulate `sqlite3 <db> ".backup '<dest>'"` with a real copy. Knobs (N4):
# SQLITE3_FAIL_EXIT emulates sqlite3 exiting non-zero with no copy made;
# SQLITE3_NO_COPY emulates sqlite3 exiting 0 but leaving no file behind — both
# must make remote-deploy.sh's backup verb fail loudly without a backup name.
if [ -n "${SQLITE3_FAIL_EXIT:-}" ]; then
  exit 1
fi
db="$1"
arg="$2"
dest=$(printf '%s' "$arg" | sed "s/^\\.backup '\\(.*\\)'$/\\1/")
if [ -z "${SQLITE3_NO_COPY:-}" ] && [ -n "$dest" ] && [ -f "$db" ]; then
  cp "$db" "$dest"
fi
exit 0
"""


def _find_bash() -> str | None:
    """The system bash on PATH (the POSIX executor; Ubuntu CI ships it)."""
    return shutil.which("bash")


BASH = _find_bash()


@pytest.fixture(scope="module")
def bash() -> str:
    if BASH is None:
        pytest.fail(
            "no bash found on PATH: cannot execute remote-deploy.sh",
            pytrace=False,
        )
    return BASH


@pytest.fixture(scope="module")
def stub_bin(tmp_path_factory) -> Path:
    """A bin dir with the docker/sqlite3 stubs. Prepended to PATH so they win
    over host tools; the REAL jq, curl and sha256sum resolve from the system
    PATH that stays available (jq is preinstalled on the Ubuntu CI runner —
    stubbing jq with a Python reimplementation was a D26 violation, review
    finding B4: it never executed the committed jq filters, which is how the
    restart-policy bug B3 slipped through)."""
    bin_dir = tmp_path_factory.mktemp("rd-bin")
    for name, content in (
        ("docker", DOCKER_STUB),
        ("sqlite3", SQLITE3_STUB),
    ):
        p = bin_dir / name
        p.write_bytes(content.encode("utf-8"))  # LF, no translation
        os.chmod(p, 0o755)
    return bin_dir


# --- a real local HTTP server for the curl-driven verbs --------------------------


class _StubAPIHandler(BaseHTTPRequestHandler):
    """Serves the canned endpoint bodies the script's curl calls expect."""

    def do_GET(self):  # noqa: N802 — BaseHTTPRequestHandler API
        srv = self.server
        srv.requests.append(self.path)
        path = self.path.split("?")[0]
        status, body = 200, b""
        if path == "/health":
            body = b'{"status": "ok"}'
        elif path == "/api/app/version":
            if getattr(srv, "version_status", 200) == 404:
                status, body = 404, b'{"detail": "no release"}'
            else:
                body = srv.version_json.encode("utf-8")
        elif path == "/api/games":
            body = srv.games_json.encode("utf-8")
        elif path.count("/") == 3 and path.endswith("/today"):
            segment = path.split("/")[2]  # /api/<segment>/today
            day = srv.wrong_day if srv.mismatch_segment == segment else srv.puzzle_day
            body = json.dumps({"date": day}).encode("utf-8")
        else:
            status, body = 404, b"not found"
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):  # noqa: N802 — keep the test output quiet
        pass


@pytest.fixture
def stub_server():
    srv = ThreadingHTTPServer(("127.0.0.1", 0), _StubAPIHandler)
    srv.version_status = 200
    srv.version_json = VERSION_JSON
    srv.games_json = GAMES_JSON
    srv.puzzle_day = PUZZLE_DAY
    srv.wrong_day = WRONG_DAY
    srv.mismatch_segment = None
    srv.requests = []
    thread = threading.Thread(target=srv.serve_forever, daemon=True)
    thread.start()
    try:
        yield srv
    finally:
        srv.shutdown()
        srv.server_close()


def _stub_log(log_path: Path) -> list[list[str]]:
    if not log_path.exists():
        return []
    return [
        line.split("\t")
        for line in log_path.read_text(encoding="utf-8").splitlines()
        if line
    ]


def _docker_calls(log_path: Path) -> list[list[str]]:
    return [c for c in _stub_log(log_path) if c and c[0] == "docker"]


def _run(
    bash: str,
    stub_bin: Path,
    ssh_command: str,
    *,
    app_dir: Path | None = None,
    env_overrides: dict[str, str] | None = None,
    stdin: bytes = b"",
    log_path: Path | None = None,
    fixture_path: Path | None = None,
    path: str | None = None,
) -> subprocess.CompletedProcess:
    """Run the real script the way SSH drives a forced command: the verb in
    SSH_ORIGINAL_COMMAND, the APK (for publish) on stdin, stubs on PATH."""
    env = dict(os.environ)
    if app_dir is not None:
        # Forward-slash paths, as production (Unraid/Linux) uses.
        env["APP_DIR"] = str(app_dir).replace("\\", "/")
    env["SSH_ORIGINAL_COMMAND"] = ssh_command
    env["PATH"] = (
        path if path is not None else str(stub_bin) + os.pathsep + env.get("PATH", "")
    )
    if log_path is not None:
        env["STUB_LOG"] = str(log_path)
    if fixture_path is not None:
        env["DOCKER_INSPECT_FIXTURE"] = str(fixture_path)
    # The real curl must reach the local stub server directly, never a system
    # proxy (harmless when none is set).
    env["NO_PROXY"] = "127.0.0.1,localhost"
    env["no_proxy"] = "127.0.0.1,localhost"
    if env_overrides:
        env.update(env_overrides)
    proc = subprocess.run(
        [bash, str(SCRIPT)], env=env, input=stdin, capture_output=True, timeout=120
    )
    return subprocess.CompletedProcess(
        proc.args,
        proc.returncode,
        proc.stdout.decode("utf-8", "replace"),
        proc.stderr.decode("utf-8", "replace"),
    )


def _health_url(srv) -> str:
    return f"http://127.0.0.1:{srv.server_address[1]}/health"


def _make_db(path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with sqlite3.connect(path) as conn:
        conn.execute("CREATE TABLE puzzles (id INTEGER PRIMARY KEY, puzzle_date TEXT)")
        conn.executemany(
            "INSERT INTO puzzles (puzzle_date) VALUES (?)",
            [("2026-12-08",), ("2026-12-09",)],
        )
        conn.commit()


def _appdata(tmp_path: Path, *, with_db: bool = True) -> Path:
    app_dir = tmp_path / "appdata"
    (app_dir / "data").mkdir(parents=True, exist_ok=True)
    (app_dir / "backups").mkdir(exist_ok=True)
    (app_dir / "releases").mkdir(exist_ok=True)
    if with_db:
        _make_db(app_dir / "data" / "wordgames.db")
    return app_dir


# --- ping / usage ----------------------------------------------------------------


def test_ping_prints_ok(bash, stub_bin, tmp_path):
    log = tmp_path / "stub.log"
    result = _run(bash, stub_bin, "ping", log_path=log)
    assert result.returncode == 0, result.stderr
    assert result.stdout.strip() == "ok"


def test_unknown_verb_rejected_with_usage(bash, stub_bin, tmp_path):
    result = _run(bash, stub_bin, "bogus-verb")
    assert result.returncode == 2
    assert "usage" in result.stderr.lower()


def test_empty_command_rejected(bash, stub_bin, tmp_path):
    """A normal-shell SSH attempt arrives as an empty SSH_ORIGINAL_COMMAND."""
    result = _run(bash, stub_bin, "")
    assert result.returncode == 2
    assert "usage" in result.stderr.lower()


# --- current-image ---------------------------------------------------------------


def test_current_image_prints_three_lines(bash, stub_bin, tmp_path):
    fixture = tmp_path / "inspect.json"
    fixture.write_text(json.dumps([INSPECT_FIXTURE]), encoding="utf-8")
    result = _run(bash, stub_bin, "current-image", fixture_path=fixture)
    assert result.returncode == 0, result.stderr
    lines = result.stdout.strip().splitlines()
    assert lines == [
        f"image={INSPECT_IMAGE}",
        f"digest={INSPECT_DIGEST}",
        f"revision={INSPECT_REVISION}",
    ]


# --- update ----------------------------------------------------------------------


def test_update_sequence_and_preserved_config(bash, stub_bin, tmp_path, stub_server):
    app_dir = _appdata(tmp_path)
    log = tmp_path / "stub.log"
    fixture = tmp_path / "inspect.json"
    fixture.write_text(json.dumps([INSPECT_FIXTURE]), encoding="utf-8")

    result = _run(
        bash, stub_bin, f"update {NEW_SHA}",
        app_dir=app_dir, log_path=log, fixture_path=fixture,
        env_overrides={"HEALTH_URL": _health_url(stub_server)},
    )
    assert result.returncode == 0, result.stderr
    assert result.stdout.strip() == f"revision={NEW_SHA}"

    calls = _docker_calls(log)
    verbs = [c[1] for c in calls]
    # pull BEFORE stop/rm; run last.
    assert verbs.index("pull") < verbs.index("stop")
    assert verbs.index("stop") < verbs.index("rm")
    assert verbs.index("rm") < verbs.index("run")
    assert verbs[0] == "pull"
    # the pinned tag was pulled
    pull = next(c for c in calls if c[1] == "pull")
    assert pull[2] == f"{IMAGE_REPO}:{NEW_SHA}"

    run = next(c for c in calls if c[1] == "run")
    args = run[2:]
    # name + detached + pinned image tag
    assert "-d" in args
    assert "--name" in args and "wordgames" in args
    assert f"{IMAGE_REPO}:{NEW_SHA}" in args
    # preserved user / restart / network. The restart assertion is LOAD-BEARING
    # for B3: it is derived by the REAL jq from HostConfig.RestartPolicy.Name —
    # reverting the filter fix (the non-existent HostConfig.Restart path) drops
    # --restart entirely and this test fails.
    assert "--user" in args and "1000:1000" in args
    assert "--restart" in args and "unless-stopped" in args
    assert "--network" in args and "bridge" in args
    # preserved binds (one -v per bind)
    for bind in INSPECT_FIXTURE["HostConfig"]["Binds"]:
        assert "-v" in args and bind in args
    # preserved port mapping: host 8087 -> container 8080 (slash stripped)
    assert "-p" in args and "8087:8080" in args
    # preserved env (including the space-bearing value as ONE argv element)
    for e in INSPECT_FIXTURE["Config"]["Env"]:
        assert e in args, f"env {e!r} not passed through"
    assert "SMTP_FROM_NAME=Word Games Admin" in args
    # preserved labels incl. dockerman; revision label tracks the DEPLOYED sha
    assert "net.unraid.docker.managed=dockerman" in args
    assert (
        "org.opencontainers.image.source=https://github.com/jamesgallagher/wordgames"
        in args
    )
    assert f"org.opencontainers.image.revision={NEW_SHA}" in args
    assert f"org.opencontainers.image.revision={INSPECT_REVISION}" not in args

    # secrets passed through to docker run but NEVER echoed to stdout/stderr.
    # The stub log records whole argv elements, so the secret rides inside the
    # full "JWT_SECRET=<value>" element — never as a bare value, never in output.
    combined = result.stdout + result.stderr
    assert SECRET_JWT not in combined
    assert SECRET_SMTP not in combined
    assert f"JWT_SECRET={SECRET_JWT}" in args
    assert f"SMTP_PASS={SECRET_SMTP}" in args


def test_update_preserves_on_failure_restart_with_retry_count(
    bash, stub_bin, tmp_path, stub_server
):
    """B3: Docker's real inspect schema is HostConfig.RestartPolicy{Name,
    MaximumRetryCount}. The REAL jq (not a stand-in) runs the committed
    CONFIG_FILTER: on-failure with MaximumRetryCount > 0 must reach docker run
    as --restart on-failure:<count>; a zero count keeps the bare policy name.
    Reverting the filter fix (reading the non-existent HostConfig.Restart)
    drops the restart line entirely and this test fails."""
    app_dir = _appdata(tmp_path)

    # Case 1: on-failure with a retry count -> on-failure:5
    log = tmp_path / "stub.log"
    of = json.loads(json.dumps([INSPECT_FIXTURE]))[0]
    of["HostConfig"]["RestartPolicy"] = {"Name": "on-failure", "MaximumRetryCount": 5}
    fixture = tmp_path / "inspect-onfailure.json"
    fixture.write_text(json.dumps([of]), encoding="utf-8")
    result = _run(
        bash, stub_bin, f"update {NEW_SHA}",
        app_dir=app_dir, log_path=log, fixture_path=fixture,
        env_overrides={"HEALTH_URL": _health_url(stub_server)},
    )
    assert result.returncode == 0, result.stderr
    run = next(c for c in _docker_calls(log) if c[1] == "run")
    args = run[2:]
    assert "--restart" in args, f"restart policy lost: {args}"
    assert args[args.index("--restart") + 1] == "on-failure:5"

    # Case 2: on-failure with zero retries -> bare policy name (docker default)
    log2 = tmp_path / "stub2.log"
    of0 = json.loads(json.dumps([INSPECT_FIXTURE]))[0]
    of0["HostConfig"]["RestartPolicy"] = {"Name": "on-failure", "MaximumRetryCount": 0}
    fixture2 = tmp_path / "inspect-onfailure0.json"
    fixture2.write_text(json.dumps([of0]), encoding="utf-8")
    result2 = _run(
        bash, stub_bin, f"update {NEW_SHA}",
        app_dir=app_dir, log_path=log2, fixture_path=fixture2,
        env_overrides={"HEALTH_URL": _health_url(stub_server)},
    )
    assert result2.returncode == 0, result2.stderr
    run2 = next(c for c in _docker_calls(log2) if c[1] == "run")
    args2 = run2[2:]
    assert "--restart" in args2, f"restart policy lost: {args2}"
    assert args2[args2.index("--restart") + 1] == "on-failure"


def test_update_rejects_bad_sha(bash, stub_bin, tmp_path):
    app_dir = _appdata(tmp_path)
    log = tmp_path / "stub.log"
    result = _run(bash, stub_bin, "update not-a-sha", app_dir=app_dir, log_path=log)
    assert result.returncode == 2
    assert "40 lowercase hex" in result.stderr
    assert _docker_calls(log) == []  # nothing executed before validation


# --- publish ---------------------------------------------------------------------


def test_publish_success_manifest_and_cleanup(bash, stub_bin, tmp_path):
    app_dir = _appdata(tmp_path)
    releases = app_dir / "releases"
    # a pre-existing older APK that must be removed after the manifest lands
    old = releases / "wordgames-4.apk"
    old.write_bytes(b"old apk")
    old_manifest = releases / "wordgames.json"
    old_manifest.write_text('{"versionCode":4}', encoding="utf-8")

    file = "wordgames-5.apk"
    result = _run(
        bash, stub_bin, f"publish {file} 5 0.5.0 {FAKE_APK_SHA}",
        app_dir=app_dir, stdin=FAKE_APK,
    )
    assert result.returncode == 0, result.stderr
    assert result.stdout.strip() == f"published {file} (5) {FAKE_APK_SHA}"

    published = releases / file
    assert published.exists()
    assert published.read_bytes() == FAKE_APK
    manifest = json.loads((releases / "wordgames.json").read_text(encoding="utf-8"))
    assert list(manifest) == ["versionCode", "versionName", "file", "sha256", "sizeBytes"]
    assert manifest["versionCode"] == 5
    assert manifest["versionName"] == "0.5.0"
    assert manifest["file"] == file
    assert manifest["sha256"] == FAKE_APK_SHA
    assert manifest["sizeBytes"] == len(FAKE_APK)
    # the older APK is removed; the .upload temp is gone
    assert not old.exists()
    assert not (releases / f"{file}.upload").exists()
    assert not (releases / "wordgames.json.new").exists()
    # ordering: the manifest is written no earlier than the APK
    assert (releases / "wordgames.json").stat().st_mtime >= published.stat().st_mtime


def test_publish_sha_mismatch_leaves_old_state(bash, stub_bin, tmp_path):
    app_dir = _appdata(tmp_path)
    releases = app_dir / "releases"
    old = releases / "wordgames-4.apk"
    old.write_bytes(b"old apk")
    old_manifest = releases / "wordgames.json"
    old_manifest.write_text('{"versionCode":4}', encoding="utf-8")

    wrong_sha = "e" * 64
    result = _run(
        bash, stub_bin, f"publish wordgames-5.apk 5 0.5.0 {wrong_sha}",
        app_dir=app_dir, stdin=FAKE_APK,
    )
    assert result.returncode != 0
    assert "mismatch" in result.stderr
    # old state untouched: old apk + old manifest remain, no new apk, temp removed
    assert old.exists()
    assert json.loads(old_manifest.read_text(encoding="utf-8"))["versionCode"] == 4
    assert not (releases / "wordgames-5.apk").exists()
    assert not (releases / "wordgames-5.apk.upload").exists()


def test_publish_rejects_bad_versioncode_and_filename(bash, stub_bin, tmp_path):
    app_dir = _appdata(tmp_path)
    # versionCode not positive-integer
    r1 = _run(bash, stub_bin, f"publish wordgames-0.apk 0 0.5.0 {FAKE_APK_SHA}",
              app_dir=app_dir, stdin=FAKE_APK)
    assert r1.returncode == 2
    assert "positive integer" in r1.stderr
    # file name does not match wordgames-<versionCode>.apk
    r2 = _run(bash, stub_bin, f"publish wrong-name.apk 5 0.5.0 {FAKE_APK_SHA}",
              app_dir=app_dir, stdin=FAKE_APK)
    assert r2.returncode == 2
    assert "wordgames-" in r2.stderr
    # versionName with a disallowed character
    r3 = _run(bash, stub_bin, f"publish wordgames-5.apk 5 0.5.0! {FAKE_APK_SHA}",
              app_dir=app_dir, stdin=FAKE_APK)
    assert r3.returncode == 2


# --- backup ----------------------------------------------------------------------


def _norm(p: str) -> str:
    """Normalise Windows path separators so a script-built mixed-separator path
    ("C:\\...\\appdata/data/wordgames.db") compares equal to a Python Path."""
    return str(p).replace("\\", "/")


def test_backup_sqlite3_branch(bash, stub_bin, tmp_path):
    app_dir = _appdata(tmp_path)
    db = app_dir / "data" / "wordgames.db"
    log = tmp_path / "stub.log"
    result = _run(bash, stub_bin, "backup", app_dir=app_dir, log_path=log)
    assert result.returncode == 0, result.stderr
    # the host sqlite3 stub ran with .backup
    sqlite_calls = [c for c in _stub_log(log) if c and c[0] == "sqlite3"]
    assert len(sqlite_calls) == 1
    assert _norm(sqlite_calls[0][1]) == _norm(db)
    assert sqlite_calls[0][2].startswith(".backup '")
    # the backup is a real copy
    backups = sorted((app_dir / "backups").glob("wordgames-*.db"))
    assert len(backups) == 1
    assert backups[0].read_bytes() == db.read_bytes()
    assert f"backup {backups[0].name}" in result.stdout


def test_backup_docker_exec_fallback(bash, stub_bin, tmp_path):
    """No host sqlite3 on PATH -> the container-side backup API branch runs."""
    app_dir = _appdata(tmp_path)
    log = tmp_path / "stub.log"
    # a bin dir with ONLY the docker stub (no sqlite3), so command -v sqlite3
    # fails and the fallback branch is taken.
    fallback_bin = tmp_path / "fallback-bin"
    fallback_bin.mkdir()
    docker_stub = fallback_bin / "docker"
    docker_stub.write_bytes(DOCKER_STUB.encode("utf-8"))
    os.chmod(docker_stub, 0o755)

    result = _run(
        bash, stub_bin, "backup", app_dir=app_dir, log_path=log,
        path=str(fallback_bin),
    )
    assert result.returncode == 0, result.stderr
    calls = _docker_calls(log)
    verbs = [c[1] for c in calls]
    assert verbs == ["exec", "cp", "exec"]
    # first exec runs the python sqlite3 backup API inside the container
    assert "python3" in calls[0] and "-c" in calls[0]
    assert any("/data/wordgames.db" in a for a in calls[0])
    # cp pulls the temp out to the backups dir
    assert calls[1][2] == "wordgames:/data/.wg-backup-tmp"
    # second exec removes the temp
    assert "rm" in calls[2] and "-f" in calls[2]
    assert "backup wordgames-" in result.stdout


def test_backup_sqlite3_failure_reports_no_name(bash, stub_bin, tmp_path):
    """N4: the backup verb must verify the copy landed. A sqlite3 stub that
    exits non-zero (no file) or exits 0 but leaves no file behind must make
    the verb fail loudly — a backup NAME is only printed when the deploy can
    actually restore it."""
    app_dir = _appdata(tmp_path)

    # Case 1: sqlite3 exits non-zero, no file produced.
    result = _run(bash, stub_bin, "backup", app_dir=app_dir,
                  env_overrides={"SQLITE3_FAIL_EXIT": "1"})
    assert result.returncode != 0
    assert "backup FAILED" in result.stderr
    assert "backup wordgames-" not in result.stdout, "failure reported a backup name"
    assert not list((app_dir / "backups").glob("wordgames-*.db"))

    # Case 2: sqlite3 exits 0 but leaves no file behind.
    result2 = _run(bash, stub_bin, "backup", app_dir=app_dir,
                   env_overrides={"SQLITE3_NO_COPY": "1"})
    assert result2.returncode != 0
    assert "backup FAILED" in result2.stderr
    assert "backup wordgames-" not in result2.stdout, "failure reported a backup name"
    assert not list((app_dir / "backups").glob("wordgames-*.db"))


def test_backup_docker_cp_failure_reports_no_name(bash, stub_bin, tmp_path):
    """N4 fallback branch: a docker cp that fails (non-zero exit, no dest file)
    must fail the backup verb loudly — no backup name, no restore lie."""
    app_dir = _appdata(tmp_path)
    log = tmp_path / "stub.log"
    # A bin dir with ONLY the docker stub (no sqlite3), so the container-side
    # fallback branch is taken deterministically.
    fallback_bin = tmp_path / "fallback-bin"
    fallback_bin.mkdir()
    docker_stub = fallback_bin / "docker"
    docker_stub.write_bytes(DOCKER_STUB.encode("utf-8"))
    os.chmod(docker_stub, 0o755)

    result = _run(
        bash, stub_bin, "backup", app_dir=app_dir, log_path=log,
        path=str(fallback_bin),
        env_overrides={"DOCKER_CP_FAIL": "1"},
    )
    assert result.returncode != 0
    assert "backup FAILED" in result.stderr
    assert "backup wordgames-" not in result.stdout, "failure reported a backup name"
    assert not list((app_dir / "backups").glob("wordgames-*.db"))


def test_backup_prunes_to_last_ten(bash, stub_bin, tmp_path):
    app_dir = _appdata(tmp_path)
    backups = app_dir / "backups"
    now = time.time()
    names = []
    for i in range(1, 13):
        name = f"wordgames-20200101-{i:06d}.db"
        names.append(name)
        (backups / name).write_text("placeholder", encoding="utf-8")
        # stagger mtimes: file 1 oldest, file 12 newest of the pre-existing set
        os.utime(backups / name, (now - (13 - i) * 3600, now - (13 - i) * 3600))

    result = _run(bash, stub_bin, "backup", app_dir=app_dir)
    assert result.returncode == 0, result.stderr

    remaining = sorted(p.name for p in backups.glob("wordgames-*.db"))
    # 12 pre-existing + 1 new = 13; keep the newest 10 -> the 3 oldest are pruned
    assert len(remaining) == 10, remaining
    assert names[0] not in remaining  # oldest
    assert names[1] not in remaining
    assert names[2] not in remaining
    assert names[11] in remaining     # newest pre-existing survives
    # the run's own fresh backup is present
    fresh = [n for n in remaining if n not in names]
    assert len(fresh) == 1


def test_backup_missing_database_fails(bash, stub_bin, tmp_path):
    app_dir = tmp_path / "appdata"
    (app_dir / "data").mkdir(parents=True)  # no wordgames.db
    result = _run(bash, stub_bin, "backup", app_dir=app_dir)
    assert result.returncode != 0
    assert "no database at" in result.stderr
    assert not (app_dir / "backups").exists() or not list(
        (app_dir / "backups").glob("wordgames-*.db")
    )


# --- verify ----------------------------------------------------------------------


def test_verify_ok(bash, stub_bin, tmp_path, stub_server):
    result = _run(
        bash, stub_bin, "verify",
        env_overrides={"HEALTH_URL": _health_url(stub_server)},
    )
    assert result.returncode == 0, result.stderr
    out = json.loads(result.stdout)
    assert set(out) == {"health", "version", "games", "puzzle_day", "checks", "ok"}
    assert out["health"] == {"status": "ok"}
    assert out["puzzle_day"] == PUZZLE_DAY
    assert out["ok"] is True
    assert len(out["checks"]) == 3
    for check in out["checks"]:
        assert set(check) == {"game", "path", "today", "match"}
        assert check["match"] is True
        assert check["today"] == PUZZLE_DAY
    games = {c["game"]: c["path"] for c in out["checks"]}
    assert games == {
        "connections": "/api/puzzle/today",
        "wordle": "/api/wordle/today",
        "strands": "/api/strands/today",
    }


def test_verify_mismatch_exits_one(bash, stub_bin, tmp_path, stub_server):
    stub_server.mismatch_segment = "wordle"  # /api/wordle/today returns the wrong day
    result = _run(
        bash, stub_bin, "verify",
        env_overrides={"HEALTH_URL": _health_url(stub_server)},
    )
    assert result.returncode == 1
    out = json.loads(result.stdout)
    assert out["ok"] is False
    wordle = next(c for c in out["checks"] if c["game"] == "wordle")
    assert wordle["match"] is False
    assert wordle["today"] == WRONG_DAY


def test_verify_version_404_tolerated(bash, stub_bin, tmp_path, stub_server):
    stub_server.version_status = 404
    result = _run(
        bash, stub_bin, "verify",
        env_overrides={"HEALTH_URL": _health_url(stub_server)},
    )
    assert result.returncode == 0, result.stderr
    out = json.loads(result.stdout)
    assert out["version"] is None
    assert out["ok"] is True


# --- rollback --------------------------------------------------------------------


def test_rollback_sequence_restores_db_and_old_image(
    bash, stub_bin, tmp_path, stub_server
):
    app_dir = _appdata(tmp_path)
    db = app_dir / "data" / "wordgames.db"
    backups = app_dir / "backups"
    backup_name = "wordgames-20260101-000000.db"
    backup_content = b"RESTORED-DATABASE-CONTENT"
    (backups / backup_name).write_bytes(backup_content)
    # the live DB has different content
    db.write_bytes(b"CURRENT-DATABASE-CONTENT")

    log = tmp_path / "stub.log"
    fixture = tmp_path / "inspect.json"
    fixture.write_text(json.dumps([INSPECT_FIXTURE]), encoding="utf-8")

    result = _run(
        bash, stub_bin, f"rollback {OLD_SHA} {backup_name}",
        app_dir=app_dir, log_path=log, fixture_path=fixture,
        env_overrides={"HEALTH_URL": _health_url(stub_server)},
    )
    assert result.returncode == 0, result.stderr
    assert f"revision={OLD_SHA}" in result.stdout
    assert f"restored={backup_name}" in result.stdout

    calls = _docker_calls(log)
    verbs = [c[1] for c in calls]
    assert verbs.index("pull") < verbs.index("stop")
    assert verbs.index("stop") < verbs.index("rm")
    assert verbs.index("rm") < verbs.index("run")
    run = next(c for c in calls if c[1] == "run")
    args = run[2:]
    assert f"{IMAGE_REPO}:{OLD_SHA}" in args
    assert f"org.opencontainers.image.revision={OLD_SHA}" in args
    # the DB was restored from the backup (host-side cp while stopped)
    assert db.read_bytes() == backup_content
    # health was checked after the recreate (the real curl hit /health)
    assert "/health" in stub_server.requests


def test_rollback_rejects_bad_backup_name(bash, stub_bin, tmp_path):
    app_dir = _appdata(tmp_path)
    log = tmp_path / "stub.log"
    result = _run(
        bash, stub_bin, f"rollback {OLD_SHA} evil-name.db",
        app_dir=app_dir, log_path=log,
    )
    assert result.returncode == 2
    assert "wordgames-" in result.stderr
    # validation fails before any docker call
    assert _docker_calls(log) == []


def test_rollback_rejects_missing_backup(bash, stub_bin, tmp_path):
    app_dir = _appdata(tmp_path)
    log = tmp_path / "stub.log"
    result = _run(
        bash, stub_bin, f"rollback {OLD_SHA} wordgames-20260101-000000.db",
        app_dir=app_dir, log_path=log,
    )
    assert result.returncode == 2
    assert "no such backup" in result.stderr
    assert _docker_calls(log) == []


# --- scrape-all ------------------------------------------------------------------


def test_scrape_all_propagates_output_and_exit(bash, stub_bin, tmp_path):
    """docker exec runs the committed CLI inside the container; its output and
    exit code propagate so deploy.ps1 sees the per-game summary + the 0/1."""
    app_dir = _appdata(tmp_path)
    log = tmp_path / "stub.log"
    result = _run(
        bash, stub_bin, "scrape-all", app_dir=app_dir, log_path=log,
        env_overrides={
            "DOCKER_EXEC_OUTPUT": "connections: succeeded\nwordle: succeeded\nstrands: succeeded",
            "DOCKER_EXEC_EXIT": "1",
        },
    )
    calls = _docker_calls(log)
    assert len(calls) == 1
    assert calls[0][1] == "exec"
    assert calls[0][2] == "wordgames"
    assert calls[0][3:] == ["python", "-m", "app.cli", "scrape", "--all"]
    # the CLI's exit code and output are propagated, not swallowed
    assert result.returncode == 1
    assert "connections: succeeded" in result.stdout
    assert "strands: succeeded" in result.stdout