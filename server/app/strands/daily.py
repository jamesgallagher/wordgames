"""Strands theme bank and daily puzzle generation (card T1c; card S2, D43 §6).

- :func:`import_seed_themes` loads ``data/themes.json`` (the original seed
  bank) into ``strands_themes``; existing rows are never overwritten, so admin
  edits survive restarts.
- :func:`ensure_day` is the on-demand path: the API uses it when today's
  puzzle is missing (first boot, scheduler disabled in dev), and the daily
  job uses it as the STRANDS FALLBACK when the source scrape fails after all
  retries (S2) — the day is then never empty, with ``source="generated"``
  and the generator's own lightbulb rows. A day that already has a puzzle is
  never touched, so a served board is frozen. Boards are generated in a
  worker thread (the search is CPU-bound and must not stall the event loop).
- The 7-day top-up QUEUE is retired (S2, D43 §6): the theme bank, generator
  and admin theme management stay — they are the fallback. What remains of
  the old top-up alert is the low-bank health signal
  (:func:`check_fallback_bank`): one alert when fewer than ``LOW_BANK``
  fresh ready themes remain, wording adapted for fallback readiness.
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
from dataclasses import dataclass
from datetime import date, timedelta
from pathlib import Path

from sqlalchemy import func, select
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from app import models
from app.strands import generator
from app.strands.generator import GenerationError, Theme

logger = logging.getLogger(__name__)

SEED_THEMES_FILE = Path(__file__).parent / "data" / "themes.json"

REUSE_AFTER_DAYS = 180
#: Alert when fewer fresh ready themes than this remain for fallbacks.
LOW_BANK = 7
#: Themes tried for one day before giving up on that day.
THEMES_PER_DAY = 5


def load_seed_file(path: Path = SEED_THEMES_FILE) -> list[Theme]:
    data = json.loads(path.read_text(encoding="utf-8"))
    return [Theme.from_dict(entry) for entry in data["themes"]]


def theme_from_row(row: models.StrandsTheme) -> Theme:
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
    existing = set((await session.execute(select(models.StrandsTheme.slug))).scalars())
    added = 0
    for theme in load_seed_file(path):
        if theme.id in existing:
            continue
        session.add(
            models.StrandsTheme(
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
    return hashlib.sha256(f"strands-order:{slug}".encode()).hexdigest()


def _is_fresh(row: models.StrandsTheme, day: date) -> bool:
    if row.last_used is None:
        return True
    return date.fromisoformat(row.last_used) <= day - timedelta(days=REUSE_AFTER_DAYS)


async def choose_themes(session: AsyncSession, day: date) -> tuple[list[models.StrandsTheme], bool]:
    """Ready themes to try for *day*, best first, and whether this is a reuse
    fallback (no fresh theme left)."""
    rows = list(
        (await session.execute(
            select(models.StrandsTheme).where(models.StrandsTheme.status == "ready")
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
        select(models.StrandsTheme).where(models.StrandsTheme.status == "ready")
    )).scalars()
    return sum(1 for r in rows if _is_fresh(r, day))


async def _next_number(session: AsyncSession) -> int:
    current = (await session.execute(select(func.max(models.StrandsPuzzle.number)))).scalar()
    return (current or 0) + 1


@dataclass
class DayResult:
    day: str
    created: bool = False
    theme: str | None = None
    reused: bool = False
    error: str | None = None


async def ensure_day(session: AsyncSession, day: date, prefer: str | None = None,
                     number: int | None = None) -> DayResult:
    """Make the puzzle for *day* if it does not exist yet. Never replaces one.

    *prefer* (admin regenerate) tries that ready theme first; *number* keeps
    a regenerated day's puzzle number instead of taking the next one.

    Concurrent first-ever creation of the same day is idempotent (review
    finding 5): two callers can both pass the exists check and race on the
    ``puzzle_date`` unique constraint — the loser rolls back and reloads the
    winner's row instead of raising.
    """
    result = DayResult(day=day.isoformat())
    exists = (await session.execute(
        select(models.StrandsPuzzle.id).where(models.StrandsPuzzle.puzzle_date == day.isoformat())
    )).scalar()
    if exists is not None:
        return result
    candidates, reused = await choose_themes(session, day)
    if prefer:
        chosen = (await session.execute(select(models.StrandsTheme).where(
            models.StrandsTheme.slug == prefer, models.StrandsTheme.status == "ready"))).scalar()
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
            logger.warning("strands: theme %s failed for %s: %s", row.slug, day, exc)
            continue
        try:
            session.add(
                models.StrandsPuzzle(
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
        except IntegrityError:
            # Review finding 5: the loser of the unique-constraint race rolls
            # back — its theme's ``last_used`` change goes with it — and
            # reloads the winner's row. Idempotent, no 500.
            await session.rollback()
            existing = (await session.execute(
                select(models.StrandsPuzzle).where(
                    models.StrandsPuzzle.puzzle_date == day.isoformat()
                )
            )).scalar_one_or_none()
            if existing is not None:
                result.theme = existing.theme_slug
            logger.warning(
                "strands: concurrent first-ever ensure_day for %s raced on the "
                "unique constraint; reloaded the existing row=%s",
                day, existing is not None,
            )
            return result
        result.created, result.theme, result.reused = True, row.slug, reused
        return result
    result.error = "; ".join(errors)
    return result


def bank_alert_text(fresh: int) -> str | None:
    """The low-bank health signal (S2), or None when the bank is healthy.

    Wording is fallback-readiness (D43 §6), not queueing: the bank only has
    to cover the days the source Strands scrape fails, not a pre-generated
    week of boards.
    """
    if fresh >= LOW_BANK:
        return None
    return (
        f"Strands fallback bank is low: only {fresh} fresh theme(s) left "
        f"(alert threshold {LOW_BANK}). A generated fallback may not be "
        f"available if the daily Strands scrape fails — add themes on the "
        f"admin page.\n"
    )


async def check_fallback_bank(
    session_factory: async_sessionmaker[AsyncSession], day: date
) -> tuple[int, str | None]:
    """Fallback-capable bank check (S2): import any missing seed themes, then
    count the fresh ready themes left for *day*. Returns ``(fresh, alert)`` —
    the daily job folds ``alert`` into one admin alert when it is not None.
    """
    async with session_factory() as session:
        await import_seed_themes(session)
        fresh = await fresh_theme_count(session, day)
    return fresh, bank_alert_text(fresh)
