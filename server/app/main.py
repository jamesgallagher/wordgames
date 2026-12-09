"""FastAPI app factory.

Stage A3: the lifespan owns the outbound HTTP client, the mailer and the
daily-scrape scheduler. The scheduler starts/stops **only** when
``settings.scheduler_enabled`` is true (default false) so tests and CI never
run a live scheduler.

Testability seams: ``create_app`` accepts a settings factory, an outbound
HTTP-client factory and a scheduler factory; production uses the real ones by
default. Tests inject ``httpx.MockTransport`` clients and inert schedulers, so
no test can reach the live network or fire the 03:00 cron job.
"""

import logging
from collections.abc import AsyncIterator, Callable
from contextlib import asynccontextmanager
from typing import Any

import httpx
from fastapi import FastAPI

from app import db, http as http_module, jobs
from app.config import Settings, get_settings
from app.mailer import create_mailer

logger = logging.getLogger(__name__)

# Injected in tests: a client over MockTransport and an inert scheduler stub.
ClientFactory = Callable[[], httpx.AsyncClient]
SchedulerFactory = Callable[..., Any]


def create_app(
    *,
    settings_factory: Callable[[], Settings] = get_settings,
    client_factory: ClientFactory = http_module.make_client,
    scheduler_factory: SchedulerFactory = jobs.build_scheduler,
) -> FastAPI:
    """Build the app; all boundaries default to their production implementations."""

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        settings = settings_factory()
        engine = db.make_engine(settings.database_url)
        await db.init_db(engine)
        app.state.engine = engine
        app.state.session_factory = db.make_session_factory(engine)

        client = client_factory()
        mailer = create_mailer(settings)

        scheduler = None
        if settings.scheduler_enabled:
            scheduler = scheduler_factory(
                settings,
                job_kwargs={
                    "session_factory": app.state.session_factory,
                    "client": client,
                    "mailer": mailer,
                    "settings": settings,
                },
            )
            scheduler.start()
            logger.info(
                "daily-scrape scheduler started (03:00 %s)", settings.puzzle_timezone
            )
        app.state.scheduler = scheduler

        try:
            yield
        finally:
            if scheduler is not None:
                scheduler.shutdown(wait=False)
            await client.aclose()
            await engine.dispose()

    app = FastAPI(title="Word Games server", version="0.1.0", lifespan=lifespan)

    @app.get("/health")
    async def health() -> dict[str, str]:
        return {"status": "ok"}

    return app
