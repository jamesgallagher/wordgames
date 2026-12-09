"""Server settings, read from environment variables.

No secrets are committed; defaults are empty strings. The Unraid docker
template (later card) supplies SMTP_*, ADMIN_EMAIL and JWT_SECRET via env.

Values are read at ``get_settings()`` call time (not import time) so tests
can point the app at a temp database via monkeypatch.

``SCRAPE_RETRY_DELAYS`` accepts a comma-separated list of positive integer
seconds (e.g. ``"30,60"`` → ``(30, 60)``; whitespace around entries is
ignored). Unset, empty, comma-only (``",,,"``), or any malformed entry
(non-integer, zero, negative) falls back to the default sequence
``(60, 120, 300, 600)`` **with a logged warning** rather than raising: a
config typo must never kill the scrape job. This keeps the retry policy
non-empty, so the job can never silently degrade to a flat 60 s delay.
"""

import logging
import os
from dataclasses import dataclass

logger = logging.getLogger(__name__)

DEFAULT_SCRAPE_RETRY_DELAYS: tuple[int, ...] = (60, 120, 300, 600)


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


def _env_bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None:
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
    return Settings(
        database_url=os.environ.get("DATABASE_URL", "sqlite+aiosqlite:///./wordgames.db"),
        data_dir=os.environ.get("DATA_DIR", "./data"),
        images_dir=os.environ.get("IMAGES_DIR", "./data/images"),
        releases_dir=os.environ.get("RELEASES_DIR", "./data/releases"),
        smtp_host=os.environ.get("SMTP_HOST", ""),
        smtp_port=int(os.environ.get("SMTP_PORT", "587")),
        smtp_user=os.environ.get("SMTP_USER", ""),
        smtp_pass=os.environ.get("SMTP_PASS", ""),
        smtp_from=os.environ.get("SMTP_FROM", ""),
        smtp_from_name=os.environ.get("SMTP_FROM_NAME", ""),
        admin_email=os.environ.get("ADMIN_EMAIL", ""),
        jwt_secret=os.environ.get("JWT_SECRET", ""),
        puzzle_timezone=os.environ.get("PUZZLE_TIMEZONE", "Australia/Melbourne"),
        scheduler_enabled=_env_bool("SCHEDULER_ENABLED", False),
        scrape_max_attempts=int(os.environ.get("SCRAPE_MAX_ATTEMPTS", "5")),
        scrape_retry_delays=_env_retry_delays(
            "SCRAPE_RETRY_DELAYS", DEFAULT_SCRAPE_RETRY_DELAYS
        ),
    )
