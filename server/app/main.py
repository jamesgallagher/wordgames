"""FastAPI app factory (Stage A1 scaffold only — no scraper/auth/scheduler yet)."""

from contextlib import asynccontextmanager
from collections.abc import AsyncIterator

from fastapi import FastAPI

from app import db
from app.config import get_settings


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncIterator[None]:
    engine = db.make_engine(get_settings().database_url)
    await db.init_db(engine)
    app.state.engine = engine
    app.state.session_factory = db.make_session_factory(engine)
    yield
    await engine.dispose()


def create_app() -> FastAPI:
    app = FastAPI(title="Word Games server", version="0.1.0", lifespan=lifespan)

    @app.get("/health")
    async def health() -> dict[str, str]:
        return {"status": "ok"}

    return app
