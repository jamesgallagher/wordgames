"""Async SQLAlchemy engine/session factory and DB initialisation."""

from collections.abc import AsyncIterator

from sqlalchemy.ext.asyncio import (
    AsyncEngine,
    AsyncSession,
    async_sessionmaker,
    create_async_engine,
)

from app import models  # noqa: F401  (ensure mappers are registered)
from app.config import get_settings


def make_engine(database_url: str | None = None) -> AsyncEngine:
    url = database_url or get_settings().database_url
    return create_async_engine(url)


def make_session_factory(engine: AsyncEngine) -> async_sessionmaker[AsyncSession]:
    return async_sessionmaker(engine, expire_on_commit=False)


def _table_columns(sync_conn, table: str) -> set[str]:
    rows = sync_conn.exec_driver_sql(f"PRAGMA table_info({table})").fetchall()
    return {row[1] for row in rows}


def _table_exists(sync_conn, table: str) -> bool:
    rows = sync_conn.exec_driver_sql(
        "SELECT name FROM sqlite_master WHERE type='table' AND name=?", (table,)
    ).fetchall()
    return bool(rows)


def _explicit_index_names(sync_conn, table: str) -> list[str]:
    """Names of the explicit (non-auto) indexes attached to ``table``.

    SQLite auto-indexes (``sqlite_autoindex_*``) are unnamed constraints'
    backing indexes; they follow a renamed table and never collide by name,
    so they are excluded. Explicit indexes (``ix_*`` / user ``CREATE INDEX``)
    keep their NAME when their table is renamed, which is what makes
    recreating a table from metadata fail with "index ... already exists".
    """
    rows = sync_conn.exec_driver_sql(
        "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name=? "
        "AND name NOT LIKE 'sqlite_autoindex_%'",
        (table,),
    ).fetchall()
    return [row[0] for row in rows]


def _migrate(sync_conn) -> None:
    """Lightweight in-place migrations for databases created before W1a/S1.

    ``create_all`` only creates missing tables; it never ALTERs existing ones.
    The deployed Unraid DB has ``leaderboard_entries`` (old unique constraint,
    no ``game``), ``scrape_runs`` (no ``game``) and ``trails_puzzles`` (no
    ``source``/artwork columns), so:

    - ``scrape_runs``: ``ADD COLUMN game`` is enough (constraint unchanged).
    - ``trails_puzzles``: ``ADD COLUMN source`` (+ nullable artwork columns)
      for S1's NYT Strands days (D43); existing rows keep the ``generated``
      default.
    - ``leaderboard_entries``: the unique constraint changed to
      (puzzle_date, game, player_id), which SQLite cannot ALTER — rebuild the
      table SQLite-style (rename → drop the old table's explicit indexes →
      recreate from metadata → copy rows with ``game='connections'`` → drop the
      old table). Runs inside the caller's transaction.

    The rename keeps every explicit index's NAME (it just follows the renamed
    table), so the deployed ``ix_leaderboard_entries_puzzle_date`` would
    collide with the index declared on the recreated table. Dropping *all*
    explicit indexes of the old table (whatever they are) before recreating
    makes the rebuild succeed for any pre-W1a schema, not just this one.

    Idempotent: a fresh DB (``game`` already present) is a no-op.
    """
    if _table_exists(sync_conn, "scrape_runs") and "game" not in _table_columns(
        sync_conn, "scrape_runs"
    ):
        sync_conn.exec_driver_sql(
            "ALTER TABLE scrape_runs ADD COLUMN game VARCHAR(20) DEFAULT 'connections'"
        )

    # S1 (D43): NYT Strands days live in trails_puzzles too. ``source``
    # distinguishes scraped ("nyt") from generated ("generated") rows; the
    # artwork columns are best-effort Sidekick artwork (nullable). Same
    # guarded ADD COLUMN pattern as scrape_runs above — new DBs get all
    # three from create_all, deployed DBs gain them here.
    if _table_exists(sync_conn, "trails_puzzles"):
        trails_columns = _table_columns(sync_conn, "trails_puzzles")
        if "source" not in trails_columns:
            sync_conn.exec_driver_sql(
                "ALTER TABLE trails_puzzles ADD COLUMN source "
                "VARCHAR(10) NOT NULL DEFAULT 'generated'"
            )
        if "artwork_path" not in trails_columns:
            sync_conn.exec_driver_sql(
                "ALTER TABLE trails_puzzles ADD COLUMN artwork_path TEXT"
            )
        if "artwork_rendition" not in trails_columns:
            sync_conn.exec_driver_sql(
                "ALTER TABLE trails_puzzles ADD COLUMN artwork_rendition VARCHAR(40)"
            )

    if not _table_exists(sync_conn, "leaderboard_entries"):
        return  # create_all will make it with the new schema.
    if "game" in _table_columns(sync_conn, "leaderboard_entries"):
        return

    sync_conn.exec_driver_sql(
        "ALTER TABLE leaderboard_entries RENAME TO leaderboard_entries_old"
    )
    # The rename keeps each explicit index's name on the renamed table, so
    # drop them all (any old explicit index — not just the known one) before
    # recreating from metadata, or CREATE INDEX collides on the name.
    for index_name in _explicit_index_names(sync_conn, "leaderboard_entries_old"):
        sync_conn.exec_driver_sql(f'DROP INDEX IF EXISTS "{index_name}"')
    models.LeaderboardEntry.__table__.create(sync_conn, checkfirst=True)
    sync_conn.exec_driver_sql(
        "INSERT INTO leaderboard_entries "
        "(id, puzzle_date, player_id, name, stars, solved, seconds, created_at, game) "
        "SELECT id, puzzle_date, player_id, name, stars, solved, seconds, created_at, "
        "'connections' FROM leaderboard_entries_old"
    )
    sync_conn.exec_driver_sql("DROP TABLE leaderboard_entries_old")


async def init_db(engine: AsyncEngine) -> None:
    """Create all tables declared on models.Base, then run W1a migrations."""
    async with engine.begin() as conn:
        await conn.run_sync(models.Base.metadata.create_all)
        await conn.run_sync(_migrate)


async def get_session(session_factory: async_sessionmaker[AsyncSession]) -> AsyncIterator[AsyncSession]:
    """Dependency-style session helper."""
    async with session_factory() as session:
        yield session
