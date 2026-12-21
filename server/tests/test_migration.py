"""Migration tests (cards W1a + S2 + the Strands rename): the deployed Unraid
DB predates the ``game`` columns, the new leaderboard unique constraints, the
``difficulty`` column and the game/table/column renames. ``db.init_db`` must
migrate it in place — idempotently and inside a transaction — using a real
temp SQLite.

The OLD schemas are built with raw DDL (exactly what ``create_all`` produced
at the time), then ``init_db`` runs and the new behaviour is asserted through
the ORM. S2 (research/sudoku-plan.md §7) additionally runs the migration
against a copy of the POST-W1a deployed schema and asserts the old rows
survive with ``difficulty = NULL``. The rename section builds the post-S1
deployed schema (old table names, source-branded column names, stored old
sentinels) and proves every row survives the rename with its data updated.
"""

from datetime import datetime

import pytest
from sqlalchemy import func, select
from sqlalchemy.exc import IntegrityError

from app import db, models

# Old leaderboard_entries: no ``game`` column, unique on (puzzle_date, player_id).
OLD_LEADERBOARD_DDL = """
CREATE TABLE leaderboard_entries (
    id INTEGER NOT NULL PRIMARY KEY,
    puzzle_date VARCHAR(10) NOT NULL,
    player_id VARCHAR(64) NOT NULL,
    name VARCHAR(40) NOT NULL,
    stars INTEGER NOT NULL,
    solved BOOLEAN NOT NULL,
    seconds INTEGER NOT NULL,
    created_at DATETIME NOT NULL,
    CONSTRAINT uq_leaderboard_entries_puzzle_date_player_id
        UNIQUE (puzzle_date, player_id)
)
"""

# The deployed table ALSO carried this explicit index (the old model declared
# ``index=True`` on puzzle_date) — reproduced here because it is what broke the
# first migration attempt: renaming the table keeps the index's name, which
# then collides with the index the recreated table declares.
OLD_LEADERBOARD_INDEX_DDL = (
    "CREATE INDEX ix_leaderboard_entries_puzzle_date "
    "ON leaderboard_entries (puzzle_date)"
)

# Old scrape_runs: no ``game`` column.
OLD_SCRAPE_RUNS_DDL = """
CREATE TABLE scrape_runs (
    id INTEGER NOT NULL PRIMARY KEY,
    puzzle_date VARCHAR(10) NOT NULL,
    status VARCHAR(20) NOT NULL,
    attempts INTEGER NOT NULL,
    started_at DATETIME NOT NULL,
    finished_at DATETIME,
    error TEXT
)
"""

# The deployed table AFTER W1a (what the Unraid DB looks like when card S2
# ships): ``game`` present, unique on (puzzle_date, game, player_id), and the
# explicit puzzle_date index. S2's migration must upgrade THIS schema —
# research/sudoku-plan.md §7 requires the migration test to run against a
# copy of the deployed schema and assert old rows survive with difficulty=NULL.
DEPLOYED_W1A_LEADERBOARD_DDL = """
CREATE TABLE leaderboard_entries (
    id INTEGER NOT NULL PRIMARY KEY,
    puzzle_date VARCHAR(10) NOT NULL,
    game VARCHAR(20) NOT NULL,
    player_id VARCHAR(64) NOT NULL,
    name VARCHAR(40) NOT NULL,
    stars INTEGER NOT NULL,
    solved BOOLEAN NOT NULL,
    seconds INTEGER NOT NULL,
    created_at DATETIME NOT NULL,
    CONSTRAINT uq_leaderboard_entries_puzzle_date_game_player_id
        UNIQUE (puzzle_date, game, player_id)
)
"""


async def _old_schema_engine(tmp_path):
    """A temp SQLite holding the pre-W1a schema + one sample leaderboard row."""
    engine = db.make_engine(f"sqlite+aiosqlite:///{tmp_path / 'old.db'}")

    def _build(sync_conn):
        sync_conn.exec_driver_sql(OLD_LEADERBOARD_DDL)
        sync_conn.exec_driver_sql(OLD_LEADERBOARD_INDEX_DDL)
        sync_conn.exec_driver_sql(OLD_SCRAPE_RUNS_DDL)
        sync_conn.exec_driver_sql(
            "INSERT INTO leaderboard_entries "
            "(puzzle_date, player_id, name, stars, solved, seconds, created_at) "
            "VALUES ('2026-12-10', 'player-1', 'Alex', 4, 1, 95, '2026-12-10 00:00:00')"
        )

    async with engine.begin() as conn:
        await conn.run_sync(_build)
    return engine


async def _deployed_schema_engine(tmp_path):
    """A temp SQLite holding the post-W1a DEPLOYED schema (card S2's starting
    point): ``game`` present, unique on (puzzle_date, game, player_id), with
    sample rows for two games. ``init_db`` must upgrade it in place."""
    engine = db.make_engine(f"sqlite+aiosqlite:///{tmp_path / 'deployed.db'}")

    def _build(sync_conn):
        sync_conn.exec_driver_sql(DEPLOYED_W1A_LEADERBOARD_DDL)
        sync_conn.exec_driver_sql(OLD_LEADERBOARD_INDEX_DDL)
        sync_conn.exec_driver_sql(
            "INSERT INTO leaderboard_entries "
            "(id, puzzle_date, game, player_id, name, stars, solved, seconds, created_at) "
            "VALUES (1, '2026-12-10', 'connections', 'player-1', 'Alex', 4, 1, 95, "
            "'2026-12-10 00:00:00')"
        )
        sync_conn.exec_driver_sql(
            "INSERT INTO leaderboard_entries "
            "(id, puzzle_date, game, player_id, name, stars, solved, seconds, created_at) "
            "VALUES (2, '2026-12-10', 'wordle', 'player-2', 'Sam', 3, 1, 120, "
            "'2026-12-10 00:01:00')"
        )

    async with engine.begin() as conn:
        await conn.run_sync(_build)
    return engine


# The deployed table AFTER S2 (what the Unraid DB looks like when the S2
# follow-up ships): ``game`` AND ``difficulty`` present, unique on
# (puzzle_date, game, player_id, difficulty), the explicit puzzle_date index,
# but WITHOUT the partial NULL-dedup index — and it may already hold the
# duplicate NULL rows the follow-up's backstop exists to prevent (the S2
# reviewer's concurrent-submit race). The follow-up migration must dedupe
# them (first result stands) and add the index.
POST_S2_LEADERBOARD_DDL = """
CREATE TABLE leaderboard_entries (
    id INTEGER NOT NULL PRIMARY KEY,
    puzzle_date VARCHAR(10) NOT NULL,
    game VARCHAR(20) NOT NULL,
    player_id VARCHAR(64) NOT NULL,
    name VARCHAR(40) NOT NULL,
    stars INTEGER NOT NULL,
    solved BOOLEAN NOT NULL,
    seconds INTEGER NOT NULL,
    created_at DATETIME NOT NULL,
    difficulty VARCHAR(10),
    CONSTRAINT uq_leaderboard_entries_puzzle_date_game_player_id_difficulty
        UNIQUE (puzzle_date, game, player_id, difficulty)
)
"""


async def _post_s2_schema_engine(tmp_path):
    """A temp SQLite holding the POST-S2 deployed schema WITHOUT the partial
    NULL-dedup index, including duplicate NULL-difficulty rows for one player
    (the S2 reviewer's race) plus a Sudoku row and a clean non-Sudoku row."""
    engine = db.make_engine(f"sqlite+aiosqlite:///{tmp_path / 'post_s2.db'}")

    def _build(sync_conn):
        sync_conn.exec_driver_sql(POST_S2_LEADERBOARD_DDL)
        sync_conn.exec_driver_sql(OLD_LEADERBOARD_INDEX_DDL)
        # Duplicate NULL rows for (2026-12-10, connections, player-1): the
        # race the partial index backstops against. First result (id 1) stands.
        sync_conn.exec_driver_sql(
            "INSERT INTO leaderboard_entries "
            "(id, puzzle_date, game, player_id, name, stars, solved, seconds, "
            "created_at, difficulty) "
            "VALUES (1, '2026-12-10', 'connections', 'player-1', 'Alex', 4, 1, 95, "
            "'2026-12-10 00:00:00', NULL)"
        )
        sync_conn.exec_driver_sql(
            "INSERT INTO leaderboard_entries "
            "(id, puzzle_date, game, player_id, name, stars, solved, seconds, "
            "created_at, difficulty) "
            "VALUES (2, '2026-12-10', 'connections', 'player-1', 'Alex', 5, 1, 60, "
            "'2026-12-10 00:00:05', NULL)"
        )
        # A clean non-Sudoku row (different player) and a Sudoku row.
        sync_conn.exec_driver_sql(
            "INSERT INTO leaderboard_entries "
            "(id, puzzle_date, game, player_id, name, stars, solved, seconds, "
            "created_at, difficulty) "
            "VALUES (3, '2026-12-10', 'wordle', 'player-2', 'Sam', 3, 1, 120, "
            "'2026-12-10 00:01:00', NULL)"
        )
        sync_conn.exec_driver_sql(
            "INSERT INTO leaderboard_entries "
            "(id, puzzle_date, game, player_id, name, stars, solved, seconds, "
            "created_at, difficulty) "
            "VALUES (4, '2026-12-10', 'sudoku', 'player-3', 'Jordan', 4, 1, 300, "
            "'2026-12-10 00:02:00', 'easy')"
        )

    async with engine.begin() as conn:
        await conn.run_sync(_build)
    return engine


async def _columns(engine, table: str) -> set[str]:
    async with engine.connect() as conn:
        def _cols(sync_conn):
            rows = sync_conn.exec_driver_sql(f"PRAGMA table_info({table})").fetchall()
            return {row[1] for row in rows}

        return await conn.run_sync(_cols)


async def test_migration_adds_game_columns(tmp_path):
    engine = await _old_schema_engine(tmp_path)
    try:
        await db.init_db(engine)

        assert "game" in await _columns(engine, "scrape_runs")
        assert "game" in await _columns(engine, "leaderboard_entries")
        # S2: the pre-W1a rebuild recreates the table from the CURRENT
        # metadata, so ``difficulty`` arrives in the same pass.
        assert "difficulty" in await _columns(engine, "leaderboard_entries")

        # The old row survived the rebuild and is tagged as a Connections game.
        factory = db.make_session_factory(engine)
        async with factory() as session:
            rows = (
                await session.execute(select(models.LeaderboardEntry))
            ).scalars().all()
            assert len(rows) == 1
            row = rows[0]
            assert row.puzzle_date == "2026-12-10"
            assert row.player_id == "player-1"
            assert row.name == "Alex"
            assert row.stars == 4
            assert row.solved is True
            assert row.seconds == 95
            assert row.game == "connections"
            assert row.difficulty is None  # S2: non-Sudoku rows keep NULL
    finally:
        await engine.dispose()


async def test_migration_new_unique_constraint_per_game(tmp_path):
    """S2 widened the constraint to (puzzle_date, game, player_id, difficulty)
    and the S2 follow-up adds the partial unique index
    ``ix_leaderboard_entries_null_dedup`` (WHERE difficulty IS NULL).

    SQLite treats NULLs as DISTINCT inside a unique constraint, so the
    widened constraint enforces one-row-per-difficulty for Sudoku; the
    partial index restores the DB-level backstop for the NULL-difficulty
    rows of the other games. ``leaderboard.submit``'s application-level
    guard is KEPT as defense-in-depth (tested in test_leaderboard.py). This
    test pins both halves of that semantics on the migrated table.
    """
    engine = await _old_schema_engine(tmp_path)
    try:
        await db.init_db(engine)
        factory = db.make_session_factory(engine)

        async with factory() as session:
            # Same (puzzle_date, player_id) under two DIFFERENT games: allowed.
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11",
                    game="connections",
                    player_id="player-2",
                    name="Sam",
                    stars=3,
                    solved=True,
                    seconds=120,
                )
            )
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11",
                    game="wordle",
                    player_id="player-2",
                    name="Sam",
                    stars=5,
                    solved=True,
                    seconds=60,
                )
            )
            # Sudoku: one entry per completed difficulty is allowed.
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11",
                    game="sudoku",
                    player_id="player-2",
                    name="Sam",
                    stars=3,
                    solved=True,
                    seconds=300,
                    difficulty="easy",
                )
            )
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11",
                    game="sudoku",
                    player_id="player-2",
                    name="Sam",
                    stars=5,
                    solved=True,
                    seconds=180,
                    difficulty="hard",
                )
            )
            await session.commit()

        # A duplicate (puzzle_date, game, player_id, difficulty) for Sudoku is
        # rejected by the constraint.
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11",
                    game="sudoku",
                    player_id="player-2",
                    name="Sam",
                    stars=2,
                    solved=True,
                    seconds=600,
                    difficulty="easy",
                )
            )
            with pytest.raises(IntegrityError):
                await session.commit()

        # NULL semantics (the follow-up card's CRITICAL check): the partial
        # unique index REJECTS a duplicate NULL-difficulty row — two rows for
        # the same (date, connections, player) can no longer exist even if
        # both slip past leaderboard.submit's guard concurrently. The
        # one-result-per-player-day invariant for non-Sudoku games is now
        # enforced at the DB level (the submit guard is defense-in-depth).
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11",
                    game="connections",
                    player_id="player-2",
                    name="Sam",
                    stars=2,
                    solved=False,
                    seconds=300,
                )
            )
            with pytest.raises(IntegrityError):
                await session.commit()
    finally:
        await engine.dispose()


async def test_migration_is_idempotent(tmp_path):
    engine = await _old_schema_engine(tmp_path)
    try:
        await db.init_db(engine)
        await db.init_db(engine)  # re-run must be a safe no-op
        await db.init_db(engine)

        factory = db.make_session_factory(engine)
        async with factory() as session:
            rows = (
                await session.execute(select(models.LeaderboardEntry))
            ).scalars().all()
            assert len(rows) == 1  # never duplicated or lost
            assert rows[0].game == "connections"
    finally:
        await engine.dispose()


async def test_fresh_db_migration_is_noop(tmp_path):
    """A brand-new database already has ``game`` — init_db changes nothing."""
    engine = db.make_engine(f"sqlite+aiosqlite:///{tmp_path / 'fresh.db'}")
    try:
        await db.init_db(engine)
        await db.init_db(engine)

        assert "game" in await _columns(engine, "leaderboard_entries")
        assert "game" in await _columns(engine, "scrape_runs")

        factory = db.make_session_factory(engine)
        async with factory() as session:
            # Default game on new rows.
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11",
                    player_id="player-3",
                    name="Jordan",
                    stars=5,
                    solved=True,
                    seconds=80,
                )
            )
            await session.commit()
            row = (
                await session.execute(select(models.LeaderboardEntry))
            ).scalar_one()
            assert row.game == "connections"
    finally:
        await engine.dispose()


async def _index_names(engine, table: str) -> set[str]:
    """Explicit (non-auto) index names attached to ``table``."""
    async with engine.connect() as conn:
        def _idx(sync_conn):
            rows = sync_conn.exec_driver_sql(f"PRAGMA index_list({table})").fetchall()
            # PRAGMA index_list columns: seq, name, unique, origin, partial
            return {row[1] for row in rows if not str(row[1]).startswith("sqlite_autoindex_")}

        return await conn.run_sync(_idx)


async def test_migration_handles_deployed_explicit_index(tmp_path):
    """Class test for the deployed-DB failure (review finding 1).

    The pre-W1a ``leaderboard_entries`` carried an EXPLICIT index named
    ``ix_leaderboard_entries_puzzle_date``. Renaming the table keeps that
    index's name, so recreating the table from metadata (which also declares
    the index) used to fail with ``OperationalError: index ... already
    exists``. The migration must drop the old table's explicit indexes before
    recreating, and must succeed for ANY old explicit index — not just this
    one. This test reproduces the exact deployed schema and asserts the whole
    migration contract end to end.
    """
    engine = await _old_schema_engine(tmp_path)
    try:
        # Sanity: the pre-migration schema really carries the explicit index.
        assert "ix_leaderboard_entries_puzzle_date" in await _index_names(
            engine, "leaderboard_entries"
        )

        # The rebuild must succeed — no OperationalError.
        await db.init_db(engine)

        # Old row preserved and tagged as a Connections game.
        factory = db.make_session_factory(engine)
        async with factory() as session:
            rows = (
                await session.execute(select(models.LeaderboardEntry))
            ).scalars().all()
            assert len(rows) == 1
            assert rows[0].puzzle_date == "2026-12-10"
            assert rows[0].player_id == "player-1"
            assert rows[0].game == "connections"

        # New unique constraint (puzzle_date, game, player_id, difficulty):
        # the same date+player under two DIFFERENT games is allowed...
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="connections",
                    player_id="player-2", name="Sam", stars=3,
                    solved=True, seconds=120,
                )
            )
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="wordle",
                    player_id="player-2", name="Sam", stars=5,
                    solved=True, seconds=60,
                )
            )
            await session.commit()

        # ...and a duplicate Sudoku (date, player, difficulty) quadruple is
        # rejected by the widened table constraint. The S2 follow-up's partial
        # unique index ALSO rejects a duplicate NULL-difficulty (non-Sudoku)
        # row at the DB level — SQLite treats NULLs as distinct inside a
        # unique constraint, so without the index a concurrent double-submit
        # could slip past leaderboard.submit's guard; the index is the
        # backstop (the guard is kept as defense-in-depth — see
        # test_leaderboard.py and test_migration_new_unique_constraint_per_game).
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="sudoku",
                    player_id="player-2", name="Sam", stars=2,
                    solved=True, seconds=300, difficulty="easy",
                )
            )
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="sudoku",
                    player_id="player-2", name="Sam", stars=4,
                    solved=True, seconds=240, difficulty="hard",
                )
            )
            await session.commit()
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="sudoku",
                    player_id="player-2", name="Sam", stars=5,
                    solved=True, seconds=90, difficulty="easy",
                )
            )
            with pytest.raises(IntegrityError):
                await session.commit()
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="connections",
                    player_id="player-2", name="Sam", stars=1,
                    solved=False, seconds=60,
                )
            )
            with pytest.raises(IntegrityError):
                await session.commit()  # duplicate NULL-difficulty row rejected

        # The recreated table declares the index again (from metadata) and no
        # stale old-table index lingers.
        assert "ix_leaderboard_entries_puzzle_date" in await _index_names(
            engine, "leaderboard_entries"
        )

        # Re-running init_db is a safe no-op (idempotent).
        await db.init_db(engine)
        await db.init_db(engine)
        async with factory() as session:
            count = (
                await session.execute(select(func.count()).select_from(
                    models.LeaderboardEntry
                ))
            ).scalar_one()
        assert count == 5  # 1 migrated + 4 new, never duplicated or lost
    finally:
        await engine.dispose()


# --- S2 (card S2): migration against a copy of the DEPLOYED schema --------------


async def test_s2_migration_on_deployed_schema_copy(tmp_path):
    """research/sudoku-plan.md §7: the S2 migration must be tested by running
    it against a copy of the deployed schema (post-W1a: ``game`` present,
    unique on (puzzle_date, game, player_id)) and asserting the old rows
    survive with ``difficulty = NULL``.
    """
    engine = await _deployed_schema_engine(tmp_path)
    try:
        # Sanity: the pre-migration table really lacks ``difficulty``.
        assert "difficulty" not in await _columns(engine, "leaderboard_entries")

        await db.init_db(engine)

        assert "difficulty" in await _columns(engine, "leaderboard_entries")

        # Old rows survive the rebuild, field for field, with difficulty NULL.
        factory = db.make_session_factory(engine)
        async with factory() as session:
            rows = (
                await session.execute(
                    select(models.LeaderboardEntry).order_by(models.LeaderboardEntry.id)
                )
            ).scalars().all()
        assert len(rows) == 2
        alex, sam = rows
        assert (alex.id, alex.puzzle_date, alex.game, alex.player_id) == (
            1, "2026-12-10", "connections", "player-1",
        )
        assert (alex.name, alex.stars, alex.solved, alex.seconds, alex.created_at) == (
            "Alex", 4, True, 95, datetime(2026, 12, 10, 0, 0, 0),
        )
        assert alex.difficulty is None
        assert (sam.id, sam.puzzle_date, sam.game, sam.player_id) == (
            2, "2026-12-10", "wordle", "player-2",
        )
        assert (sam.name, sam.stars, sam.solved, sam.seconds, sam.created_at) == (
            "Sam", 3, True, 120, datetime(2026, 12, 10, 0, 1, 0),
        )
        assert sam.difficulty is None

        # The widened constraint is in place: Sudoku gets one entry per
        # difficulty...
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="sudoku",
                    player_id="player-3", name="Jordan", stars=3,
                    solved=True, seconds=300, difficulty="easy",
                )
            )
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="sudoku",
                    player_id="player-3", name="Jordan", stars=5,
                    solved=True, seconds=120, difficulty="hard",
                )
            )
            await session.commit()

        # ...but a second entry for the SAME difficulty is rejected.
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="sudoku",
                    player_id="player-3", name="Jordan", stars=4,
                    solved=True, seconds=200, difficulty="easy",
                )
            )
            with pytest.raises(IntegrityError):
                await session.commit()

        # The S2 follow-up's partial unique index: a duplicate NULL-difficulty
        # (non-Sudoku) row for the same (date, game, player) is rejected at
        # the DB level too (the submit guard is defense-in-depth).
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="connections",
                    player_id="player-3", name="Jordan", stars=3,
                    solved=True, seconds=150,
                )
            )
            await session.commit()
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="connections",
                    player_id="player-3", name="Jordan", stars=5,
                    solved=True, seconds=90,
                )
            )
            with pytest.raises(IntegrityError):
                await session.commit()

        # The recreated table declares the index again (from metadata) and no
        # stale old-table index lingers.
        assert "ix_leaderboard_entries_puzzle_date" in await _index_names(
            engine, "leaderboard_entries"
        )

        # Re-running init_db is a safe no-op (idempotent): rows never
        # duplicated or lost.
        await db.init_db(engine)
        await db.init_db(engine)
        async with factory() as session:
            count = (
                await session.execute(select(func.count()).select_from(
                    models.LeaderboardEntry
                ))
            ).scalar_one()
        assert count == 5  # 2 migrated + 2 sudoku + 1 connections, never duplicated or lost
    finally:
        await engine.dispose()


async def test_s2_migration_pre_w1a_db_gets_difficulty_too(tmp_path):
    """A pre-W1a deployed DB (no ``game`` AND no ``difficulty``) is rebuilt in
    ONE pass: the recreate uses the current metadata, so the row gains both
    columns and keeps ``difficulty = NULL``."""
    engine = await _old_schema_engine(tmp_path)
    try:
        await db.init_db(engine)
        factory = db.make_session_factory(engine)
        async with factory() as session:
            row = (
                await session.execute(select(models.LeaderboardEntry))
            ).scalar_one()
        assert row.game == "connections"
        assert row.difficulty is None
    finally:
        await engine.dispose()


# --- S2 follow-up: the partial NULL-dedup index on a post-S2 deployed DB -----


async def _index_names_raw(engine, table: str) -> set[str]:
    """All index names on ``table`` (including the partial one)."""
    async with engine.connect() as conn:
        def _idx(sync_conn):
            rows = sync_conn.exec_driver_sql(
                f"PRAGMA index_list({table})"
            ).fetchall()
            return {row[1] for row in rows}

        return await conn.run_sync(_idx)


async def test_null_dedup_index_added_and_legacy_duplicates_deduped(tmp_path):
    """S2 follow-up: a post-S2 deployed DB (``difficulty`` present, widened
    constraint, but NO partial index) may already hold duplicate
    NULL-difficulty rows — the concurrent double-submit the S2 reviewer
    flagged. ``init_db`` must dedupe them (first result stands: the lowest
    id per (puzzle_date, game, player_id)), add the partial unique index,
    and be a no-op on re-run. Sudoku rows are untouched."""
    engine = await _post_s2_schema_engine(tmp_path)
    try:
        # Sanity: pre-migration the duplicates really exist and the index is
        # absent.
        async with engine.connect() as conn:
            def _count(sync_conn):
                return sync_conn.exec_driver_sql(
                    "SELECT COUNT(*) FROM leaderboard_entries"
                ).fetchone()[0]

            assert await conn.run_sync(_count) == 4
        assert db.NULL_DEDUP_INDEX not in await _index_names_raw(
            engine, "leaderboard_entries"
        )

        await db.init_db(engine)

        # The duplicate (id 2) is gone; the first result (id 1) stands. Every
        # other row survives untouched.
        factory = db.make_session_factory(engine)
        async with factory() as session:
            rows = (
                await session.execute(
                    select(models.LeaderboardEntry).order_by(
                        models.LeaderboardEntry.id
                    )
                )
            ).scalars().all()
        assert [r.id for r in rows] == [1, 3, 4]
        assert rows[0].stars == 4  # the FIRST result, not the later better one
        assert rows[1].game == "wordle"
        assert (rows[2].game, rows[2].difficulty) == ("sudoku", "easy")

        # The partial index is in place...
        assert db.NULL_DEDUP_INDEX in await _index_names_raw(
            engine, "leaderboard_entries"
        )
        # ...and a second NULL-difficulty row for the same player-day is now
        # rejected at the DB level (a raw insert bypassing submit()).
        async with engine.connect() as conn:
            def _dup(sync_conn):
                sync_conn.exec_driver_sql(
                    "INSERT INTO leaderboard_entries "
                    "(puzzle_date, game, player_id, name, stars, solved, "
                    "seconds, created_at, difficulty) "
                    "VALUES ('2026-12-10', 'connections', 'player-1', 'Alex', "
                    "5, 1, 60, '2026-12-10 00:00:05', NULL)"
                )

            try:
                await conn.run_sync(_dup)
                await conn.commit()
            except IntegrityError:
                pass
            else:
                pytest.fail("duplicate NULL-difficulty row was accepted")

        # Re-running init_db is a safe no-op: rows never duplicated or lost,
        # index still present.
        await db.init_db(engine)
        await db.init_db(engine)
        async with factory() as session:
            count = (
                await session.execute(select(func.count()).select_from(
                    models.LeaderboardEntry
                ))
            ).scalar_one()
        assert count == 3
        assert db.NULL_DEDUP_INDEX in await _index_names_raw(
            engine, "leaderboard_entries"
        )
    finally:
        await engine.dispose()


async def test_fresh_db_gets_null_dedup_index(tmp_path):
    """A brand-new database gets the partial index from the model metadata
    (create_all), and it rejects a duplicate NULL-difficulty row."""
    engine = db.make_engine(f"sqlite+aiosqlite:///{tmp_path / 'fresh2.db'}")
    try:
        await db.init_db(engine)
        assert db.NULL_DEDUP_INDEX in await _index_names_raw(
            engine, "leaderboard_entries"
        )
        async with engine.connect() as conn:
            def _insert(sync_conn):
                sync_conn.exec_driver_sql(
                    "INSERT INTO leaderboard_entries "
                    "(puzzle_date, game, player_id, name, stars, solved, "
                    "seconds, created_at, difficulty) "
                    "VALUES ('2026-12-11', 'connections', 'player-9', 'Alex', "
                    "4, 1, 95, '2026-12-11 00:00:00', NULL)"
                )

            await conn.run_sync(_insert)
            await conn.commit()

            def _dup(sync_conn):
                sync_conn.exec_driver_sql(
                    "INSERT INTO leaderboard_entries "
                    "(puzzle_date, game, player_id, name, stars, solved, "
                    "seconds, created_at, difficulty) "
                    "VALUES ('2026-12-11', 'connections', 'player-9', 'Alex', "
                    "5, 1, 60, '2026-12-11 00:00:05', NULL)"
                )

            try:
                await conn.run_sync(_dup)
                await conn.commit()
            except IntegrityError:
                pass
            else:
                pytest.fail("duplicate NULL-difficulty row was accepted")
    finally:
        await engine.dispose()


# --- The Strands rename (2026-12): old game key, table names, column names
# --- and stored sentinels are migrated in place on a deployed DB --------------

# The post-S1 DEPLOYED shape of the old game's puzzle table: the old table
# name, the S1 source/artwork columns (added by ALTER, so they sit last), and
# scraped rows carrying the old scraped-day sentinel in ``source`` AND
# ``theme_slug``. The rename migration must rename the table, update the
# sentinels and keep every row.
OLD_RENAME_PUZZLES_DDL = """
CREATE TABLE trails_puzzles (
    id INTEGER NOT NULL PRIMARY KEY,
    puzzle_date VARCHAR(10) NOT NULL,
    number INTEGER NOT NULL,
    theme_slug VARCHAR(60) NOT NULL,
    board_json TEXT NOT NULL,
    hints_json TEXT NOT NULL,
    seed VARCHAR(40) NOT NULL,
    generator_version INTEGER NOT NULL,
    served_at DATETIME,
    created_at DATETIME NOT NULL,
    source VARCHAR(10) NOT NULL DEFAULT 'generated',
    artwork_path TEXT,
    artwork_rendition VARCHAR(40),
    UNIQUE (puzzle_date)
)
"""

# The old theme bank table (renamed alongside the puzzle table).
OLD_RENAME_THEMES_DDL = """
CREATE TABLE trails_themes (
    id INTEGER NOT NULL PRIMARY KEY,
    slug VARCHAR(60) NOT NULL,
    clue VARCHAR(100) NOT NULL,
    explain VARCHAR(200) NOT NULL,
    crossing_json TEXT NOT NULL,
    words_json TEXT NOT NULL,
    author VARCHAR(40),
    source VARCHAR(10) NOT NULL DEFAULT 'seed',
    status VARCHAR(10) NOT NULL DEFAULT 'ready',
    last_used VARCHAR(10),
    created_at DATETIME NOT NULL,
    UNIQUE (slug)
)
"""

# The Connections puzzle table with the old source-branded id column.
OLD_RENAME_CONNECTIONS_DDL = """
CREATE TABLE puzzles (
    id INTEGER NOT NULL PRIMARY KEY,
    print_date VARCHAR(10) NOT NULL,
    nyt_id INTEGER NOT NULL,
    editor VARCHAR(100) NOT NULL,
    raw_json TEXT NOT NULL,
    created_at DATETIME NOT NULL,
    UNIQUE (print_date)
)
"""

# The Wordle table with the old source-branded id column.
OLD_RENAME_WORDLE_DDL = """
CREATE TABLE wordle_puzzles (
    id INTEGER NOT NULL PRIMARY KEY,
    print_date VARCHAR(10) NOT NULL,
    solution VARCHAR(5) NOT NULL,
    puzzle_number INTEGER NOT NULL,
    nyt_id INTEGER NOT NULL,
    editor VARCHAR(100) NOT NULL,
    hints_json TEXT NOT NULL,
    artwork_path VARCHAR(500) NOT NULL,
    artwork_rendition VARCHAR(100) NOT NULL,
    artwork_credit VARCHAR(200) NOT NULL DEFAULT '',
    created_at DATETIME NOT NULL,
    UNIQUE (print_date)
)
"""

# The Sudoku table with BOTH old source-branded columns.
OLD_RENAME_SUDOKU_DDL = """
CREATE TABLE sudoku_puzzles (
    id INTEGER NOT NULL PRIMARY KEY,
    puzzle_date VARCHAR(10) NOT NULL,
    difficulty VARCHAR(10) NOT NULL,
    nyt_print_date VARCHAR(10) NOT NULL,
    nyt_id INTEGER NOT NULL,
    version INTEGER NOT NULL,
    givens_json TEXT NOT NULL,
    solution_json TEXT NOT NULL,
    hints_json TEXT NOT NULL,
    created_at DATETIME NOT NULL,
    UNIQUE (puzzle_date, difficulty)
)
"""

# The post-W1a scrape_runs shape (``game`` present) holding a run under the
# old game key.
OLD_RENAME_SCRAPE_RUNS_DDL = """
CREATE TABLE scrape_runs (
    id INTEGER NOT NULL PRIMARY KEY,
    puzzle_date VARCHAR(10) NOT NULL,
    game VARCHAR(20) NOT NULL DEFAULT 'connections',
    status VARCHAR(20) NOT NULL DEFAULT 'pending',
    attempts INTEGER NOT NULL DEFAULT 0,
    started_at DATETIME NOT NULL,
    finished_at DATETIME,
    error TEXT
)
"""


async def _rename_schema_engine(tmp_path):
    """A temp SQLite holding the pre-rename DEPLOYED schema: the old game's
    tables under their old names (post-S1 shape, scraped rows carrying the old
    sentinel), the other games' tables with source-branded column names, and
    leaderboard/scrape-run rows under the old game key. ``init_db`` must rename
    everything in place without losing a row."""
    engine = db.make_engine(f"sqlite+aiosqlite:///{tmp_path / 'rename.db'}")

    def _build(sync_conn):
        sync_conn.exec_driver_sql(OLD_RENAME_PUZZLES_DDL)
        sync_conn.exec_driver_sql(
            "INSERT INTO trails_puzzles "
            "(puzzle_date, number, theme_slug, board_json, hints_json, seed, "
            "generator_version, served_at, created_at, source, artwork_path, "
            "artwork_rendition) VALUES "
            "('2026-12-12', 1014, 'nyt', '{\"rows\": []}', '[]', '2026-12-12', 0, "
            "NULL, '2026-12-12 03:05:00', 'nyt', '/images/12strands-art-1225.jpg', "
            "'mediumSquareAt3X')"
        )
        sync_conn.exec_driver_sql(
            "INSERT INTO trails_puzzles "
            "(puzzle_date, number, theme_slug, board_json, hints_json, seed, "
            "generator_version, served_at, created_at, source) VALUES "
            "('2026-12-11', 1013, 'rainy-day', '{}', '[]', 'rainy-day', 1, NULL, "
            "'2026-12-11 03:05:00', 'generated')"
        )
        sync_conn.exec_driver_sql(OLD_RENAME_THEMES_DDL)
        sync_conn.exec_driver_sql(
            "INSERT INTO trails_themes "
            "(slug, clue, explain, crossing_json, words_json, author, source, "
            "status, last_used, created_at) VALUES "
            "('rainy-day', 'Puddles and storms', 'A wet-day theme', "
            "'[\"RAINY DAY\"]', '[\"PUDDLE\", \"SHOWER\", \"DRAUGHT\"]', NULL, "
            "'seed', 'ready', '2026-12-11', '2026-12-01 00:00:00')"
        )
        sync_conn.exec_driver_sql(OLD_RENAME_CONNECTIONS_DDL)
        sync_conn.exec_driver_sql(
            "INSERT INTO puzzles (print_date, nyt_id, editor, raw_json, created_at) "
            "VALUES ('2026-12-09', 1399, 'Sam', '{}', '2026-12-09 03:05:00')"
        )
        sync_conn.exec_driver_sql(OLD_RENAME_WORDLE_DDL)
        sync_conn.exec_driver_sql(
            "INSERT INTO wordle_puzzles "
            "(print_date, solution, puzzle_number, nyt_id, editor, hints_json, "
            "artwork_path, artwork_rendition, artwork_credit, created_at) VALUES "
            "('2026-12-11', 'ZILCH', 2001, 2383, 'Sam', '{}', "
            "'/images/11wordle-review-art-2001.jpg', 'mediumSquareAt3X', 'Sam', "
            "'2026-12-11 03:05:00')"
        )
        sync_conn.exec_driver_sql(OLD_RENAME_SUDOKU_DDL)
        sync_conn.exec_driver_sql(
            "INSERT INTO sudoku_puzzles "
            "(puzzle_date, difficulty, nyt_print_date, nyt_id, version, givens_json, "
            "solution_json, hints_json, created_at) VALUES "
            "('2026-12-21', 'easy', '2026-12-20', 151879, 0, '[]', '[]', '[]', "
            "'2026-12-21 03:05:00')"
        )
        sync_conn.exec_driver_sql(DEPLOYED_W1A_LEADERBOARD_DDL)
        sync_conn.exec_driver_sql(OLD_LEADERBOARD_INDEX_DDL)
        sync_conn.exec_driver_sql(
            "INSERT INTO leaderboard_entries "
            "(puzzle_date, game, player_id, name, stars, solved, seconds, created_at) "
            "VALUES ('2026-12-12', 'trails', 'player-1', 'Alex', 2, 1, 90, "
            "'2026-12-12 10:00:00')"
        )
        sync_conn.exec_driver_sql(
            "INSERT INTO leaderboard_entries "
            "(puzzle_date, game, player_id, name, stars, solved, seconds, created_at) "
            "VALUES ('2026-12-12', 'connections', 'player-2', 'Sam', 3, 1, 120, "
            "'2026-12-12 10:01:00')"
        )
        sync_conn.exec_driver_sql(OLD_RENAME_SCRAPE_RUNS_DDL)
        sync_conn.exec_driver_sql(
            "INSERT INTO scrape_runs "
            "(puzzle_date, game, status, attempts, started_at, finished_at, error) "
            "VALUES ('2026-12-12', 'trails', 'success', 1, '2026-12-12 03:00:00', "
            "'2026-12-12 03:00:05', NULL)"
        )
        sync_conn.exec_driver_sql(
            "INSERT INTO scrape_runs "
            "(puzzle_date, game, status, attempts, started_at, finished_at, error) "
            "VALUES ('2026-12-12', 'connections', 'success', 1, "
            "'2026-12-12 03:00:00', '2026-12-12 03:00:04', NULL)"
        )

    async with engine.begin() as conn:
        await conn.run_sync(_build)
    return engine


async def _table_names(engine) -> set[str]:
    async with engine.connect() as conn:
        def _names(sync_conn):
            rows = sync_conn.exec_driver_sql(
                "SELECT name FROM sqlite_master WHERE type='table'"
            ).fetchall()
            return {row[0] for row in rows}

        return await conn.run_sync(_names)


async def test_rename_migration_preserves_every_row(tmp_path):
    """The rename migration on a copy of the deployed pre-rename schema:

    - the old game's tables are RENAMED (old names gone, rows kept);
    - the source-branded columns are RENAMED to neutral names (values kept);
    - the stored old sentinels are updated (scraped day → new sentinel, old
      game key → new game key in leaderboard + scrape runs);
    - every other row survives field for field;
    - re-running ``init_db`` is a safe no-op.
    """
    engine = await _rename_schema_engine(tmp_path)
    try:
        # Sanity: the pre-migration DB really carries the old identifiers.
        names = await _table_names(engine)
        assert {"trails_puzzles", "trails_themes"} <= names
        assert "strands_puzzles" not in names
        assert "nyt_id" in await _columns(engine, "puzzles")
        assert "nyt_print_date" in await _columns(engine, "sudoku_puzzles")

        await db.init_db(engine)

        # Tables renamed in place — the old names are gone, the rows live on.
        names = await _table_names(engine)
        assert {"strands_puzzles", "strands_themes"} <= names
        assert "trails_puzzles" not in names
        assert "trails_themes" not in names

        # Columns renamed: old source-branded names gone, neutral names present.
        for table in ("puzzles", "wordle_puzzles", "sudoku_puzzles"):
            cols = await _columns(engine, table)
            assert "nyt_id" not in cols
            assert "source_id" in cols
        sudoku_cols = await _columns(engine, "sudoku_puzzles")
        assert "nyt_print_date" not in sudoku_cols
        assert "source_print_date" in sudoku_cols

        factory = db.make_session_factory(engine)

        # The renamed game's rows survive (insertion order = id order); the
        # scraped row's sentinels were updated, the generated row is untouched.
        async with factory() as session:
            rows = (
                await session.execute(
                    select(models.StrandsPuzzle).order_by(models.StrandsPuzzle.id)
                )
            ).scalars().all()
        assert [r.puzzle_date for r in rows] == ["2026-12-12", "2026-12-11"]
        scraped, generated = rows[0], rows[1]
        assert (scraped.number, scraped.source, scraped.theme_slug) == (
            1014, "scraped", "scraped",
        )
        assert scraped.artwork_path == "/images/12strands-art-1225.jpg"
        assert scraped.artwork_rendition == "mediumSquareAt3X"
        assert (generated.number, generated.source, generated.theme_slug) == (
            1013, "generated", "rainy-day",
        )
        assert generated.seed == "rainy-day"

        async with factory() as session:
            theme = (
                await session.execute(select(models.StrandsTheme))
            ).scalar_one()
        assert theme.slug == "rainy-day"
        assert theme.last_used == "2026-12-11"
        assert theme.words_json == '["PUDDLE", "SHOWER", "DRAUGHT"]'

        # The other games' rows survive with their ids under the new column.
        async with factory() as session:
            puzzle = (
                await session.execute(select(models.Puzzle))
            ).scalar_one()
        assert (puzzle.print_date, puzzle.source_id, puzzle.editor) == (
            "2026-12-09", 1399, "Sam",
        )

        async with factory() as session:
            wordle = (
                await session.execute(select(models.WordlePuzzle))
            ).scalar_one()
        assert (wordle.solution, wordle.puzzle_number, wordle.source_id) == (
            "ZILCH", 2001, 2383,
        )

        async with factory() as session:
            sudoku = (
                await session.execute(select(models.SudokuPuzzle))
            ).scalar_one()
        assert (
            sudoku.difficulty,
            sudoku.source_print_date,
            sudoku.source_id,
        ) == ("easy", "2026-12-20", 151879)

        # The old game key was updated on leaderboard + scrape runs; the other
        # games' rows are untouched.
        async with factory() as session:
            entries = (
                await session.execute(
                    select(models.LeaderboardEntry).order_by(
                        models.LeaderboardEntry.id
                    )
                )
            ).scalars().all()
        assert [(e.game, e.name, e.stars, e.seconds) for e in entries] == [
            ("strands", "Alex", 2, 90),
            ("connections", "Sam", 3, 120),
        ]
        assert all(e.difficulty is None for e in entries)

        async with factory() as session:
            runs = (
                await session.execute(
                    select(models.ScrapeRun).order_by(models.ScrapeRun.id)
                )
            ).scalars().all()
        assert [(r.game, r.status) for r in runs] == [
            ("strands", "success"),
            ("connections", "success"),
        ]

        # Re-running init_db is a safe no-op: rows never duplicated or lost.
        await db.init_db(engine)
        await db.init_db(engine)
        async with factory() as session:
            assert (
                await session.execute(
                    select(func.count()).select_from(models.StrandsPuzzle)
                )
            ).scalar_one() == 2
            assert (
                await session.execute(
                    select(func.count()).select_from(models.LeaderboardEntry)
                )
            ).scalar_one() == 2
            assert (
                await session.execute(
                    select(func.count()).select_from(models.ScrapeRun)
                )
            ).scalar_one() == 2
    finally:
        await engine.dispose()
