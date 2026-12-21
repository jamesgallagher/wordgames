"""Strands puzzle generator (card T1b; plan §5.1–5.4).

Turns one theme (clue, plain explanation, crossing-word candidates, 10–14
candidate theme words) into a full board:

1. **Pick the words**: one crossing word plus 5–8 theme words whose letters
   add up to exactly 48. No answer may contain another (that would make the
   shorter one traceable inside the longer one).
2. **Lay out the board**: the crossing word first, as a self-avoiding walk
   from one side to the opposite side; then each theme word grows from the
   emptiest-neighbourhood cell (corners and pockets first), preferring
   low-degree cells (Warnsdorff). After every placement the empty regions
   must still be splittable among the remaining word lengths, otherwise the
   search backtracks.
3. **Validate** (plan §5.4): the paths tile the board, the crossing word
   touches opposite sides, every answer can be traced only on its own cells,
   and there are enough non-theme words to earn hints. Blocklisted words
   are never accepted or counted, but are not a reason to reject a board:
   with 8-way adjacency some short rude word is traceable on almost every
   48-letter board (measured during T1b), as in the original game.

Everything is driven by one :class:`random.Random` seeded from the caller's
seed, and the search is bounded by attempt counts (not wall-clock time), so
the same theme + seed always gives the same board.
"""

from __future__ import annotations

import random
import re
from collections.abc import Iterator, Sequence
from dataclasses import dataclass, field
from functools import lru_cache

from app.strands import board, words
from app.strands.board import CELL_COUNT, COLS, MIN_WORD, ROWS, Cell

GENERATOR_VERSION = 1

#: Theme words per board (the crossing word is extra).
MIN_THEME_WORDS = 5
MAX_THEME_WORDS = 8
#: Candidate theme word lengths the bank accepts.
MAX_THEME_WORD = 12
#: A crossing word must reach across the board.
MIN_CROSSING = COLS
MAX_CROSSING = 24
#: Minimum non-theme valid words, so hints can be earned (plan §5.4 check 4).
MIN_BONUS_WORDS = 30

#: Search bounds (attempts, not seconds, so results are reproducible).
WORD_SETS_TO_TRY = 12
LAYOUTS_PER_WORD_SET = 6
NODE_BUDGET = 4000
WALKS_PER_STEP = 6

_LETTERS = re.compile(r"[A-Z]+")


class GenerationError(RuntimeError):
    """No valid board could be made for the theme within the search bounds."""


@dataclass(frozen=True)
class Theme:
    """One theme bank entry (plan §5.1)."""

    id: str
    clue: str
    explain: str
    crossing: tuple[str, ...]
    words: tuple[str, ...]
    author: str | None = None

    @classmethod
    def from_dict(cls, data: dict) -> "Theme":
        return cls(
            id=str(data["id"]),
            clue=str(data["clue"]),
            explain=str(data.get("explain", "")),
            crossing=tuple(str(c) for c in data["crossing"]),
            words=tuple(str(w) for w in data["words"]),
            author=data.get("author"),
        )


def letters_only(text: str) -> str:
    """Upper-case letters of *text* ("Rainy day" -> "RAINYDAY")."""
    return "".join(_LETTERS.findall(text.upper()))


def theme_problems(theme: Theme) -> list[str]:
    """Everything wrong with a theme entry; empty when it is usable."""
    problems: list[str] = []
    if not theme.clue.strip():
        problems.append("the clue is empty")
    if not theme.explain.strip():
        problems.append("the plain explanation is empty")
    if not theme.crossing:
        problems.append("there is no crossing word")
    for raw in theme.crossing:
        if not re.fullmatch(r"[A-Za-z]+( [A-Za-z]+)*", raw.strip()):
            problems.append(f"crossing word {raw!r} must be letters and single spaces")
            continue
        length = len(letters_only(raw))
        if not MIN_CROSSING <= length <= MAX_CROSSING:
            problems.append(
                f"crossing word {raw!r} has {length} letters; it needs "
                f"{MIN_CROSSING}-{MAX_CROSSING}"
            )
    seen: set[str] = set()
    for raw in theme.words:
        word = raw.strip().upper()
        if not word.isascii() or not word.isalpha():
            problems.append(f"theme word {raw!r} must be letters only")
        elif not MIN_WORD <= len(word) <= MAX_THEME_WORD:
            problems.append(f"theme word {raw!r} needs {MIN_WORD}-{MAX_THEME_WORD} letters")
        elif word in seen:
            problems.append(f"theme word {raw!r} is listed twice")
        seen.add(word)
    if len(seen) < MIN_THEME_WORDS:
        problems.append(f"a theme needs at least {MIN_THEME_WORDS} theme words")
    blocked = words.blocklist()
    for answer in list(seen) + [letters_only(c) for c in theme.crossing]:
        if answer in blocked:
            problems.append(f"{answer!r} is on the blocklist")
    if not problems and not list(_word_sets(theme, random.Random(0), limit=1)):
        problems.append(
            "no crossing word plus "
            f"{MIN_THEME_WORDS}-{MAX_THEME_WORDS} theme words add up to {CELL_COUNT} letters"
        )
    return problems


# ---------------------------------------------------------------------------
# Results
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class PlacedWord:
    word: str
    cells: tuple[Cell, ...]


@dataclass(frozen=True)
class GeneratedPuzzle:
    theme_id: str
    clue: str
    explain: str
    rows: tuple[str, ...]
    crossing: PlacedWord
    crossing_display: str
    themes: tuple[PlacedWord, ...]  # shortest first (the hint order, plan §2.3)
    valid_words: tuple[str, ...]
    seed: str
    generator_version: int = GENERATOR_VERSION
    author: str | None = None

    @property
    def answers(self) -> list[PlacedWord]:
        return [*self.themes, self.crossing]

    def lightbulb_hints(self) -> list[dict[str, str]]:
        """The four lightbulb rows (plan §8.3), gentle to strong."""
        return [
            {"label": "The theme", "answer": self.explain},
            {"label": "Crossing word", "answer": self.crossing_display},
            {"label": "Word lengths", "answer": ", ".join(str(len(t.word)) for t in self.themes)},
            {
                "label": "First letters",
                "answer": ", ".join(sorted(t.word[0] for t in self.themes)),
            },
        ]

    def board_payload(self) -> dict[str, object]:
        """The board part of the puzzle JSON (plan §4)."""
        return {
            "clue": self.clue,
            "rows": list(self.rows),
            "crossing": {
                "word": self.crossing.word,
                "display": self.crossing_display,
                "cells": [list(c) for c in self.crossing.cells],
            },
            "themes": [
                {"word": t.word, "cells": [list(c) for c in t.cells]} for t in self.themes
            ],
            "valid_words": list(self.valid_words),
            "author": self.author,
        }


# ---------------------------------------------------------------------------
# Step 1: pick the words
# ---------------------------------------------------------------------------


def _contains_another(answers: Sequence[str]) -> bool:
    for a in answers:
        for b in answers:
            if a is not b and a != b and (a in b or a[::-1] in b):
                return True
    return len(set(answers)) != len(answers)


def _word_sets(theme: Theme, rng: random.Random, limit: int) -> Iterator[tuple[str, str, list[str]]]:
    """Yield up to *limit* (crossing word, crossing display, theme words) sets
    whose letters add up to 48, in a seeded random order."""
    crossings = [(letters_only(c), " ".join(c.upper().split())) for c in theme.crossing]
    crossings = [c for c in crossings if MIN_CROSSING <= len(c[0]) <= MAX_CROSSING]
    candidates = sorted({w.strip().upper() for w in theme.words})
    candidates = [w for w in candidates if MIN_WORD <= len(w) <= MAX_THEME_WORD]
    produced = 0
    rng.shuffle(crossings)
    for crossing, display in crossings:
        pool = [w for w in candidates if w != crossing]
        rng.shuffle(pool)
        target = CELL_COUNT - len(crossing)
        chosen: list[str] = []
        found: list[list[str]] = []

        def search(start: int, remaining: int) -> None:
            if len(found) >= 50:
                return
            if remaining == 0:
                if MIN_THEME_WORDS <= len(chosen) <= MAX_THEME_WORDS:
                    found.append(list(chosen))
                return
            if remaining < MIN_WORD or len(chosen) >= MAX_THEME_WORDS:
                return
            for i in range(start, len(pool)):
                if len(pool[i]) <= remaining:
                    chosen.append(pool[i])
                    search(i + 1, remaining - len(pool[i]))
                    chosen.pop()

        search(0, target)
        rng.shuffle(found)
        for theme_words in found:
            if _contains_another([crossing, *theme_words]):
                continue
            yield crossing, display, theme_words
            produced += 1
            if produced >= limit:
                return


# ---------------------------------------------------------------------------
# Step 2: lay out the board
# ---------------------------------------------------------------------------


def _components(empty: set[Cell]) -> list[set[Cell]]:
    seen: set[Cell] = set()
    out: list[set[Cell]] = []
    for start in empty:
        if start in seen:
            continue
        comp = {start}
        stack = [start]
        seen.add(start)
        while stack:
            cell = stack.pop()
            for n in board.neighbours(cell):
                if n in empty and n not in seen:
                    seen.add(n)
                    comp.add(n)
                    stack.append(n)
        out.append(comp)
    return out


@lru_cache(maxsize=65536)
def _can_split(sizes: tuple[int, ...], lengths: tuple[int, ...]) -> bool:
    """Can *lengths* be shared out so each region gets exactly its size?"""
    if not lengths:
        return all(s == 0 for s in sizes)
    first, rest = lengths[0], lengths[1:]
    tried: set[int] = set()
    for i, size in enumerate(sizes):
        if size >= first and size not in tried:
            tried.add(size)
            new = tuple(sorted(sizes[:i] + (size - first,) + sizes[i + 1:]))
            if _can_split(new, rest):
                return True
    return False


def _feasible(empty: set[Cell], lengths: Sequence[int]) -> bool:
    sizes = [len(c) for c in _components(empty)]
    if any(s < MIN_WORD for s in sizes):
        return False
    return _can_split(tuple(sorted(sizes)), tuple(sorted(lengths, reverse=True)))


def _empty_degree(cell: Cell, empty: set[Cell]) -> int:
    return sum(1 for n in board.neighbours(cell) if n in empty)


def _walks(start: Cell, length: int, empty: set[Cell], rng: random.Random,
           budget: list[int], limit: int, goal=None) -> Iterator[list[Cell]]:
    """Self-avoiding walks of *length* over *empty* cells from *start*,
    low-degree cells first (Warnsdorff), random tie-break."""
    path = [start]
    on_path = {start}
    produced = 0

    def extend() -> Iterator[list[Cell]]:
        nonlocal produced
        if budget[0] <= 0 or produced >= limit:
            return
        budget[0] -= 1
        if len(path) == length:
            if goal is None or goal(path):
                produced += 1
                yield list(path)
            return
        if goal is not None and not goal(path, partial=True, remaining=length - len(path)):
            return
        options = [n for n in board.neighbours(path[-1]) if n in empty and n not in on_path]
        rng.shuffle(options)
        options.sort(key=lambda n: _empty_degree(n, empty - on_path))
        for nxt in options:
            path.append(nxt)
            on_path.add(nxt)
            yield from extend()
            path.pop()
            on_path.discard(nxt)
            if produced >= limit or budget[0] <= 0:
                return

    yield from extend()


def _crossing_goal(axis: str):
    """Goal test for the crossing walk: it must touch both opposite sides."""
    far = COLS - 1 if axis == "columns" else ROWS - 1

    def goal(path, partial=False, remaining=0):
        if not partial:
            return axis in board.spanned_axes(path)
        # Still able to reach the far side in the steps that are left?
        reach = max(c if axis == "columns" else r for r, c in path)
        return any(
            (c if axis == "columns" else r) == far for r, c in path
        ) or far - reach <= remaining

    return goal


def _layout(crossing: str, theme_words: Sequence[str], rng: random.Random) -> list[tuple[str, list[Cell]]] | None:
    """Place every answer; returns (word, cells) pairs or None."""
    budget = [NODE_BUDGET]
    empty = set(board.all_cells())
    lengths = [len(w) for w in theme_words]

    axes = ["columns"] + (["rows"] if len(crossing) >= ROWS else [])
    axis = rng.choice(axes)
    if axis == "columns":
        starts = [(r, 0) for r in range(ROWS)]
    else:
        starts = [(0, c) for c in range(COLS)]
    rng.shuffle(starts)

    for start in starts[:4]:
        for cross_path in _walks(start, len(crossing), empty, rng, budget,
                                 WALKS_PER_STEP, goal=_crossing_goal(axis)):
            rest = empty - set(cross_path)
            if not _feasible(rest, lengths):
                continue
            placed = _place_themes(list(theme_words), rest, rng, budget)
            if placed is not None:
                if rng.random() < 0.5:
                    cross_path = cross_path[::-1]
                return [(crossing, cross_path), *placed]
        if budget[0] <= 0:
            return None
    return None


def _place_themes(remaining: list[str], empty: set[Cell], rng: random.Random,
                  budget: list[int]) -> list[tuple[str, list[Cell]]] | None:
    if not remaining:
        return [] if not empty else None
    if budget[0] <= 0:
        return None
    # The most constrained empty cell must start (or end) some word.
    low = min(_empty_degree(c, empty) for c in empty)
    tight = sorted(c for c in empty if _empty_degree(c, empty) == low)
    start = rng.choice(tight)
    order = list(remaining)
    rng.shuffle(order)
    tried_lengths: set[int] = set()
    for word in order:
        if len(word) in tried_lengths:
            continue
        tried_lengths.add(len(word))
        others = list(remaining)
        others.remove(word)
        for path in _walks(start, len(word), empty, rng, budget, WALKS_PER_STEP):
            rest = empty - set(path)
            if not _feasible(rest, [len(w) for w in others]):
                continue
            tail = _place_themes(others, rest, rng, budget)
            if tail is not None:
                if rng.random() < 0.5:
                    path = path[::-1]
                return [(word, path), *tail]
            if budget[0] <= 0:
                return None
    return None


# ---------------------------------------------------------------------------
# Step 3: validate and assemble
# ---------------------------------------------------------------------------


def _rows_for(placed: Sequence[tuple[str, Sequence[Cell]]]) -> tuple[str, ...]:
    grid = [[""] * COLS for _ in range(ROWS)]
    for word, cells in placed:
        for letter, (r, c) in zip(word, cells):
            grid[r][c] = letter
    return tuple("".join(row) for row in grid)


def board_problems(rows: Sequence[str], crossing: PlacedWord, themes: Sequence[PlacedWord],
                   word_list: words.WordList | None = None) -> tuple[list[str], list[str]]:
    """Run the plan §5.4 checks; returns (problems, valid_words)."""
    problems: list[str] = []
    answers = [*themes, crossing]
    tiling = board.partition_problem([a.cells for a in answers])
    if tiling:
        return [tiling], []
    for answer in answers:
        if board.spell(rows, answer.cells) != answer.word:
            problems.append(f"{answer.word} is not spelled by its cells")
    if not board.crosses_board(crossing.cells):
        problems.append("the crossing word does not touch two opposite sides")
    for answer in answers:
        if not words.only_on_own_cells(rows, answer.word, answer.cells):
            problems.append(f"{answer.word} can also be traced on other letters")
    if problems:
        return problems, []
    valid = words.valid_words(rows, [a.word for a in answers], word_list)
    answer_words = {a.word for a in answers}
    bonus = [w for w in valid if w not in answer_words]
    if len(bonus) < MIN_BONUS_WORDS:
        problems.append(f"only {len(bonus)} non-theme words (needs {MIN_BONUS_WORDS})")
    return problems, valid


#: Letter arrangements tried per layout before a new layout is drawn: the
#: same cells, with words reversed and same-length words swapped. Measured in
#: T1b: most rejections are an answer that is also traceable through a
#: neighbouring identical letter, which a rearrangement usually fixes.
VARIANTS_PER_LAYOUT = 40


def _variant(placed: Sequence[tuple[str, Sequence[Cell]]], rng: random.Random,
             index: int) -> list[tuple[str, list[Cell]]]:
    """Variant *index* of a layout (0 = as placed). The crossing word keeps
    its cells (only its direction may flip); theme words of equal length may
    trade paths."""
    out = [(w, list(c)) for w, c in placed]
    if index == 0:
        return out
    themes = out[1:]
    by_length: dict[int, list[int]] = {}
    for i, (w, _) in enumerate(themes):
        by_length.setdefault(len(w), []).append(i)
    paths = [c for _, c in themes]
    for group in by_length.values():
        shuffled = list(group)
        rng.shuffle(shuffled)
        moved = [paths[j] for j in shuffled]
        for slot, path in zip(group, moved):
            paths[slot] = path
    themes = [(w, paths[i]) for i, (w, _) in enumerate(themes)]
    result = [out[0], *themes]
    return [(w, c[::-1] if rng.random() < 0.5 else c) for w, c in result]


def _unique_answers(rows: Sequence[str], placed: Sequence[tuple[str, Sequence[Cell]]]) -> str | None:
    for word, cells in placed:
        if not words.only_on_own_cells(rows, word, cells):
            return f"{word} can also be traced on other letters"
    return None


@dataclass
class GenerationReport:
    """What the search tried; shown on the admin preview."""

    word_sets: int = 0
    layouts: int = 0
    variants: int = 0
    rejections: list[str] = field(default_factory=list)


def generate(theme: Theme, seed: str | int, word_list: words.WordList | None = None,
             report: GenerationReport | None = None) -> GeneratedPuzzle:
    """Build a board for *theme*. Same theme + seed -> same board.

    Raises :class:`GenerationError` when the theme is invalid or no board
    passes validation within the search bounds.
    """
    problems = theme_problems(theme)
    if problems:
        raise GenerationError("; ".join(problems))
    report = report if report is not None else GenerationReport()
    rng = random.Random(f"strands:{GENERATOR_VERSION}:{theme.id}:{seed}")
    for crossing, display, theme_words in _word_sets(theme, rng, WORD_SETS_TO_TRY):
        report.word_sets += 1
        for _ in range(LAYOUTS_PER_WORD_SET):
            report.layouts += 1
            placed = _layout(crossing, theme_words, rng)
            if placed is None:
                report.rejections.append("layout search ran out of attempts")
                continue
            for index in range(VARIANTS_PER_LAYOUT):
                report.variants += 1
                arranged = _variant(placed, rng, index)
                rows = _rows_for(arranged)
                clash = _unique_answers(rows, arranged)
                if clash:
                    report.rejections.append(clash)
                    continue
                cross = PlacedWord(crossing, tuple(arranged[0][1]))
                themes = sorted(
                    (PlacedWord(w, tuple(cells)) for w, cells in arranged[1:]),
                    key=lambda p: (len(p.word), p.word),
                )
                found, valid = board_problems(rows, cross, themes, word_list)
                if found:
                    report.rejections.extend(found)
                    break  # word-count problems don't improve by rearranging
                return GeneratedPuzzle(
                    theme_id=theme.id,
                    clue=theme.clue,
                    explain=theme.explain,
                    rows=rows,
                    crossing=cross,
                    crossing_display=display,
                    themes=tuple(themes),
                    valid_words=tuple(valid),
                    seed=str(seed),
                    author=theme.author,
                )
    raise GenerationError(
        f"no valid board for theme {theme.id!r} after {report.layouts} layouts"
        + (f"; last problem: {report.rejections[-1]}" if report.rejections else "")
    )


def generate_any(theme: Theme, base_seed: str, attempts: int = 8,
                 word_list: words.WordList | None = None) -> GeneratedPuzzle:
    """Try seeds ``base_seed``, ``base_seed-1``, ... until one gives a board.

    The daily job uses the puzzle date as *base_seed*, so a day's board is
    reproducible. Raises :class:`GenerationError` when every seed fails.
    """
    last: GenerationError | None = None
    for attempt in range(attempts):
        seed = base_seed if attempt == 0 else f"{base_seed}-{attempt}"
        try:
            return generate(theme, seed, word_list)
        except GenerationError as exc:
            if theme_problems(theme):
                raise
            last = exc
    raise GenerationError(f"{attempts} seeds failed for theme {theme.id!r}: {last}")
