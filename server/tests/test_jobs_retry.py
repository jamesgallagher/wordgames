"""Daily-job retry/backoff/alert tests (Stage A3; W1b: both games; S2: strands).

The "fake scraper" is the HTTP boundary: an ``httpx.MockTransport`` that
serves the recorded Stage A2 Connections fixtures AND the recorded Wordle
fixtures (svc JSON + Wordle Review) AND the recorded Strands fixtures (svc
JSON + Sidekick article) AND the recorded Sudoku page (S1) — so the *real*
``scraper.scrape_date``, ``wordle.scrape_wordle_date``,
``strands_scraper.scrape_strands_date`` and ``sudoku.scrape_sudoku_date`` run against
the *real* temp SQLite from conftest. Sleep and the mail sender are injected
seams; nothing of ours is mocked (AGENTS.md test rules). No live network.

``run_daily_scrape`` scrapes ALL FOUR games (Connections, Wordle, Strands,
S1: Sudoku) for one Melbourne date and returns a per-game summary dict
``{"connections": ..., "wordle": ..., "strands": ..., "sudoku": ...}`` with a
``ScrapeRun`` row per game. S2 (D43 §6): on strands final failure the day is
generated from the theme bank (fallback) and the outcome folds into the ONE
strands alert. Sudoku has NO fallback — its final failure is its single alert.
"""

import json
from datetime import date, datetime, timezone
from pathlib import Path

import httpx
from sqlalchemy import func, select

from app import http as http_module
from app import models, scraper, sudoku, wordle
from app.jobs import run_daily_scrape
from app.strands import daily
from app.strands import scraper as strands_scraper

FIXTURES = Path(__file__).parent / "fixtures"
PUZZLE_DATE = date(2026, 12, 9)
WORDLE_REVIEW_NUMBER = 2001  # the recorded Wordle Review fixture's puzzle number
FAKE_IMAGE = b"\x89PNG\r\n\x1a\n" + b"\x00" * 64  # tiny fake PNG payload


def _wordle_payload() -> bytes:
    """Wordle svc JSON pinned to the job's puzzle date (the recorded
    ``wordle-2026-12-11.json`` is for 2026-12-11; the scrape must see a
    matching ``print_date``). Solution stays "zilch" so the review's
    spoiler cross-check passes."""
    return json.dumps(
        {
            "id": 2383,
            "solution": "zilch",
            "print_date": PUZZLE_DATE.isoformat(),
            "days_since_launch": WORDLE_REVIEW_NUMBER,
            "editor": "Sam",
        }
    ).encode("utf-8")


def _strands_payload() -> bytes:
    """Strands svc JSON pinned to the job's puzzle date (the recorded
    ``strands-2026-12-12.json`` is for 2026-12-12; ``printDate`` must match
    the scrape date). The board and placeholder credits are unchanged —
    only ``printDate`` is repinned."""
    payload = json.loads(
        (FIXTURES / "strands-2026-12-12.json").read_text(encoding="utf-8")
    )
    payload["printDate"] = PUZZLE_DATE.isoformat()
    return json.dumps(payload).encode("utf-8")


def sudoku_html_for(print_date: str) -> bytes:
    """The recorded Sudoku page (``sudoku-2026-12-21.html``) with every
    difficulty's ``print_date`` repinned to *print_date* — the recorded page
    is for 2026-12-21, and the scrape must see a print date it may accept
    (D or D−1 for the job's puzzle date). The puzzle data is unchanged."""
    data = sudoku.parse_game_data(
        (FIXTURES / "sudoku-2026-12-21.html").read_text(encoding="utf-8")
    )
    for difficulty in sudoku.DIFFICULTIES:
        data[difficulty]["print_date"] = print_date
    html = (
        '<!doctype html><html><body><script type="text/javascript">'
        f"window.gameData = {json.dumps(data)};"
        "</script></body></html>"
    )
    return html.encode("utf-8")


def _recorded_routes() -> dict[str, bytes]:
    puzzle_bytes = (FIXTURES / "connections-2026-12-09.json").read_bytes()
    companion_bytes = (FIXTURES / "companion-2026-12-09.html").read_bytes()
    review_bytes = (FIXTURES / "wordle-review-2001.html").read_bytes()
    sidekick_bytes = (FIXTURES / "strands-sidekick-1014.html").read_bytes()

    artwork_url = scraper.parse_companion(companion_bytes.decode("utf-8")).artwork_url
    wordle_artwork_url = wordle.parse_wordle_review(
        review_bytes.decode("utf-8")
    ).artwork_url
    return {
        scraper.puzzle_url(PUZZLE_DATE): puzzle_bytes,
        scraper.companion_url(PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE)): companion_bytes,
        artwork_url: b"\xff\xd8\xff\xe0\x00\x10JFIF\xff\xd9",  # tiny JPEG payload
        wordle.wordle_puzzle_url(PUZZLE_DATE): _wordle_payload(),
        wordle.wordle_review_url(WORDLE_REVIEW_NUMBER, PUZZLE_DATE): review_bytes,
        wordle_artwork_url: FAKE_IMAGE,
        strands_scraper.strands_puzzle_url(PUZZLE_DATE): _strands_payload(),
        strands_scraper.sidekick_url(strands_scraper.puzzle_number(PUZZLE_DATE), PUZZLE_DATE): sidekick_bytes,
        # S1: the Sudoku page for the job's date (print_date repinned; the
        # page URL carries no date, so this route serves every request).
        sudoku.sudoku_page_url(): sudoku_html_for(PUZZLE_DATE.isoformat()),
    }


def _client(
    *,
    fail_connection_attempts: int = 0,
    fail_wordle_attempts: int = 0,
    fail_strands_attempts: int = 0,
    fail_sudoku_attempts: int = 0,
    strands_payload: bytes | None = None,
) -> tuple[httpx.AsyncClient, list[str]]:
    """Client whose per-game first fetches fail with 500 for the given
    number of requests, then serve the recorded fixtures. The Connections
    puzzle fetch, the Wordle svc fetch, the Strands svc fetch and the
    Sudoku page fetch are the games' entry points."""
    routes = _recorded_routes()
    if strands_payload is not None:
        routes[strands_scraper.strands_puzzle_url(PUZZLE_DATE)] = strands_payload
    puzzle_url = scraper.puzzle_url(PUZZLE_DATE)
    wordle_entry_urls = {
        wordle.wordle_puzzle_url(PUZZLE_DATE),
        wordle.wordle_review_url(WORDLE_REVIEW_NUMBER, PUZZLE_DATE),
    }
    strands_entry_url = strands_scraper.strands_puzzle_url(PUZZLE_DATE)
    sudoku_entry_url = sudoku.sudoku_page_url()
    requested: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        requested.append(url)
        # Sidekick artwork download: the recorded article's artwork URLs all
        # carry "strands-art" (S1 fixture rule) — serve a tiny fake image.
        if "strands-art" in url:
            return httpx.Response(200, content=FAKE_IMAGE)
        body = routes.get(url)
        if body is None:
            return httpx.Response(404, content=b"not found")
        if url == puzzle_url and requested.count(url) <= fail_connection_attempts:
            return httpx.Response(500, content=b"server error")
        if url in wordle_entry_urls and requested.count(url) <= fail_wordle_attempts:
            return httpx.Response(500, content=b"server error")
        if url == strands_entry_url and requested.count(url) <= fail_strands_attempts:
            return httpx.Response(500, content=b"server error")
        if url == sudoku_entry_url and requested.count(url) <= fail_sudoku_attempts:
            return httpx.Response(500, content=b"server error")
        return httpx.Response(200, content=body)

    return http_module.make_client(transport=httpx.MockTransport(handler)), requested


class AlertRecorder:
    """Fake mailer boundary: records alerts instead of sending them."""

    def __init__(self):
        self.alerts: list[tuple[str, str, str]] = []

    async def send_alert(self, to, subject, text):
        self.alerts.append((to, subject, text))

    async def send_sign_in_code(self, to, code):  # pragma: no cover — unused here
        raise AssertionError("sign-in code must not be sent by the daily job")


async def no_sleep(seconds):
    """Injectable sleep seam that returns instantly (games that never retry
    never reach it; games that do retry just don't wait in tests)."""


async def _scrape_runs(session_factory):
    async with session_factory() as session:
        return list(
            (await session.execute(select(models.ScrapeRun))).scalars().all()
        )


async def _run_for(session_factory, game: str):
    runs = await _scrape_runs(session_factory)
    matching = [r for r in runs if r.game == game]
    assert len(matching) == 1, f"expected exactly one {game} ScrapeRun, got {len(matching)}"
    return matching[0]


async def test_retry_then_success_logs_scrape_run_and_delays(session_factory, make_settings, tmp_path):
    settings = make_settings(images_dir=str(tmp_path / "images"), admin_email="admin@example.com")
    client, _ = _client(fail_connection_attempts=2)
    alerts = AlertRecorder()
    recorded_delays: list[float] = []

    async def fake_sleep(seconds):
        recorded_delays.append(seconds)

    results = await run_daily_scrape(
        session_factory,
        client,
        alerts,
        settings,
        date=PUZZLE_DATE,
        sleep=fake_sleep,
    )

    # Per-game summary: all four games succeeded (Wordle/Strands/Sudoku never
    # needed a retry).
    assert set(results) == {"connections", "wordle", "strands", "sudoku"}
    assert results["connections"] is not None and results["connections"].date == PUZZLE_DATE
    assert results["wordle"] is not None and results["wordle"].date == PUZZLE_DATE
    assert results["strands"] is not None
    assert results["sudoku"] is not None and results["sudoku"].date == PUZZLE_DATE
    # Two failed Connections attempts (sleeps 60 s, 120 s), third succeeds.
    assert recorded_delays == [60, 120]
    assert alerts.alerts == []

    # One ScrapeRun row PER GAME, each with its own game.
    runs = await _scrape_runs(session_factory)
    assert len(runs) == 4
    connections_run = await _run_for(session_factory, "connections")
    wordle_run = await _run_for(session_factory, "wordle")
    strands_run = await _run_for(session_factory, "strands")
    sudoku_run = await _run_for(session_factory, "sudoku")
    assert connections_run.puzzle_date == "2026-12-09"
    assert connections_run.status == "success"
    assert connections_run.attempts == 3
    assert connections_run.error is None
    assert wordle_run.puzzle_date == "2026-12-09"
    assert wordle_run.status == "success"
    assert wordle_run.attempts == 1
    assert wordle_run.error is None
    assert strands_run.puzzle_date == "2026-12-09"
    assert strands_run.status == "success"
    assert strands_run.attempts == 1
    assert strands_run.error is None
    assert sudoku_run.puzzle_date == "2026-12-09"
    assert sudoku_run.status == "success"
    assert sudoku_run.attempts == 1
    assert sudoku_run.error is None
    for run in runs:
        assert run.started_at is not None and run.finished_at is not None
        assert run.finished_at >= run.started_at

    # All four games really persisted their puzzle (real SQLite).
    async with session_factory() as session:
        puzzle = (await session.execute(select(models.Puzzle))).scalar_one()
        assert puzzle.print_date == "2026-12-09"
        wordle_row = (await session.execute(select(models.WordlePuzzle))).scalar_one()
        assert wordle_row.print_date == "2026-12-09"
        assert wordle_row.solution == "ZILCH"
        assert wordle_row.puzzle_number == WORDLE_REVIEW_NUMBER
        strands_row = (await session.execute(select(models.StrandsPuzzle))).scalar_one()
        assert strands_row.puzzle_date == "2026-12-09"
        assert strands_row.source == "scraped"
        assert strands_row.number == strands_scraper.puzzle_number(PUZZLE_DATE)
        assert strands_row.artwork_path is not None  # Sidekick artwork downloaded
        sudoku_rows = (
            await session.execute(select(models.SudokuPuzzle))
        ).scalars().all()
        assert {row.difficulty for row in sudoku_rows} == set(sudoku.DIFFICULTIES)
        assert all(row.puzzle_date == "2026-12-09" for row in sudoku_rows)


async def test_final_failure_logs_scrape_run_and_sends_one_alert_per_game(
    session_factory, make_settings, tmp_path
):
    settings = make_settings(
        images_dir=str(tmp_path / "images"),
        admin_email="admin@example.com",
        scrape_max_attempts=5,
        scrape_retry_delays=(60, 120, 300, 600),
    )
    client, _ = _client(fail_connection_attempts=99, fail_wordle_attempts=99)
    alerts = AlertRecorder()
    recorded_delays: list[float] = []

    async def fake_sleep(seconds):
        recorded_delays.append(seconds)

    results = await run_daily_scrape(
        session_factory,
        client,
        alerts,
        settings,
        date=PUZZLE_DATE,
        sleep=fake_sleep,
    )

    # Per-game summary: Connections and Wordle failed; Strands and Sudoku
    # succeeded (their fixture routes are served, so no strands fallback and
    # no sudoku alert here).
    assert results["connections"] is None
    assert results["wordle"] is None
    assert results["strands"] is not None
    assert results["sudoku"] is not None
    # Each game retried independently: backoff after each of the first 4
    # failures, no sleep after the last — twice (once per game).
    assert recorded_delays == [60, 120, 300, 600] * 2

    runs = await _scrape_runs(session_factory)
    assert len(runs) == 4
    for game in ("connections", "wordle"):
        run = await _run_for(session_factory, game)
        assert run.status == "failed"
        assert run.attempts == 5
        assert run.error is not None and "500" in run.error
        assert run.started_at is not None and run.finished_at is not None
    strands_run = await _run_for(session_factory, "strands")
    assert strands_run.status == "success"
    sudoku_run = await _run_for(session_factory, "sudoku")
    assert sudoku_run.status == "success"

    # Exactly one alert PER GAME, each naming its game, to ADMIN_EMAIL.
    # Strands and Sudoku succeeded, so their alerts (and the low-bank signal)
    # stay silent.
    assert len(alerts.alerts) == 2
    subjects = {subject for _, subject, _ in alerts.alerts}
    assert len(subjects) == 2
    for to, subject, text in alerts.alerts:
        assert to == "admin@example.com"
        assert "2026-12-09" in subject
        assert ("connections" in subject) != ("wordle" in subject)
        assert "sudoku" not in subject
        assert "strands" not in subject
        assert "500" in text

    # No puzzle data written by the FAILED runs (strands' scraped board is the
    # only StrandsPuzzle row; sudoku succeeded, so its three rows stand).
    async with session_factory() as session:
        for model in (
            models.Puzzle, models.Category, models.Word, models.HintWord,
            models.Image, models.WordlePuzzle,
        ):
            count = (await session.execute(select(func.count()).select_from(model))).scalar_one()
            assert count == 0, f"{model.__tablename__} must stay empty after failures"
        strands_count = (
            await session.execute(select(func.count()).select_from(models.StrandsPuzzle))
        ).scalar_one()
        assert strands_count == 1
        sudoku_count = (
            await session.execute(select(func.count()).select_from(models.SudokuPuzzle))
        ).scalar_one()
        assert sudoku_count == 3

    # No stray database file outside the temp one (cwd is server/ under pytest).
    assert not Path("wordgames.db").exists()


async def test_wordle_only_failure_alerts_for_wordle_connections_still_succeeds(
    session_factory, make_settings, tmp_path
):
    settings = make_settings(images_dir=str(tmp_path / "images"), admin_email="admin@example.com")
    client, _ = _client(fail_wordle_attempts=99)
    alerts = AlertRecorder()

    results = await run_daily_scrape(
        session_factory, client, alerts, settings, date=PUZZLE_DATE, sleep=no_sleep
    )

    # Connections succeeded; Wordle failed; Strands succeeded.
    assert results["connections"] is not None
    assert results["connections"].date == PUZZLE_DATE
    assert results["wordle"] is None
    assert results["strands"] is not None

    connections_run = await _run_for(session_factory, "connections")
    wordle_run = await _run_for(session_factory, "wordle")
    assert connections_run.status == "success"
    assert wordle_run.status == "failed"
    assert wordle_run.error is not None and "500" in wordle_run.error

    # Exactly one alert, naming Wordle — not Connections or Strands.
    assert len(alerts.alerts) == 1
    to, subject, text = alerts.alerts[0]
    assert to == "admin@example.com"
    assert "wordle" in subject
    assert "connections" not in subject
    assert "strands" not in subject
    assert "2026-12-09" in subject
    assert "500" in text

    # Connections persisted; Wordle did not.
    async with session_factory() as session:
        assert (await session.execute(select(models.Puzzle))).scalar_one().print_date == "2026-12-09"
        wordle_count = (
            await session.execute(select(func.count()).select_from(models.WordlePuzzle))
        ).scalar_one()
        assert wordle_count == 0


async def test_connections_only_failure_alerts_for_connections_wordle_still_succeeds(
    session_factory, make_settings, tmp_path
):
    settings = make_settings(images_dir=str(tmp_path / "images"), admin_email="admin@example.com")
    client, _ = _client(fail_connection_attempts=99)
    alerts = AlertRecorder()

    results = await run_daily_scrape(
        session_factory, client, alerts, settings, date=PUZZLE_DATE, sleep=no_sleep
    )

    assert results["connections"] is None
    assert results["wordle"] is not None
    assert results["wordle"].date == PUZZLE_DATE
    assert results["strands"] is not None

    connections_run = await _run_for(session_factory, "connections")
    wordle_run = await _run_for(session_factory, "wordle")
    assert connections_run.status == "failed"
    assert wordle_run.status == "success"

    # Exactly one alert, naming Connections — not Wordle or Strands.
    assert len(alerts.alerts) == 1
    to, subject, text = alerts.alerts[0]
    assert to == "admin@example.com"
    assert "connections" in subject
    assert "wordle" not in subject
    assert "strands" not in subject
    assert "500" in text

    # Wordle persisted; Connections did not.
    async with session_factory() as session:
        assert (await session.execute(select(models.WordlePuzzle))).scalar_one().solution == "ZILCH"
        puzzle_count = (
            await session.execute(select(func.count()).select_from(models.Puzzle))
        ).scalar_one()
        assert puzzle_count == 0


async def test_scheduled_run_wipes_older_leaderboard_days_across_games_once(
    session_factory, make_settings, tmp_path
):
    """The scheduled run (no explicit date) resolves the day once and wipes
    older leaderboard days across ALL games — one ``wipe_before`` call."""
    settings = make_settings(images_dir=str(tmp_path / "images"), admin_email="admin@example.com")
    client, _ = _client()
    alerts = AlertRecorder()

    # Melbourne 2026-12-09 10:30 AEDT → puzzle day 2026-12-09 (3 AM roll).
    clock = lambda: datetime(2026, 12, 8, 23, 30, tzinfo=timezone.utc)  # noqa: E731

    async with session_factory() as session:
        for day in ("2026-12-07", "2026-12-08"):
            for game in ("connections", "wordle"):
                session.add(
                    models.LeaderboardEntry(
                        puzzle_date=day, game=game, player_id=f"player-{game[:3]}-0001",
                        name="Alex", stars=3, solved=True, seconds=100,
                    )
                )
        for game in ("connections", "wordle"):
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-09", game=game,
                    player_id=f"player-{game[:3]}-0002",
                    name="Sam", stars=4, solved=True, seconds=200,
                )
            )
        await session.commit()

    results = await run_daily_scrape(
        session_factory, client, alerts, settings, clock=clock, sleep=no_sleep
    )
    assert set(results) == {"connections", "wordle", "strands", "sudoku"}
    assert all(result is not None for result in results.values())

    async with session_factory() as session:
        rows = (await session.execute(select(models.LeaderboardEntry))).scalars().all()
    # Both older days gone for BOTH games; the current day's rows stand.
    assert {(r.puzzle_date, r.game) for r in rows} == {
        ("2026-12-09", "connections"),
        ("2026-12-09", "wordle"),
    }


async def test_alert_failure_does_not_raise(session_factory, make_settings, tmp_path):
    """A broken mailer must not crash the job after a final failure."""
    settings = make_settings(images_dir=str(tmp_path / "images"), admin_email="admin@example.com")
    client, _ = _client(fail_connection_attempts=99, fail_wordle_attempts=99)

    class BrokenMailer:
        async def send_alert(self, to, subject, text):
            raise ConnectionError("relay down")

    async def no_sleep(seconds):
        pass

    results = await run_daily_scrape(
        session_factory, client, BrokenMailer(), settings, date=PUZZLE_DATE, sleep=no_sleep
    )
    # Job completed, logged both failures, survived the broken mailer.
    # Strands succeeded (no alert needed), so the broken mailer is only hit
    # by the two failed games.
    assert results["connections"] is None
    assert results["wordle"] is None
    assert results["strands"] is not None

    runs = await _scrape_runs(session_factory)
    assert len(runs) == 4
    for game in ("connections", "wordle"):
        run = await _run_for(session_factory, game)
        assert run.status == "failed"
    assert (await _run_for(session_factory, "strands")).status == "success"
    assert (await _run_for(session_factory, "sudoku")).status == "success"


# --- S2 (D43 §6): strands fallback on final failure ------------------------------


async def _add_fallback_theme(session_factory):
    """A valid family theme in the bank — the fallback generator's input
    (same shape as the test_strands_daily bank themes)."""
    async with session_factory() as session:
        session.add(
            models.StrandsTheme(
                slug="family-rainy",
                clue="Wet weather",
                explain="Things for wet weather",
                crossing_json=json.dumps(["RAINY DAY"]),
                words_json=json.dumps(
                    ["PUDDLE", "BOOTS", "DRIZZLE", "UMBRELLA", "THUNDER", "STORM",
                     "RAINCOAT", "SPLASH", "GUTTER", "DROPLET", "CLOUDS"]
                ),
                source="family",
                status="ready",
            )
        )
        await session.commit()


async def _strands_row(session_factory):
    async with session_factory() as session:
        return (
            await session.execute(select(models.StrandsPuzzle))
        ).scalar_one_or_none()


async def test_strands_final_failure_generates_fallback_with_computed_number_and_one_alert(
    session_factory, make_settings, tmp_path
):
    """Source final failure → the day is generated from the theme bank with the
    COMPUTED launch-based number (not max+1), the generator's own lightbulb rows
    (including "The theme"), and ONE alert stating both the scrape failure and
    the fallback. No Sidekick URL is ever built for a fallback day."""
    settings = make_settings(
        images_dir=str(tmp_path / "images"), admin_email="admin@example.com"
    )
    await _add_fallback_theme(session_factory)
    client, requested = _client(fail_strands_attempts=99)
    alerts = AlertRecorder()

    results = await run_daily_scrape(
        session_factory, client, alerts, settings, date=PUZZLE_DATE, sleep=no_sleep
    )

    # Connections + Wordle succeeded; the strands scrape failed and the day
    # came from the theme bank.
    assert results["connections"] is not None and results["wordle"] is not None
    assert results["strands"] is None
    run = await _run_for(session_factory, "strands")
    assert run.status == "failed"
    assert run.attempts == 5

    row = await _strands_row(session_factory)
    assert row is not None
    assert row.puzzle_date == "2026-12-09"
    assert row.source == "generated"
    # The computed launch-based number, NOT max+1 (there were no prior rows).
    assert row.number == strands_scraper.puzzle_number(PUZZLE_DATE)
    assert row.theme_slug == "family-rainy"
    # The generator's own lightbulb rows, including "The theme" (research §4.2).
    labels = [h["label"] for h in json.loads(row.hints_json)]
    assert labels == ["The theme", "Crossing word", "Word lengths", "First letters"]
    board = json.loads(row.board_json)
    assert len(board["rows"]) == 8 and board["valid_words"]

    # ONE alert: (a) the scrape failed after 5 attempts, (b) the fallback.
    assert len(alerts.alerts) == 1
    to, subject, text = alerts.alerts[0]
    assert to == "admin@example.com"
    assert "strands" in subject and "2026-12-09" in subject
    assert "failed after 5 attempt" in text
    assert "generated fallback served for 2026-12-09" in text

    # A fallback day never builds a Sidekick URL (no Sidekick article exists).
    assert not any("strands-sidekick" in url for url in requested)


async def test_strands_invalid_published_data_is_not_retried_and_falls_back(
    session_factory, make_settings, tmp_path
):
    """D55: a payload that fails validation is final at once — ONE attempt,
    no backoff sleep — then the same fallback + ONE alert as any final
    failure, which says why it was not retried. (A 500 still retries: see
    the 5-attempt fallback test above.)"""
    settings = make_settings(
        images_dir=str(tmp_path / "images"),
        admin_email="admin@example.com",
        scrape_max_attempts=5,
        scrape_retry_delays=(60, 120, 300, 600),
    )
    await _add_fallback_theme(session_factory)
    payload = json.loads(_strands_payload())
    payload["startingBoard"] = payload["startingBoard"][:7]  # 7 rows: invalid
    client, requested = _client(strands_payload=json.dumps(payload).encode("utf-8"))
    alerts = AlertRecorder()
    recorded_delays: list[float] = []

    async def fake_sleep(seconds):
        recorded_delays.append(seconds)

    results = await run_daily_scrape(
        session_factory, client, alerts, settings, date=PUZZLE_DATE, sleep=fake_sleep
    )

    assert results["strands"] is None
    run = await _run_for(session_factory, "strands")
    assert run.status == "failed"
    assert run.attempts == 1
    assert "PermanentScrapeError" in run.error and "8 rows" in run.error
    assert recorded_delays == []  # no backoff for any game
    assert requested.count(strands_scraper.strands_puzzle_url(PUZZLE_DATE)) == 1

    row = await _strands_row(session_factory)
    assert row is not None and row.source == "generated"

    assert len(alerts.alerts) == 1
    _, subject, text = alerts.alerts[0]
    assert "strands" in subject
    assert "failed after 1 attempt" in text
    assert "not retried" in text
    assert "generated fallback served for 2026-12-09" in text


async def test_strands_final_failure_fresh_db_imports_seeds_and_generates(
    session_factory, make_settings, tmp_path
):
    """S2 review N1: on a FRESH database the fallback imports the seed bank
    BEFORE generating (``import_seed_themes`` before ``ensure_day``), so the
    failed day still gets a generated board — the seed file ships with the
    server, so "no puzzle" must not be reported just because no import has
    happened yet. The row keeps the computed launch-based number, like every
    other fallback day."""
    settings = make_settings(
        images_dir=str(tmp_path / "images"), admin_email="admin@example.com"
    )
    client, _ = _client(fail_strands_attempts=99)
    alerts = AlertRecorder()

    results = await run_daily_scrape(
        session_factory, client, alerts, settings, date=PUZZLE_DATE, sleep=no_sleep
    )
    assert results["strands"] is None
    # The seed bank was imported by the fallback itself …
    async with session_factory() as session:
        theme_count = (
            await session.execute(select(func.count()).select_from(models.StrandsTheme))
        ).scalar_one()
    assert theme_count == 60
    # … and the failed day got a generated fallback board from it.
    row = await _strands_row(session_factory)
    assert row is not None
    assert row.puzzle_date == "2026-12-09"
    assert row.source == "generated"
    assert row.number == strands_scraper.puzzle_number(PUZZLE_DATE)
    async with session_factory() as session:
        theme = (
            await session.execute(select(models.StrandsTheme).where(
                models.StrandsTheme.slug == row.theme_slug
            ))
        ).scalar_one()
    assert theme.source == "seed"  # chosen from the imported seed bank

    # ONE alert: the scrape failure + the successful fallback. The bank is
    # healthy afterwards (59 fresh seeds ≥ LOW_BANK), so no second alert.
    assert len(alerts.alerts) == 1
    to, subject, text = alerts.alerts[0]
    assert to == "admin@example.com"
    assert "strands" in subject and "2026-12-09" in subject
    assert "generated fallback served for 2026-12-09" in text


async def test_strands_final_failure_no_ready_themes_alerts_no_puzzle(
    session_factory, make_settings, tmp_path
):
    """The genuinely-empty case still holds after N1: every seed slug already
    exists but is NOT ready (e.g. the whole bank was drafted/retired), so the
    import adds nothing and the fallback cannot generate — the alert says
    "no puzzle for <date>". The bank check afterwards also alerts: 0 fresh
    ready themes < LOW_BANK."""
    settings = make_settings(
        images_dir=str(tmp_path / "images"), admin_email="admin@example.com"
    )
    async with session_factory() as session:
        for theme in daily.load_seed_file():
            session.add(
                models.StrandsTheme(
                    slug=theme.id,
                    clue=theme.clue,
                    explain=theme.explain,
                    crossing_json=json.dumps(list(theme.crossing)),
                    words_json=json.dumps(list(theme.words)),
                    author=theme.author,
                    source="seed",
                    status="draft",  # present but NOT ready → import adds nothing
                )
            )
        await session.commit()
    client, _ = _client(fail_strands_attempts=99)
    alerts = AlertRecorder()

    results = await run_daily_scrape(
        session_factory, client, alerts, settings, date=PUZZLE_DATE, sleep=no_sleep
    )
    assert results["strands"] is None
    async with session_factory() as session:
        puzzle_count = (
            await session.execute(select(func.count()).select_from(models.StrandsPuzzle))
        ).scalar_one()
    assert puzzle_count == 0  # no board could be generated

    failure = [a for a in alerts.alerts if "scrape failed" in a[1]]
    assert len(failure) == 1
    to, subject, text = failure[0]
    assert to == "admin@example.com"
    assert "strands" in subject and "2026-12-09" in subject
    assert "no puzzle for 2026-12-09" in text
    assert "no ready themes" in text
    # The bank check also alerts: 0 fresh ready themes < LOW_BANK.
    low = [a for a in alerts.alerts if "fallback bank low" in a[1]]
    assert len(low) == 1


async def test_strands_fallback_does_not_overwrite_an_existing_scraped_row(
    session_factory, make_settings, tmp_path
):
    """Freeze rule (research §5): the fallback never replaces an existing scraped
    row — a day that was scraped but not yet served keeps its scraped board
    when a LATER scrape attempt fails. (A SERVED row never even reaches the
    fallback: ``scrape_strands_date`` short-circuits and succeeds on it —
    covered by S1's ``test_scrape_strands_date_served_row_is_frozen``.)"""
    settings = make_settings(
        images_dir=str(tmp_path / "images"), admin_email="admin@example.com"
    )
    async with session_factory() as session:
        session.add(
            models.StrandsPuzzle(
                puzzle_date="2026-12-09",
                number=7,
                theme_slug="scraped",
                board_json='{"frozen": true}',
                hints_json="[]",
                seed="2026-12-09",
                generator_version=0,
                source="scraped",
            )
        )
        await session.commit()
    client, _ = _client(fail_strands_attempts=99)
    alerts = AlertRecorder()

    results = await run_daily_scrape(
        session_factory, client, alerts, settings, date=PUZZLE_DATE, sleep=no_sleep
    )
    assert results["strands"] is None

    row = await _strands_row(session_factory)
    assert row.source == "scraped"
    assert row.board_json == '{"frozen": true}'
    assert row.number == 7

    # ONE alert: the scrape failure + "a board already exists" (no generated
    # fallback was needed — the scraped row stands).
    assert len(alerts.alerts) == 1
    assert "already exists" in alerts.alerts[0][2]


# --- S2 (D43 §6): the low-bank SEND from the daily job (review N4) -------------


async def test_low_bank_alert_is_sent_once_from_the_daily_job(
    session_factory, make_settings, tmp_path
):
    """S2 review N4: the low-bank SEND inside ``run_daily_scrape`` is covered
    — with fewer than ``strands_daily.LOW_BANK`` fresh ready themes the job
    mails exactly ONE "fallback bank low" alert. Every game succeeds here, so
    the alert can only come from the bank check (``check_fallback_bank``)."""
    settings = make_settings(
        images_dir=str(tmp_path / "images"), admin_email="admin@example.com"
    )
    # Seed the bank exactly the way ``import_seed_themes`` would, but mark
    # all but three themes as used TODAY (not fresh) → fresh count 3 < LOW_BANK.
    async with session_factory() as session:
        themes = daily.load_seed_file()
        fresh_slugs = {theme.id for theme in themes[:3]}
        for theme in themes:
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
                    last_used=(
                        None if theme.id in fresh_slugs else PUZZLE_DATE.isoformat()
                    ),
                )
            )
        await session.commit()
    client, _ = _client()  # every game succeeds — no failure alerts
    alerts = AlertRecorder()

    results = await run_daily_scrape(
        session_factory, client, alerts, settings, date=PUZZLE_DATE, sleep=no_sleep
    )
    assert all(result is not None for result in results.values())

    # EXACTLY one alert, and it is the low-bank one.
    assert len(alerts.alerts) == 1
    to, subject, text = alerts.alerts[0]
    assert to == "admin@example.com"
    assert "fallback bank low" in subject
    assert "2026-12-09" in subject
    assert "only 3 fresh theme(s) left" in text
    assert f"alert threshold {daily.LOW_BANK}" in text
