"""Regression tests for the pre-push privacy hook (``.githooks/pre-push``).

The hook runs ``.github/privacy-check.py`` against a git-ignored terms file and
must BLOCK a push that would add a private term, FAIL CLOSED when the terms file
is missing, comments-only, or unreadable (unless ``WG_ALLOW_NO_PRIVACY_TERMS=1``
explicitly allows skipping), and ALLOW clean pushes. When it blocks, the output
must NOT contain the matched term text or the term itself — only the commit,
file, line number and pattern number.

These tests invoke the real hook through bash (Git Bash on Windows, the system
bash on the ubuntu CI runner) against a throwaway git repo, so the behaviour is
proven, not asserted.

No mocks: the hook, ``privacy-check.py``, git and a real Python interpreter are
all real. The terms file is always a temp file via ``WG_PRIVACY_TERMS_FILE`` —
the repo's own ``.privacy-terms`` (which the user fills in) is never touched.
"""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parents[2]
HOOK = REPO_ROOT / ".githooks" / "pre-push"
PRIVACY_CHECK = REPO_ROOT / ".github" / "privacy-check.py"

# The throwaway commit's added line contains this; "marker term" matches it.
MARKER = "a marker term lives here"
# A push of a brand-new branch: the remote sha is all zeros, so privacy-check
# falls back to scanning just the pushed commit.
ZEROS = "0" * 40


def _find_bash() -> str | None:
    """First working POSIX bash: PATH, then the usual Git Bash install dirs.

    Mirrors ``test_backup.py``: the System32/WindowsApps "bash" is the WSL relay
    (not a working POSIX shell for Windows paths here), so it is skipped.
    """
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
            "no POSIX bash found (Git Bash expected): cannot run the hook",
            pytrace=False,
        )
    return BASH


def _git(repo: Path, *args: str) -> None:
    subprocess.run(["git", *args], cwd=repo, check=True, capture_output=True)


def _git_out(repo: Path, *args: str) -> str:
    return subprocess.run(
        ["git", *args], cwd=repo, capture_output=True, text=True
    ).stdout.strip()


@pytest.fixture
def hook_repo(tmp_path: Path):
    """A throwaway git repo the hook can run in: the real privacy-check.py copied
    to ``.github/`` (the hook resolves it from the repo top-level) plus one commit
    whose added line contains ``MARKER``. Returns ``(repo_dir, commit_sha)``."""
    repo = tmp_path / "repo"
    repo.mkdir()
    _git(repo, "init", "-q")
    _git(repo, "config", "user.email", "tester@example.com")
    _git(repo, "config", "user.name", "Tester")
    gh = repo / ".github"
    gh.mkdir()
    shutil.copy(PRIVACY_CHECK, gh / "privacy-check.py")
    (repo / "note.txt").write_text(MARKER + "\n", encoding="utf-8")
    _git(repo, "add", "-A")
    _git(repo, "commit", "-q", "-m", "marker commit")
    sha = _git_out(repo, "rev-parse", "HEAD")
    return repo, sha


def _run_hook(
    bash: str,
    repo: Path,
    sha: str,
    terms_path: Path,
    extra_env: dict[str, str] | None = None,
) -> int:
    """Invoke the real hook in *repo*, simulating a push of *sha* as a new branch
    (remote sha = all zeros). Returns the hook's exit code (0 = allow, 1 = block).
    """
    stdin = f"refs/heads/main {sha} refs/heads/main {ZEROS}\n"
    env = dict(os.environ)
    env["WG_PRIVACY_TERMS_FILE"] = str(terms_path)
    if extra_env:
        env.update(extra_env)
    proc = subprocess.run(
        [bash, str(HOOK)],
        cwd=repo,
        input=stdin,
        capture_output=True,
        text=True,
        env=env,
        timeout=120,
    )
    return proc.returncode


def _run_hook_captured(
    bash: str,
    repo: Path,
    sha: str,
    terms_path: Path,
    extra_env: dict[str, str] | None = None,
) -> tuple[int, str, str]:
    """Like ``_run_hook`` but also returns (stdout, stderr) for output inspection."""
    stdin = f"refs/heads/main {sha} refs/heads/main {ZEROS}\n"
    env = dict(os.environ)
    env["WG_PRIVACY_TERMS_FILE"] = str(terms_path)
    if extra_env:
        env.update(extra_env)
    proc = subprocess.run(
        [bash, str(HOOK)],
        cwd=repo,
        input=stdin,
        capture_output=True,
        text=True,
        env=env,
        timeout=120,
    )
    return proc.returncode, proc.stdout, proc.stderr


# --- Fail-closed on missing / comments-only terms ---------------------------


def test_missing_terms_file_blocks(bash, hook_repo, tmp_path):
    """No terms file -> BLOCK (fail closed). A privacy gate must never silently
    allow a push it could not check."""
    repo, sha = hook_repo
    assert _run_hook(bash, repo, sha, tmp_path / "does-not-exist") == 1


def test_comments_only_terms_blocks(bash, hook_repo, tmp_path):
    """A terms file with only blank/# lines has no active term -> BLOCK."""
    repo, sha = hook_repo
    terms = tmp_path / "terms"
    terms.write_text("# just a comment\n\n   \n", encoding="utf-8")
    assert _run_hook(bash, repo, sha, terms) == 1


def test_missing_terms_allows_with_env_override(bash, hook_repo, tmp_path):
    """WG_ALLOW_NO_PRIVACY_TERMS=1 -> missing terms file explicitly skips the
    check (e.g. fresh clone before the user fills the file)."""
    repo, sha = hook_repo
    assert _run_hook(
        bash, repo, sha, tmp_path / "does-not-exist",
        extra_env={"WG_ALLOW_NO_PRIVACY_TERMS": "1"},
    ) == 0


def test_comments_only_allows_with_env_override(bash, hook_repo, tmp_path):
    """WG_ALLOW_NO_PRIVACY_TERMS=1 -> comments-only terms file skips the check."""
    repo, sha = hook_repo
    terms = tmp_path / "terms"
    terms.write_text("# just a comment\n\n   \n", encoding="utf-8")
    assert _run_hook(
        bash, repo, sha, terms,
        extra_env={"WG_ALLOW_NO_PRIVACY_TERMS": "1"},
    ) == 0


# --- Block / allow on term matching -----------------------------------------


def test_matching_term_blocks(bash, hook_repo, tmp_path):
    """A term matching the pushed commit's added line -> BLOCKED (exit 1)."""
    repo, sha = hook_repo
    terms = tmp_path / "terms"
    terms.write_text("marker term\n", encoding="utf-8")
    assert _run_hook(bash, repo, sha, terms) == 1


def test_non_matching_term_allows(bash, hook_repo, tmp_path):
    """Active terms that match nothing in the push -> allowed (exit 0)."""
    repo, sha = hook_repo
    terms = tmp_path / "terms"
    terms.write_text("zzz-absent-term-zzz\n", encoding="utf-8")
    assert _run_hook(bash, repo, sha, terms) == 0


# --- Output must not leak the term text --------------------------------------


def test_block_output_does_not_contain_term(bash, hook_repo, tmp_path):
    """When the hook blocks, the output must NOT contain the matched term text
    or the term itself — only the commit, file, line number and pattern number.
    Uses a distinctive term that cannot appear in any other output."""
    repo, sha = hook_repo
    unique_term = "WGTST-UNIQUE-TERM-9f3k"
    # Add a second commit whose content contains the unique term.
    (repo / "secret.txt").write_text(
        f"content with {unique_term} inside\n", encoding="utf-8"
    )
    _git(repo, "add", "-A")
    _git(repo, "commit", "-q", "-m", "add content")
    new_sha = _git_out(repo, "rev-parse", "HEAD")
    terms = tmp_path / "terms"
    terms.write_text(f"{unique_term}\n", encoding="utf-8")
    exit_code, stdout, stderr = _run_hook_captured(bash, repo, new_sha, terms)
    assert exit_code == 1, "hook should have blocked"
    combined = stdout + stderr
    assert unique_term not in combined, (
        f"Hook output leaked the term text. Output was:\n{combined}"
    )


# --- Unreadable terms file (POSIX-only regression) ---------------------------


@pytest.mark.skipif(
    sys.platform == "win32",
    reason=(
        "chmod 000 (unreadable file) is a POSIX permission model; Windows chmod "
        "cannot make a file unreadable to its owner, so the trigger is Linux-only"
    ),
)
def test_unreadable_terms_file_fails_closed(bash, hook_repo, tmp_path):
    """REGRESSION (review cycle 1): an unreadable terms file must BLOCK the push
    (fail closed), not be mistaken for "no active terms" and silently allowed.
    This is a read ERROR — unlike missing/comments-only, it cannot be overridden
    by WG_ALLOW_NO_PRIVACY_TERMS."""
    repo, sha = hook_repo
    terms = tmp_path / "terms"
    terms.write_text("marker term\n", encoding="utf-8")
    os.chmod(terms, 0o000)
    try:
        assert _run_hook(bash, repo, sha, terms) == 1
    finally:
        os.chmod(terms, 0o600)  # restore so pytest can clean tmp_path up