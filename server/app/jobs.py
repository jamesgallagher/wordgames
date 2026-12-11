"""Daily scrape job + APScheduler wiring (Stage A3; decisions D2, D8, D10, D15).

``run_daily_scrape`` runs one Melbourne puzzle date through the Stage A2
pipeline with retry/backoff, logs a ``ScrapeRun`` row for every run, and on
**final** failure sends one alert to ``settings.admin_email``. Alert-sending
failures are logged, never raised — the job must survive a broken mail relay.

``build_scheduler`` produces an ``AsyncIOScheduler`` whose cron trigger fires
at 03:00 in ``settings.puzzle_timezone`` (zone-based, DST-safe — never a fixed
UTC offset). The app lifespan starts/stops it only when
``settings.scheduler_enabled`` is true (default false, so tests/CI never run
a live scheduler).
"""

import asyncio
import logging
from datetime import datetime, timezone
from typing import Callable
from zoneinfo import ZoneInfo

import httpx
from apscheduler.schedulers.asyncio import AsyncIOScheduler
from apscheduler.triggers.cron import CronTrigger
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from app import leaderboard, models, scraper
from app.config import DEFAULT_SCRAPE_RETRY_DELAYS, Settings
from app.trails import daily as trails_daily

logger = logging.getLogger(__name__)


async def run_daily_scrape(
    session_factory: async_sessionmaker[AsyncSession],
    client: httpx.AsyncClient,
    mailer,
    settings: Settings,
    date=None,
    clock: Callable[[], datetime] | None = None,
    sleep: Callable[[float], object] | None = None,
):
    """Scrape one Melbourne date with retry/backoff; log a ScrapeRun; alert once.

    ``date``/``clock``/``sleep`` are injectable seams (AGENTS.md test rules):
    tests pin the Melbourne date and record backoff delays instead of waiting.
    Returns the ``ScrapeResult`` on success, ``None`` on final failure.
    """
    if date is None:
        if clock is None:
            clock = lambda: datetime.now(timezone.utc)  # noqa: E731
        date = scraper.puzzle_day(clock, settings.puzzle_timezone, settings.scrape_hour)
        # The scheduled run starts a new puzzle day: wipe older leaderboards.
        await leaderboard.wipe_before(session_factory, date)
    if sleep is None:
        sleep = asyncio.sleep

    delays = settings.scrape_retry_delays
    max_attempts = settings.scrape_max_attempts
    started_at = datetime.now(timezone.utc)
    attempts = 0
    status = "failed"
    error_text: str | None = None
    result = None

    for attempt in range(1, max_attempts + 1):
        attempts = attempt
        try:
            async with session_factory() as session:
                result = await scraper.scrape_date(session, client, date, settings.images_dir)
            status = "success"
            error_text = None
            break
        except Exception as exc:  # noqa: BLE001 — any pipeline failure retries/alerts
            error_text = f"{type(exc).__name__}: {exc}"
            logger.warning(
                "daily scrape attempt %d/%d failed for %s: %s",
                attempt, max_attempts, date.isoformat(), error_text,
            )
            if attempt < max_attempts:
                effective_delays = delays or DEFAULT_SCRAPE_RETRY_DELAYS
                delay = effective_delays[min(attempt - 1, len(effective_delays) - 1)]
                await sleep(delay)

    finished_at = datetime.now(timezone.utc)
    async with session_factory() as session:
        session.add(
            models.ScrapeRun(
                puzzle_date=date.isoformat(),
                status=status,
                attempts=attempts,
                started_at=started_at,
                finished_at=finished_at,
                error=error_text,
            )
        )
        await session.commit()

    if status == "success":
        logger.info("daily scrape succeeded for %s on attempt %d", date.isoformat(), attempts)
        return result

    logger.error("daily scrape FAILED for %s after %d attempts: %s", date.isoformat(), attempts, error_text)
    subject = f"WordGames daily scrape failed for {date.isoformat()}"
    text = (
        f"The daily Connections scrape for {date.isoformat()} failed after "
        f"{attempts} attempt(s).\n\nLast error:\n{error_text}\n"
    )
    try:
        await mailer.send_alert(settings.admin_email, subject, text)
    except Exception:  # noqa: BLE001 — Mailer already guards, but never crash the job
        logger.exception("failure alert for %s could not be sent", date.isoformat())
    return None


def build_scheduler(settings: Settings, job_kwargs: dict) -> AsyncIOScheduler:
    """Cron scheduler: 03:00 daily in the puzzle timezone (zone-based, DST-safe).

    The scheduler is *not* started here — the app lifespan starts/stops it,
    and only when ``settings.scheduler_enabled`` is true.
    """
    scheduler = AsyncIOScheduler(timezone=ZoneInfo(settings.puzzle_timezone))
    trigger = CronTrigger(
        hour=settings.scrape_hour,
        minute=0,
        timezone=ZoneInfo(settings.puzzle_timezone),  # zone, never a fixed offset (D2)
    )
    scheduler.add_job(
        run_daily_scrape,
        trigger,
        id="daily-scrape",
        kwargs=job_kwargs,
    )
    # Trails (D37): keep a week of generated puzzles queued. Runs five
    # minutes after the scrape so the day roll (leaderboard wipe) is done.
    scheduler.add_job(
        trails_daily.run_top_up,
        CronTrigger(
            hour=settings.scrape_hour,
            minute=5,
            timezone=ZoneInfo(settings.puzzle_timezone),
        ),
        id="trails-top-up",
        kwargs={k: job_kwargs[k] for k in ("session_factory", "mailer", "settings") if k in job_kwargs},
    )
    return scheduler