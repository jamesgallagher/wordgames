"""Blank-vs-unset environment handling in ``app.config`` (Stage A5 finding).

A Docker env file turns ``KEY=`` into a variable holding an EMPTY STRING, not
an unset one, and an empty value overrides the image's ``ENV`` default.
``os.environ.get(name, default)`` only uses the default when the variable is
missing, so before this fix ``SMTP_PORT=``/``SCRAPE_MAX_ATTEMPTS=`` crashed at
startup (``int("")``) and ``DATABASE_URL=`` blew up inside SQLAlchemy.

The new rule: blank behaves like unset for the tolerant knobs, and the values
with no safe fallback raise ``ConfigError`` at startup. These tests set real
environment variables through ``monkeypatch`` - the config logic itself is
never mocked (AGENTS.md testing rules).
"""

import logging
from pathlib import Path

import pytest

from app import config
from app.config import (
    DEFAULT_SCRAPE_RETRY_DELAYS,
    DEFAULT_TRUSTED_PROXIES,
    ConfigError,
    get_settings,
)

VALID_JWT_SECRET = "unit-test-signing-secret-32-characters-min"

REPO_ROOT = Path(__file__).resolve().parents[2]
ENV_EXAMPLE_PATH = REPO_ROOT / "deploy" / "unraid" / ".env.example"

# The three groups every variable in `.env.example` must fall into. A blank
# value either stops startup (must-stop), falls back to a public default, or
# falls back to an empty string; nothing else is allowed.
MUST_STOP = frozenset({"DATABASE_URL", "JWT_SECRET"})
PUBLIC_DEFAULTS = {
    "SMTP_PORT": 587,
    "SCRAPE_MAX_ATTEMPTS": 5,
    "PUZZLE_TIMEZONE": "Australia/Melbourne",
    "SCHEDULER_ENABLED": False,
    "SCRAPE_RETRY_DELAYS": DEFAULT_SCRAPE_RETRY_DELAYS,
    "SCRAPE_HOUR": 3,
    "TRUSTED_PROXIES": DEFAULT_TRUSTED_PROXIES,
}
EMPTY_DEFAULTS = frozenset(
    {"SMTP_HOST", "SMTP_USER", "SMTP_PASS", "SMTP_FROM", "SMTP_FROM_NAME", "ADMIN_EMAIL",
     "PUZZLE_SOURCE_URL"}
)

# Image ENV sets these, so they are deliberately absent from `.env.example`.
PATH_DEFAULTS = {
    "DATA_DIR": "./data",
    "IMAGES_DIR": "./data/images",
    "RELEASES_DIR": "./data/releases",
}


@pytest.fixture
def base_env(monkeypatch):
    """Valid surroundings, so only the variable under test decides the outcome."""
    monkeypatch.setenv("JWT_SECRET", VALID_JWT_SECRET)
    for name in (
        "DATABASE_URL",
        "SMTP_HOST",
        "SMTP_PORT",
        "SMTP_USER",
        "SMTP_PASS",
        "SMTP_FROM",
        "SMTP_FROM_NAME",
        "ADMIN_EMAIL",
        "SCHEDULER_ENABLED",
        "PUZZLE_TIMEZONE",
        "SCRAPE_MAX_ATTEMPTS",
        "SCRAPE_RETRY_DELAYS",
        "SCRAPE_HOUR",
        "TRUSTED_PROXIES",
        "DATA_DIR",
        "IMAGES_DIR",
        "RELEASES_DIR",
    ):
        monkeypatch.delenv(name, raising=False)
    return monkeypatch


# --- SMTP_PORT / SCRAPE_MAX_ATTEMPTS: blank falls back to the default ----------


def test_blank_smtp_port_uses_default(base_env):
    base_env.setenv("SMTP_PORT", "")
    assert get_settings().smtp_port == 587


def test_whitespace_only_smtp_port_uses_default(base_env):
    base_env.setenv("SMTP_PORT", "   ")
    assert get_settings().smtp_port == 587


def test_blank_scrape_max_attempts_uses_default(base_env):
    base_env.setenv("SCRAPE_MAX_ATTEMPTS", "")
    assert get_settings().scrape_max_attempts == 5


def test_whitespace_only_scrape_max_attempts_uses_default(base_env):
    """Cycle-3 regression: '   ' is blank, not a malformed integer."""
    base_env.setenv("SCRAPE_MAX_ATTEMPTS", "   ")
    assert get_settings().scrape_max_attempts == 5


def test_malformed_smtp_port_is_a_config_error(base_env):
    base_env.setenv("SMTP_PORT", "abc")
    with pytest.raises(ConfigError) as excinfo:
        get_settings()
    assert "SMTP_PORT" in str(excinfo.value)
    assert "abc" in str(excinfo.value)


def test_malformed_scrape_max_attempts_is_a_config_error(base_env):
    base_env.setenv("SCRAPE_MAX_ATTEMPTS", "five")
    with pytest.raises(ConfigError) as excinfo:
        get_settings()
    assert "SCRAPE_MAX_ATTEMPTS" in str(excinfo.value)


# --- DATABASE_URL: absent -> dev default, set-but-empty -> ConfigError ---------


def test_absent_database_url_uses_the_dev_default(base_env):
    assert get_settings().database_url == "sqlite+aiosqlite:///./wordgames.db"


def test_blank_database_url_is_fatal(base_env):
    base_env.setenv("DATABASE_URL", "")
    with pytest.raises(ConfigError) as excinfo:
        get_settings()
    message = str(excinfo.value)
    # Pin the full operator-facing message: it must name the variable and tell
    # the operator how to fix it. Locked so a future refactor cannot silently
    # change the startup error text (cycle-4 review).
    assert message == (
        "DATABASE_URL is set but empty. "
        "Set it (e.g. sqlite+aiosqlite:////data/wordgames.db) or delete the "
        "line from your env file so the image default applies."
    )


def test_whitespace_only_database_url_is_fatal(base_env):
    base_env.setenv("DATABASE_URL", "   ")
    with pytest.raises(ConfigError):
        get_settings()


def test_absolute_database_url_is_used_verbatim(base_env):
    url = "sqlite+aiosqlite:////data/wordgames.db"
    base_env.setenv("DATABASE_URL", url)
    assert get_settings().database_url == url


# --- JWT_SECRET: no safe default, so absent and blank are both fatal ----------


def test_blank_jwt_secret_is_fatal(base_env):
    base_env.setenv("JWT_SECRET", "")
    with pytest.raises(ConfigError) as excinfo:
        get_settings()
    assert "JWT_SECRET" in str(excinfo.value)


def test_absent_jwt_secret_is_fatal(base_env):
    base_env.delenv("JWT_SECRET", raising=False)
    with pytest.raises(ConfigError) as excinfo:
        get_settings()
    assert "JWT_SECRET" in str(excinfo.value)


def test_whitespace_only_jwt_secret_is_fatal(base_env):
    base_env.setenv("JWT_SECRET", "   ")
    with pytest.raises(ConfigError):
        get_settings()


def test_jwt_secret_is_stripped(base_env):
    base_env.setenv("JWT_SECRET", f"  {VALID_JWT_SECRET}  ")
    assert get_settings().jwt_secret == VALID_JWT_SECRET


# --- SCHEDULER_ENABLED / SCRAPE_RETRY_DELAYS: blank means default -------------


def test_blank_scheduler_enabled_uses_the_default(base_env):
    base_env.setenv("SCHEDULER_ENABLED", "")
    assert get_settings().scheduler_enabled is False


def test_blank_scheduler_enabled_keeps_an_explicit_true_default(monkeypatch):
    """Blank means "use the default", not a hard-coded False."""
    monkeypatch.setenv("SCHEDULER_ENABLED", "")
    assert config._env_bool("SCHEDULER_ENABLED", True) is True


def test_blank_retry_delays_uses_default_with_warning(base_env, caplog):
    caplog.set_level(logging.WARNING)
    base_env.setenv("SCRAPE_RETRY_DELAYS", "")
    # Deliberately lenient (unlike _env_int): warn, never raise.
    assert get_settings().scrape_retry_delays == DEFAULT_SCRAPE_RETRY_DELAYS
    warnings = [r for r in caplog.records if r.levelno == logging.WARNING]
    assert len(warnings) == 1
    assert "SCRAPE_RETRY_DELAYS" in warnings[0].getMessage()


# --- PUZZLE_TIMEZONE: blank -> Melbourne, invalid -> ConfigError ---------------


def test_blank_puzzle_timezone_uses_melbourne(base_env):
    base_env.setenv("PUZZLE_TIMEZONE", "")
    assert get_settings().puzzle_timezone == "Australia/Melbourne"


def test_whitespace_only_puzzle_timezone_uses_melbourne(base_env):
    """Cycle-3 regression: '   ' must not reach ZoneInfo('') and blow up."""
    base_env.setenv("PUZZLE_TIMEZONE", "   ")
    assert get_settings().puzzle_timezone == "Australia/Melbourne"


def test_unknown_puzzle_timezone_is_a_config_error(base_env):
    base_env.setenv("PUZZLE_TIMEZONE", "Not/AZone")
    with pytest.raises(ConfigError) as excinfo:
        get_settings()
    message = str(excinfo.value)
    assert "PUZZLE_TIMEZONE" in message
    assert "Not/AZone" in message
    # The message must say what a valid value looks like.
    assert "Australia/Melbourne" in message


def test_valid_custom_puzzle_timezone_is_used(base_env):
    base_env.setenv("PUZZLE_TIMEZONE", "UTC")
    assert get_settings().puzzle_timezone == "UTC"


# --- DATA_DIR / IMAGES_DIR / RELEASES_DIR: same rule as DATABASE_URL ----------


@pytest.mark.parametrize("name,default", sorted(PATH_DEFAULTS.items()))
def test_absent_storage_path_uses_the_dev_default(base_env, name, default):
    assert getattr(get_settings(), name.lower()) == default


@pytest.mark.parametrize("name", sorted(PATH_DEFAULTS))
@pytest.mark.parametrize("blank", ["", "   "], ids=["empty", "whitespace"])
def test_blank_storage_path_is_fatal(base_env, name, blank):
    base_env.setenv(name, blank)
    with pytest.raises(ConfigError) as excinfo:
        get_settings()
    message = str(excinfo.value)
    assert name in message
    # The message must tell the operator how to fix it.
    assert "empty" in message.lower()


@pytest.mark.parametrize("name", sorted(PATH_DEFAULTS))
def test_set_storage_path_is_used_stripped(base_env, name):
    base_env.setenv(name, f"  /srv/{name.lower()}  ")
    assert getattr(get_settings(), name.lower()) == f"/srv/{name.lower()}"


# --- `.env.example` contract: blank -> default, or ConfigError only if fatal ----


def _env_example_names() -> list[str]:
    """Variable names defined by `deploy/unraid/.env.example`, in file order."""
    names: list[str] = []
    for line in ENV_EXAMPLE_PATH.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        name, sep, _ = line.partition("=")
        assert sep, f"not a KEY=VALUE line: {line!r}"
        names.append(name.strip())
    return names


def test_env_example_variables_are_all_classified():
    names = _env_example_names()
    assert len(names) == len(set(names)), "duplicate variable in .env.example"
    assert set(names) == MUST_STOP | set(PUBLIC_DEFAULTS) | EMPTY_DEFAULTS


@pytest.mark.parametrize("blank", ["", "   "], ids=["empty", "whitespace"])
@pytest.mark.parametrize(
    "name", sorted(MUST_STOP | set(PUBLIC_DEFAULTS) | EMPTY_DEFAULTS)
)
def test_every_env_example_variable_blank_contract(monkeypatch, name, blank):
    """Each variable blank in isolation: default, or ConfigError if must-stop."""
    # Valid surroundings: every variable absent, then the required ones set.
    for other in (
        MUST_STOP
        | set(PUBLIC_DEFAULTS)
        | EMPTY_DEFAULTS
        | set(PATH_DEFAULTS)
    ):
        monkeypatch.delenv(other, raising=False)
    monkeypatch.setenv("JWT_SECRET", VALID_JWT_SECRET)
    monkeypatch.setenv(name, blank)

    if name in MUST_STOP:
        with pytest.raises(ConfigError) as excinfo:
            get_settings()
        assert name in str(excinfo.value)
        return

    settings = get_settings()
    field = name.lower()
    if name in PUBLIC_DEFAULTS:
        assert getattr(settings, field) == PUBLIC_DEFAULTS[name]
    else:
        assert getattr(settings, field) == ""


# --- SCRAPE_HOUR (D35): an hour 0-23; blank means 3 ---------------------------


@pytest.mark.parametrize("raw,hour", [("0", 0), (" 5 ", 5), ("23", 23)])
def test_scrape_hour_is_read(base_env, raw, hour):
    base_env.setenv("SCRAPE_HOUR", raw)
    assert get_settings().scrape_hour == hour


def test_scrape_hour_absent_is_three(base_env):
    assert get_settings().scrape_hour == 3


@pytest.mark.parametrize("raw", ["24", "-1", "three", "3.5"])
def test_scrape_hour_out_of_range_stops_startup(base_env, raw):
    base_env.setenv("SCRAPE_HOUR", raw)
    with pytest.raises(ConfigError) as excinfo:
        get_settings()
    assert "SCRAPE_HOUR" in str(excinfo.value)


# --- TRUSTED_PROXIES (D45): blank means the Docker bridge gateway ----------------


@pytest.mark.parametrize("raw", ["", "   ", ",,"])
def test_blank_trusted_proxies_uses_default(base_env, raw):
    base_env.setenv("TRUSTED_PROXIES", raw)
    assert get_settings().trusted_proxies == DEFAULT_TRUSTED_PROXIES


def test_trusted_proxies_list_replaces_the_default(base_env):
    base_env.setenv("TRUSTED_PROXIES", "192.0.2.1, 2001:DB8::1")
    assert get_settings().trusted_proxies == {"192.0.2.1", "2001:db8::1"}


def test_malformed_trusted_proxies_stops_startup(base_env):
    base_env.setenv("TRUSTED_PROXIES", "192.0.2.1, cloudflared")
    with pytest.raises(ConfigError, match="TRUSTED_PROXIES"):
        get_settings()
