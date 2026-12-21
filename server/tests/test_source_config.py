"""PUZZLE_SOURCE_URL config seam regression tests (review finding B1).

The seam: every scrape module builds its URLs from ``scraper.source_base()``,
which reads ``PUZZLE_SOURCE_URL`` from the FULL settings at CALL time. Blank
or absent configuration is tolerated at startup (the server still serves
cached puzzles and the admin page); the first URL construction fails with a
RETRYABLE ``ScraperError`` naming the env var and leaking no domain.

The conftest autouse fixture SETS ``PUZZLE_SOURCE_URL`` for every test, so
each unconfigured case here ``monkeypatch.delenv``s it first (the fixture
uses the same monkeypatch instance — conftest.py documents this override).
"""

import importlib
import json
from datetime import date
from typing import Callable

import httpx
import pytest

from app import models, scraper
from app.companion_lookup import spotlight_url
from app.main import create_app
from app.strands import scraper as strands_scraper
from app.sudoku import sudoku_page_url
from app.wordle import wordle_puzzle_url, wordle_review_url

PUZZLE_DATE = date(2026, 12, 9)
# Companion/Wordle-Review/Sidekick URL dates are puzzle date − 1 (D27).
URL_DATE = date(2026, 12, 8)

#: All eight URL builders that must go through ``source_base()``.
BUILDERS: list[tuple[str, Callable[[], str]]] = [
    ("scraper.puzzle_url", lambda: scraper.puzzle_url(PUZZLE_DATE)),
    (
        "scraper.companion_url",
        lambda: scraper.companion_url(PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE)),
    ),
    ("wordle.wordle_puzzle_url", lambda: wordle_puzzle_url(PUZZLE_DATE)),
    ("wordle.wordle_review_url", lambda: wordle_review_url(1277, PUZZLE_DATE)),
    ("strands.strands_puzzle_url", lambda: strands_scraper.strands_puzzle_url(PUZZLE_DATE)),
    ("strands.sidekick_url", lambda: strands_scraper.sidekick_url(1011, PUZZLE_DATE)),
    ("sudoku.sudoku_page_url", sudoku_page_url),
    ("companion_lookup.spotlight_url", spotlight_url),
]


def _unset_var(monkeypatch, state: str) -> None:
    """Put ``PUZZLE_SOURCE_URL`` in one of the three unconfigured states."""
    if state == "unset":
        monkeypatch.delenv("PUZZLE_SOURCE_URL", raising=False)
    elif state == "empty":
        monkeypatch.setenv("PUZZLE_SOURCE_URL", "")
    else:
        monkeypatch.setenv("PUZZLE_SOURCE_URL", "   ")


# --- 1. Unconfigured → retryable ScraperError, no domain in the message -----------


@pytest.mark.parametrize("blank_state", ["unset", "empty", "whitespace"])
@pytest.mark.parametrize("builder", BUILDERS, ids=[name for name, _ in BUILDERS])
def test_unconfigured_builder_raises_retryable_error_without_domain(
    monkeypatch, builder, blank_state
):
    """Every builder fails with a RETRYABLE ``ScraperError`` naming the env
    var — never ``PermanentScrapeError`` (a retry can fix configuration),
    and the message leaks no URL scheme or host."""
    name, call = builder
    _unset_var(monkeypatch, blank_state)
    with pytest.raises(scraper.ScraperError) as excinfo:
        call()
    assert not isinstance(excinfo.value, scraper.PermanentScrapeError), name
    message = str(excinfo.value)
    assert "PUZZLE_SOURCE_URL" in message, name
    assert "://" not in message, name
    assert "example.test" not in message, name


# --- 2. Configured → trailing slashes/whitespace stripped -------------------------

#: (builder name, expected URL when the configured base is "https://example.test").
_STRIPPING_CASES: list[tuple[str, Callable[[str], str]]] = [
    ("connections puzzle_url", lambda base: f"{base}/svc/connections/v2/2026-12-09.json"),
    (
        "connections companion_url",
        lambda base: f"{base}/2026/12/08/crosswords/connections-companion-1277.html",
    ),
    ("wordle puzzle_url", lambda base: f"{base}/svc/wordle/v2/2026-12-09.json"),
    ("wordle review_url", lambda base: f"{base}/2026/12/08/crosswords/wordle-review-1277.html"),
    ("strands puzzle_url", lambda base: f"{base}/svc/strands/v2/2026-12-09.json"),
    ("strands sidekick_url", lambda base: f"{base}/2026/12/08/crosswords/strands-sidekick-1011.html"),
    ("sudoku page_url", lambda base: f"{base}/puzzles/sudoku"),
    ("spotlight_url", lambda base: f"{base}/spotlight/connections-companion"),
]


@pytest.mark.parametrize(
    ("builder", "expected"),
    _STRIPPING_CASES,
    ids=[name for name, _ in _STRIPPING_CASES],
)
def test_configured_base_strips_trailing_slashes_and_whitespace(monkeypatch, builder, expected):
    """``source_base()`` strips surrounding whitespace and trailing slashes, so
    a messy configured value never produces a double slash or padded URL."""
    name = builder
    monkeypatch.setenv("PUZZLE_SOURCE_URL", "  https://example.test///  ")
    url = _BUILDER_CALLS[name]()
    assert url == expected("https://example.test"), name


#: Same eight builders, addressed by name for the stripping test above.
_BUILDER_CALLS: dict[str, Callable[[], str]] = {
    "connections puzzle_url": lambda: scraper.puzzle_url(PUZZLE_DATE),
    "connections companion_url": lambda: scraper.companion_url(
        PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE)
    ),
    "wordle puzzle_url": lambda: wordle_puzzle_url(PUZZLE_DATE),
    "wordle review_url": lambda: wordle_review_url(1277, PUZZLE_DATE),
    "strands puzzle_url": lambda: strands_scraper.strands_puzzle_url(PUZZLE_DATE),
    "strands sidekick_url": lambda: strands_scraper.sidekick_url(1011, PUZZLE_DATE),
    "sudoku page_url": sudoku_page_url,
    "spotlight_url": spotlight_url,
}


# --- 3. spotlight_url() is call-time, not a module constant -----------------------


def test_spotlight_module_survives_unconfigured_import_and_raises_at_call(monkeypatch):
    """``app.companion_lookup`` must import cleanly with the var unconfigured
    (an unconfigured deployment still serves cached puzzles); the error only
    fires when ``spotlight_url()`` is CALLED. A module-level constant would
    raise at import — reload the module under the unconfigured env to prove
    the current shape cannot silently regress to one."""
    _unset_var(monkeypatch, "unset")
    import app.companion_lookup as companion_lookup

    reloaded = importlib.reload(companion_lookup)  # module-level code runs unconfigured
    assert callable(reloaded.spotlight_url)
    with pytest.raises(scraper.ScraperError) as excinfo:
        reloaded.spotlight_url()
    assert "PUZZLE_SOURCE_URL" in str(excinfo.value)


# --- 4. Unconfigured startup still serves registry + cached puzzles ---------------


async def test_unconfigured_startup_serves_registry_and_cached_puzzle(tmp_path, monkeypatch):
    """Blank config is tolerated at STARTUP (no exception from ``create_app``
    or the lifespan): the registry endpoint answers, and a cached Strands row
    still serves from the real temp SQLite DB."""
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'source-config.db'}"
    monkeypatch.setenv("DATABASE_URL", db_url)
    _unset_var(monkeypatch, "unset")
    # JWT_SECRET stays set by the conftest autouse fixture (throwaway secret).

    app = create_app()
    async with app.router.lifespan_context(app):
        # Seed a cached row the way the scrape/admin flows store one.
        async with app.state.session_factory() as session:
            session.add(
                models.StrandsPuzzle(
                    puzzle_date="2026-12-09",
                    number=1011,
                    theme_slug="scraped",
                    board_json=json.dumps(
                        {
                            "rows": [],
                            "themes": [],
                            "crossing": {"word": "", "cells": []},
                            "valid_words": [],
                            "clue": "",
                        }
                    ),
                    hints_json="[]",
                    seed="2026-12-09",
                    generator_version=0,
                    source="scraped",
                )
            )
            await session.commit()

        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://testserver"
        ) as client:
            registry = await client.get("/api/games")
            assert registry.status_code == 200
            data = registry.json()
            assert data["registry_version"] == 6
            assert any(game["key"] == "strands" for game in data["games"])

            cached = await client.get("/api/strands/2026-12-09")
            assert cached.status_code == 200
            assert cached.json()["date"] == "2026-12-09"