"""Migration tests (card W1a): the deployed Unraid DB predates the ``game``
columns and the new leaderboard unique constraint. ``db.init_db`` must migrate
it in place — idempotently and inside a transaction — using a real temp SQLite.

The OLD schema is built with raw DDL (exactly what ``create_all`` produced
before W1a), then ``init_db`` runs and the new behaviour is asserted through
the ORM.
"""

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
    finally:
        await engine.dispose()


async def test_migration_new_unique_constraint_per_game(tmp_path):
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
            await session.commit()

        # A duplicate (puzzle_date, game, player_id) is still rejected.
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

        # New unique constraint (puzzle_date, game, player_id): the same
        # date+player under two DIFFERENT games is allowed...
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

        # ...but a duplicate (puzzle_date, game, player_id) triple is rejected.
        async with factory() as session:
            session.add(
                models.LeaderboardEntry(
                    puzzle_date="2026-12-11", game="connections",
                    player_id="player-2", name="Sam", stars=2,
                    solved=False, seconds=300,
                )
            )
            with pytest.raises(IntegrityError):
                await session.commit()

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
        assert count == 3  # 1 migrated + 2 new, never duplicated or lost
    finally:
        await engine.dispose()
