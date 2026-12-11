"""Trails theme bank and daily puzzle queue (card T1c; plan §5.6).

- :func:`import_seed_themes` loads ``data/themes.json`` (the original seed
  bank) into ``trails_themes``; existing rows are never overwritten, so admin
  edits survive restarts.
- :func:`top_up` makes sure a puzzle exists for today and the next six
  puzzle days. It never touches a day that already has a puzzle, so a served
  board is frozen. Boards are generated in a worker thread (the search is
  CPU-bound and must not stall the event loop).
- :func:`ensure_day` is the on-demand path the API uses when today's puzzle
  is missing (first boot, scheduler disabled in dev).
- Theme choice: a ready theme never used, or not used within
  ``REUSE_AFTER_DAYS``; family themes first, then a fixed pseudo-random order
  so the seed bank isn't served alphabetically. With none left, the
  least-recently-used ready theme is reused and the admin is alerted.

Only the mailer and the clock are external boundaries (D26); tests use a
real temp SQLite database and the real generator.
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import logging
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Callable

from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from app import models
from app.trails import generator
from app.trails.generator import GenerationError, Theme

logger = logging.getLogger(__name__)

SEED_THEMES_FILE = Path(__file__).parent / "data" / "themes.json"

QUEUE_DAYS = 7
REUSE_AFTER_DAYS = 180
#: Alert when fewer fresh ready themes than this remain after a top-up.
LOW_BANK = 7
#: Themes tried for one day before giving up on that day.
THEMES_PER_DAY = 5


def load_seed_file(path: Path = SEED_THEMES_FILE) -> list[Theme]:
    data = json.loads(path.read_text(encoding="utf-8"))
    return [Theme.from_dict(entry) for entry in data["themes"]]


def theme_from_row(row: models.TrailsTheme) -> Theme:
    return Theme(
        id=row.slug,
        clue=row.clue,
        explain=row.explain,
        crossing=tuple(json.loads(row.crossing_json)),
        words=tuple(json.loads(row.words_json)),
        author=row.author,
    )


async def import_seed_themes(session: AsyncSession, path: Path = SEED_THEMES_FILE) -> int:
    """Insert seed themes that are not in the database yet; returns how many."""
    existing = set((await session.execute(select(models.TrailsTheme.slug))).scalars())
    added = 0
    for theme in load_seed_file(path):
        if theme.id in existing:
            continue
        session.add(
            models.TrailsTheme(
                slug=theme.id,
                clue=theme.clue,
                explain=theme.explain,
                crossing_json=json.dumps(list(theme.crossing)),
                words_json=json.dumps(list(theme.words)),
                author=theme.author,
                source="seed",
                status="ready",
            )
        )
        added += 1
    await session.commit()
    return added


def _shuffle_key(slug: str) -> str:
    return hashlib.sha256(f"trails-order:{slug}".encode()).hexdigest()


def _is_fresh(row: models.TrailsTheme, day: date) -> bool:
    if row.last_used is None:
        return True
    return date.fromisoformat(row.last_used) <= day - timedelta(days=REUSE_AFTER_DAYS)


async def choose_themes(session: AsyncSession, day: date) -> tuple[list[models.TrailsTheme], bool]:
    """Ready themes to try for *day*, best first, and whether this is a reuse
    fallback (no fresh theme left)."""
    rows = list(
        (await session.execute(
            select(models.TrailsTheme).where(models.TrailsTheme.status == "ready")
        )).scalars()
    )
    fresh = [r for r in rows if _is_fresh(r, day)]
    if fresh:
        fresh.sort(key=lambda r: (r.source != "family", r.last_used is not None,
                                  r.last_used or "", _shuffle_key(r.slug)))
        return fresh, False
    rows.sort(key=lambda r: (r.last_used or "", _shuffle_key(r.slug)))
    return rows, True


async def fresh_theme_count(session: AsyncSession, day: date) -> int:
    rows = (await session.execute(
        select(models.TrailsTheme).where(models.TrailsTheme.status == "ready")
    )).scalars()
    return sum(1 for r in rows if _is_fresh(r, day))


async def _next_number(session: AsyncSession) -> int:
    current = (await session.execute(select(func.max(models.TrailsPuzzle.number)))).scalar()
    return (current or 0) + 1


@dataclass
class DayResult:
    day: str
    created: bool = False
    theme: str | None = None
    reused: bool = False
    error: str | None = None


@dataclass
class TopUpReport:
    days: list[DayResult] = field(default_factory=list)
    fresh_themes_left: int = 0

    @property
    def created(self) -> list[str]:
        return [d.day for d in self.days if d.created]

    @property
    def failed(self) -> list[DayResult]:
        return [d for d in self.days if d.error]

    @property
    def reused(self) -> list[DayResult]:
        return [d for d in self.days if d.reused]


async def ensure_day(session: AsyncSession, day: date, prefer: str | None = None,
                     number: int | None = None) -> DayResult:
    """Make the puzzle for *day* if it does not exist yet. Never replaces one.

    *prefer* (admin regenerate) tries that ready theme first; *number* keeps
    a regenerated day's puzzle number instead of taking the next one.
    """
    result = DayResult(day=day.isoformat())
    exists = (await session.execute(
        select(models.TrailsPuzzle.id).where(models.TrailsPuzzle.puzzle_date == day.isoformat())
    )).scalar()
    if exists is not None:
        return result
    candidates, reused = await choose_themes(session, day)
    if prefer:
        chosen = (await session.execute(select(models.TrailsTheme).where(
            models.TrailsTheme.slug == prefer, models.TrailsTheme.status == "ready"))).scalar()
        if chosen is not None:
            candidates = [chosen, *[c for c in candidates if c.slug != prefer]]
    if not candidates:
        result.error = "the theme bank has no ready themes"
        return result
    errors: list[str] = []
    for row in candidates[:THEMES_PER_DAY]:
        theme = theme_from_row(row)
        try:
            puzzle = await asyncio.to_thread(generator.generate_any, theme, day.isoformat())
        except GenerationError as exc:
            errors.append(f"{row.slug}: {exc}")
            logger.warning("trails: theme %s failed for %s: %s", row.slug, day, exc)
            continue
        session.add(
            models.TrailsPuzzle(
                puzzle_date=day.isoformat(),
                number=number if number is not None else await _next_number(session),
                theme_slug=row.slug,
                board_json=json.dumps(puzzle.board_payload()),
                hints_json=json.dumps(puzzle.lightbulb_hints()),
                seed=puzzle.seed,
                generator_version=puzzle.generator_version,
            )
        )
        row.last_used = day.isoformat()
        await session.commit()
        result.created, result.theme, result.reused = True, row.slug, reused
        return result
    result.error = "; ".join(errors)
    return result


async def top_up(session_factory: async_sessionmaker[AsyncSession], today: date,
                 days: int = QUEUE_DAYS) -> TopUpReport:
    """Make sure puzzles exist for *today* and the following days."""
    report = TopUpReport()
    async with session_factory() as session:
        await import_seed_themes(session)
        for offset in range(days):
            report.days.append(await ensure_day(session, today + timedelta(days=offset)))
        report.fresh_themes_left = await fresh_theme_count(session, today + timedelta(days=days))
    return report


def alert_text(report: TopUpReport) -> str | None:
    """The admin alert for a top-up, or None when all is well."""
    lines: list[str] = []
    for d in report.failed:
        lines.append(f"- No puzzle for {d.day}: {d.error}")
    for d in report.reused:
        lines.append(f"- {d.day} reuses theme {d.theme!r}: no fresh theme was left")
    if report.fresh_themes_left < LOW_BANK:
        lines.append(
            f"- Only {report.fresh_themes_left} fresh themes left after the queue "
            f"(alert below {LOW_BANK}). Add themes on the admin page."
        )
    if not lines:
        return None
    return "Trails daily top-up needs attention:\n\n" + "\n".join(lines) + "\n"


async def run_top_up(session_factory: async_sessionmaker[AsyncSession], mailer, settings,
                     clock: Callable[[], datetime] | None = None) -> TopUpReport:
    """Scheduled job: top up the queue for the current puzzle day and alert
    the admin when days failed, a theme was reused or the bank is low."""
    from app import scraper  # local: avoids a module cycle at import time

    clock = clock or (lambda: datetime.now(timezone.utc))
    today = scraper.puzzle_day(clock, settings.puzzle_timezone, settings.scrape_hour)
    report = await top_up(session_factory, today)
    logger.info("trails top-up for %s created %s", today, report.created or "nothing")
    text = alert_text(report)
    if text:
        try:
            await mailer.send_alert(settings.admin_email,
                                    f"WordGames Trails needs attention ({today.isoformat()})", text)
        except Exception:  # noqa: BLE001 — never crash the job over mail
            logger.exception("trails alert could not be sent")
    return report
