"""Strands dictionary, blocklist and on-board word search (card T1a; plan §5.4–5.5).

The dictionary is dwyl ``words_alpha`` (The Unlicense, public domain), the
same source as the Wordle guess list, filtered to 4–15 letters and shipped as
``data/words.txt.gz`` (see ``data/README.md``). Words are stored lower-case
and handled upper-case everywhere else, like the puzzle JSON.

The word list is a sorted Python list searched with :mod:`bisect`. That keeps
memory near the size of the words themselves (a dict-of-dicts trie over
350k words would need several hundred MB inside the container) while prefix
and exact lookups stay O(log n).
"""

from __future__ import annotations

import gzip
from bisect import bisect_left
from collections.abc import Iterable, Sequence
from functools import lru_cache
from pathlib import Path

from app.strands.board import (
    CELL_COUNT,
    MAX_WORD,
    MIN_WORD,
    Cell,
    all_cells,
    neighbours,
    validate_rows,
)

DATA_DIR = Path(__file__).parent / "data"
DICTIONARY_FILE = DATA_DIR / "words.txt.gz"
BLOCKLIST_FILE = DATA_DIR / "blocklist.txt"


class WordList:
    """A fixed set of upper-case words with fast exact and prefix lookups."""

    def __init__(self, words: Iterable[str]):
        self._words = sorted({w.strip().upper() for w in words if w.strip()})
        self.max_length = max((len(w) for w in self._words), default=0)

    def __len__(self) -> int:
        return len(self._words)

    def __contains__(self, word: object) -> bool:
        if not isinstance(word, str):
            return False
        i = bisect_left(self._words, word)
        return i < len(self._words) and self._words[i] == word

    def has_prefix(self, prefix: str) -> bool:
        """True when at least one word starts with *prefix*."""
        i = bisect_left(self._words, prefix)
        return i < len(self._words) and self._words[i].startswith(prefix)

    def words(self) -> list[str]:
        return list(self._words)


def _read_lines(text: str) -> list[str]:
    return [
        line.strip()
        for line in text.splitlines()
        if line.strip() and not line.lstrip().startswith("#")
    ]


@lru_cache(maxsize=1)
def blocklist() -> frozenset[str]:
    """The family-safe blocklist, upper-case."""
    return frozenset(w.upper() for w in _read_lines(BLOCKLIST_FILE.read_text("utf-8")))


@lru_cache(maxsize=1)
def dictionary() -> WordList:
    """The shipped dictionary minus the blocklist. Loaded once per process."""
    with gzip.open(DICTIONARY_FILE, "rt", encoding="utf-8") as fh:
        raw = _read_lines(fh.read())
    blocked = blocklist()
    return WordList(w for w in raw if w.upper() not in blocked)


def find_words(
    rows: Sequence[str],
    word_list: WordList,
    min_length: int = MIN_WORD,
    max_length: int = MAX_WORD,
) -> set[str]:
    """Every word in *word_list* that can be traced on the board.

    Depth-first search from every cell along touching cells, never reusing a
    cell, pruned as soon as the letters so far start no word.
    """
    validate_rows(rows)
    limit = min(max_length, word_list.max_length, CELL_COUNT)
    found: set[str] = set()
    used: set[Cell] = set()

    def walk(cell: Cell, prefix: str) -> None:
        letters = prefix + rows[cell[0]][cell[1]]
        if not word_list.has_prefix(letters):
            return
        if len(letters) >= min_length and letters in word_list:
            found.add(letters)
        if len(letters) == limit:
            return
        used.add(cell)
        for nxt in neighbours(cell):
            if nxt not in used:
                walk(nxt, letters)
        used.discard(cell)

    for start in all_cells():
        walk(start, "")
    return found


def trace_paths(rows: Sequence[str], word: str, limit: int = 1000) -> list[list[Cell]]:
    """Every path on the board that spells *word* (at most *limit* of them)."""
    validate_rows(rows)
    word = word.upper()
    paths: list[list[Cell]] = []
    path: list[Cell] = []

    def walk(cell: Cell) -> None:
        if len(paths) >= limit or rows[cell[0]][cell[1]] != word[len(path)]:
            return
        path.append(cell)
        if len(path) == len(word):
            paths.append(list(path))
        else:
            for nxt in neighbours(cell):
                if nxt not in path:
                    walk(nxt)
        path.pop()

    if word:
        for start in all_cells():
            walk(start)
    return paths


def only_on_own_cells(rows: Sequence[str], word: str, cells: Sequence[Cell]) -> bool:
    """True when *word* can be traced only over exactly *cells* (plan §5.4 check 3).

    A different order through the same cells is fine (two identical letters
    can swap); any path that uses another cell makes the answer ambiguous.
    """
    own = frozenset(cells)
    paths = trace_paths(rows, word)
    return bool(paths) and all(frozenset(p) == own for p in paths)


def blocked_words_on_board(rows: Sequence[str]) -> set[str]:
    """Blocklisted words that can be traced on the board.

    A DIAGNOSTIC, not a gate: plan §5.4 check 5 was dropped in T1b — a board
    that lets a blocklisted word be traced is never rejected (with 8-way
    adjacency some short word is traceable on almost every board). Blocklisted
    words are only excluded from ``valid_words``. Only the test-suite calls
    this; production generation does not.
    """
    return find_words(rows, WordList(blocklist()), min_length=MIN_WORD)


def valid_words(rows: Sequence[str], answers: Iterable[str], word_list: WordList | None = None) -> list[str]:
    """The puzzle's ``valid_words`` list (plan §4): every dictionary word on the
    board plus the answers, sorted. Blocklisted words never appear."""
    found = find_words(rows, word_list if word_list is not None else dictionary())
    found.update(a.upper() for a in answers)
    found -= blocklist()
    return sorted(found)
