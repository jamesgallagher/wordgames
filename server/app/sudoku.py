"""Daily Sudoku scrape pipeline (card S1 — server data layer).

One fetch of the source's Sudoku page (``{PUZZLE_SOURCE_URL}/puzzles/sudoku``)
embeds ALL THREE puzzles (easy/medium/hard) in ``window.gameData = {...}`` —
a JS object literal parsed with the D28 pattern (``json.JSONDecoder().raw_decode``,
trailing ``;`` tolerated, value-position ``undefined``/``NaN``/``Infinity``
→ ``null``; the literal rewriting is ``scraper._js_literals_to_json``).

Each difficulty is validated (research/sudoku-plan.md §1/§4.1): ``puzzle``
and ``solution`` are 81-int lists, ``solution`` is a valid sudoku (every
row/col/box is 1–9), the givens equal the solution at those cells, and
``hints`` is an ordered permutation of the blank-cell indices (the source's
cell-reveal order). Any violation of PUBLISHED content raises
``PermanentScrapeError`` (D55 — the daily job stops retrying). HTTP
errors, a stale or missing ``print_date``, and a page that is not yet
fully published all raise ``ScraperError`` (retryable — a later attempt
may see the right day).

Timing (plan §2): the source publishes the next Sudoku the night before, so
at the 03:00 Melbourne scrape the page still shows date D−1 — that puzzle is
stored as OUR date D. The scraper accepts ``print_date`` ∈ {D, D−1} (the
scheduled 03:00 run sees D−1; a daytime manual run sees D) and retries on
any older date, so a stale page is never silently stored.

There is NO artwork for Sudoku (plan §1) — no image download step; the
``images_dir`` argument exists only to match the ``jobs.GAMES`` signature.

Testability rules (AGENTS.md D26): only the HTTP boundary
(``httpx.AsyncClient`` with an injectable ``MockTransport``) is mockable.
Parsers and SQLite storage are real.
"""

import json
from dataclasses import dataclass
from datetime import date, timedelta

import httpx
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app import models
from app.scraper import (
    PermanentScrapeError,
    ScraperError,
    _js_literals_to_json,
    source_base,
)

# The difficulties the source ships together on the page, easiest first.
DIFFICULTIES: tuple[str, ...] = ("easy", "medium", "hard")

_GAME_DATA_MARKER = "window.gameData"


# --------------------------------------------------------------------------
# Parsed results
# --------------------------------------------------------------------------


@dataclass(frozen=True)
class ParsedSudokuDifficulty:
    difficulty: str  # easy | medium | hard
    source_id: int  # puzzle_id
    version: int  # source correction version
    source_print_date: str  # the source's print_date (D−1 at the 03:00 scrape)
    givens: tuple[int, ...]  # 81 ints, 0 = blank
    solution: tuple[int, ...]  # 81 ints, 1–9
    hints: tuple[int, ...]  # the source's ordered blank-cell reveal order


@dataclass(frozen=True)
class SudokuScrapeResult:
    date: date  # the Melbourne puzzle day D we stored the puzzles for
    source_print_date: str  # the source's print_date on the recorded page
    difficulties: tuple[ParsedSudokuDifficulty, ...]


# --------------------------------------------------------------------------
# URL construction + fetching
# --------------------------------------------------------------------------


def sudoku_page_url() -> str:
    """The single page embedding all three difficulties (plan §1)."""
    return f"{source_base()}/puzzles/sudoku"


async def fetch_sudoku_html(client: httpx.AsyncClient) -> str:
    """Fetch the Sudoku page HTML; non-2xx is retryable (``ScraperError``)."""
    url = sudoku_page_url()
    response = await client.get(url)
    if not response.is_success:
        raise ScraperError(f"sudoku fetch failed: HTTP {response.status_code} for {url}")
    return response.text


# --------------------------------------------------------------------------
# Parsing (D28) + validation (D55)
# --------------------------------------------------------------------------


def parse_game_data(html: str) -> dict:
    """Extract the ``window.gameData = {...};`` JS object literal (D28)."""
    marker = html.find(_GAME_DATA_MARKER)
    if marker == -1:
        raise ScraperError(f"sudoku page has no {_GAME_DATA_MARKER}")
    brace = html.find("{", marker)
    if brace == -1:
        raise ScraperError(f"{_GAME_DATA_MARKER} is not followed by an object")
    blob = _js_literals_to_json(html[brace:])
    try:
        data, _ = json.JSONDecoder().raw_decode(blob)
    except json.JSONDecodeError as exc:
        raise ScraperError(f"could not parse {_GAME_DATA_MARKER}: {exc}") from exc
    if not isinstance(data, dict):
        raise ScraperError(f"{_GAME_DATA_MARKER} did not parse to an object")
    return data


def _parse_int_list(what: str, value: object, *, low: int, high: int) -> list[int]:
    """An 81-int list with every value in [low, high] — else the published
    data is invalid (``PermanentScrapeError``, D55). ``bool`` is not an int
    here (``isinstance(True, int)`` is True in Python)."""
    if not isinstance(value, list) or len(value) != 81:
        raise PermanentScrapeError(
            f"sudoku {what} is not an 81-item list: got "
            f"{value if not isinstance(value, list) else f'{len(value)} items'}"
        )
    for item in value:
        if isinstance(item, bool) or not isinstance(item, int):
            raise PermanentScrapeError(f"sudoku {what} contains a non-integer: {item!r}")
        if not low <= item <= high:
            raise PermanentScrapeError(
                f"sudoku {what} contains out-of-range value {item} (expected {low}–{high})"
            )
    return list(value)


def _is_valid_sudoku(solution: list[int]) -> bool:
    """Every row, column and 3×3 box holds exactly the digits 1–9."""
    for start in range(0, 81, 9):
        if sorted(solution[start : start + 9]) != list(range(1, 10)):
            return False
    for col in range(9):
        if sorted(solution[row * 9 + col] for row in range(9)) != list(range(1, 10)):
            return False
    for box_row in range(3):
        for box_col in range(3):
            cells = [
                solution[(box_row * 3 + r) * 9 + (box_col * 3) + c]
                for r in range(3)
                for c in range(3)
            ]
            if sorted(cells) != list(range(1, 10)):
                return False
    return True


def parse_difficulty(obj: object, difficulty: str) -> ParsedSudokuDifficulty:
    """Validate one difficulty's published object (plan §4.1).

    Any violation of content the source has already published raises
    ``PermanentScrapeError`` (D55): the daily job must not retry a payload
    that will come back the same.
    """
    if not isinstance(obj, dict):
        raise PermanentScrapeError(
            f"sudoku {difficulty} is not an object: {obj!r}"
        )
    puzzle_data = obj.get("puzzle_data")
    if not isinstance(puzzle_data, dict):
        raise PermanentScrapeError(
            f"sudoku {difficulty} has no puzzle_data object: {puzzle_data!r}"
        )

    source_id = obj.get("puzzle_id")
    if isinstance(source_id, bool) or not isinstance(source_id, int):
        raise PermanentScrapeError(
            f"sudoku {difficulty} puzzle_id is not an integer: {source_id!r}"
        )
    version = obj.get("version")
    if isinstance(version, bool) or not isinstance(version, int):
        raise PermanentScrapeError(
            f"sudoku {difficulty} version is not an integer: {version!r}"
        )
    print_date = obj.get("print_date")
    if not isinstance(print_date, str):
        # A missing/non-string print_date means we cannot tell whether the
        # page is the right day or is not yet published — retryable, never
        # permanent (a later attempt may see the right day).
        raise ScraperError(
            f"sudoku {difficulty} print_date is missing or not a string: {print_date!r}"
        )

    givens = _parse_int_list(f"{difficulty} puzzle", puzzle_data.get("puzzle"), low=0, high=9)
    solution = _parse_int_list(
        f"{difficulty} solution", puzzle_data.get("solution"), low=1, high=9
    )
    if not _is_valid_sudoku(solution):
        raise PermanentScrapeError(
            f"sudoku {difficulty} solution is not a valid sudoku "
            "(a row, column or box is not 1–9)"
        )
    for index, (given, solved) in enumerate(zip(givens, solution)):
        if given != 0 and given != solved:
            raise PermanentScrapeError(
                f"sudoku {difficulty} given at cell {index} ({given}) does not "
                f"match the solution ({solved})"
            )

    hints = puzzle_data.get("hints")
    if not isinstance(hints, list):
        raise PermanentScrapeError(
            f"sudoku {difficulty} hints is not a list: {hints!r}"
        )
    for hint in hints:
        if isinstance(hint, bool) or not isinstance(hint, int):
            raise PermanentScrapeError(
                f"sudoku {difficulty} hints contains a non-integer: {hint!r}"
            )
    blanks = [i for i, given in enumerate(givens) if given == 0]
    if len(hints) != len(blanks) or sorted(hints) != sorted(blanks):
        raise PermanentScrapeError(
            f"sudoku {difficulty} hints is not a permutation of the "
            f"{len(blanks)} blank-cell indices (got {len(hints)} entries)"
        )

    return ParsedSudokuDifficulty(
        difficulty=difficulty,
        source_id=source_id,
        version=version,
        source_print_date=print_date,
        givens=tuple(givens),
        solution=tuple(solution),
        hints=tuple(hints),
    )


def parse_sudoku(data: dict) -> tuple[ParsedSudokuDifficulty, ...]:
    """Parse + validate all three difficulties from a ``gameData`` object."""
    parsed = []
    for difficulty in DIFFICULTIES:
        if difficulty not in data:
            # A partially-published page can be missing one difficulty and
            # complete on a later attempt — retryable, never permanent.
            raise ScraperError(
                f"sudoku page is missing the {difficulty} difficulty"
            )
        parsed.append(parse_difficulty(data[difficulty], difficulty))
    return tuple(parsed)


# --------------------------------------------------------------------------
# Persist + orchestrate
# --------------------------------------------------------------------------


def _allowed_print_dates(puzzle_date: date) -> tuple[str, str]:
    """The source print dates a scrape for *puzzle_date* may see (plan §2).

    At the 03:00 Melbourne scrape the page still shows D−1 (the source releases
    the next puzzle the night before, 10 PM/6 PM ET); a daytime manual run sees
    D. Any older date means a stale page — retryable, never stored.
    """
    return (
        (puzzle_date - timedelta(days=1)).isoformat(),
        puzzle_date.isoformat(),
    )


async def scrape_sudoku_date(
    session: AsyncSession,
    client: httpx.AsyncClient,
    puzzle_date: date,
    images_dir: str | None = None,
) -> SudokuScrapeResult:
    """Scrape one Sudoku day end-to-end and persist it. Idempotent.

    Fetches the single page, parses + validates all three difficulties, and
    upserts three ``SudokuPuzzle`` rows — one per (Melbourne puzzle_date,
    difficulty) — mirroring ``wordle.scrape_wordle_date``. There is no
    artwork to download (plan §1); *images_dir* only matches the
    ``jobs.GAMES`` call signature.
    """
    html = await fetch_sudoku_html(client)
    data = parse_game_data(html)
    difficulties = parse_sudoku(data)

    allowed = _allowed_print_dates(puzzle_date)
    for difficulty in difficulties:
        if difficulty.source_print_date not in allowed:
            # Stale/not-yet-published page: retryable (ScraperError), never
            # PermanentScrapeError — a later attempt may see the right day.
            raise ScraperError(
                f"sudoku print_date mismatch: {difficulty.source_print_date!r} is not "
                f"one of {allowed} for puzzle date {puzzle_date.isoformat()}"
            )

    for difficulty in difficulties:
        existing = (
            await session.execute(
                select(models.SudokuPuzzle).where(
                    models.SudokuPuzzle.puzzle_date == puzzle_date.isoformat(),
                    models.SudokuPuzzle.difficulty == difficulty.difficulty,
                )
            )
        ).scalar_one_or_none()
        fields = {
            "source_print_date": difficulty.source_print_date,
            "source_id": difficulty.source_id,
            "version": difficulty.version,
            "givens_json": json.dumps(list(difficulty.givens)),
            "solution_json": json.dumps(list(difficulty.solution)),
            "hints_json": json.dumps(list(difficulty.hints)),
        }
        if existing is None:
            session.add(
                models.SudokuPuzzle(
                    puzzle_date=puzzle_date.isoformat(),
                    difficulty=difficulty.difficulty,
                    **fields,
                )
            )
        else:
            for key, value in fields.items():
                setattr(existing, key, value)

    await session.commit()

    return SudokuScrapeResult(
        date=puzzle_date,
        source_print_date=difficulties[0].source_print_date,
        difficulties=difficulties,
    )
