"""Strands dictionary, blocklist and board word search (card T1a).

Uses the real shipped dictionary and blocklist files and hand-built boards;
nothing is mocked (D26).
"""

from app.strands import words
from app.strands.board import ROWS
from app.strands.words import WordList

FILLER = "QQQQQQ"


def rows_with(*top: str) -> list[str]:
    return list(top) + [FILLER] * (ROWS - len(top))


# Row 0: C A T S . .   Row 1: . O . . . .
TACO_BOARD = rows_with("CATSQQ", "QOQQQQ")


def test_word_list_lookups_are_upper_case_and_exact():
    wl = WordList(["cats", " Coat ", "", "coats"])
    assert len(wl) == 3
    assert "CATS" in wl and "COAT" in wl
    assert "cats" not in wl and "CAT" not in wl and 42 not in wl
    assert wl.has_prefix("CO") and wl.has_prefix("COATS")
    assert not wl.has_prefix("COATSS") and not wl.has_prefix("Z")
    assert wl.max_length == 5


def test_find_words_follows_adjacency_and_never_reuses_a_cell():
    wl = WordList(["TACO", "COAT", "CATS", "CAST", "ATAT", "CAT", "SCAT"])
    found = words.find_words(TACO_BOARD, wl)
    # TACO and COAT use the diagonal C(0,0)-O(1,1); CATS runs along row 0.
    assert found == {"TACO", "COAT", "CATS"}
    # CAST: S is not next to A. ATAT: needs a second A and T (no reuse).
    # CAT: too short. SCAT: S is not next to C.


def test_find_words_respects_length_limits():
    wl = WordList(["TACO", "COAT", "CATS"])
    assert words.find_words(TACO_BOARD, wl, max_length=3) == set()
    assert words.find_words(TACO_BOARD, wl, min_length=5) == set()


def test_trace_paths_lists_every_route():
    assert words.trace_paths(TACO_BOARD, "coat") == [[(0, 0), (1, 1), (0, 1), (0, 2)]]
    assert words.trace_paths(TACO_BOARD, "CAST") == []
    assert words.trace_paths(TACO_BOARD, "") == []


def test_only_on_own_cells_allows_swapping_identical_letters():
    # B O . / O K .  ->  BOOK two ways, both over the same four cells.
    rows = rows_with("BOQQQQ", "OKQQQQ")
    own = [(0, 0), (0, 1), (1, 0), (1, 1)]
    assert len(words.trace_paths(rows, "BOOK")) == 2
    assert words.only_on_own_cells(rows, "BOOK", own)


def test_only_on_own_cells_rejects_a_second_route_over_other_cells():
    # A second K next to the top O lets BOOK end on another cell.
    rows = rows_with("BOKQQQ", "OKQQQQ")
    own = [(0, 0), (0, 1), (1, 0), (1, 1)]
    assert not words.only_on_own_cells(rows, "BOOK", own)


def test_only_on_own_cells_is_false_when_the_word_is_not_there():
    assert not words.only_on_own_cells(TACO_BOARD, "BOOK", [(0, 0)])


def test_blocklist_loads_and_is_upper_case():
    blocked = words.blocklist()
    assert len(blocked) > 50
    assert all(w == w.upper() and w.isalpha() for w in blocked)


def test_dictionary_loads_the_shipped_word_list_minus_the_blocklist():
    wl = words.dictionary()
    assert len(wl) > 350_000
    for common in ("PUDDLE", "UMBRELLA", "THUNDER", "COAT", "RAINCOAT"):
        assert common in wl
    assert not (words.blocklist() & set(wl.words()))
    lengths = {len(w) for w in wl.words()}
    assert min(lengths) == 4 and max(lengths) == 15


def test_blocked_words_on_board_finds_traceable_blocklist_words():
    bad = next(w for w in sorted(words.blocklist()) if len(w) == 4)
    rows = rows_with(bad + "QQ")
    assert bad in words.blocked_words_on_board(rows)
    assert words.blocked_words_on_board(TACO_BOARD) == set()


def test_valid_words_adds_answers_drops_blocklist_and_sorts():
    bad = next(w for w in sorted(words.blocklist()) if len(w) == 4)
    rows = rows_with("CATSQQ", "QOQQQQ", bad + "QQ")
    wl = WordList(["TACO", "COAT", bad])
    result = words.valid_words(rows, answers=["cats"], word_list=wl)
    assert result == ["CATS", "COAT", "TACO"]


def test_real_dictionary_search_on_a_dense_board():
    """The dense-board search finds the expected words — deterministically.

    Per D41 there is deliberately NO wall-clock guard here (the old
    ``elapsed < 5`` assertion could flake on a loaded CI runner and timing
    is not what the search promises): its cost is bounded by construction —
    a prefix-pruned DFS over a fixed board with attempt counts, never
    seconds (generator.py's docstring). The assertions below are the
    machine-independent contract: richness (>200 words), specific traces
    and the length window.
    """
    rows = [
        "STARED",
        "LINESO",
        "PAROTE",
        "MENDIS",
        "CORALT",
        "BEASTR",
        "UNITED",
        "HOMERS",
    ]
    found = words.valid_words(rows, answers=[])
    assert len(found) > 200
    assert {"STARE", "STARED", "LINES", "CORAL", "UNITED"} <= set(found)
    assert all(4 <= len(w) <= 15 for w in found)
