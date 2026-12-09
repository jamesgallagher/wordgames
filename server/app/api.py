"""Public, open API (decision D20: the app API needs no login).

Stage A4 card scope:

- ``GET /api/games`` — game registry (D13): Connections first, shaped so
  future games (Wordle/Strands/Spelling Bee) are **additive** without app
  updates — the app renders whatever list the server returns.
- ``GET /api/puzzle/today`` — the Melbourne-date puzzle via the app's
  injectable clock + ``scraper.melbourne_today``; 404 if not yet scraped.
- ``GET /api/puzzle/{date}`` — same for an explicit ``YYYY-MM-DD``;
  malformed dates → 422, valid-but-missing → 404.
- ``GET /api/hint/{date}`` — the 4 reveal words mapped to their colour
  indices (0=Yellow … 3=Purple, D5) + the artwork URL; the artwork itself
  is served from ``IMAGES_DIR`` by ``GET /api/hint/{date}/image``.
- ``GET /api/app/version`` — latest release row; 404 if none.
- ``GET /download`` — simple HTML page linking the latest APK (or a
  "no release yet" message). ``GET /releases/{file}`` serves the APK file
  itself from ``RELEASES_DIR`` (the link target the app/updater needs).

Light per-IP rate limiting (in-memory, single container — ``app/ratelimit.py``).
"""

from __future__ import annotations

import html
import mimetypes
import os
import re
from datetime import date
from pathlib import Path

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import FileResponse, HTMLResponse
from sqlalchemy import select
from sqlalchemy.orm import selectinload

from app import models, scraper

# Light public limit: the app polls version on launch and fetches puzzle +
# hint once a day — generous headroom, still abuse-resistant.
PUBLIC_REQUESTS_PER_HOUR = 120

_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")

# Game registry (D13). Future games are appended here; the app discovers
# them from this list without an app update.
GAMES_REGISTRY: list[dict[str, object]] = [
    {
        "key": "connections",
        "name": "Connections",
        "description": "Group 16 words into four themed categories",
        "available": True,
        "endpoints": {
            "puzzle": "/api/puzzle/{date}",
            "hint": "/api/hint/{date}",
        },
    },
]
REGISTRY_VERSION = 1


async def enforce_public_rate_limit(request: Request) -> None:
    """Dependency: light per-IP rate limit on every public endpoint."""
    ip = request.client.host if request.client else "unknown"
    if not request.app.state.public_limiter.hit(ip):
        raise HTTPException(status_code=429, detail="too many requests")


def _validate_date(value: str) -> date:
    """``YYYY-MM-DD`` → date; anything else is a malformed-date 422."""
    if not _DATE_RE.match(value):
        raise HTTPException(status_code=422, detail="date must be YYYY-MM-DD")
    try:
        return date.fromisoformat(value)
    except ValueError:
        raise HTTPException(status_code=422, detail="date must be YYYY-MM-DD") from None


async def _puzzle_payload(session, print_date: str) -> dict[str, object] | None:
    puzzle = (
        await session.execute(
            select(models.Puzzle)
            .options(
                selectinload(models.Puzzle.categories).selectinload(
                    models.Category.words
                )
            )
            .where(models.Puzzle.print_date == print_date)
        )
    ).scalar_one_or_none()
    if puzzle is None:
        return None
    return {
        "date": puzzle.print_date,
        "nyt_id": puzzle.nyt_id,
        "editor": puzzle.editor,
        "categories": [
            {
                "colour_index": category.colour_index,
                "title": category.title,
                "words": [
                    {"content": word.content, "board_position": word.board_position}
                    for word in sorted(category.words, key=lambda w: w.board_position)
                ],
            }
            for category in sorted(puzzle.categories, key=lambda c: c.colour_index)
        ],
    }


async def _hint_payload(session, print_date: str) -> dict[str, object] | None:
    puzzle = (
        await session.execute(
            select(models.Puzzle)
            .options(
                selectinload(models.Puzzle.categories).selectinload(
                    models.Category.hint_word
                ),
                selectinload(models.Puzzle.images),
            )
            .where(models.Puzzle.print_date == print_date)
        )
    ).scalar_one_or_none()
    if puzzle is None:
        return None
    hints = [
        {
            "colour_index": category.colour_index,
            "word": category.hint_word.word if category.hint_word else None,
        }
        for category in sorted(puzzle.categories, key=lambda c: c.colour_index)
    ]
    image_url = f"/api/hint/{print_date}/image" if puzzle.images else None
    return {"date": print_date, "hints": hints, "image_url": image_url}


def _resolve_release_file(releases_dir: str | Path, file: str) -> Path | None:
    """Resolve *file* inside *releases_dir* to a real file path, or ``None``.

    Both the releases root and the candidate are resolved with symlinks
    followed (``os.path.realpath``) **before** the containment check, so a
    symlink planted inside the releases directory that points outside it can
    never be served. The candidate must also be a regular file, not the root.
    """
    root = Path(os.path.realpath(releases_dir))
    candidate = Path(os.path.realpath(Path(releases_dir) / file))
    if not candidate.is_relative_to(root) or candidate == root:
        return None
    if not candidate.is_file():
        return None
    return candidate


async def _latest_release(session) -> models.Release | None:
    return (
        await session.execute(
            select(models.Release)
            .order_by(models.Release.published_at.desc(), models.Release.version_code.desc())
            .limit(1)
        )
    ).scalar_one_or_none()


def create_api_router() -> APIRouter:
    """Public router; everything reads ``request.app.state``."""
    router = APIRouter(dependencies=[Depends(enforce_public_rate_limit)])

    @router.get("/api/games")
    async def games() -> dict[str, object]:
        return {"registry_version": REGISTRY_VERSION, "games": GAMES_REGISTRY}

    @router.get("/api/puzzle/today")
    async def puzzle_today(request: Request) -> dict[str, object]:
        state = request.app.state
        today = scraper.melbourne_today(state.clock, state.settings.puzzle_timezone)
        async with state.session_factory() as session:
            payload = await _puzzle_payload(session, today.isoformat())
        if payload is None:
            raise HTTPException(status_code=404, detail="no puzzle for today yet")
        return payload

    @router.get("/api/puzzle/{date}")
    async def puzzle_by_date(date: str, request: Request) -> dict[str, object]:
        _validate_date(date)
        state = request.app.state
        async with state.session_factory() as session:
            payload = await _puzzle_payload(session, date)
        if payload is None:
            raise HTTPException(status_code=404, detail="no puzzle for that date")
        return payload

    @router.get("/api/hint/{date}")
    async def hint(date: str, request: Request) -> dict[str, object]:
        _validate_date(date)
        state = request.app.state
        async with state.session_factory() as session:
            payload = await _hint_payload(session, date)
        if payload is None:
            raise HTTPException(status_code=404, detail="no puzzle for that date")
        return payload

    @router.get("/api/hint/{date}/image")
    async def hint_image(date: str, request: Request) -> FileResponse:
        _validate_date(date)
        state = request.app.state
        async with state.session_factory() as session:
            image = (
                await session.execute(
                    select(models.Image)
                    .join(models.Puzzle, models.Image.puzzle_id == models.Puzzle.id)
                    .where(models.Puzzle.print_date == date)
                )
            ).scalar_one_or_none()
        if image is None:
            raise HTTPException(status_code=404, detail="no artwork for that date")
        path = Path(image.path)
        if not path.is_file():
            raise HTTPException(status_code=404, detail="artwork file missing")
        media_type = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
        return FileResponse(path, media_type=media_type)

    @router.get("/api/app/version")
    async def app_version(request: Request) -> dict[str, object]:
        state = request.app.state
        async with state.session_factory() as session:
            release = await _latest_release(session)
        if release is None:
            raise HTTPException(status_code=404, detail="no release yet")
        return {
            "version_code": release.version_code,
            "version_name": release.version_name,
            "file": release.file,
            "sha256": release.sha256,
            "size_bytes": release.size_bytes,
        }

    @router.get("/download")
    async def download(request: Request) -> HTMLResponse:
        state = request.app.state
        async with state.session_factory() as session:
            release = await _latest_release(session)
        if release is None:
            body = (
                "<!doctype html><html><head><title>Word Games download</title></head>"
                "<body><h1>Word Games</h1><p>No release yet.</p></body></html>"
            )
        else:
            file_name = html.escape(release.file)
            body = (
                "<!doctype html><html><head><title>Word Games download</title></head>"
                f"<body><h1>Word Games {html.escape(release.version_name)}</h1>"
                f'<p><a href="/releases/{file_name}">Download the APK</a></p>'
                f"<p>sha256: <code>{html.escape(release.sha256)}</code> "
                f"({release.size_bytes} bytes)</p></body></html>"
            )
        return HTMLResponse(body)

    @router.get("/releases/{file}")
    async def release_file(file: str, request: Request) -> FileResponse:
        # Serve only a bare filename out of the releases dir (no traversal)…
        if not file or file != Path(file).name:
            raise HTTPException(status_code=404, detail="not found")
        state = request.app.state
        # …and only when its *real* path (symlinks followed) stays inside the
        # real releases dir — a link to an outside file must not be served.
        path = _resolve_release_file(state.settings.releases_dir, file)
        if path is None:
            raise HTTPException(status_code=404, detail="not found")
        return FileResponse(
            path,
            media_type="application/vnd.android.package-archive",
            filename=file,
        )

    return router
