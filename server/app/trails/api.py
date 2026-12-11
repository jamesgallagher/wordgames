"""Trails public API (card T1d; plan §4).

- ``GET /api/trails/today`` — today's board (generated on demand if the
  queue has not made it yet, e.g. first boot or scheduler off in dev).
- ``GET /api/trails/{date}`` — a past or current day's board.
- ``GET /api/trails/{date}/hint`` — the four lightbulb rows (plan §8.3),
  shaped like the Wordle hint payload so the app's hint screen renders it.

Future days are never served (they would spoil the queue). Serving a day
sets ``served_at``, which freezes it: the admin can no longer regenerate it.
Open and rate-limited like the other public endpoints (D20).
"""

from __future__ import annotations

import json
from datetime import date, datetime, timezone

from fastapi import APIRouter, Depends, HTTPException, Request
from sqlalchemy import select

from app import models
from app.api import _today, _validate_date, enforce_public_rate_limit
from app.trails import daily


def puzzle_payload(row: models.TrailsPuzzle) -> dict[str, object]:
    return {"date": row.puzzle_date, "number": row.number, **json.loads(row.board_json)}


def hint_payload(row: models.TrailsPuzzle) -> dict[str, object]:
    return {"date": row.puzzle_date, "hints": json.loads(row.hints_json), "image_url": None}


async def _serve(state, day: date, today: date) -> models.TrailsPuzzle:
    if day > today:
        raise HTTPException(status_code=404, detail="that puzzle is not out yet")
    async with state.session_factory() as session:
        row = await _load(session, day)
        if row is None and day == today:
            await daily.import_seed_themes(session)
            await daily.ensure_day(session, day)
            row = await _load(session, day)
        if row is None:
            raise HTTPException(status_code=404, detail="no puzzle for that date")
        if row.served_at is None:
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

    return router
