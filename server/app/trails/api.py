"""Trails public API (card T1d; plan §4; card S2 review N2).

- ``GET /api/trails/today`` — today's board (generated on demand if it has
  not been made yet, e.g. first boot or scheduler off in dev; on a scraped
  day it is the NYT board, on a fallback day the generated one — S2).
- ``GET /api/trails/{date}`` — a past or current day's board.
- ``GET /api/trails/{date}/hint`` — the four lightbulb rows (plan §8.3),
  shaped like the Wordle hint payload so the app's hint screen renders it,
  plus ``image_url`` for a scraped day's Sidekick artwork (S2, mirroring
  the Wordle hint payload: the URL is set only when the artwork file
  actually exists on disk; generated days have no artwork → ``null``).
- ``GET /api/trails/{date}/image`` — the artwork file itself.

Future days are never served (they would spoil the queue). Serving a day
sets ``served_at``, which freezes it: the admin can no longer regenerate it
— except a GENERATED row is only frozen once the day's scrape has settled
(review finding 2, the day-roll race), so a board generated on demand in
the seconds between the day roll and the scrape completing can still be
replaced by the NYT board.
Open and rate-limited like the other public endpoints (D20).
"""

from __future__ import annotations

import json
import mimetypes
from datetime import date, datetime, timezone
from pathlib import Path

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import FileResponse
from sqlalchemy import select

from app import models, strands
from app.api import _today, _validate_date, enforce_public_rate_limit
from app.trails import daily


def puzzle_payload(row: models.TrailsPuzzle) -> dict[str, object]:
    return {"date": row.puzzle_date, "number": row.number, **json.loads(row.board_json)}


def hint_payload(row: models.TrailsPuzzle) -> dict[str, object]:
    """Hint rows + artwork URL (S2 review N2): ``image_url`` is set only
    when the row stores an artwork file that actually exists on disk —
    exactly the Wordle rule (``app.api._wordle_hint_payload``)."""
    image_url = (
        f"/api/trails/{row.puzzle_date}/image"
        if row.artwork_path and Path(row.artwork_path).is_file()
        else None
    )
    return {"date": row.puzzle_date, "hints": json.loads(row.hints_json), "image_url": image_url}


async def _scrape_settled(session, day: date) -> bool:
    """True once the daily trails scrape for *day* has finished.

    ``jobs._scrape_game_with_retry`` writes ONE ``ScrapeRun`` row per game
    per date AFTER the retry loop ends, with a terminal status — so a row
    with ``status`` success or failed means the scrape's outcome is known.

    Review finding 2 (the day-roll race): the retry loop runs for a while
    after the 3 AM roll, and ``strands.scrape_strands_date`` only replaces
    UNSERVED rows. A board generated on demand inside that window must not
    be frozen, or the generated board would win the day for everyone and
    the scraped NYT board would be discarded.
    """
    return (await session.execute(
        select(models.ScrapeRun).where(
            models.ScrapeRun.puzzle_date == day.isoformat(),
            models.ScrapeRun.game == "trails",
            models.ScrapeRun.status.in_(("success", "failed")),
        )
    )).first() is not None


async def _serve(state, day: date, today: date) -> models.TrailsPuzzle:
    if day > today:
        raise HTTPException(status_code=404, detail="that puzzle is not out yet")
    async with state.session_factory() as session:
        row = await _load(session, day)
        if row is None and day == today:
            await daily.import_seed_themes(session)
            # S2 review N1 (consistency): on-demand generation keeps the
            # COMPUTED NYT-style number — exactly like the daily-job fallback
            # (``jobs._trails_fallback``) — so a generated day never shows
            # "#1" while every fallback day shows the NYT-style number.
            await daily.ensure_day(session, day, number=strands.puzzle_number(day))
            row = await _load(session, day)
        if row is None:
            raise HTTPException(status_code=404, detail="no puzzle for that date")
        if row.served_at is None and (
            row.source == "nyt" or await _scrape_settled(session, day)
        ):
            # Review finding 2: a GENERATED row is frozen only once the day's
            # scrape has settled — until then the scrape can still replace it
            # with the NYT board. NYT rows freeze on serving, as before.
            row.served_at = datetime.now(timezone.utc)
            await session.commit()
        return row


async def _load(session, day: date) -> models.TrailsPuzzle | None:
    return (
        await session.execute(
            select(models.TrailsPuzzle).where(models.TrailsPuzzle.puzzle_date == day.isoformat())
        )
    ).scalar_one_or_none()


def create_trails_router() -> APIRouter:
    router = APIRouter(dependencies=[Depends(enforce_public_rate_limit)])

    @router.get("/api/trails/today")
    async def trails_today(request: Request) -> dict[str, object]:
        state = request.app.state
        today = _today(state)
        return puzzle_payload(await _serve(state, today, today))

    @router.get("/api/trails/{date}")
    async def trails_by_date(date: str, request: Request) -> dict[str, object]:
        day = _validate_date(date)
        state = request.app.state
        return puzzle_payload(await _serve(state, day, _today(state)))

    @router.get("/api/trails/{date}/hint")
    async def trails_hint(date: str, request: Request) -> dict[str, object]:
        day = _validate_date(date)
        state = request.app.state
        return hint_payload(await _serve(state, day, _today(state)))

    @router.get("/api/trails/{date}/image")
    async def trails_image(date: str, request: Request) -> FileResponse:
        """The day's Sidekick artwork (S2 review N2), same rule as the
        Wordle image route: 404 when there is no row, no stored path or
        the file is gone."""
        day = _validate_date(date)
        state = request.app.state
        async with state.session_factory() as session:
            row = await _load(session, day)
        if row is None or not row.artwork_path:
            raise HTTPException(status_code=404, detail="no artwork for that date")
        path = Path(row.artwork_path)
        if not path.is_file():
            raise HTTPException(status_code=404, detail="artwork file missing")
        media_type = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
        return FileResponse(path, media_type=media_type)

    return router
