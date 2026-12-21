"""Async SQLAlchemy engine/session factory and DB initialisation."""

import logging
from collections.abc import AsyncIterator

from sqlalchemy.ext.asyncio import (
    AsyncEngine,
    AsyncSession,
    async_sessionmaker,
    create_async_engine,
)

from app import models  # noqa: F401  (ensure mappers are registered)
from app.config import get_settings

logger = logging.getLogger(__name__)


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


# S2 follow-up: the partial unique index that restores the DB-level dedup
# backstop for NULL-difficulty (non-Sudoku) leaderboard rows. SQLite treats
# NULLs as DISTINCT inside a unique constraint, so the widened S2 constraint
# (puzzle_date, game, player_id, difficulty) alone cannot reject duplicate
# NULL rows — this index does, for rows WHERE difficulty IS NULL only. The
# name matches the Index declared on models.LeaderboardEntry so a recreated
# table and a migrated one agree.
NULL_DEDUP_INDEX = "ix_leaderboard_entries_null_dedup"


def _ensure_null_dedup_index(sync_conn) -> None:
    """Create the partial unique index if absent (idempotent).

    A deployed post-S2 database may already hold the duplicate NULL rows
    this backstop exists to prevent (the S2 reviewer's concurrent-submit
    race). ``CREATE UNIQUE INDEX`` would then fail and ``init_db`` would
    crash, so pre-existing duplicates are removed first — keeping the LOWEST
    id per (puzzle_date, game, player_id), i.e. the first result, which is
    exactly what ``leaderboard.submit``'s guard already enforces.
    """
    existing = sync_conn.exec_driver_sql(
        "SELECT name FROM sqlite_master WHERE type='index' AND name=?",
        (NULL_DEDUP_INDEX,),
    ).fetchall()
    if existing:
        return  # Index present: no-op (idempotent).
    sync_conn.exec_driver_sql(
        "DELETE FROM leaderboard_entries "
        "WHERE difficulty IS NULL AND id NOT IN ("
        "SELECT MIN(id) FROM leaderboard_entries "
        "WHERE difficulty IS NULL "
        "GROUP BY puzzle_date, game, player_id)"
    )
    sync_conn.exec_driver_sql(
        f'CREATE UNIQUE INDEX "{NULL_DEDUP_INDEX}" ON leaderboard_entries '
        "(puzzle_date, game, player_id) WHERE difficulty IS NULL"
    )


def _rebuild_leaderboard(sync_conn, copy_sql: str) -> None:
    """Rebuild ``leaderboard_entries`` from the CURRENT model metadata.

    SQLite cannot ALTER a unique constraint, so the table is rebuilt
    SQLite-style: rename → drop the old table's explicit indexes (renaming
    keeps their names, which would collide with the recreated table's) →
    recreate from metadata → copy the rows with *copy_sql* → drop the old
    table. Shared by the W1a (``game``) and S2 (``difficulty``) rebuilds.
    Runs inside the caller's transaction.
    """
    sync_conn.exec_driver_sql(
        "ALTER TABLE leaderboard_entries RENAME TO leaderboard_entries_old"
    )
    for index_name in _explicit_index_names(sync_conn, "leaderboard_entries_old"):
        sync_conn.exec_driver_sql(f'DROP INDEX IF EXISTS "{index_name}"')
    models.LeaderboardEntry.__table__.create(sync_conn, checkfirst=True)
    sync_conn.exec_driver_sql(copy_sql)
    sync_conn.exec_driver_sql("DROP TABLE leaderboard_entries_old")


def _rename_table(sync_conn, old: str, new: str) -> None:
    """Rename ``old`` → ``new`` in place (game/table renames).

    ``init_db`` runs ``create_all`` BEFORE ``_migrate``, so on a deployed old
    database the NEW table already exists (empty, from the current metadata)
    while the old table holds the real rows:

    - old missing → nothing to do (fresh database: ``create_all`` made *new*).
    - new missing → plain rename.
    - BOTH exist and *new* is EMPTY → drop the empty new table, then rename.
    - BOTH exist and *new* has rows → ambiguous state (two histories merged);
      log a warning and leave both tables alone — deterministic and safe:
      no data is ever dropped or merged by guesswork.
    """
    if not _table_exists(sync_conn, old):
        return
    if not _table_exists(sync_conn, new):
        sync_conn.exec_driver_sql(f'ALTER TABLE "{old}" RENAME TO "{new}"')
        return
    row_count = sync_conn.exec_driver_sql(
        f'SELECT COUNT(*) FROM "{new}"'
    ).fetchone()[0]
    if row_count == 0:
        sync_conn.exec_driver_sql(f'DROP TABLE "{new}"')
        sync_conn.exec_driver_sql(f'ALTER TABLE "{old}" RENAME TO "{new}"')
    else:
        logger.warning(
            "migration: both %s and %s exist and %s holds rows — leaving both "
            "tables untouched (ambiguous state; inspect manually)",
            old, new, new,
        )


def _rename_column(sync_conn, table: str, old: str, new: str) -> None:
    """Rename a column in place (``ALTER TABLE ... RENAME COLUMN``, SQLite ≥
    3.25), guarded so a current database is a no-op."""
    if not _table_exists(sync_conn, table):
        return
    columns = _table_columns(sync_conn, table)
    if old in columns and new not in columns:
        sync_conn.exec_driver_sql(
            f'ALTER TABLE "{table}" RENAME COLUMN "{old}" TO "{new}"'
        )


def _update_values(sync_conn, table: str, column: str, old: str, new: str) -> None:
    """``UPDATE table SET column=new WHERE column=old``, guarded."""
    if not _table_exists(sync_conn, table):
        return
    if column not in _table_columns(sync_conn, table):
        return
    sync_conn.exec_driver_sql(
        f'UPDATE "{table}" SET "{column}" = ? WHERE "{column}" = ?', (new, old)
    )


def _migrate(sync_conn) -> None:
    """Lightweight in-place migrations for deployed databases.

    ``create_all`` only creates missing tables; it never ALTERs existing ones.
    A deployed Unraid DB may predate any of these changes, so:

    - **Strands rename (2026-12):** the game formerly keyed under the old
      name is keyed ``strands``. The old puzzle/theme tables are RENAMED to
      ``strands_puzzles``/``strands_themes`` (``_rename_table``), the old
      source-branded column names are renamed to ``source_id``/
      ``source_print_date`` (``_rename_column``), and the stored scraped-day
      sentinels and game keys are updated to their new values
      (``_update_values``). The statements below name the old identifiers —
      that is what performs the rename.
    - ``scrape_runs``: ``ADD COLUMN game`` is enough (constraint unchanged).
    - ``strands_puzzles``: ``ADD COLUMN source`` (+ nullable artwork columns)
      for the scraped source days (D43); existing rows keep the ``generated``
      default. Runs AFTER the table rename, so it targets whichever name the
      table ended up with.
    - ``leaderboard_entries``: the unique constraint changed twice — W1a to
      (puzzle_date, game, player_id), S2 to (puzzle_date, game, player_id,
      difficulty) for Sudoku's per-difficulty entries. SQLite cannot ALTER a
      constraint → rebuild the table SQLite-style (``_rebuild_leaderboard``).
      A pre-W1a DB (no ``game``) is rebuilt in one pass (the recreate uses the
      CURRENT metadata, so it gains ``game`` AND ``difficulty`` at once); a
      post-W1a deployed DB (``game``, no ``difficulty``) gets the S2 rebuild,
      copying every row across with ``difficulty=NULL``.

    The rename keeps every explicit index's NAME (it just follows the renamed
    table), so the deployed ``ix_leaderboard_entries_puzzle_date`` would
    collide with the index declared on the recreated table. Dropping *all*
    explicit indexes of the old table (whatever they are) before recreating
    makes the rebuild succeed for any pre-W1a schema, not just this one.

    Idempotent: every step is guarded (table/column presence, row counts), so
    a current DB only gets the S2 follow-up partial unique index if it is
    missing — ``_ensure_null_dedup_index`` guards on index absence, dedupes
    any pre-existing NULL-difficulty duplicates (keeping the first result),
    and re-running is a no-op.
    """
    if _table_exists(sync_conn, "scrape_runs") and "game" not in _table_columns(
        sync_conn, "scrape_runs"
    ):
        sync_conn.exec_driver_sql(
            "ALTER TABLE scrape_runs ADD COLUMN game VARCHAR(20) DEFAULT 'connections'"
        )

    # Strands rename: the old table names are renamed in place BEFORE the
    # column-add step below, which then targets ``strands_puzzles`` whatever
    # name the table ended up with (see ``_rename_table`` for the both-exist
    # rules).
    _rename_table(sync_conn, "trails_puzzles", "strands_puzzles")
    _rename_table(sync_conn, "trails_themes", "strands_themes")

    # S1 (D43): scraped source days live in strands_puzzles too. ``source``
    # distinguishes scraped ("scraped") from generated ("generated") rows; the
    # artwork columns are best-effort Sidekick artwork (nullable). Same
    # guarded ADD COLUMN pattern as scrape_runs above — new DBs get all
    # three from create_all, deployed DBs gain them here.
    if _table_exists(sync_conn, "strands_puzzles"):
        strands_columns = _table_columns(sync_conn, "strands_puzzles")
        if "source" not in strands_columns:
            sync_conn.exec_driver_sql(
                "ALTER TABLE strands_puzzles ADD COLUMN source "
                "VARCHAR(10) NOT NULL DEFAULT 'generated'"
            )
        if "artwork_path" not in strands_columns:
            sync_conn.exec_driver_sql(
                "ALTER TABLE strands_puzzles ADD COLUMN artwork_path TEXT"
            )
        if "artwork_rendition" not in strands_columns:
            sync_conn.exec_driver_sql(
                "ALTER TABLE strands_puzzles ADD COLUMN artwork_rendition VARCHAR(40)"
            )

    # Column renames (source-branded names → neutral ones): the stored column
    # names followed the source's branding; the game's own vocabulary is
    # neutral now. The old names appear only in these statements.
    _rename_column(sync_conn, "puzzles", "nyt_id", "source_id")
    _rename_column(sync_conn, "wordle_puzzles", "nyt_id", "source_id")
    _rename_column(sync_conn, "sudoku_puzzles", "nyt_id", "source_id")
    _rename_column(sync_conn, "sudoku_puzzles", "nyt_print_date", "source_print_date")

    # Stored sentinel values from the old naming (guarded, idempotent).
    _update_values(sync_conn, "strands_puzzles", "source", "nyt", "scraped")
    _update_values(sync_conn, "strands_puzzles", "theme_slug", "nyt", "scraped")
    _update_values(sync_conn, "leaderboard_entries", "game", "trails", "strands")
    _update_values(sync_conn, "scrape_runs", "game", "trails", "strands")

    if not _table_exists(sync_conn, "leaderboard_entries"):
        return  # create_all will make it with the new schema.
    columns = _table_columns(sync_conn, "leaderboard_entries")
    if "difficulty" in columns:
        # Current schema: ``game`` and ``difficulty`` are both present. The
        # S2 follow-up partial unique index (NULL-difficulty dedup backstop)
        # is added here for databases created after S2 but before that card —
        # the rebuilds below recreate the table from CURRENT metadata, so the
        # index arrives with them and this call is then a no-op.
        _ensure_null_dedup_index(sync_conn)
        return

    if "game" in columns:
        # S2 (card S2): the Sudoku leaderboard needs one row per
        # (player, difficulty), so the deployed table (post-W1a: ``game``,
        # unique on (puzzle_date, game, player_id)) is rebuilt with the
        # widened constraint. Every existing row copies across with
        # ``difficulty=NULL`` — non-Sudoku games keep exactly one result per
        # player-day (``leaderboard.submit``'s guard plus the partial unique
        # index below; SQLite treats NULLs as distinct inside a unique
        # constraint, so the widened constraint alone cannot deduplicate
        # them).
        _rebuild_leaderboard(
            sync_conn,
            "INSERT INTO leaderboard_entries "
            "(id, puzzle_date, game, player_id, name, stars, solved, seconds, "
            "created_at, difficulty) "
            "SELECT id, puzzle_date, game, player_id, name, stars, solved, "
            "seconds, created_at, NULL FROM leaderboard_entries_old",
        )
        _ensure_null_dedup_index(sync_conn)
        return

    # Pre-W1a: no ``game`` column either. The rebuild recreates the table
    # from the CURRENT metadata, so it gains ``game`` AND ``difficulty`` in
    # one pass; rows copy across tagged as a Connections game.
    _rebuild_leaderboard(
        sync_conn,
        "INSERT INTO leaderboard_entries "
        "(id, puzzle_date, player_id, name, stars, solved, seconds, created_at, game) "
        "SELECT id, puzzle_date, player_id, name, stars, solved, seconds, created_at, "
        "'connections' FROM leaderboard_entries_old",
    )
    _ensure_null_dedup_index(sync_conn)


async def init_db(engine: AsyncEngine) -> None:
    """Create all tables declared on models.Base, then run the in-place migrations."""
    async with engine.begin() as conn:
        await conn.run_sync(models.Base.metadata.create_all)
        await conn.run_sync(_migrate)


async def get_session(session_factory: async_sessionmaker[AsyncSession]) -> AsyncIterator[AsyncSession]:
    """Dependency-style session helper."""
    async with session_factory() as session:
        yield session
