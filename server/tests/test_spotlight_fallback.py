"""Spotlight fallback tests against the recorded fixture — no live network.

The fixture's JSON-LD ``CollectionPage.mainEntity`` is an ``ItemList`` of the
last 10 companions; URL date = companion's puzzle date − 1 (D27). Lookup is
by that date path, never by the companion number (numbering may drift).
"""

import json
from datetime import date
from pathlib import Path

import httpx
import pytest

from app import companion_lookup, http as http_module, scraper

FIXTURES = Path(__file__).parent / "fixtures"
SPOTLIGHT_HTML = (FIXTURES / "spotlight-connections-companion.html").read_text(encoding="utf-8")
COMPANION_HTML = (FIXTURES / "companion-2026-12-09.html").read_text(encoding="utf-8")
PUZZLE_DATE = date(2026, 12, 9)

# The fixture's ItemList, read directly (positions 1–10 = companions 1278–1269).
FIXTURE_URLS = [
    "https://www.nytimes.com/2026/12/09/crosswords/connections-companion-1278.html",
    "https://www.nytimes.com/2026/12/08/crosswords/connections-companion-1277.html",
    "https://www.nytimes.com/2026/12/07/crosswords/connections-companion-1276.html",
    "https://www.nytimes.com/2026/12/06/crosswords/connections-companion-1275.html",
    "https://www.nytimes.com/2026/12/05/crosswords/connections-companion-1274.html",
    "https://www.nytimes.com/2026/12/04/crosswords/connections-companion-1273.html",
    "https://www.nytimes.com/2026/12/03/crosswords/connections-companion-1272.html",
    "https://www.nytimes.com/2026/12/02/crosswords/connections-companion-1271.html",
    "https://www.nytimes.com/2026/12/01/crosswords/connections-companion-1270.html",
    "https://www.nytimes.com/2026/11/30/crosswords/connections-companion-1269.html",
]

# A companion page whose title mentions the wrong puzzle date.
MISMATCH_HTML = (
    "<html><head><title>Connections Companion for December 8, 2026 "
    "- The New York Times</title></head><body>wrong day</body></html>"
)


# --------------------------------------------------------------------------
# Parser (pure — fixture in, URLs out)
# --------------------------------------------------------------------------


def test_parse_spotlight_urls_matches_fixture_item_list():
    assert companion_lookup.parse_spotlight_urls(SPOTLIGHT_HTML) == FIXTURE_URLS


def test_find_companion_url_for_puzzle_date():
    # Puzzle 2026-12-09 ↔ companion 1277, URL date 2026-12-08 (canonical slash form).
    url = companion_lookup.find_companion_url_via_spotlight(SPOTLIGHT_HTML, PUZZLE_DATE)
    assert url == "https://www.nytimes.com/2026/12/08/crosswords/connections-companion-1277.html"
    assert url == scraper.companion_url(PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE))


def test_find_companion_url_next_day():
    url = companion_lookup.find_companion_url_via_spotlight(SPOTLIGHT_HTML, date(2026, 12, 10))
    assert url == FIXTURE_URLS[0]  # companion 1278, URL date 2026-12-09


def test_find_companion_url_missing_date_returns_none():
    # Companion 1288 is older than the spotlight's last-10 window.
    assert companion_lookup.find_companion_url_via_spotlight(SPOTLIGHT_HTML, date(2026, 12, 20)) is None


def _spotlight_with(urls: list[str]) -> str:
    """Synthetic spotlight page carrying an ItemList of *urls*."""
    ld = {
        "@type": "ItemList",
        "itemListElement": [
            {"@type": "ListItem", "position": index, "url": url}
            for index, url in enumerate(urls, start=1)
        ],
    }
    return (
        '<html><head><script type="application/ld+json">'
        + json.dumps(ld)
        + "</script></head><body></body></html>"
    )


def test_drifted_companion_number_still_matched_by_url_date():
    # NYT's numbering has drifted: the URL date is right (puzzle date − 1)
    # but the companion number is nothing like companion_number(2026-12-09).
    drift_url = (
        "https://www.nytimes.com/2026/12/08/crosswords/connections-companion-9999.html"
    )
    html = _spotlight_with([drift_url])

    assert companion_lookup.find_companion_url_via_spotlight(html, PUZZLE_DATE) == drift_url
    assert companion_lookup.companion_number_from_url(drift_url) != scraper.companion_number(
        PUZZLE_DATE
    )


def test_wrong_url_date_not_returned_despite_matching_number():
    # Same companion number as the real entry, but the URL date is not
    # puzzle date − 1: date matching must reject it.
    wrong_date_url = (
        "https://www.nytimes.com/2026/11/30/crosswords/"
        f"connections-companion-{scraper.companion_number(PUZZLE_DATE)}.html"
    )
    html = _spotlight_with([wrong_date_url])

    assert companion_lookup.find_companion_url_via_spotlight(html, PUZZLE_DATE) is None
    assert companion_lookup.companion_url_date(wrong_date_url) == date(2026, 11, 30)
    assert companion_lookup.companion_url_date("https://www.nytimes.com/spotlight/x") is None


# --------------------------------------------------------------------------
# Fallback flow (httpx.MockTransport — no network)
# --------------------------------------------------------------------------


def _client(companion_responses: list, spotlight_html: str = SPOTLIGHT_HTML):
    """Handler serving: companion URL → ``companion_responses`` in order
    (last entry repeats), spotlight URL → ``spotlight_html``. Records requests."""
    canonical_url = scraper.companion_url(PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE))
    requested: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        requested.append(url)
        if url == companion_lookup.SPOTLIGHT_URL:
            return httpx.Response(200, text=spotlight_html)
        if url == canonical_url:
            index = min(requested.count(url) - 1, len(companion_responses) - 1)
            body = companion_responses[index]
            if isinstance(body, int):  # status-code entry → error response
                return httpx.Response(body, content=b"error")
            return httpx.Response(200, text=body)
        return httpx.Response(404, content=b"not found")

    return http_module.make_client(transport=httpx.MockTransport(handler)), requested


async def test_title_mismatch_triggers_spotlight_fallback():
    # First canonical fetch returns a wrong-day page; the spotlight points
    # back at the same canonical URL, whose second fetch serves the real page.
    client, requested = _client([MISMATCH_HTML, COMPANION_HTML])

    html = await companion_lookup.fetch_companion_verified(client, PUZZLE_DATE)

    assert html == COMPANION_HTML
    assert companion_lookup.SPOTLIGHT_URL in requested  # fallback was used


async def test_matching_title_does_not_fetch_spotlight():
    client, requested = _client([COMPANION_HTML])

    html = await companion_lookup.fetch_companion_verified(client, PUZZLE_DATE)

    assert html == COMPANION_HTML
    assert companion_lookup.SPOTLIGHT_URL not in requested  # no fallback needed


async def test_companion_fetch_failure_triggers_spotlight_fallback():
    # Canonical fetch 500s; the spotlight URL is fetched (second call succeeds).
    client, requested = _client([500, COMPANION_HTML])

    html = await companion_lookup.fetch_companion_verified(client, PUZZLE_DATE)

    assert html == COMPANION_HTML
    assert companion_lookup.SPOTLIGHT_URL in requested


async def test_spotlight_missing_date_reraises_original_mismatch():
    # Companion 1293 (2026-12-25) is outside the spotlight's last-10 window.
    mismatch_date = date(2026, 12, 25)
    canonical_url = scraper.companion_url(mismatch_date, scraper.companion_number(mismatch_date))
    requested: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        requested.append(url)
        if url == companion_lookup.SPOTLIGHT_URL:
            return httpx.Response(200, text=SPOTLIGHT_HTML)
        if url == canonical_url:
            return httpx.Response(200, text=MISMATCH_HTML)
        return httpx.Response(404, content=b"not found")

    client = http_module.make_client(transport=httpx.MockTransport(handler))

    with pytest.raises(scraper.CompanionMismatch):
        await companion_lookup.fetch_companion_verified(client, mismatch_date)

    assert companion_lookup.SPOTLIGHT_URL in requested  # fallback was tried, lacked the date