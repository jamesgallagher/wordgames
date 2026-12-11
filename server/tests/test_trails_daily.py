"""Trails theme bank + daily queue (card T1c).

Real temp-file SQLite, real generator, real seed file; only the mailer and
the clock are faked (D26).
"""

import json
from datetime import date, datetime, timezone

import pytest
from sqlalchemy import select

from app import jobs, models
from app.trails import daily, generator

DAY = date(2026, 12, 20)


class CapturingMailer:
    def __init__(self):
        self.sent = []

    async def send_alert(self, to, subject, text):
        self.sent.append((to, subject, text))


async def themes(session_factory):
    async with session_factory() as s:
        return list((await s.execute(select(models.TrailsTheme))).scalars())


async def puzzles(session_factory):
    async with session_factory() as s:
        rows = (await s.execute(select(models.TrailsPuzzle).order_by(models.TrailsPuzzle.puzzle_date)))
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
        s.add(models.TrailsTheme(**base))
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
        row = (await s.execute(select(models.TrailsTheme).where(
            models.TrailsTheme.slug == "beach"))).scalar_one()
        row.clue = "Edited by the admin"
        await s.commit()
    async with session_factory() as s:
        assert await daily.import_seed_themes(s) == 0
    rows = {t.slug: t for t in await themes(session_factory)}
    assert rows["beach"].clue == "Edited by the admin"
    assert {t.source for t in rows.values()} == {"seed"}


# --- queue -------------------------------------------------------------------


async def test_top_up_queues_a_week_and_never_replaces_a_day(session_factory):
    report = await daily.top_up(session_factory, DAY)
    assert report.created == [f"2026-12-{d}" for d in range(20, 27)]
    assert not report.failed and not report.reused
    rows = await puzzles(session_factory)
    assert [p.number for p in rows] == list(range(1, 8))
    assert len({p.theme_slug for p in rows}) == 7
    first = rows[0]
    board = json.loads(first.board_json)
    assert len(board["rows"]) == 8 and board["valid_words"]
    assert [h["label"] for h in json.loads(first.hints_json)][0] == "The theme"
    used = {t.slug: t.last_used for t in await themes(session_factory) if t.last_used}
    assert used[first.theme_slug] == "2026-12-20"

    # Freeze: an existing day is never regenerated, even if its row changed.
    async with session_factory() as s:
        row = (await s.execute(select(models.TrailsPuzzle).where(
            models.TrailsPuzzle.puzzle_date == "2026-12-20"))).scalar_one()
        row.board_json = '{"frozen": true}'
        await s.commit()
    again = await daily.top_up(session_factory, date(2026, 12, 21))
    assert again.created == ["2026-12-27"]
    rows = await puzzles(session_factory)
    assert rows[0].board_json == '{"frozen": true}'
    assert rows[-1].number == 8


async def test_same_day_and_theme_give_the_same_board(session_factory, tmp_path):
    await daily.top_up(session_factory, DAY, days=1)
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
    report = await daily.top_up(session_factory, DAY, days=1)
    assert report.days[0].theme == "family-ready"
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
        row = (await s.execute(select(models.TrailsTheme))).scalar_one()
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


# --- alerts + scheduling -----------------------------------------------------


def test_alert_text():
    healthy = daily.TopUpReport(days=[daily.DayResult("2026-12-20", created=True)],
                                fresh_themes_left=40)
    assert daily.alert_text(healthy) is None
    low = daily.TopUpReport(fresh_themes_left=3)
    assert "Only 3 fresh themes" in daily.alert_text(low)
    broken = daily.TopUpReport(days=[daily.DayResult("2026-12-20", error="boom")],
                               fresh_themes_left=40)
    assert "No puzzle for 2026-12-20: boom" in daily.alert_text(broken)


async def test_run_top_up_uses_the_puzzle_day_and_alerts_when_low(session_factory, make_settings):
    async with session_factory() as s:
        await daily.import_seed_themes(s)
        for row in (await s.execute(select(models.TrailsTheme))).scalars():
            if row.slug not in {"beach", "pets", "fruit", "trees", "birds", "snow", "ocean", "pizza", "post"}:
                row.status = "retired"
        await s.commit()
    mailer = CapturingMailer()
    settings = make_settings(admin_email="admin@example.com")
    # 02:00 Melbourne on 21 Dec is still the 20 Dec puzzle day (scrape hour 3).
    clock = lambda: datetime(2026, 12, 20, 15, 0, tzinfo=timezone.utc)  # noqa: E731
    report = await daily.run_top_up(session_factory, mailer, settings, clock=clock)
    assert report.days[0].day == "2026-12-20"
    assert report.fresh_themes_left == 2
    (to, subject, text), = mailer.sent
    assert to == "admin@example.com" and "Trails" in subject
    assert "Only 2 fresh themes" in text


async def test_run_top_up_sends_nothing_when_healthy(session_factory, make_settings):
    mailer = CapturingMailer()
    clock = lambda: datetime(2026, 12, 20, 0, 0, tzinfo=timezone.utc)  # noqa: E731
    await daily.run_top_up(session_factory, mailer, make_settings(), clock=clock)
    assert mailer.sent == []


def test_scheduler_runs_the_top_up_after_the_scrape(make_settings):
    settings = make_settings()
    kwargs = {"session_factory": object(), "client": object(), "mailer": object(),
              "settings": settings}
    scheduler = jobs.build_scheduler(settings, job_kwargs=kwargs)
    trails = scheduler.get_job("trails-top-up")
    assert trails is not None
    fields = {f.name: str(f) for f in trails.trigger.fields}
    assert fields["hour"] == str(settings.scrape_hour) and fields["minute"] == "5"
    assert set(trails.kwargs) == {"session_factory", "mailer", "settings"}
    assert scheduler.get_jobs()[0].id == "daily-scrape"
