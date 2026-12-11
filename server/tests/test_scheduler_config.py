"""Scheduler config tests (Stage A3): cron 03:00 in the puzzle timezone.

Assertions inspect the trigger's *fields* and timezone object — never a
fixed UTC offset — so the schedule stays DST-safe (AGENTS.md: zone-based).

The lifespan tests inject an **inert** scheduler stub and a MockTransport
client, and spy on the job callback: a test can never fire the 03:00 scrape
nor make a live NYT request (AGENTS.md no-live-network rule).
"""

from zoneinfo import ZoneInfo

import httpx

from app import http as http_module, jobs
from app.main import create_app

# APScheduler validates kwargs against the job signature at registration;
# these tests only inspect the trigger, so the values are placeholders.
_JOB_KWARGS = {"session_factory": None, "client": None, "mailer": None, "settings": None}


class InertScheduler:
    """Scheduler stub: records start/stop, runs no jobs."""

    def __init__(self) -> None:
        self.starts = 0
        self.stops = 0
        self.running = False

    def start(self) -> None:
        self.starts += 1
        self.running = True

    def shutdown(self, wait: bool = False) -> None:
        self.stops += 1
        self.running = False


def _make_client_factory():
    """Client factory over MockTransport; records any request (must stay empty)."""
    requested: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        requested.append(str(request.url))
        return httpx.Response(500, content=b"a test must never reach out")

    holder: dict[str, httpx.AsyncClient] = {}

    def factory() -> httpx.AsyncClient:
        client = http_module.make_client(transport=httpx.MockTransport(handler))
        holder["client"] = client
        return client

    return factory, requested, holder


def _hour_minute(trigger):
    fields = {field.name: field for field in trigger.fields}
    hour = fields["hour"].expressions[0]
    minute = fields["minute"].expressions[0]
    return hour.first, hour.last, minute.first, minute.last


def test_build_scheduler_cron_is_three_am_in_puzzle_timezone(make_settings):
    settings = make_settings(puzzle_timezone="Australia/Melbourne")
    scheduler = jobs.build_scheduler(settings, job_kwargs=_JOB_KWARGS)  # not started
    job = scheduler.get_jobs()[0]
    assert job.id == "daily-scrape"
    assert job.func is jobs.run_daily_scrape

    trigger = job.trigger
    # 03:00 exactly, as single-value cron fields.
    assert _hour_minute(trigger) == (3, 3, 0, 0)
    # Zone-based, never a fixed offset: the trigger carries the IANA zone.
    assert isinstance(trigger.timezone, ZoneInfo)
    assert str(trigger.timezone) == "Australia/Melbourne"
    # The scheduler itself runs in the same zone.
    assert str(scheduler.timezone) == "Australia/Melbourne"


def test_build_scheduler_honours_custom_puzzle_timezone(make_settings):
    settings = make_settings(puzzle_timezone="UTC")
    scheduler = jobs.build_scheduler(settings, job_kwargs=_JOB_KWARGS)
    trigger = scheduler.get_jobs()[0].trigger
    assert _hour_minute(trigger) == (3, 3, 0, 0)
    assert isinstance(trigger.timezone, ZoneInfo)
    assert str(trigger.timezone) == "UTC"


async def test_lifespan_does_not_start_scheduler_when_disabled(tmp_path, monkeypatch):
    """Default (scheduler_enabled=false): create_app() must not start anything."""
    monkeypatch.delenv("SCHEDULER_ENABLED", raising=False)
    monkeypatch.setenv("DATABASE_URL", f"sqlite+aiosqlite:///{tmp_path / 'wg.db'}")
    # Required at startup (config._jwt_secret); this test exercises the scheduler.
    monkeypatch.setenv("JWT_SECRET", "test-scheduler-signing-secret-32-characters")

    invocations: list[dict] = []

    async def spy(*args, **kwargs):  # pragma: no cover — must never run
        invocations.append(kwargs)

    monkeypatch.setattr(jobs, "run_daily_scrape", spy)
    client_factory, requested, holder = _make_client_factory()

    app = create_app(client_factory=client_factory)
    async with app.router.lifespan_context(app):
        assert app.state.scheduler is None  # no scheduler object, no background job

    assert invocations == []
    assert requested == []  # no outbound request was ever attempted
    assert holder["client"].is_closed


async def test_lifespan_starts_inert_scheduler_and_never_runs_job(tmp_path, monkeypatch):
    """Enabled: an injected inert scheduler starts/stops; its job never fires.

    The real ``build_scheduler`` cron trigger is covered by the tests above;
    here the seam proves the lifespan wires the scheduler and client, and that
    no job callback runs during a test (no live NYT request possible).
    """
    monkeypatch.setenv("SCHEDULER_ENABLED", "true")
    monkeypatch.setenv("DATABASE_URL", f"sqlite+aiosqlite:///{tmp_path / 'wg.db'}")
    # Required at startup (config._jwt_secret); this test exercises the scheduler.
    monkeypatch.setenv("JWT_SECRET", "test-scheduler-signing-secret-32-characters")

    invocations: list[dict] = []

    async def spy(*args, **kwargs):  # pragma: no cover — must never run
        invocations.append(kwargs)

    monkeypatch.setattr(jobs, "run_daily_scrape", spy)
    client_factory, requested, holder = _make_client_factory()
    created: dict[str, object] = {}

    def scheduler_factory(settings, job_kwargs):
        scheduler = InertScheduler()
        created["scheduler"] = scheduler
        created["settings"] = settings
        created["job_kwargs"] = job_kwargs
        return scheduler

    app = create_app(client_factory=client_factory, scheduler_factory=scheduler_factory)
    async with app.router.lifespan_context(app):
        scheduler = app.state.scheduler
        assert scheduler is created["scheduler"]
        # Started exactly once and currently "running".
        assert scheduler.starts == 1
        assert scheduler.running
        # Wired with the injected client and app DB session factory.
        assert created["job_kwargs"]["client"] is holder["client"]
        assert created["job_kwargs"]["session_factory"] is app.state.session_factory
        # The job callback never ran.
        assert invocations == []
        assert requested == []

    # Stopped exactly once, client closed, still no job and no request.
    assert scheduler.stops == 1
    assert not scheduler.running
    assert holder["client"].is_closed
    assert invocations == []
    assert requested == []



def test_build_scheduler_uses_the_scrape_hour(make_settings):
    """D35: the cron fires at SCRAPE_HOUR, the hour the puzzle day rolls."""
    settings = make_settings(scrape_hour=5)
    scheduler = jobs.build_scheduler(settings, job_kwargs=_JOB_KWARGS)
    trigger = scheduler.get_jobs()[0].trigger
    assert _hour_minute(trigger) == (5, 5, 0, 0)
