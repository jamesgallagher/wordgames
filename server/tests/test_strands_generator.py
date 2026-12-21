"""Strands puzzle generator (card T1b). Real dictionary, real search; no mocks (D26)."""

import pytest

from app.strands import board, generator, words
from app.strands.generator import GenerationError, Theme

RAINY = Theme(
    id="rainy-day",
    clue="Bring a brolly",
    explain="Things for wet weather",
    crossing=("Rainy day", "WET WEATHER"),
    words=("PUDDLE", "BOOTS", "DRIZZLE", "UMBRELLA", "THUNDER", "STORM",
           "RAINCOAT", "SPLASH", "GUTTER", "DROPLET", "CLOUDS"),
)
BREAKFAST = Theme(
    id="breakfast",
    clue="Rise and dine",
    explain="Breakfast foods",
    crossing=("BREAKFAST", "MORNING MEAL"),
    words=("TOAST", "BACON", "EGGS", "CEREAL", "PANCAKE", "WAFFLE", "MUESLI",
           "PORRIDGE", "CROISSANT", "YOGHURT", "JUICE", "HONEY"),
)


def with_(theme: Theme, **changes) -> Theme:
    data = {**theme.__dict__, **changes}
    return Theme(**data)


def test_good_themes_have_no_problems():
    assert generator.theme_problems(RAINY) == []
    assert generator.theme_problems(BREAKFAST) == []


@pytest.mark.parametrize(
    "changes, problem",
    [
        ({"clue": " "}, "clue is empty"),
        ({"explain": ""}, "plain explanation"),
        ({"crossing": ()}, "no crossing word"),
        ({"crossing": ("WET",)}, "needs 6-24"),
        ({"crossing": ("RAINY-DAY",)}, "letters and single spaces"),
        ({"words": RAINY.words + ("TWO WORDS",)}, "letters only"),
        ({"words": RAINY.words + ("CAT",)}, "needs 4-12"),
        ({"words": RAINY.words + ("PUDDLE",)}, "listed twice"),
        ({"words": ("BOOTS", "STORM", "SPLASH", "GUTTER")}, "at least 5"),
        ({"words": RAINY.words + ("CRAP",)}, "blocklist"),
        ({"words": ("AAAAAAAAAAAA",) * 1 + ("BBBBBBBBBBBB", "CCCCCCCCCCCC",
                    "DDDDDDDDDDDD", "EEEEEEEEEEEE")}, "add up to 48"),
    ],
)
def test_theme_problems(changes, problem):
    problems = generator.theme_problems(with_(RAINY, **changes))
    assert any(problem in p for p in problems), problems


def test_word_sets_fill_exactly_48_letters_without_nested_answers():
    import random
    sets = list(generator._word_sets(BREAKFAST, random.Random(1), limit=20))
    assert sets
    for crossing, display, theme_words in sets:
        assert len(crossing) + sum(map(len, theme_words)) == 48
        assert 5 <= len(theme_words) <= 8
        assert display.replace(" ", "") == crossing
        assert not generator._contains_another([crossing, *theme_words])


def test_can_split_shares_lengths_between_regions():
    assert generator._can_split((4, 10), (6, 4, 4))
    assert not generator._can_split((5, 9), (6, 4, 4))
    assert generator._can_split((14,), (6, 4, 4))


def assert_valid_puzzle(p):
    answers = p.answers
    assert board.partition_problem([a.cells for a in answers]) is None
    for a in answers:
        assert board.spell(p.rows, a.cells) == a.word
        assert words.only_on_own_cells(p.rows, a.word, a.cells)
    assert board.crosses_board(p.crossing.cells)
    lengths = [len(t.word) for t in p.themes]
    assert lengths == sorted(lengths)  # hint order: shortest first
    valid = set(p.valid_words)
    assert {a.word for a in answers} <= valid
    assert not valid & words.blocklist()
    assert len(valid) - len(answers) >= generator.MIN_BONUS_WORDS
    assert list(p.valid_words) == sorted(p.valid_words)
    # Independent re-check through the public validator.
    problems, _ = generator.board_problems(p.rows, p.crossing, p.themes)
    assert problems == []


@pytest.mark.parametrize("theme", [RAINY, BREAKFAST])
@pytest.mark.parametrize("day", ["2026-12-20", "2026-12-21", "2026-12-22"])
def test_generated_boards_pass_every_check(theme, day):
    assert_valid_puzzle(generator.generate_any(theme, day))


def test_same_seed_same_board_and_different_seed_different_board():
    a = generator.generate_any(RAINY, "2026-12-20")
    b = generator.generate_any(RAINY, "2026-12-20")
    c = generator.generate_any(RAINY, "2026-12-23")
    assert a == b
    assert a.rows != c.rows


def test_lightbulb_hints_and_payload():
    p = generator.generate_any(RAINY, "2026-12-20")
    hints = p.lightbulb_hints()
    assert [h["label"] for h in hints] == [
        "The theme", "Crossing word", "Word lengths", "First letters",
    ]
    assert hints[0]["answer"] == "Things for wet weather"
    assert hints[1]["answer"] in ("RAINY DAY", "WET WEATHER")
    assert hints[2]["answer"] == ", ".join(str(len(t.word)) for t in p.themes)
    assert hints[3]["answer"] == ", ".join(sorted(t.word[0] for t in p.themes))
    payload = p.board_payload()
    assert payload["rows"] == list(p.rows)
    assert payload["crossing"]["word"] == p.crossing.word
    assert payload["crossing"]["cells"][0] == list(p.crossing.cells[0])
    assert [t["word"] for t in payload["themes"]] == [t.word for t in p.themes]


def test_an_impossible_theme_raises():
    bad = with_(RAINY, words=("PUDDLE",))
    with pytest.raises(GenerationError, match="at least 5"):
        generator.generate_any(bad, "2026-12-20")


#: Review test-gap (T1a–T1d): ``generate_any``'s SEED loop was never
#: exercised — the test above only reaches the invalid-theme re-raise. This
#: theme is valid for the bank table (letters, lengths, the 48-letter sum,
#: no nesting, nothing blocklisted) but no board it can lay out ever
#: validates: the A–X crossing leaves Y/Z regions where every answer is
#: traceable on other cells, so every word set × layout × variant is
#: rejected and all seeds fail. Deterministic (seeded search, no wall-clock;
#: verified on two different base seeds, ~1s each).
YZ_IMPOSSIBLE = Theme(
    id="yz-impossible",
    clue="Bank-valid stress theme",
    explain="Every board it lays out is ambiguous",
    crossing=("ABCDEFGHIJKLMNOPQRSTUVWX",),
    words=("YYYY", "YYYZ", "YYZY", "YYZZ", "YZYZ", "YZZY"),
)


def test_generate_any_exhausts_all_seeds_and_raises():
    assert generator.theme_problems(YZ_IMPOSSIBLE) == []
    with pytest.raises(GenerationError, match="8 seeds failed for theme 'yz-impossible'"):
        generator.generate_any(YZ_IMPOSSIBLE, "2026-12-20")
