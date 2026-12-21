"""Family Leaderboard (D35): today's finished games, best first.

Ranking: players who solved the puzzle come first, by **stars** (most first),
then by **difficulty** (Sudoku card S2: hard above medium, medium above easy,
"regardless how long they took"), then by **solve time** (fastest first);
players who did not solve it follow, fastest first. Equal stars, difficulty
and time share a rank ("1, 2, 2, 4"). Non-Sudoku games carry no difficulty
(NULL), so their ranking is unchanged.

Only the current puzzle day is ever shown, so the board starts empty when the
day rolls over at the scrape hour; the scheduled scrape also deletes older
days (:func:`wipe_before`).
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import date

from sqlalchemy import delete, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from app import models

TITLE = "Family Leaderboard"
MAX_STARS = 5
NAME_MAX_LENGTH = 20
# A day is the longest a game can run on one puzzle day.
MAX_SECONDS = 24 * 60 * 60
PLAYER_ID_RE = re.compile(r"^[A-Za-z0-9-]{8,64}$")
_SPACES = re.compile(r"\s+")

# S2 (card S2): Sudoku difficulty tiebreak — the harder level ranks above the
# easier at equal stars. Games without a difficulty tie at 0, so their sort
# order is exactly what it was before.
DIFFICULTY_RANK = {"easy": 1, "medium": 2, "hard": 3}


def difficulty_rank(difficulty: str | None) -> int:
    """Hard > medium > easy; NULL (every non-Sudoku row) ranks at 0."""
    return DIFFICULTY_RANK.get(difficulty or "", 0)


def clean_name(raw: str) -> str | None:
    """The app's rule: control characters dropped, spaces collapsed, 1-20 characters."""
    cleaned = _SPACES.sub(" ", "".join(ch for ch in raw if ch.isprintable() or ch == " ")).strip()
    if not cleaned or len(cleaned) > NAME_MAX_LENGTH:
        return None
    return cleaned


def result_problem(stars: int, solved: bool, seconds: int) -> str | None:
    """Why a submitted result is impossible, or None when it is fine."""
    if not 0 <= seconds <= MAX_SECONDS:
        return f"seconds must be from 0 to {MAX_SECONDS}"
    if solved and not 1 <= stars <= MAX_STARS:
        return f"a solved game has 1 to {MAX_STARS} stars"
    if not solved and stars != 0:
        return "a game that was not solved has 0 stars"
    return None


@dataclass(frozen=True)
class Row:
    name: str
    stars: int
    solved: bool
    seconds: int
    player_id: str
    order: int  # submission order, the last tiebreak (keeps the list stable)
    difficulty: str | None = None  # S2: easy|medium|hard (Sudoku); None otherwise


def _sort_key(row: Row) -> tuple:
    # S2: at equal stars the harder difficulty ranks above the easier,
    # regardless of time; NULL difficulty (non-Sudoku) ties at 0 and the
    # sort is exactly the pre-S2 key.
    return (not row.solved, -row.stars, -difficulty_rank(row.difficulty), row.seconds, row.order)


def ranked(rows: list[Row], player_id: str | None = None) -> list[dict[str, object]]:
    """Rows sorted best first, each with its shared rank and an ``is_you`` flag."""
    ordered = sorted(rows, key=_sort_key)
    out: list[dict[str, object]] = []
    rank = 0
    previous: tuple | None = None
    for position, row in enumerate(ordered, start=1):
        # S2: difficulty joins the rank key — two entries at equal stars and
        # time but different difficulty are NOT tied (the harder one strictly
        # ranks above). For non-Sudoku rows difficulty_rank is constant, so
        # rank sharing is exactly the pre-S2 behaviour.
        key = (row.solved, row.stars, difficulty_rank(row.difficulty), row.seconds)
        if key != previous:
            rank = position
            previous = key
        out.append(
            {
                "rank": rank,
                "name": row.name,
                "stars": row.stars,
                "solved": row.solved,
                "seconds": row.seconds,
                "difficulty": row.difficulty,
                "is_you": player_id is not None and row.player_id == player_id,
            }
        )
    return out


async def board(
    session: AsyncSession, puzzle_date: str, game: str, player_id: str | None = None
) -> dict[str, object]:
    """One game's board for a puzzle day (W1b: per-game — D13/D35)."""
    rows = (
        await session.execute(
            select(models.LeaderboardEntry).where(
                models.LeaderboardEntry.puzzle_date == puzzle_date,
                models.LeaderboardEntry.game == game,
            )
        )
    ).scalars().all()
    entries = ranked(
        [
            Row(r.name, r.stars, r.solved, r.seconds, r.player_id, r.id, r.difficulty)
            for r in rows
        ],
        player_id,
    )
    return {"date": puzzle_date, "title": TITLE, "entries": entries}


async def submit(
    session: AsyncSession,
    puzzle_date: str,
    game: str,
    player_id: str,
    name: str,
    stars: int,
    solved: bool,
    seconds: int,
    difficulty: str | None = None,
) -> None:
    """Record a finished game (W1b: per-game — D13/D35). A player's first
    result for the (day, game) stands; a repeat (the app retrying after a
    lost connection) changes nothing.

    S2 (card S2): Sudoku passes a ``difficulty`` — the first result per
    (day, game, player, difficulty) stands, and each completed difficulty
    gets its own entry. Non-Sudoku games pass None: the dup-check then
    matches ANY row for the (day, game, player), keeping them at exactly
    one result per (day, game, player). SQLite treats NULLs as distinct
    inside the widened (puzzle_date, game, player_id, difficulty)
    constraint, so that invariant is enforced at the DB level by the
    partial unique index (``ix_leaderboard_entries_null_dedup``, WHERE
    difficulty IS NULL — see models.py); this guard is kept as
    defense-in-depth on top of it.
    """
    conditions = [
        models.LeaderboardEntry.puzzle_date == puzzle_date,
        models.LeaderboardEntry.game == game,
        models.LeaderboardEntry.player_id == player_id,
    ]
    if difficulty is not None:
        conditions.append(models.LeaderboardEntry.difficulty == difficulty)
    # ``first`` rather than ``scalar_one_or_none``: the partial unique index
    # (``ix_leaderboard_entries_null_dedup``, on (puzzle_date, game,
    # player_id) WHERE difficulty IS NULL) guarantees at most one
    # NULL-difficulty row per (day, game, player), so this guard is
    # defense-in-depth; ``first`` keeps THIS lookup in ``submit()`` from
    # raising ``MultipleResultsFound`` over a legacy duplicate that
    # predates the index.
    existing = (
        await session.execute(
            select(models.LeaderboardEntry).where(*conditions).limit(1)
        )
    ).scalars().first()
    if existing is not None:
        return
    session.add(
        models.LeaderboardEntry(
            puzzle_date=puzzle_date,
            game=game,
            player_id=player_id,
            name=name,
            stars=stars,
            solved=solved,
            seconds=seconds,
            difficulty=difficulty,
        )
    )
    await session.commit()


async def wipe_before(
    session_factory: async_sessionmaker[AsyncSession], puzzle_day: date
) -> int:
    """Delete every leaderboard row older than *puzzle_day*; returns how many."""
    async with session_factory() as session:
        result = await session.execute(
            delete(models.LeaderboardEntry).where(
                models.LeaderboardEntry.puzzle_date < puzzle_day.isoformat()
            )
        )
        await session.commit()
        return result.rowcount or 0
