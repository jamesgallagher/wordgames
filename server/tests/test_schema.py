"""Schema tests: tables exist, unique constraints enforce, cascade works.

Uses the real temp-file SQLite database from conftest — no mocks.
"""

import pytest
from sqlalchemy import inspect, select
from sqlalchemy.exc import IntegrityError

from app import models

EXPECTED_TABLES = {
    "puzzles",
    "categories",
    "words",
    "hint_words",
    "images",
    "scrape_runs",
    "admins",
    "otp_codes",
    "sessions",
    "leaderboard_entries",
    "wordle_puzzles",  # W1a
}


async def _table_names(engine):
    async with engine.connect() as conn:
        def _names(sync_conn):
            return set(inspect(sync_conn).get_table_names())

        return await conn.run_sync(_names)


async def test_all_tables_exist(engine):
    names = await _table_names(engine)
    assert EXPECTED_TABLES <= names, f"missing tables: {EXPECTED_TABLES - names}"


async def _make_puzzle(session, print_date="2026-12-09", source_id=1399):
    puzzle = models.Puzzle(
        print_date=print_date,
        source_id=source_id,
        editor="Sam",
        raw_json="{}",
    )
    session.add(puzzle)
    await session.commit()
    return puzzle


async def test_duplicate_print_date_raises(engine, session_factory):
    async with session_factory() as session:
        await _make_puzzle(session, print_date="2026-12-09")
        session.add(
            models.Puzzle(print_date="2026-12-09", source_id=1400, editor="X", raw_json="{}")
        )
        with pytest.raises(IntegrityError):
            await session.commit()


async def test_duplicate_category_colour_index_raises(engine, session_factory):
    async with session_factory() as session:
        puzzle = await _make_puzzle(session)
        session.add(models.Category(puzzle_id=puzzle.id, colour_index=0, title="A"))
        await session.commit()
        session.add(models.Category(puzzle_id=puzzle.id, colour_index=0, title="B"))
        with pytest.raises(IntegrityError):
            await session.commit()


async def test_duplicate_word_in_category_raises(engine, session_factory):
    async with session_factory() as session:
        puzzle = await _make_puzzle(session)
        category = models.Category(puzzle_id=puzzle.id, colour_index=0, title="A")
        session.add(category)
        await session.commit()
        session.add(models.Word(category_id=category.id, content="GLANCE", board_position=0))
        await session.commit()
        session.add(models.Word(category_id=category.id, content="GLANCE", board_position=5))
        with pytest.raises(IntegrityError):
            await session.commit()


async def test_duplicate_hint_word_category_raises(engine, session_factory):
    async with session_factory() as session:
        puzzle = await _make_puzzle(session)
        category = models.Category(puzzle_id=puzzle.id, colour_index=0, title="A")
        session.add(category)
        await session.commit()
        session.add(models.HintWord(category_id=category.id, word="GLANCE"))
        await session.commit()
        session.add(models.HintWord(category_id=category.id, word="LOOK"))
        with pytest.raises(IntegrityError):
            await session.commit()


async def test_cascade_puzzle_deletes_all_children(engine, session_factory):
    async with session_factory() as session:
        puzzle = await _make_puzzle(session)
        category = models.Category(puzzle_id=puzzle.id, colour_index=0, title="GLIMPSE")
        other_category = models.Category(puzzle_id=puzzle.id, colour_index=1, title="STARE")
        session.add_all([category, other_category])
        await session.commit()
        for i, word in enumerate(["GANDER", "GLANCE", "LOOK", "PEEP"]):
            session.add(models.Word(category_id=category.id, content=word, board_position=i))
        session.add_all(
            [
                models.HintWord(category_id=category.id, word="GLANCE"),
                models.HintWord(category_id=other_category.id, word="GAZE"),
                models.Image(
                    puzzle_id=puzzle.id,
                    path="images/2026-12-09-art.jpg",
                    rendition="mediumSquareAt3X",
                ),
            ]
        )
        await session.commit()

        result = await session.execute(select(models.Word))
        assert len(result.scalars().all()) == 4
        assert len((await session.execute(select(models.HintWord))).scalars().all()) == 2
        assert len((await session.execute(select(models.Image))).scalars().all()) == 1

        await session.delete(puzzle)
        await session.commit()

        words = (await session.execute(select(models.Word))).scalars().all()
        categories = (await session.execute(select(models.Category))).scalars().all()
        hint_words = (await session.execute(select(models.HintWord))).scalars().all()
        images = (await session.execute(select(models.Image))).scalars().all()
        puzzles = (await session.execute(select(models.Puzzle))).scalars().all()
        assert words == []
        assert categories == []
        assert hint_words == []
        assert images == []
        assert puzzles == []


async def _columns(engine, table: str) -> set[str]:
    async with engine.connect() as conn:
        def _cols(sync_conn):
            rows = sync_conn.exec_driver_sql(f"PRAGMA table_info({table})").fetchall()
            return {row[1] for row in rows}

        return await conn.run_sync(_cols)


async def test_wordle_puzzles_columns(engine):
    cols = await _columns(engine, "wordle_puzzles")
    assert cols == {
        "id",
        "print_date",
        "solution",
        "puzzle_number",
        "source_id",
        "editor",
        "hints_json",
        "artwork_path",
        "artwork_rendition",
        "artwork_credit",
        "created_at",
    }


async def test_game_columns_exist(engine):
    """W1a: ``game`` on leaderboard_entries (new unique constraint) and scrape_runs."""
    assert "game" in await _columns(engine, "leaderboard_entries")
    assert "game" in await _columns(engine, "scrape_runs")


async def test_leaderboard_difficulty_column_and_sudoku_constraint(engine, session_factory):
    """S2 (card S2): nullable ``difficulty`` on leaderboard_entries; the
    unique constraint is (puzzle_date, game, player_id, difficulty) —
    one Sudoku entry per completed difficulty, a second entry for the SAME
    difficulty rejected. The S2 follow-up adds the partial unique index
    ``ix_leaderboard_entries_null_dedup`` (WHERE difficulty IS NULL), which
    gives the NULL-difficulty rows of the other games a DB-level dedup
    backstop (tested in test_null_dedup_partial_index below); Sudoku rows
    are untouched by it — SQLite treats NULLs as distinct inside the plain
    unique constraint, which is exactly why the partial index exists.
    leaderboard.submit's guard is KEPT as defense-in-depth."""
    assert "difficulty" in await _columns(engine, "leaderboard_entries")

    async with session_factory() as session:
        session.add(
            models.LeaderboardEntry(
                puzzle_date="2026-12-11", game="sudoku", player_id="player-4",
                name="Sam", stars=3, solved=True, seconds=300, difficulty="easy",
            )
        )
        session.add(
            models.LeaderboardEntry(
                puzzle_date="2026-12-11", game="sudoku", player_id="player-4",
                name="Sam", stars=5, solved=True, seconds=120, difficulty="hard",
            )
        )
        await session.commit()  # different difficulties: allowed

        session.add(
            models.LeaderboardEntry(
                puzzle_date="2026-12-11", game="sudoku", player_id="player-4",
                name="Sam", stars=4, solved=True, seconds=200, difficulty="easy",
            )
        )
        with pytest.raises(IntegrityError):
            await session.commit()  # same difficulty again: rejected


async def test_null_dedup_partial_index(engine, session_factory):
    """S2 follow-up: the partial unique index
    ``ix_leaderboard_entries_null_dedup`` (WHERE difficulty IS NULL) rejects
    a second NULL-difficulty row for the same (puzzle_date, game, player_id)
    at the DB level — a raw insert that bypasses ``leaderboard.submit``
    entirely. Sudoku rows (``difficulty`` set) are NOT covered by the
    partial index: they stay governed by the widened table constraint."""
    # The index exists on a fresh DB (create_all from the model metadata).
    async with engine.connect() as conn:
        def _indexes(sync_conn):
            rows = sync_conn.exec_driver_sql(
                "PRAGMA index_list(leaderboard_entries)"
            ).fetchall()
            # PRAGMA index_list columns: seq, name, unique, origin, partial
            return {row[1]: (row[2], row[4]) for row in rows}

        indexes = await conn.run_sync(_indexes)
    assert "ix_leaderboard_entries_null_dedup" in indexes
    unique, partial = indexes["ix_leaderboard_entries_null_dedup"]
    assert unique == 1  # unique
    assert partial == 1  # partial (WHERE difficulty IS NULL)

    def _insert(sync_conn, date, game, player, difficulty):
        diff_sql = "NULL" if difficulty is None else repr(difficulty)
        sync_conn.exec_driver_sql(
            "INSERT INTO leaderboard_entries "
            "(puzzle_date, game, player_id, name, stars, solved, seconds, "
            "created_at, difficulty) "
            f"VALUES ('{date}', '{game}', '{player}', 'Alex', 4, 1, 95, "
            "'2026-12-11 00:00:00', "
            f"{diff_sql})"
        )

    async def _try_insert(date, game, player, difficulty):
        async with engine.connect() as conn:
            try:
                await conn.run_sync(
                    lambda sync_conn: _insert(sync_conn, date, game, player, difficulty)
                )
                await conn.commit()
                return True
            except IntegrityError:
                return False

    # First NULL-difficulty row: accepted.
    assert await _try_insert("2026-12-11", "connections", "player-5", None)
    # A second NULL-difficulty row for the SAME (date, game, player): the
    # partial index rejects it at the DB level, bypassing submit() entirely.
    assert not await _try_insert("2026-12-11", "connections", "player-5", None)
    # Different games, dates or players: allowed (the index is per-column).
    assert await _try_insert("2026-12-11", "wordle", "player-5", None)
    assert await _try_insert("2026-12-12", "connections", "player-5", None)
    assert await _try_insert("2026-12-11", "connections", "player-6", None)

    # Sudoku rows are NOT covered by the partial index: same difficulty is
    # rejected by the widened table constraint, different difficulties allowed.
    assert await _try_insert("2026-12-11", "sudoku", "player-5", "easy")
    assert await _try_insert("2026-12-11", "sudoku", "player-5", "hard")
    assert not await _try_insert("2026-12-11", "sudoku", "player-5", "easy")
    # Two Sudoku rows with NULL difficulty WOULD be caught by the partial
    # index too (it keys on difficulty IS NULL, not on game).
    assert await _try_insert("2026-12-13", "sudoku", "player-5", None)
    assert not await _try_insert("2026-12-13", "sudoku", "player-5", None)
