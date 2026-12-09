"""Execution tests for ``deploy/unraid/backup.sh`` (Stage A5).

The backup script is shipped deploy logic, so it is exercised for real: each
test runs it through a POSIX shell (Git Bash on the Windows dev/CI runner)
against a temporary appdata tree, with a real SQLite database file. No mocks.

Environment nuance: the script prefers ``sqlite3 .backup`` and falls back to
``cp`` when ``sqlite3`` is absent (Unraid may not ship it). This runner does
have a ``sqlite3`` on the Windows PATH, so the tests run the script with
``PATH=/usr/bin:/bin`` (the shell's own coreutils) which pins the documented
``cp`` fallback deterministically; the test asserts sqlite3 really is absent so
the branch under test is the one that ran.

What is not tested here: Docker mount/ownership behaviour (no Docker on this
runner) - see ``test_deploy_artifacts.py`` for the static UID assertions.
"""

from __future__ import annotations

import os
import re
import shutil
import sqlite3
import subprocess
import time
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parents[2]
BACKUP_SCRIPT = REPO_ROOT / "deploy" / "unraid" / "backup.sh"

# Path used for the shell inside the script: the shell's own coreutils only, so
# no host sqlite3 leaks in and the `cp` fallback is the branch that runs.
SCRIPT_PATH = "/usr/bin:/bin"

BACKUP_NAME = re.compile(r"^wordgames-\d{4}-\d{2}-\d{2}-\d{4}\.db$")


def _find_bash() -> str | None:
    """First working POSIX bash: PATH, then the usual Git Bash install dirs."""
    candidates: list[str] = []
    which = shutil.which("bash")
    if which:
        candidates.append(which)
    candidates.extend(
        (
            r"C:\Program Files\Git\bin\bash.exe",
            r"C:\Program Files\Git\usr\bin\bash.exe",
            r"C:\Program Files (x86)\Git\bin\bash.exe",
        )
    )
    for candidate in candidates:
        # The System32/WindowsApps "bash" is the WSL relay, which is not a
        # working POSIX shell for a Windows path here.
        if "System32" in candidate or "WindowsApps" in candidate:
            continue
        if not Path(candidate).exists():
            continue
        try:
            probe = subprocess.run(
                [candidate, "--version"], capture_output=True, text=True, timeout=30
            )
        except OSError:
            continue
        if probe.returncode == 0 and "bash" in probe.stdout.lower():
            return candidate
    return None


BASH = _find_bash()


@pytest.fixture(scope="module")
def bash() -> str:
    if BASH is None:
        pytest.fail(
            "no POSIX bash found (Git Bash expected): cannot execute backup.sh",
            pytrace=False,
        )
    return BASH


def _script_env(app_dir: Path, keep_days: int | None = None) -> dict[str, str]:
    env = dict(os.environ)
    env["APP_DIR"] = app_dir.as_posix()
    env["PATH"] = SCRIPT_PATH
    env.pop("DB", None)  # never inherit a stray override
    if keep_days is not None:
        env["KEEP_DAYS"] = str(keep_days)
    return env


def _run_backup(
    bash_bin: str, app_dir: Path, keep_days: int | None = None
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [bash_bin, BACKUP_SCRIPT.as_posix()],
        env=_script_env(app_dir, keep_days),
        capture_output=True,
        text=True,
        timeout=120,
    )


def _make_database(path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with sqlite3.connect(path) as conn:
        conn.execute("CREATE TABLE puzzles (id INTEGER PRIMARY KEY, puzzle_date TEXT)")
        conn.executemany(
            "INSERT INTO puzzles (puzzle_date) VALUES (?)",
            [("2026-12-08",), ("2026-12-09",)],
        )
        conn.commit()


def _backups(app_dir: Path) -> list[Path]:
    directory = app_dir / "backups"
    if not directory.is_dir():
        return []
    return sorted(directory.glob("wordgames-*.db"))


def test_sqlite3_is_absent_so_the_cp_fallback_is_under_test(bash):
    """The fallback branch is chosen deterministically, not by luck."""
    probe = subprocess.run(
        [bash, "-c", "command -v sqlite3"],
        env=_script_env(Path("/tmp")),
        capture_output=True,
        text=True,
        timeout=60,
    )
    assert probe.returncode != 0, "sqlite3 unexpectedly on the script PATH"
    assert not probe.stdout.strip()


def test_missing_database_fails_loudly_and_writes_nothing(bash, tmp_path):
    app_dir = tmp_path / "appdata"
    app_dir.mkdir()  # appdata exists; data/wordgames.db does not

    result = _run_backup(bash, app_dir)

    assert result.returncode != 0, "a missing database must fail the script"
    assert "backup FAILED" in result.stderr
    assert "no database at" in result.stderr
    assert _backups(app_dir) == []
    assert not (app_dir / "backups").exists(), (
        "no backup directory should be created when there is nothing to back up"
    )


def test_backup_creates_a_timestamped_byte_identical_copy(bash, tmp_path):
    app_dir = tmp_path / "appdata"
    database = app_dir / "data" / "wordgames.db"
    _make_database(database)
    source_bytes = database.read_bytes()

    result = _run_backup(bash, app_dir)

    assert result.returncode == 0, result.stderr
    assert "backup ok:" in result.stdout
    backups = _backups(app_dir)
    assert len(backups) == 1, backups
    assert BACKUP_NAME.match(backups[0].name), backups[0].name
    assert backups[0].read_bytes() == source_bytes, "the backup is a copy, not a stub"
    # The copy is a usable SQLite database with the same rows.
    with sqlite3.connect(backups[0]) as conn:
        rows = conn.execute("SELECT puzzle_date FROM puzzles ORDER BY id").fetchall()
    assert rows == [("2026-12-08",), ("2026-12-09",)]


def test_pruning_removes_old_backups_and_keeps_recent_ones(bash, tmp_path):
    app_dir = tmp_path / "appdata"
    _make_database(app_dir / "data" / "wordgames.db")
    backups_dir = app_dir / "backups"
    backups_dir.mkdir()

    old = backups_dir / "wordgames-2020-01-01-0300.db"
    recent = backups_dir / "wordgames-2026-12-09-0300.db"
    unrelated = backups_dir / "notes.txt"
    for path in (old, recent, unrelated):
        path.write_text("placeholder", encoding="utf-8")

    # Age the files: 40 days old is past KEEP_DAYS=14, 1 day old is inside it.
    now = time.time()
    os.utime(old, (now - 40 * 86400, now - 40 * 86400))
    os.utime(recent, (now - 86400, now - 86400))

    result = _run_backup(bash, app_dir, keep_days=14)

    assert result.returncode == 0, result.stderr
    assert not old.exists(), "a backup older than KEEP_DAYS must be pruned"
    assert old.name in result.stdout, "pruned backup is reported"
    assert recent.exists(), "a recent backup must be kept"
    assert unrelated.exists(), "only wordgames-*.db files are pruned"
    # The run's own fresh backup is there as well, so recent ones survive.
    names = [p.name for p in _backups(app_dir)]
    assert recent.name in names
    assert len(names) == 2, names
