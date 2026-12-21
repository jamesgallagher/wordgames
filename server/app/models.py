"""SQLAlchemy 2.0 declarative models (PLAN.md §4 Stage A item 2, decisions D5/D11)."""

from datetime import datetime, timezone

from sqlalchemy import ForeignKey, Index, Integer, String, Text, UniqueConstraint, text
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column, relationship


def _utcnow() -> datetime:
    return datetime.now(timezone.utc)


class Base(DeclarativeBase):
    pass


class Puzzle(Base):
    __tablename__ = "puzzles"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    print_date: Mapped[str] = mapped_column(String(10), unique=True)  # YYYY-MM-DD (Melbourne)
    source_id: Mapped[int] = mapped_column(Integer)  # source puzzle id
    editor: Mapped[str] = mapped_column(String(100))
    raw_json: Mapped[str] = mapped_column(Text)  # full recorded puzzle JSON
    created_at: Mapped[datetime] = mapped_column(default=_utcnow)

    categories: Mapped[list["Category"]] = relationship(
        back_populates="puzzle", cascade="all, delete-orphan"
    )
    images: Mapped[list["Image"]] = relationship(
        back_populates="puzzle", cascade="all, delete-orphan"
    )


class Category(Base):
    __tablename__ = "categories"
    __table_args__ = (UniqueConstraint("puzzle_id", "colour_index"),)

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    puzzle_id: Mapped[int] = mapped_column(ForeignKey("puzzles.id"), index=True)
    colour_index: Mapped[int] = mapped_column(Integer)  # 0=Yellow … 3=Purple (D5)
    title: Mapped[str] = mapped_column(String(100))

    puzzle: Mapped["Puzzle"] = relationship(back_populates="categories")
    words: Mapped[list["Word"]] = relationship(
        back_populates="category", cascade="all, delete-orphan"
    )
    hint_word: Mapped["HintWord | None"] = relationship(
        back_populates="category", uselist=False, cascade="all, delete-orphan"
    )


class Word(Base):
    __tablename__ = "words"
    __table_args__ = (UniqueConstraint("category_id", "content"),)

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    category_id: Mapped[int] = mapped_column(ForeignKey("categories.id"), index=True)
    content: Mapped[str] = mapped_column(String(50))
    board_position: Mapped[int] = mapped_column(Integer)  # 0–15

    category: Mapped["Category"] = relationship(back_populates="words")


class HintWord(Base):
    __tablename__ = "hint_words"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    category_id: Mapped[int] = mapped_column(
        ForeignKey("categories.id"), unique=True, index=True
    )
    word: Mapped[str] = mapped_column(String(50))  # the source's exact hint word (D11)

    category: Mapped["Category"] = relationship(back_populates="hint_word")


class Image(Base):
    __tablename__ = "images"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    puzzle_id: Mapped[int] = mapped_column(ForeignKey("puzzles.id"), index=True)
    path: Mapped[str] = mapped_column(String(500))
    rendition: Mapped[str] = mapped_column(String(100))
    credit: Mapped[str] = mapped_column(String(200), default="")
    downloaded_at: Mapped[datetime] = mapped_column(default=_utcnow)

    puzzle: Mapped["Puzzle"] = relationship(back_populates="images")


class ScrapeRun(Base):
    __tablename__ = "scrape_runs"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    puzzle_date: Mapped[str] = mapped_column(String(10), index=True)
    game: Mapped[str] = mapped_column(String(20), default="connections")  # W1a: per-game scrape runs
    status: Mapped[str] = mapped_column(String(20), default="pending")  # pending/success/failed
    attempts: Mapped[int] = mapped_column(Integer, default=0)
    started_at: Mapped[datetime] = mapped_column(default=_utcnow)
    finished_at: Mapped[datetime | None] = mapped_column(default=None)
    error: Mapped[str | None] = mapped_column(Text, default=None)


class Admin(Base):
    __tablename__ = "admins"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    email: Mapped[str] = mapped_column(String(200), unique=True)
    created_at: Mapped[datetime] = mapped_column(default=_utcnow)

    sessions: Mapped[list["Session"]] = relationship(
        back_populates="admin", cascade="all, delete-orphan"
    )


class OtpCode(Base):
    __tablename__ = "otp_codes"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    email: Mapped[str] = mapped_column(String(200), index=True)
    code_hash: Mapped[str] = mapped_column(String(200))
    expires_at: Mapped[datetime] = mapped_column()
    attempts: Mapped[int] = mapped_column(Integer, default=0)
    consumed_at: Mapped[datetime | None] = mapped_column(default=None)
    created_at: Mapped[datetime] = mapped_column(default=_utcnow)


class Session(Base):
    __tablename__ = "sessions"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    admin_id: Mapped[int] = mapped_column(ForeignKey("admins.id"), index=True)
    refresh_token_hash: Mapped[str] = mapped_column(String(200))
    client: Mapped[str] = mapped_column(String(200), default="")
    created_at: Mapped[datetime] = mapped_column(default=_utcnow)
    last_used_at: Mapped[datetime | None] = mapped_column(default=None)
    revoked_at: Mapped[datetime | None] = mapped_column(default=None)

    admin: Mapped["Admin"] = relationship(back_populates="sessions")


class LeaderboardEntry(Base):
    """One player's finished game on the Family Leaderboard (D35).

    ``player_id`` is a random id the app makes on first open (no sign-in);
    it is never shown. One row per player per puzzle day per game (W1a);
    Sudoku (card S2) additionally holds **one row per completed
    difficulty** — ``difficulty`` is ``easy``/``medium``/``hard`` for
    Sudoku and NULL for every other game.

    NOTE on uniqueness: SQLite treats NULLs as DISTINCT inside a unique
    constraint, so widening it to (puzzle_date, game, player_id, difficulty)
    enforces one-row-per-difficulty for Sudoku but CANNOT deduplicate the
    NULL-difficulty rows of the other games. A PARTIAL unique index
    (``ix_leaderboard_entries_null_dedup``, ``WHERE difficulty IS NULL``)
    restores the DB-level backstop for exactly those rows: one row per
    (puzzle_date, game, player_id) whenever ``difficulty`` is NULL. Sudoku
    rows (``difficulty`` set) are untouched by the partial index and stay
    governed by the widened table constraint. ``leaderboard.submit``'s
    application-level guard is KEPT as defense-in-depth — the first result
    per (puzzle_date, game, player_id) stands for these NULL-difficulty rows,
    and per (puzzle_date, game, player_id, difficulty) for Sudoku; the index
    is the backstop, not a replacement. See
    ``db._migrate`` for the table rebuild that widened the constraint and
    the idempotent branch that adds the partial index on deployed
    databases.
    """

    __tablename__ = "leaderboard_entries"
    __table_args__ = (
        UniqueConstraint("puzzle_date", "game", "player_id", "difficulty"),
        # S2 follow-up: DB-level dedup backstop for NULL-difficulty rows
        # (SQLite treats NULLs as distinct inside UniqueConstraint). Sudoku
        # rows are excluded by the WHERE clause and stay governed by the
        # widened table constraint above.
        Index(
            "ix_leaderboard_entries_null_dedup",
            "puzzle_date",
            "game",
            "player_id",
            unique=True,
            sqlite_where=text("difficulty IS NULL"),
        ),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    puzzle_date: Mapped[str] = mapped_column(String(10), index=True)  # YYYY-MM-DD
    game: Mapped[str] = mapped_column(String(20), default="connections")  # W1a: per-game boards
    difficulty: Mapped[str | None] = mapped_column(
        String(10), nullable=True
    )  # S2: easy|medium|hard (Sudoku only; NULL for all other games)
    player_id: Mapped[str] = mapped_column(String(64))
    name: Mapped[str] = mapped_column(String(40))
    stars: Mapped[int] = mapped_column(Integer)
    solved: Mapped[bool] = mapped_column()
    seconds: Mapped[int] = mapped_column(Integer)
    created_at: Mapped[datetime] = mapped_column(default=_utcnow)


class WordlePuzzle(Base):
    """One daily Wordle puzzle (W1a — scrape + storage layer).

    ``solution`` is stored UPPERCASE (the review article's spoiler text is
    uppercase; the svc endpoint is lowercase). ``hints_json`` holds the two
    non-spoiler clues and the parsed spoiler:

    ``{"hints": [{"clue": "...", "answer": "..."}, ...],
       "spoiler": {"word": "ZILCH", "text": "Today's word is ..."}}``
    """

    __tablename__ = "wordle_puzzles"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    print_date: Mapped[str] = mapped_column(String(10), unique=True)  # YYYY-MM-DD (Melbourne)
    solution: Mapped[str] = mapped_column(String(5))  # UPPERCASE
    puzzle_number: Mapped[int] = mapped_column(Integer)  # svc ``days_since_launch``
    source_id: Mapped[int] = mapped_column(Integer)  # svc ``id``
    editor: Mapped[str] = mapped_column(String(100))
    hints_json: Mapped[str] = mapped_column(Text)  # JSON (shape in docstring above)
    artwork_path: Mapped[str] = mapped_column(String(500))
    artwork_rendition: Mapped[str] = mapped_column(String(100))
    artwork_credit: Mapped[str] = mapped_column(String(200), default="")
    created_at: Mapped[datetime] = mapped_column(default=_utcnow)


# Releases are not stored here: the published APK is described by
# RELEASES_DIR/wordgames.json (app/releases.py, D32). Databases created before
# D32 keep an unused ``releases`` table; nothing reads it.


class StrandsTheme(Base):
    """One Strands theme bank entry (D42; plan §5.1).

    ``source`` is ``"seed"`` for the shipped bank (``app/strands/data/
    themes.json``) or ``"family"`` for themes written on the admin page —
    family themes live only here, never in the repository. ``status`` is
    ``draft``, ``ready`` or ``retired``; only ready themes are scheduled.
    """

    __tablename__ = "strands_themes"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    slug: Mapped[str] = mapped_column(String(60), unique=True)
    clue: Mapped[str] = mapped_column(String(100))
    explain: Mapped[str] = mapped_column(String(200))
    crossing_json: Mapped[str] = mapped_column(Text)  # ["RAINY DAY", ...]
    words_json: Mapped[str] = mapped_column(Text)  # ["PUDDLE", ...]
    author: Mapped[str | None] = mapped_column(String(40), nullable=True)
    source: Mapped[str] = mapped_column(String(10), default="seed")
    status: Mapped[str] = mapped_column(String(10), default="ready")
    last_used: Mapped[str | None] = mapped_column(String(10), nullable=True)  # YYYY-MM-DD
    created_at: Mapped[datetime] = mapped_column(default=_utcnow)


class StrandsPuzzle(Base):
    """One day's Strands board (D42; plan §4; D43 — scraped source days).

    ``board_json`` is the board payload (clue, rows, crossing, themes,
    valid_words, author) and ``hints_json`` the four lightbulb rows. A puzzle
    is frozen once ``served_at`` is set: it is never regenerated.

    ``source`` is ``generated`` (our own theme bank) or ``scraped`` (the
    daily source board, D43). Scraped rows carry sentinels for the generator
    columns (``theme_slug="scraped"``, ``seed=<date>``,
    ``generator_version=0``) and store the Sidekick artwork best-effort
    (``artwork_path``/``artwork_rendition`` nullable; credits are never
    stored — D43 privacy).
    """

    __tablename__ = "strands_puzzles"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    puzzle_date: Mapped[str] = mapped_column(String(10), unique=True)  # YYYY-MM-DD
    number: Mapped[int] = mapped_column(Integer)
    theme_slug: Mapped[str] = mapped_column(String(60))
    board_json: Mapped[str] = mapped_column(Text)
    hints_json: Mapped[str] = mapped_column(Text)
    seed: Mapped[str] = mapped_column(String(40))
    generator_version: Mapped[int] = mapped_column(Integer)
    served_at: Mapped[datetime | None] = mapped_column(nullable=True)
    source: Mapped[str] = mapped_column(
        String(10), default="generated", server_default="generated"
    )
    artwork_path: Mapped[str | None] = mapped_column(Text, nullable=True)
    artwork_rendition: Mapped[str | None] = mapped_column(String(40), nullable=True)
    created_at: Mapped[datetime] = mapped_column(default=_utcnow)


class SudokuPuzzle(Base):
    """One difficulty's daily Sudoku puzzle (card S1 — plan §4.2).

    One row per **(Melbourne puzzle_date, difficulty)** — a day ships easy,
    medium and hard together (research/sudoku-plan.md §1). ``puzzle_date``
    is OUR canonical day D; ``source_print_date`` is the source's print date
    on the recorded page (D−1 at the 03:00 scrape, D for a daytime manual
    run — plan §2). ``givens_json``/``solution_json`` are the 81-int grids
    (0 = blank); ``hints_json`` is the source's ordered blank-cell reveal
    order, stored so the in-app hint reveals cells in the source's exact
    order (the D11 parallel). There is no artwork for Sudoku (plan §1).
    """

    __tablename__ = "sudoku_puzzles"
    __table_args__ = (UniqueConstraint("puzzle_date", "difficulty"),)

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    puzzle_date: Mapped[str] = mapped_column(String(10), index=True)  # YYYY-MM-DD (Melbourne day D)
    difficulty: Mapped[str] = mapped_column(String(10))  # easy | medium | hard
    source_print_date: Mapped[str] = mapped_column(String(10))  # the source's print date (D−1 at scrape time)
    source_id: Mapped[int] = mapped_column(Integer)  # source puzzle id
    version: Mapped[int] = mapped_column(Integer)  # source correction version
    givens_json: Mapped[str] = mapped_column(Text)  # puzzle[81], 0 = blank
    solution_json: Mapped[str] = mapped_column(Text)  # solution[81], validated 1–9
    hints_json: Mapped[str] = mapped_column(Text)  # the source's ordered blank-cell reveal order
    created_at: Mapped[datetime] = mapped_column(default=_utcnow)
