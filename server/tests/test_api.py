"""Public API tests (Stage A4, D20: open, no auth).

The puzzle/hint data comes from the **recorded fixture** scraped into the
app's real temp SQLite via ``httpx.MockTransport`` (the same pattern as
``test_scrape_store.py``) — real parsers, real database, no live network,
no mocks of our own logic. Only the clock is injected (Melbourne date).
"""

import hashlib
import json
import os
import re
from datetime import date, datetime, timezone
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest

from app import api, http as http_module, models, releases, scraper
from app.main import create_app

FIXTURES = Path(__file__).parent / "fixtures"
PUZZLE_DATE = date(2026, 12, 9)
# Melbourne 2026-12-09 10:30 AEDT == 2026-12-08 23:30 UTC.
CLOCK_INSTANT = datetime(2026, 12, 8, 23, 30, tzinfo=timezone.utc)
JPEG_BYTES = b"\xff\xd8\xff\xe0\x00\x10JFIF\xff\xd9"


def _mock_client() -> httpx.AsyncClient:
    """MockTransport client serving the recorded fixtures (test_scrape_store pattern)."""
    puzzle_bytes = (FIXTURES / "connections-2026-12-09.json").read_bytes()
    companion_bytes = (FIXTURES / "companion-2026-12-09.html").read_bytes()
    artwork_url = scraper.parse_companion(companion_bytes.decode("utf-8")).artwork_url
    routes = {
        scraper.puzzle_url(PUZZLE_DATE): (200, puzzle_bytes),
        scraper.companion_url(PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE)): (
            200,
            companion_bytes,
        ),
        artwork_url: (200, JPEG_BYTES),
    }

    def handler(request: httpx.Request) -> httpx.Response:
        status, body = routes.get(str(request.url), (404, b"not found"))
        return httpx.Response(status, content=body)

    return http_module.make_client(transport=httpx.MockTransport(handler))


@pytest.fixture
async def api_env(tmp_path, monkeypatch, make_settings):
    """App over a temp SQLite DB, clock pinned to Melbourne 2026-12-09,
    with the recorded fixture scraped into that DB first."""
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'api-test.db'}"
    monkeypatch.setenv("DATABASE_URL", db_url)
    images_dir = tmp_path / "images"
    releases_dir = tmp_path / "releases"
    settings = make_settings(
        database_url=db_url,
        images_dir=str(images_dir),
        releases_dir=str(releases_dir),
    )
    app = create_app(
        settings_factory=lambda: settings,
        clock_factory=lambda: CLOCK_INSTANT,
    )
    async with app.router.lifespan_context(app):
        # Scrape the fixture into the app's real database (MockTransport only).
        async with app.state.session_factory() as session:
            await scraper.scrape_date(session, _mock_client(), PUZZLE_DATE, images_dir)
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://testserver"
        ) as client:
            yield SimpleNamespace(
                client=client,
                state=app.state,
                images_dir=images_dir,
                releases_dir=releases_dir,
            )


# --- games registry (D13) --------------------------------------------------------


async def test_games_registry_shape(api_env):
    response = await api_env.client.get("/api/games")  # no auth needed (D20)
    assert response.status_code == 200
    data = response.json()
    assert data["registry_version"] == api.REGISTRY_VERSION
    games = data["games"]
    assert isinstance(games, list)
    assert [g["key"] for g in games] == ["connections", "wordle", "strands", "sudoku"]
    connections = games[0]
    assert connections["key"] == "connections"
    assert connections["name"] == "Connections"
    assert connections["available"] is True
    # Future games are additive: each entry carries its own endpoints.
    assert connections["endpoints"]["puzzle"] == "/api/puzzle/{date}"
    assert connections["endpoints"]["hint"] == "/api/hint/{date}"
    # W1b: Wordle is appended (Connections stays first).
    wordle = games[1]
    assert wordle == {
        "key": "wordle",
        "name": "Wordle",
        "description": "Guess the word in six tries",
        "available": True,
        "endpoints": {
            "puzzle": "/api/wordle/{date}",
            "hint": "/api/wordle/{date}/hint",
        },
    }
    assert "day_roll_hour" in data
    # D43: the daily Strands board (app/strands/scraper.py) is appended after
    # Wordle and available now that the app screens ship.
    strands = games[2]
    assert strands["available"] is True
    assert strands["name"] == "Strands"
    assert data["registry_version"] == 6
    assert strands["endpoints"] == {
        "puzzle": "/api/strands/{date}",
        "hint": "/api/strands/{date}/hint",
    }
    # Sudoku is appended and available now that the app screens ship
    # (cards A1–A4; the Strands pattern).
    sudoku = games[3]
    assert sudoku == {
        "key": "sudoku",
        "name": "Sudoku",
        "description": "Classic 9×9 number puzzle",
        "available": True,
        "endpoints": {
            "puzzle": "/api/sudoku/{date}",
            "hint": "/api/sudoku/{date}/hint",
        },
    }


# --- puzzle endpoints ---------------------------------------------------------------


async def test_puzzle_today_returns_fixture_puzzle(api_env):
    response = await api_env.client.get("/api/puzzle/today")
    assert response.status_code == 200
    data = response.json()
    assert data["date"] == "2026-12-09"
    assert data["source_id"] == 1399
    assert data["editor"] == "Sam"
    categories = data["categories"]
    assert [c["colour_index"] for c in categories] == [0, 1, 2, 3]
    assert [c["title"] for c in categories] == [
        "GLIMPSE",
        "SCUBA GEAR",
        "ZODIAC SYMBOLS",
        "SILLY ___",
    ]
    words = [w for c in categories for w in c["words"]]
    assert len(words) == 16
    positions = {w["content"]: w["board_position"] for w in words}
    assert positions["GLANCE"] == 15
    assert sorted(positions.values()) == list(range(16))


async def test_puzzle_by_date_matches_today(api_env):
    today = await api_env.client.get("/api/puzzle/today")
    explicit = await api_env.client.get("/api/puzzle/2026-12-09")
    assert explicit.status_code == 200
    assert explicit.json() == today.json()


async def test_puzzle_missing_date_is_404(api_env):
    response = await api_env.client.get("/api/puzzle/2026-12-10")
    assert response.status_code == 404


async def test_malformed_dates_are_422(api_env):
    for bad in ("not-a-date", "2026-12-9", "2026-13-40", "20261209"):
        response = await api_env.client.get(f"/api/puzzle/{bad}")
        assert response.status_code == 422, bad


# --- hint endpoint --------------------------------------------------------------------


async def test_hint_returns_four_words_at_colour_indices(api_env):
    response = await api_env.client.get("/api/hint/2026-12-09")
    assert response.status_code == 200
    data = response.json()
    assert data["date"] == "2026-12-09"
    # The source's exact words (D11) mapped to colour indices 0=Yellow…3=Purple (D5).
    assert data["hints"] == [
        {"colour_index": 0, "word": "GLANCE"},
        {"colour_index": 1, "word": "REGULATOR"},
        {"colour_index": 2, "word": "SCALES"},
        {"colour_index": 3, "word": "STRING"},
    ]
    assert data["image_url"] == "/api/hint/2026-12-09/image"


async def test_hint_artwork_served_from_images_dir(api_env):
    response = await api_env.client.get("/api/hint/2026-12-09/image")
    assert response.status_code == 200
    assert response.headers["content-type"].startswith("image/")
    assert response.content == JPEG_BYTES


async def test_hint_missing_date_404(api_env):
    response = await api_env.client.get("/api/hint/2026-12-10")
    assert response.status_code == 404


# --- Wordle endpoints (W1b) ------------------------------------------------------
# WordlePuzzle rows are seeded DIRECTLY into the app's real temp SQLite (no
# scrape needed — the endpoints only read); the artwork file is written to the
# images dir so the image route serves a real file.

WORDLE_HINTS = {
    "hints": [
        {"clue": "Give me a consonant", "answer": "C"},
        {"clue": "Give me a vowel", "answer": "I"},
    ],
    "spoiler": {"word": "ZILCH", "text": "Today's word is ZILCH, nothing or zero."},
}


async def _seed_wordle(
    env,
    print_date: str = "2026-12-09",
    solution: str = "ZILCH",
    puzzle_number: int = 2001,
    source_id: int = 2383,
    editor: str = "Sam",
    hints: dict | None = None,
    artwork: bytes | None = JPEG_BYTES,
    artwork_name: str = "11wordle-review-art-2001-mediumSquareAt3X.jpg",
) -> str:
    """Seed one WordlePuzzle row (real SQLite) + optional artwork file;
    returns the stored ``artwork_path``."""
    artwork_path = None
    if artwork is not None:
        env.images_dir.mkdir(parents=True, exist_ok=True)
        path = env.images_dir / artwork_name
        path.write_bytes(artwork)
        artwork_path = str(path)
    async with env.state.session_factory() as session:
        session.add(
            models.WordlePuzzle(
                print_date=print_date,
                solution=solution,
                puzzle_number=puzzle_number,
                source_id=source_id,
                editor=editor,
                hints_json=json.dumps(hints if hints is not None else WORDLE_HINTS),
                artwork_path=artwork_path or "",
                artwork_rendition="mediumSquareAt3X",
                artwork_credit="Jordan",
            )
        )
        await session.commit()
    return artwork_path or ""


async def test_wordle_today_returns_seeded_puzzle(api_env):
    await _seed_wordle(api_env)
    response = await api_env.client.get("/api/wordle/today")
    assert response.status_code == 200
    assert response.json() == {
        "date": "2026-12-09",
        "puzzle_number": 2001,
        "editor": "Sam",
        "solution": "ZILCH",
        "source_id": 2383,
    }


async def test_wordle_by_date_matches_today(api_env):
    await _seed_wordle(api_env)
    today = await api_env.client.get("/api/wordle/today")
    explicit = await api_env.client.get("/api/wordle/2026-12-09")
    assert explicit.status_code == 200
    assert explicit.json() == today.json()


async def test_wordle_missing_date_is_404(api_env):
    response = await api_env.client.get("/api/wordle/2026-12-10")
    assert response.status_code == 404
    response = await api_env.client.get("/api/wordle/today")
    assert response.status_code == 404


@pytest.mark.parametrize("bad", ["not-a-date", "2026-12-9", "2026-13-40", "20261209"])
async def test_wordle_malformed_dates_are_422(api_env, bad):
    for path in (f"/api/wordle/{bad}", f"/api/wordle/{bad}/hint", f"/api/wordle/{bad}/image"):
        response = await api_env.client.get(path)
        assert response.status_code == 422, path


async def test_wordle_hint_returns_clues_spoiler_and_image_url(api_env):
    await _seed_wordle(api_env)
    response = await api_env.client.get("/api/wordle/2026-12-09/hint")
    assert response.status_code == 200
    assert response.json() == {
        "date": "2026-12-09",
        "hints": WORDLE_HINTS["hints"],
        "spoiler": WORDLE_HINTS["spoiler"],
        "image_url": "/api/wordle/2026-12-09/image",
    }


async def test_wordle_hint_image_url_none_when_artwork_file_missing(api_env):
    # Row present but the artwork file was never downloaded (or is gone).
    await _seed_wordle(api_env, artwork=None)
    response = await api_env.client.get("/api/wordle/2026-12-09/hint")
    assert response.status_code == 200
    data = response.json()
    assert data["image_url"] is None
    assert data["hints"] == WORDLE_HINTS["hints"]


async def test_wordle_hint_missing_date_404(api_env):
    response = await api_env.client.get("/api/wordle/2026-12-10/hint")
    assert response.status_code == 404


async def test_wordle_image_served_from_images_dir(api_env):
    await _seed_wordle(api_env)
    response = await api_env.client.get("/api/wordle/2026-12-09/image")
    assert response.status_code == 200
    assert response.headers["content-type"].startswith("image/")
    assert response.content == JPEG_BYTES


async def test_wordle_image_missing_file_or_row_is_404(api_env):
    # No row at all.
    assert (await api_env.client.get("/api/wordle/2026-12-10/image")).status_code == 404
    # Row present, file missing.
    await _seed_wordle(api_env, print_date="2026-12-09", artwork=None)
    response = await api_env.client.get("/api/wordle/2026-12-09/image")
    assert response.status_code == 404
    # Row present, file deleted after seeding.
    path = await _seed_wordle(api_env, print_date="2026-12-10")
    Path(path).unlink()
    response = await api_env.client.get("/api/wordle/2026-12-10/image")
    assert response.status_code == 404


# --- leaderboard per-game (W1b) ------------------------------------------------------

ALEX = "player-alex-0001"
SAM = "player-sam-00002"


def _result(player=ALEX, name="Alex", stars=5, solved=True, seconds=300, **extra):
    body = {"player_id": player, "name": name, "stars": stars, "solved": solved, "seconds": seconds}
    body.update(extra)
    return body


async def test_submit_without_game_defaults_to_connections(api_env):
    """The deployed 0.2.0 app sends no ``game`` — it must keep working."""
    response = await api_env.client.post("/api/leaderboard/2026-12-09", json=_result())
    assert response.status_code == 200
    [entry] = response.json()["entries"]
    assert entry["name"] == "Alex"
    # Default board (connections) shows it; the wordle board does not.
    con = (await api_env.client.get("/api/leaderboard/today")).json()
    assert [e["name"] for e in con["entries"]] == ["Alex"]
    con_explicit = (await api_env.client.get("/api/leaderboard/today?game=connections")).json()
    assert con_explicit == con
    wor = (await api_env.client.get("/api/leaderboard/today?game=wordle")).json()
    assert wor["entries"] == []


async def test_wordle_submit_is_isolated_from_connections(api_env):
    response = await api_env.client.post(
        "/api/leaderboard/2026-12-09", json=_result(player=SAM, name="Sam", stars=3, seconds=120, game="wordle")
    )
    assert response.status_code == 200
    [entry] = response.json()["entries"]
    assert (entry["name"], entry["stars"], entry["seconds"]) == ("Sam", 3, 120)

    wor = (await api_env.client.get("/api/leaderboard/today?game=wordle")).json()
    assert [e["name"] for e in wor["entries"]] == ["Sam"]
    # Connections board (default and explicit) stays empty.
    con = (await api_env.client.get("/api/leaderboard/today")).json()
    assert con["entries"] == []
    con_explicit = (await api_env.client.get("/api/leaderboard/today?game=connections")).json()
    assert con_explicit["entries"] == []


async def test_strands_submit_is_isolated_from_connections(api_env):
    """S3: ``strands`` is a known game key — a finished Strands result is
    accepted (not 422) and lands on its own board (D35/D40)."""
    response = await api_env.client.post(
        "/api/leaderboard/2026-12-09",
        json=_result(player=SAM, name="Sam", stars=2, seconds=90, game="strands"),
    )
    assert response.status_code == 200
    [entry] = response.json()["entries"]
    assert (entry["name"], entry["stars"], entry["solved"], entry["seconds"]) == (
        "Sam",
        2,
        True,
        90,
    )

    strands_board = (
        await api_env.client.get("/api/leaderboard/today?game=strands")
    ).json()
    assert [e["name"] for e in strands_board["entries"]] == ["Sam"]
    # Connections and wordle boards stay empty.
    con = (await api_env.client.get("/api/leaderboard/today")).json()
    assert con["entries"] == []
    wor = (await api_env.client.get("/api/leaderboard/today?game=wordle")).json()
    assert wor["entries"] == []


async def test_first_result_stands_per_date_and_game(api_env):
    # Wordle: first result stands even if a better one follows.
    await api_env.client.post(
        "/api/leaderboard/2026-12-09", json=_result(stars=3, seconds=400, game="wordle")
    )
    again = await api_env.client.post(
        "/api/leaderboard/2026-12-09", json=_result(stars=5, seconds=10, game="wordle")
    )
    assert again.status_code == 200
    [entry] = again.json()["entries"]
    assert (entry["stars"], entry["seconds"]) == (3, 400)
    # Connections: the same player may still submit their first Connections
    # result — the dup-check is keyed on (date, game).
    con = await api_env.client.post("/api/leaderboard/2026-12-09", json=_result(stars=5, seconds=300))
    assert con.status_code == 200
    [con_entry] = con.json()["entries"]
    assert (con_entry["stars"], con_entry["seconds"]) == (5, 300)


async def test_invalid_game_is_422(api_env):
    # An unknown game key (the registry has connections/wordle/strands/sudoku).
    response = await api_env.client.post(
        "/api/leaderboard/2026-12-09", json=_result(game="not-a-game")
    )
    assert response.status_code == 422
    # Unknown game on a CLOSED date is still a 422 — game validation precedes
    # the day-closed 409 (review cycle 2, finding 1).
    response = await api_env.client.post(
        "/api/leaderboard/2026-12-08", json=_result(game="not-a-game")
    )
    assert response.status_code == 422
    response = await api_env.client.get("/api/leaderboard/today?game=not-a-game")
    assert response.status_code == 422
    # Empty string is present-but-unknown, not absent.
    response = await api_env.client.get("/api/leaderboard/today?game=")
    assert response.status_code == 422
    # Nothing was recorded.
    assert (await api_env.client.get("/api/leaderboard/today")).json()["entries"] == []


# --- D35 roll boundary: every "today" decision rolls at the scrape hour -----


async def test_today_routes_and_closed_day_roll_at_scrape_hour(api_env):
    """Class test (W1b cycle 3): ``api._today`` resolves the puzzle day at
    ``scrape_hour`` (03:00 Melbourne), NOT at midnight (D35).

    Pins the clock to the two instants around the roll on 2026-12-10
    (AEDT, UTC+11) and exercises every ``_today``-based decision:

    - 02:59 — the calendar date has flipped to the 10th, but the puzzle day
      is still 2026-12-09 (the seeded fixture): both puzzle ``/today`` routes
      serve the 9th, ``/api/leaderboard/today`` shows the 9th's board, and a
      result for the 9th submitted before the roll is ACCEPTED.
    - 03:00 — the roll happens: the puzzle day is 2026-12-10, the puzzle
      routes 404 (nothing scraped for the new day yet), the 9th's board is
      CLOSED (409) and the 10th's first result is accepted.
    """
    before_roll = datetime(2026, 12, 9, 15, 59, tzinfo=timezone.utc)  # 02:59 AEDT
    at_roll = datetime(2026, 12, 9, 16, 0, tzinfo=timezone.utc)  # 03:00 AEDT

    # The app learns the roll hour from the registry (D35) — it must equal
    # the configured scrape hour.
    games = (await api_env.client.get("/api/games")).json()
    assert games["day_roll_hour"] == api_env.state.settings.scrape_hour == 3

    # Wordle fixture for 2026-12-09 (Connections fixture is seeded by the
    # fixture itself); both ``/today`` routes need a row for the resolved day.
    await _seed_wordle(api_env)

    # --- 02:59: puzzle day is still 2026-12-09 (yesterday's calendar date).
    api_env.state.clock = lambda: before_roll
    con = await api_env.client.get("/api/puzzle/today")
    assert con.status_code == 200
    assert con.json()["date"] == "2026-12-09"
    wor = await api_env.client.get("/api/wordle/today")
    assert wor.status_code == 200
    assert wor.json()["date"] == "2026-12-09"
    board = (await api_env.client.get("/api/leaderboard/today")).json()
    assert board["date"] == "2026-12-09"
    # A result for the still-active puzzle day is accepted BEFORE the roll.
    accepted = await api_env.client.post(
        "/api/leaderboard/2026-12-09", json=_result(player="player-alex-0001")
    )
    assert accepted.status_code == 200
    assert accepted.json()["date"] == "2026-12-09"
    # The next day does not exist yet (the check is equality with the puzzle
    # day, so a not-yet-rolled day is rejected too).
    future = await api_env.client.post(
        "/api/leaderboard/2026-12-10",
        json=_result(player="player-riley-0003", name="Riley"),
    )
    assert future.status_code == 409

    # --- 03:00: the roll — the puzzle day is now 2026-12-10.
    api_env.state.clock = lambda: at_roll
    assert (await api_env.client.get("/api/puzzle/today")).status_code == 404
    assert (await api_env.client.get("/api/wordle/today")).status_code == 404
    board = (await api_env.client.get("/api/leaderboard/today")).json()
    assert board["date"] == "2026-12-10"
    assert board["entries"] == []
    # Yesterday's board closed at the roll.
    closed = await api_env.client.post(
        "/api/leaderboard/2026-12-09",
        json=_result(player="player-sam-00002", name="Sam"),
    )
    assert closed.status_code == 409
    # The new day accepts its first result.
    fresh = await api_env.client.post(
        "/api/leaderboard/2026-12-10",
        json=_result(player="player-jordan-0004", name="Jordan"),
    )
    assert fresh.status_code == 200
    assert fresh.json()["date"] == "2026-12-10"


# --- app version + download -------------------------------------------------------------


def _publish(env, version_code: int, version_name: str, data: bytes = b"fake-apk-bytes") -> str:
    """Publish like deploy/publish-apk.ps1 / the admin upload: the real
    ``releases.publish_release`` (APK first, manifest last, older APKs gone)."""
    sha = hashlib.sha256(data).hexdigest()
    release = releases.publish_release(env.releases_dir, data, version_code, version_name, sha)
    return release.file


def _write_manifest(env, manifest: object) -> None:
    env.releases_dir.mkdir(parents=True, exist_ok=True)
    (env.releases_dir / releases.MANIFEST_NAME).write_text(json.dumps(manifest))


async def test_app_version_404_then_200(api_env):
    response = await api_env.client.get("/api/app/version")
    assert response.status_code == 404

    data = b"apk-one"
    _publish(api_env, 1, "1.0", data)
    response = await api_env.client.get("/api/app/version")
    assert response.status_code == 200
    assert response.json() == {
        "version_code": 1,
        "version_name": "1.0",
        "file": "wordgames-1.apk",
        "sha256": hashlib.sha256(data).hexdigest(),
        "size_bytes": len(data),
    }

    # A new publish replaces it — no restart, read on every request.
    _publish(api_env, 2, "1.1", b"apk-two")
    response = await api_env.client.get("/api/app/version")
    assert response.status_code == 200
    assert response.json()["version_code"] == 2
    assert response.json()["file"] == "wordgames-2.apk"


async def test_publish_keeps_a_single_apk(api_env):
    _publish(api_env, 1, "1.0", b"apk-one")
    _publish(api_env, 2, "1.1", b"apk-two")
    (api_env.releases_dir / "stray-old.apk").write_bytes(b"stray")
    _publish(api_env, 3, "1.2", b"apk-three")
    apks = sorted(p.name for p in api_env.releases_dir.glob("*.apk"))
    assert apks == ["wordgames-3.apk"]
    assert not list(api_env.releases_dir.glob("*.new"))
    manifest = json.loads((api_env.releases_dir / releases.MANIFEST_NAME).read_text())
    assert manifest == {
        "versionCode": 3,
        "versionName": "1.2",
        "file": "wordgames-3.apk",
        "sha256": hashlib.sha256(b"apk-three").hexdigest(),
        "sizeBytes": len(b"apk-three"),
    }


async def test_download_page_no_release(api_env):
    response = await api_env.client.get("/download")
    assert response.status_code == 200
    assert "text/html" in response.headers["content-type"]
    assert "No release yet" in response.text
    response = await api_env.client.get("/download/apk")
    assert response.status_code == 404


async def test_download_page_shows_published_version(api_env):
    data = b"x" * 3 * 1024 * 1024
    _publish(api_env, 3, "1.2", data)
    response = await api_env.client.get("/download")
    assert response.status_code == 200
    assert response.headers["cache-control"] == "no-store"
    assert 'href="/download/apk"' in response.text
    assert "Version <strong>1.2</strong> (build 3)" in response.text
    assert "3.0 MB" in response.text
    assert hashlib.sha256(data).hexdigest() in response.text


async def test_download_page_escapes_version_name(api_env):
    _publish(api_env, 4, "<b>1.3</b>")
    response = await api_env.client.get("/download")
    assert "<b>1.3</b>" not in response.text
    assert "&lt;b&gt;1.3&lt;/b&gt;" in response.text


async def test_download_apk_serves_current_file_with_versioned_name(api_env):
    _publish(api_env, 3, "1.2", b"apk-three")
    response = await api_env.client.get("/download/apk")
    assert response.status_code == 200
    assert response.headers["content-type"].startswith("application/vnd.android")
    assert 'filename="WordGames-1.2.apk"' in response.headers["content-disposition"]
    assert response.content == b"apk-three"

    _publish(api_env, 4, "1.3", b"apk-four")
    response = await api_env.client.get("/download/apk")
    assert response.content == b"apk-four"
    assert 'filename="WordGames-1.3.apk"' in response.headers["content-disposition"]


async def test_release_file_served(api_env):
    file = _publish(api_env, 3, "1.2", b"fake-apk-bytes")
    response = await api_env.client.get(f"/releases/{file}")
    assert response.status_code == 200
    assert response.headers["content-type"].startswith("application/vnd.android")
    assert response.content == b"fake-apk-bytes"

    # Any file but the published APK → 404, even one sitting in the dir.
    (api_env.releases_dir / "other.apk").write_bytes(b"other")
    for name in ("nope.apk", "other.apk", releases.MANIFEST_NAME):
        response = await api_env.client.get(f"/releases/{name}")
        assert response.status_code == 404, name


@pytest.mark.parametrize(
    "manifest",
    [
        "not json at all",
        [],
        {"versionCode": 1, "versionName": "1.0", "file": "wordgames-1.apk", "sha256": "a" * 64},
        {"versionCode": 0, "versionName": "1.0", "file": "wordgames-1.apk", "sha256": "a" * 64, "sizeBytes": 1},
        {"versionCode": True, "versionName": "1.0", "file": "wordgames-1.apk", "sha256": "a" * 64, "sizeBytes": 1},
        {"versionCode": 1, "versionName": "", "file": "wordgames-1.apk", "sha256": "a" * 64, "sizeBytes": 1},
        {"versionCode": 1, "versionName": "1.0", "file": "../outside.apk", "sha256": "a" * 64, "sizeBytes": 1},
        {"versionCode": 1, "versionName": "1.0", "file": "wordgames-1.exe", "sha256": "a" * 64, "sizeBytes": 1},
        {"versionCode": 1, "versionName": "1.0", "file": "wordgames-1.apk", "sha256": "XYZ", "sizeBytes": 1},
        {"versionCode": 1, "versionName": "1.0", "file": "missing.apk", "sha256": "a" * 64, "sizeBytes": 1},
    ],
)
async def test_invalid_or_dangling_manifest_means_no_release(api_env, manifest):
    api_env.releases_dir.mkdir(parents=True, exist_ok=True)
    (api_env.releases_dir / "wordgames-1.apk").write_bytes(b"apk")
    if isinstance(manifest, str):
        (api_env.releases_dir / releases.MANIFEST_NAME).write_text(manifest)
    else:
        _write_manifest(api_env, manifest)
    assert (await api_env.client.get("/api/app/version")).status_code == 404
    assert "No release yet" in (await api_env.client.get("/download")).text
    assert (await api_env.client.get("/download/apk")).status_code == 404
    assert (await api_env.client.get("/releases/wordgames-1.apk")).status_code == 404


async def test_release_file_encoded_traversal_is_404(api_env):
    """Encoded traversal stays rejected even though it decodes to a basename
    that differs from the raw path parameter."""
    _publish(api_env, 1, "1.0")
    outside = api_env.images_dir.parent / "outside.apk"
    outside.write_bytes(b"outside-secret")
    for attempt in ("..%2Foutside.apk", "%2E%2E%2Foutside.apk", "..%5Coutside.apk"):
        response = await api_env.client.get(f"/releases/{attempt}")
        assert response.status_code == 404, attempt
        assert response.content != b"outside-secret", attempt


async def test_manifest_naming_symlink_escape_is_no_release(api_env):
    """A manifest naming a symlink in the releases dir that points outside it
    is treated as no release (symlinks are resolved before containment)."""
    releases_dir = api_env.releases_dir
    releases_dir.mkdir(parents=True, exist_ok=True)
    outside = api_env.images_dir.parent / "outside-secret.apk"
    outside.write_bytes(b"outside-secret")
    link = releases_dir / "escape.apk"
    try:
        link.symlink_to(outside)
    except (OSError, NotImplementedError) as exc:  # Windows without symlink rights
        pytest.skip(f"symlinks unavailable on this platform: {exc}")
    _write_manifest(
        api_env,
        {"versionCode": 1, "versionName": "1.0", "file": "escape.apk", "sha256": "a" * 64, "sizeBytes": 14},
    )
    for path in ("/releases/escape.apk", "/download/apk"):
        response = await api_env.client.get(path)
        assert response.status_code == 404, path
        assert response.content != b"outside-secret", path


def test_resolve_release_file_containment(tmp_path):
    """Direct containment check: only real files under the resolved root pass."""
    root = tmp_path / "releases"
    root.mkdir()
    inside = root / "ok.apk"
    inside.write_bytes(b"ok")
    (tmp_path / "outside.apk").write_bytes(b"outside")

    resolve = releases.resolve_release_file
    assert resolve(root, "ok.apk") == Path(os.path.realpath(inside))
    assert resolve(root, "missing.apk") is None
    assert resolve(root, ".") is None
    assert resolve(root, "..") is None
    assert resolve(root, "../outside.apk") is None
    assert resolve(root, "sub/../../outside.apk") is None


# --- public rate limiting --------------------------------------------------------------


async def test_public_rate_limit(api_env):
    limit = api.PUBLIC_REQUESTS_PER_HOUR
    for i in range(limit):
        response = await api_env.client.get("/api/games")
        assert response.status_code == 200, i
    response = await api_env.client.get("/api/games")
    assert response.status_code == 429
