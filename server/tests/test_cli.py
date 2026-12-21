"""``python -m app.cli scrape --all`` tests (card DEPLOY-1).

The CLI is the deploy pipeline's manual scrape: it must run the REAL game
pipelines against a REAL temp SQLite database and report, per game, whether
the day is actually served. Following AGENTS.md D26, the only mocked boundary
is the source HTTP layer — an ``httpx.MockTransport`` serving the recorded
Stage A2/W1a/S1/S2 fixtures (the same helpers ``test_jobs_retry`` uses), plus a
fake clock for the day and a capturing mailer. Parsers, SQLite storage, the
strands fallback and the game rules are all real; no test reaches the live
network.

``main()`` is synchronous (it drives ``asyncio.run`` itself), so these tests
are synchronous too — nesting an ``asyncio.run`` inside a running event loop
would fail. Post-run database assertions read the real temp SQLite file
directly (``sqlite3``), which is exactly what the container would see.

Retry policy: the tests pin ``SCRAPE_MAX_ATTEMPTS=1`` so a failing game fails
on its first attempt and the retry ``sleep`` seam is never reached — the
failure-path tests stay fast without injecting a fake sleep.
"""

from __future__ import annotations

import asyncio
import sqlite3
from datetime import datetime, timezone

from app import cli, db, models
from test_jobs_retry import AlertRecorder, PUZZLE_DATE, _client

# Melbourne 2026-12-09 10:30 AEDT → puzzle day 2026-12-09 (the 3 AM roll).
def _clock_puzzle_date() -> datetime:
    return datetime(2026, 12, 8, 23, 30, tzinfo=timezone.utc)


# Melbourne 2026-12-10 10:30 AEDT → puzzle day 2026-12-10 (a day with NO
# recorded fixtures). Used to prove ``--date`` pins the day independently of
# the clock.
def _clock_next_day() -> datetime:
    return datetime(2026, 12, 9, 23, 30, tzinfo=timezone.utc)


def _db_path(tmp_path):
    return tmp_path / "wordgames-cli.db"


def _setup_env(monkeypatch, tmp_path) -> None:
    """Point the CLI at a real temp SQLite file and a fast retry policy.

    ``get_settings()`` reads these at call time, exactly as it would in the
    container; the database is a real temp file (never the dev default path).
    """
    monkeypatch.setenv("DATABASE_URL", f"sqlite+aiosqlite:///{_db_path(tmp_path)}")
    monkeypatch.setenv("JWT_SECRET", "test-cli-signing-secret-32-characters")
    monkeypatch.setenv("DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("IMAGES_DIR", str(tmp_path / "images"))
    monkeypatch.setenv("RELEASES_DIR", str(tmp_path / "releases"))
    monkeypatch.setenv("ADMIN_EMAIL", "admin@example.com")
    # One attempt per game: a failing game fails on its first attempt, so the
    # retry backoff sleep is never reached and the tests stay fast.
    monkeypatch.setenv("SCRAPE_MAX_ATTEMPTS", "1")


def _client_factory(**fail_attempts):
    """A ``client_factory`` seam returning a MockTransport client (the source
    HTTP boundary) with the given per-game entry fetches failing."""

    def factory():
        client, _requested = _client(**fail_attempts)
        return client

    return factory


def _query(tmp_path, sql, params=()):
    with sqlite3.connect(_db_path(tmp_path)) as conn:
        return conn.execute(sql, params).fetchall()


def _count(tmp_path, table, column, value):
    return _query(
        tmp_path,
        f"SELECT COUNT(*) FROM {table} WHERE {column} = ?",
        (value,),
    )[0][0]


def _seed_leaderboard(tmp_path, day):
    """Create the schema and seed one leaderboard row for *day* (the real
    models/SQLite, via an init_db + commit before the CLI runs)."""

    async def _seed():
        engine = db.make_engine(f"sqlite+aiosqlite:///{_db_path(tmp_path)}")
        try:
            await db.init_db(engine)
            factory = db.make_session_factory(engine)
            async with factory() as session:
                session.add(
                    models.LeaderboardEntry(
                        puzzle_date=day,
                        game="connections",
                        player_id="player-old-0001",
                        name="Alex",
                        stars=3,
                        solved=True,
                        seconds=100,
                    )
                )
                await session.commit()
        finally:
            await engine.dispose()

    asyncio.run(_seed())


# --- exit 0: every game served --------------------------------------------------


def test_all_games_success_exits_zero(monkeypatch, tmp_path, capsys):
    _setup_env(monkeypatch, tmp_path)
    alerts = AlertRecorder()

    code = cli.main(
        ["scrape", "--all"],
        client_factory=_client_factory(),
        mailer_factory=lambda settings: alerts,
        clock=_clock_puzzle_date,
    )

    assert code == 0
    out = capsys.readouterr().out
    assert "connections: succeeded" in out
    assert "wordle: succeeded" in out
    assert "strands: succeeded" in out
    assert "sudoku: succeeded" in out
    # Real SQLite: one row per game for the day (sudoku: three, one per
    # difficulty).
    day = PUZZLE_DATE.isoformat()
    assert _count(tmp_path, "puzzles", "print_date", day) == 1
    assert _count(tmp_path, "wordle_puzzles", "print_date", day) == 1
    assert _count(tmp_path, "strands_puzzles", "puzzle_date", day) == 1
    assert _count(tmp_path, "sudoku_puzzles", "puzzle_date", day) == 3


def test_strands_failure_with_fallback_serves_exits_zero(monkeypatch, tmp_path, capsys):
    """Strands' scrape fails but the theme-bank fallback (D43 §6) serves the
    day, so the day is still served and the exit code is 0. The summary line
    distinguishes this from a plain success."""
    _setup_env(monkeypatch, tmp_path)
    alerts = AlertRecorder()

    code = cli.main(
        ["scrape", "--all"],
        client_factory=_client_factory(fail_strands_attempts=99),
        mailer_factory=lambda settings: alerts,
        clock=_clock_puzzle_date,
    )

    assert code == 0
    out = capsys.readouterr().out
    assert "connections: succeeded" in out
    assert "wordle: succeeded" in out
    assert "strands: failed-but-fallback-served" in out
    # The strands row was GENERATED by the fallback (fresh DB → the fallback
    # imports the seed bank first, S2 review N1), not scraped.
    day = PUZZLE_DATE.isoformat()
    rows = _query(
        tmp_path,
        "SELECT source FROM strands_puzzles WHERE puzzle_date = ?",
        (day,),
    )
    assert len(rows) == 1
    assert rows[0][0] == "generated"
    # Connections + Wordle still scraped normally.
    assert _count(tmp_path, "puzzles", "print_date", day) == 1
    assert _count(tmp_path, "wordle_puzzles", "print_date", day) == 1


# --- exit 1: a game with no fallback is missing ---------------------------------


def test_game_without_fallback_failure_exits_one(monkeypatch, tmp_path, capsys):
    """Connections has no fallback: when its scrape fails the day is missing
    for that game, so the exit code is 1 even though the other games serve."""
    _setup_env(monkeypatch, tmp_path)
    alerts = AlertRecorder()

    code = cli.main(
        ["scrape", "--all"],
        client_factory=_client_factory(fail_connection_attempts=99),
        mailer_factory=lambda settings: alerts,
        clock=_clock_puzzle_date,
    )

    assert code == 1
    out = capsys.readouterr().out
    assert "connections: failed" in out
    assert "wordle: succeeded" in out
    assert "strands: succeeded" in out
    day = PUZZLE_DATE.isoformat()
    assert _count(tmp_path, "puzzles", "print_date", day) == 0
    assert _count(tmp_path, "wordle_puzzles", "print_date", day) == 1
    assert _count(tmp_path, "strands_puzzles", "puzzle_date", day) == 1


def test_sudoku_failure_exits_one(monkeypatch, tmp_path, capsys):
    """Sudoku has no fallback (card S1): when its scrape fails the day is
    missing for that game, so the row check reports ``sudoku: failed`` and
    the exit code is 1 even though the other games serve."""
    _setup_env(monkeypatch, tmp_path)
    alerts = AlertRecorder()

    code = cli.main(
        ["scrape", "--all"],
        client_factory=_client_factory(fail_sudoku_attempts=99),
        mailer_factory=lambda settings: alerts,
        clock=_clock_puzzle_date,
    )

    assert code == 1
    out = capsys.readouterr().out
    assert "sudoku: failed" in out
    assert "connections: succeeded" in out
    assert "wordle: succeeded" in out
    assert "strands: succeeded" in out
    day = PUZZLE_DATE.isoformat()
    assert _count(tmp_path, "sudoku_puzzles", "puzzle_date", day) == 0
    assert _count(tmp_path, "puzzles", "print_date", day) == 1
    assert _count(tmp_path, "wordle_puzzles", "print_date", day) == 1
    assert _count(tmp_path, "strands_puzzles", "puzzle_date", day) == 1


# --- --date pins the day ---------------------------------------------------------


def test_date_pins_the_day_independent_of_the_clock(monkeypatch, tmp_path):
    """``--date`` wins over the clock: a clock resolving to 2026-12-10 (a day
    with no fixtures) must not matter when --date pins 2026-12-09."""
    _setup_env(monkeypatch, tmp_path)
    alerts = AlertRecorder()

    code = cli.main(
        ["scrape", "--all", "--date", PUZZLE_DATE.isoformat()],
        client_factory=_client_factory(),
        mailer_factory=lambda settings: alerts,
        clock=_clock_next_day,  # would resolve to 2026-12-10 (no fixtures)
    )

    assert code == 0
    # The ScrapeRun rows are for the PINNED day, not the clock's day.
    runs = _query(
        tmp_path,
        "SELECT DISTINCT puzzle_date FROM scrape_runs",
    )
    assert {r[0] for r in runs} == {PUZZLE_DATE.isoformat()}
    assert _count(tmp_path, "puzzles", "print_date", PUZZLE_DATE.isoformat()) == 1


# --- exit 2: usage errors --------------------------------------------------------


def test_missing_all_exits_two(monkeypatch, tmp_path):
    _setup_env(monkeypatch, tmp_path)
    code = cli.main(
        ["scrape"],
        client_factory=_client_factory(),
        mailer_factory=lambda settings: AlertRecorder(),
        clock=_clock_puzzle_date,
    )
    assert code == 2


def test_malformed_date_exits_two(monkeypatch, tmp_path):
    _setup_env(monkeypatch, tmp_path)
    code = cli.main(
        ["scrape", "--all", "--date", "not-a-date"],
        client_factory=_client_factory(),
        mailer_factory=lambda settings: AlertRecorder(),
        clock=_clock_puzzle_date,
    )
    assert code == 2


# --- the manual run does NOT wipe older leaderboard days -------------------------


def test_manual_run_does_not_wipe_older_leaderboard_rows(monkeypatch, tmp_path):
    """A deploy-time scrape passes the day EXPLICITLY, so the scheduled run's
    older-leaderboard wipe (which only happens when ``date is None``) must not
    fire: a pre-existing older day survives the manual run."""
    _setup_env(monkeypatch, tmp_path)
    _seed_leaderboard(tmp_path, "2026-12-08")
    alerts = AlertRecorder()

    code = cli.main(
        ["scrape", "--all", "--date", PUZZLE_DATE.isoformat()],
        client_factory=_client_factory(),
        mailer_factory=lambda settings: alerts,
        clock=_clock_puzzle_date,
    )

    assert code == 0
    dates = {r[0] for r in _query(tmp_path, "SELECT DISTINCT puzzle_date FROM leaderboard_entries")}
    assert "2026-12-08" in dates, "a manual scrape must not wipe older leaderboard days"