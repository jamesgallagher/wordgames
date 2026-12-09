"""Pure parsing against the recorded fixtures — no network, no mocks.

Fixtures (AGENTS.md "Verified technical facts", recorded 2026-12-09):
- connections-2026-12-09.json: id 1399, categories GLIMPSE / SCUBA GEAR /
  ZODIAC SYMBOLS / SILLY ___ (16 cards with positions).
- companion-2026-12-09.html: four ExperimentalBlock_Reveal answers
  GLANCE / REGULATOR / SCALES / STRING in difficulty order.
"""

import json
from pathlib import Path

from app import scraper

FIXTURES = Path(__file__).parent / "fixtures"


def _puzzle_payload() -> dict:
    return json.loads((FIXTURES / "connections-2026-12-09.json").read_text(encoding="utf-8"))


def _companion_html() -> str:
    return (FIXTURES / "companion-2026-12-09.html").read_text(encoding="utf-8")


def test_parse_puzzle_identity_and_categories():
    parsed = scraper.parse_puzzle(_puzzle_payload())
    assert parsed.nyt_id == 1399
    assert parsed.editor == "Wyna Liu"
    # Category order encodes difficulty (D5): 0=Yellow … 3=Purple.
    assert [c.colour_index for c in parsed.categories] == [0, 1, 2, 3]
    assert [c.title for c in parsed.categories] == [
        "GLIMPSE",
        "SCUBA GEAR",
        "ZODIAC SYMBOLS",
        "SILLY ___",
    ]


def test_parse_puzzle_words_and_board_positions():
    parsed = scraper.parse_puzzle(_puzzle_payload())
    words = {w.content: w.board_position for c in parsed.categories for w in c.words}
    assert len(words) == 16
    assert sorted(words.values()) == list(range(16))
    assert words == {
        # GLIMPSE (yellow)
        "GANDER": 0,
        "GLANCE": 15,
        "LOOK": 10,
        "PEEP": 12,
        # SCUBA GEAR (green)
        "FINS": 3,
        "MASK": 6,
        "REGULATOR": 14,
        "TANK": 9,
        # ZODIAC SYMBOLS (blue)
        "BULL": 4,
        "LION": 13,
        "RAM": 8,
        "SCALES": 2,
        # SILLY ___ (purple)
        "BILLY": 7,
        "GOOSE": 5,
        "PUTTY": 11,
        "STRING": 1,
    }


def test_parse_puzzle_words_belong_to_right_category():
    parsed = scraper.parse_puzzle(_puzzle_payload())
    by_title = {c.title: {w.content for w in c.words} for c in parsed.categories}
    assert by_title["GLIMPSE"] == {"GANDER", "GLANCE", "LOOK", "PEEP"}
    assert by_title["SCUBA GEAR"] == {"FINS", "MASK", "REGULATOR", "TANK"}
    assert by_title["ZODIAC SYMBOLS"] == {"BULL", "LION", "RAM", "SCALES"}
    assert by_title["SILLY ___"] == {"BILLY", "GOOSE", "PUTTY", "STRING"}


def test_parse_companion_hint_words_in_difficulty_order():
    parsed = scraper.parse_companion(_companion_html())
    # Tuple index = colour index 0–3 (D5/D11); document order = difficulty order.
    assert parsed.hint_words == ("GLANCE", "REGULATOR", "SCALES", "STRING")


def test_parse_companion_prefers_square_rendition():
    parsed = scraper.parse_companion(_companion_html())
    # The fixture has both og:image (facebookJumbo) and JSON-LD
    # mediumSquareAt3X (1800×1800); the square rendition must win.
    assert parsed.artwork_url == (
        "https://static01.nyt.com/images/2026/12/08/crosswords/"
        "09connections-art-1399/09connections-art-1399-mediumSquareAt3X.jpg"
    )
    assert parsed.artwork_credit == "Calum Heath"


def test_verify_companion_accepts_fixture_title():
    # Fixture title: "NYT Connections Answers for December 9, 2026 - The New York Times"
    from datetime import date

    scraper.verify_companion(_companion_html(), date(2026, 12, 9))