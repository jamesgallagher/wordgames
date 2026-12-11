"""Trails public API + admin pages (card T1d).

Reuses the Stage A4b admin harness: real temp SQLite, real OTP sign-in,
real CSRF; the clock is pinned after sign-in so "today" is deterministic.
"""

import json
import re
from datetime import datetime, timezone

from sqlalchemy import select

from app import models
from test_admin import _csrf_from_page, _sign_in, admin_env  # noqa: F401 (fixture)

# 12:00 Melbourne on 20 Dec 2026 -> puzzle day 2026-12-20.
NOON_20_DEC = datetime(2026, 12, 20, 1, 0, tzinfo=timezone.utc)


async def signed_in(env):
    await _sign_in(env)
    env.state.clock = lambda: NOON_20_DEC
    return env


async def puzzle_rows(env):
    async with env.state.session_factory() as s:
        q = select(models.TrailsPuzzle).order_by(models.TrailsPuzzle.puzzle_date)
        return list((await s.execute(q)).scalars())


# --- public API ----------------------------------------------------------------


async def test_today_is_generated_on_demand_and_frozen_once_served(admin_env):
    env = admin_env
    env.state.clock = lambda: NOON_20_DEC
    response = await env.client.get("/api/trails/today")
    assert response.status_code == 200
    data = response.json()
    assert data["date"] == "2026-12-20" and data["number"] == 1
    assert len(data["rows"]) == 8 and all(len(r) == 6 for r in data["rows"])
    assert data["clue"] and data["themes"] and data["crossing"]["cells"]
    assert data["crossing"]["word"] in data["valid_words"]
    lengths = [len(t["word"]) for t in data["themes"]]
    assert lengths == sorted(lengths)
    (row,) = await puzzle_rows(env)
    assert row.served_at is not None
    # Same answer by date, and no second puzzle is made.
    again = await env.client.get("/api/trails/2026-12-20")
    assert again.json() == data
    assert len(await puzzle_rows(env)) == 1


async def test_future_missing_and_bad_dates(admin_env):
    env = admin_env
    env.state.clock = lambda: NOON_20_DEC
    assert (await env.client.get("/api/trails/2026-12-21")).status_code == 404
    assert "not out yet" in (await env.client.get("/api/trails/2026-12-21/hint")).text
    assert (await env.client.get("/api/trails/2026-12-01")).status_code == 404
    assert (await env.client.get("/api/trails/20-12-2026")).status_code == 422
    assert await puzzle_rows(env) == []  # nothing generated for other days


async def test_hint_payload_matches_the_wordle_shape(admin_env):
    env = admin_env
    env.state.clock = lambda: NOON_20_DEC
    board = (await env.client.get("/api/trails/today")).json()
    hint = (await env.client.get("/api/trails/2026-12-20/hint")).json()
    assert hint["date"] == "2026-12-20" and hint["image_url"] is None
    labels = [h["label"] for h in hint["hints"]]
    assert labels == ["The theme", "Crossing word", "Word lengths", "First letters"]
    assert hint["hints"][1]["answer"] == board["crossing"]["display"]


# --- admin ---------------------------------------------------------------------


async def test_admin_trails_requires_sign_in(admin_env):
    response = await admin_env.client.get("/admin/trails", follow_redirects=False)
    assert response.status_code == 303
    response = await admin_env.client.post("/admin/trails/top-up")
    assert response.status_code == 401


async def test_top_up_page_and_queue(admin_env):
    env = await signed_in(admin_env)
    page = await env.client.get("/admin/trails")
    assert page.status_code == 200
    assert "Theme bank" in page.text and "beach" in page.text
    assert '<a href="/admin/trails">Trails</a>' in page.text
    csrf = await _csrf_from_page(env, "/admin/trails")
    response = await env.client.post("/admin/trails/top-up", data={"csrf_token": csrf},
                                      follow_redirects=False)
    assert response.status_code == 303 and "Created+7" in response.headers["location"]
    page = await env.client.get("/admin/trails")
    assert page.text.count("Regenerate") == 6  # every upcoming day, not today
    assert "today (frozen)" in page.text


async def test_post_without_csrf_is_refused(admin_env):
    env = await signed_in(admin_env)
    response = await env.client.post("/admin/trails/top-up", data={})
    assert response.status_code == 403


async def test_add_family_theme_then_preview_and_make_ready(admin_env):
    env = await signed_in(admin_env)
    csrf = await _csrf_from_page(env, "/admin/trails")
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
    response = await env.client.post("/admin/trails/themes", data=form, follow_redirects=False)
    assert response.status_code == 303
    location = response.headers["location"]
    assert location.startswith("/admin/trails/themes/lunchbox-snacks") and "ok=Saved" in location
    page = await env.client.get("/admin/trails/themes/lunchbox-snacks")
    assert page.status_code == 200
    assert 'class="g x"' in page.text  # preview grid with the crossing word
    assert "Source: family" in page.text

    csrf = await _csrf_from_page(env, "/admin/trails/themes/lunchbox-snacks")
    response = await env.client.post("/admin/trails/themes/lunchbox-snacks",
                                     data={**form, "csrf_token": csrf, "status": "ready"},
                                     follow_redirects=False)
    assert "ok=Saved" in response.headers["location"]
    async with env.state.session_factory() as s:
        row = (await s.execute(select(models.TrailsTheme).where(
            models.TrailsTheme.slug == "lunchbox-snacks"))).scalar_one()
    assert row.status == "ready" and row.author == "Riley" and row.source == "family"
    assert json.loads(row.crossing_json) == ["LUNCH BOX", "PLAY LUNCH"]


async def test_a_broken_theme_cannot_be_made_ready(admin_env):
    env = await signed_in(admin_env)
    csrf = await _csrf_from_page(env, "/admin/trails")
    form = {"csrf_token": csrf, "clue": "Too few", "explain": "Not enough words",
            "crossing": "LUNCH BOX", "words": "APPLE PEAR", "status": "ready"}
    response = await env.client.post("/admin/trails/themes", data=form, follow_redirects=False)
    assert "error=Saved+as+draft" in response.headers["location"]
    async with env.state.session_factory() as s:
        row = (await s.execute(select(models.TrailsTheme).where(
            models.TrailsTheme.slug == "not-enough-words"))).scalar_one()
    assert row.status == "draft"
    page = await env.client.get("/admin/trails/themes/not-enough-words")
    assert "at least 5 theme words" in page.text


async def test_regenerate_an_upcoming_day_with_a_chosen_theme(admin_env):
    env = await signed_in(admin_env)
    csrf = await _csrf_from_page(env, "/admin/trails")
    await env.client.post("/admin/trails/top-up", data={"csrf_token": csrf})
    before = {p.puzzle_date: p for p in await puzzle_rows(env)}
    target = "2026-12-23"
    wanted = "pirates" if before[target].theme_slug != "pirates" else "beach"
    response = await env.client.post(f"/admin/trails/puzzles/{target}/regenerate",
                                     data={"csrf_token": csrf, "theme": wanted},
                                     follow_redirects=False)
    assert f"now+uses+{wanted}" in response.headers["location"]
    after = {p.puzzle_date: p for p in await puzzle_rows(env)}
    assert after[target].theme_slug == wanted
    assert after[target].number == before[target].number
    async with env.state.session_factory() as s:
        old = (await s.execute(select(models.TrailsTheme).where(
            models.TrailsTheme.slug == before[target].theme_slug))).scalar_one()
    assert old.last_used is None  # the replaced theme goes back in the pool


async def test_today_and_served_days_cannot_be_regenerated(admin_env):
    env = await signed_in(admin_env)
    csrf = await _csrf_from_page(env, "/admin/trails")
    await env.client.post("/admin/trails/top-up", data={"csrf_token": csrf})
    response = await env.client.post("/admin/trails/puzzles/2026-12-20/regenerate",
                                     data={"csrf_token": csrf}, follow_redirects=False)
    assert "frozen" in response.headers["location"]
    async with env.state.session_factory() as s:
        row = (await s.execute(select(models.TrailsPuzzle).where(
            models.TrailsPuzzle.puzzle_date == "2026-12-22"))).scalar_one()
        row.served_at = NOON_20_DEC
        await s.commit()
    response = await env.client.post("/admin/trails/puzzles/2026-12-22/regenerate",
                                     data={"csrf_token": csrf}, follow_redirects=False)
    assert re.search(r"already\+served", response.headers["location"])
