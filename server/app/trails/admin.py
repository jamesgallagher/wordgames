"""Trails admin pages (card T1d; plan §6). OTP-gated like the rest of /admin.

- ``GET  /admin/trails`` — the queue (recent and upcoming days), a "top up
  now" button, the theme bank and an add-theme form.
- ``GET  /admin/trails/themes/{slug}`` — edit a theme, with a live preview
  board (generated with a fixed preview seed) and any problems found.
- ``POST /admin/trails/themes`` — add a family theme.
- ``POST /admin/trails/themes/{slug}`` — save edits (status, words, …).
- ``POST /admin/trails/top-up`` — run the daily top-up now.
- ``POST /admin/trails/puzzles/{date}/regenerate`` — remake an upcoming day
  that has not been served yet, optionally with a chosen theme.

Family themes (and the names in ``author``) are stored only in the database.
Every POST carries the admin CSRF token (see ``app.admin``).
"""

from __future__ import annotations

import asyncio
import html
import json
import re
from datetime import date, timedelta
from urllib.parse import quote_plus

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import HTMLResponse, RedirectResponse, Response
from sqlalchemy import delete, select

from app import models
from app.admin import (
    _csrf_denied,
    _csrf_input,
    _csrf_valid,
    _no_body_for_head,
    _page,
    admin_csrf_token,
    require_admin_page,
)
from app.api import _today
from app.trails import daily, generator
from app.trails.generator import GenerationError, Theme

STATUSES = ("draft", "ready", "retired")
PREVIEW_SEED = "admin-preview"
_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_SLUG_RE = re.compile(r"[^a-z0-9]+")


def _redirect(path: str, *, ok: str | None = None, error: str | None = None) -> RedirectResponse:
    query = ""
    if ok:
        query = f"?ok={quote_plus(ok)}"
    elif error:
        query = f"?error={quote_plus(error)}"
    return RedirectResponse(path + query, status_code=303)


def _banner(request: Request) -> str:
    ok, error = request.query_params.get("ok"), request.query_params.get("error")
    if error:
        return f'<div class="banner bad">{html.escape(error)}</div>'
    if ok:
        return f'<div class="banner ok">{html.escape(ok)}</div>'
    return ""


def _split_words(text: str) -> list[str]:
    return [w.strip().upper() for w in re.split(r"[\s,]+", text) if w.strip()]


def _split_lines(text: str) -> list[str]:
    return [" ".join(line.split()).upper() for line in text.splitlines() if line.strip()]


def theme_from_form(slug: str, form) -> tuple[Theme, str, str | None]:
    """(theme, status, author) from a submitted form."""
    author = (form.get("author") or "").strip()[:40] or None
    theme = Theme(
        id=slug,
        clue=(form.get("clue") or "").strip()[:100],
        explain=(form.get("explain") or "").strip()[:200],
        crossing=tuple(_split_lines(form.get("crossing") or "")),
        words=tuple(_split_words(form.get("words") or "")),
        author=author,
    )
    status = form.get("status") or "draft"
    return theme, status if status in STATUSES else "draft", author


def _store(row: models.TrailsTheme, theme: Theme, status: str) -> None:
    row.clue, row.explain = theme.clue, theme.explain
    row.crossing_json = json.dumps(list(theme.crossing))
    row.words_json = json.dumps(list(theme.words))
    row.author = theme.author
    row.status = status


def new_slug(text: str, taken: set[str]) -> str:
    base = _SLUG_RE.sub("-", text.lower()).strip("-")[:40] or "theme"
    slug, n = base, 2
    while slug in taken:
        slug, n = f"{base}-{n}", n + 1
    return slug


def _grid(puzzle: generator.GeneratedPuzzle) -> str:
    owner = {}
    for index, answer in enumerate(puzzle.themes):
        for cell in answer.cells:
            owner[cell] = f"t{index % 8}"
    for cell in puzzle.crossing.cells:
        owner[cell] = "x"
    cells = "".join(
        "<tr>" + "".join(
            f'<td class="g {owner[(r, c)]}">{html.escape(letter)}</td>'
            for c, letter in enumerate(row)
        ) + "</tr>"
        for r, row in enumerate(puzzle.rows)
    )
    words = ", ".join(html.escape(t.word) for t in puzzle.themes)
    return (
        "<style>td.g{width:1.8rem;text-align:center;font-weight:600}"
        "td.x{background:#f5d76e}td.t0{background:#cfe8d5}td.t1{background:#d6e4f5}"
        "td.t2{background:#f2d7e5}td.t3{background:#e8e0cf}td.t4{background:#d9f0ee}"
        "td.t5{background:#ece0f5}td.t6{background:#f5e6d3}td.t7{background:#dde8c8}</style>"
        f"<table>{cells}</table>"
        f"<p>Crossing word: <strong>{html.escape(puzzle.crossing_display)}</strong> · "
        f"Theme words: {words} · {len(puzzle.valid_words)} valid words</p>"
    )


def _theme_form(action: str, csrf: str, theme: Theme | None, status: str, button: str) -> str:
    t = theme
    options = "".join(
        f'<option value="{s}"{" selected" if s == status else ""}>{s}</option>' for s in STATUSES
    )
    return (
        f'<form method="post" action="{html.escape(action)}">{_csrf_input(csrf)}'
        f'<label>Clue (shown above the board) <input name="clue" size="40" '
        f'value="{html.escape(t.clue if t else "")}"></label>'
        f'<label>Plain explanation (first lightbulb row) <input name="explain" size="40" '
        f'value="{html.escape(t.explain if t else "")}"></label>'
        "<label>Crossing word options, one per line (6+ letters, spaces allowed)"
        f'<br><textarea name="crossing" rows="3" cols="40">'
        f'{html.escape(chr(10).join(t.crossing) if t else "")}</textarea></label>'
        "<label>Theme words, 10-14 of them, 4-12 letters, separated by spaces"
        f'<br><textarea name="words" rows="4" cols="60">'
        f'{html.escape(" ".join(t.words) if t else "")}</textarea></label>'
        f'<label>Author (optional, shown as "Puzzle by …") <input name="author" maxlength="40" '
        f'value="{html.escape((t.author or "") if t else "")}"></label>'
        f'<label>Status <select name="status">{options}</select></label>'
        f"<button>{html.escape(button)}</button></form>"
    )


def create_trails_admin_router() -> APIRouter:
    router = APIRouter()

    @router.api_route("/admin/trails", methods=["GET", "HEAD"])
    async def trails_home(request: Request) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        state = request.app.state
        today = _today(state)
        csrf = admin_csrf_token(state.settings.jwt_secret, ctx.session.id)
        async with state.session_factory() as session:
            await daily.import_seed_themes(session)
            puzzles = list((await session.execute(
                select(models.TrailsPuzzle)
                .where(models.TrailsPuzzle.puzzle_date >= (today - timedelta(days=7)).isoformat())
                .order_by(models.TrailsPuzzle.puzzle_date)
            )).scalars())
            themes = list((await session.execute(
                select(models.TrailsTheme).order_by(models.TrailsTheme.source.desc(),
                                                    models.TrailsTheme.slug)
            )).scalars())
            fresh = await daily.fresh_theme_count(session, today)
        ready = [t.slug for t in themes if t.status == "ready"]
        theme_options = '<option value="">next in line</option>' + "".join(
            f'<option value="{html.escape(s)}">{html.escape(s)}</option>' for s in ready
        )
        queue_rows = []
        for p in puzzles:
            day = date.fromisoformat(p.puzzle_date)
            if p.served_at is None and day > today:
                action = (
                    f'<form method="post" action="/admin/trails/puzzles/{p.puzzle_date}/regenerate">'
                    f'{_csrf_input(csrf)}<select name="theme">{theme_options}</select>'
                    "<button>Regenerate</button></form>"
                )
            else:
                action = "served (frozen)" if p.served_at else "today (frozen)"
            queue_rows.append(
                f"<tr><td>{p.puzzle_date}</td><td>{p.number}</td>"
                f'<td><a href="/admin/trails/themes/{html.escape(p.theme_slug)}">'
                f"{html.escape(p.theme_slug)}</a></td><td>{action}</td></tr>"
            )
        theme_rows = "".join(
            f'<tr><td><a href="/admin/trails/themes/{html.escape(t.slug)}">{html.escape(t.slug)}</a></td>'
            f"<td>{html.escape(t.clue)}</td><td>{t.source}</td><td>{t.status}</td>"
            f"<td>{t.last_used or '—'}</td></tr>"
            for t in themes
        )
        body = (
            _banner(request)
            + f"<h2>Trails queue</h2><p>Today is {today.isoformat()}. "
            f"{fresh} fresh themes left (not used in the last {daily.REUSE_AFTER_DAYS} days).</p>"
            + ('<table><tr><th>Date</th><th>#</th><th>Theme</th><th></th></tr>'
               + "".join(queue_rows) + "</table>" if queue_rows else "<p>No puzzles yet.</p>")
            + f'<form method="post" action="/admin/trails/top-up">{_csrf_input(csrf)}'
            "<button>Top up the next 7 days now</button></form>"
            "<h2>Add a family theme</h2>"
            + _theme_form("/admin/trails/themes", csrf, None, "draft", "Add theme")
            + '<p class="muted">Save as draft, open it to check the preview board, then set it ready.</p>'
            + "<h2>Theme bank</h2><table><tr><th>Theme</th><th>Clue</th><th>Source</th>"
            "<th>Status</th><th>Last used</th></tr>" + theme_rows + "</table>"
        )
        return _no_body_for_head(request, HTMLResponse(_page("Trails", body)))

    @router.api_route("/admin/trails/themes/{slug}", methods=["GET", "HEAD"])
    async def theme_page(request: Request, slug: str) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        state = request.app.state
        async with state.session_factory() as session:
            row = (await session.execute(
                select(models.TrailsTheme).where(models.TrailsTheme.slug == slug)
            )).scalar_one_or_none()
        if row is None:
            raise HTTPException(status_code=404, detail="no such theme")
        theme = daily.theme_from_row(row)
        csrf = admin_csrf_token(state.settings.jwt_secret, ctx.session.id)
        problems = generator.theme_problems(theme)
        if problems:
            preview = '<div class="banner bad">' + "<br>".join(html.escape(p) for p in problems) + "</div>"
        else:
            try:
                puzzle = await asyncio.to_thread(generator.generate_any, theme, PREVIEW_SEED)
                preview = _grid(puzzle)
            except GenerationError as exc:
                preview = f'<div class="banner bad">{html.escape(str(exc))}</div>'
        body = (
            _banner(request)
            + f"<h2>Theme {html.escape(slug)}</h2>"
            + f'<p class="muted">Source: {row.source} · last used: {row.last_used or "never"}</p>'
            + _theme_form(f"/admin/trails/themes/{slug}", csrf, theme, row.status, "Save")
            + "<h2>Preview board</h2>" + preview
            + '<p><a href="/admin/trails">Back to Trails</a></p>'
        )
        return _no_body_for_head(request, HTMLResponse(_page(f"Trails theme {slug}", body)))

    async def _save(request: Request, slug: str | None) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        if not await _csrf_valid(request, ctx):
            raise _csrf_denied()
        form = await request.form()
        state = request.app.state
        async with state.session_factory() as session:
            taken = set((await session.execute(select(models.TrailsTheme.slug))).scalars())
            if slug is None:
                slug = new_slug(form.get("explain") or form.get("clue") or "", taken)
                row = models.TrailsTheme(slug=slug, source="family")
                session.add(row)
            else:
                row = (await session.execute(
                    select(models.TrailsTheme).where(models.TrailsTheme.slug == slug)
                )).scalar_one_or_none()
                if row is None:
                    raise HTTPException(status_code=404, detail="no such theme")
            theme, status, _ = theme_from_form(slug, form)
            problems = generator.theme_problems(theme)
            if status == "ready" and problems:
                status = "draft"
            _store(row, theme, status)
            await session.commit()
        where = f"/admin/trails/themes/{slug}"
        if problems:
            return _redirect(where, error="Saved as draft: " + "; ".join(problems))
        return _redirect(where, ok="Saved")

    @router.post("/admin/trails/themes")
    async def add_theme(request: Request) -> Response:
        return await _save(request, None)

    @router.post("/admin/trails/themes/{slug}")
    async def edit_theme(request: Request, slug: str) -> Response:
        return await _save(request, slug)

    @router.post("/admin/trails/top-up")
    async def top_up_now(request: Request) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        if not await _csrf_valid(request, ctx):
            raise _csrf_denied()
        state = request.app.state
        report = await daily.top_up(state.session_factory, _today(state))
        if report.failed:
            return _redirect("/admin/trails", error=daily.alert_text(report) or "top-up failed")
        return _redirect("/admin/trails", ok=f"Created {len(report.created)} puzzle(s)")

    @router.post("/admin/trails/puzzles/{day}/regenerate")
    async def regenerate(request: Request, day: str) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        if not await _csrf_valid(request, ctx):
            raise _csrf_denied()
        if not _DATE_RE.match(day):
            raise HTTPException(status_code=404, detail="no such day")
        state = request.app.state
        target = date.fromisoformat(day)
        if target <= _today(state):
            return _redirect("/admin/trails", error=f"{day} is today or earlier and is frozen")
        wanted = (await request.form()).get("theme") or None
        async with state.session_factory() as session:
            row = (await session.execute(
                select(models.TrailsPuzzle).where(models.TrailsPuzzle.puzzle_date == day)
            )).scalar_one_or_none()
            if row is None:
                return _redirect("/admin/trails", error=f"no puzzle for {day}")
            if row.served_at is not None:
                return _redirect("/admin/trails", error=f"{day} was already served and is frozen")
            number, old_slug = row.number, row.theme_slug
            await session.execute(delete(models.TrailsPuzzle).where(models.TrailsPuzzle.id == row.id))
            old = (await session.execute(
                select(models.TrailsTheme).where(models.TrailsTheme.slug == old_slug)
            )).scalar_one_or_none()
            if old is not None and old.last_used == day:
                old.last_used = None
            await session.commit()
            result = await daily.ensure_day(session, target, prefer=wanted, number=number)
        if not result.created:
            return _redirect("/admin/trails", error=f"could not regenerate {day}: {result.error}")
        return _redirect("/admin/trails", ok=f"{day} now uses {result.theme}")

    return router
