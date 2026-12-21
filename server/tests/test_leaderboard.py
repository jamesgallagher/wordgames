"""Family Leaderboard (D35): ranking, the API, the daily roll and the wipe.

Real app over a temp SQLite DB; only the clock is injected.
"""

from __future__ import annotations

from datetime import date, datetime, timezone
from types import SimpleNamespace

import httpx
import pytest
from sqlalchemy import select

from app import leaderboard, models
from app.leaderboard import Row, ranked
from app.main import create_app

# 2026-12-09 10:30 AEDT.
MORNING = datetime(2026, 12, 8, 23, 30, tzinfo=timezone.utc)
# 2026-12-10 02:30 AEDT — before the 03:00 roll, still the 9th's puzzle day.
BEFORE_ROLL = datetime(2026, 12, 9, 15, 30, tzinfo=timezone.utc)
# 2026-12-10 03:00 AEDT — the 10th's puzzle day has started.
AFTER_ROLL = datetime(2026, 12, 9, 16, 0, tzinfo=timezone.utc)

ALEX = "player-alex-0001"
SAM = "player-sam-00002"
JORDAN = "player-jordan-03"
RILEY = "player-riley-004"


@pytest.fixture
async def board_env(tmp_path, monkeypatch, make_settings):
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'leaderboard.db'}"
    monkeypatch.setenv("DATABASE_URL", db_url)
    settings = make_settings(database_url=db_url)
    now = SimpleNamespace(value=MORNING)
    app = create_app(settings_factory=lambda: settings, clock_factory=lambda: now.value)
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://testserver"
        ) as client:
            yield SimpleNamespace(client=client, state=app.state, now=now)


def _result(player=ALEX, name="Alex", stars=5, solved=True, seconds=300, **extra):
    body = {"player_id": player, "name": name, "stars": stars, "solved": solved, "seconds": seconds}
    body.update(extra)  # W1b: e.g. game="wordle"
    return body


async def _post(env, day="2026-12-09", **kwargs):
    return await env.client.post(f"/api/leaderboard/{day}", json=_result(**kwargs))


# --- ranking ----------------------------------------------------------------------


def test_stars_rank_first_then_time():
    """The request's example: 5 stars in 5 minutes beats 4 stars in 2 minutes."""
    rows = [
        Row("Sam", 4, True, 120, SAM, 1),
        Row("Alex", 5, True, 300, ALEX, 2),
    ]
    assert [e["name"] for e in ranked(rows)] == ["Alex", "Sam"]


def test_equal_stars_faster_time_wins():
    rows = [
        Row("Alex", 4, True, 300, ALEX, 1),
        Row("Sam", 4, True, 200, SAM, 2),
    ]
    assert [e["name"] for e in ranked(rows)] == ["Sam", "Alex"]


def test_players_who_did_not_solve_come_last_fastest_first():
    rows = [
        Row("Jordan", 0, False, 100, JORDAN, 1),
        Row("Riley", 0, False, 50, RILEY, 2),
        Row("Alex", 1, True, 900, ALEX, 3),
    ]
    assert [e["name"] for e in ranked(rows)] == ["Alex", "Riley", "Jordan"]


def test_exact_ties_share_a_rank():
    rows = [
        Row("Alex", 5, True, 100, ALEX, 1),
        Row("Sam", 5, True, 100, SAM, 2),
        Row("Jordan", 4, True, 100, JORDAN, 3),
    ]
    assert [e["rank"] for e in ranked(rows)] == [1, 1, 3]


def test_is_you_marks_only_the_asking_player():
    rows = [Row("Alex", 5, True, 100, ALEX, 1), Row("Sam", 5, True, 90, SAM, 2)]
    assert [e["is_you"] for e in ranked(rows, ALEX)] == [False, True]
    assert [e["is_you"] for e in ranked(rows)] == [False, False]


@pytest.mark.parametrize(
    "raw,clean",
    [("  Alex  ", "Alex"), ("Sam\u0000\u0007", "Sam"), ("Jo   Riley", "Jo Riley"), ("", None), ("x" * 21, None)],
)
def test_clean_name(raw, clean):
    assert leaderboard.clean_name(raw) == clean


# --- API --------------------------------------------------------------------------


async def test_empty_board_has_title_and_date(board_env):
    response = await board_env.client.get("/api/leaderboard/today")
    assert response.status_code == 200
    assert response.json() == {"date": "2026-12-09", "title": "Family Leaderboard", "entries": []}


async def test_submit_returns_the_ranked_board(board_env):
    await _post(board_env, player=SAM, name="Sam", stars=4, seconds=120)
    response = await _post(board_env, player=ALEX, name="Alex", stars=5, seconds=300)
    assert response.status_code == 200
    entries = response.json()["entries"]
    assert [(e["rank"], e["name"], e["stars"], e["seconds"], e["is_you"]) for e in entries] == [
        (1, "Alex", 5, 300, True),
        (2, "Sam", 4, 120, False),
    ]


async def test_player_id_is_never_returned(board_env):
    await _post(board_env)
    body = (await board_env.client.get(f"/api/leaderboard/today?player={ALEX}")).text
    assert ALEX not in body
    assert '"is_you":true' in body


async def test_first_result_stands(board_env):
    await _post(board_env, stars=3, seconds=400)
    again = await _post(board_env, stars=5, seconds=10)
    assert again.status_code == 200
    [entry] = again.json()["entries"]
    assert (entry["stars"], entry["seconds"]) == (3, 400)


async def test_a_loss_is_listed_below_solvers(board_env):
    await _post(board_env, player=SAM, name="Sam", stars=0, solved=False, seconds=60)
    await _post(board_env, player=ALEX, name="Alex", stars=1, seconds=999)
    entries = (await board_env.client.get("/api/leaderboard/today")).json()["entries"]
    assert [(e["name"], e["solved"]) for e in entries] == [("Alex", True), ("Sam", False)]


@pytest.mark.parametrize(
    "overrides",
    [
        {"stars": 6},
        {"stars": 0},  # a solved game always keeps at least one star
        {"stars": 2, "solved": False},
        {"seconds": -1},
        {"seconds": 24 * 60 * 60 + 1},
        {"name": "   "},
        {"name": "x" * 21},
        {"player": "short"},
        {"player": "has spaces in it"},
    ],
)
async def test_impossible_results_are_refused(board_env, overrides):
    response = await _post(board_env, **overrides)
    assert response.status_code == 422
    assert (await board_env.client.get("/api/leaderboard/today")).json()["entries"] == []


async def test_strings_are_not_coerced_to_numbers(board_env):
    body = _result()
    body["stars"] = "5"
    response = await board_env.client.post("/api/leaderboard/2026-12-09", json=body)
    assert response.status_code == 422


async def test_only_the_current_day_accepts_results(board_env):
    assert (await _post(board_env, day="2026-12-08")).status_code == 409
    assert (await _post(board_env, day="2026-12-10")).status_code == 409
    assert (await _post(board_env, day="2026-13-01")).status_code == 422


async def test_board_rolls_over_at_the_scrape_hour(board_env):
    await _post(board_env)
    # Just after midnight it is still the 9th's puzzle day: same board.
    board_env.now.value = BEFORE_ROLL
    today = (await board_env.client.get("/api/leaderboard/today")).json()
    assert today["date"] == "2026-12-09"
    assert len(today["entries"]) == 1
    # 03:00: a new day and an empty board; the 9th no longer takes results.
    board_env.now.value = AFTER_ROLL
    today = (await board_env.client.get("/api/leaderboard/today")).json()
    assert today == {"date": "2026-12-10", "title": "Family Leaderboard", "entries": []}
    assert (await _post(board_env, day="2026-12-09")).status_code == 409
    assert (await _post(board_env, day="2026-12-10")).status_code == 200


async def test_games_registry_reports_the_roll_hour(board_env):
    body = (await board_env.client.get("/api/games")).json()
    assert body["day_roll_hour"] == 3


async def test_wipe_before_deletes_only_older_days(board_env):
    await _post(board_env)
    board_env.now.value = AFTER_ROLL
    await _post(board_env, day="2026-12-10", player=SAM, name="Sam")
    deleted = await leaderboard.wipe_before(board_env.state.session_factory, date(2026, 12, 10))
    assert deleted == 1
    entries = (await board_env.client.get("/api/leaderboard/today")).json()["entries"]
    assert [e["name"] for e in entries] == ["Sam"]


# --- per-game boards (W1b) ------------------------------------------------------------


async def test_board_and_submit_are_per_game(session_factory):
    """``board``/``submit`` filter and key on (date, game): a Wordle result
    never touches the Connections board and vice versa."""
    async with session_factory() as session:
        await leaderboard.submit(
            session, "2026-12-09", "connections", ALEX, "Alex", 5, True, 300
        )
        await leaderboard.submit(
            session, "2026-12-09", "wordle", ALEX, "Alex", 3, True, 120
        )
        con = await leaderboard.board(session, "2026-12-09", "connections", ALEX)
        wor = await leaderboard.board(session, "2026-12-09", "wordle", ALEX)
        other_day = await leaderboard.board(session, "2026-12-10", "connections", ALEX)

    assert con["date"] == "2026-12-09"
    assert [(e["name"], e["stars"], e["seconds"], e["is_you"]) for e in con["entries"]] == [
        ("Alex", 5, 300, True)
    ]
    assert [(e["name"], e["stars"], e["seconds"], e["is_you"]) for e in wor["entries"]] == [
        ("Alex", 3, 120, True)
    ]
    assert other_day["entries"] == []


async def test_first_result_stands_per_date_and_game(session_factory):
    """The dup-check is keyed on (date, game): a repeat for the SAME game
    changes nothing, but the same player may still post their first result
    for a DIFFERENT game on the same day."""
    async with session_factory() as session:
        await leaderboard.submit(
            session, "2026-12-09", "wordle", ALEX, "Alex", 3, True, 400
        )
        # Repeat for wordle: first result stands.
        await leaderboard.submit(
            session, "2026-12-09", "wordle", ALEX, "Alex", 5, True, 10
        )
        # Same player, same day, different game: accepted.
        await leaderboard.submit(
            session, "2026-12-09", "connections", ALEX, "Alex", 5, True, 300
        )
        wor = await leaderboard.board(session, "2026-12-09", "wordle", ALEX)
        con = await leaderboard.board(session, "2026-12-09", "connections", ALEX)

    assert [(e["stars"], e["seconds"]) for e in wor["entries"]] == [(3, 400)]
    assert [(e["stars"], e["seconds"]) for e in con["entries"]] == [(5, 300)]


async def test_api_game_defaults_to_connections_and_validates(board_env):
    """W1b API contract: absent ``game`` → connections (deployed 0.2.0 path);
    unknown ``game`` → 422; known ``game`` → that board."""
    await _post(board_env, stars=4, seconds=120)  # no game → connections
    await _post(board_env, player=SAM, name="Sam", stars=3, seconds=100, game="wordle")

    con = (await board_env.client.get("/api/leaderboard/today")).json()
    assert [(e["name"], e["stars"]) for e in con["entries"]] == [("Alex", 4)]
    con_explicit = (await board_env.client.get("/api/leaderboard/today?game=connections")).json()
    assert con_explicit == con

    wor = (await board_env.client.get("/api/leaderboard/today?game=wordle")).json()
    assert [(e["name"], e["stars"]) for e in wor["entries"]] == [("Sam", 3)]

    assert (await board_env.client.get("/api/leaderboard/today?game=not-a-game")).status_code == 422
    assert (
        await board_env.client.post(
            "/api/leaderboard/2026-12-09", json=_result(game="not-a-game")
        )
    ).status_code == 422


async def test_unknown_game_is_422_even_on_a_closed_day(board_env):
    """Review cycle 2, finding 1 — the ordering CLASS: game validation must
    run BEFORE the closed-day check, so an unknown ``game`` is ALWAYS a 422;
    a stale day may never mask it with a 409."""
    # Closed (stale) day + unknown game → 422, not 409.
    assert (await _post(board_env, day="2026-12-08", game="not-a-game")).status_code == 422
    # Future day + unknown game → 422 as well (also "not today").
    assert (await _post(board_env, day="2026-12-10", game="not-a-game")).status_code == 422
    # Closed day + VALID game still → 409 (the day-closed state stands).
    assert (await _post(board_env, day="2026-12-08")).status_code == 409
    assert (await _post(board_env, day="2026-12-08", game="wordle")).status_code == 409
    # Current day + valid game still accepted; current day + unknown game → 422.
    assert (await _post(board_env, game="wordle")).status_code == 200
    assert (await _post(board_env, game="not-a-game")).status_code == 422
    # Nothing unknown-game was recorded: the accepted wordle result stands on
    # the wordle board; the connections board stays empty.
    wor = (await board_env.client.get("/api/leaderboard/today?game=wordle")).json()
    assert [(e["name"], e["stars"]) for e in wor["entries"]] == [("Alex", 5)]
    con = (await board_env.client.get("/api/leaderboard/today")).json()
    assert con["entries"] == []


# --- Sudoku leaderboard: single board + difficulty (card S2) ---------------------


def test_difficulty_tiebreaker_beats_time():
    """S2 §0: at equal stars the harder level ranks above the easier,
    'regardless how long they took'."""
    rows = [
        Row("Alex", 4, True, 100, ALEX, 1, "easy"),
        Row("Sam", 4, True, 900, SAM, 2, "hard"),
    ]
    assert [e["name"] for e in ranked(rows)] == ["Sam", "Alex"]


def test_stars_rank_above_difficulty():
    """Stars stay the primary sort key: a 5★ easy beats a 4★ hard."""
    rows = [
        Row("Alex", 5, True, 900, ALEX, 1, "easy"),
        Row("Sam", 4, True, 100, SAM, 2, "hard"),
    ]
    assert [e["name"] for e in ranked(rows)] == ["Alex", "Sam"]


def test_difficulty_order_is_hard_medium_easy():
    rows = [
        Row("Riley", 4, True, 100, RILEY, 1, "easy"),
        Row("Jordan", 4, True, 100, JORDAN, 2, "medium"),
        Row("Sam", 4, True, 100, SAM, 3, "hard"),
    ]
    assert [e["name"] for e in ranked(rows)] == ["Sam", "Jordan", "Riley"]


def test_sudoku_players_who_did_not_solve_come_last():
    rows = [
        Row("Sam", 4, True, 900, SAM, 1, "hard"),
        Row("Jordan", 0, False, 100, JORDAN, 2, None),
        Row("Alex", 1, True, 500, ALEX, 3, "easy"),
    ]
    assert [e["name"] for e in ranked(rows)] == ["Sam", "Alex", "Jordan"]


def test_time_still_breaks_ties_within_a_difficulty():
    rows = [
        Row("Sam", 4, True, 300, SAM, 1, "medium"),
        Row("Alex", 4, True, 120, ALEX, 2, "medium"),
    ]
    assert [e["name"] for e in ranked(rows)] == ["Alex", "Sam"]


def test_insertion_order_is_the_final_tiebreak():
    rows = [
        Row("Sam", 4, True, 100, SAM, 2, "easy"),
        Row("Alex", 4, True, 100, ALEX, 1, "easy"),
    ]
    assert [e["name"] for e in ranked(rows)] == ["Alex", "Sam"]


def test_exact_ties_within_a_difficulty_share_a_rank():
    rows = [
        Row("Alex", 4, True, 100, ALEX, 1, "medium"),
        Row("Sam", 4, True, 100, SAM, 2, "medium"),
        Row("Jordan", 3, True, 100, JORDAN, 3, "hard"),
    ]
    assert [e["rank"] for e in ranked(rows)] == [1, 1, 3]


def test_same_stars_different_difficulty_do_not_share_a_rank():
    """The harder entry strictly ranks above — they are not tied."""
    rows = [
        Row("Alex", 4, True, 300, ALEX, 1, "easy"),
        Row("Sam", 4, True, 300, SAM, 2, "hard"),
    ]
    assert [e["rank"] for e in ranked(rows)] == [1, 2]


def test_non_sudoku_rows_ignore_the_difficulty_tiebreaker():
    """NULL difficulty (every non-Sudoku game): the sort is exactly the
    pre-S2 key and the output tags difficulty as null."""
    rows = [
        Row("Sam", 4, True, 120, SAM, 1),
        Row("Alex", 5, True, 300, ALEX, 2),
        Row("Jordan", 0, False, 60, JORDAN, 3),
    ]
    entries = ranked(rows)
    assert [e["name"] for e in entries] == ["Alex", "Sam", "Jordan"]
    assert [e["difficulty"] for e in entries] == [None, None, None]


async def test_sudoku_submit_records_difficulty_and_ranks_by_tiebreaker(board_env):
    """ONE Sudoku board: easy and hard results of two players share it, and
    at equal stars the harder difficulty ranks above the easier regardless
    of time."""
    await _post(board_env, game="sudoku", difficulty="easy", stars=4, seconds=300)
    response = await _post(
        board_env, player=SAM, name="Sam", game="sudoku", difficulty="hard",
        stars=4, seconds=900,
    )
    assert response.status_code == 200
    entries = response.json()["entries"]
    assert [
        (e["name"], e["difficulty"], e["stars"], e["seconds"]) for e in entries
    ] == [
        ("Sam", "hard", 4, 900),
        ("Alex", "easy", 4, 300),
    ]


async def test_sudoku_same_difficulty_first_result_stands(board_env):
    await _post(board_env, game="sudoku", difficulty="easy", stars=3, seconds=400)
    again = await _post(board_env, game="sudoku", difficulty="easy", stars=5, seconds=10)
    assert again.status_code == 200
    entries = again.json()["entries"]
    assert len(entries) == 1  # the repeat did not duplicate
    assert (
        entries[0]["stars"],
        entries[0]["seconds"],
        entries[0]["difficulty"],
    ) == (3, 400, "easy")


async def test_sudoku_each_difficulty_gets_its_own_entry(board_env):
    for difficulty, stars, seconds in [("easy", 5, 300), ("medium", 4, 420), ("hard", 3, 600)]:
        response = await _post(
            board_env, game="sudoku", difficulty=difficulty, stars=stars, seconds=seconds
        )
        assert response.status_code == 200
    board = (await board_env.client.get("/api/leaderboard/today?game=sudoku")).json()
    assert len(board["entries"]) == 3  # up to 3 entries for ONE player-day
    assert sorted(e["difficulty"] for e in board["entries"]) == ["easy", "hard", "medium"]
    # Stars first: easy (5★) ranks above hard (3★) despite being easier.
    assert [(e["difficulty"], e["stars"]) for e in board["entries"]] == [
        ("easy", 5),
        ("medium", 4),
        ("hard", 3),
    ]


async def test_sudoku_board_is_isolated_from_other_games(board_env):
    """D40: the Sudoku board is keyed by game — a Sudoku entry never lands on
    (or pushes) the connections board, and vice versa."""
    await _post(board_env, game="sudoku", difficulty="easy")
    await _post(board_env)  # connections, no difficulty

    sud = (await board_env.client.get("/api/leaderboard/today?game=sudoku")).json()
    assert [(e["name"], e["difficulty"]) for e in sud["entries"]] == [("Alex", "easy")]

    con = (await board_env.client.get("/api/leaderboard/today")).json()
    assert [(e["name"], e["difficulty"]) for e in con["entries"]] == [("Alex", None)]


async def test_difficulty_is_sudoku_only(board_env):
    """A non-Sudoku result must NOT carry a difficulty (422), and a Sudoku
    result MUST (422 when missing). Nothing is recorded for the refusals."""
    assert (
        await _post(board_env, game="wordle", difficulty="easy")
    ).status_code == 422
    assert (await _post(board_env, difficulty="easy")).status_code == 422  # default game
    assert (await _post(board_env, game="sudoku")).status_code == 422  # missing difficulty
    for game in ("connections", "wordle"):
        assert (await board_env.client.get(f"/api/leaderboard/today?game={game}")).json()["entries"] == []
    assert (
        await board_env.client.get("/api/leaderboard/today?game=sudoku")
    ).json()["entries"] == []


async def test_invalid_difficulty_is_422(board_env):
    assert (
        await _post(board_env, game="sudoku", difficulty="extreme")
    ).status_code == 422
    assert (await _post(board_env, game="sudoku", difficulty="EASY")).status_code == 422
    assert (await _post(board_env, game="sudoku", difficulty="")).status_code == 422
    assert (
        await board_env.client.get("/api/leaderboard/today?game=sudoku")
    ).json()["entries"] == []


async def test_difficulty_validation_precedes_the_closed_day(board_env):
    """Class test (W1b review cycle 2, finding 1): validation runs BEFORE the
    state checks — a stale day may never mask a bad difficulty with a 409."""
    # Closed (stale) day + invalid difficulty → 422, not 409.
    assert (
        await _post(board_env, day="2026-12-08", game="sudoku", difficulty="extreme")
    ).status_code == 422
    # Closed (stale) day + MISSING sudoku difficulty → 422 as well: the
    # must-carry-a-difficulty check runs BEFORE the closed-day 409 too.
    assert (
        await _post(board_env, day="2026-12-08", game="sudoku")
    ).status_code == 422
    # Future day + difficulty on the wrong game → 422 as well.
    assert (
        await _post(board_env, day="2026-12-10", game="wordle", difficulty="easy")
    ).status_code == 422
    # Closed day + VALID sudoku difficulty still → 409 (the day-closed state stands).
    assert (
        await _post(board_env, day="2026-12-08", game="sudoku", difficulty="easy")
    ).status_code == 409
    # Current day + valid difficulty accepted; current day + bad difficulty → 422.
    assert (
        await _post(board_env, game="sudoku", difficulty="hard")
    ).status_code == 200
    assert (
        await _post(board_env, game="sudoku", difficulty="nope")
    ).status_code == 422


async def test_sudoku_only_the_current_day_accepts_results(board_env):
    assert (
        await _post(board_env, day="2026-12-08", game="sudoku", difficulty="easy")
    ).status_code == 409
    assert (
        await _post(board_env, day="2026-12-10", game="sudoku", difficulty="easy")
    ).status_code == 409
    assert (
        await _post(board_env, day="2026-12-09", game="sudoku", difficulty="easy")
    ).status_code == 200


async def test_sudoku_submit_one_row_per_difficulty(session_factory):
    """The dup-check for Sudoku is keyed on (date, game, player, difficulty):
    easy + hard each get an entry; a repeat easy is ignored (first stands)."""
    async with session_factory() as session:
        await leaderboard.submit(
            session, "2026-12-09", "sudoku", ALEX, "Alex", 4, True, 300, "easy"
        )
        await leaderboard.submit(
            session, "2026-12-09", "sudoku", ALEX, "Alex", 5, True, 60, "hard"
        )
        # Repeat easy with a better result: first result stands.
        await leaderboard.submit(
            session, "2026-12-09", "sudoku", ALEX, "Alex", 5, True, 10, "easy"
        )
        rows = (
            await session.execute(select(models.LeaderboardEntry))
        ).scalars().all()

    assert len(rows) == 2
    easy = next(r for r in rows if r.difficulty == "easy")
    hard = next(r for r in rows if r.difficulty == "hard")
    assert (easy.stars, easy.seconds) == (4, 300)
    assert (hard.stars, hard.seconds) == (5, 60)
    assert all(r.game == "sudoku" for r in rows)


async def test_non_sudoku_stays_one_row_per_player_day(session_factory):
    """Non-Sudoku games stay at exactly one result per (player, day, game):
    their rows carry ``difficulty`` NULL, so difficulty is NOT part of their
    entry key — Sudoku's is (one row per (player, day, game, difficulty), see
    test_sudoku_submit_one_row_per_difficulty above). leaderboard.submit's
    application-level guard (no difficulty filter when difficulty is None) is
    what rejects the repeat here — it is KEPT as defense-in-depth. The S2
    follow-up's partial unique index (``ix_leaderboard_entries_null_dedup``,
    WHERE difficulty IS NULL) is the DB-level backstop for the same
    invariant (tested in test_schema.py / test_migration.py): SQLite treats
    NULLs as DISTINCT inside a plain unique constraint, so the widened S2
    constraint alone cannot deduplicate these rows."""
    async with session_factory() as session:
        await leaderboard.submit(
            session, "2026-12-09", "wordle", ALEX, "Alex", 3, True, 400
        )
        # Repeat: the guard (no difficulty filter) matches the existing row.
        await leaderboard.submit(
            session, "2026-12-09", "wordle", ALEX, "Alex", 5, True, 10
        )
        rows = (
            await session.execute(select(models.LeaderboardEntry))
        ).scalars().all()

    assert len(rows) == 1
    assert rows[0].game == "wordle"
    assert rows[0].difficulty is None
    assert (rows[0].stars, rows[0].seconds) == (3, 400)


async def test_sudoku_and_other_games_coexist_for_one_player(session_factory):
    """A player's Sudoku entries and their other-game entries never collide:
    the guard is per (date, game[, difficulty])."""
    async with session_factory() as session:
        await leaderboard.submit(
            session, "2026-12-09", "sudoku", ALEX, "Alex", 4, True, 300, "easy"
        )
        await leaderboard.submit(
            session, "2026-12-09", "connections", ALEX, "Alex", 5, True, 300
        )
        rows = (
            await session.execute(select(models.LeaderboardEntry))
        ).scalars().all()

    assert len(rows) == 2
    assert {(r.game, r.difficulty) for r in rows} == {("sudoku", "easy"), ("connections", None)}
