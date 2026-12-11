"""Daily scrape job + APScheduler wiring (Stage A3; decisions D2, D8, D10, D15).

Card W1b: the daily job scrapes **both** games — Connections and Wordle —
for the *same* Melbourne puzzle date. The day rolls at the scrape hour
(``scraper.puzzle_day``); there is no per-game roll and no prefetch (the
user-locked decision: Wordle uses the same day-roll as Connections).

``run_daily_scrape`` runs one Melbourne puzzle date through the Stage A2
pipeline (Connections) and the W1a Wordle pipeline with retry/backoff,
logs a ``ScrapeRun`` row **per game**, and on **final** failure of a game
sends one alert to ``settings.admin_email`` naming that game (D8).
Alert-sending failures are logged, never raised — the job must survive a
broken mail relay, and one game's failure never stops the other game.

It returns a per-game summary: ``{"connections": ScrapeResult | None,
"wordle": WordleScrapeResult | None}`` (``None`` = that game failed).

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

from app import leaderboard, models, scraper, wordle
from app.config import DEFAULT_SCRAPE_RETRY_DELAYS, Settings
from app.trails import daily as trails_daily

logger = logging.getLogger(__name__)

# The games the daily job scrapes, in order (registry order, D13).
GAMES: tuple[tuple[str, Callable], ...] = (
    ("connections", scraper.scrape_date),
    ("wordle", wordle.scrape_wordle_date),
)


async def _scrape_game_with_retry(
    session_factory: async_sessionmaker[AsyncSession],
    client: httpx.AsyncClient,
    mailer,
    settings: Settings,
    game: str,
    scrape_fn: Callable,
    date,
    sleep: Callable[[float], object],
):
    """Retry/backoff + ScrapeRun + one failure alert for ONE game.

    Returns the scrape result on success, ``None`` on final failure. Never
    raises: a broken mail relay is logged, not propagated (D8).
    """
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
                result = await scrape_fn(session, client, date, settings.images_dir)
            status = "success"
            error_text = None
            break
        except Exception as exc:  # noqa: BLE001 — any pipeline failure retries/alerts
            error_text = f"{type(exc).__name__}: {exc}"
            logger.warning(
                "daily %s scrape attempt %d/%d failed for %s: %s",
                game, attempt, max_attempts, date.isoformat(), error_text,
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
                game=game,
                status=status,
                attempts=attempts,
                started_at=started_at,
                finished_at=finished_at,
                error=error_text,
            )
        )
        await session.commit()

    if status == "success":
        logger.info(
            "daily %s scrape succeeded for %s on attempt %d",
            game, date.isoformat(), attempts,
        )
        return result

    logger.error(
        "daily %s scrape FAILED for %s after %d attempts: %s",
        game, date.isoformat(), attempts, error_text,
    )
    subject = f"WordGames daily {game} scrape failed for {date.isoformat()}"
    text = (
        f"The daily {game} scrape for {date.isoformat()} failed after "
        f"{attempts} attempt(s).\n\nLast error:\n{error_text}\n"
    )
    try:
        await mailer.send_alert(settings.admin_email, subject, text)
    except Exception:  # noqa: BLE001 — Mailer already guards, but never crash the job
        logger.exception(
            "failure alert for %s %s could not be sent", game, date.isoformat()
        )
    return None


async def run_daily_scrape(
    session_factory: async_sessionmaker[AsyncSession],
    client: httpx.AsyncClient,
    mailer,
    settings: Settings,
    date=None,
    clock: Callable[[], datetime] | None = None,
    sleep: Callable[[float], object] | None = None,
):
    """Scrape one Melbourne date for BOTH games with retry/backoff.

    Resolves the date once (``puzzle_day`` — the same roll hour for every
    game) and wipes older leaderboard days once (across all games). For each
    game it runs the retry loop, logs a ``ScrapeRun`` row with the game and,
    on final failure, sends one alert naming that game (D8).

    ``date``/``clock``/``sleep`` are injectable seams (AGENTS.md test rules):
    tests pin the Melbourne date and record backoff delays instead of waiting.

    Returns a per-game summary dict: ``game -> result or None`` (``None`` =
    that game's scrape failed; the other game still ran).
    """
    if date is None:
        if clock is None:
            clock = lambda: datetime.now(timezone.utc)  # noqa: E731
        date = scraper.puzzle_day(clock, settings.puzzle_timezone, settings.scrape_hour)
        # The scheduled run starts a new puzzle day: wipe older leaderboards
        # (once, across all games — wipe_before deletes by date).
        await leaderboard.wipe_before(session_factory, date)
    if sleep is None:
        sleep = asyncio.sleep

    results: dict[str, object] = {}
    for game, scrape_fn in GAMES:
        results[game] = await _scrape_game_with_retry(
            session_factory, client, mailer, settings, game, scrape_fn, date, sleep
        )
    return results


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
    # Trails (D42): keep a week of generated puzzles queued. Runs five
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
