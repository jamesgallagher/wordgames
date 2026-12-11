"""Wordle fetch + end-to-end scrape tests (card W1a).

Only the HTTP boundary is mocked (``httpx.MockTransport`` serving the recorded
fixture bytes); the temp-file SQLite and the parsers are real (AGENTS.md D26).
Tests never hit live NYT.
"""

import json
import re
from datetime import date
from pathlib import Path

import httpx
import pytest
from sqlalchemy import func, select

from app import http as http_module
from app import models
from app.scraper import ScraperError
from app.wordle import (
    fetch_wordle_json,
    fetch_wordle_review,
    scrape_wordle_date,
    wordle_puzzle_url,
    wordle_review_url,
)

FIXTURES = Path(__file__).parent / "fixtures"
PUZZLE_DATE = date(2026, 12, 11)

# A tiny fake image (valid PNG header + payload) for the artwork download.
FAKE_IMAGE = (
    b"\x89PNG\r\n\x1a\n" + b"\x00" * 64
)


def _wordle_payload(print_date: str = "2026-12-11") -> dict:
    return {
        "id": 2383,
        "solution": "zilch",
        "print_date": print_date,
        "days_since_launch": 2001,
        "editor": "Tracy Bennett",
    }


def _fixture_client(
    *,
    payload: dict | None = None,
    review_status: int = 200,
    image_status: int = 200,
) -> httpx.AsyncClient:
    """MockTransport client serving the recorded fixtures (test_api pattern)."""
    wordle_json = json.dumps(
        payload if payload is not None else json.loads(
            (FIXTURES / "wordle-2026-12-11.json").read_text(encoding="utf-8")
        )
    ).encode("utf-8")
    review_html = (FIXTURES / "wordle-review-2001.html").read_text(encoding="utf-8")

    async def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        if url == wordle_puzzle_url(PUZZLE_DATE):
            return httpx.Response(200, content=wordle_json)
        if url == wordle_review_url(2001, PUZZLE_DATE):
            if review_status == 200:
                return httpx.Response(200, text=review_html)
            return httpx.Response(review_status)
        if "wordle-review-art" in url:
            if image_status == 200:
                return httpx.Response(200, content=FAKE_IMAGE)
            return httpx.Response(image_status)
        return httpx.Response(404)

    return http_module.make_client(transport=httpx.MockTransport(handler))


# --------------------------------------------------------------------------
# URL construction
# --------------------------------------------------------------------------


def test_wordle_urls():
    assert wordle_puzzle_url(PUZZLE_DATE) == (
        "https://www.nytimes.com/svc/wordle/v2/2026-12-11.json"
    )
    # Canonical slash form, URL date = puzzle date − 1, number from svc.
    assert wordle_review_url(2001, PUZZLE_DATE) == (
        "https://www.nytimes.com/2026/12/10/crosswords/wordle-review-2001.html"
    )


# --------------------------------------------------------------------------
# fetch_wordle_json
# --------------------------------------------------------------------------


async def test_fetch_wordle_json_success():
    async with _fixture_client() as client:
        payload = await fetch_wordle_json(client, PUZZLE_DATE)
    assert payload["solution"] == "zilch"
    assert payload["days_since_launch"] == 2001


async def test_fetch_wordle_json_print_date_mismatch_raises():
    async with _fixture_client(payload=_wordle_payload(print_date="2026-12-10")) as client:
        with pytest.raises(ScraperError, match="print_date mismatch"):
            await fetch_wordle_json(client, PUZZLE_DATE)


async def test_fetch_wordle_json_error_status_raises():
    """Unpublished date: HTTP 200 with {"status": "ERROR"} (community-reported
    shape — constructed inline, no fixture needed)."""

    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200, json={"status": "ERROR", "errors": ["Not Found"]}
        )

    async with http_module.make_client(
        transport=httpx.MockTransport(handler)
    ) as client:
        with pytest.raises(ScraperError, match="not published"):
            await fetch_wordle_json(client, PUZZLE_DATE)


async def test_fetch_wordle_json_http_error_raises():
    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(500)

    async with http_module.make_client(
        transport=httpx.MockTransport(handler)
    ) as client:
        with pytest.raises(ScraperError, match="HTTP 500"):
            await fetch_wordle_json(client, PUZZLE_DATE)


async def test_fetch_wordle_json_http_404_raises():
    """A not-yet-published date can come back as a bare HTTP 404 (not the
    {"status":"ERROR"} body); the non-success branch must raise ScraperError."""

    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(404)

    async with http_module.make_client(
        transport=httpx.MockTransport(handler)
    ) as client:
        with pytest.raises(ScraperError, match="HTTP 404"):
            await fetch_wordle_json(client, PUZZLE_DATE)


# --------------------------------------------------------------------------
# fetch_wordle_review
# --------------------------------------------------------------------------


async def test_fetch_wordle_review_success():
    async with _fixture_client() as client:
        html = await fetch_wordle_review(client, 2001, PUZZLE_DATE)
    assert "window.__preloadedData" in html


async def test_fetch_wordle_review_404_raises():
    async with _fixture_client(review_status=404) as client:
        with pytest.raises(ScraperError, match="HTTP 404"):
            await fetch_wordle_review(client, 2001, PUZZLE_DATE)


# --------------------------------------------------------------------------
# scrape_wordle_date end-to-end (real temp SQLite + tmp images dir)
# --------------------------------------------------------------------------


async def test_scrape_wordle_date_writes_then_updates(session_factory, tmp_path):
    images_dir = tmp_path / "images"

    async with session_factory() as session:
        async with _fixture_client() as client:
            result = await scrape_wordle_date(session, client, PUZZLE_DATE, images_dir)

    assert result.date == PUZZLE_DATE
    assert result.solution == "ZILCH"
    assert result.puzzle_number == 2001
    assert result.hints == (
        ("Give me a consonant", "C"),
        ("Give me a vowel", "I"),
    )
    # Artwork downloaded from the parsed URL (never constructed): folder date
    # is the publish date, filename prefix is the puzzle-date day.
    assert result.image_path == images_dir / "11wordle-review-art-2001-mediumSquareAt3X.jpg"
    assert result.image_path.exists()
    assert result.image_path.read_bytes() == FAKE_IMAGE

    async with session_factory() as session:
        row = (
            await session.execute(
                select(models.WordlePuzzle).where(
                    models.WordlePuzzle.print_date == "2026-12-11"
                )
            )
        ).scalar_one()
        assert row.solution == "ZILCH"
        assert row.puzzle_number == 2001
        assert row.nyt_id == 2383
        assert row.editor == "Tracy Bennett"
        assert row.artwork_rendition == "mediumSquareAt3X"
        assert row.artwork_credit == "Iryna Korshak"
        hints = json.loads(row.hints_json)
        assert hints["hints"] == [
            {"clue": "Give me a consonant", "answer": "C"},
            {"clue": "Give me a vowel", "answer": "I"},
        ]
        assert hints["spoiler"]["word"] == "ZILCH"
        assert "nothing or zero" in hints["spoiler"]["text"]

    # Re-run the same date with a changed payload: the row must UPDATE, not
    # duplicate.
    changed = _wordle_payload()
    changed["editor"] = "A Different Editor"
    async with session_factory() as session:
        async with _fixture_client(payload=changed) as client:
            await scrape_wordle_date(session, client, PUZZLE_DATE, images_dir)

    async with session_factory() as session:
        count = (
            await session.execute(
                select(func.count()).select_from(models.WordlePuzzle)
            )
        ).scalar_one()
        assert count == 1
        row = (
            await session.execute(
                select(models.WordlePuzzle).where(
                    models.WordlePuzzle.print_date == "2026-12-11"
                )
            )
        ).scalar_one()
        assert row.editor == "A Different Editor"
        assert row.solution == "ZILCH"  # unchanged fields survive
        assert row.puzzle_number == 2001


async def test_scrape_wordle_date_unpublished_raises(session_factory, tmp_path):
    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"status": "ERROR", "errors": ["Not Found"]})

    async with session_factory() as session:
        async with http_module.make_client(
            transport=httpx.MockTransport(handler)
        ) as client:
            with pytest.raises(ScraperError, match="not published"):
                await scrape_wordle_date(session, client, PUZZLE_DATE, tmp_path / "images")


async def test_scrape_wordle_date_artwork_url_without_filename_raises(
    session_factory, tmp_path
):
    """Finding 3: the artwork filename must come from the parsed URL, never be
    constructed. A malformed article whose artwork URL has no basename (empty
    path) must raise ScraperError instead of falling back to a made-up name."""
    review_html = (FIXTURES / "wordle-review-2001.html").read_text(encoding="utf-8")

    # Extract the JSON-LD mediumSquareAt3X artwork URL from the recorded page
    # (robust to the fixture's date-folder format), then point it at a
    # host-only URL — empty path => Path(urlparse(url).path).name == "" — while
    # keeping the rendition substring so _artwork_from_ld_json still selects it
    # as the artwork. The scrape must then raise instead of building a name.
    match = re.search(r'"url":"(https://[^"]*mediumSquareAt3X\.jpg)"', review_html)
    assert match is not None, "fixture has no JSON-LD mediumSquareAt3X artwork URL"
    real_url = match.group(1)
    review_html = review_html.replace(
        real_url, "https://static01.nyt.com/?mediumSquareAt3X"
    )

    wordle_json = json.dumps(_wordle_payload()).encode("utf-8")

    async def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        if url == wordle_puzzle_url(PUZZLE_DATE):
            return httpx.Response(200, content=wordle_json)
        if url == wordle_review_url(2001, PUZZLE_DATE):
            return httpx.Response(200, text=review_html)
        # The artwork must never be requested — the error fires before download.
        return httpx.Response(404)

    async with session_factory() as session:
        async with http_module.make_client(
            transport=httpx.MockTransport(handler)
        ) as client:
            with pytest.raises(ScraperError, match="has no filename"):
                await scrape_wordle_date(
                    session, client, PUZZLE_DATE, tmp_path / "images"
                )
