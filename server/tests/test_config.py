"""SCRAPE_RETRY_DELAYS parsing tests (Stage A3 finding).

Policy: unset → default; valid comma list → parsed; empty/comma-only/malformed
(non-integer, zero, negative) → default sequence **with a logged warning**,
never an exception. A config typo must not kill the scrape job.
"""

import logging

import pytest

from app import config

DEFAULT = (60, 120, 300, 600)


def _delays(monkeypatch, raw):
    # JWT_SECRET is required at startup; keep a valid one so this helper only
    # varies SCRAPE_RETRY_DELAYS.
    monkeypatch.setenv("JWT_SECRET", "test-config-signing-secret-32-characters")
    if raw is None:
        monkeypatch.delenv("SCRAPE_RETRY_DELAYS", raising=False)
    else:
        monkeypatch.setenv("SCRAPE_RETRY_DELAYS", raw)
    return config.get_settings().scrape_retry_delays


def _warnings(caplog):
    """Only exact WARNING records count; ERROR/CRITICAL must not satisfy the assertions."""
    return [r for r in caplog.records if r.levelno == logging.WARNING]


def _assert_single_retry_warning(caplog):
    """Every warn-and-default path must log exactly one warning naming the var."""
    warnings = _warnings(caplog)
    assert len(warnings) == 1, [r.getMessage() for r in warnings]
    assert "SCRAPE_RETRY_DELAYS" in warnings[0].getMessage()


def test_error_naming_var_does_not_count_as_warning(caplog):
    """Regression: the filter is severity-exact, so an ERROR cannot stand in for a warning."""
    caplog.set_level(logging.WARNING)
    logging.getLogger("app.config").error(
        "SCRAPE_RETRY_DELAYS could not be parsed (logged at ERROR, not WARNING)"
    )
    assert [r.levelno for r in caplog.records] == [logging.ERROR]
    assert _warnings(caplog) == []
    with pytest.raises(AssertionError):
        _assert_single_retry_warning(caplog)


def test_unset_uses_default_sequence(monkeypatch, caplog):
    caplog.set_level(logging.WARNING)
    assert _delays(monkeypatch, None) == DEFAULT
    assert _warnings(caplog) == []


def test_valid_list_is_parsed(monkeypatch, caplog):
    caplog.set_level(logging.WARNING)
    assert _delays(monkeypatch, "30,60") == (30, 60)
    assert _warnings(caplog) == []


def test_comma_only_value_falls_back_to_default_with_warning(monkeypatch, caplog):
    caplog.set_level(logging.WARNING)
    assert _delays(monkeypatch, ",,,") == DEFAULT
    _assert_single_retry_warning(caplog)


def test_malformed_entry_falls_back_to_default_with_warning(monkeypatch, caplog):
    caplog.set_level(logging.WARNING)
    assert _delays(monkeypatch, "60,abc") == DEFAULT
    _assert_single_retry_warning(caplog)


def test_whitespace_around_entries_is_ignored(monkeypatch, caplog):
    caplog.set_level(logging.WARNING)
    assert _delays(monkeypatch, " 60 , 120 ") == (60, 120)
    assert _warnings(caplog) == []


def test_empty_value_falls_back_to_default_with_warning(monkeypatch, caplog):
    caplog.set_level(logging.WARNING)
    # Explicitly-empty env var is treated like a broken value: default, no raise.
    assert _delays(monkeypatch, "") == DEFAULT
    _assert_single_retry_warning(caplog)


def test_non_positive_delay_falls_back_to_default(monkeypatch, caplog):
    caplog.set_level(logging.WARNING)
    assert _delays(monkeypatch, "60,-5") == DEFAULT
    _assert_single_retry_warning(caplog)
