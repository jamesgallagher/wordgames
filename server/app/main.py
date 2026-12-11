"""FastAPI app factory.

Stage A3: the lifespan owns the outbound HTTP client, the mailer and the
daily-scrape scheduler. The scheduler starts/stops **only** when
``settings.scheduler_enabled`` is true (default false) so tests and CI never
run a live scheduler.

Stage A4: the same lifespan also wires the OTP auth router (D14) and the
public open API router (D20), and exposes the shared seams both routers
read from ``app.state``: settings, session factory, clock, mailer and the
in-memory rate limiters.

Stage A4b: the OTP-gated admin router (``app/admin.py``) is wired here too;
the lifespan additionally exposes the outbound client factory on
``app.state.client_factory`` so the admin manual scrape trigger can build
its own client through the injected seam.

Testability seams: ``create_app`` accepts a settings factory, an outbound
HTTP-client factory, a scheduler factory, a mailer factory and a clock
factory; production uses the real ones by default. Tests inject
``httpx.MockTransport`` clients, inert schedulers, capturing mail senders
and fake clocks, so no test can reach the live network, fire the 03:00 cron
job, open an SMTP socket, or depend on wall-clock time for TTL/rate windows.
"""

import logging
from collections.abc import AsyncIterator, Callable
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from typing import Any

import httpx
from fastapi import FastAPI

from app import admin, api, auth, db, http as http_module, jobs
from app.config import Settings, get_settings
from app.mailer import Mailer, create_mailer
from app.trails import admin as trails_admin, api as trails_api
from app.ratelimit import SlidingWindowLimiter

logger = logging.getLogger(__name__)

# Injected in tests: a client over MockTransport and an inert scheduler stub.
ClientFactory = Callable[[], httpx.AsyncClient]
SchedulerFactory = Callable[..., Any]
MailerFactory = Callable[[Settings], Mailer]
ClockFactory = Callable[[], datetime]


def _default_clock() -> datetime:
    return datetime.now(timezone.utc)


def create_app(
    *,
    settings_factory: Callable[[], Settings] = get_settings,
    client_factory: ClientFactory = http_module.make_client,
    scheduler_factory: SchedulerFactory = jobs.build_scheduler,
    mailer_factory: MailerFactory = create_mailer,
    clock_factory: ClockFactory = _default_clock,
) -> FastAPI:
    """Build the app; all boundaries default to their production implementations."""

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        settings = settings_factory()
        engine = db.make_engine(settings.database_url)
        await db.init_db(engine)
        app.state.engine = engine
        app.state.session_factory = db.make_session_factory(engine)
        app.state.settings = settings
        app.state.clock = clock_factory  # callable seam (melbourne_today, TTLs)
        # Stage A4b: the outbound client factory seam, so the admin manual
        # scrape trigger builds its own client (and closes it afterwards).
        app.state.client_factory = client_factory

        client = client_factory()
        mailer = mailer_factory(settings)
        app.state.mailer = mailer

        # In-memory rate limiters (single container — see app/ratelimit.py).
        app.state.otp_ip_limiter = SlidingWindowLimiter(
            auth.MAX_OTP_REQUESTS_PER_IP_HOUR, 3600, app.state.clock
        )
        app.state.otp_email_limiter = SlidingWindowLimiter(
            auth.MAX_CODES_PER_EMAIL_HOUR, 3600, app.state.clock
        )
        app.state.public_limiter = SlidingWindowLimiter(
            api.PUBLIC_REQUESTS_PER_HOUR, 3600, app.state.clock
        )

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
                "daily-scrape scheduler started (%02d:00 %s)",
                settings.scrape_hour,
                settings.puzzle_timezone,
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

    app.include_router(auth.create_auth_router())
    app.include_router(api.create_api_router())
    app.include_router(admin.create_admin_router())
    # Trails (D37): public board/hint endpoints and the admin theme bank/queue.
    app.include_router(trails_api.create_trails_router())
    app.include_router(trails_admin.create_trails_admin_router())

    return app
