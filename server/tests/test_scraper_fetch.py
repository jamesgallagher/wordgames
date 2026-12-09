"""HTTP boundary tests: httpx.MockTransport serves the recorded fixtures.

Only the HTTP boundary is mocked (AGENTS.md testing rules) — parsers, URL
arithmetic and storage are real. No test ever hits the live network.
"""

import json
from datetime import date
from pathlib import Path

import httpx
import pytest

from app import http as http_module
from app import scraper

FIXTURES = Path(__file__).parent / "fixtures"
PUZZLE_DATE = date(2026, 12, 9)

_PUZZLE_BYTES = (FIXTURES / "connections-2026-12-09.json").read_bytes()
_COMPANION_BYTES = (FIXTURES / "companion-2026-12-09.html").read_bytes()


def _routes() -> dict[str, tuple[int, bytes]]:
    return {
        scraper.puzzle_url(PUZZLE_DATE): (200, _PUZZLE_BYTES),
        scraper.companion_url(PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE)): (
            200,
            _COMPANION_BYTES,
        ),
    }


def _client(routes: dict[str, tuple[int, bytes]] | None = None) -> httpx.AsyncClient:
    routes = _routes() if routes is None else routes

    def handler(request: httpx.Request) -> httpx.Response:
        status, body = routes.get(str(request.url), (404, b"not found"))
        return httpx.Response(status, content=body)

    return http_module.make_client(transport=httpx.MockTransport(handler))


def _minimal_companion_html(
    *,
    answers: tuple[str, ...] = (),
    og_image: str | None = None,
    title: str = "NYT Connections Answers for December 9, 2026 - The New York Times",
) -> str:
    """Synthetic companion page with N reveal blocks and optional og:image."""
    content = [
        {
            "__typename": "UnstructuredBlock",
            "dataType": "ExperimentalBlock_Reveal",
            "data": json.dumps({"type": "ExperimentalBlock_Reveal", "answer": answer}),
        }
        for answer in answers
    ]
    preloaded = {"loaderData": {"data": {"article": {"sprinkledBody": {"content": content}}}}}
    head = f"<title>{title}</title>"
    if og_image is not None:
        head += f'\n<meta property="og:image" content="{og_image}"/>'
    return (
        "<!doctype html><html><head>" + head + "</head><body>"
        f"<script>window.__preloadedData = {json.dumps(preloaded)};</script>"
        "</body></html>"
    )


# --------------------------------------------------------------------------
# URL construction
# --------------------------------------------------------------------------


def test_puzzle_url_uses_puzzle_date():
    assert scraper.puzzle_url(PUZZLE_DATE) == (
        "https://www.nytimes.com/svc/connections/v2/2026-12-09.json"
    )


def test_companion_number_anchor_and_increment():
    assert scraper.companion_number(date(2026, 12, 9)) == 1277  # anchor
    assert scraper.companion_number(date(2026, 12, 10)) == 1278
    assert scraper.companion_number(date(2026, 12, 8)) == 1276
    assert scraper.companion_number(date(2027, 1, 1)) == 1277 + 23


def test_companion_url_date_is_puzzle_date_minus_one():
    url = scraper.companion_url(PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE))
    assert url == (
        "https://www.nytimes.com/2026/12/08/crosswords/connections-companion-1277.html"
    )
    # The URL path date is the puzzle date − 1, and the number follows the anchor.
    later = date(2026, 12, 10)
    assert scraper.companion_url(later, scraper.companion_number(later)) == (
        "https://www.nytimes.com/2026/12/09/crosswords/connections-companion-1278.html"
    )


# --------------------------------------------------------------------------
# Fetching
# --------------------------------------------------------------------------


async def test_fetch_puzzle_json_ok():
    async with _client() as client:
        payload = await scraper.fetch_puzzle_json(client, PUZZLE_DATE)
    assert payload["id"] == 1399
    assert payload["status"] == "OK"


async def test_fetch_puzzle_json_non_2xx_raises():
    routes = {scraper.puzzle_url(PUZZLE_DATE): (404, b'{"status":"ERROR"}')}
    async with _client(routes) as client:
        with pytest.raises(scraper.ScraperError):
            await scraper.fetch_puzzle_json(client, PUZZLE_DATE)


async def test_fetch_puzzle_json_status_not_ok_raises():
    body = json.dumps({"status": "ERROR", "id": 0}).encode()
    routes = {scraper.puzzle_url(PUZZLE_DATE): (200, body)}
    async with _client(routes) as client:
        with pytest.raises(scraper.ScraperError):
            await scraper.fetch_puzzle_json(client, PUZZLE_DATE)


async def test_fetch_companion_html_serves_fixture():
    async with _client() as client:
        html = await scraper.fetch_companion_html(client, PUZZLE_DATE)
    assert "December 9, 2026" in html
    scraper.verify_companion(html, PUZZLE_DATE)  # does not raise


async def test_fetch_companion_html_non_2xx_raises():
    companion_key = scraper.companion_url(
        PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE)
    )
    routes = {companion_key: (500, b"oops")}
    async with _client(routes) as client:
        with pytest.raises(scraper.ScraperError):
            await scraper.fetch_companion_html(client, PUZZLE_DATE)


# --------------------------------------------------------------------------
# Companion verification + parsing failures
# --------------------------------------------------------------------------


def test_verify_companion_title_mismatch_raises():
    html = _minimal_companion_html(
        title="NYT Connections Answers for December 8, 2026 - The New York Times"
    )
    with pytest.raises(scraper.CompanionMismatch):
        scraper.verify_companion(html, PUZZLE_DATE)


def test_verify_companion_missing_title_raises():
    html = "<html><head></head><body>window.__preloadedData = {};</body></html>"
    with pytest.raises(scraper.CompanionMismatch):
        scraper.verify_companion(html, PUZZLE_DATE)


def test_parse_companion_missing_reveal_blocks_raises():
    html = _minimal_companion_html(answers=())  # zero reveal blocks
    with pytest.raises(scraper.ScraperError, match="4 ExperimentalBlock_Reveal"):
        scraper.parse_companion(html)


def test_parse_companion_three_reveal_blocks_raises():
    html = _minimal_companion_html(answers=("GLANCE", "REGULATOR", "SCALES"))
    with pytest.raises(scraper.ScraperError, match="found 3"):
        scraper.parse_companion(html)


def test_parse_companion_og_image_fallback():
    og = (
        "https://static01.nyt.com/images/2026/12/08/crosswords/"
        "09connections-art-1399/09connections-art-1399-facebookJumbo.jpg"
    )
    html = _minimal_companion_html(
        answers=("GLANCE", "REGULATOR", "SCALES", "STRING"), og_image=og
    )
    parsed = scraper.parse_companion(html)
    assert parsed.artwork_url == og
    assert parsed.artwork_credit == ""
    assert parsed.hint_words == ("GLANCE", "REGULATOR", "SCALES", "STRING")


def test_parse_companion_no_preloaded_data_raises():
    with pytest.raises(scraper.ScraperError, match="__preloadedData"):
        scraper.parse_companion("<html><head><title>x</title></head></html>")


# --------------------------------------------------------------------------
# Client factory
# --------------------------------------------------------------------------


async def test_client_sends_realistic_browser_headers():
    async with http_module.make_client() as client:
        assert "Mozilla/5.0" in client.headers["User-Agent"]
        assert "Chrome" in client.headers["User-Agent"]
        assert client.headers["Accept-Language"] == "en-US,en;q=0.9"
        assert "text/html" in client.headers["Accept"]


async def test_client_accepts_injected_transport():
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"seen": str(request.url)})

    async with http_module.make_client(transport=httpx.MockTransport(handler)) as client:
        response = await client.get("https://example.test/anything")
    assert response.json()["seen"] == "https://example.test/anything"
    assert "Mozilla/5.0" in response.request.headers["User-Agent"]