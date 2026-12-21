"""Server settings, read from environment variables.

No secrets are committed; defaults are empty strings. The Unraid docker
template (later card) supplies SMTP_*, ADMIN_EMAIL and JWT_SECRET via env.

Values are read at ``get_settings()`` call time (not import time) so tests
can point the app at a temp database via monkeypatch.

A Docker env file turns ``KEY=`` into a variable holding an EMPTY STRING (not
an unset one), and an empty value overrides the image's ``ENV`` default.
``os.environ.get(name, default)`` only falls back when the variable is absent,
so every variable that feeds an ``int()``, the SQLAlchemy URL, a storage path
or ``ZoneInfo`` goes through a helper here: blank behaves like unset for the
tolerant knobs, while the ones with no safe fallback (``DATABASE_URL``,
``DATA_DIR``/``IMAGES_DIR``/``RELEASES_DIR``, ``JWT_SECRET``) raise
:class:`ConfigError` at startup instead of failing later with a cryptic
``ValueError``/``ArgumentError``, writing outside the mounted volumes, or,
worse, signing tokens with an empty secret. ``PUZZLE_TIMEZONE`` is validated
with ``ZoneInfo`` for the same reason: an unknown zone must not surface deep
inside the scheduler or a request.

``PUZZLE_SOURCE_URL`` is the base URL (scheme + host, no path) of the daily
puzzle source every scrape module builds its URLs from. It is deliberately
TOLERANT: blank/absent stays an empty string and never raises at startup, so
an unconfigured deployment still serves cached puzzles and the admin page —
only scraping fails, with a retryable "not configured" error when a URL is
built (``scraper.source_base``).

``SCRAPE_RETRY_DELAYS`` accepts a comma-separated list of positive integer
seconds (e.g. ``"30,60"`` → ``(30, 60)``; whitespace around entries is
ignored). Unset, empty, comma-only (``",,,"``), or any malformed entry
(non-integer, zero, negative) falls back to the default sequence
``(60, 120, 300, 600)`` **with a logged warning** rather than raising: a
config typo must never kill the scrape job. This keeps the retry policy
non-empty, so the job can never silently degrade to a flat 60 s delay.
"""

import ipaddress
import logging
import os
from dataclasses import dataclass
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

logger = logging.getLogger(__name__)

DEFAULT_SCRAPE_RETRY_DELAYS: tuple[int, ...] = (60, 120, 300, 600)

# D45: Docker's default bridge gateway, which is how a cloudflared container on
# the same host appears when it connects to the published port.
DEFAULT_TRUSTED_PROXIES: frozenset[str] = frozenset({"172.17.0.1"})


class ConfigError(RuntimeError):
    pass


def _env(name: str, default: str) -> str:
    """Treat blank the same as unset."""
    raw = os.environ.get(name)
    return default if raw is None or not raw.strip() else raw.strip()


def _env_int(name: str, default: int) -> int:
    raw = _env(name, str(default))
    try:
        return int(raw)
    except ValueError:
        raise ConfigError(f"{name} must be an integer, got {raw!r}") from None


def _env_or_error(name: str, default: str, hint: str) -> str:
    """Absent → *default*; set-but-blank → :class:`ConfigError`.

    Shared by ``DATABASE_URL`` and the three storage paths. A Docker env file
    line ``KEY=`` creates an EMPTY variable that overrides the image ``ENV``
    default, so a blank value must stop startup instead of silently selecting a
    relative fallback (the database/artwork/APKs would land somewhere the
    volume mount does not cover, and disappear with the container).
    """
    raw = os.environ.get(name)
    if raw is None:
        return default
    if not raw.strip():
        raise ConfigError(f"{name} is set but empty. {hint}")
    return raw.strip()


def _database_url() -> str:
    return _env_or_error(
        "DATABASE_URL",
        # Truly absent: dev default. In the container the image ENV supplies the real path.
        "sqlite+aiosqlite:///./wordgames.db",
        "Set it (e.g. sqlite+aiosqlite:////data/wordgames.db) or delete the line "
        "from your env file so the image default applies.",
    )


def _env_path(name: str, default: str) -> str:
    """Storage directories: same absent-vs-blank rule as ``DATABASE_URL``."""
    return _env_or_error(
        name,
        default,
        f"Delete the line to use the dev default {default!r}, or set a path.",
    )


def _jwt_secret() -> str:
    """The signing secret has no safe dev default: absent OR blank is fatal.

    An empty secret still signs and verifies tokens, so a blank value would be a
    silent security hole rather than a startup error. Fail loudly instead.
    """
    raw = os.environ.get("JWT_SECRET")
    if raw is None or not raw.strip():
        raise ConfigError(
            "JWT_SECRET is required and must not be blank; use at least 32 random "
            "characters, e.g. from: openssl rand -base64 48 | tr -d '/+='"
        )
    return raw.strip()


@dataclass(frozen=True)
class Settings:
    database_url: str
    data_dir: str
    images_dir: str
    releases_dir: str

    smtp_host: str
    smtp_port: int
    smtp_user: str
    smtp_pass: str
    smtp_from: str
    smtp_from_name: str

    admin_email: str
    jwt_secret: str

    # All puzzle dates are Melbourne calendar dates (AGENTS.md conventions).
    puzzle_timezone: str

    # Stage A3 — scheduler + scrape retry policy.
    # ``scheduler_enabled`` defaults to false so tests/CI never start a live
    # scheduler; the Unraid template (Stage A5) turns it on in production.
    scheduler_enabled: bool
    scrape_max_attempts: int
    scrape_retry_delays: tuple[int, ...]  # seconds, indexed by attempt number

    # D35: the hour (0-23, puzzle timezone) of the daily scrape. The puzzle
    # day and the Family Leaderboard roll over at this hour, not midnight.
    scrape_hour: int = 3

    # Base URL (scheme + host, no path) of the daily puzzle source. Blank means
    # unconfigured: the server still serves cached puzzles; only scraping fails
    # (scraper.source_base raises a retryable ScraperError). Never a startup
    # error — an unconfigured deployment must stay up.
    puzzle_source_url: str = ""

    # D45: peers whose CF-Connecting-IP header is believed (app/client_ip.py).
    trusted_proxies: frozenset[str] = DEFAULT_TRUSTED_PROXIES


def _puzzle_timezone() -> str:
    """``PUZZLE_TIMEZONE`` → a valid IANA zone name, else :class:`ConfigError`.

    Blank/whitespace falls back to ``Australia/Melbourne`` (via ``_env``, the
    same rule as the other tolerant knobs). A non-blank value is checked with
    ``ZoneInfo`` at startup: an unknown zone would otherwise raise deep inside
    the scheduler or a request (``ZoneInfoNotFoundError``/``ValueError``), long
    after the misconfiguration was introduced.
    """
    name = "PUZZLE_TIMEZONE"
    value = _env(name, "Australia/Melbourne")
    try:
        ZoneInfo(value)
    except (ZoneInfoNotFoundError, ValueError) as exc:
        raise ConfigError(
            f"{name}={value!r} is not a valid IANA timezone; use a name like "
            "'Australia/Melbourne', or leave it blank for that default."
        ) from exc
    return value


DEFAULT_SCRAPE_HOUR = 3


def _scrape_hour() -> int:
    """``SCRAPE_HOUR`` → 0-23; blank means 3; any other value stops startup."""
    name = "SCRAPE_HOUR"
    hour = _env_int(name, DEFAULT_SCRAPE_HOUR)
    if not 0 <= hour <= 23:
        raise ConfigError(f"{name} must be an hour from 0 to 23, got {hour}")
    return hour


def _trusted_proxies() -> frozenset[str]:
    """``TRUSTED_PROXIES`` → comma-separated IP addresses; blank → default.

    A malformed entry stops startup: ignoring it would silently put every
    visitor back on one shared rate limit.
    """
    name = "TRUSTED_PROXIES"
    parts = [part.strip() for part in _env(name, "").split(",") if part.strip()]
    if not parts:
        return DEFAULT_TRUSTED_PROXIES
    try:
        return frozenset(str(ipaddress.ip_address(part)) for part in parts)
    except ValueError as exc:
        raise ConfigError(
            f"{name} must be comma-separated IP addresses: {exc}"
        ) from None


def _env_bool(name: str, default: bool) -> bool:
    """Blank and absent both mean "use the default" (same rule as ``_env``)."""
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def _env_retry_delays(name: str, default: tuple[int, ...]) -> tuple[int, ...]:
    """``SCRAPE_RETRY_DELAYS`` → positive integer seconds, else *default*.

    Never raises: empty/comma-only values and malformed entries (non-integer,
    zero, negative) log a warning and return the default sequence.
    """
    raw = os.environ.get(name)
    if raw is None:
        return default
    parts = [part.strip() for part in raw.split(",")]
    if not any(parts):
        logger.warning(
            "%s=%r has no delay values; using default retry delays %s",
            name, raw, default,
        )
        return default
    try:
        delays = tuple(int(part) for part in parts if part)
    except ValueError:
        logger.warning(
            "%s=%r contains a non-integer delay; using default retry delays %s",
            name, raw, default,
        )
        return default
    if not delays or any(delay <= 0 for delay in delays):
        logger.warning(
            "%s=%r has a non-positive delay; using default retry delays %s",
            name, raw, default,
        )
        return default
    return delays


def get_settings() -> Settings:
    # DATABASE_URL: absent -> DEV-ONLY relative default (working directory, never
    # a real deployment path); set-but-empty -> ConfigError. The deployed chain
    # never leaves it absent: the image ENV and the Unraid template variable both
    # set the absolute sqlite+aiosqlite:////data/wordgames.db. Emptiness matters
    # because a Docker env file line `DATABASE_URL=` creates an empty variable
    # that overrides the image default; without the check SQLAlchemy would open a
    # throwaway ./wordgames.db in the image's /app workdir, or raise ArgumentError.
    return Settings(
        database_url=_database_url(),
        data_dir=_env_path("DATA_DIR", "./data"),
        images_dir=_env_path("IMAGES_DIR", "./data/images"),
        releases_dir=_env_path("RELEASES_DIR", "./data/releases"),
        smtp_host=_env("SMTP_HOST", ""),
        smtp_port=_env_int("SMTP_PORT", 587),
        smtp_user=_env("SMTP_USER", ""),
        smtp_pass=_env("SMTP_PASS", ""),
        smtp_from=_env("SMTP_FROM", ""),
        smtp_from_name=_env("SMTP_FROM_NAME", ""),
        admin_email=_env("ADMIN_EMAIL", ""),
        jwt_secret=_jwt_secret(),
        puzzle_timezone=_puzzle_timezone(),
        scheduler_enabled=_env_bool("SCHEDULER_ENABLED", False),
        scrape_max_attempts=_env_int("SCRAPE_MAX_ATTEMPTS", 5),
        scrape_retry_delays=_env_retry_delays(
            "SCRAPE_RETRY_DELAYS", DEFAULT_SCRAPE_RETRY_DELAYS
        ),
        scrape_hour=_scrape_hour(),
        puzzle_source_url=_env("PUZZLE_SOURCE_URL", ""),
        trusted_proxies=_trusted_proxies(),
    )
