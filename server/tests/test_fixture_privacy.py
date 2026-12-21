"""Fixture privacy guard (class guard): no fixture may carry a token/key secret.

REGRESSION CLASS: the recorded source HTML fixtures (Connections companion + Wordle
review) carried ``clientToken`` and ``inspectorApiKey`` secret values from
third-party analytics/inspector scripts. This repo is PUBLIC and AGENTS.md
forbids API keys/tokens/secrets in code, tests, fixtures or docs. The secrets
were redacted to ``"REDACTED"``; this test is the class guard so a RE-RECORDED
fixture containing tokens can never slip through review again.

It scans EVERY file under ``server/tests/fixtures/`` for secret-value patterns
and fails if any are found. The patterns target secret VALUES assigned to
key-like fields (clientToken, inspectorApiKey, apiKey/api_key, accessToken,
authToken, secretKey, privateKey, password) plus ``Bearer <token>`` header
values — never the bare words, so legitimate fixture content (hint words,
artwork URLs, credits, source page markup) is not flagged. Placeholder values
(``REDACTED``, ``null``, ``example`` …) are allowed so redaction keeps
fixtures valid.

A self-check assertion proves the patterns actually match synthetic secrets,
so the test cannot pass vacuously. Synthetic values here are deliberately
SHORTER (≤15 chars) than the real-world secret thresholds used by
``.github/privacy-check.py``'s built-in patterns (16+/20+ chars), so this
test file itself never trips the push privacy gate.
"""

from __future__ import annotations

import re
from pathlib import Path

import pytest

FIXTURES_DIR = Path(__file__).resolve().parent / "fixtures"

# Key-like field names that should never carry a real secret value in a fixture.
_KEY_FIELD = (
    r"(?:client[_-]?token|inspector[_-]?api[_-]?key|api[_-]?key|access[_-]?token"
    r"|auth[_-]?token|secret[_-]?key|private[_-]?key|password|passwd)"
)

# Secret VALUE assigned to a key-like field: 8+ chars of secret-ish alphabet.
# (Real API keys/tokens are far longer; 8+ catches any re-recorded token.)
SECRET_ASSIGN = re.compile(
    rf"""\b{_KEY_FIELD}\b["']?\s*[:=]\s*["']?([A-Za-z0-9_+/=.\-]{{8,}})""",
    re.IGNORECASE,
)

# Bearer header carrying a token value: 12+ chars.
BEARER_TOKEN = re.compile(r"""\bBearer\s+([A-Za-z0-9_\-\.=+/]{12,})""", re.IGNORECASE)

# Values that are placeholders, not secrets — allowed in fixtures.
_PLACEHOLDERS = {
    "redacted", "null", "none", "undefined", "empty", "placeholder", "dummy",
    "example", "changeme", "fake", "todo", "tbd", "xxx", "xxxx", "xxxxx",
    "your-token", "your-token-here", "token", "key", "secret", "password",
    "api-key", "apikey", "value", "test", "sample", "stub", "mock",
}


def _iter_fixture_files():
    return sorted(p for p in FIXTURES_DIR.rglob("*") if p.is_file())


def _findings(text: str) -> list[str]:
    """Pattern labels (never the matched value) for every secret in *text*."""
    found = []
    for label, rx in (("secret-assign", SECRET_ASSIGN), ("bearer-token", BEARER_TOKEN)):
        for m in rx.finditer(text):
            if m.group(1).lower() in _PLACEHOLDERS:
                continue
            found.append(label)
    return found


def test_fixtures_directory_exists_and_is_not_empty():
    """Guard against a vacuous pass if the fixtures directory moves or empties."""
    files = _iter_fixture_files()
    assert files, f"no fixture files found under {FIXTURES_DIR}"
    # The recorded source fixtures must be present (Connections + Wordle).
    names = {p.name for p in files}
    assert "companion-2026-12-09.html" in names
    assert "connections-2026-12-09.json" in names


def test_no_fixture_contains_token_or_key_secret():
    """CLASS GUARD: every file under server/tests/fixtures/ must be free of
    token/key secret values. Fails if a re-recorded fixture reintroduces a
    clientToken / inspectorApiKey / apiKey / Bearer token secret."""
    findings = []
    for path in _iter_fixture_files():
        text = path.read_text(encoding="utf-8", errors="replace")
        for label in _findings(text):
            findings.append(f"{path.name}: {label}")
    assert not findings, (
        "Fixture(s) contain token/key secret values (AGENTS.md Privacy rules — "
        "this repo is public). Redact the secret value, e.g. to \"REDACTED\":\n  "
        + "\n  ".join(findings)
    )


def test_redacted_fixtures_keep_placeholder_not_secret():
    """The three recorded HTML fixtures were redacted: their key-like fields
    must now hold the REDACTED placeholder (proves redaction landed, and that
    the placeholder exemption works)."""
    for name in (
        "wordle-review-2001.html",
        "companion-2026-12-09.html",
        "spotlight-connections-companion.html",
    ):
        text = (FIXTURES_DIR / name).read_text(encoding="utf-8", errors="replace")
        assert "REDACTED" in text, f"{name}: expected redaction placeholders"
        # No residual secret values from the recorded fixtures.
        assert _findings(text) == [], f"{name}: residual secret after redaction"


def test_patterns_catch_synthetic_secrets_self_check():
    """SELF-CHECK (non-vacuous): the patterns must actually match synthetic
    secret values — otherwise test_no_fixture_contains_token_or_key_secret
    could pass while catching nothing. Synthetic values are ≤15 chars, safely
    below .github/privacy-check.py's built-in thresholds (16+/20+), so this
    test file never trips the push privacy gate itself."""
    caught = [
        'clientToken: "abc123def456"',            # 12-char value
        'inspectorApiKey:"XYZ789abc123"',         # 13-char value
        'api_key = "secretvalue123"',             # 13-char value
        'apiKey: "tok_live_abc123"',              # 13-char value
        'accessToken="aaaa1111bbbb222"',          # 15-char value
        "Authorization: Bearer Abc123def456ghi",  # 15-char bearer value
        "password: \"hunter2hunter2\"",           # 14-char value
    ]
    for sample in caught:
        assert _findings(sample), f"pattern failed to catch synthetic secret: {sample!r}"

    # Placeholders must NOT be flagged (redaction keeps fixtures valid).
    ok = [
        'clientToken: "REDACTED"',
        'inspectorApiKey:"REDACTED"',
        'api_key = "null"',
        "Authorization: Bearer null",
        'password: "changeme"',
    ]
    for sample in ok:
        assert not _findings(sample), f"pattern false-positived on placeholder: {sample!r}"
