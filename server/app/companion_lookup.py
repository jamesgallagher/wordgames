"""Spotlight fallback for companion numbering drift (Stage A3).

Research §5c step 4: the companion article number increments daily from an
anchor, so drift is possible. When the canonical companion URL fetch fails or
the page title does not mention the puzzle date (``CompanionMismatch``), the
source's spotlight collection page (``{source_base()}/spotlight/connections-companion``)
lists the last 10 companions as a JSON-LD ``ItemList``; we locate the entry
whose canonical URL **date path** is ``date − 1`` (D27) and fetch that instead.

Matching is by date, never by companion number: the fallback exists for when
the source's numbering has drifted, so the predicted number would miss the
very entry we need. The companion number in the URL is ignored entirely.

If the spotlight also lacks the date, the *original* error is re-raised.
"""

import json
import logging
import re
from datetime import date, timedelta
from pathlib import Path
from urllib.parse import urlparse

import httpx

from app import scraper
from app.scraper import source_base

logger = logging.getLogger(__name__)


def spotlight_url() -> str:
    """The source's spotlight collection page for companion numbering.

    A FUNCTION, not a module constant: ``source_base()`` raises when
    ``PUZZLE_SOURCE_URL`` is unconfigured, and importing this module must
    never fail — an unconfigured deployment still serves cached puzzles (the
    error only fires when the fallback is actually fetched).
    """
    return f"{source_base()}/spotlight/connections-companion"

_LD_JSON_RE = re.compile(
    r"""<script[^>]+type=["']application/ld\+json["'][^>]*>(.*?)</script>""",
    re.S | re.I,
)
_COMPANION_NAME_RE = re.compile(r"connections-companion-(\d+)\.html$", re.I)
# Canonical slash form: /YYYY/MM/DD/crosswords/connections-companion-{N}.html
_COMPANION_PATH_DATE_RE = re.compile(
    r"^/(?P<year>\d{4})/(?P<month>\d{2})/(?P<day>\d{2})/crosswords/"
    r"connections-companion-\d+\.html$",
    re.I,
)


def _find_item_list(node: object) -> dict | None:
    """First ``@type == "ItemList"`` dict in a parsed JSON-LD tree."""
    if isinstance(node, dict):
        if node.get("@type") == "ItemList":
            return node
        for value in node.values():
            found = _find_item_list(value)
            if found is not None:
                return found
    elif isinstance(node, list):
        for item in node:
            found = _find_item_list(item)
            if found is not None:
                return found
    return None


def parse_spotlight_urls(html: str) -> list[str]:
    """Companion URLs from the spotlight page's JSON-LD ``ItemList``, in order."""
    for match in _LD_JSON_RE.finditer(html):
        try:
            ld = json.loads(match.group(1))
        except json.JSONDecodeError:
            continue
        item_list = _find_item_list(ld)
        if item_list is None:
            continue
        urls = [
            entry["url"]
            for entry in item_list.get("itemListElement", [])
            if isinstance(entry, dict) and isinstance(entry.get("url"), str)
        ]
        if urls:
            return urls
    return []


def companion_number_from_url(url: str) -> int | None:
    """Companion article number encoded in a canonical companion URL."""
    name = Path(urlparse(url).path).name
    match = _COMPANION_NAME_RE.search(name)
    return int(match.group(1)) if match else None


def companion_url_date(url: str) -> date | None:
    """Date segment of a canonical companion URL (``/YYYY/MM/DD/…``), if any."""
    match = _COMPANION_PATH_DATE_RE.match(urlparse(url).path)
    if match is None:
        return None
    try:
        return date(
            int(match.group("year")),
            int(match.group("month")),
            int(match.group("day")),
        )
    except ValueError:  # e.g. /2026/13/40/ — not a real date
        return None


def find_companion_url_via_spotlight(html: str, date: date) -> str | None:
    """The spotlight ItemList entry for *date*, matched by URL date path.

    Companion URLs carry the previous calendar date (puzzle date − 1, D27);
    the companion *number* is ignored so numbering drift cannot defeat the
    fallback. Returns ``None`` when the spotlight does not list that date's
    companion (e.g. the date is older than the last 10 entries).
    """
    expected_url_date = date - timedelta(days=1)
    for url in parse_spotlight_urls(html):
        if companion_url_date(url) == expected_url_date:
            return url
    return None


async def fetch_spotlight_html(client: httpx.AsyncClient) -> str:
    """Fetch the spotlight collection page."""
    url = spotlight_url()
    response = await client.get(url)
    if not response.is_success:
        raise scraper.ScraperError(
            f"spotlight fetch failed: HTTP {response.status_code} for {url}"
        )
    return response.text


async def _fetch_html(client: httpx.AsyncClient, url: str) -> str:
    response = await client.get(url)
    if not response.is_success:
        raise scraper.ScraperError(f"companion fetch failed: HTTP {response.status_code} for {url}")
    return response.text


async def fetch_companion_verified(client: httpx.AsyncClient, date: date) -> str:
    """Fetch + verify companion HTML, falling back to the spotlight on drift.

    Failure handling (Stage A3 card):

    - canonical fetch fails or title mismatches → look up the spotlight;
    - spotlight lacks the date → re-raise the **original** error;
    - spotlight has it → fetch that URL and verify again (a still-wrong page
      raises its own ``CompanionMismatch``).
    """
    try:
        html = await scraper.fetch_companion_html(client, date)
        scraper.verify_companion(html, date)
        return html
    except scraper.CompanionMismatch as mismatch:
        original_error: Exception = mismatch
    except scraper.ScraperError as fetch_error:
        original_error = fetch_error

    logger.warning(
        "companion for %s failed (%s); trying the spotlight fallback", date, original_error
    )
    spotlight_html = await fetch_spotlight_html(client)
    url = find_companion_url_via_spotlight(spotlight_html, date)
    if url is None:
        raise original_error
    html = await _fetch_html(client, url)
    scraper.verify_companion(html, date)
    return html