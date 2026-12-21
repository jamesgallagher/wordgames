"""Strands public API + admin pages (card T1d; card S2).

Reuses the Stage A4b admin harness: real temp SQLite, real OTP sign-in,
real CSRF; the clock is pinned after sign-in so "today" is deterministic.
S2: the top-up UI is retired (the theme bank is the on-demand fallback),
the page shows the Strands scrape status, and the hint payload serves a
scraped day's Sidekick artwork (review N2).
"""

import json
import re
from datetime import date, datetime, timezone

from sqlalchemy import select

from app import models
from app.strands import daily
from app.strands import scraper as strands_scraper
from test_admin import _csrf_from_page, _sign_in, admin_env  # noqa: F401 (fixture)

# 12:00 Melbourne on 20 Dec 2026 -> puzzle day 2026-12-20.
NOON_20_DEC = datetime(2026, 12, 20, 1, 0, tzinfo=timezone.utc)
TODAY = date(2026, 12, 20)


async def signed_in(env):
    await _sign_in(env)
    env.state.clock = lambda: NOON_20_DEC
    return env


async def puzzle_rows(env):
    async with env.state.session_factory() as s:
        q = select(models.StrandsPuzzle).order_by(models.StrandsPuzzle.puzzle_date)
        return list((await s.execute(q)).scalars())


# --- public API ----------------------------------------------------------------


async def test_today_is_generated_on_demand_and_frozen_once_the_day_settles(admin_env):
    """S2 review N1: on-demand generation keeps the computed launch-based
    number. Review finding 2: the on-demand GENERATED board is NOT frozen
    while the day's scrape is still pending — it freezes once the day's
    ScrapeRun has settled (see the day-roll race test below)."""
    env = admin_env
    env.state.clock = lambda: NOON_20_DEC
    response = await env.client.get("/api/strands/today")
    assert response.status_code == 200
    data = response.json()
    # S2 review N1 (consistency): on-demand generation keeps the COMPUTED
    # launch-based number — the same number the daily-job fallback would give
    # this day — not max+1.
    assert data["date"] == "2026-12-20"
    assert data["number"] == strands_scraper.puzzle_number(TODAY)
    assert len(data["rows"]) == 8 and all(len(r) == 6 for r in data["rows"])
    assert data["clue"] and data["themes"] and data["crossing"]["cells"]
    assert data["crossing"]["word"] in data["valid_words"]
    lengths = [len(t["word"]) for t in data["themes"]]
    assert lengths == sorted(lengths)
    (row,) = await puzzle_rows(env)
    # Review finding 2: no Strands ScrapeRun for the day has settled yet, so
    # the generated board stays UNFROZEN — the scrape can still replace it
    # with the scraped source board instead of being refused by the freeze rule.
    assert row.source == "generated"
    assert row.served_at is None
    # Same answer by date, and no second puzzle is made.
    again = await env.client.get("/api/strands/2026-12-20")
    assert again.json() == data
    assert len(await puzzle_rows(env)) == 1
    # Once the day's scrape has settled (the ScrapeRun row jobs writes after
    # the retry loop, success or final failure), serving freezes the row as
    # before.
    async with env.state.session_factory() as s:
        s.add(
            models.ScrapeRun(
                puzzle_date="2026-12-20", game="strands", status="failed",
                attempts=5, started_at=NOON_20_DEC, finished_at=NOON_20_DEC,
                error="strands fetch failed: HTTP 404",
            )
        )
        await s.commit()
    settled = await env.client.get("/api/strands/2026-12-20")
    assert settled.json() == data
    (row,) = await puzzle_rows(env)
    assert row.served_at is not None


async def test_day_roll_race_the_scrape_still_replaces_an_unserved_generated_board(admin_env):
    """Review finding 2: a request in the seconds between the day roll and
    the scrape completing must not win the day permanently. The on-demand
    GENERATED board is served but stays UNFROZEN until the day's ScrapeRun
    settles, so the scrape that lands afterwards REPLACES it with the scraped
    board instead of being refused by the freeze rule (which only spares
    served rows)."""
    env = admin_env
    # 12:00 Melbourne on 9 Dec 2026 -> puzzle day 2026-12-09, the date the
    # recorded Strands fixture is pinned to (test_admin._mock_client).
    env.state.clock = lambda: datetime(2026, 12, 9, 1, 0, tzinfo=timezone.utc)
    # A request arrives mid-roll: today's board is generated on demand and
    # served — but NOT frozen (no Strands ScrapeRun for the day yet).
    response = await env.client.get("/api/strands/today")
    assert response.status_code == 200
    generated = response.json()
    assert generated["date"] == "2026-12-09"
    (row,) = await puzzle_rows(env)
    assert row.source == "generated" and row.served_at is None
    generated_board = row.board_json

    # The daily scrape then lands (recorded fixture through the app's
    # MockTransport client — the only mocked boundary, D26). The unfrozen
    # generated row is replaced by the scraped source board, not frozen around it.
    client = env.state.client_factory()
    try:
        async with env.state.session_factory() as s:
            scraped = await strands_scraper.scrape_strands_date(
                s, client, date(2026, 12, 9), env.images_dir
            )
    finally:
        await client.aclose()
    assert scraped.source == "scraped"
    (row,) = await puzzle_rows(env)
    assert row.source == "scraped" and row.served_at is None  # still unserved
    assert row.board_json != generated_board

    # Serving the settled scraped day freezes it, as before.
    served = (await env.client.get("/api/strands/2026-12-09")).json()
    assert served["rows"] != generated["rows"]  # the scraped board won the day
    (row,) = await puzzle_rows(env)
    assert row.served_at is not None


async def test_future_missing_and_bad_dates(admin_env):
    env = admin_env
    env.state.clock = lambda: NOON_20_DEC
    assert (await env.client.get("/api/strands/2026-12-21")).status_code == 404
    assert "not out yet" in (await env.client.get("/api/strands/2026-12-21/hint")).text
    assert (await env.client.get("/api/strands/2026-12-01")).status_code == 404
    assert (await env.client.get("/api/strands/20-12-2026")).status_code == 422
    assert await puzzle_rows(env) == []  # nothing generated for other days


async def test_hint_payload_matches_the_wordle_shape(admin_env):
    env = admin_env
    env.state.clock = lambda: NOON_20_DEC
    board = (await env.client.get("/api/strands/today")).json()
    hint = (await env.client.get("/api/strands/2026-12-20/hint")).json()
    # A generated fallback day has no Sidekick artwork: image_url stays null.
    assert hint["date"] == "2026-12-20" and hint["image_url"] is None
    labels = [h["label"] for h in hint["hints"]]
    assert labels == ["The theme", "Crossing word", "Word lengths", "First letters"]
    assert hint["hints"][1]["answer"] == board["crossing"]["display"]
    # …and the image route 404s for it.
    assert (await env.client.get("/api/strands/2026-12-20/image")).status_code == 404


async def test_hint_image_url_and_file_for_a_scraped_day(admin_env):
    """S2 review N2: a scraped day's hint screen gets its Sidekick
    artwork — ``image_url`` points at the image route, which serves the
    stored file (mirroring the Wordle hint payload rule)."""
    env = await signed_in(admin_env)
    image_path = env.images_dir / "12strands-art-1225-mediumSquareAt3X.jpg"
    image_path.parent.mkdir(parents=True, exist_ok=True)
    image_bytes = b"\xff\xd8\xff\xe0\x00\x10JFIF\xff\xd9" + b"\x00" * 32
    image_path.write_bytes(image_bytes)
    async with env.state.session_factory() as s:
        s.add(
            models.StrandsPuzzle(
                puzzle_date="2026-12-20",
                number=1011,
                theme_slug="scraped",
                board_json="{}",
                hints_json=json.dumps(
                    [{"label": "Word count", "answer": "6 theme words plus the crossing word"}]
                ),
                seed="2026-12-20",
                generator_version=0,
                source="scraped",
                artwork_path=str(image_path),
                artwork_rendition="mediumSquareAt3X",
            )
        )
        await s.commit()

    hint = (await env.client.get("/api/strands/2026-12-20/hint")).json()
    assert hint["image_url"] == "/api/strands/2026-12-20/image"
    response = await env.client.get("/api/strands/2026-12-20/image")
    assert response.status_code == 200
    assert response.content == image_bytes


async def test_hint_image_url_null_when_artwork_file_missing(admin_env):
    """The Wordle rule: ``image_url`` is set only when the file EXISTS — a
    stale ``artwork_path`` (deleted file) yields null + a 404 image route."""
    env = await signed_in(admin_env)
    missing = env.images_dir / "gone.jpg"
    async with env.state.session_factory() as s:
        s.add(
            models.StrandsPuzzle(
                puzzle_date="2026-12-20",
                number=1011,
                theme_slug="scraped",
                board_json="{}",
                hints_json="[]",
                seed="2026-12-20",
                generator_version=0,
                source="scraped",
                artwork_path=str(missing),
            )
        )
        await s.commit()
    hint = (await env.client.get("/api/strands/2026-12-20/hint")).json()
    assert hint["image_url"] is None
    assert (await env.client.get("/api/strands/2026-12-20/image")).status_code == 404


# --- admin ---------------------------------------------------------------------


async def test_admin_strands_requires_sign_in(admin_env):
    response = await admin_env.client.get("/admin/strands", follow_redirects=False)
    assert response.status_code == 303
    response = await admin_env.client.post("/admin/strands/themes")
    assert response.status_code == 401


async def test_admin_page_shows_scrape_status_and_theme_bank(admin_env):
    """S2: the queue/top-up UI is retired; the page shows the Strands
    ScrapeRun status, recent puzzles and the theme bank (the fallback)."""
    env = await signed_in(admin_env)
    async with env.state.session_factory() as s:
        s.add(
            models.ScrapeRun(
                puzzle_date="2026-12-20", game="strands", status="failed",
                attempts=5, started_at=NOON_20_DEC, finished_at=NOON_20_DEC,
                error="strands fetch failed: HTTP 404",
            )
        )
        await s.commit()
    page = await env.client.get("/admin/strands")
    assert page.status_code == 200
    assert "Theme bank" in page.text and "beach" in page.text  # seed bank imported
    assert "Daily scrape status" in page.text
    assert "HTTP 404" in page.text and ">failed</td>" in page.text
    assert "Recent puzzles" in page.text
    assert "Top up" not in page.text  # the top-up UI is gone
    assert '<a href="/admin/strands">Strands</a>' in page.text


async def test_post_without_csrf_is_refused(admin_env):
    env = await signed_in(admin_env)
    response = await env.client.post("/admin/strands/themes", data={})
    assert response.status_code == 403


async def test_add_family_theme_then_preview_and_make_ready(admin_env):
    env = await signed_in(admin_env)
    csrf = await _csrf_from_page(env, "/admin/strands")
    form = {
        "csrf_token": csrf,
        "clue": "Riley's lunchbox",
        "explain": "Lunchbox snacks",
        "crossing": "LUNCH BOX\nPLAY LUNCH",
        "words": "SANDWICH APPLE BANANA YOGHURT CRACKERS CHEESE MUFFIN CARROT "
                 "BISCUIT POPCORN RAISINS JUICE",
        "author": "Riley",
        "status": "draft",
    }
    response = await env.client.post("/admin/strands/themes", data=form, follow_redirects=False)
    assert response.status_code == 303
    location = response.headers["location"]
    assert location.startswith("/admin/strands/themes/lunchbox-snacks") and "ok=Saved" in location
    page = await env.client.get("/admin/strands/themes/lunchbox-snacks")
    assert page.status_code == 200
    assert 'class="g x"' in page.text  # preview grid with the crossing word
    assert "Source: family" in page.text

    csrf = await _csrf_from_page(env, "/admin/strands/themes/lunchbox-snacks")
    response = await env.client.post("/admin/strands/themes/lunchbox-snacks",
                                     data={**form, "csrf_token": csrf, "status": "ready"},
                                     follow_redirects=False)
    assert "ok=Saved" in response.headers["location"]
    async with env.state.session_factory() as s:
        row = (await s.execute(select(models.StrandsTheme).where(
            models.StrandsTheme.slug == "lunchbox-snacks"))).scalar_one()
    assert row.status == "ready" and row.author == "Riley" and row.source == "family"
    assert json.loads(row.crossing_json) == ["LUNCH BOX", "PLAY LUNCH"]


async def test_a_broken_theme_cannot_be_made_ready(admin_env):
    env = await signed_in(admin_env)
    csrf = await _csrf_from_page(env, "/admin/strands")
    form = {"csrf_token": csrf, "clue": "Too few", "explain": "Not enough words",
            "crossing": "LUNCH BOX", "words": "APPLE PEAR", "status": "ready"}
    response = await env.client.post("/admin/strands/themes", data=form, follow_redirects=False)
    assert "error=Saved+as+draft" in response.headers["location"]
    async with env.state.session_factory() as s:
        row = (await s.execute(select(models.StrandsTheme).where(
            models.StrandsTheme.slug == "not-enough-words"))).scalar_one()
    assert row.status == "draft"
    page = await env.client.get("/admin/strands/themes/not-enough-words")
    assert "at least 5 theme words" in page.text


async def test_regenerate_an_unserved_generated_day_with_a_chosen_theme(admin_env):
    """S2: the queue is gone — days are made on demand (API) or by the
    fallback (daily job). Regenerate still works on an unserved GENERATED
    day, keeps its number and returns the old theme to the pool."""
    env = await signed_in(admin_env)
    csrf = await _csrf_from_page(env, "/admin/strands")  # also imports the seed bank
    target = "2026-12-23"
    async with env.state.session_factory() as s:
        result = await daily.ensure_day(s, date.fromisoformat(target))
    assert result.created
    before = {p.puzzle_date: p for p in await puzzle_rows(env)}
    wanted = "pirates" if before[target].theme_slug != "pirates" else "beach"
    response = await env.client.post(f"/admin/strands/puzzles/{target}/regenerate",
                                     data={"csrf_token": csrf, "theme": wanted},
                                     follow_redirects=False)
    assert f"now+uses+{wanted}" in response.headers["location"]
    after = {p.puzzle_date: p for p in await puzzle_rows(env)}
    assert after[target].theme_slug == wanted
    assert after[target].number == before[target].number
    async with env.state.session_factory() as s:
        old = (await s.execute(select(models.StrandsTheme).where(
            models.StrandsTheme.slug == before[target].theme_slug))).scalar_one()
    assert old.last_used is None  # the replaced theme goes back in the pool


async def test_regenerate_failure_restores_the_day_exactly(admin_env):
    """Review finding 1: regenerate deletes the day's row before the new
    board is made — if no theme can lay out, the day must come back EXACTLY
    as it was (same board, number, theme and source), with the theme's
    ``last_used`` restored. Previously the day was left gone with the theme
    back in the pool and the admin only got an error banner."""
    env = await signed_in(admin_env)
    csrf = await _csrf_from_page(env, "/admin/strands")  # also imports the seed bank
    target = "2026-12-23"
    async with env.state.session_factory() as s:
        result = await daily.ensure_day(s, date.fromisoformat(target))
    assert result.created
    before = {p.puzzle_date: p for p in await puzzle_rows(env)}
    before_theme = before[target].theme_slug

    # Retire every theme: the bank has no ready theme, so ensure_day cannot
    # make a board — the regenerate-failure path.
    async with env.state.session_factory() as s:
        for theme in (await s.execute(select(models.StrandsTheme))).scalars():
            theme.status = "retired"
        await s.commit()

    response = await env.client.post(f"/admin/strands/puzzles/{target}/regenerate",
                                     data={"csrf_token": csrf}, follow_redirects=False)
    assert "could+not+regenerate" in response.headers["location"]
    assert "no+ready+themes" in response.headers["location"]

    # Finding 1: the day is back exactly as it was, and the theme's
    # last_used is restored (not left None as the failed attempt set it).
    after = {p.puzzle_date: p for p in await puzzle_rows(env)}
    assert after[target].board_json == before[target].board_json
    assert after[target].number == before[target].number
    assert after[target].theme_slug == before_theme
    assert after[target].source == "generated"
    async with env.state.session_factory() as s:
        old = (await s.execute(select(models.StrandsTheme).where(
            models.StrandsTheme.slug == before_theme))).scalar_one()
    assert old.last_used == target


async def test_regenerate_with_an_impossible_date_is_404(admin_env):
    """Review finding 4: "2026-13-45" passes the shape regex but is not a
    real date — ``date.fromisoformat`` must not turn it into a 500."""
    env = await signed_in(admin_env)
    csrf = await _csrf_from_page(env, "/admin/strands")
    for bad in ("2026-13-45", "2026-02-30", "2026-00-10", "2026-12-32"):
        response = await env.client.post(
            f"/admin/strands/puzzles/{bad}/regenerate",
            data={"csrf_token": csrf}, follow_redirects=False,
        )
        assert response.status_code == 404, bad


async def test_freeze_rules_only_unserved_generated_days_regenerate(admin_env):
    """S2: served days and scraped rows stay frozen; an unserved GENERATED day
    (including today's fallback row) can be regenerated."""
    env = await signed_in(admin_env)
    csrf = await _csrf_from_page(env, "/admin/strands")
    async with env.state.session_factory() as s:
        await daily.import_seed_themes(s)
        await daily.ensure_day(s, TODAY)  # today's fallback-style row, unserved
        await daily.ensure_day(s, date(2026, 12, 22))
        row = (await s.execute(select(models.StrandsPuzzle).where(
            models.StrandsPuzzle.puzzle_date == "2026-12-22"))).scalar_one()
        row.served_at = NOON_20_DEC
        # An unserved scraped row: scraped content, never regenerated.
        s.add(
            models.StrandsPuzzle(
                puzzle_date="2026-12-23", number=99, theme_slug="scraped",
                board_json="{}", hints_json="[]", seed="2026-12-23",
                generator_version=0, source="scraped",
            )
        )
        await s.commit()

    # Today's unserved generated row CAN be regenerated (number kept).
    response = await env.client.post("/admin/strands/puzzles/2026-12-20/regenerate",
                                     data={"csrf_token": csrf}, follow_redirects=False)
    assert "now+uses+" in response.headers["location"]
    async with env.state.session_factory() as s:
        today_row = (await s.execute(select(models.StrandsPuzzle).where(
            models.StrandsPuzzle.puzzle_date == "2026-12-20"))).scalar_one()
    assert today_row.number == 1 and today_row.source == "generated"

    # A served day is frozen.
    response = await env.client.post("/admin/strands/puzzles/2026-12-22/regenerate",
                                     data={"csrf_token": csrf}, follow_redirects=False)
    assert re.search(r"already\+served", response.headers["location"])

    # A scraped row is frozen even when unserved.
    response = await env.client.post("/admin/strands/puzzles/2026-12-23/regenerate",
                                     data={"csrf_token": csrf}, follow_redirects=False)
    assert "frozen" in response.headers["location"]
    async with env.state.session_factory() as s:
        scraped_row = (await s.execute(select(models.StrandsPuzzle).where(
            models.StrandsPuzzle.puzzle_date == "2026-12-23"))).scalar_one()
    assert scraped_row.source == "scraped" and scraped_row.number == 99  # untouched

    # S2 review N3: the Recent-puzzles table renders the scraped row's theme as
    # PLAIN TEXT — the "scraped" sentinel has no theme page, so there must
    # be no dead /admin/strands/themes/scraped link — while generated rows keep
    # their theme link.
    page = await env.client.get("/admin/strands")
    assert page.status_code == 200
    assert 'href="/admin/strands/themes/scraped"' not in page.text
    async with env.state.session_factory() as s:
        gen_row = (await s.execute(select(models.StrandsPuzzle).where(
            models.StrandsPuzzle.puzzle_date == "2026-12-20"))).scalar_one()
    assert gen_row.source == "generated"
    assert f'href="/admin/strands/themes/{gen_row.theme_slug}"' in page.text
