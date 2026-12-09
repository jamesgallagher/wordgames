"""Daily-job retry/backoff/alert tests (Stage A3).

The "fake scraper" is the HTTP boundary: an ``httpx.MockTransport`` that
fails the puzzle fetch, then serves the recorded Stage A2 fixtures — so the
*real* ``scraper.scrape_date`` runs against the *real* temp SQLite from
conftest. Sleep and the mail sender are injected seams; nothing of ours is
mocked (AGENTS.md test rules). No live network.
"""

from datetime import date
from pathlib import Path

import httpx
from sqlalchemy import func, select

from app import http as http_module
from app import models
from app.jobs import run_daily_scrape
from app.mailer import create_mailer

FIXTURES = Path(__file__).parent / "fixtures"
PUZZLE_DATE = date(2026, 12, 9)


def _recorded_routes():
    puzzle_bytes = (FIXTURES / "connections-2026-12-09.json").read_bytes()
    companion_bytes = (FIXTURES / "companion-2026-12-09.html").read_bytes()
    from app import scraper

    artwork_url = scraper.parse_companion(companion_bytes.decode("utf-8")).artwork_url
    return {
        scraper.puzzle_url(PUZZLE_DATE): puzzle_bytes,
        scraper.companion_url(PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE)): companion_bytes,
        artwork_url: b"\xff\xd8\xff\xe0\x00\x10JFIF\xff\xd9",  # tiny JPEG payload
    }


def _client(fail_puzzle_attempts: int) -> tuple[httpx.AsyncClient, list[str]]:
    """Client whose puzzle-JSON fetch fails with 500 for the first
    ``fail_puzzle_attempts`` requests, then serves the recorded fixtures."""
    from app import scraper

    routes = _recorded_routes()
    puzzle_url = scraper.puzzle_url(PUZZLE_DATE)
    requested: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        requested.append(url)
        body = routes.get(url)
        if body is None:
            return httpx.Response(404, content=b"not found")
        if url == puzzle_url and requested.count(url) <= fail_puzzle_attempts:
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


async def _scrape_runs(session_factory):
    async with session_factory() as session:
        return list(
            (await session.execute(select(models.ScrapeRun))).scalars().all()
        )


async def test_retry_then_success_logs_scrape_run_and_delays(session_factory, make_settings, tmp_path):
    settings = make_settings(images_dir=str(tmp_path / "images"), admin_email="admin@example.com")
    client, _ = _client(fail_puzzle_attempts=2)
    alerts = AlertRecorder()
    recorded_delays: list[float] = []

    async def fake_sleep(seconds):
        recorded_delays.append(seconds)

    result = await run_daily_scrape(
        session_factory,
        client,
        alerts,
        settings,
        date=PUZZLE_DATE,
        sleep=fake_sleep,
    )

    # Two failed attempts (sleeps 60 s, 120 s), third succeeds.
    assert result is not None and result.date == PUZZLE_DATE
    assert recorded_delays == [60, 120]
    assert alerts.alerts == []

    runs = await _scrape_runs(session_factory)
    assert len(runs) == 1
    run = runs[0]
    assert run.puzzle_date == "2026-12-09"
    assert run.status == "success"
    assert run.attempts == 3
    assert run.error is None
    assert run.started_at is not None and run.finished_at is not None
    assert run.finished_at >= run.started_at

    # The successful attempt really persisted the puzzle (real SQLite).
    async with session_factory() as session:
        puzzle = (await session.execute(select(models.Puzzle))).scalar_one()
        assert puzzle.print_date == "2026-12-09"


async def test_final_failure_logs_scrape_run_and_sends_exactly_one_alert(
    session_factory, make_settings, tmp_path
):
    settings = make_settings(
        images_dir=str(tmp_path / "images"),
        admin_email="admin@example.com",
        scrape_max_attempts=5,
        scrape_retry_delays=(60, 120, 300, 600),
    )
    client, _ = _client(fail_puzzle_attempts=99)  # every attempt fails
    alerts = AlertRecorder()
    recorded_delays: list[float] = []

    async def fake_sleep(seconds):
        recorded_delays.append(seconds)

    result = await run_daily_scrape(
        session_factory,
        client,
        alerts,
        settings,
        date=PUZZLE_DATE,
        sleep=fake_sleep,
    )

    assert result is None
    # Backoff after each of the first 4 failures; no sleep after the last.
    assert recorded_delays == [60, 120, 300, 600]

    runs = await _scrape_runs(session_factory)
    assert len(runs) == 1
    run = runs[0]
    assert run.status == "failed"
    assert run.attempts == 5
    assert run.error is not None and "500" in run.error
    assert run.started_at is not None and run.finished_at is not None

    # Exactly one alert, to ADMIN_EMAIL.
    assert len(alerts.alerts) == 1
    to, subject, text = alerts.alerts[0]
    assert to == "admin@example.com"
    assert "2026-12-09" in subject
    assert "500" in text

    # No puzzle data written by the failed runs.
    async with session_factory() as session:
        for model in (models.Puzzle, models.Category, models.Word, models.HintWord, models.Image):
            count = (await session.execute(select(func.count()).select_from(model))).scalar_one()
            assert count == 0, f"{model.__tablename__} must stay empty after failures"

    # No stray database file outside the temp one (cwd is server/ under pytest).
    assert not Path("wordgames.db").exists()


async def test_alert_failure_does_not_raise(session_factory, make_settings, tmp_path):
    """A broken mailer must not crash the job after a final failure."""
    settings = make_settings(images_dir=str(tmp_path / "images"), admin_email="admin@example.com")
    client, _ = _client(fail_puzzle_attempts=99)

    class BrokenMailer:
        async def send_alert(self, to, subject, text):
            raise ConnectionError("relay down")

    async def no_sleep(seconds):
        pass

    result = await run_daily_scrape(
        session_factory, client, BrokenMailer(), settings, date=PUZZLE_DATE, sleep=no_sleep
    )
    assert result is None  # job completed, logged the failure, survived the broken mailer

    runs = await _scrape_runs(session_factory)
    assert runs[0].status == "failed"