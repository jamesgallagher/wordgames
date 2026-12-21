"""Strands fetch + parse + end-to-end scrape tests (card S1 — D43).

Only the HTTP boundary is mocked (``httpx.MockTransport`` serving the recorded
fixtures); the temp-file SQLite and the parsers are real (AGENTS.md D26).
Tests never hit live source endpoints.

Fixtures (sanitised, committed):
- ``strands-2026-12-12.json`` — real Strands svc response (id 1225), credits
  replaced with placeholders.
- ``strands-sidekick-1014.html`` — real Strands Sidekick article No. 1014
  (published 2026-12-11), comments stripped, artwork JSON-LD + og:image kept.
- ``strands-2026-12-16.json`` — real Strands svc response (id 1226) whose
  theme word ``PENNYSAVER`` is missing from the source's own ``solutions`` (D55);
  credits replaced with placeholders.
"""

import json
import logging
from dataclasses import fields as dataclass_fields
from datetime import date, datetime, timezone
from pathlib import Path

import httpx
import pytest
from sqlalchemy import func, select, text

from app import db, http as http_module, models
from app.scraper import PermanentScrapeError, ScraperError
from app.strands import scraper as strands_scraper

FIXTURES = Path(__file__).parent / "fixtures"
PUZZLE_DATE = date(2026, 12, 12)
PUZZLE_NUMBER = 1014  # research §3: 2026-12-12 ↔ Sidekick No. 1014

# A tiny fake image (valid PNG header + payload) for the artwork download.
FAKE_IMAGE = b"\x89PNG\r\n\x1a\n" + b"\x00" * 64

# The recorded fixture's credits are placeholders (D43 privacy).
FIXTURE_CREDITS = ("Sam", "Alex")


def _fixture_payload() -> dict:
    return json.loads((FIXTURES / "strands-2026-12-12.json").read_text(encoding="utf-8"))


def _sidekick_html() -> str:
    return (FIXTURES / "strands-sidekick-1014.html").read_text(encoding="utf-8")


def _fixture_client(
    *,
    payload: dict | None = None,
    sidekick_status: int = 200,
    image_status: int = 200,
    calls: list[str] | None = None,
) -> httpx.AsyncClient:
    """MockTransport client serving the recorded fixtures (wordle-test pattern)."""
    puzzle_json = json.dumps(
        payload if payload is not None else _fixture_payload()
    ).encode("utf-8")
    sidekick_html = _sidekick_html()

    async def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        if calls is not None:
            calls.append(url)
        if url == strands_scraper.strands_puzzle_url(PUZZLE_DATE):
            return httpx.Response(200, content=puzzle_json)
        if url == strands_scraper.sidekick_url(PUZZLE_NUMBER, PUZZLE_DATE):
            if sidekick_status == 200:
                return httpx.Response(200, text=sidekick_html)
            return httpx.Response(sidekick_status, json={"status": "ERROR"})
        if "strands-art" in url:
            if image_status == 200:
                return httpx.Response(200, content=FAKE_IMAGE)
            return httpx.Response(image_status)
        return httpx.Response(404)

    return http_module.make_client(transport=httpx.MockTransport(handler))


async def _load_row(session_factory, puzzle_date: str) -> models.StrandsPuzzle:
    async with session_factory() as session:
        return (
            await session.execute(
                select(models.StrandsPuzzle).where(
                    models.StrandsPuzzle.puzzle_date == puzzle_date
                )
            )
        ).scalar_one()


# --------------------------------------------------------------------------
# URL construction + puzzle number (research §1, §3)
# --------------------------------------------------------------------------


def test_strands_urls():
    assert strands_scraper.strands_puzzle_url(PUZZLE_DATE) == (
        "https://example.test/svc/strands/v2/2026-12-12.json"
    )
    # Canonical slash form (D27), URL date = puzzle date − 1, number from §3.
    assert strands_scraper.sidekick_url(PUZZLE_NUMBER, PUZZLE_DATE) == (
        "https://example.test/2026/12/11/crosswords/strands-sidekick-1014.html"
    )


def test_puzzle_number_anchors():
    """#1 = 2024-03-04; research §3 cross-checks against Sidekick numbers."""
    assert strands_scraper.puzzle_number(date(2024, 3, 4)) == 1
    assert strands_scraper.puzzle_number(date(2026, 1, 22)) == 690
    assert strands_scraper.puzzle_number(date(2026, 12, 11)) == 1013
    assert strands_scraper.puzzle_number(PUZZLE_DATE) == PUZZLE_NUMBER


# --------------------------------------------------------------------------
# fetch_strands_json (research §1.1)
# --------------------------------------------------------------------------


async def test_fetch_strands_json_success():
    async with _fixture_client() as client:
        payload = await strands_scraper.fetch_strands_json(client, PUZZLE_DATE)
    assert payload["status"] == "OK"
    assert payload["printDate"] == "2026-12-12"


async def test_fetch_strands_json_print_date_mismatch_raises():
    payload = _fixture_payload()
    payload["printDate"] = "2026-12-11"
    async with _fixture_client(payload=payload) as client:
        with pytest.raises(ScraperError, match="printDate mismatch"):
            await strands_scraper.fetch_strands_json(client, PUZZLE_DATE)


async def test_fetch_strands_json_404_error_body_raises():
    """Unpublished dates: HTTP 404 + {"status": "ERROR"} — unlike Wordle's
    200 + ERROR, the non-2xx check must come first (research §1.1)."""

    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(404, json={"status": "ERROR", "errors": ["Not Found"]})

    async with http_module.make_client(
        transport=httpx.MockTransport(handler)
    ) as client:
        with pytest.raises(ScraperError, match="HTTP 404"):
            await strands_scraper.fetch_strands_json(client, PUZZLE_DATE)


async def test_fetch_strands_json_error_status_raises():
    """A 200 whose status is not OK is also a scrape failure."""

    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"status": "ERROR", "errors": ["Not Found"]})

    async with http_module.make_client(
        transport=httpx.MockTransport(handler)
    ) as client:
        with pytest.raises(ScraperError, match="not published"):
            await strands_scraper.fetch_strands_json(client, PUZZLE_DATE)


# --------------------------------------------------------------------------
# parse_strands — payload mapping (research §2, §5)
# --------------------------------------------------------------------------


def test_parse_fixture_payload_mapping():
    payload = _fixture_payload()
    parsed = strands_scraper.parse_strands(payload, PUZZLE_DATE)

    # Rows verbatim from startingBoard.
    assert parsed.rows == tuple(payload["startingBoard"])
    assert len(parsed.rows) == 8
    assert all(len(row) == 6 for row in parsed.rows)

    # Themes: stable length sort of the source's themeWords (ties keep source
    # order).
    # Source order: ARID, DEHYDRATED, ELEVATED, LOFTY, PARCHED, TALL.
    assert [theme.word for theme in parsed.themes] == [
        "ARID", "TALL", "LOFTY", "PARCHED", "ELEVATED", "DEHYDRATED",
    ]
    for theme in parsed.themes:
        assert theme.cells == tuple(tuple(c) for c in payload["themeCoords"][theme.word])

    # Crossing: concatenated spangram, display == word (no spaced form, D43).
    assert parsed.crossing.word == "HIGHANDDRY"
    assert parsed.crossing.display == "HIGHANDDRY"
    assert parsed.crossing.cells == tuple(tuple(c) for c in payload["spangramCoords"])

    # valid_words == solutions, unfiltered (research §2.2).
    assert parsed.valid_words == tuple(payload["solutions"])
    assert parsed.valid_words

    # Clue.
    assert parsed.clue == payload["clue"]

    # Number: 1 + days since the 2024-03-04 launch (NOT the payload id 1225).
    assert parsed.number == PUZZLE_NUMBER


def test_parse_discards_credits():
    """Credits are read only to prove they exist, then discarded (D43): the
    parsed result carries no editor/constructors fields at all."""
    parsed = strands_scraper.parse_strands(_fixture_payload(), PUZZLE_DATE)
    field_names = {f.name for f in dataclass_fields(parsed)}
    assert field_names == {"clue", "rows", "crossing", "themes", "valid_words", "number"}
    assert not hasattr(parsed, "editor")
    assert not hasattr(parsed, "constructors")


# --------------------------------------------------------------------------
# parse_strands — validation failures (research §2.1), each a ScraperError
# --------------------------------------------------------------------------


def _corrupt(mutate) -> dict:
    payload = _fixture_payload()
    mutate(payload)
    return payload


def test_parse_rejects_corrupt_board_size():
    def mutate(p):
        p["startingBoard"] = p["startingBoard"][:7]

    with pytest.raises(ScraperError, match="8 rows"):
        strands_scraper.parse_strands(_corrupt(mutate), PUZZLE_DATE)


def test_parse_rejects_short_board_row():
    """N3: rule 1 is 8 rows of EXACTLY 6 letters — a 5-letter row must fail
    even though the row count is right."""
    def mutate(p):
        p["startingBoard"][0] = "YTHAR"

    with pytest.raises(ScraperError, match="row 0 must be 6 letters"):
        strands_scraper.parse_strands(_corrupt(mutate), PUZZLE_DATE)


def test_parse_rejects_non_azel_board_row():
    """N3: rule 1 is A–Z only — a digit and a lowercase row must both fail."""
    def mutate_digit(p):
        p["startingBoard"][0] = "YTHAR1"

    def mutate_lower(p):
        p["startingBoard"][0] = "ythard"

    with pytest.raises(ScraperError, match="row 0 is not A"):
        strands_scraper.parse_strands(_corrupt(mutate_digit), PUZZLE_DATE)
    with pytest.raises(ScraperError, match="row 0 is not A"):
        strands_scraper.parse_strands(_corrupt(mutate_lower), PUZZLE_DATE)


def test_parse_rejects_non_adjacent_coords():
    def mutate(p):
        # ARID's third cell jumps from (1,5) to (5,1): not 8-adjacent.
        p["themeCoords"]["ARID"][2] = [5, 1]

    with pytest.raises(ScraperError, match="not 8-adjacent"):
        strands_scraper.parse_strands(_corrupt(mutate), PUZZLE_DATE)


def test_parse_rejects_repeated_cell():
    def mutate(p):
        # ARID's last cell moves to (0,4) — 8-adjacent to (1,5), so the
        # adjacency check passes, but (0,4) is already ARID's second cell.
        p["themeCoords"]["ARID"][3] = [0, 4]

    with pytest.raises(ScraperError, match="repeats cell"):
        strands_scraper.parse_strands(_corrupt(mutate), PUZZLE_DATE)


def test_parse_rejects_swapped_theme_coords():
    """Blocking 1 (review cycle 1): swapping the ARID and TALL coord entries
    — both 4 letters, structurally valid, tiling intact — yields ARID with
    cells spelling TALL on the board. Ordered letter equality must reject
    it (an unsolvable, frozen day otherwise)."""
    def mutate(p):
        p["themeCoords"]["ARID"], p["themeCoords"]["TALL"] = (
            p["themeCoords"]["TALL"],
            p["themeCoords"]["ARID"],
        )

    with pytest.raises(ScraperError, match="spell"):
        strands_scraper.parse_strands(_corrupt(mutate), PUZZLE_DATE)


def test_parse_rejects_spangram_coords_not_spelling_spangram():
    """Blocking 1 (review cycle 1): swapping the spangram's last two cells
    keeps the path 8-adjacent and repeat-free, but spells HIGHANDDYR — the
    board letters must equal the spangram IN ORDER."""
    def mutate(p):
        p["spangramCoords"][8], p["spangramCoords"][9] = (
            p["spangramCoords"][9],
            p["spangramCoords"][8],
        )

    with pytest.raises(ScraperError, match="spell"):
        strands_scraper.parse_strands(_corrupt(mutate), PUZZLE_DATE)


def test_parse_rejects_spangram_not_touching_opposite_sides():
    def mutate(p):
        # Re-use DEHYDRATED's own cells as the spangram's path: it spells
        # correctly and is 8-adjacent, but stays in rows 1–4 / cols 3–5 —
        # it touches neither opposite rows {0,7} nor opposite cols {0,5}.
        p["spangram"] = "DEHYDRATED"
        p["spangramCoords"] = p["themeCoords"]["DEHYDRATED"]

    with pytest.raises(ScraperError, match="opposite sides"):
        strands_scraper.parse_strands(_corrupt(mutate), PUZZLE_DATE)


def test_parse_rejects_tiling_gap():
    def mutate(p):
        # Drop TALL: only 44 of 48 cells covered.
        p["themeWords"].remove("TALL")
        del p["themeCoords"]["TALL"]

    with pytest.raises(ScraperError, match="not tiled"):
        strands_scraper.parse_strands(_corrupt(mutate), PUZZLE_DATE)


def _overlap_payload() -> dict:
    """A hand-built 8x6 payload whose ONLY defect is a tiling OVERLAP.

    The recorded fixture admits no overlap mutation that survives the
    letter-consistency check (brute-forced: single-cell moves, swaps and
    every alternate spelling path), so this synthetic board exercises the
    rule directly: theme NIGHT starts on the spangram's cell (3,0), so one
    cell is covered twice and (3,5) is left empty — 48 cells total, 47
    unique. Every path passes structure + ordered-letter validation and the
    spangram touches rows {0,7}, so the overlap check is what fires.
    """
    return {
        "status": "OK",
        "id": 1,
        "printDate": "2026-12-12",
        "themeWords": [
            "APPLE", "BEACH", "CRANE", "NIGHT",
            "EAGLE", "FROST", "HOUSE", "GLOBE",
        ],
        "editor": "Sam",
        "constructors": "Alex",
        "spangram": "SPANGRAM",
        "clue": "Test board",
        # Column 0 spells SPANGRAM top to bottom; each other row spells its
        # theme word horizontally (row 3's theme starts on the spangram).
        "startingBoard": [
            "SAPPLE",
            "PBEACH",
            "ACRANE",
            "NIGHTX",
            "GEAGLE",
            "RFROST",
            "AHOUSE",
            "MGLOBE",
        ],
        "solutions": [
            "APPLE", "BEACH", "CRANE", "NIGHT",
            "EAGLE", "FROST", "HOUSE", "GLOBE",
        ],
        "themeCoords": {
            "APPLE": [[0, c] for c in range(1, 6)],
            "BEACH": [[1, c] for c in range(1, 6)],
            "CRANE": [[2, c] for c in range(1, 6)],
            "NIGHT": [[3, 0], [3, 1], [3, 2], [3, 3], [3, 4]],
            "EAGLE": [[4, c] for c in range(1, 6)],
            "FROST": [[5, c] for c in range(1, 6)],
            "HOUSE": [[6, c] for c in range(1, 6)],
            "GLOBE": [[7, c] for c in range(1, 6)],
        },
        "spangramCoords": [[r, 0] for r in range(8)],
        "makeFree": False,
    }


def test_parse_rejects_tiling_overlap():
    with pytest.raises(ScraperError, match="overlap"):
        strands_scraper.parse_strands(_overlap_payload(), PUZZLE_DATE)


def test_theme_missing_from_solutions_is_added_to_valid_words(caplog):
    """D55: a theme word the source's dictionary lacks is not a rejection —
    the answer paths already prove it is on the board. It is appended to
    the valid words (after the source's own list) and logged."""
    def mutate(p):
        p["solutions"] = [w for w in p["solutions"] if w != "ARID"]

    payload = _corrupt(mutate)
    with caplog.at_level(logging.WARNING, logger="app.strands.scraper"):
        parsed = strands_scraper.parse_strands(payload, PUZZLE_DATE)

    assert parsed.valid_words == tuple(payload["solutions"]) + ("ARID",)
    assert "ARID" in caplog.text and "missing from the source's solutions" in caplog.text


def _dec16_payload() -> dict:
    return json.loads((FIXTURES / "strands-2026-12-16.json").read_text(encoding="utf-8"))


DEC16 = date(2026, 12, 16)


def test_recorded_2026_12_16_board_parses_despite_missing_theme_word():
    """Regression (D55): the real 2026-12-16 board failed every scrape attempt
    because ``PENNYSAVER`` is a theme word but not in the source's ``solutions``."""
    payload = _dec16_payload()
    assert "PENNYSAVER" in payload["themeWords"]
    assert "PENNYSAVER" not in payload["solutions"]  # the fixture's own shape

    parsed = strands_scraper.parse_strands(payload, DEC16)

    assert parsed.crossing.word == "MAILCARRIER"
    assert sorted(t.word for t in parsed.themes) == sorted(payload["themeWords"])
    assert parsed.valid_words == tuple(payload["solutions"]) + ("PENNYSAVER",)
    assert set(payload["themeWords"]) <= set(parsed.valid_words)
    assert parsed.number == 1018


async def test_scrape_strands_date_recorded_2026_12_16_persists_scraped_row(
    session_factory, tmp_path
):
    """End to end: the 2026-12-16 board is stored as a scraped row (not left
    for the generated fallback), with PENNYSAVER among its valid words."""
    puzzle_json = json.dumps(_dec16_payload()).encode("utf-8")

    async def handler(request: httpx.Request) -> httpx.Response:
        if str(request.url) == strands_scraper.strands_puzzle_url(DEC16):
            return httpx.Response(200, content=puzzle_json)
        return httpx.Response(404)  # Sidekick artwork is best-effort

    async with session_factory() as session:
        async with http_module.make_client(
            transport=httpx.MockTransport(handler)
        ) as client:
            row = await strands_scraper.scrape_strands_date(session, client, DEC16, tmp_path / "images")

    assert row.source == "scraped"
    assert row.number == 1018
    board = json.loads(row.board_json)
    assert "PENNYSAVER" in board["valid_words"]
    assert "PENNYSAVER" in [t["word"] for t in board["themes"]]
    for credit in FIXTURE_CREDITS:
        assert credit not in row.board_json


# Each mutation breaks one check on content the source already published: the job
# must not retry these (D55), so they raise the PERMANENT subclass.
_PERMANENT_MUTATIONS = {
    "missing key": lambda p: p.pop("startingBoard"),
    "board size": lambda p: p.update(startingBoard=p["startingBoard"][:7]),
    "tiling gap": lambda p: (p["themeWords"].remove("TALL"), p["themeCoords"].pop("TALL")),
    "short solution": lambda p: p.update(solutions=["AAA"] + p["solutions"]),
    "empty solutions": lambda p: p.update(solutions=[]),
    "missing clue": lambda p: p.pop("clue"),
}


@pytest.mark.parametrize("name", sorted(_PERMANENT_MUTATIONS))
def test_validation_failures_are_permanent(name):
    with pytest.raises(PermanentScrapeError):
        strands_scraper.parse_strands(_corrupt(_PERMANENT_MUTATIONS[name]), PUZZLE_DATE)


def test_print_date_mismatch_is_retryable_not_permanent():
    """A stale or wrong-date response can clear on a later attempt."""
    payload = _fixture_payload()
    payload["printDate"] = "2026-12-11"
    with pytest.raises(ScraperError) as info:
        strands_scraper.parse_strands(payload, PUZZLE_DATE)
    assert not isinstance(info.value, PermanentScrapeError)


@pytest.mark.parametrize("status,body", [
    (404, {"status": "ERROR", "errors": ["Not Found"]}),  # not published yet
    (200, {"status": "ERROR"}),
    (500, {}),
])
async def test_fetch_failures_are_retryable_not_permanent(status, body):
    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(status, json=body)

    async with http_module.make_client(
        transport=httpx.MockTransport(handler)
    ) as client:
        with pytest.raises(ScraperError) as info:
            await strands_scraper.fetch_strands_json(client, PUZZLE_DATE)
    assert not isinstance(info.value, PermanentScrapeError)


def test_parse_rejects_short_solution_entry():
    def mutate(p):
        p["solutions"] = ["AAA"] + p["solutions"]

    with pytest.raises(ScraperError, match="4\\+ letters"):
        strands_scraper.parse_strands(_corrupt(mutate), PUZZLE_DATE)


def test_parse_rejects_print_date_mismatch():
    payload = _fixture_payload()
    payload["printDate"] = "2026-12-11"
    with pytest.raises(ScraperError, match="printDate mismatch"):
        strands_scraper.parse_strands(payload, PUZZLE_DATE)


def test_parse_rejects_missing_editor():
    """N4: ``editor`` exists only to prove the credits field was seen before
    being discarded — a payload missing it must raise, not slip through."""
    payload = _fixture_payload()
    del payload["editor"]
    with pytest.raises(ScraperError, match="missing 'editor'"):
        strands_scraper.parse_strands(payload, PUZZLE_DATE)


def test_parse_rejects_missing_constructors():
    payload = _fixture_payload()
    del payload["constructors"]
    with pytest.raises(ScraperError, match="missing 'constructors'"):
        strands_scraper.parse_strands(payload, PUZZLE_DATE)


def test_spangram_absent_from_solutions_is_accepted():
    """The spangram's absence from ``solutions`` is an observation, NOT a
    rejection rule (research §2.1 rule 6 — the engine checks answer cells
    before the word list)."""
    payload = _fixture_payload()
    assert "HIGHANDDRY" not in payload["solutions"]  # the fixture's own shape
    parsed = strands_scraper.parse_strands(payload, PUZZLE_DATE)  # must not raise
    assert parsed.crossing.word == "HIGHANDDRY"


# --------------------------------------------------------------------------
# Derived lightbulb rows (research §4.2)
# --------------------------------------------------------------------------


def test_derived_hint_rows_gentle_to_strong():
    parsed = strands_scraper.parse_strands(_fixture_payload(), PUZZLE_DATE)
    rows = strands_scraper.derived_hint_rows(parsed)
    assert rows == [
        {"label": "Word count", "answer": "6 theme words plus the crossing word"},
        {"label": "Word lengths", "answer": "4, 4, 5, 7, 8, 10"},
        {"label": "First letters", "answer": "A, D, E, L, P, T"},
        {"label": "Crossing word", "answer": "HIGHANDDRY"},
    ]


def test_derived_hint_rows_single_theme_word_is_singular():
    """N6: the word-count row must read "1 theme word", not "1 theme words"."""
    parsed = strands_scraper.ParsedStrands(
        clue="Test",
        rows=("AAAAAA",) * 8,
        crossing=strands_scraper.Crossing(word="AB", display="AB", cells=((0, 0), (1, 0))),
        themes=(strands_scraper.Theme(word="ABC", cells=((0, 1), (0, 2), (0, 3))),),
        valid_words=("ABCD",),
        number=1,
    )
    rows = strands_scraper.derived_hint_rows(parsed)
    assert rows[0]["answer"] == "1 theme word plus the crossing word"


# --------------------------------------------------------------------------
# scrape_strands_date end-to-end (real temp SQLite + tmp images dir)
# --------------------------------------------------------------------------


async def test_scrape_strands_date_persists_row(session_factory, tmp_path):
    images_dir = tmp_path / "images"

    async with session_factory() as session:
        async with _fixture_client() as client:
            row = await strands_scraper.scrape_strands_date(session, client, PUZZLE_DATE, images_dir)

    assert row.puzzle_date == "2026-12-12"
    assert row.number == PUZZLE_NUMBER
    assert row.source == "scraped"
    assert row.theme_slug == "scraped"
    assert row.seed == "2026-12-12"
    assert row.generator_version == 0

    board = json.loads(row.board_json)
    assert board["clue"] == "Why not both?"
    assert board["rows"] == _fixture_payload()["startingBoard"]
    assert board["crossing"] == {
        "word": "HIGHANDDRY",
        "display": "HIGHANDDRY",
        "cells": _fixture_payload()["spangramCoords"],
    }
    assert [t["word"] for t in board["themes"]] == [
        "ARID", "TALL", "LOFTY", "PARCHED", "ELEVATED", "DEHYDRATED",
    ]
    assert board["valid_words"] == _fixture_payload()["solutions"]
    # author is null (credits never stored, D43) — no credits anywhere in the
    # payload, not even the fixture's placeholder names.
    assert board["author"] is None
    assert "editor" not in board and "constructors" not in board
    for credit in FIXTURE_CREDITS:
        assert credit not in row.board_json

    assert json.loads(row.hints_json) == strands_scraper.derived_hint_rows(
        strands_scraper.parse_strands(_fixture_payload(), PUZZLE_DATE)
    )

    # Artwork: filename from the parsed URL (never constructed), rendition
    # from the stem suffix (wordle.py pattern).
    assert row.artwork_path == str(
        images_dir / "12strands-art-1225-mediumSquareAt3X.jpg"
    )
    assert row.artwork_rendition == "mediumSquareAt3X"
    assert Path(row.artwork_path).exists()
    assert Path(row.artwork_path).read_bytes() == FAKE_IMAGE

    # Exactly one row for the date.
    async with session_factory() as session:
        count = (
            await session.execute(select(func.count()).select_from(models.StrandsPuzzle))
        ).scalar_one()
    assert count == 1


async def test_scrape_strands_date_sidekick_404_persists_without_artwork(
    session_factory, tmp_path
):
    """Best-effort artwork (D43): a missing Sidekick article must never fail
    the scrape — the row persists with no artwork."""
    async with session_factory() as session:
        async with _fixture_client(sidekick_status=404) as client:
            row = await strands_scraper.scrape_strands_date(session, client, PUZZLE_DATE, tmp_path / "images")

    assert row.source == "scraped"
    assert row.artwork_path is None
    assert row.artwork_rendition is None
    board = json.loads(row.board_json)
    assert board["crossing"]["word"] == "HIGHANDDRY"


async def test_scrape_strands_date_artwork_download_failure_is_best_effort(
    session_factory, tmp_path
):
    """A Sidekick page that loads but whose artwork download fails is still
    best-effort: row persisted, no artwork."""
    async with session_factory() as session:
        async with _fixture_client(image_status=500) as client:
            row = await strands_scraper.scrape_strands_date(session, client, PUZZLE_DATE, tmp_path / "images")

    assert row.source == "scraped"
    assert row.artwork_path is None


async def test_scrape_strands_date_keeps_existing_artwork_on_best_effort_miss(
    session_factory, tmp_path
):
    """N1 (review cycle 1): a re-scrape whose Sidekick fetch fails must NOT
    wipe artwork a previous scrape already stored — the artwork columns are
    only assigned when the fresh artwork is not None."""
    images_dir = tmp_path / "images"
    async with session_factory() as session:
        async with _fixture_client() as client:
            first = await strands_scraper.scrape_strands_date(session, client, PUZZLE_DATE, images_dir)
    assert first.artwork_path is not None
    assert first.artwork_rendition == "mediumSquareAt3X"

    async with session_factory() as session:
        async with _fixture_client(sidekick_status=404) as client:
            second = await strands_scraper.scrape_strands_date(session, client, PUZZLE_DATE, images_dir)

    assert second.artwork_path == first.artwork_path
    assert second.artwork_rendition == first.artwork_rendition
    assert second.source == "scraped"  # the board itself was still refreshed


async def test_scrape_strands_date_served_row_is_frozen(session_factory, tmp_path):
    """Freeze rule (research §5): a row with ``served_at`` set is never
    overwritten — the scrape returns it unchanged and fetches nothing."""
    served = models.StrandsPuzzle(
        puzzle_date="2026-12-12",
        number=1,
        theme_slug="rainy-day",
        board_json=json.dumps({"sentinel": "generated board"}),
        hints_json="[]",
        seed="rainy-day",
        generator_version=1,
        source="generated",
        served_at=datetime.now(timezone.utc),
    )
    async with session_factory() as session:
        session.add(served)
        await session.commit()

    calls: list[str] = []
    async with session_factory() as session:
        async with _fixture_client(calls=calls) as client:
            row = await strands_scraper.scrape_strands_date(session, client, PUZZLE_DATE, tmp_path / "images")

    assert row.board_json == json.dumps({"sentinel": "generated board"})
    assert row.source == "generated"
    assert row.theme_slug == "rainy-day"
    assert calls == []  # frozen day: no network at all

    async with session_factory() as session:
        count = (
            await session.execute(select(func.count()).select_from(models.StrandsPuzzle))
        ).scalar_one()
    assert count == 1


async def test_scrape_strands_date_replaces_unserved_row(session_factory, tmp_path):
    """An unserved generated fallback row for the date is REPLACED by the
    scraped board (research §5), not duplicated."""
    unserved = models.StrandsPuzzle(
        puzzle_date="2026-12-12",
        number=7,
        theme_slug="rainy-day",
        board_json=json.dumps({"sentinel": "generated board"}),
        hints_json="[]",
        seed="rainy-day",
        generator_version=1,
        source="generated",
    )
    async with session_factory() as session:
        session.add(unserved)
        await session.commit()

    async with session_factory() as session:
        async with _fixture_client() as client:
            row = await strands_scraper.scrape_strands_date(session, client, PUZZLE_DATE, tmp_path / "images")

    assert row.source == "scraped"
    assert row.theme_slug == "scraped"
    assert row.seed == "2026-12-12"
    assert row.generator_version == 0
    assert row.number == PUZZLE_NUMBER
    assert "HIGHANDDRY" in row.board_json
    assert "sentinel" not in row.board_json

    async with session_factory() as session:
        count = (
            await session.execute(select(func.count()).select_from(models.StrandsPuzzle))
        ).scalar_one()
    assert count == 1


async def test_scrape_strands_date_idempotent_double_scrape(session_factory, tmp_path):
    """Calling twice for the same date must not duplicate or corrupt."""
    images_dir = tmp_path / "images"
    async with session_factory() as session:
        async with _fixture_client() as client:
            first = await strands_scraper.scrape_strands_date(session, client, PUZZLE_DATE, images_dir)
    first_board = first.board_json
    first_hints = first.hints_json

    async with session_factory() as session:
        async with _fixture_client() as client:
            second = await strands_scraper.scrape_strands_date(session, client, PUZZLE_DATE, images_dir)

    assert second.board_json == first_board
    assert second.hints_json == first_hints
    assert second.number == first.number
    assert second.source == "scraped"

    async with session_factory() as session:
        count = (
            await session.execute(select(func.count()).select_from(models.StrandsPuzzle))
        ).scalar_one()
    assert count == 1


# --------------------------------------------------------------------------
# Schema migration (S1: source + artwork columns on the puzzle table)
# --------------------------------------------------------------------------

# The pre-S1 puzzle table exactly as create_all produced it before the
# source/artwork columns existed; the old table name in the raw DDL below is
# the old-DB state the rename migration proves gets renamed with its data.
OLD_PUZZLES_TABLE_DDL = """
CREATE TABLE trails_puzzles (
    id INTEGER NOT NULL PRIMARY KEY,
    puzzle_date VARCHAR(10) NOT NULL,
    number INTEGER NOT NULL,
    theme_slug VARCHAR(60) NOT NULL,
    board_json TEXT NOT NULL,
    hints_json TEXT NOT NULL,
    seed VARCHAR(40) NOT NULL,
    generator_version INTEGER NOT NULL,
    served_at DATETIME,
    created_at DATETIME NOT NULL,
    UNIQUE (puzzle_date)
)
"""


async def _columns(engine, table: str) -> set[str]:
    async with engine.connect() as conn:
        def _cols(sync_conn):
            rows = sync_conn.exec_driver_sql(f"PRAGMA table_info({table})").fetchall()
            return {row[1] for row in rows}

        return await conn.run_sync(_cols)


async def _column_default(engine, table: str, column: str):
    """The DDL DEFAULT expression for a column (PRAGMA table_info ``dflt_value``).

    Returns ``None`` when the column has no DDL default. Unlike an ORM insert
    (which fires the column's client-side ``default`` and never consults the
    DDL DEFAULT), this reads the schema directly, so it fails if
    ``server_default`` is dropped from the model.
    """
    async with engine.connect() as conn:
        def _default(sync_conn):
            rows = sync_conn.exec_driver_sql(f"PRAGMA table_info({table})").fetchall()
            for row in rows:  # (cid, name, type, notnull, dflt_value, pk)
                if row[1] == column:
                    return row[4]
            return None

        return await conn.run_sync(_default)


async def test_migration_adds_source_and_artwork_columns(tmp_path):
    """A deployed DB created before S1 gains source/artwork columns via
    ``_migrate``; existing rows keep the 'generated' default (test_migration
    pattern — real temp SQLite, raw old DDL)."""
    engine = db.make_engine(f"sqlite+aiosqlite:///{tmp_path / 'old.db'}")
    try:
        def _build(sync_conn):
            sync_conn.exec_driver_sql(OLD_PUZZLES_TABLE_DDL)
            sync_conn.exec_driver_sql(
                "INSERT INTO trails_puzzles "
                "(puzzle_date, number, theme_slug, board_json, hints_json, seed, "
                "generator_version, created_at) "
                "VALUES ('2026-12-12', 1, 'rainy-day', '{}', '[]', 'rainy-day', 1, "
                "'2026-12-12 00:00:00')"
            )

        async with engine.begin() as conn:
            await conn.run_sync(_build)

        assert "source" not in await _columns(engine, "trails_puzzles")

        await db.init_db(engine)
        await db.init_db(engine)  # idempotent: re-run is a safe no-op

        cols = await _columns(engine, "strands_puzzles")
        assert {"source", "artwork_path", "artwork_rendition"} <= cols

        factory = db.make_session_factory(engine)
        async with factory() as session:
            row = (
                await session.execute(select(models.StrandsPuzzle))
            ).scalar_one()
            assert row.puzzle_date == "2026-12-12"
            assert row.source == "generated"  # old row keeps the default
            assert row.artwork_path is None
            assert row.artwork_rendition is None
    finally:
        await engine.dispose()


async def test_fresh_db_has_source_and_artwork_columns(engine):
    """A brand-new database gets the columns from create_all (no migration),
    and the DDL-level ``source`` default matches the migration ALTER."""
    cols = await _columns(engine, "strands_puzzles")
    assert {"source", "artwork_path", "artwork_rendition"} <= cols

    # Pin the DDL default directly (PRAGMA). An ORM insert fires the column's
    # client-side ``default`` and never consults the DDL DEFAULT, so this is
    # the assertion that fails if ``server_default`` is dropped from the model
    # (review cycle 2, blocking N5).
    assert await _column_default(engine, "strands_puzzles", "source") == "'generated'"

    # Runtime proof: a raw-SQL insert that omits ``source`` (bypassing the ORM
    # client default) lands on 'generated' from the DDL DEFAULT. ``created_at``
    # is supplied explicitly — it is NOT NULL with only a client-side default.
    factory = db.make_session_factory(engine)
    async with factory() as session:
        await session.execute(
            text(
                "INSERT INTO strands_puzzles "
                "(puzzle_date, number, theme_slug, board_json, hints_json, "
                "seed, generator_version, created_at) VALUES "
                "('2026-12-13', 1015, 'scraped', '{}', '[]', '2026-12-13', 0, "
                "'2026-12-13 00:00:00')"
            )
        )
        await session.commit()
        row = (
            await session.execute(
                select(models.StrandsPuzzle).where(
                    models.StrandsPuzzle.puzzle_date == "2026-12-13"
                )
            )
        ).scalar_one()
        assert row.source == "generated"
        assert row.artwork_path is None
        assert row.artwork_rendition is None
