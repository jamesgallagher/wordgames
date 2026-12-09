"""``window.__preloadedData`` JS-literal handling — string-aware, no mocks.

The preloaded payload is a JS object literal, so bare ``undefined`` / ``NaN``
/ ``Infinity`` must become ``null`` before ``json`` can read it. The rewrite
must not touch quoted text: a lookbehind regex corrupted string content
(Stage A2 review finding), so these tests pin scanner behaviour on strings,
identifier boundaries, escapes and the trailing semicolon.
"""

from pathlib import Path

from app import scraper

FIXTURES = Path(__file__).parent / "fixtures"


def _preloaded(source: str) -> str:
    return f"window.__preloadedData = {source};"


# --- bare tokens in value positions ---------------------------------------


def test_bare_tokens_in_value_positions_become_null():
    data = scraper._extract_preloaded_data(
        _preloaded('{"a":undefined,"b":NaN,"c":Infinity}')
    )
    assert data == {"a": None, "b": None, "c": None}


def test_bare_tokens_followed_by_trailing_semicolon_parse():
    # raw_decode must still tolerate the ``;`` after the object literal.
    data = scraper._extract_preloaded_data(
        'window.__preloadedData = {"a":undefined};\n</script><p>tail</p>'
    )
    assert data == {"a": None}


def test_tokens_inside_arrays_become_null():
    data = scraper._extract_preloaded_data(
        _preloaded('{"list":[undefined,NaN,"Infinity"]}')
    )
    assert data == {"list": [None, None, "Infinity"]}


# --- quoted strings are preserved verbatim --------------------------------


def test_reviewer_reproduction_string_content_unchanged():
    # The exact input from the card-reviewer's blocking finding.
    data = scraper._extract_preloaded_data(
        _preloaded('{"note":"literal:NaN, undefined and Infinity"}')
    )
    assert data == {"note": "literal:NaN, undefined and Infinity"}


def test_string_values_round_trip_unchanged():
    source = '{"a":"undefined","b":"NaN","c":"Infinity","d":", NaN"}'
    assert scraper._extract_preloaded_data(_preloaded(source)) == {
        "a": "undefined",
        "b": "NaN",
        "c": "Infinity",
        "d": ", NaN",
    }


def test_single_quoted_strings_are_also_preserved():
    # JS literals may use single quotes; the scanner tracks them as strings
    # and still substitutes a bare token after the following separator.
    assert scraper._js_literals_to_json("{'note':'a: NaN','x':undefined}") == (
        "{'note':'a: NaN','x':null}"
    )


def test_escaped_quotes_inside_strings():
    data = scraper._extract_preloaded_data(
        _preloaded(r'{"note":"he said \"NaN\" ok","other":"undefined"}')
    )
    assert data == {"note": 'he said "NaN" ok', "other": "undefined"}


def test_backslash_before_closing_quote_does_not_end_string_early():
    # ``"text\\"`` is a string ending in a backslash, not an opening escape.
    data = scraper._extract_preloaded_data(
        _preloaded(r'{"path":"C:\\","note":"undefined"}')
    )
    assert data == {"path": "C:\\", "note": "undefined"}


# --- identifier boundaries -------------------------------------------------


def test_tokens_as_substrings_of_longer_identifiers_untouched():
    source = '{"x":"undefinedish","y":myUndefined}'
    # The scanner must only rewrite standalone tokens; ``myUndefined`` stays
    # as-is (and so the literal is still not valid JSON — the point here is
    # that no substring substitution happened).
    assert scraper._js_literals_to_json(source) == source


def test_identifier_words_as_keys_parse_unchanged():
    data = scraper._extract_preloaded_data(
        _preloaded('{"myUndefined":1,"undefinedish":"NaN","InfinityPlus":true}')
    )
    assert data == {"myUndefined": 1, "undefinedish": "NaN", "InfinityPlus": True}


# --- the recorded fixture still yields the four hint words -----------------


def test_fixture_hint_words_unchanged():
    html = (FIXTURES / "companion-2026-12-09.html").read_text(encoding="utf-8")
    parsed = scraper.parse_companion(html)
    assert parsed.hint_words == ("GLANCE", "REGULATOR", "SCALES", "STRING")
