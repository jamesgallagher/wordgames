"""pytest fixtures: real temp-file SQLite database, ASGI client. No mocks, no network."""

from collections.abc import AsyncIterator

import httpx
import pytest

from app import db
from app.main import create_app


@pytest.fixture
async def engine(tmp_path):
    """Real SQLite database in a temp file — never the default path."""
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'wordgames-test.db'}"
    eng = db.make_engine(db_url)
    await db.init_db(eng)
    yield eng
    await eng.dispose()


@pytest.fixture
def session_factory(engine):
    return db.make_session_factory(engine)


@pytest.fixture
def make_settings():
    """Build a ``Settings`` directly (deterministic, env-independent).

    Stage A3 tests pass this to job/mailer/scheduler code; overrides patch
    individual fields (temp images dir, admin email, retry policy, …).
    """
    from app.config import Settings

    def _make(**overrides):
        base = dict(
            database_url="sqlite+aiosqlite:///:memory:",
            data_dir="./data",
            images_dir="./data/images",
            releases_dir="./data/releases",
            smtp_host="",
            smtp_port=587,
            smtp_user="",
            smtp_pass="",
            smtp_from="",
            smtp_from_name="",
            admin_email="",
            jwt_secret="",
            puzzle_timezone="Australia/Melbourne",
            scheduler_enabled=False,
            scrape_max_attempts=5,
            scrape_retry_delays=(60, 120, 300, 600),
        )
        base.update(overrides)
        return Settings(**base)

    return _make


@pytest.fixture
async def client(tmp_path, monkeypatch) -> AsyncIterator[httpx.AsyncClient]:
    """App client over httpx.ASGITransport, with the DB pointed at a temp file."""
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'wordgames-health.db'}"
    monkeypatch.setenv("DATABASE_URL", db_url)
    # JWT_SECRET is required at startup (config._jwt_secret); a test run is a
    # non-deployment environment, so supply a throwaway signing secret.
    monkeypatch.setenv("JWT_SECRET", "test-client-signing-secret-32-characters")
    app = create_app()
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://testserver"
        ) as ac:
            yield ac
