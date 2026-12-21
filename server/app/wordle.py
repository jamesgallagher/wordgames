"""Daily Wordle scrape pipeline (card W1a — data layer).

Mirrors the Connections pipeline (``app.scraper``) but for Wordle: fetch the
svc puzzle JSON → parse → fetch + parse the "Wordle Review" hint article →
verify the spoiler word against the svc solution → download the artwork →
persist via ``models.WordlePuzzle``.

All parsing helpers are imported from ``app.scraper`` (D28 preloaded-data
parsing, JSON-LD/og:image artwork, image download) — nothing is duplicated.

Testability rules (AGENTS.md D26): only the HTTP boundary
(``httpx.AsyncClient`` with an injectable ``MockTransport``) is mockable.
Parsers and SQLite storage are real.
"""

import json
import re
from dataclasses import dataclass
from datetime import date, timedelta
from pathlib import Path
from urllib.parse import urlparse

import httpx
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app import models
from app.scraper import (
    REVEAL_BLOCK_TYPE,
    ScraperError,
    _artwork_from_ld_json,
    _extract_preloaded_data,
    _iter_dicts,
    _og_image,
    download_image,
)
from app.scraper import source_base

# The Wordle Review article has EXACTLY three reveal blocks: two clues with
# answers, and one spoiler whose ``answer`` is empty (the word + definition
# live in the concatenated content text nodes).
EXPECTED_REVEAL_BLOCKS = 3

# "Today's word is ZILCH, ..." — the apostrophe is U+2019 (curly) in the
# article text, normalised to a straight quote before matching.
_SPOILER_WORD_RE = re.compile(r"word\s+is\s+([A-Z]+)")


# --------------------------------------------------------------------------
# Parsed results
# --------------------------------------------------------------------------


@dataclass(frozen=True)
class ParsedWordle:
    solution: str  # UPPERCASE (svc returns lowercase)
    puzzle_number: int  # svc ``days_since_launch`` (e.g. 2001)
    source_id: int  # svc ``id`` (e.g. 2383)
    editor: str


@dataclass(frozen=True)
class ParsedWordleReview:
    hints: tuple[tuple[str, str], ...]  # (clue, answer) in document order
    spoiler_word: str
    spoiler_text: str  # full concatenated spoiler content text
    artwork_url: str
    artwork_credit: str = ""


@dataclass(frozen=True)
class WordleScrapeResult:
    date: date
    solution: str
    puzzle_number: int
    hints: tuple[tuple[str, str], ...]
    image_path: Path


# --------------------------------------------------------------------------
# URL construction
# --------------------------------------------------------------------------


def wordle_puzzle_url(puzzle_date: date) -> str:
    """Puzzle JSON endpoint for a Melbourne puzzle date."""
    return f"{source_base()}/svc/wordle/v2/{puzzle_date.isoformat()}.json"


def wordle_review_url(puzzle_number: int, puzzle_date: date) -> str:
    """Wordle Review article URL; the URL date is the puzzle date − 1.

    The article number is the svc endpoint's ``days_since_launch`` (no anchor
    arithmetic, unlike Connections). Date segments use the source's canonical
    slash form (``/2026/12/10/`` — decision D27, same style as
    ``scraper.companion_url``).
    """
    url_date = puzzle_date - timedelta(days=1)
    return (
        f"{source_base()}/{url_date.year}/{url_date.month:02d}/{url_date.day:02d}/crosswords/"
        f"wordle-review-{puzzle_number}.html"
    )


# --------------------------------------------------------------------------
# Fetching
# --------------------------------------------------------------------------


async def fetch_wordle_json(client: httpx.AsyncClient, puzzle_date: date) -> dict:
    """Fetch and sanity-check the Wordle svc JSON.

    Unlike Connections there is no ``status`` field on success; when a date is
    not published the source returns HTTP 200 with ``{"status": "ERROR", ...}``,
    so both that and a missing/invalid ``solution`` raise ``ScraperError``.
    """
    response = await client.get(wordle_puzzle_url(puzzle_date))
    if not response.is_success:
        raise ScraperError(
            f"wordle fetch failed: HTTP {response.status_code} for {response.request.url}"
        )
    payload = response.json()
    if payload.get("status") == "ERROR" or "solution" not in payload:
        raise ScraperError(
            f"wordle puzzle not published for {puzzle_date.isoformat()}: "
            f"status {payload.get('status')!r}"
        )
    if payload.get("print_date") != puzzle_date.isoformat():
        raise ScraperError(
            f"wordle print_date mismatch: {payload.get('print_date')!r} "
            f"!= {puzzle_date.isoformat()!r}"
        )
    return payload


async def fetch_wordle_review(
    client: httpx.AsyncClient, puzzle_number: int, puzzle_date: date
) -> str:
    """Fetch the Wordle Review article HTML for a puzzle date."""
    url = wordle_review_url(puzzle_number, puzzle_date)
    response = await client.get(url)
    if not response.is_success:
        raise ScraperError(f"review fetch failed: HTTP {response.status_code} for {url}")
    return response.text


# --------------------------------------------------------------------------
# Puzzle JSON parsing
# --------------------------------------------------------------------------


def parse_wordle(payload: dict) -> ParsedWordle:
    """Parse the v2 Wordle puzzle JSON (no categories — just the metadata)."""
    solution = payload.get("solution")
    if not isinstance(solution, str) or len(solution) != 5 or not solution.isalpha():
        raise ScraperError(
            f"wordle solution is not a 5-letter word: {solution!r}"
        )
    return ParsedWordle(
        solution=solution.upper(),
        puzzle_number=payload["days_since_launch"],
        source_id=payload["id"],
        editor=payload["editor"],
    )


# --------------------------------------------------------------------------
# Review HTML parsing
# --------------------------------------------------------------------------


def _block_inner(block: dict) -> dict | None:
    """A reveal block's ``data`` field is a JSON *string* — parse it."""
    raw = block.get("data")
    if not isinstance(raw, str):
        return None
    try:
        inner = json.loads(raw)
    except json.JSONDecodeError:
        return None
    return inner if isinstance(inner, dict) else None


def _concat_content_text(content: object) -> str:
    """Concatenate every ``text`` node in a block's nested ``content`` tree."""
    parts: list[str] = []
    for node in _iter_dicts(content):
        text = node.get("text")
        if isinstance(text, str):
            parts.append(text)
    return "".join(parts)


def parse_wordle_review(html: str) -> ParsedWordleReview:
    """Parse hints + spoiler + artwork from a recorded Wordle Review page.

    Reveal blocks are found by matching the ``dataType`` FIELD against
    ``REVEAL_BLOCK_TYPE`` (not a substring — ``ExperimentalBlock_Reveal_
    paragraph`` also contains it). A block with a non-empty ``answer`` is a
    hint; the empty-``answer`` block is the spoiler, whose word + definition
    live in its concatenated content text (U+2019 normalised to ``'``).
    Artwork prefers the JSON-LD ``mediumSquareAt3X`` rendition, falling back
    to ``og:image`` (same as ``parse_companion``).
    """
    data = _extract_preloaded_data(html)

    hints: list[tuple[str, str]] = []
    spoiler_word: str | None = None
    spoiler_text: str = ""
    block_count = 0

    for block in _iter_dicts(data):
        if block.get("dataType") != REVEAL_BLOCK_TYPE:
            continue
        block_count += 1
        inner = _block_inner(block)
        if inner is None:
            raise ScraperError(f"reveal block has no parseable data: {block_count}")
        answer = inner.get("answer")
        if isinstance(answer, str) and answer:
            hints.append((inner.get("clue", ""), answer))
        else:
            raw_text = _concat_content_text(inner.get("content", []))
            spoiler_text = raw_text.replace("\u2019", "'")
            match = _SPOILER_WORD_RE.search(spoiler_text)
            if match is None:
                raise ScraperError(
                    "spoiler reveal block contains no \"word is <ANSWER>\" text"
                )
            spoiler_word = match.group(1)

    if block_count != EXPECTED_REVEAL_BLOCKS:
        raise ScraperError(
            f"expected {EXPECTED_REVEAL_BLOCKS} {REVEAL_BLOCK_TYPE} blocks in the "
            f"Wordle Review page, found {block_count}"
        )
    if spoiler_word is None:
        raise ScraperError("Wordle Review page has no spoiler reveal block")
    if len(hints) != EXPECTED_REVEAL_BLOCKS - 1:
        raise ScraperError(
            f"expected {EXPECTED_REVEAL_BLOCKS - 1} hint reveal blocks, found {len(hints)}"
        )

    artwork = _artwork_from_ld_json(html)
    if artwork is not None:
        artwork_url, credit = artwork
    else:
        og = _og_image(html)
        if og is None:
            raise ScraperError(
                "no artwork URL found: neither JSON-LD mediumSquareAt3X nor og:image"
            )
        artwork_url, credit = og, ""

    return ParsedWordleReview(
        hints=tuple(hints),
        spoiler_word=spoiler_word,
        spoiler_text=spoiler_text,
        artwork_url=artwork_url,
        artwork_credit=credit,
    )


def verify_review(review: ParsedWordleReview, solution: str) -> None:
    """Cross-check the two sources: the spoiler word must equal the solution."""
    if review.spoiler_word.upper() != solution.upper():
        raise ScraperError(
            f"review spoiler word {review.spoiler_word!r} does not match "
            f"svc solution {solution!r}"
        )


# --------------------------------------------------------------------------
# Persist + orchestrate
# --------------------------------------------------------------------------


def _hints_json(review: ParsedWordleReview) -> str:
    return json.dumps(
        {
            "hints": [{"clue": clue, "answer": answer} for clue, answer in review.hints],
            "spoiler": {"word": review.spoiler_word, "text": review.spoiler_text},
        }
    )


async def scrape_wordle_date(
    session: AsyncSession,
    client: httpx.AsyncClient,
    puzzle_date: date,
    images_dir: str | Path,
) -> WordleScrapeResult:
    """Scrape one Wordle puzzle date end-to-end and persist it. Idempotent."""
    payload = await fetch_wordle_json(client, puzzle_date)
    puzzle = parse_wordle(payload)

    html = await fetch_wordle_review(client, puzzle.puzzle_number, puzzle_date)
    review = parse_wordle_review(html)
    verify_review(review, puzzle.solution)

    images = Path(images_dir)
    images.mkdir(parents=True, exist_ok=True)
    # Never construct the artwork URL or its filename — the filename prefix uses
    # the puzzle date's day while the folder uses the publish date (a different
    # convention from Connections), so the filename must come from the parsed
    # URL. An empty basename means the article is malformed.
    filename = Path(urlparse(review.artwork_url).path).name
    if not filename:
        raise ScraperError(
            f"wordle artwork URL has no filename: {review.artwork_url}"
        )
    image_path = await download_image(client, review.artwork_url, images / filename)
    rendition = image_path.stem.rsplit("-", 1)[-1]

    print_date = puzzle_date.isoformat()
    existing = (
        await session.execute(
            select(models.WordlePuzzle).where(
                models.WordlePuzzle.print_date == print_date
            )
        )
    ).scalar_one_or_none()
    if existing is None:
        session.add(
            models.WordlePuzzle(
                print_date=print_date,
                solution=puzzle.solution,
                puzzle_number=puzzle.puzzle_number,
                source_id=puzzle.source_id,
                editor=puzzle.editor,
                hints_json=_hints_json(review),
                artwork_path=str(image_path),
                artwork_rendition=rendition,
                artwork_credit=review.artwork_credit,
            )
        )
    else:
        existing.solution = puzzle.solution
        existing.puzzle_number = puzzle.puzzle_number
        existing.source_id = puzzle.source_id
        existing.editor = puzzle.editor
        existing.hints_json = _hints_json(review)
        existing.artwork_path = str(image_path)
        existing.artwork_rendition = rendition
        existing.artwork_credit = review.artwork_credit

    await session.commit()

    return WordleScrapeResult(
        date=puzzle_date,
        solution=puzzle.solution,
        puzzle_number=puzzle.puzzle_number,
        hints=review.hints,
        image_path=image_path,
    )
