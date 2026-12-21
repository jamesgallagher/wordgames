"""Daily Strands scrape pipeline (card S1 — D43, research §1–§5).

Mirrors the Wordle pipeline (``app.wordle``): fetch the svc puzzle JSON →
validate (research §2.1) → fetch the Strands Sidekick article for the
artwork (BEST-EFFORT) → download → persist via ``models.StrandsPuzzle`` with
``source="scraped"``.

Differences from the other games (research §1.1):
- an unpublished date comes back as HTTP **404** with ``{"status": "ERROR"}``
  (Wordle returns 200 + ERROR), so the non-2xx check must come first;
- the Sidekick artwork is best-effort: any failure logs a warning and the
  puzzle is still persisted (``image_url: null`` downstream, D43);
- the article's own hints are NOT parsed (no ``ExperimentalBlock_Reveal``
  blocks); the four lightbulb rows are derived from the board (research §4.2);
- credits (``editor``/``constructors``) are parsed and DISCARDED — never
  stored, never returned (D43 privacy decision).

All shared helpers are imported from ``app.scraper`` (source_base,
ScraperError, JSON-LD/og:image artwork, image download) — nothing is
duplicated.

Testability rules (AGENTS.md D26): only the HTTP boundary
(``httpx.AsyncClient`` with an injectable ``MockTransport``) is mockable.
Parsers and SQLite storage are real.
"""

import json
import logging
import string
from dataclasses import dataclass
from datetime import date, timedelta
from pathlib import Path
from urllib.parse import urlparse

import httpx
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app import models
from app.scraper import (
    PermanentScrapeError,
    ScraperError,
    _artwork_from_ld_json,
    _og_image,
    download_image,
)
from app.scraper import source_base

logger = logging.getLogger(__name__)

# Strands #1 was published 2024-03-04; the daily number is 1 + days since
# then (research §3 — verified against the source's Sidekick numbering, NOT
# the payload's internal ``id``).
STRANDS_LAUNCH_DATE = date(2024, 3, 4)

BOARD_ROWS = 8
BOARD_COLS = 6
_BOARD_CELLS = BOARD_ROWS * BOARD_COLS
_LETTERS = frozenset(string.ascii_uppercase)


# --------------------------------------------------------------------------
# Parsed results
# --------------------------------------------------------------------------


@dataclass(frozen=True)
class Crossing:
    word: str  # concatenated spangram, e.g. "HIGHANDDRY"
    display: str  # as shipped — no spaced form exists in the source (D43)
    cells: tuple[tuple[int, int], ...]  # [row, col] in spelling order


@dataclass(frozen=True)
class Theme:
    word: str
    cells: tuple[tuple[int, int], ...]  # [row, col] in spelling order


@dataclass(frozen=True)
class ParsedStrands:
    clue: str
    rows: tuple[str, ...]  # 8 rows × 6 letters, verbatim from startingBoard
    crossing: Crossing
    themes: tuple[Theme, ...]  # stable length sort of the source's themeWords order
    valid_words: tuple[str, ...]  # solutions, unfiltered (research §2.2)
    number: int  # the daily Strands number (1 + days since launch)


# --------------------------------------------------------------------------
# URL construction
# --------------------------------------------------------------------------


def strands_puzzle_url(puzzle_date: date) -> str:
    """Puzzle JSON endpoint for a Melbourne puzzle date (research §1)."""
    return f"{source_base()}/svc/strands/v2/{puzzle_date.isoformat()}.json"


def puzzle_number(puzzle_date: date) -> int:
    """The daily Strands number: #1 = 2024-03-04 (research §3)."""
    return 1 + (puzzle_date - STRANDS_LAUNCH_DATE).days


def sidekick_url(number: int, puzzle_date: date) -> str:
    """Strands Sidekick article URL; the URL date is the puzzle date − 1.

    Date segments use the source's canonical slash form (``/2026/12/11/`` —
    D27, same rule as ``scraper.companion_url``); the hyphen form 404s.
    """
    url_date = puzzle_date - timedelta(days=1)
    return (
        f"{source_base()}/{url_date.year}/{url_date.month:02d}/{url_date.day:02d}/crosswords/"
        f"strands-sidekick-{number}.html"
    )


# --------------------------------------------------------------------------
# Fetching
# --------------------------------------------------------------------------


async def fetch_strands_json(client: httpx.AsyncClient, puzzle_date: date) -> dict:
    """Fetch and sanity-check the Strands svc JSON.

    Unpublished dates come back as HTTP 404 with ``{"status": "ERROR"}``
    (unlike Wordle's 200 + ERROR), so the non-2xx check comes FIRST.
    """
    response = await client.get(strands_puzzle_url(puzzle_date))
    if not response.is_success:
        raise ScraperError(
            f"strands fetch failed: HTTP {response.status_code} for {response.request.url}"
        )
    payload = response.json()
    if payload.get("status") != "OK":
        raise ScraperError(
            f"strands puzzle not published for {puzzle_date.isoformat()}: "
            f"status {payload.get('status')!r}"
        )
    if payload.get("printDate") != puzzle_date.isoformat():
        raise ScraperError(
            f"strands printDate mismatch: {payload.get('printDate')!r} "
            f"!= {puzzle_date.isoformat()!r}"
        )
    return payload


async def fetch_sidekick_artwork(
    client: httpx.AsyncClient,
    number: int,
    puzzle_date: date,
    images_dir: str | Path,
) -> tuple[Path, str] | None:
    """Best-effort Sidekick artwork: ``(path, rendition)`` or ``None``.

    ANY failure — HTTP, parse, download — logs a warning and returns
    ``None``; the puzzle must still persist (D43, research §4.2). The
    filename comes from the parsed URL path, never constructed (same rule
    as ``scrape_wordle_date``).
    """
    url = sidekick_url(number, puzzle_date)
    try:
        response = await client.get(url)
        if not response.is_success:
            raise ScraperError(
                f"sidekick fetch failed: HTTP {response.status_code} for {url}"
            )
        html = response.text
        artwork = _artwork_from_ld_json(html)
        if artwork is not None:
            artwork_url, _credit = artwork
        else:
            og = _og_image(html)
            if og is None:
                raise ScraperError(
                    "no artwork URL found: neither JSON-LD mediumSquareAt3X "
                    "nor og:image"
                )
            artwork_url = og
        # Never construct the artwork URL or its filename (wordle.py rule).
        filename = Path(urlparse(artwork_url).path).name
        if not filename:
            raise ScraperError(f"sidekick artwork URL has no filename: {artwork_url}")
        image_path = await download_image(
            client, artwork_url, Path(images_dir) / filename
        )
        rendition = image_path.stem.rsplit("-", 1)[-1]
        return image_path, rendition
    except Exception as exc:  # best-effort boundary: never fail the scrape
        logger.warning("strands sidekick artwork unavailable for %s: %s",
                       puzzle_date.isoformat(), exc)
        return None


# --------------------------------------------------------------------------
# Puzzle JSON parsing + validation (research §2.1)
# --------------------------------------------------------------------------


def _require(payload: dict, key: str) -> object:
    value = payload.get(key)
    if value is None:
        raise PermanentScrapeError(f"strands payload is missing {key!r}")
    return value


def _validate_board(starting_board: object) -> tuple[str, ...]:
    """8 rows of exactly 6 letters, A–Z (research §2.1 rule 1)."""
    if not isinstance(starting_board, list) or len(starting_board) != BOARD_ROWS:
        raise PermanentScrapeError(
            f"strands board must have {BOARD_ROWS} rows, "
            f"got {len(starting_board) if isinstance(starting_board, list) else starting_board!r}"
        )
    rows: list[str] = []
    for index, row in enumerate(starting_board):
        if not isinstance(row, str) or len(row) != BOARD_COLS:
            raise PermanentScrapeError(
                f"strands board row {index} must be {BOARD_COLS} letters: {row!r}"
            )
        if not set(row) <= _LETTERS:
            raise PermanentScrapeError(f"strands board row {index} is not A–Z: {row!r}")
        rows.append(row)
    return tuple(rows)


def _validate_cell(cell: object, label: str) -> tuple[int, int]:
    if (
        not isinstance(cell, (list, tuple))
        or len(cell) != 2
        or not isinstance(cell[0], int)
        or not isinstance(cell[1], int)
    ):
        raise PermanentScrapeError(f"strands {label} cell is not a [row, col] pair: {cell!r}")
    row, col = cell
    if not (0 <= row < BOARD_ROWS and 0 <= col < BOARD_COLS):
        raise PermanentScrapeError(
            f"strands {label} cell [{row}, {col}] is off the board"
        )
    return row, col


def _validate_path(
    rows: tuple[str, ...], coords: object, word: str, label: str
) -> tuple[tuple[int, int], ...]:
    """Cells spelling *word*: consecutive 8-adjacent, never repeating a cell,
    and the BOARD LETTERS at those cells equal the word in order
    (research §2.1 rules 2–3 — a structurally valid path over the wrong
    letters is an unsolvable board and must be rejected)."""
    if not isinstance(coords, list) or len(coords) != len(word):
        raise PermanentScrapeError(
            f"strands {label} {word!r} has {len(coords) if isinstance(coords, list) else coords!r} "
            f"cells, expected {len(word)}"
        )
    cells: list[tuple[int, int]] = []
    seen: set[tuple[int, int]] = set()
    for index, cell in enumerate(coords):
        row, col = _validate_cell(cell, label)
        if index > 0:
            prev_row, prev_col = cells[index - 1]
            if max(abs(row - prev_row), abs(col - prev_col)) != 1:
                raise PermanentScrapeError(
                    f"strands {label} {word!r} cells [{prev_row}, {prev_col}] and "
                    f"[{row}, {col}] are not 8-adjacent"
                )
        if (row, col) in seen:
            raise PermanentScrapeError(
                f"strands {label} {word!r} repeats cell [{row}, {col}]"
            )
        seen.add((row, col))
        cells.append((row, col))
    spelled = "".join(rows[row][col] for row, col in cells)
    if spelled != word.upper():
        raise PermanentScrapeError(
            f"strands {label} {word!r} cells spell {spelled!r}, not the word "
            f"(ordered letters must match)"
        )
    return tuple(cells)


def _validate_opposite_sides(cells: tuple[tuple[int, int], ...]) -> None:
    """The spangram touches two opposite sides (research §2.1 rule 4)."""
    rows = {row for row, _ in cells}
    cols = {col for _, col in cells}
    if not ((0 in rows and BOARD_ROWS - 1 in rows)
            or (0 in cols and BOARD_COLS - 1 in cols)):
        raise PermanentScrapeError(
            "strands spangram does not touch two opposite sides "
            f"(rows {sorted(rows)}, cols {sorted(cols)})"
        )


def _validate_tiling(theme_cells: list[tuple[tuple[int, int], ...]],
                     crossing_cells: tuple[tuple[int, int], ...]) -> None:
    """Answers + spangram tile all 48 cells exactly once (§2.1 rule 5)."""
    all_cells = [cell for path in theme_cells for cell in path] + list(crossing_cells)
    if len(all_cells) < _BOARD_CELLS:
        raise PermanentScrapeError(
            f"strands answers leave {len(all_cells)} of {_BOARD_CELLS} cells "
            f"covered — the board is not tiled"
        )
    if len(set(all_cells)) != len(all_cells):
        raise PermanentScrapeError("strands answer cells overlap — the board is not tiled")


def _validate_solutions(solutions: object, theme_words: list[str]) -> tuple[str, ...]:
    """Non-empty, every entry ≥4 letters (§2.1 rule 6); returns the valid words.

    A theme word missing from ``solutions`` is NOT a rejection (D55): the
    source's 2026-12-16 board shipped ``PENNYSAVER`` as a theme word that its
    own dictionary lacks. The answer paths are already proven against the
    board letters and the tiling, so the board is sound; the missing theme
    words are appended to the valid words (with a warning) so the dictionary
    always holds every answer. The spangram stays absent, as the source ships
    it — the engine checks answer cells before the word list.
    """
    if not isinstance(solutions, list) or not solutions:
        raise PermanentScrapeError("strands solutions list is empty or missing")
    for entry in solutions:
        if not isinstance(entry, str) or len(entry) < 4:
            raise PermanentScrapeError(
                f"strands solutions entry is not 4+ letters: {entry!r}"
            )
    solution_set = set(solutions)
    missing = [word for word in theme_words if word not in solution_set]
    if missing:
        logger.warning(
            "strands theme word(s) %s missing from the source's solutions; "
            "added to the valid words", ", ".join(missing),
        )
    return tuple(solutions) + tuple(missing)


def parse_strands(payload: dict, puzzle_date: date) -> ParsedStrands:
    """Parse + validate the v2 Strands puzzle JSON (research §2, §2.1).

    ``printDate`` must equal the requested date. Credits (``editor``,
    ``constructors``) are read only to prove they exist, then discarded —
    never stored, never returned (D43). Themes are a STABLE sort of the
    source's ``themeWords`` by length, so ties keep the source's order
    (research §4.1).
    """
    if payload.get("printDate") != puzzle_date.isoformat():
        raise ScraperError(
            f"strands printDate mismatch: {payload.get('printDate')!r} "
            f"!= {puzzle_date.isoformat()!r}"
        )

    # Credits: present in the payload, parsed and DISCARDED (D43).
    _require(payload, "editor")
    _require(payload, "constructors")

    rows = _validate_board(_require(payload, "startingBoard"))

    raw_theme_words = _require(payload, "themeWords")
    if not isinstance(raw_theme_words, list) or not raw_theme_words:
        raise PermanentScrapeError("strands themeWords is empty or missing")
    theme_words: list[str] = []
    for word in raw_theme_words:
        if not isinstance(word, str) or not word:
            raise PermanentScrapeError(f"strands theme word is not a string: {word!r}")
        theme_words.append(word)

    raw_theme_coords = _require(payload, "themeCoords")
    if not isinstance(raw_theme_coords, dict):
        raise PermanentScrapeError("strands themeCoords is missing or not an object")

    spangram = _require(payload, "spangram")
    if not isinstance(spangram, str) or not spangram:
        raise PermanentScrapeError(f"strands spangram is not a string: {spangram!r}")
    crossing_cells = _validate_path(
        rows, _require(payload, "spangramCoords"), spangram, "spangram"
    )
    _validate_opposite_sides(crossing_cells)

    # Stable length sort: ties keep the source's themeWords order (research §4.1).
    ordered_words = sorted(theme_words, key=len)
    themes: list[Theme] = []
    theme_cells: list[tuple[tuple[int, int], ...]] = []
    for word in ordered_words:
        coords = raw_theme_coords.get(word)
        if coords is None:
            raise PermanentScrapeError(f"strands themeCoords is missing {word!r}")
        cells = _validate_path(rows, coords, word, "theme")
        themes.append(Theme(word=word, cells=cells))
        theme_cells.append(cells)

    _validate_tiling(theme_cells, crossing_cells)
    valid_words = _validate_solutions(_require(payload, "solutions"), theme_words)

    clue = _require(payload, "clue")
    if not isinstance(clue, str):
        raise PermanentScrapeError(f"strands clue is not a string: {clue!r}")

    return ParsedStrands(
        clue=clue,
        rows=rows,
        crossing=Crossing(word=spangram, display=spangram, cells=crossing_cells),
        themes=tuple(themes),
        valid_words=valid_words,
        number=puzzle_number(puzzle_date),
    )


# --------------------------------------------------------------------------
# Derived lightbulb rows (research §4.2)
# --------------------------------------------------------------------------


def derived_hint_rows(puzzle: ParsedStrands) -> list[dict[str, str]]:
    """The four lightbulb rows, gentle → strong, derived from the board.

    The Sidekick page's own hints are NOT parsed (no structured field);
    there is no "The theme" row on scraped days because the JSON ships no
    plain-language theme explanation (research §4.2).
    """
    words = [theme.word for theme in puzzle.themes]
    lengths = sorted(len(word) for word in words)
    initials = sorted(word[0] for word in words)
    word_label = "theme word" if len(words) == 1 else "theme words"
    return [
        {
            "label": "Word count",
            "answer": f"{len(words)} {word_label} plus the crossing word",
        },
        {"label": "Word lengths", "answer": ", ".join(str(n) for n in lengths)},
        {"label": "First letters", "answer": ", ".join(initials)},
        {"label": "Crossing word", "answer": puzzle.crossing.display},
    ]


# --------------------------------------------------------------------------
# Persist + orchestrate
# --------------------------------------------------------------------------


def _board_json(puzzle: ParsedStrands) -> str:
    """The stored board payload (handover ``board_json`` shape, research §5).

    ``author`` is null: credits are never stored (D43). No ``date``/``number``
    keys — the API adds those around the stored JSON.
    """
    return json.dumps(
        {
            "clue": puzzle.clue,
            "rows": list(puzzle.rows),
            "crossing": {
                "word": puzzle.crossing.word,
                "display": puzzle.crossing.display,
                "cells": [[row, col] for row, col in puzzle.crossing.cells],
            },
            "themes": [
                {"word": theme.word, "cells": [[row, col] for row, col in theme.cells]}
                for theme in puzzle.themes
            ],
            "valid_words": list(puzzle.valid_words),
            "author": None,
        }
    )


async def scrape_strands_date(
    session: AsyncSession,
    client: httpx.AsyncClient,
    puzzle_date: date,
    images_dir: str | Path,
) -> models.StrandsPuzzle:
    """Scrape one Strands puzzle date end-to-end and persist it. Idempotent.

    Freeze rule (research §5): a row whose ``served_at`` is set is NEVER
    overwritten — it is returned unchanged. An unserved row (e.g. a
    generated fallback) is replaced by the scraped board.
    """
    existing = (
        await session.execute(
            select(models.StrandsPuzzle).where(
                models.StrandsPuzzle.puzzle_date == puzzle_date.isoformat()
            )
        )
    ).scalar_one_or_none()
    if existing is not None and existing.served_at is not None:
        return existing  # frozen — served days never change

    payload = await fetch_strands_json(client, puzzle_date)
    puzzle = parse_strands(payload, puzzle_date)
    artwork = await fetch_sidekick_artwork(
        client, puzzle.number, puzzle_date, images_dir
    )

    board_json = _board_json(puzzle)
    hints_json = json.dumps(derived_hint_rows(puzzle))
    artwork_path = str(artwork[0]) if artwork is not None else None
    artwork_rendition = artwork[1] if artwork is not None else None

    if existing is None:
        row = models.StrandsPuzzle(
            puzzle_date=puzzle_date.isoformat(),
            number=puzzle.number,
            theme_slug="scraped",
            board_json=board_json,
            hints_json=hints_json,
            seed=puzzle_date.isoformat(),
            generator_version=0,
            source="scraped",
            artwork_path=artwork_path,
            artwork_rendition=artwork_rendition,
        )
        session.add(row)
    else:
        existing.number = puzzle.number
        existing.theme_slug = "scraped"
        existing.board_json = board_json
        existing.hints_json = hints_json
        existing.seed = puzzle_date.isoformat()
        existing.generator_version = 0
        existing.source = "scraped"
        if artwork is not None:
            # Best-effort miss (Sidekick 404 / download failure) must NOT
            # wipe artwork a previous scrape already stored.
            existing.artwork_path = artwork_path
            existing.artwork_rendition = artwork_rendition
        row = existing

    await session.commit()
    return row
