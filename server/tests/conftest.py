"""pytest fixtures: real temp-file SQLite database, ASGI client. No mocks, no network."""

from collections.abc import AsyncIterator

import httpx
import pytest

from app import db
from app.main import create_app

#: The test puzzle source base URL every URL-construction test asserts
#: against. Tests never hit a live source (AGENTS.md D26); the MockTransport
#: handlers serve the recorded fixtures at these URLs.
SOURCE_BASE = "https://example.test"


@pytest.fixture(autouse=True)
def source_url_and_signing_secret(monkeypatch):
    """Point every test at the test source base URL + a throwaway secret.

    ``scraper.source_base()`` reads ``PUZZLE_SOURCE_URL`` from the FULL
    settings (``get_settings()``) at call time, so the suite must never
    depend on a real source being configured: an autouse fixture supplies the
    test base for ALL tests (including the ones that do not use the ``client``
    fixture), and a test that needs it absent can ``monkeypatch.delenv`` it
    itself (the fixture uses the same monkeypatch instance).

    ``JWT_SECRET`` is fatal when absent (config._jwt_secret), and every URL
    builder now loads settings through ``get_settings()`` — so a test run also
    needs a throwaway signing secret (the same pattern as the ``client``
    fixture below). Tests that manage JWT_SECRET themselves (test_config,
    test_config_blanks) override or delenv it via the same monkeypatch."""
    monkeypatch.setenv("PUZZLE_SOURCE_URL", SOURCE_BASE)
    monkeypatch.setenv("JWT_SECRET", "test-signing-secret-32-characters-min")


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
            puzzle_source_url=SOURCE_BASE,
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
