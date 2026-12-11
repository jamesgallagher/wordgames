"""Wordle parsing tests (card W1a): recorded fixtures only, no mocks.

``parse_wordle`` / ``parse_wordle_review`` run against the recorded 2026-12-11
fixture (AGENTS.md D26: never mock our own parsers; tests never hit live NYT).
"""

import json
from pathlib import Path

import pytest

from app.scraper import ScraperError
from app.wordle import parse_wordle, parse_wordle_review, verify_review

FIXTURES = Path(__file__).parent / "fixtures"


def _fixture(name: str) -> str:
    return (FIXTURES / name).read_text(encoding="utf-8")


# --------------------------------------------------------------------------
# parse_wordle (svc JSON)
# --------------------------------------------------------------------------


def test_parse_wordle_fixture():
    payload = json.loads(_fixture("wordle-2026-12-11.json"))
    parsed = parse_wordle(payload)
    assert parsed.solution == "ZILCH"  # stored UPPERCASE
    assert parsed.puzzle_number == 2001  # days_since_launch
    assert parsed.nyt_id == 2383
    assert parsed.editor == "Tracy Bennett"


def test_parse_wordle_rejects_non_five_letter_solution():
    payload = json.loads(_fixture("wordle-2026-12-11.json"))
    payload["solution"] = "notaword"
    with pytest.raises(ScraperError):
        parse_wordle(payload)


# --------------------------------------------------------------------------
# parse_wordle_review (article HTML)
# --------------------------------------------------------------------------


def test_parse_wordle_review_fixture():
    review = parse_wordle_review(_fixture("wordle-review-2001.html"))
    assert review.hints == (
        ("Give me a consonant", "C"),
        ("Give me a vowel", "I"),
    )
    assert review.spoiler_word == "ZILCH"
    assert "nothing or zero" in review.spoiler_text
    # Curly apostrophe is normalised to a straight quote.
    assert "\u2019" not in review.spoiler_text
    assert "Today's word is ZILCH" in review.spoiler_text
    assert review.artwork_url == (
        "https://static01.nyt.com/images/2026/12/10/crosswords/"
        "11wordle-review-art-2001/11wordle-review-art-2001-mediumSquareAt3X.jpg"
    )
    assert review.artwork_credit == "Iryna Korshak"


def _synthetic_review_html(blocks: list[dict], with_artwork: bool = True) -> str:
    """Minimal page with a ``__preloadedData`` literal holding the given blocks."""
    preloaded = json.dumps({"content": blocks})
    ld = ""
    if with_artwork:
        ld = (
            '<script type="application/ld+json">'
            + json.dumps(
                {
                    "@type": "Article",
                    "image": {
                        "url": "https://static01.nyt.com/images/x/y-mediumSquareAt3X.jpg",
                        "creditText": "Test Artist",
                    },
                }
            )
            + "</script>"
        )
    return f"<html><head>{ld}</head><script>window.__preloadedData = {preloaded};</script></html>"


def _reveal_block(clue: str, answer: str, content: list | None = None) -> dict:
    return {
        "dataType": "ExperimentalBlock_Reveal",
        "data": json.dumps({"clue": clue, "answer": answer, "content": content or []}),
    }


def test_wrong_reveal_block_count_raises():
    # Too few blocks (2 instead of 3).
    html = _synthetic_review_html(
        [_reveal_block("c", "C"), _reveal_block("v", "I")]
    )
    with pytest.raises(ScraperError, match="found 2"):
        parse_wordle_review(html)

    # Too many (4: three valid + one extra).
    html = _synthetic_review_html(
        [
            _reveal_block("c", "C"),
            _reveal_block("v", "I"),
            _reveal_block("click", "", [{"type": "text", "text": "word is ZILCH"}]),
            _reveal_block("extra", "X"),
        ]
    )
    with pytest.raises(ScraperError, match="found 4"):
        parse_wordle_review(html)


def test_reveal_substring_data_type_not_counted():
    """``ExperimentalBlock_Reveal_paragraph`` contains the substring but must
    NOT match — only the exact ``dataType`` field counts."""
    paragraph_block = {
        "dataType": "ExperimentalBlock_Reveal_paragraph",
        "data": json.dumps({"clue": "x", "answer": "Y"}),
    }
    html = _synthetic_review_html(
        [
            _reveal_block("c", "C"),
            _reveal_block("v", "I"),
            _reveal_block("click", "", [{"type": "text", "text": "word is ZILCH"}]),
            paragraph_block,
        ]
    )
    review = parse_wordle_review(html)
    assert len(review.hints) == 2


def test_spoiler_without_answer_word_raises():
    html = _synthetic_review_html(
        [
            _reveal_block("c", "C"),
            _reveal_block("v", "I"),
            _reveal_block("click", "", [{"type": "text", "text": "no word here"}]),
        ]
    )
    with pytest.raises(ScraperError, match="word is"):
        parse_wordle_review(html)


# --------------------------------------------------------------------------
# verify_review
# --------------------------------------------------------------------------


def test_verify_review_passes_on_match():
    review = parse_wordle_review(_fixture("wordle-review-2001.html"))
    verify_review(review, "zilch")  # case-insensitive cross-check
    verify_review(review, "ZILCH")


def test_verify_review_raises_on_mismatch():
    review = parse_wordle_review(_fixture("wordle-review-2001.html"))
    with pytest.raises(ScraperError, match="does not match"):
        verify_review(review, "OTHER")
