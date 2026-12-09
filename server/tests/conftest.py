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
async def client(tmp_path, monkeypatch) -> AsyncIterator[httpx.AsyncClient]:
    """App client over httpx.ASGITransport, with the DB pointed at a temp file."""
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'wordgames-health.db'}"
    monkeypatch.setenv("DATABASE_URL", db_url)
    app = create_app()
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://testserver"
        ) as ac:
            yield ac
