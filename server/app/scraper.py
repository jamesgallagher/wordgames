"""Daily Connections scrape pipeline (Stage A2 — PLAN.md §3, §4 item 3).

One Melbourne puzzle date flows through: fetch puzzle JSON → parse → fetch +
verify companion page → parse hint words + artwork → download artwork →
persist via the Stage A1 models.

Testability rules (AGENTS.md): only the HTTP boundary (``httpx.AsyncClient``
with an injectable ``MockTransport``) and the clock (``melbourne_today``
takes a callable) are mockable. Parsers, SQLite storage and the companion
anchor arithmetic are real. No retry logic here — Stage A3 owns it.
"""

import json
import re
from dataclasses import dataclass
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Callable, Iterator
from urllib.parse import urlparse
from zoneinfo import ZoneInfo

import httpx
from sqlalchemy import delete as sa_delete
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app import models
from app.config import get_settings


def source_base() -> str:
    """The configured puzzle source's base URL (``PUZZLE_SOURCE_URL``).

    Every scrape module builds its URLs from this. Blank/absent configuration
    is NOT a startup error (the server still serves cached puzzles and the
    admin page): the first URL construction fails with a RETRYABLE
    ``ScraperError``, so the existing retry/backoff/alert path handles it.
    """
    base = get_settings().puzzle_source_url.strip().rstrip("/")
    if not base:
        raise ScraperError(
            "PUZZLE_SOURCE_URL is not configured; cannot fetch puzzle data"
        )
    return base

# Companion anchor (research §5c): puzzle 2026-12-09 ↔ companion No. 1277,
# incrementing by 1 per day.
COMPANION_ANCHOR_DATE = date(2026, 12, 9)
COMPANION_ANCHOR_NUMBER = 1277

REVEAL_BLOCK_TYPE = "ExperimentalBlock_Reveal"
SQUARE_RENDITION = "mediumSquareAt3X"  # 1800×1800 square — best for the app hint (D3)

# Hardcoded so the title check never depends on the process locale.
_MONTH_NAMES = (
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)

_PRELOADED_MARKER = "window.__preloadedData"
_TITLE_RE = re.compile(r"<title[^>]*>(.*?)</title>", re.S | re.I)
_META_TAG_RE = re.compile(r"<meta\b[^>]*>", re.I)
_LD_JSON_RE = re.compile(
    r"""<script[^>]+type=["']application/ld\+json["'][^>]*>(.*?)</script>""",
    re.S | re.I,
)
# The source's preloaded payload is a JS object literal: it contains bare
# ``undefined``/``NaN`` tokens where JSON requires ``null``. These are
# rewritten by a string-aware scanner (``_js_literals_to_json``), never by a
# lookbehind regex: a regex also rewrites the same words *inside* quoted
# strings and corrupts the payload's text (Stage A2 review finding).
_JS_NON_JSON_TOKENS = frozenset({"undefined", "NaN", "Infinity"})
_JS_VALUE_SEPARATORS = frozenset(":,[")


class ScraperError(Exception):
    """Raised for any failure inside the scrape pipeline."""


class PermanentScrapeError(ScraperError):
    """The published payload itself is invalid, so fetching it again returns
    the same bad data: the daily job stops retrying and goes straight to the
    game's final-failure path (D55). Raise it only for checks on content the
    source has already published — never for HTTP errors, "not published yet",
    or a date mismatch, which can clear on a later attempt."""


class CompanionMismatch(ScraperError):
    """The fetched companion page does not mention the expected puzzle date."""


# --------------------------------------------------------------------------
# Parsed results
# --------------------------------------------------------------------------


@dataclass(frozen=True)
class ParsedWord:
    content: str
    board_position: int  # 0–15 starting board cell


@dataclass(frozen=True)
class ParsedCategory:
    colour_index: int  # 0=Yellow … 3=Purple, from JSON category order (D5)
    title: str
    words: tuple[ParsedWord, ...]


@dataclass(frozen=True)
class ParsedPuzzle:
    source_id: int
    editor: str
    categories: tuple[ParsedCategory, ...]  # JSON order = difficulty order


@dataclass(frozen=True)
class ParsedCompanion:
    hint_words: tuple[str, ...]  # colour index 0–3; the source's exact words (D11)
    artwork_url: str
    artwork_credit: str = ""


@dataclass(frozen=True)
class ScrapeResult:
    date: date
    source_id: int
    hint_words: tuple[str, ...]
    image_path: Path


# --------------------------------------------------------------------------
# URL construction
# --------------------------------------------------------------------------


def puzzle_url(date: date) -> str:
    """Puzzle JSON endpoint for a Melbourne puzzle date (research §3)."""
    return f"{source_base()}/svc/connections/v2/{date.isoformat()}.json"


def companion_number(date: date) -> int:
    """Companion article number for a puzzle date (anchor + daily increment)."""
    return COMPANION_ANCHOR_NUMBER + (date - COMPANION_ANCHOR_DATE).days


def companion_url(date: date, companion_number: int) -> str:
    """Companion article URL; the URL date is the puzzle date − 1 (research §5).

    Date segments use the source's canonical slash form (``/2026/12/08/``),
    which is what the recorded fixture's ``rel="canonical"`` / ``og:url`` /
    internal ``pathname`` all declare. (Research §5 prose writes
    ``{YYYY-MM-DD}``; the recorded page's own canonical URL is treated as
    authoritative here — the canonical form always resolves.)
    """
    url_date = date - timedelta(days=1)
    return (
        f"{source_base()}/{url_date.year}/{url_date.month:02d}/{url_date.day:02d}/crosswords/"
        f"connections-companion-{companion_number}.html"
    )


# --------------------------------------------------------------------------
# Fetching
# --------------------------------------------------------------------------


async def fetch_puzzle_json(client: httpx.AsyncClient, date: date) -> dict:
    """Fetch and sanity-check the puzzle JSON. Raises on non-2xx or bad status."""
    response = await client.get(puzzle_url(date))
    if not response.is_success:
        raise ScraperError(
            f"puzzle fetch failed: HTTP {response.status_code} for {response.request.url}"
        )
    payload = response.json()
    if payload.get("status") != "OK":
        raise ScraperError(
            f"puzzle fetch failed: status {payload.get('status')!r} "
            f"for {date.isoformat()}"
        )
    return payload


async def fetch_companion_html(client: httpx.AsyncClient, date: date) -> str:
    """Fetch the companion article HTML for a puzzle date."""
    url = companion_url(date, companion_number(date))
    response = await client.get(url)
    if not response.is_success:
        raise ScraperError(f"companion fetch failed: HTTP {response.status_code} for {url}")
    return response.text


async def download_image(client: httpx.AsyncClient, url: str, dest: str | Path) -> Path:
    """Download ``url`` to the file ``dest`` and return the path written."""
    response = await client.get(url)
    if not response.is_success:
        raise ScraperError(f"image download failed: HTTP {response.status_code} for {url}")
    path = Path(dest)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(response.content)
    return path


# --------------------------------------------------------------------------
# Puzzle JSON parsing
# --------------------------------------------------------------------------


def parse_puzzle(payload: dict) -> ParsedPuzzle:
    """Parse the v2 puzzle JSON. Category order encodes difficulty (D5)."""
    categories = tuple(
        ParsedCategory(
            colour_index=colour_index,
            title=category["title"],
            words=tuple(
                ParsedWord(content=card["content"], board_position=card["position"])
                for card in category["cards"]
            ),
        )
        for colour_index, category in enumerate(payload["categories"])
    )
    return ParsedPuzzle(source_id=payload["id"], editor=payload["editor"], categories=categories)


# --------------------------------------------------------------------------
# Companion HTML parsing
# --------------------------------------------------------------------------


def _js_literals_to_json(source: str) -> str:
    """Replace bare JS-only literals with ``null``, leaving quoted text alone.

    Walks *source* one character at a time (rather than pattern-matching the
    text) so that:

    - text inside quoted strings is copied verbatim, including backslash
      escapes such as a backslash before a quote; both ``'`` and ``"`` count
      as string delimiters;
    - only whole identifier runs are considered, so ``myUndefined`` and
      ``undefinedish`` never match (no substring rewriting);
    - a token is replaced only in a value position, i.e. preceded (ignoring
      whitespace) by ``:``, ``[`` or ``,`` — the behaviour the regex had.

    ``json.JSONDecoder().raw_decode`` then tolerates the trailing ``;``.
    """
    out: list[str] = []
    quote: str | None = None
    previous_significant = ""  # last non-whitespace char seen outside a string
    index = 0
    length = len(source)

    while index < length:
        char = source[index]

        if quote is not None:
            out.append(char)
            if char == "\\" and index + 1 < length:
                # Copy the escaped character too so an escaped quote does not
                # end the string.
                out.append(source[index + 1])
                index += 2
                continue
            if char == quote:
                quote = None
            index += 1
            continue

        if char in ("'", '"'):
            quote = char
            out.append(char)
            previous_significant = char
            index += 1
            continue

        if char.isalpha() or char in ("_", "$"):
            start = index
            while index < length and (
                source[index].isalnum() or source[index] in ("_", "$")
            ):
                index += 1
            token = source[start:index]
            if token in _JS_NON_JSON_TOKENS and previous_significant in _JS_VALUE_SEPARATORS:
                out.append("null")
                previous_significant = "l"
            else:
                out.append(token)
                previous_significant = token[-1]
            continue

        out.append(char)
        if not char.isspace():
            previous_significant = char
        index += 1

    return "".join(out)


def _extract_preloaded_data(html: str) -> dict:
    """Extract the ``window.__preloadedData = {...};`` JSON object literal."""
    marker = html.find(_PRELOADED_MARKER)
    if marker == -1:
        raise ScraperError("companion page has no window.__preloadedData")
    brace = html.find("{", marker)
    if brace == -1:
        raise ScraperError("window.__preloadedData is not followed by an object")
    blob = _js_literals_to_json(html[brace:])
    try:
        data, _ = json.JSONDecoder().raw_decode(blob)
    except json.JSONDecodeError as exc:
        raise ScraperError(f"could not parse window.__preloadedData: {exc}") from exc
    if not isinstance(data, dict):
        raise ScraperError("window.__preloadedData did not parse to an object")
    return data


def _iter_dicts(node: object) -> Iterator[dict]:
    """Yield every dict in a parsed JSON tree, in document order."""
    if isinstance(node, dict):
        yield node
        for value in node.values():
            yield from _iter_dicts(value)
    elif isinstance(node, list):
        for item in node:
            yield from _iter_dicts(item)


def _answer_from_block(block: dict) -> str | None:
    """The hint word from a reveal block, whether nested in ``data`` or direct."""
    raw = block.get("data")
    if isinstance(raw, str):
        try:
            inner = json.loads(raw)
        except json.JSONDecodeError:
            inner = None
        if isinstance(inner, dict) and isinstance(inner.get("answer"), str):
            return inner["answer"]
    answer = block.get("answer")
    return answer if isinstance(answer, str) else None


def _reveal_answers(data: dict) -> tuple[str, ...]:
    """Four ``ExperimentalBlock_Reveal`` answers in document (= difficulty) order."""
    answers: list[str] = []
    for block in _iter_dicts(data):
        if block.get("dataType") == REVEAL_BLOCK_TYPE or block.get("type") == REVEAL_BLOCK_TYPE:
            answer = _answer_from_block(block)
            if answer is not None:
                answers.append(answer)
    if len(answers) < 4:
        raise ScraperError(
            f"expected 4 {REVEAL_BLOCK_TYPE} blocks in the companion page, "
            f"found {len(answers)}"
        )
    return tuple(answers[:4])


def _artwork_from_ld_json(html: str) -> tuple[str, str] | None:
    """(url, credit) of the JSON-LD ``mediumSquareAt3X`` rendition, if present."""
    for match in _LD_JSON_RE.finditer(html):
        try:
            ld = json.loads(match.group(1))
        except json.JSONDecodeError:
            continue
        items = ld if isinstance(ld, list) else [ld]
        for item in items:
            if not isinstance(item, dict):
                continue
            image = item.get("image")
            if isinstance(image, dict):
                image = [image]
            if not isinstance(image, list):
                continue
            for entry in image:
                if not isinstance(entry, dict):
                    continue
                url = entry.get("url") or entry.get("contentUrl")
                if isinstance(url, str) and SQUARE_RENDITION in url:
                    credit = entry.get("creditText")
                    return url, credit if isinstance(credit, str) else ""
    return None


def _og_image(html: str) -> str | None:
    """The ``og:image`` meta content, as the artwork fallback."""
    for tag_match in _META_TAG_RE.finditer(html):
        tag = tag_match.group(0)
        if re.search(r"""\bproperty=["']og:image["']""", tag, re.I):
            content = re.search(r"""\bcontent=["']([^"']*)["']""", tag, re.I)
            if content and content.group(1):
                return content.group(1)
    return None


def parse_companion(html: str) -> ParsedCompanion:
    """Parse hint words + artwork from a recorded companion page.

    Hint words come from the four ``ExperimentalBlock_Reveal`` blocks in
    ``window.__preloadedData`` (document order = difficulty order, D11).
    Artwork prefers the JSON-LD ``mediumSquareAt3X`` square rendition and
    falls back to the ``og:image`` meta.
    """
    data = _extract_preloaded_data(html)
    hint_words = _reveal_answers(data)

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
    return ParsedCompanion(hint_words=hint_words, artwork_url=artwork_url, artwork_credit=credit)


def verify_companion(html: str, date: date) -> None:
    """The page ``<title>`` must mention the puzzle date (e.g. "December 9, 2026").

    Stage A3 handles the spotlight fallback; this card only verifies.
    """
    match = _TITLE_RE.search(html)
    title = match.group(1).strip() if match else ""
    expected = f"{_MONTH_NAMES[date.month - 1]} {date.day}, {date.year}"
    if expected not in title:
        raise CompanionMismatch(
            f"companion title does not mention {expected!r}: {title!r}"
        )


# --------------------------------------------------------------------------
# Clock
# --------------------------------------------------------------------------


def melbourne_today(
    clock: Callable[[], datetime],
    timezone_name: str = "Australia/Melbourne",
) -> date:
    """Melbourne calendar date for *now*, from an injectable clock.

    ``clock`` returns the current instant; naive datetimes are read as UTC.
    The 3 AM roll and DST transitions are properties of the zone conversion,
    so tests can pin the clock to any instant (AGENTS.md conventions).
    """
    now = clock()
    if now.tzinfo is None:
        now = now.replace(tzinfo=timezone.utc)
    return now.astimezone(ZoneInfo(timezone_name)).date()


# --------------------------------------------------------------------------
# Persist + orchestrate
# --------------------------------------------------------------------------


async def _persist(
    session: AsyncSession,
    date: date,
    payload: dict,
    puzzle: ParsedPuzzle,
    companion: ParsedCompanion,
    image_path: Path,
    rendition: str,
) -> None:
    """Idempotent write: re-running for the same print_date updates rows."""
    print_date = date.isoformat()
    existing = (
        await session.execute(select(models.Puzzle).where(models.Puzzle.print_date == print_date))
    ).scalar_one_or_none()
    if existing is None:
        existing = models.Puzzle(
            print_date=print_date,
            source_id=puzzle.source_id,
            editor=puzzle.editor,
            raw_json=json.dumps(payload),
        )
        session.add(existing)
        await session.flush()
    else:
        existing.source_id = puzzle.source_id
        existing.editor = puzzle.editor
        existing.raw_json = json.dumps(payload)

    # Replace categories (and their words/hint words) so a re-run never
    # duplicates. Bulk deletes keep this async-safe: relationship lazy-loading
    # is not allowed outside an await context.
    old_category_ids = (
        await session.execute(
            select(models.Category.id).where(models.Category.puzzle_id == existing.id)
        )
    ).scalars().all()
    if old_category_ids:
        await session.execute(
            sa_delete(models.Word).where(models.Word.category_id.in_(old_category_ids))
        )
        await session.execute(
            sa_delete(models.HintWord).where(
                models.HintWord.category_id.in_(old_category_ids)
            )
        )
        await session.execute(
            sa_delete(models.Category).where(models.Category.id.in_(old_category_ids))
        )

    for parsed_category in puzzle.categories:
        category = models.Category(
            puzzle_id=existing.id,
            colour_index=parsed_category.colour_index,
            title=parsed_category.title,
            words=[
                models.Word(content=word.content, board_position=word.board_position)
                for word in parsed_category.words
            ],
        )
        if parsed_category.colour_index < len(companion.hint_words):
            category.hint_word = models.HintWord(
                word=companion.hint_words[parsed_category.colour_index]
            )
        session.add(category)

    existing_image = (
        await session.execute(
            select(models.Image).where(models.Image.puzzle_id == existing.id)
        )
    ).scalar_one_or_none()
    if existing_image is None:
        session.add(
            models.Image(
                puzzle_id=existing.id,
                path=str(image_path),
                rendition=rendition,
                credit=companion.artwork_credit,
            )
        )
    else:
        existing_image.path = str(image_path)
        existing_image.rendition = rendition
        existing_image.credit = companion.artwork_credit
        existing_image.downloaded_at = datetime.now(timezone.utc)

    await session.commit()


async def scrape_date(
    session: AsyncSession,
    client: httpx.AsyncClient,
    date: date,
    images_dir: str | Path,
) -> ScrapeResult:
    """Scrape one puzzle date end-to-end and persist it. Idempotent per date."""
    payload = await fetch_puzzle_json(client, date)
    puzzle = parse_puzzle(payload)

    # Stage A3 (research §5c step 4): companion fetch/verify now falls back
    # to the spotlight collection page when the canonical URL is stale or the
    # title mismatches. Imported locally: companion_lookup imports this module.
    from app.companion_lookup import fetch_companion_verified

    html = await fetch_companion_verified(client, date)
    companion = parse_companion(html)

    images = Path(images_dir)
    images.mkdir(parents=True, exist_ok=True)
    filename = Path(urlparse(companion.artwork_url).path).name or f"companion-{date.isoformat()}.jpg"
    image_path = await download_image(client, companion.artwork_url, images / filename)
    rendition = image_path.stem.rsplit("-", 1)[-1]

    await _persist(session, date, payload, puzzle, companion, image_path, rendition)

    return ScrapeResult(
        date=date,
        source_id=puzzle.source_id,
        hint_words=companion.hint_words,
        image_path=image_path,
    )


def puzzle_day(
    clock: Callable[[], datetime],
    timezone_name: str = "Australia/Melbourne",
    roll_hour: int = 3,
) -> date:
    """The puzzle day for *now*: it starts at *roll_hour* (the scrape hour), not midnight (D35).

    Before the daily scrape has run, "today" is still yesterday's puzzle, so
    nobody lands on "no puzzle yet" between midnight and the scrape. The hour
    is wall-clock time in the zone, so DST changes do not move it.
    """
    now = clock()
    if now.tzinfo is None:
        now = now.replace(tzinfo=timezone.utc)
    local = now.astimezone(ZoneInfo(timezone_name))
    # Aware datetime minus a timedelta is wall-clock arithmetic in Python.
    return (local - timedelta(hours=roll_hour)).date()
