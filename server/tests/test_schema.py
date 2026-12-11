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


async def _make_puzzle(session, print_date="2026-12-09", nyt_id=1399):
    puzzle = models.Puzzle(
        print_date=print_date,
        nyt_id=nyt_id,
        editor="Wyna Liu",
        raw_json="{}",
    )
    session.add(puzzle)
    await session.commit()
    return puzzle


async def test_duplicate_print_date_raises(engine, session_factory):
    async with session_factory() as session:
        await _make_puzzle(session, print_date="2026-12-09")
        session.add(
            models.Puzzle(print_date="2026-12-09", nyt_id=1400, editor="X", raw_json="{}")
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
        "nyt_id",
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
