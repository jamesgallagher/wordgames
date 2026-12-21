"""Sudoku scrape + storage + API tests (card S1 — server data layer).

Only the HTTP boundary (``httpx.MockTransport`` serving the recorded
``sudoku-2026-12-21.html`` fixture) and the clock are mocked (AGENTS.md
D26). The parsers and the temp-file SQLite are real; tests never hit live
source endpoints. The recorded fixture is a compacted page shell carrying the recorded
``window.gameData`` values (research/sudoku-plan.md §1 — public puzzle
content, no person names, no secrets).
"""

import json
from datetime import date, datetime, timezone
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest
from sqlalchemy import func, select

from app import api, http as http_module, jobs, models, sudoku
from app.main import create_app
from app.scraper import PermanentScrapeError, ScraperError
from test_jobs_retry import PUZZLE_DATE, AlertRecorder, _client

FIXTURES = Path(__file__).parent / "fixtures"
FIXTURE_HTML = (FIXTURES / "sudoku-2026-12-21.html").read_text(encoding="utf-8")
# The recorded page's source print_date (the page was recorded 2026-12-21).
FIXTURE_PRINT_DATE = "2026-12-21"
FIXTURE_DATE = date(2026, 12, 21)
# Melbourne 2026-12-21 10:00 AEDT == 2026-12-20 23:00 UTC → puzzle day
# 2026-12-21 (the 3 AM roll).
CLOCK_INSTANT = datetime(2026, 12, 20, 23, 0, tzinfo=timezone.utc)


def _game_data() -> dict:
    """The recorded page's gameData, parsed by the REAL parser."""
    return sudoku.parse_game_data(FIXTURE_HTML)


def _html_for(data: dict) -> str:
    """Wrap a gameData dict in the page shape (script literal + trailing ;)."""
    return (
        '<!doctype html><html><body><script type="text/javascript">'
        f"window.gameData = {json.dumps(data)};"
        "</script></body></html>"
    )


def _client_with(html: str) -> httpx.AsyncClient:
    """MockTransport client serving *html* for the Sudoku page only."""

    def handler(request: httpx.Request) -> httpx.Response:
        if str(request.url) == sudoku.sudoku_page_url():
            return httpx.Response(200, text=html)
        return httpx.Response(404)

    return http_module.make_client(transport=httpx.MockTransport(handler))


def _blanks(givens: list[int]) -> list[int]:
    return [i for i, given in enumerate(givens) if given == 0]


# --------------------------------------------------------------------------
# URL + fetch (HTTP boundary only)
# --------------------------------------------------------------------------


def test_sudoku_page_url():
    assert sudoku.sudoku_page_url() == "https://example.test/puzzles/sudoku"


async def test_fetch_sudoku_html_success():
    async with _client_with(FIXTURE_HTML) as client:
        html = await sudoku.fetch_sudoku_html(client)
    assert "window.gameData" in html


async def test_fetch_sudoku_html_http_error_raises():
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(500)

    async with http_module.make_client(
        transport=httpx.MockTransport(handler)
    ) as client:
        with pytest.raises(ScraperError, match="HTTP 500"):
            await sudoku.fetch_sudoku_html(client)


# --------------------------------------------------------------------------
# D28 parsing of the recorded fixture
# --------------------------------------------------------------------------


def test_parse_game_data_recorded_fixture():
    data = sudoku.parse_game_data(FIXTURE_HTML)
    assert data["displayDate"] == "December 21, 2026"
    difficulties = sudoku.parse_sudoku(data)
    assert [d.difficulty for d in difficulties] == ["easy", "medium", "hard"]

    easy = difficulties[0]
    assert easy.source_id == 151879
    assert easy.version == 0
    assert easy.source_print_date == FIXTURE_PRINT_DATE

    for parsed in difficulties:
        assert len(parsed.givens) == 81
        assert len(parsed.solution) == 81
        assert all(1 <= digit <= 9 for digit in parsed.solution)
        blanks = _blanks(list(parsed.givens))
        # hints is the source's ordered permutation of the blank-cell indices.
        assert sorted(parsed.hints) == sorted(blanks)
        assert len(parsed.hints) == len(blanks)
        # The givens equal the solution at those cells.
        for index, (given, solved) in enumerate(
            zip(parsed.givens, parsed.solution)
        ):
            assert given == 0 or given == solved
        # The solution is a valid sudoku (rows/cols/boxes are 1–9).
        assert sudoku._is_valid_sudoku(list(parsed.solution))


async def test_parse_game_data_missing_marker_raises():
    with pytest.raises(ScraperError, match="no window.gameData"):
        sudoku.parse_game_data("<!doctype html><html><body>no script</body></html>")


def test_parse_game_data_js_literals_become_null():
    """D28: ``window.gameData`` is a JS object literal — value-position
    ``undefined``/``NaN``/``Infinity`` parse as ``null`` and a trailing ``;``
    is tolerated (same walker as Connections' ``__preloadedData``)."""
    html = (
        "<script>window.gameData = "
        '{"displayDate": undefined, "count": NaN, "ratio": Infinity};'
        "</script>"
    )
    assert sudoku.parse_game_data(html) == {
        "displayDate": None,
        "count": None,
        "ratio": None,
    }


# --------------------------------------------------------------------------
# Invalid published data → PermanentScrapeError (D55)
# --------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("mutate", "match"),
    [
        # puzzle is not an 81-int list
        (
            lambda data: data["easy"]["puzzle_data"].update(
                puzzle=data["easy"]["puzzle_data"]["puzzle"][:80]
            ),
            "81-item list",
        ),
        (
            lambda data: data["easy"]["puzzle_data"].update(puzzle=None),
            "81-item list",
        ),
        (
            lambda data: data["easy"]["puzzle_data"]["puzzle"].__setitem__(0, "5"),
            "non-integer",
        ),
        # solution is not an 81-int list of 1–9
        (
            lambda data: data["medium"]["puzzle_data"].update(solution=[0] * 81),
            "out-of-range",  # 0 is not a valid solution digit (1–9)
        ),
        # solution is not a valid sudoku (a row is not 1–9)
        (
            lambda data: data["medium"]["puzzle_data"]["solution"].__setitem__(
                1, data["medium"]["puzzle_data"]["solution"][0]
            ),
            "not a valid sudoku",
        ),
        # hints are not a permutation of the blank indices
        (
            lambda data: data["easy"]["puzzle_data"]["hints"].append(
                data["easy"]["puzzle_data"]["hints"][0]
            ),
            "not a permutation",
        ),
        (
            lambda data: data["easy"]["puzzle_data"]["hints"].pop(),
            "not a permutation",
        ),
        # structural problems
        (lambda data: data.update(medium=None), "is not an object"),
        (lambda data: data["medium"].update(puzzle_data=None), "no puzzle_data object"),
        (
            lambda data: data["easy"].update(puzzle_id="151879"),
            "puzzle_id is not an integer",
        ),
        (lambda data: data["easy"].pop("version"), "version is not an integer"),
    ],
)
def test_invalid_published_data_is_permanent(mutate, match):
    data = _game_data()
    mutate(data)
    with pytest.raises(PermanentScrapeError, match=match):
        sudoku.parse_sudoku(data)


def test_givens_mismatch_solution_is_permanent():
    """A given that contradicts the solution at its cell is invalid published
    data (D55) — checked before the hints permutation."""
    data = _game_data()
    puzzle = data["hard"]["puzzle_data"]["puzzle"]
    solution = data["hard"]["puzzle_data"]["solution"]
    index = next(i for i, given in enumerate(puzzle) if given != 0)
    puzzle[index] = solution[index] % 9 + 1  # a different 1–9 digit
    with pytest.raises(PermanentScrapeError, match="does not match the solution"):
        sudoku.parse_sudoku(data)


def test_hints_on_a_filled_cell_is_permanent():
    """A hints entry pointing at a non-blank cell is not a permutation of
    the BLANK indices (D55)."""
    data = _game_data()
    puzzle_data = data["easy"]["puzzle_data"]
    filled = next(
        i for i, given in enumerate(puzzle_data["puzzle"]) if given != 0
    )
    puzzle_data["hints"][0] = filled
    with pytest.raises(PermanentScrapeError, match="not a permutation"):
        sudoku.parse_sudoku(data)


def test_hints_non_integer_is_permanent():
    data = _game_data()
    data["easy"]["puzzle_data"]["hints"][0] = "3"
    with pytest.raises(PermanentScrapeError, match="non-integer"):
        sudoku.parse_sudoku(data)


# --------------------------------------------------------------------------
# print_date window (plan §2): D−1 at the 03:00 scrape, D for a manual run
# --------------------------------------------------------------------------


async def test_print_date_older_than_window_is_retryable(session_factory, tmp_path):
    """A stale page (print_date D−2) is NOT permanent — a later attempt may
    see the right day (ScraperError, never PermanentScrapeError)."""
    data = _game_data()
    for difficulty in sudoku.DIFFICULTIES:
        data[difficulty]["print_date"] = "2026-12-07"  # D−2 for PUZZLE_DATE
    async with session_factory() as session:
        async with _client_with(_html_for(data)) as client:
            with pytest.raises(ScraperError) as exc_info:
                await sudoku.scrape_sudoku_date(
                    session, client, PUZZLE_DATE, tmp_path / "images"
                )
    assert not isinstance(exc_info.value, PermanentScrapeError)
    assert "print_date mismatch" in str(exc_info.value)


async def test_missing_print_date_is_retryable(session_factory, tmp_path):
    """A page whose print_date is missing/not-a-string is NOT permanent — it
    may be a not-yet-published page; a later attempt may see the right day."""
    data = _game_data()
    data["easy"]["print_date"] = None
    async with session_factory() as session:
        async with _client_with(_html_for(data)) as client:
            with pytest.raises(ScraperError) as exc_info:
                await sudoku.scrape_sudoku_date(
                    session, client, PUZZLE_DATE, tmp_path / "images"
                )
    assert not isinstance(exc_info.value, PermanentScrapeError)
    assert "print_date is missing or not a string" in str(exc_info.value)


async def test_missing_difficulty_is_retryable(session_factory, tmp_path):
    """A page missing one difficulty (partially published) is NOT permanent —
    a later attempt may see all three."""
    data = _game_data()
    data.pop("hard")
    async with session_factory() as session:
        async with _client_with(_html_for(data)) as client:
            with pytest.raises(ScraperError) as exc_info:
                await sudoku.scrape_sudoku_date(
                    session, client, PUZZLE_DATE, tmp_path / "images"
                )
    assert not isinstance(exc_info.value, PermanentScrapeError)
    assert "missing the hard difficulty" in str(exc_info.value)


# --------------------------------------------------------------------------
# End-to-end scrape: real temp SQLite, idempotent upsert
# --------------------------------------------------------------------------


async def test_scrape_sudoku_date_writes_three_rows_and_is_idempotent(
    session_factory, tmp_path
):
    # The scheduled-shape scrape: the source shows D−1 at the 03:00 roll.
    data = _game_data()
    for difficulty in sudoku.DIFFICULTIES:
        data[difficulty]["print_date"] = "2026-12-08"  # D−1 for PUZZLE_DATE
    images_dir = tmp_path / "images"

    async with session_factory() as session:
        async with _client_with(_html_for(data)) as client:
            result = await sudoku.scrape_sudoku_date(
                session, client, PUZZLE_DATE, images_dir
            )

    assert result.date == PUZZLE_DATE
    assert result.source_print_date == "2026-12-08"
    assert [d.difficulty for d in result.difficulties] == list(sudoku.DIFFICULTIES)
    # No artwork for Sudoku (plan §1): the images dir is never created.
    assert not images_dir.exists()

    recorded = _game_data()  # the fixture's own (unpinned) grids
    async with session_factory() as session:
        rows = (
            await session.execute(select(models.SudokuPuzzle))
        ).scalars().all()
    assert len(rows) == 3
    for row in rows:
        fixture_entry = recorded[row.difficulty]
        assert row.puzzle_date == PUZZLE_DATE.isoformat()  # Melbourne day D
        assert row.difficulty in sudoku.DIFFICULTIES
        assert row.source_print_date == "2026-12-08"  # the source's date, stored too
        assert row.source_id == fixture_entry["puzzle_id"]
        assert row.version == fixture_entry["version"]
        assert json.loads(row.givens_json) == fixture_entry["puzzle_data"]["puzzle"]
        assert json.loads(row.solution_json) == fixture_entry["puzzle_data"]["solution"]
        assert json.loads(row.hints_json) == fixture_entry["puzzle_data"]["hints"]

    # Re-scrape the SAME date with a correction (version bump + a refreshed
    # print_date — the daytime-manual shape, D itself): the rows UPDATE,
    # never duplicate.
    corrected = _game_data()
    for difficulty in sudoku.DIFFICULTIES:
        corrected[difficulty]["print_date"] = PUZZLE_DATE.isoformat()  # D
        corrected[difficulty]["version"] += 1
    async with session_factory() as session:
        async with _client_with(_html_for(corrected)) as client:
            await sudoku.scrape_sudoku_date(session, client, PUZZLE_DATE, images_dir)

    async with session_factory() as session:
        count = (
            await session.execute(select(func.count()).select_from(models.SudokuPuzzle))
        ).scalar_one()
        assert count == 3  # idempotent: still one row per difficulty
        rows = (
            await session.execute(select(models.SudokuPuzzle))
        ).scalars().all()
        assert {row.version for row in rows} == {
            recorded[d]["version"] + 1 for d in sudoku.DIFFICULTIES
        }
        assert {row.source_print_date for row in rows} == {PUZZLE_DATE.isoformat()}


async def test_scrape_sudoku_date_print_date_of_the_day_is_accepted(
    session_factory, tmp_path
):
    """A daytime manual run sees the source's date D itself — accepted (plan §2)."""
    async with session_factory() as session:
        async with _client_with(FIXTURE_HTML) as client:
            result = await sudoku.scrape_sudoku_date(
                session, client, FIXTURE_DATE, tmp_path / "images"
            )
    assert result.source_print_date == FIXTURE_PRINT_DATE
    async with session_factory() as session:
        count = (
            await session.execute(select(func.count()).select_from(models.SudokuPuzzle))
        ).scalar_one()
    assert count == 3


# --------------------------------------------------------------------------
# Registry + API endpoints (card S1 contract, plan §4.3)
# --------------------------------------------------------------------------


def test_registry_shape_sudoku_appended_and_available():
    keys = [entry["key"] for entry in api.GAMES_REGISTRY]
    assert keys == ["connections", "wordle", "strands", "sudoku"]
    sudoku_entry = api.GAMES_REGISTRY[-1]
    assert sudoku_entry["key"] == "sudoku"
    assert sudoku_entry["name"] == "Sudoku"
    # Available now that the app screens ship (cards A1–A4; the Strands S3/T5
    # pattern). The flip does NOT bump REGISTRY_VERSION: the list's shape is
    # unchanged and the app gates each game on this entry's own flag.
    assert sudoku_entry["available"] is True
    assert sudoku_entry["endpoints"] == {
        "puzzle": "/api/sudoku/{date}",
        "hint": "/api/sudoku/{date}/hint",
    }
    assert api.REGISTRY_VERSION == 6
    # KNOWN_GAMES derives from the registry (leaderboard key validation).
    assert "sudoku" in api.KNOWN_GAMES


@pytest.fixture
async def sudoku_api_env(tmp_path, make_settings):
    """App over a temp SQLite DB, clock pinned to Melbourne 2026-12-21, with
    the recorded Sudoku fixture scraped into that DB first (test_api pattern:
    MockTransport only — real parsers, real database)."""
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'sudoku-api-test.db'}"
    settings = make_settings(
        database_url=db_url,
        images_dir=str(tmp_path / "images"),
        releases_dir=str(tmp_path / "releases"),
    )
    app = create_app(
        settings_factory=lambda: settings,
        clock_factory=lambda: CLOCK_INSTANT,
    )
    async with app.router.lifespan_context(app):
        async with app.state.session_factory() as session:
            # The recorded page's print_date IS 2026-12-21 = the puzzle day.
            await sudoku.scrape_sudoku_date(
                session, _client_with(FIXTURE_HTML), FIXTURE_DATE, tmp_path / "images"
            )
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://testserver"
        ) as client:
            yield SimpleNamespace(client=client, state=app.state)


async def test_sudoku_puzzle_endpoint_payload(sudoku_api_env):
    response = await sudoku_api_env.client.get("/api/sudoku/2026-12-21")
    assert response.status_code == 200
    data = response.json()
    assert data["date"] == "2026-12-21"
    assert data["difficulty_options"] == ["easy", "medium", "hard"]
    assert data["day_roll_hour"] == 3
    recorded = _game_data()
    assert set(data["puzzles"]) == {"easy", "medium", "hard"}
    for difficulty, entry in data["puzzles"].items():
        assert set(entry) == {"givens", "solution", "hints", "source_id", "version"}
        assert len(entry["givens"]) == 81
        assert len(entry["solution"]) == 81
        assert entry["givens"] == recorded[difficulty]["puzzle_data"]["puzzle"]
        assert entry["solution"] == recorded[difficulty]["puzzle_data"]["solution"]
        assert entry["hints"] == recorded[difficulty]["puzzle_data"]["hints"]
        assert entry["source_id"] == recorded[difficulty]["puzzle_id"]
        assert entry["version"] == recorded[difficulty]["version"]


async def test_sudoku_today_endpoint_matches_the_puzzle_day(sudoku_api_env):
    response = await sudoku_api_env.client.get("/api/sudoku/today")
    assert response.status_code == 200
    data = response.json()
    assert data["date"] == "2026-12-21"
    assert data["puzzles"]["easy"]["source_id"] == 151879


async def test_sudoku_hint_endpoint_payload(sudoku_api_env):
    response = await sudoku_api_env.client.get("/api/sudoku/2026-12-21/hint")
    assert response.status_code == 200
    data = response.json()
    assert data["date"] == "2026-12-21"
    assert data["difficulty_options"] == ["easy", "medium", "hard"]
    recorded = _game_data()
    for difficulty, entry in data["hints"].items():
        assert set(entry) == {"reveal_order", "solution"}
        assert entry["reveal_order"] == recorded[difficulty]["puzzle_data"]["hints"]
        assert len(entry["solution"]) == 81


async def test_sudoku_missing_date_is_404(sudoku_api_env):
    response = await sudoku_api_env.client.get("/api/sudoku/2020-01-02")
    assert response.status_code == 404
    assert response.json() == {"detail": "no puzzle for that date"}
    response = await sudoku_api_env.client.get("/api/sudoku/2020-01-02/hint")
    assert response.status_code == 404
    assert response.json() == {"detail": "no puzzle for that date"}


async def test_sudoku_malformed_date_is_422(sudoku_api_env):
    response = await sudoku_api_env.client.get("/api/sudoku/not-a-date")
    assert response.status_code == 422
    assert response.json() == {"detail": "date must be YYYY-MM-DD"}


async def test_sudoku_today_without_a_scraped_day_is_404(tmp_path, make_settings):
    """A fresh DB (nothing scraped) → the today route 404s with the
    Wordle/Connections shape."""
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'sudoku-empty.db'}"
    settings = make_settings(
        database_url=db_url,
        images_dir=str(tmp_path / "images"),
        releases_dir=str(tmp_path / "releases"),
    )
    app = create_app(
        settings_factory=lambda: settings,
        clock_factory=lambda: CLOCK_INSTANT,
    )
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://testserver"
        ) as client:
            response = await client.get("/api/sudoku/today")
    assert response.status_code == 404
    assert response.json() == {"detail": "no puzzle for today yet"}


async def test_games_registry_endpoint_reports_sudoku(sudoku_api_env):
    response = await sudoku_api_env.client.get("/api/games")
    assert response.status_code == 200
    data = response.json()
    assert data["registry_version"] == 6
    sudoku_entry = next(g for g in data["games"] if g["key"] == "sudoku")
    # App screens shipped (cards A1–A4), so the registry advertises Sudoku.
    assert sudoku_entry["available"] is True
    assert sudoku_entry["endpoints"]["puzzle"] == "/api/sudoku/{date}"


# --------------------------------------------------------------------------
# Jobs wiring (card S1 §4): sudoku joins the daily job, NO fallback
# --------------------------------------------------------------------------


def test_sudoku_is_in_the_daily_games_and_has_no_fallback():
    assert ("sudoku", sudoku.scrape_sudoku_date) in jobs.GAMES
    # No theme bank to fall back to (plan §4.5): the final failure is the
    # single D8 alert naming the game.
    assert "sudoku" not in jobs.FALLBACKS


async def test_daily_scrape_runs_sudoku_and_persists_three_rows(
    session_factory, make_settings, tmp_path
):
    settings = make_settings(
        images_dir=str(tmp_path / "images"), admin_email="admin@example.com"
    )
    client, _ = _client()  # every recorded route, incl. the Sudoku page
    alerts = AlertRecorder()

    results = await jobs.run_daily_scrape(
        session_factory, client, alerts, settings, date=PUZZLE_DATE, sleep=_no_sleep
    )

    assert results["sudoku"] is not None
    assert results["sudoku"].date == PUZZLE_DATE
    assert alerts.alerts == []

    async with session_factory() as session:
        rows = (
            await session.execute(select(models.SudokuPuzzle))
        ).scalars().all()
    assert {row.difficulty for row in rows} == set(sudoku.DIFFICULTIES)
    assert all(row.puzzle_date == PUZZLE_DATE.isoformat() for row in rows)


async def test_daily_scrape_sudoku_failure_alerts_once_without_fallback(
    session_factory, make_settings, tmp_path
):
    """Sudoku has NO fallback: its final failure is ONE alert naming the
    game (D8) — no "generated fallback"/"no puzzle" sentence like strands."""
    settings = make_settings(
        images_dir=str(tmp_path / "images"),
        admin_email="admin@example.com",
        scrape_max_attempts=5,
        scrape_retry_delays=(60, 120, 300, 600),
    )
    client, _ = _client(fail_sudoku_attempts=99)
    alerts = AlertRecorder()

    results = await jobs.run_daily_scrape(
        session_factory, client, alerts, settings, date=PUZZLE_DATE, sleep=_no_sleep
    )

    assert results["sudoku"] is None
    # The other games still succeeded.
    assert results["connections"] is not None
    assert results["wordle"] is not None
    assert results["strands"] is not None

    async with session_factory() as session:
        run = (
            await session.execute(
                select(models.ScrapeRun).where(models.ScrapeRun.game == "sudoku")
            )
        ).scalar_one()
        assert run.status == "failed"
        assert run.attempts == 5
        assert run.error is not None and "500" in run.error

    assert len(alerts.alerts) == 1
    to, subject, text = alerts.alerts[0]
    assert to == "admin@example.com"
    assert "sudoku" in subject and PUZZLE_DATE.isoformat() in subject
    assert "failed after 5 attempt" in text
    # No fallback wording (strands' fallback folds a sentence into its alert).
    assert "fallback" not in text
    assert "no puzzle for" not in text

    async with session_factory() as session:
        count = (
            await session.execute(select(func.count()).select_from(models.SudokuPuzzle))
        ).scalar_one()
    assert count == 0


async def _no_sleep(seconds):
    """Injectable sleep seam that returns instantly (test_jobs_retry pattern)."""
