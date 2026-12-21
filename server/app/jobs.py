"""Daily scrape job + APScheduler wiring (Stage A3; decisions D2, D8, D10, D15).

Card W1b: the daily job scrapes both Connections and Wordle for the *same*
Melbourne puzzle date. Card S2 (D43): **Strands** joins the same job — the
source Strands scrape runs with the same retry/backoff, and on FINAL failure
the day's board is generated from the theme bank (``strands_daily.ensure_day``
with the computed launch-based puzzle number) so the day is never empty. The
fallback folds into the ONE failure alert for the game (D8).

The day rolls at the scrape hour (``scraper.puzzle_day``); there is no
per-game roll and no prefetch (the user-locked decision: every game uses the
same day-roll as Connections).

``run_daily_scrape`` runs one Melbourne puzzle date through every pipeline
in ``GAMES`` with retry/backoff, logs a ``ScrapeRun`` row **per game**, and
on **final** failure of a game sends one alert to ``settings.admin_email``
naming that game (D8). Alert-sending failures are logged, never raised — the
job must survive a broken mail relay, and one game's failure never stops the
others. After the games, a fallback-capable bank check (S2) keeps the theme
bank healthy enough to cover a generated fallback day.

It returns a per-game summary: ``game -> ScrapeResult | None`` (``None`` =
that game failed).

``build_scheduler`` produces an ``AsyncIOScheduler`` whose cron trigger fires
at 03:00 in ``settings.puzzle_timezone`` (zone-based, DST-safe — never a fixed
UTC offset). The 7-day theme-bank top-up job is RETIRED (D43 §6): the theme
bank is the on-demand fallback, not a queue. The app lifespan starts/stops the
scheduler only when ``settings.scheduler_enabled`` is true (default false, so
tests/CI never run a live scheduler).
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

from app import leaderboard, models, scraper, sudoku, wordle
from app.config import DEFAULT_SCRAPE_RETRY_DELAYS, Settings
from app.strands import daily as strands_daily
from app.strands import scraper as strands_scraper

logger = logging.getLogger(__name__)

# The games the daily job scrapes, in order (registry order, D13). Sudoku
# (card S1) has NO fallback generator — there is no theme bank to fall back
# to — so its final failure is the single D8 alert naming the game.
GAMES: tuple[tuple[str, Callable], ...] = (
    ("connections", scraper.scrape_date),
    ("wordle", wordle.scrape_wordle_date),
    ("strands", strands_scraper.scrape_strands_date),
    ("sudoku", sudoku.scrape_sudoku_date),
)


async def _strands_fallback(session_factory: async_sessionmaker[AsyncSession], date) -> str:
    """Generate the day's Strands board from the theme bank (D43 §6).

    Runs on FINAL failure of the Strands scrape so the day is never empty.
    The seed bank is imported FIRST (S2 review N1): on a fresh volume — a new
    deploy's first 03:00 run — the bank is empty until something imports the
    seeds, and the seed file ships with the server, so the fallback must not
    report "no puzzle" just because no import has happened yet (the sibling
    call site ``strands/api.py::_serve`` imports before ``ensure_day`` too).
    The fallback row keeps ``source="generated"`` and the generator's own
    lightbulb rows; its puzzle number is the computed launch-based number
    (``strands_scraper.puzzle_number``), NOT ``max + 1``. A Sidekick URL is
    never built for a fallback day — generated days have no Sidekick article.

    Returns ONE sentence folded into the single failure alert: either
    "generated fallback served for <date>" or "no puzzle for <date>".
    Generation failures (empty bank, layout errors) must never crash the job.
    """
    try:
        async with session_factory() as session:
            await strands_daily.import_seed_themes(session)
            result = await strands_daily.ensure_day(
                session, date, number=strands_scraper.puzzle_number(date)
            )
    except Exception as exc:  # noqa: BLE001 — the fallback must never crash the job
        logger.exception("strands fallback generation crashed for %s", date.isoformat())
        return (
            f"no puzzle for {date.isoformat()}: fallback generation failed: "
            f"{type(exc).__name__}: {exc}"
        )
    if result.created:
        return f"generated fallback served for {date.isoformat()} (theme {result.theme})"
    if result.error:
        return f"no puzzle for {date.isoformat()}: {result.error}"
    return f"a board already exists for {date.isoformat()}; nothing to generate"


#: Final-failure recovery per game (D43 §6): the game whose day is generated
#: from the theme bank when the scrape fails, so the day is never empty. The
#: fallback's sentence is folded into the game's ONE failure alert (D8).
FALLBACKS: dict[str, Callable] = {"strands": _strands_fallback}


async def _scrape_game_with_retry(
    session_factory: async_sessionmaker[AsyncSession],
    client: httpx.AsyncClient,
    mailer,
    settings: Settings,
    game: str,
    scrape_fn: Callable,
    date,
    sleep: Callable[[float], object],
    fallback: Callable | None = None,
):
    """Retry/backoff + ScrapeRun + one failure alert for ONE game.

    Returns the scrape result on success, ``None`` on final failure. Never
    raises: a broken mail relay is logged, not propagated (D8). A
    ``PermanentScrapeError`` (D55: the published payload is invalid) is final
    at once — no further attempts, no backoff sleep. On FINAL
    failure, *fallback* (if the game has one — S2: strands) recovers the day
    and its sentence is folded into the SAME single alert.
    """
    delays = settings.scrape_retry_delays
    max_attempts = settings.scrape_max_attempts
    started_at = datetime.now(timezone.utc)
    attempts = 0
    status = "failed"
    error_text: str | None = None
    permanent = False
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
            if isinstance(exc, scraper.PermanentScrapeError):
                # D55: the published payload itself is invalid — another
                # fetch returns the same data, so skip the remaining retries
                # and go straight to the final-failure path (alert/fallback).
                logger.warning(
                    "daily %s scrape for %s: the published data is invalid, "
                    "not retrying", game, date.isoformat(),
                )
                permanent = True
                break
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
    if permanent:
        text += (
            "\nThe published puzzle data is invalid, so the scrape was not "
            "retried (retrying returns the same data).\n"
        )
    if fallback is not None:
        # S2 (D43 §6): recover the day (strands) and fold the outcome into
        # this ONE alert — (a) the scrape failed after N attempts, (b) the
        # fallback outcome. Other games keep their single-alert behaviour.
        text += "\n" + await fallback(session_factory, date) + "\n"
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
    """Scrape one Melbourne date for every game in ``GAMES`` with retry/backoff.

    Resolves the date once (``puzzle_day`` — the same roll hour for every
    game) and wipes older leaderboard days once (across all games). For each
    game it runs the retry loop, logs a ``ScrapeRun`` row with the game and,
    on final failure, sends one alert naming that game (D8). Strands (S2) has
    a fallback: on final failure the day's board is generated from the theme
    bank and the outcome folds into the SAME alert.

    After the games, the fallback-capable bank check (S2) makes sure the seed
    bank is present and counts fresh ready themes; one alert goes out when
    fewer than ``strands_daily.LOW_BANK`` remain. A broken check never crashes
    the job.

    ``date``/``clock``/``sleep`` are injectable seams (AGENTS.md test rules):
    tests pin the Melbourne date and record backoff delays instead of waiting.

    Returns a per-game summary dict: ``game -> result or None`` (``None`` =
    that game's scrape failed; the other games still ran).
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
            session_factory, client, mailer, settings, game, scrape_fn, date, sleep,
            fallback=FALLBACKS.get(game),
        )

    # S2 (D43 §6): fallback-capable bank check — the theme bank must keep
    # enough fresh themes to cover a generated fallback day. One alert when
    # it is low; a broken check or mail never crashes the job.
    try:
        fresh, health_text = await strands_daily.check_fallback_bank(session_factory, date)
        if health_text:
            await mailer.send_alert(
                settings.admin_email,
                f"WordGames Strands fallback bank low ({date.isoformat()})",
                health_text,
            )
    except Exception:  # noqa: BLE001 — the bank check must never crash the job
        logger.exception("strands fallback bank check could not complete")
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
    # S2 (D43 §6): the 7-day theme-bank top-up job is RETIRED. Strands now
    # joins the daily scrape (GAMES) with the theme bank as on-demand
    # fallback, so there is no queue to keep topped up. The low-bank health
    # signal runs inside ``run_daily_scrape`` (``strands_daily.check_fallback_bank``).
    return scheduler
