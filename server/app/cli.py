"""Manual scrape command-line entry point (``python -m app.cli scrape --all``).

Why this exists (card DEPLOY-1): the deploy pipeline scrapes the current day
right after the container is recreated, so the app never serves an empty day.
The scheduled 03:00 job (``jobs.run_daily_scrape``) already does that, but a
deploy needs a *manual*, scriptable run whose exit code says "is today's
puzzle actually in the database?" — that is the whole job of this module.

Two deliberate differences from the scheduled run:

* **No leaderboard wipe.** The scheduled run resolves the day itself and, as a
  side effect, wipes older leaderboard days (``jobs.run_daily_scrape`` only
  does that when ``date is None``). A manual deploy-time scrape must NOT
  destroy history, so this module resolves the day and passes it EXPLICITLY.
* **A post-check, not just a return value.** ``run_daily_scrape`` reports a
  per-game success/None summary, but "the scrape call returned" is not "the
  day is served": Strands recovers a failed scrape from the theme bank
  (D43 §6), and a frozen scraped row short-circuits. So after the run this
  module re-queries the database for each game's row for the day and prints
  one line per game (``succeeded`` / ``failed`` / ``failed-but-fallback-served``).

Exit codes (the deploy pipeline branches on them): ``0`` iff every game has a
row for the day; ``1`` otherwise (a game is missing); ``2`` for usage errors
(missing ``--all``, malformed ``--date``).

Testability (AGENTS.md D26): the production seams are wired exactly like the
app lifespan (``main.py``) — real settings, real SQLite, real outbound client,
real mailer — but ``client_factory`` / ``mailer_factory`` / ``clock`` are
injectable so tests substitute ``httpx.MockTransport`` (the source HTTP
boundary), a capturing mailer and a fake clock. Nothing of ours is mocked; the
database is a real temp SQLite file. ``--date`` pins the day (a test seam).
"""

from __future__ import annotations

import argparse
import asyncio
import sys
from collections.abc import Callable
from datetime import date, datetime, timezone

import httpx
from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from app import db, http as http_module, jobs, models, scraper
from app.config import ConfigError, Settings, get_settings
from app.mailer import Mailer, create_mailer

# The post-check: each game's "is the day served?" row, by model and the date
# column that holds the Melbourne puzzle date. Connections and Wordle store it
# as ``print_date``; Strands and Sudoku store it as ``puzzle_date``
# (models.StrandsPuzzle / models.SudokuPuzzle) — the column name differs per
# game, so it is part of the table. Sudoku's day is the three
# ``sudoku_puzzles`` rows (easy/medium/hard); the check mirrors the siblings:
# the day is served when at least one row exists for it.
GAME_ROW_CHECKS: tuple[tuple[str, type, str], ...] = (
    ("connections", models.Puzzle, "print_date"),
    ("wordle", models.WordlePuzzle, "print_date"),
    ("strands", models.StrandsPuzzle, "puzzle_date"),
    ("sudoku", models.SudokuPuzzle, "puzzle_date"),
)


def _default_clock() -> datetime:
    return datetime.now(timezone.utc)


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python -m app.cli",
        description="Manual Word Games server commands.",
    )
    sub = parser.add_subparsers(dest="command", required=True)
    scrape = sub.add_parser(
        "scrape",
        help="Scrape every game for one Melbourne puzzle day.",
    )
    # --all is explicit on purpose: a manual scrape touches every game, and a
    # missing flag is a usage error (exit 2), never a silent partial run.
    scrape.add_argument(
        "--all",
        action="store_true",
        help="scrape all games (connections, wordle, strands, sudoku) for the day",
    )
    scrape.add_argument(
        "--date",
        metavar="YYYY-MM-DD",
        help="pin the puzzle day instead of resolving it from the clock",
    )
    return parser


async def _has_row(
    session_factory: async_sessionmaker[AsyncSession],
    model: type,
    column: str,
    day: date,
) -> bool:
    """True when *model* has a row whose date column equals *day*."""
    date_col = getattr(model, column)
    stmt = select(func.count()).select_from(model).where(
        date_col == day.isoformat()
    )
    async with session_factory() as session:
        return (await session.execute(stmt)).scalar_one() > 0


async def _scrape_all(
    pinned: date | None,
    client_factory: Callable[[], httpx.AsyncClient],
    mailer_factory: Callable[[Settings], Mailer],
    clock: Callable[[], datetime],
) -> int:
    """Wire the production seams (like the lifespan) and run one day.

    Returns the process exit code: 0 iff every game has a row for the day.
    """
    settings = get_settings()
    engine = db.make_engine(settings.database_url)
    await db.init_db(engine)
    session_factory = db.make_session_factory(engine)

    client = client_factory()
    mailer = mailer_factory(settings)
    try:
        # Resolve the day and pass it EXPLICITLY: with ``date`` set,
        # ``run_daily_scrape`` skips the older-leaderboard wipe that only a
        # scheduled run (``date is None``) performs. A deploy-time scrape must
        # never destroy history.
        if pinned is not None:
            day = pinned
        else:
            day = scraper.puzzle_day(
                clock, settings.puzzle_timezone, settings.scrape_hour
            )

        results = await jobs.run_daily_scrape(
            session_factory,
            client,
            mailer,
            settings,
            date=day,
            sleep=asyncio.sleep,
        )

        print(f"scrape day {day.isoformat()}")
        exit_code = 0
        for game, model, column in GAME_ROW_CHECKS:
            has_row = await _has_row(session_factory, model, column, day)
            if has_row and results.get(game) is not None:
                outcome = "succeeded"
            elif has_row:
                # The scrape failed but the day is still served — Strands'
                # theme bank fallback (D43 §6) or a frozen scraped row.
                outcome = "failed-but-fallback-served"
            else:
                outcome = "failed"
                exit_code = 1
            print(f"{game}: {outcome}")
        return exit_code
    finally:
        await client.aclose()
        await engine.dispose()


def main(
    argv: list[str] | None = None,
    *,
    client_factory: Callable[[], httpx.AsyncClient] = http_module.make_client,
    mailer_factory: Callable[[Settings], Mailer] = create_mailer,
    clock: Callable[[], datetime] | None = None,
) -> int:
    """CLI entry point. Returns the process exit code (see the module docstring).

    ``client_factory`` / ``mailer_factory`` / ``clock`` default to the
    production seams (real outbound client, real mailer, wall clock); tests
    inject ``httpx.MockTransport``, a capturing mailer and a fake clock so no
    test reaches the network, opens SMTP or depends on wall-clock time.
    """
    parser = _build_parser()
    try:
        args = parser.parse_args(argv)
    except SystemExit as exc:
        # argparse signals usage errors (and --help) by exiting; surface the
        # code as a return value so callers and tests get an int.
        return int(exc.code) if exc.code is not None else 0

    if not args.all:
        print(
            "error: --all is required (a manual scrape runs every game)",
            file=sys.stderr,
        )
        return 2

    pinned: date | None = None
    if args.date is not None:
        try:
            pinned = date.fromisoformat(args.date)
        except ValueError:
            print(
                f"error: --date must be YYYY-MM-DD, got {args.date!r}",
                file=sys.stderr,
            )
            return 2

    if clock is None:
        clock = _default_clock

    try:
        return asyncio.run(
            _scrape_all(pinned, client_factory, mailer_factory, clock)
        )
    except ConfigError as exc:
        # A misconfigured deployment (blank JWT_SECRET, bad DATABASE_URL, …)
        # must fail loudly with a clear message, not a traceback.
        print(f"error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())