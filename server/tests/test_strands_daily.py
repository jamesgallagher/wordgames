"""Strands theme bank + daily puzzle generation (card T1c; card S2).

Real temp-file SQLite, real generator, real seed file; only the mailer and
the clock are faked (D26). The 7-day top-up QUEUE is retired (S2, D43 §6):
``ensure_day`` is the on-demand path (API + the daily job's strands
fallback), and the low-bank signal is ``check_fallback_bank``.
"""

import asyncio
import json
from datetime import date

import pytest
from sqlalchemy import select

from app import jobs, models
from app.strands import daily, generator

DAY = date(2026, 12, 20)


async def themes(session_factory):
    async with session_factory() as s:
        return list((await s.execute(select(models.StrandsTheme))).scalars())


async def puzzles(session_factory):
    async with session_factory() as s:
        rows = (await s.execute(select(models.StrandsPuzzle).order_by(models.StrandsPuzzle.puzzle_date)))
        return list(rows.scalars())


async def add_theme(session_factory, slug, **fields):
    base = dict(
        slug=slug,
        clue="Clue",
        explain="Explained",
        crossing_json=json.dumps(["RAINY DAY"]),
        words_json=json.dumps(["PUDDLE", "BOOTS", "DRIZZLE", "UMBRELLA", "THUNDER", "STORM",
                               "RAINCOAT", "SPLASH", "GUTTER", "DROPLET", "CLOUDS"]),
        source="family",
        status="ready",
    )
    base.update(fields)
    async with session_factory() as s:
        s.add(models.StrandsTheme(**base))
        await s.commit()


# --- seed bank ---------------------------------------------------------------


def test_seed_bank_has_60_unique_valid_themes():
    bank = daily.load_seed_file()
    assert len(bank) == 60
    assert len({t.id for t in bank}) == 60
    for theme in bank:
        assert generator.theme_problems(theme) == [], theme.id
        assert theme.author is None  # seed themes carry no names (privacy rules)


def test_every_seed_theme_generates_a_board():
    for theme in daily.load_seed_file():
        puzzle = generator.generate_any(theme, "2026-12-20")
        assert puzzle.theme_id == theme.id


async def test_import_is_idempotent_and_keeps_admin_edits(session_factory):
    async with session_factory() as s:
        assert await daily.import_seed_themes(s) == 60
    async with session_factory() as s:
        row = (await s.execute(select(models.StrandsTheme).where(
            models.StrandsTheme.slug == "beach"))).scalar_one()
        row.clue = "Edited by the admin"
        await s.commit()
    async with session_factory() as s:
        assert await daily.import_seed_themes(s) == 0
    rows = {t.slug: t for t in await themes(session_factory)}
    assert rows["beach"].clue == "Edited by the admin"
    assert {t.source for t in rows.values()} == {"seed"}


# --- on-demand day generation (the fallback path; the queue is retired, S2) ------


async def test_ensure_day_creates_once_and_never_replaces_a_day(session_factory):
    async with session_factory() as s:
        await daily.import_seed_themes(s)
        first = await daily.ensure_day(s, DAY)
    assert first.created and not first.reused
    rows = await puzzles(session_factory)
    assert len(rows) == 1 and rows[0].number == 1
    assert rows[0].source == "generated"  # the default: fallback rows are generated
    board = json.loads(rows[0].board_json)
    assert len(board["rows"]) == 8 and board["valid_words"]
    assert [h["label"] for h in json.loads(rows[0].hints_json)][0] == "The theme"
    used = {t.slug: t.last_used for t in await themes(session_factory) if t.last_used}
    assert used[rows[0].theme_slug] == "2026-12-20"

    # Freeze: a second call never replaces the day, even if its row changed.
    async with session_factory() as s:
        row = (await s.execute(select(models.StrandsPuzzle).where(
            models.StrandsPuzzle.puzzle_date == "2026-12-20"))).scalar_one()
        row.board_json = '{"frozen": true}'
        await s.commit()
        again = await daily.ensure_day(s, DAY)
    assert not again.created
    assert (await puzzles(session_factory))[0].board_json == '{"frozen": true}'


async def test_ensure_day_keeps_a_given_number(session_factory):
    """The daily job's fallback passes the computed launch-based number; the
    generator's default (max+1) must NOT override it."""
    async with session_factory() as s:
        await daily.import_seed_themes(s)
        result = await daily.ensure_day(s, DAY, number=1011)
    assert result.created
    assert (await puzzles(session_factory))[0].number == 1011


async def test_concurrent_first_ever_ensure_day_is_idempotent(session_factory, caplog):
    """Review finding 5: two concurrent first-ever requests for the same
    fresh day can BOTH pass the exists check and race on the ``puzzle_date``
    unique constraint — previously a 500. Both calls must succeed: one
    inserts, the loser catches the IntegrityError, rolls back and reloads
    the winner's row.

    Real temp SQLite + real generator (D26 — no SQLite mocking); the race is
    driven with ``asyncio.gather`` over two independent sessions, with the
    slow board generation (``asyncio.to_thread``) between the two exists
    checks so they genuinely overlap. No sleeps, no timing (D41); the caplog
    assertion proves the IntegrityError reload branch really ran.
    """
    async with session_factory() as s:
        await daily.import_seed_themes(s)

    async def make_day():
        async with session_factory() as s:
            return await daily.ensure_day(s, DAY)

    results = await asyncio.gather(make_day(), make_day())
    rows = await puzzles(session_factory)
    assert len(rows) == 1  # exactly one board — never a double insert
    assert sum(1 for r in results if r.created) == 1  # one inserted, one reloaded
    winner = rows[0].theme_slug
    assert {r.theme for r in results} == {winner}  # the reload reports the real board
    # The loser's rolled-back theme change is gone: exactly one theme was
    # marked used for the day (the winner's).
    used = [t.slug for t in await themes(session_factory) if t.last_used == DAY.isoformat()]
    assert used == [winner]
    # The race really happened: the loser went through the IntegrityError
    # reload branch, not merely a serialised second exists check.
    races = [r for r in caplog.records if "raced on the unique constraint" in r.getMessage()]
    assert len(races) == 1
    assert "reloaded the existing row=True" in races[0].getMessage()


async def test_same_day_and_theme_give_the_same_board(session_factory):
    async with session_factory() as s:
        await daily.import_seed_themes(s)
        await daily.ensure_day(s, DAY)
    first = (await puzzles(session_factory))[0]
    theme = next(t for t in await themes(session_factory) if t.slug == first.theme_slug)
    again = generator.generate_any(daily.theme_from_row(theme), "2026-12-20")
    assert json.loads(first.board_json) == json.loads(json.dumps(again.board_payload()))


async def test_family_themes_go_first_and_inactive_themes_never(session_factory):
    async with session_factory() as s:
        await daily.import_seed_themes(s)
    await add_theme(session_factory, "family-retired", status="retired")
    await add_theme(session_factory, "family-draft", status="draft")
    await add_theme(session_factory, "family-ready", author="Sam")
    async with session_factory() as s:
        chosen, reused = await daily.choose_themes(s, DAY)
    assert not reused
    assert chosen[0].slug == "family-ready"
    assert {"family-retired", "family-draft"}.isdisjoint(c.slug for c in chosen)
    async with session_factory() as s:
        result = await daily.ensure_day(s, DAY)
    assert result.theme == "family-ready"
    board = json.loads((await puzzles(session_factory))[0].board_json)
    assert board["author"] == "Sam"


async def test_reuse_fallback_when_every_theme_was_used_recently(session_factory):
    await add_theme(session_factory, "only-one", last_used="2026-12-01")
    async with session_factory() as s:
        chosen, reused = await daily.choose_themes(s, DAY)
        assert reused and [c.slug for c in chosen] == ["only-one"]
        result = await daily.ensure_day(s, DAY)
    assert result.created and result.reused
    # Used 180+ days ago counts as fresh again.
    async with session_factory() as s:
        row = (await s.execute(select(models.StrandsTheme))).scalar_one()
        row.last_used = "2026-06-01"
        await s.commit()
        _, reused = await daily.choose_themes(s, date(2026, 12, 21))
    assert not reused


async def test_a_theme_that_cannot_lay_out_is_skipped(session_factory):
    # Valid on paper for the bank table, impossible for the generator.
    await add_theme(session_factory, "broken", words_json=json.dumps(["PUDDLE"]))
    await add_theme(session_factory, "good", source="seed")
    async with session_factory() as s:
        result = await daily.ensure_day(s, DAY)
    assert result.created and result.theme == "good"


async def test_no_ready_themes_is_an_error_not_a_crash(session_factory):
    await add_theme(session_factory, "broken", words_json=json.dumps(["PUDDLE"]))
    async with session_factory() as s:
        result = await daily.ensure_day(s, DAY)
    assert not result.created and "broken" in result.error


# --- low-bank health signal + scheduling (S2: the top-up job is retired) ---------


def test_bank_alert_text():
    # Healthy: at or above the threshold, no alert.
    assert daily.bank_alert_text(daily.LOW_BANK) is None
    assert daily.bank_alert_text(40) is None
    # Low: fallback-readiness wording (not queueing).
    text = daily.bank_alert_text(3)
    assert text is not None
    assert "only 3 fresh theme" in text
    assert "fallback" in text
    assert str(daily.LOW_BANK) in text


async def test_check_fallback_bank_imports_seeds_and_counts_fresh(session_factory):
    fresh, text = await daily.check_fallback_bank(session_factory, DAY)
    assert fresh == 60 and text is None
    # Idempotent: the seed bank is never imported twice, still healthy.
    fresh, text = await daily.check_fallback_bank(session_factory, DAY)
    assert fresh == 60 and text is None


async def test_check_fallback_bank_alerts_when_few_fresh_themes(session_factory):
    async with session_factory() as s:
        await daily.import_seed_themes(s)
        kept = 0
        for row in (await s.execute(select(models.StrandsTheme))).scalars():
            if kept < 2:
                kept += 1
                continue
            row.status = "retired"
        await s.commit()
    fresh, text = await daily.check_fallback_bank(session_factory, DAY)
    assert fresh == 2  # retired slugs are never re-imported
    assert text is not None and "only 2 fresh theme" in text


def test_scheduler_has_no_strands_top_up_job(make_settings):
    """S2 (D43 §6): the 7-day top-up job is retired — the scheduler holds
    only the daily scrape (strands is part of ``jobs.GAMES`` now)."""
    settings = make_settings()
    kwargs = {"session_factory": object(), "client": object(), "mailer": object(),
              "settings": settings}
    scheduler = jobs.build_scheduler(settings, job_kwargs=kwargs)
    assert scheduler.get_job("strands-top-up") is None
    assert [job.id for job in scheduler.get_jobs()] == ["daily-scrape"]
