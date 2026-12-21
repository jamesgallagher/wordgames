"""Public, open API (decision D20: the app API needs no login).

Stage A4 card scope:

- ``GET /api/games`` — game registry (D13): Connections first, shaped so
  future games (Wordle/Strands/Spelling Bee) are **additive** without app
  updates — the app renders whatever list the server returns.
- ``GET /api/puzzle/today`` — the puzzle-day puzzle via the app's
  injectable clock + ``scraper.puzzle_day`` (D35: rolls at the scrape hour);
  404 if not yet scraped.
- ``GET /api/puzzle/{date}`` — same for an explicit ``YYYY-MM-DD``;
  malformed dates → 422, valid-but-missing → 404.
- ``GET /api/hint/{date}`` — the 4 reveal words mapped to their colour
  indices (0=Yellow … 3=Purple, D5) + the artwork URL; the artwork itself
  is served from ``IMAGES_DIR`` by ``GET /api/hint/{date}/image``.
- ``GET /api/leaderboard/today`` and ``POST /api/leaderboard/{date}`` — the
  Family Leaderboard (D35, ``app/leaderboard.py``); only the current puzzle
  day accepts results. W1b: both are **per-game** — an optional ``game``
  (body field on POST, query param on GET) defaults to ``"connections"``,
  so the deployed 0.2.0 app (which sends no ``game``) keeps working.
  S2 (card S2): the Sudoku board holds **one entry per completed
  difficulty** — a Sudoku result must carry ``difficulty``
  (easy/medium/hard, else 422); at equal stars the harder difficulty ranks
  above the easier regardless of time. Other games must not send a
  difficulty; their entries keep ``difficulty`` null.
- Wordle (W1b): ``GET /api/wordle/today`` and ``GET /api/wordle/{date}`` —
  the day's Wordle puzzle (``date, puzzle_number, editor, solution,
  source_id``; the solution is exposed for client-side guess validation, same
  trust model as Connections categories); ``GET /api/wordle/{date}/hint`` —
  the review clues + spoiler + ``image_url``; ``GET /api/wordle/{date}/image``
  — the artwork file. Malformed dates → 422, missing → 404.
- Sudoku (card S1): ``GET /api/sudoku/today`` and ``GET /api/sudoku/{date}``
  — the day's easy/medium/hard puzzles (givens + solution + the source's
  hints order per difficulty, served for offline play; the spoiler gate is
  UI-level per D47), ``GET /api/sudoku/{date}/hint`` — the hint screen's
  reveal order + solutions. Malformed dates → 422, missing → 404.
  ``available`` is True in the registry now that the app screens ship
  (cards A1–A4; Strands pattern).
- ``GET /api/app/version`` — the published release from
  ``RELEASES_DIR/wordgames.json`` (``app/releases.py``, D32); 404 if none.
- ``GET /download`` — HTML page for the single published APK (or a
  "no release yet" message); its button is ``GET /download/apk``, the APK
  saved as ``WordGames-<versionName>.apk``. ``GET /releases/{file}`` serves
  the same APK under its manifest name (the in-app updater's URL).

Light per-IP rate limiting (in-memory, single container — ``app/ratelimit.py``).
"""

from __future__ import annotations

import html
import json
import mimetypes
import re
from datetime import date
from pathlib import Path

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import FileResponse, HTMLResponse
from pydantic import BaseModel, StrictBool, StrictInt, StrictStr
from sqlalchemy import select
from sqlalchemy.orm import selectinload

from app import leaderboard, models, releases, scraper, sudoku
from app.client_ip import rate_limit_key

# Light public limit, per visitor address. Phones on one Wi-Fi share an address
# and one app launch makes about 8 requests, so this allows a household roughly
# 75 launches an hour while still stopping a runaway client.
PUBLIC_REQUESTS_PER_HOUR = 600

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
    {
        "key": "wordle",
        "name": "Wordle",
        "description": "Guess the word in six tries",
        "available": True,
        "endpoints": {
            "puzzle": "/api/wordle/{date}",
            "hint": "/api/wordle/{date}/hint",
        },
    },
    {
        # D43: the daily Strands board (app/strands/scraper.py); the generator
        # (app/strands/daily.py) is kept only as a fallback on final scrape
        # failure. Available now that the app screens ship.
        "key": "strands",
        "name": "Strands",
        "description": "Find the hidden theme words",
        "available": True,
        "endpoints": {
            "puzzle": "/api/strands/{date}",
            "hint": "/api/strands/{date}/hint",
        },
    },
    {
        # Sudoku (card S1): the source's daily Sudoku puzzles (app/sudoku.py) —
        # easy/medium/hard ship together on one page. Available now that the
        # app screens ship (cards A1–A4; the Strands S3 pattern).
        "key": "sudoku",
        "name": "Sudoku",
        "description": "Classic 9×9 number puzzle",
        "available": True,
        "endpoints": {
            "puzzle": "/api/sudoku/{date}",
            "hint": "/api/sudoku/{date}/hint",
        },
    },
]
# Bumped 1 → 2 with W1b (Wordle appended), 2 → 3 with Strands (D42), 3 → 4
# with S3 (Strands available; app screens shipped), 4 → 5 with Sudoku S1
# (key appended), 5 → 6 with the Strands rename (key + routes renamed;
# the app gates on each entry's ``available`` flag and never acts on the
# version, so the bump is a safe human signal). The app is registry-driven and
# renders whatever list is returned, and it never acts on ``registry_version``
# — it parses the field and leaves it — because each game is gated on that
# entry's own ``available`` flag. The bump is therefore informational (a
# client can diff it against its cached registry).
REGISTRY_VERSION = 6

# Known game keys (W1b): the leaderboard ``game`` field is validated
# against this set. Derived from the registry so the two stay in sync.
KNOWN_GAMES = frozenset(entry["key"] for entry in GAMES_REGISTRY)
DEFAULT_GAME = "connections"


class LeaderboardResult(BaseModel):
    """A finished game the app reports (D35). Strict types: no coercion.

    ``game`` (W1b) is OPTIONAL and defaults to ``"connections"`` — the
    deployed 0.2.0 app does not send it yet and must keep working. When
    present it must be a known game key (else 422).

    ``difficulty`` (S2, card S2) is OPTIONAL and Sudoku-only: a Sudoku
    result MUST carry it (``easy``/``medium``/``hard`` — each completed
    difficulty is its own leaderboard entry, else 422); any other game
    must NOT send it (else 422).
    """

    player_id: StrictStr
    name: StrictStr
    stars: StrictInt
    solved: StrictBool
    seconds: StrictInt
    game: StrictStr | None = None
    difficulty: StrictStr | None = None


def _resolve_game(game: str | None) -> str:
    """The leaderboard's game key: absent → connections; unknown → 422."""
    if game is None:
        return DEFAULT_GAME
    if game not in KNOWN_GAMES:
        raise HTTPException(status_code=422, detail="unknown game")
    return game


def _today(state) -> date:
    """The current puzzle day: it rolls at the scrape hour (D35)."""
    return scraper.puzzle_day(
        state.clock, state.settings.puzzle_timezone, state.settings.scrape_hour
    )


def _player_or_none(player: str | None) -> str | None:
    return player if player and leaderboard.PLAYER_ID_RE.match(player) else None


async def enforce_public_rate_limit(request: Request) -> None:
    """Dependency: light per-IP rate limit on every public endpoint."""
    if not request.app.state.public_limiter.hit(rate_limit_key(request)):
        raise HTTPException(status_code=429, detail="too many requests")


def _validate_date(value: str) -> date:
    """``YYYY-MM-DD`` → date; any other value is a malformed-date 422."""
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
        "source_id": puzzle.source_id,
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


async def _wordle_payload(session, print_date: str) -> dict[str, object] | None:
    """One Wordle puzzle by print date (W1b). The solution IS exposed for
    client-side guess validation — same trust model as Connections
    categories (the app holds the puzzle either way)."""
    puzzle = (
        await session.execute(
            select(models.WordlePuzzle).where(
                models.WordlePuzzle.print_date == print_date
            )
        )
    ).scalar_one_or_none()
    if puzzle is None:
        return None
    return {
        "date": puzzle.print_date,
        "puzzle_number": puzzle.puzzle_number,
        "editor": puzzle.editor,
        "solution": puzzle.solution,
        "source_id": puzzle.source_id,
    }


async def _wordle_hint_payload(session, print_date: str) -> dict[str, object] | None:
    """Wordle hints + spoiler (W1b). ``image_url`` is set only when the
    artwork file actually exists on disk."""
    puzzle = (
        await session.execute(
            select(models.WordlePuzzle).where(
                models.WordlePuzzle.print_date == print_date
            )
        )
    ).scalar_one_or_none()
    if puzzle is None:
        return None
    hints_data = json.loads(puzzle.hints_json)
    image_url = (
        f"/api/wordle/{print_date}/image"
        if puzzle.artwork_path and Path(puzzle.artwork_path).is_file()
        else None
    )
    return {
        "date": print_date,
        "hints": hints_data["hints"],
        "spoiler": hints_data["spoiler"],
        "image_url": image_url,
    }


async def _sudoku_rows(session, puzzle_date: str) -> dict[str, models.SudokuPuzzle] | None:
    """The day's three Sudoku puzzles by difficulty, or None when the day
    is not stored (404) — or only partially stored (corruption; the scraper
    commits all three in one transaction, so this never happens in practice
    and a partial day is never served)."""
    rows = (
        await session.execute(
            select(models.SudokuPuzzle).where(
                models.SudokuPuzzle.puzzle_date == puzzle_date
            )
        )
    ).scalars().all()
    by_difficulty = {row.difficulty: row for row in rows}
    if any(difficulty not in by_difficulty for difficulty in sudoku.DIFFICULTIES):
        return None
    return by_difficulty


def _sudoku_difficulty_payload(row: models.SudokuPuzzle) -> dict[str, object]:
    """One difficulty's client payload.

    The solution and the hints reveal order ARE served to the client so the
    game runs OFFLINE (D7) and powers check/reveal/hint locally — this
    mirrors the source, whose own ``gameData`` ships the solution to the
    browser. The spoiler GATE is UI-level (D47): the app must not reveal the
    solution/hints until the player confirms give-up or the game ends.
    """
    return {
        "givens": json.loads(row.givens_json),
        "solution": json.loads(row.solution_json),
        "hints": json.loads(row.hints_json),
        "source_id": row.source_id,
        "version": row.version,
    }


async def _sudoku_payload(
    session, puzzle_date: str, day_roll_hour: int
) -> dict[str, object] | None:
    by_difficulty = await _sudoku_rows(session, puzzle_date)
    if by_difficulty is None:
        return None
    return {
        "date": puzzle_date,
        "difficulty_options": list(sudoku.DIFFICULTIES),
        "puzzles": {
            difficulty: _sudoku_difficulty_payload(by_difficulty[difficulty])
            for difficulty in sudoku.DIFFICULTIES
        },
        "day_roll_hour": day_roll_hour,
    }


async def _sudoku_hint_payload(session, puzzle_date: str) -> dict[str, object] | None:
    """The hint screen's data: the source's reveal order + the per-cell
    solutions per difficulty. Gated client-side (D47) — the puzzle payload
    already carries everything for offline play (D7); this is the
    hint-focused view."""
    by_difficulty = await _sudoku_rows(session, puzzle_date)
    if by_difficulty is None:
        return None
    return {
        "date": puzzle_date,
        "difficulty_options": list(sudoku.DIFFICULTIES),
        "hints": {
            difficulty: {
                "reveal_order": json.loads(by_difficulty[difficulty].hints_json),
                "solution": json.loads(by_difficulty[difficulty].solution_json),
            }
            for difficulty in sudoku.DIFFICULTIES
        },
    }


def _download_page(release: releases.Release | None) -> str:
    head = (
        "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
        '<meta name="viewport" content="width=device-width, initial-scale=1">'
        "<title>Word Games download</title>"
        "<style>body{font-family:system-ui,sans-serif;max-width:32rem;margin:2rem auto;"
        "padding:0 1rem;color:#1e2a4a}a.button{display:inline-block;padding:.8rem 1.4rem;"
        "background:#1e2a4a;color:#f4e4c1;border-radius:.5rem;text-decoration:none;"
        "font-weight:600}code{word-break:break-all;font-size:.8rem}"
        ".muted{color:#666;font-size:.9rem}</style></head><body>"
    )
    if release is None:
        return head + "<h1>Word Games</h1><p>No release yet.</p></body></html>"
    size_mb = release.size_bytes / (1024 * 1024)
    return (
        head
        + "<h1>Word Games</h1>"
        + f"<p>Version <strong>{html.escape(release.version_name)}</strong> "
        + f"(build {release.version_code}) &middot; {size_mb:.1f} MB</p>"
        + '<p><a class="button" href="/download/apk">Download the APK</a></p>'
        + '<p class="muted">Open the downloaded file on your Android phone to install it. '
        + "Allow installs from your browser if Android asks. Once installed, the app "
        + "offers each new version itself when you open it.</p>"
        + f'<p class="muted">sha256: <code>{html.escape(release.sha256)}</code></p>'
        + "</body></html>"
    )


def create_api_router() -> APIRouter:
    """Public router; everything reads ``request.app.state``."""
    router = APIRouter(dependencies=[Depends(enforce_public_rate_limit)])

    @router.get("/api/games")
    async def games(request: Request) -> dict[str, object]:
        return {
            "registry_version": REGISTRY_VERSION,
            "games": GAMES_REGISTRY,
            # D35: the hour the puzzle day starts, so the app's "today" matches.
            "day_roll_hour": request.app.state.settings.scrape_hour,
        }

    @router.get("/api/puzzle/today")
    async def puzzle_today(request: Request) -> dict[str, object]:
        state = request.app.state
        today = _today(state)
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

    # -- Wordle (W1b) ----------------------------------------------------------
    # ``/today`` must be registered before ``/{date}`` so the literal path wins.

    @router.get("/api/wordle/today")
    async def wordle_today(request: Request) -> dict[str, object]:
        state = request.app.state
        today = _today(state)
        async with state.session_factory() as session:
            payload = await _wordle_payload(session, today.isoformat())
        if payload is None:
            raise HTTPException(status_code=404, detail="no puzzle for today yet")
        return payload

    @router.get("/api/wordle/{date}")
    async def wordle_by_date(date: str, request: Request) -> dict[str, object]:
        _validate_date(date)
        state = request.app.state
        async with state.session_factory() as session:
            payload = await _wordle_payload(session, date)
        if payload is None:
            raise HTTPException(status_code=404, detail="no puzzle for that date")
        return payload

    @router.get("/api/wordle/{date}/hint")
    async def wordle_hint(date: str, request: Request) -> dict[str, object]:
        _validate_date(date)
        state = request.app.state
        async with state.session_factory() as session:
            payload = await _wordle_hint_payload(session, date)
        if payload is None:
            raise HTTPException(status_code=404, detail="no puzzle for that date")
        return payload

    @router.get("/api/wordle/{date}/image")
    async def wordle_image(date: str, request: Request) -> FileResponse:
        _validate_date(date)
        state = request.app.state
        async with state.session_factory() as session:
            puzzle = (
                await session.execute(
                    select(models.WordlePuzzle).where(
                        models.WordlePuzzle.print_date == date
                    )
                )
            ).scalar_one_or_none()
        if puzzle is None:
            raise HTTPException(status_code=404, detail="no artwork for that date")
        path = Path(puzzle.artwork_path)
        if not path.is_file():
            raise HTTPException(status_code=404, detail="artwork file missing")
        media_type = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
        return FileResponse(path, media_type=media_type)

    # -- Sudoku (card S1) -------------------------------------------------------
    # The payload serves givens + solution + hints order per difficulty so
    # the game can run offline and power check/reveal/hint locally; the
    # spoiler gate is UI-level (D47) — see _sudoku_difficulty_payload.
    # ``/today`` must be registered before ``/{date}`` so the literal path
    # wins (Wordle pattern) — the deploy pipeline's post-verify check hits
    # every registry game's today route (remote-deploy.sh REGISTRY_FILTER).

    @router.get("/api/sudoku/today")
    async def sudoku_today(request: Request) -> dict[str, object]:
        state = request.app.state
        today = _today(state)
        async with state.session_factory() as session:
            payload = await _sudoku_payload(
                session, today.isoformat(), state.settings.scrape_hour
            )
        if payload is None:
            raise HTTPException(status_code=404, detail="no puzzle for today yet")
        return payload

    @router.get("/api/sudoku/{date}")
    async def sudoku_by_date(date: str, request: Request) -> dict[str, object]:
        _validate_date(date)
        state = request.app.state
        async with state.session_factory() as session:
            payload = await _sudoku_payload(
                session, date, state.settings.scrape_hour
            )
        if payload is None:
            raise HTTPException(status_code=404, detail="no puzzle for that date")
        return payload

    @router.get("/api/sudoku/{date}/hint")
    async def sudoku_hint(date: str, request: Request) -> dict[str, object]:
        _validate_date(date)
        state = request.app.state
        async with state.session_factory() as session:
            payload = await _sudoku_hint_payload(session, date)
        if payload is None:
            raise HTTPException(status_code=404, detail="no puzzle for that date")
        return payload

    @router.get("/api/leaderboard/today")
    async def leaderboard_today(
        request: Request, player: str | None = None, game: str | None = None
    ) -> dict[str, object]:
        # W1b: optional ``game`` query param (default connections); unknown → 422.
        resolved = _resolve_game(game)
        state = request.app.state
        async with state.session_factory() as session:
            return await leaderboard.board(
                session, _today(state).isoformat(), resolved, _player_or_none(player)
            )

    @router.post("/api/leaderboard/{date}")
    async def leaderboard_submit(
        date: str, result: LeaderboardResult, request: Request
    ) -> dict[str, object]:
        day = _validate_date(date)
        # W1b: optional ``game`` in the body (default connections — the
        # deployed 0.2.0 app does not send it); unknown → 422. Game
        # validation runs BEFORE the closed-day check so an unknown game is
        # ALWAYS a 422, never a 409 (validation precedes state checks).
        game = _resolve_game(result.game)
        # S2 (card S2): ``difficulty`` is Sudoku-only. Validation runs
        # BEFORE the closed-day check — same class as the game check above
        # (W1b review cycle 2, finding 1): a stale day may never mask a
        # bad difficulty with a 409. A Sudoku result must carry its
        # difficulty (one entry per completed difficulty); every other
        # game must NOT send one (their rows keep difficulty NULL).
        difficulty: str | None = None
        if result.difficulty is not None:
            if game != "sudoku":
                raise HTTPException(
                    status_code=422, detail="difficulty is only accepted for sudoku"
                )
            if result.difficulty not in sudoku.DIFFICULTIES:
                raise HTTPException(
                    status_code=422, detail="difficulty must be easy, medium or hard"
                )
            difficulty = result.difficulty
        elif game == "sudoku":
            raise HTTPException(
                status_code=422, detail="sudoku results must carry a difficulty"
            )
        state = request.app.state
        if day != _today(state):
            # Yesterday's board closed when the day rolled over.
            raise HTTPException(status_code=409, detail="that day's leaderboard is closed")
        if not leaderboard.PLAYER_ID_RE.match(result.player_id):
            raise HTTPException(status_code=422, detail="player_id is not valid")
        name = leaderboard.clean_name(result.name)
        if name is None:
            raise HTTPException(status_code=422, detail="name must be 1 to 20 characters")
        problem = leaderboard.result_problem(result.stars, result.solved, result.seconds)
        if problem is not None:
            raise HTTPException(status_code=422, detail=problem)
        async with state.session_factory() as session:
            await leaderboard.submit(
                session, date, game, result.player_id, name,
                result.stars, result.solved, result.seconds, difficulty,
            )
            return await leaderboard.board(session, date, game, result.player_id)

    @router.get("/api/app/version")
    async def app_version(request: Request) -> dict[str, object]:
        release = releases.read_release(request.app.state.settings.releases_dir)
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
        release = releases.read_release(request.app.state.settings.releases_dir)
        return HTMLResponse(
            _download_page(release), headers={"Cache-Control": "no-store"}
        )

    @router.get("/download/apk")
    async def download_apk(request: Request) -> FileResponse:
        # The page's link: always the current APK, saved under a versioned
        # name (``WordGames-1.2.apk``) so the phone's Downloads say which.
        release = releases.read_release(request.app.state.settings.releases_dir)
        if release is None:
            raise HTTPException(status_code=404, detail="no release yet")
        return FileResponse(
            release.path,
            media_type=releases.APK_MEDIA_TYPE,
            filename=release.download_name,
            headers={"Cache-Control": "no-store"},
        )

    @router.get("/releases/{file}")
    async def release_file(file: str, request: Request) -> FileResponse:
        # The in-app updater's download (it gets ``file`` from
        # /api/app/version). Only the published APK is served: the manifest
        # names it, and read_release already resolved it inside the releases
        # dir with symlinks followed.
        release = releases.read_release(request.app.state.settings.releases_dir)
        if release is None or file != release.file:
            raise HTTPException(status_code=404, detail="not found")
        return FileResponse(
            release.path, media_type=releases.APK_MEDIA_TYPE, filename=release.file
        )

    return router
