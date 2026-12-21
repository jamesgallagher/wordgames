"""Strands board geometry (card T1a). Pure functions, no mocks (D26)."""

import pytest

from app.strands import board
from app.strands.board import BoardError

FILLER = "QQQQQQ"


def rows_with(*top: str) -> list[str]:
    """A board whose first rows are *top* and the rest filler."""
    return list(top) + [FILLER] * (board.ROWS - len(top))


def test_board_shape_constants():
    assert (board.ROWS, board.COLS, board.CELL_COUNT) == (8, 6, 48)
    assert (board.MIN_WORD, board.MAX_WORD) == (4, 24)
    assert len(board.all_cells()) == 48


@pytest.mark.parametrize(
    "cell, count",
    [((0, 0), 3), ((7, 5), 3), ((0, 3), 5), ((4, 0), 5), ((3, 3), 8)],
)
def test_neighbours_include_diagonals_and_stay_on_board(cell, count):
    found = board.neighbours(cell)
    assert len(found) == count
    assert cell not in found
    assert all(board.in_bounds(n) and board.adjacent(cell, n) for n in found)


def test_adjacent():
    assert board.adjacent((2, 2), (3, 3))
    assert board.adjacent((2, 2), (2, 1))
    assert not board.adjacent((2, 2), (2, 2))
    assert not board.adjacent((2, 2), (4, 2))


@pytest.mark.parametrize(
    "rows, message",
    [
        (["ABCDEF"] * 7, "8 rows"),
        (["ABCDEF"] * 7 + ["ABCDE"], "row 7 has 5"),
        (["ABCDEF"] * 7 + ["abcdef"], "upper-case"),
        (["ABCDEF"] * 7 + ["ABC1EF"], "upper-case"),
        (["ABCDEF"] * 7 + ["ABCDÉF"], "upper-case"),
    ],
)
def test_validate_rows_rejects_bad_boards(rows, message):
    with pytest.raises(BoardError, match=message):
        board.validate_rows(rows)


def test_validate_rows_accepts_a_good_board():
    board.validate_rows(rows_with("ABCDEF"))


@pytest.mark.parametrize(
    "cells, problem",
    [
        ([], "at least one"),
        ([(0, 0), (8, 0)], "off the board"),
        ([(0, 0), (0, 1), (0, 0)], "used twice"),
        ([(0, 0), (0, 2)], "do not touch"),
    ],
)
def test_path_problem(cells, problem):
    assert problem in board.path_problem(cells)
    assert not board.is_path(cells)


def test_diagonal_zigzag_is_a_path():
    assert board.is_path([(0, 0), (1, 1), (0, 2), (1, 3), (2, 2)])


def test_spell_reads_letters_in_path_order():
    rows = rows_with("CATSQQ", "QOQQQQ")
    assert board.spell(rows, [(0, 2), (0, 1), (0, 0), (1, 1)]) == "TACO"


def test_spanned_axes():
    left_right = [(3, c) for c in range(6)]
    top_bottom = [(r, 2) for r in range(8)]
    assert board.spanned_axes(left_right) == {"columns"}
    assert board.spanned_axes(top_bottom) == {"rows"}
    assert board.spanned_axes([(0, 0), (7, 5)]) == {"columns", "rows"}
    assert board.spanned_axes([(0, 0), (0, 4)]) == set()
    # The ends need not be on the sides: only some cell must touch each side.
    middle_start = [(2, 2), (2, 1), (3, 0), (4, 1), (4, 2), (4, 3), (4, 4), (3, 5)]
    assert board.is_path(middle_start)
    assert board.crosses_board(middle_start)
    assert not board.crosses_board([(1, 1), (1, 2), (1, 3), (1, 4)])


def test_partition_accepts_a_full_tiling():
    paths = [[(r, c) for c in range(6)] for r in range(8)]
    assert board.partition_problem(paths) is None


def test_partition_rejects_overlap_gap_and_bad_paths():
    rows = [[(r, c) for c in range(6)] for r in range(8)]
    assert "not covered" in board.partition_problem(rows[:-1])
    assert "in paths 0 and 8" in board.partition_problem(rows + [[(0, 0)]])
    broken = [list(p) for p in rows]
    broken[2] = [(2, 0), (2, 2)]
    assert "path 2" in board.partition_problem(broken)
