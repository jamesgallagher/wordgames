"""Daily-job retry/backoff/alert tests (Stage A3; W1b: both games).

The "fake scraper" is the HTTP boundary: an ``httpx.MockTransport`` that
serves the recorded Stage A2 Connections fixtures AND the recorded Wordle
fixtures (svc JSON + Wordle Review) — so the *real* ``scraper.scrape_date``
and ``wordle.scrape_wordle_date`` run against the *real* temp SQLite from
conftest. Sleep and the mail sender are injected seams; nothing of ours is
mocked (AGENTS.md test rules). No live network.

W1b: ``run_daily_scrape`` scrapes BOTH games for one Melbourne date and
returns a per-game summary dict ``{"connections": result|None,
"wordle": result|None}`` with a ``ScrapeRun`` row per game.
"""

import json
from datetime import date, datetime, timezone
from pathlib import Path

import httpx
from sqlalchemy import func, select

from app import http as http_module
from app import models, scraper, wordle
from app.jobs import run_daily_scrape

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


def _recorded_routes() -> dict[str, bytes]:
    puzzle_bytes = (FIXTURES / "connections-2026-12-09.json").read_bytes()
    companion_bytes = (FIXTURES / "companion-2026-12-09.html").read_bytes()
    review_bytes = (FIXTURES / "wordle-review-2001.html").read_bytes()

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
    }


def _client(
    *, fail_connection_attempts: int = 0, fail_wordle_attempts: int = 0
) -> tuple[httpx.AsyncClient, list[str]]:
    """Client whose per-game first fetches fail with 500 for the given
    number of requests, then serve the recorded fixtures. The Connections
    puzzle fetch and the Wordle svc fetch are the games' entry points."""
    routes = _recorded_routes()
    puzzle_url = scraper.puzzle_url(PUZZLE_DATE)
    wordle_entry_urls = {
        wordle.wordle_puzzle_url(PUZZLE_DATE),
        wordle.wordle_review_url(WORDLE_REVIEW_NUMBER, PUZZLE_DATE),
    }
    requested: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        requested.append(url)
        body = routes.get(url)
        if body is None:
            return httpx.Response(404, content=b"not found")
        if url == puzzle_url and requested.count(url) <= fail_connection_attempts:
            return httpx.Response(500, content=b"server error")
        if url in wordle_entry_urls and requested.count(url) <= fail_wordle_attempts:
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

    # Per-game summary: both games succeeded (Wordle never needed a retry).
    assert set(results) == {"connections", "wordle"}
    assert results["connections"] is not None and results["connections"].date == PUZZLE_DATE
    assert results["wordle"] is not None and results["wordle"].date == PUZZLE_DATE
    # Two failed Connections attempts (sleeps 60 s, 120 s), third succeeds.
    assert recorded_delays == [60, 120]
    assert alerts.alerts == []

    # One ScrapeRun row PER GAME, each with its own game.
    runs = await _scrape_runs(session_factory)
    assert len(runs) == 2
    connections_run = await _run_for(session_factory, "connections")
    wordle_run = await _run_for(session_factory, "wordle")
    assert connections_run.puzzle_date == "2026-12-09"
    assert connections_run.status == "success"
    assert connections_run.attempts == 3
    assert connections_run.error is None
    assert wordle_run.puzzle_date == "2026-12-09"
    assert wordle_run.status == "success"
    assert wordle_run.attempts == 1
    assert wordle_run.error is None
    for run in runs:
        assert run.started_at is not None and run.finished_at is not None
        assert run.finished_at >= run.started_at

    # Both games really persisted their puzzle (real SQLite).
    async with session_factory() as session:
        puzzle = (await session.execute(select(models.Puzzle))).scalar_one()
        assert puzzle.print_date == "2026-12-09"
        wordle_row = (await session.execute(select(models.WordlePuzzle))).scalar_one()
        assert wordle_row.print_date == "2026-12-09"
        assert wordle_row.solution == "ZILCH"
        assert wordle_row.puzzle_number == WORDLE_REVIEW_NUMBER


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

    # Per-game summary: both games failed.
    assert results == {"connections": None, "wordle": None}
    # Each game retried independently: backoff after each of the first 4
    # failures, no sleep after the last — twice (once per game).
    assert recorded_delays == [60, 120, 300, 600] * 2

    runs = await _scrape_runs(session_factory)
    assert len(runs) == 2
    for game in ("connections", "wordle"):
        run = await _run_for(session_factory, game)
        assert run.status == "failed"
        assert run.attempts == 5
        assert run.error is not None and "500" in run.error
        assert run.started_at is not None and run.finished_at is not None

    # Exactly one alert PER GAME, each naming its game, to ADMIN_EMAIL.
    assert len(alerts.alerts) == 2
    subjects = {subject for _, subject, _ in alerts.alerts}
    assert len(subjects) == 2
    for to, subject, text in alerts.alerts:
        assert to == "admin@example.com"
        assert "2026-12-09" in subject
        assert ("connections" in subject) != ("wordle" in subject)
        assert "500" in text

    # No puzzle data written by the failed runs.
    async with session_factory() as session:
        for model in (
            models.Puzzle, models.Category, models.Word, models.HintWord,
            models.Image, models.WordlePuzzle,
        ):
            count = (await session.execute(select(func.count()).select_from(model))).scalar_one()
            assert count == 0, f"{model.__tablename__} must stay empty after failures"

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

    # Connections succeeded; Wordle failed.
    assert results["connections"] is not None
    assert results["connections"].date == PUZZLE_DATE
    assert results["wordle"] is None

    connections_run = await _run_for(session_factory, "connections")
    wordle_run = await _run_for(session_factory, "wordle")
    assert connections_run.status == "success"
    assert wordle_run.status == "failed"
    assert wordle_run.error is not None and "500" in wordle_run.error

    # Exactly one alert, naming Wordle — not Connections.
    assert len(alerts.alerts) == 1
    to, subject, text = alerts.alerts[0]
    assert to == "admin@example.com"
    assert "wordle" in subject
    assert "connections" not in subject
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

    connections_run = await _run_for(session_factory, "connections")
    wordle_run = await _run_for(session_factory, "wordle")
    assert connections_run.status == "failed"
    assert wordle_run.status == "success"

    # Exactly one alert, naming Connections — not Wordle.
    assert len(alerts.alerts) == 1
    to, subject, text = alerts.alerts[0]
    assert to == "admin@example.com"
    assert "connections" in subject
    assert "wordle" not in subject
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
    assert set(results) == {"connections", "wordle"}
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
    assert results == {"connections": None, "wordle": None}

    runs = await _scrape_runs(session_factory)
    assert len(runs) == 2
    for run in runs:
        assert run.status == "failed"
