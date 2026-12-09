"""Server settings, read from environment variables.

No secrets are committed; defaults are empty strings. The Unraid docker
template (later card) supplies SMTP_*, ADMIN_EMAIL and JWT_SECRET via env.

Values are read at ``get_settings()`` call time (not import time) so tests
can point the app at a temp database via monkeypatch.
"""

import os
from dataclasses import dataclass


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
    )
