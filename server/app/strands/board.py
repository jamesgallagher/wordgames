"""Strands board geometry (card T1a; plan §1.1–1.2, §5.4).

A board is 8 rows of 6 upper-case letters. Cells are ``(row, col)`` with row 0
at the top, matching the ``[row, col]`` pairs in the puzzle JSON (plan §4).
Letters connect in all 8 directions and a word never uses a cell twice.
"""

from __future__ import annotations

from collections.abc import Iterable, Sequence

ROWS = 8
COLS = 6
CELL_COUNT = ROWS * COLS

#: Shortest word the game accepts ("Too short" below this).
MIN_WORD = 4
#: Longest path the game accepts ("Too long" above this).
MAX_WORD = 24

Cell = tuple[int, int]

_STEPS = tuple((dr, dc) for dr in (-1, 0, 1) for dc in (-1, 0, 1) if dr or dc)


class BoardError(ValueError):
    """A board or path that breaks the shape rules."""


def in_bounds(cell: Cell) -> bool:
    row, col = cell
    return 0 <= row < ROWS and 0 <= col < COLS


def all_cells() -> list[Cell]:
    """Every cell, row by row."""
    return [(r, c) for r in range(ROWS) for c in range(COLS)]


def neighbours(cell: Cell) -> list[Cell]:
    """The up-to-8 cells touching *cell*, diagonals included."""
    row, col = cell
    out = []
    for dr, dc in _STEPS:
        nxt = (row + dr, col + dc)
        if in_bounds(nxt):
            out.append(nxt)
    return out


def adjacent(a: Cell, b: Cell) -> bool:
    """True when *a* and *b* are different cells that touch (8 directions)."""
    return a != b and abs(a[0] - b[0]) <= 1 and abs(a[1] - b[1]) <= 1


def validate_rows(rows: Sequence[str]) -> None:
    """Raise :class:`BoardError` unless *rows* is 8 strings of 6 letters A–Z."""
    if len(rows) != ROWS:
        raise BoardError(f"a board has {ROWS} rows, got {len(rows)}")
    for index, row in enumerate(rows):
        if len(row) != COLS:
            raise BoardError(f"row {index} has {len(row)} letters, expected {COLS}")
        if not row.isascii() or not row.isalpha() or not row.isupper():
            raise BoardError(f"row {index} must be upper-case letters A-Z")


def path_problem(cells: Sequence[Cell]) -> str | None:
    """Why *cells* is not a traceable path, or ``None`` when it is.

    A path is non-empty, stays on the board, never repeats a cell and every
    step moves to a touching cell.
    """
    if not cells:
        return "a path needs at least one cell"
    seen: set[Cell] = set()
    previous: Cell | None = None
    for cell in cells:
        if not in_bounds(cell):
            return f"cell {cell} is off the board"
        if cell in seen:
            return f"cell {cell} is used twice"
        if previous is not None and not adjacent(previous, cell):
            return f"cells {previous} and {cell} do not touch"
        seen.add(cell)
        previous = cell
    return None


def is_path(cells: Sequence[Cell]) -> bool:
    return path_problem(cells) is None


def spell(rows: Sequence[str], cells: Iterable[Cell]) -> str:
    """The letters under *cells*, in order."""
    return "".join(rows[r][c] for r, c in cells)


def spanned_axes(cells: Iterable[Cell]) -> set[str]:
    """Which opposite-side pairs the cells touch.

    ``"columns"`` when the cells touch both the left (col 0) and right
    (col 5) sides, ``"rows"`` when they touch both the top (row 0) and bottom
    (row 7). The crossing word must span at least one (plan §1.1).
    """
    cell_list = list(cells)
    rows_hit = {r for r, _ in cell_list}
    cols_hit = {c for _, c in cell_list}
    axes = set()
    if 0 in cols_hit and COLS - 1 in cols_hit:
        axes.add("columns")
    if 0 in rows_hit and ROWS - 1 in rows_hit:
        axes.add("rows")
    return axes


def crosses_board(cells: Iterable[Cell]) -> bool:
    """True when the cells touch two opposite sides of the board."""
    return bool(spanned_axes(cells))


def partition_problem(paths: Sequence[Sequence[Cell]]) -> str | None:
    """Why *paths* do not tile the board, or ``None`` when they do.

    Every path must be valid, no cell may belong to two paths, and together
    they must cover all 48 cells (plan §5.4 check 1).
    """
    owner: dict[Cell, int] = {}
    for index, cells in enumerate(paths):
        problem = path_problem(cells)
        if problem:
            return f"path {index}: {problem}"
        for cell in cells:
            if cell in owner:
                return f"cell {cell} is in paths {owner[cell]} and {index}"
            owner[cell] = index
    if len(owner) != CELL_COUNT:
        missing = [cell for cell in all_cells() if cell not in owner]
        return f"{len(missing)} cells are not covered, first {missing[0]}"
    return None
