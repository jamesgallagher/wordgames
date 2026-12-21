"""OTP-gated admin UI (Stage A4b — PLAN.md §4 item 8, §7 assumption 1).

Server-rendered pages: scrape-status dashboard, manual scrape trigger,
puzzle browser and release list/upload.

**Template choice (documented per the card): plain strings with
``html.escape``** — no jinja2. The public ``/download`` page in ``app/api.py``
already uses this pattern, the pages are small fixed layouts, and it keeps
dependencies minimal (no template engine added).

Authentication — reuses the Stage A4 OTP access token:

- At OTP verify the auth router also sets an HttpOnly, SameSite=Strict,
  ``Path=/admin`` cookie (``wg_admin`` — see ``app/auth.py``) carrying the
  same access token, so browser sessions work without JS token plumbing.
- The admin guard accepts ``Authorization: Bearer <token>`` (tests and
  automation) **or** the ``wg_admin`` cookie (browser). Both go through the
  real Stage A4 token verification and the real session lookup (revoked
  sessions are rejected), so nothing is mocked.
- Unauthenticated GET/HEAD → 303 redirect to the public sign-in page
  ``/admin/sign-in``; unauthenticated POST → 401. No admin data is ever
  rendered without a valid session.
- The page routes are registered for **GET and HEAD**. FastAPI's ``APIRoute``
  does not add HEAD automatically (Starlette's plain ``Route`` does), so a
  GET-only registration answered HEAD with 405 instead of the required 303.
  HEAD responses carry GET's status and headers but no body
  (``_no_body_for_head``).

CSRF — every admin POST must carry a ``csrf_token`` form field equal to
``HMAC-SHA256(jwt_secret, "admin-csrf:<session_id>")`` (``admin_csrf_token``):
tied to the signed-in session, derived from the server secret, stateless to
verify. Missing or mismatched tokens are rejected with 403.

Release upload (single published APK, D32 — see ``app/releases.py``):

- sha256 and size are always computed **server-side** from the uploaded
  bytes; if the form also supplies a sha256 it is validated against the
  computed value and a mismatch rejects the upload.
- The uploaded filename must be a bare ``.apk`` name (no ``/``, ``\\``,
  ``..``); it is only checked, never used: the APK is stored as
  ``wordgames-<versionCode>.apk``.
- An upload **replaces** the published APK (file first, ``wordgames.json``
  last, older APKs removed) — the same result as ``deploy/publish-apk.ps1``.
- A ``version_code`` **lower** than the published one is rejected (installed
  apps would never be offered it); the same code may be re-published.

The sign-in page is server-rendered HTML; the login interaction itself uses
the existing JSON OTP endpoints (``/v1/auth/otp/*``) via a few lines of
inline JS, so the OTP logic stays in exactly one place (``app/auth.py``).
"""

from __future__ import annotations

import hashlib
import hmac
import html
import logging
import re
from datetime import date, datetime
from pathlib import Path
from urllib.parse import quote_plus

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import HTMLResponse, RedirectResponse, Response
from sqlalchemy import func, select
from sqlalchemy.orm import selectinload
from starlette.datastructures import UploadFile as StarletteUploadFile

from app import auth, jobs, models, releases, scraper

logger = logging.getLogger(__name__)

SIGN_IN_PATH = "/admin/sign-in"
_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
# Category colours follow the JSON category order (decision D5).
_COLOUR_NAMES = {0: "Yellow", 1: "Green", 2: "Blue", 3: "Purple"}


# --------------------------------------------------------------------------
# CSRF
# --------------------------------------------------------------------------


def admin_csrf_token(secret: str, session_id: int) -> str:
    """CSRF token tied to the signed-in session (module docstring)."""
    return hmac.new(
        secret.encode(), f"admin-csrf:{session_id}".encode(), hashlib.sha256
    ).hexdigest()


async def _csrf_valid(request: Request, ctx: auth.AdminContext) -> bool:
    """Validate the ``csrf_token`` form field against the session's token."""
    form = await request.form()
    submitted = form.get("csrf_token")
    if not isinstance(submitted, str):
        return False
    expected = admin_csrf_token(
        request.app.state.settings.jwt_secret, ctx.session.id
    )
    return hmac.compare_digest(expected, submitted)


def _csrf_denied() -> HTTPException:
    return HTTPException(status_code=403, detail="CSRF token missing or invalid")


def _safe_release_filename(name: str) -> str | None:
    """Sanitise an uploaded APK filename: bare basename, ``.apk`` only.

    Rejects traversal (``..``), path separators (``/``, ``\\``), absolute
    paths and any name not ending in ``.apk``. Returns ``None`` when the
    name is unsafe, otherwise the stripped name.

    Note: ``python-multipart`` already reduces Windows *drive-letter* paths
    (``C:\\x.apk``) to their basename during parsing, so those arrive here
    safe; this guard still rejects the raw form (and every other traversal
    shape that does arrive intact) — see ``tests/test_admin.py``.
    """
    if not name:
        return None
    name = name.strip()
    if not name:
        return None
    if "/" in name or "\\" in name or ".." in name:
        return None
    if name != Path(name).name or Path(name).is_absolute():
        return None
    if not name.lower().endswith(".apk"):
        return None
    return name


# --------------------------------------------------------------------------
# Admin guard (Bearer for automation, wg_admin cookie for the browser)
# --------------------------------------------------------------------------


async def _context_for_token(state, token: str) -> auth.AdminContext | None:
    """Verify *token* with the real Stage A4 crypto + real session lookup.

    Returns ``None`` (instead of raising) for missing/forged/expired tokens
    and revoked sessions, so page routes can redirect instead of leaking.
    Mirrors ``auth.require_admin``'s checks exactly.
    """
    claims = auth.verify_access_token(state.settings.jwt_secret, token)
    if claims is None:
        return None
    try:
        session_id = int(claims["sid"])
    except (TypeError, ValueError):
        return None
    async with state.session_factory() as session:
        row = (
            await session.execute(
                select(models.Session).where(models.Session.id == session_id)
            )
        ).scalar_one_or_none()
        if not auth.session_active(row, state.clock()):
            return None
        admin_row = (
            await session.execute(
                select(models.Admin).where(models.Admin.id == row.admin_id)
            )
        ).scalar_one_or_none()
        if admin_row is None:
            return None
    return auth.AdminContext(admin=admin_row, session=row)


def _bearer_token(request: Request) -> str | None:
    header = request.headers.get("authorization", "")
    scheme, _, value = header.partition(" ")
    if scheme.lower() == "bearer" and value.strip():
        return value.strip()
    return None


async def require_admin_page(request: Request) -> auth.AdminContext | RedirectResponse:
    """Admin guard: Bearer token (automation) or ``wg_admin`` cookie (browser).

    Unauthenticated GET/HEAD → 303 redirect to the sign-in page; POST → 401.
    """
    state = request.app.state
    token = _bearer_token(request) or request.cookies.get(auth.ADMIN_COOKIE_NAME)
    if token is not None:
        ctx = await _context_for_token(state, token)
        if ctx is not None:
            return ctx
    if request.method in ("GET", "HEAD"):
        return RedirectResponse(SIGN_IN_PATH, status_code=303)
    raise HTTPException(status_code=401, detail="admin authentication required")


# --------------------------------------------------------------------------
# HTML helpers (plain strings + html.escape — no template engine)
# --------------------------------------------------------------------------

_PAGE_STYLE = (
    "body{font-family:system-ui,sans-serif;margin:2rem auto;max-width:52rem;"
    "padding:0 1rem;color:#1a1a1a}h1{font-size:1.4rem}h2{font-size:1.1rem;"
    "margin-top:1.6rem}nav{margin-bottom:1.2rem}nav a{margin-right:.6rem}"
    "table{border-collapse:collapse;margin:.4rem 0}th,td{border:1px solid #ccc;"
    "padding:.3rem .6rem;text-align:left;font-size:.92rem}th{background:#f2f2f2}"
    "label{display:block;margin:.4rem 0}input,button{padding:.35rem .6rem;"
    "font-size:.95rem}button{cursor:pointer}.banner{padding:.6rem .8rem;"
    "border-radius:6px;margin:.6rem 0}.banner.ok{background:#e6f4ea;"
    "border:1px solid #34a853}.banner.bad{background:#fce8e6;"
    "border:1px solid #d93025}.muted{color:#666;font-size:.85rem}"
    "code{word-break:break-all}"
)


def _page(title: str, body: str, *, nav: bool = True) -> str:
    nav_html = (
        '<nav><a href="/admin">Dashboard</a> · '
        '<a href="/admin/puzzles">Puzzles</a> · '
        '<a href="/admin/strands">Strands</a> · '
        '<a href="/admin/releases">Releases</a></nav>'
        if nav
        else ""
    )
    return (
        "<!doctype html>\n"
        '<html lang="en"><head><meta charset="utf-8">'
        f"<title>{html.escape(title)}</title>"
        f"<style>{_PAGE_STYLE}</style></head>\n"
        f"<body><header><h1>Word Games admin</h1>{nav_html}</header>"
        f"<main>{body}</main></body></html>"
    )


def _fmt_dt(value) -> str:
    if value is None:
        return "—"
    return value.strftime("%Y-%m-%d %H:%M:%S")


def _kv_table(rows: list[tuple[str, str]]) -> str:
    items = "".join(
        f"<tr><th>{html.escape(label)}</th><td>{html.escape(value)}</td></tr>"
        for label, value in rows
    )
    return f'<table class="kv">{items}</table>'


def _admin_error(message: str) -> RedirectResponse:
    return RedirectResponse(f"/admin?error={quote_plus(message)}", status_code=303)


def _releases_error(message: str) -> RedirectResponse:
    return RedirectResponse(f"/admin/releases?error={quote_plus(message)}", status_code=303)


def _csrf_input(csrf: str) -> str:
    return f'<input type="hidden" name="csrf_token" value="{html.escape(csrf)}">'


def _no_body_for_head(request: Request, response: Response) -> Response:
    """HEAD must carry GET's status/headers but no body.

    FastAPI does not strip the body for HEAD (unlike a plain Starlette
    ``Route``, its ``APIRoute`` does not even register HEAD), and page routes
    here are registered for GET *and* HEAD. The guard's 303 redirect is
    already body-less; rendered pages are wrapped by this helper, which keeps
    the status and every header (including the GET content-length) and sends
    an empty body.
    """
    if request.method != "HEAD":
        return response
    return Response(status_code=response.status_code, headers=dict(response.headers))


# --------------------------------------------------------------------------
# Router
# --------------------------------------------------------------------------


def create_admin_router() -> APIRouter:
    """Admin router; everything reads ``request.app.state`` (settings,
    session_factory, clock, mailer, client_factory) wired by ``create_app``."""
    router = APIRouter()

    # -- public sign-in page (no data, no guard) -----------------------------
    # The login interaction uses the existing JSON OTP endpoints so the OTP
    # logic stays in exactly one place (app/auth.py). On success the verify
    # response has already set the wg_admin cookie; the redirect lands on
    # /admin where the browser sends it (same-site top-level navigation).
    _SIGN_IN_BODY = """
<section>
<h2>Admin sign-in</h2>
<p>A sign-in code is emailed to the admin address. The first verified code
creates the admin account; afterwards only that address can sign in.</p>
<label>Email <input id="email" type="email" autocomplete="username"></label>
<button type="button" id="send">Send sign-in code</button>
<label>Code <input id="code" inputmode="numeric" autocomplete="one-time-code"></label>
<button type="button" id="verify">Sign in</button>
<p id="msg" role="status" class="muted"></p>
</section>
<script>
(function () {
  var email = document.getElementById("email");
  var code = document.getElementById("code");
  var msg = document.getElementById("msg");
  document.getElementById("send").addEventListener("click", async function () {
    var r = await fetch("/v1/auth/otp/request", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ email: email.value })
    });
    msg.textContent = r.status === 204
      ? "Code sent — check your email."
      : "Request failed.";
  });
  document.getElementById("verify").addEventListener("click", async function () {
    var r = await fetch("/v1/auth/otp/verify", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ email: email.value, code: code.value })
    });
    if (r.ok) { window.location.href = "/admin"; }
    else { msg.textContent = "Sign-in failed — check the code."; }
  });
})();
</script>
"""

    @router.api_route(SIGN_IN_PATH, methods=["GET", "HEAD"])
    async def sign_in_page(request: Request) -> Response:
        return _no_body_for_head(
            request, HTMLResponse(_page("Sign in", _SIGN_IN_BODY, nav=False))
        )

    # -- dashboard ------------------------------------------------------------

    @router.api_route("/admin", methods=["GET", "HEAD"])
    async def dashboard(request: Request) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        state = request.app.state
        async with state.session_factory() as session:
            # W1b/S2 review N2: the latest run PER GAME for EVERY game in the
            # daily job (``jobs.GAMES`` — connections, wordle, strands, sudoku),
            # not just the single latest row and not a hardcoded pair. The
            # manual trigger's "see the latest run below" banner must be able
            # to show a strands-only failure as a strands row.
            runs: dict[str, models.ScrapeRun | None] = {}
            for game, _ in jobs.GAMES:
                runs[game] = (
                    await session.execute(
                        select(models.ScrapeRun)
                        .where(models.ScrapeRun.game == game)
                        .order_by(models.ScrapeRun.id.desc())
                        .limit(1)
                    )
                ).scalar_one_or_none()
            puzzle = (
                await session.execute(
                    select(models.Puzzle)
                    .order_by(models.Puzzle.print_date.desc())
                    .limit(1)
                )
            ).scalar_one_or_none()
            category_count = None
            if puzzle is not None:
                category_count = (
                    await session.execute(
                        select(func.count())
                        .select_from(models.Category)
                        .where(models.Category.puzzle_id == puzzle.id)
                    )
                ).scalar_one()
            # W1b: latest Wordle puzzle summary. The solution is deliberately
            # OMITTED — the dashboard is a shared screen and a visible
            # solution would spoil the day's game.
            wordle_latest = (
                await session.execute(
                    select(models.WordlePuzzle)
                    .order_by(models.WordlePuzzle.print_date.desc())
                    .limit(1)
                )
            ).scalar_one_or_none()

        body: list[str] = []
        result = request.query_params.get("result")
        error = request.query_params.get("error")
        result_date = request.query_params.get("date")
        if result == "success":
            body.append(
                '<p class="banner ok">Manual scrape for '
                f"{html.escape(result_date or '')} finished successfully.</p>"
            )
        if result == "failed":
            body.append(
                '<p class="banner bad">Manual scrape for '
                f"{html.escape(result_date or '')} failed — see the latest "
                "run below.</p>"
            )
        if error:
            body.append(f'<p class="banner bad">{html.escape(error)}</p>')

        if not any(runs.values()) and puzzle is None and wordle_latest is None:
            body.append(
                "<p>Nothing scraped yet — use the manual trigger below, or "
                "wait for the 03:00 Melbourne job.</p>"
            )
        else:
            if any(runs.values()):
                body.append("<h2>Latest scrape run (per game)</h2>")
                run_rows = "".join(
                    "<tr>"
                    f"<th>{html.escape(game)}</th>"
                    + (
                        f"<td>{html.escape(run.status)}</td>"
                        f"<td>{html.escape(str(run.attempts))}</td>"
                        f"<td>{html.escape(run.puzzle_date)}</td>"
                        f"<td>{html.escape(_fmt_dt(run.started_at))}</td>"
                        f"<td>{html.escape(_fmt_dt(run.finished_at))}</td>"
                        f"<td>{html.escape(run.error or '—')}</td>"
                        if run is not None
                        else '<td colspan="6">no run yet</td>'
                    )
                    + "</tr>"
                    for game, run in runs.items()
                )
                body.append(
                    '<table class="list"><thead><tr><th>Game</th><th>Status</th>'
                    "<th>Attempts</th><th>Puzzle date</th><th>Started</th>"
                    "<th>Finished</th><th>Error</th></tr></thead>"
                    f"<tbody>{run_rows}</tbody></table>"
                )
            if puzzle is not None:
                body.append("<h2>Latest puzzle</h2>")
                body.append(
                    _kv_table(
                        [
                            ("Date", puzzle.print_date),
                            ("Source id", str(puzzle.source_id)),
                            ("Categories", str(category_count)),
                        ]
                    )
                )
            if wordle_latest is not None:
                body.append("<h2>Latest Wordle puzzle</h2>")
                body.append(
                    _kv_table(
                        [
                            ("Date", wordle_latest.print_date),
                            ("Puzzle number", str(wordle_latest.puzzle_number)),
                            ("Editor", wordle_latest.editor),
                        ]
                    )
                )

        csrf = admin_csrf_token(state.settings.jwt_secret, ctx.session.id)
        body.append("<h2>Manual trigger</h2>")
        body.append(
            '<form method="post" action="/admin/scrape">'
            f"{_csrf_input(csrf)}"
            '<label>Puzzle date <input type="date" name="date"></label>'
            '<button type="submit">Run scrape now</button>'
            "</form>"
            f'<p class="muted">Leave the date empty to scrape the current '
            f"puzzle day (it rolls over at {state.settings.scrape_hour:02d}:00 "
            f"{state.settings.puzzle_timezone}).</p>"
        )
        body.append("<h2>Session</h2>")
        body.append(
            '<form method="post" action="/admin/sign-out">'
            f"{_csrf_input(csrf)}"
            '<button type="submit">Sign out</button>'
            "</form>"
            '<p class="muted">A sign-in lasts 30 days on this browser.</p>'
        )
        return _no_body_for_head(request, HTMLResponse(_page("Dashboard", "\n".join(body))))

    # -- sign out ------------------------------------------------------------------

    @router.post("/admin/sign-out")
    async def sign_out(request: Request) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        if not await _csrf_valid(request, ctx):
            raise _csrf_denied()
        state = request.app.state
        async with state.session_factory() as session:
            row = (
                await session.execute(
                    select(models.Session).where(models.Session.id == ctx.session.id)
                )
            ).scalar_one_or_none()
            if row is not None:
                row.revoked_at = state.clock()
                await session.commit()
        response = RedirectResponse(SIGN_IN_PATH, status_code=303)
        response.delete_cookie(auth.ADMIN_COOKIE_NAME, path=auth.ADMIN_COOKIE_PATH)
        response.delete_cookie(auth.REFRESH_COOKIE_NAME, path=auth.REFRESH_COOKIE_PATH)
        return response

    # -- manual scrape trigger -------------------------------------------------

    @router.post("/admin/scrape")
    async def scrape_now(request: Request) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        if not await _csrf_valid(request, ctx):
            raise _csrf_denied()
        state = request.app.state
        form = await request.form()
        date_raw = str(form.get("date") or "").strip()

        target: date
        if date_raw:
            if not _DATE_RE.match(date_raw):
                return _admin_error("date must be YYYY-MM-DD")
            try:
                target = date.fromisoformat(date_raw)
            except ValueError:
                return _admin_error("date must be YYYY-MM-DD")
        else:
            # D35 (W1b cycle 3 class fix): the puzzle day starts at the scrape
            # hour, not midnight. Between 00:00 and the roll the active puzzle
            # is YESTERDAY's, so the default target must resolve through
            # ``puzzle_day`` — ``melbourne_today`` would scrape the wrong day
            # in that window. An explicitly typed date is a deliberate
            # override and stays unchanged.
            target = scraper.puzzle_day(
                state.clock, state.settings.puzzle_timezone, state.settings.scrape_hour
            )

        # Runs through the *injected* client factory (create_app seam), reuses
        # the Stage A3 job so every game in ``jobs.GAMES`` is scraped (W1b,
        # S2: strands; S1: sudoku included), the per-game ScrapeRun rows +
        # failure alerts (D8) behave exactly like the scheduled run.
        client = state.client_factory()
        try:
            results = await jobs.run_daily_scrape(
                state.session_factory,
                client,
                state.mailer,
                state.settings,
                date=target,
                clock=state.clock,
            )
        except Exception as exc:  # noqa: BLE001 — a broken trigger must not 500
            logger.exception("manual scrape trigger failed for %s", target.isoformat())
            return _admin_error(f"scrape error: {exc}")
        finally:
            await client.aclose()

        # W1b: success only when NO game failed; the dashboard shows the
        # per-game detail either way.
        if results and all(result is not None for result in results.values()):
            return RedirectResponse(
                f"/admin?result=success&date={target.isoformat()}", status_code=303
            )
        return RedirectResponse(
            f"/admin?result=failed&date={target.isoformat()}", status_code=303
        )

    # -- puzzle browser ----------------------------------------------------------

    @router.api_route("/admin/puzzles", methods=["GET", "HEAD"])
    async def puzzle_list(request: Request) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        state = request.app.state
        async with state.session_factory() as session:
            puzzles = (
                await session.execute(
                    select(models.Puzzle).order_by(models.Puzzle.print_date.desc())
                )
            ).scalars().all()
            counts = dict(
                (
                    await session.execute(
                        select(models.Category.puzzle_id, func.count(models.Category.id))
                        .group_by(models.Category.puzzle_id)
                    )
                ).all()
            )
            # W1b: minimal Wordle view (dates + puzzle numbers); the expanded
            # Wordle admin is a follow-up card.
            wordle_puzzles = (
                await session.execute(
                    select(models.WordlePuzzle)
                    .order_by(models.WordlePuzzle.print_date.desc())
                )
            ).scalars().all()

        if not puzzles and not wordle_puzzles:
            body = "<p>Nothing scraped yet.</p>"
        else:
            if puzzles:
                rows = "".join(
                    "<tr>"
                    f'<td><a href="/admin/puzzles/{html.escape(p.print_date)}">'
                    f"{html.escape(p.print_date)}</a></td>"
                    f"<td>{html.escape(str(p.source_id))}</td>"
                    f"<td>{counts.get(p.id, 0)}</td>"
                    "</tr>"
                    for p in puzzles
                )
                body = (
                    "<h2>Connections</h2>"
                    '<table class="list"><thead><tr><th>Date</th><th>Source id</th>'
                    "<th>Categories</th></tr></thead>"
                    f"<tbody>{rows}</tbody></table>"
                )
            else:
                body = "<p>No Connections puzzles yet.</p>"
            if wordle_puzzles:
                wordle_rows = "".join(
                    "<tr>"
                    f"<td>{html.escape(w.print_date)}</td>"
                    f"<td>{html.escape(str(w.puzzle_number))}</td>"
                    f"<td>{html.escape(w.editor)}</td>"
                    "</tr>"
                    for w in wordle_puzzles
                )
                body += (
                    "<h2>Wordle</h2>"
                    '<table class="list"><thead><tr><th>Date</th>'
                    "<th>Puzzle number</th><th>Editor</th></tr></thead>"
                    f"<tbody>{wordle_rows}</tbody></table>"
                )
            else:
                body += "<p>No Wordle puzzles yet.</p>"
        return _no_body_for_head(request, HTMLResponse(_page("Puzzles", body)))

    @router.api_route("/admin/puzzles/{date}", methods=["GET", "HEAD"])
    async def puzzle_detail(request: Request, date: str) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        if not _DATE_RE.match(date):
            raise HTTPException(status_code=422, detail="date must be YYYY-MM-DD")
        try:
            # ``date`` here is the path parameter (it shadows the imported
            # class inside this route); ``datetime`` is the datetime class,
            # whose strptime classmethod validates the calendar date.
            datetime.strptime(date, "%Y-%m-%d")
        except ValueError:
            raise HTTPException(
                status_code=422, detail="date must be YYYY-MM-DD"
            ) from None
        state = request.app.state
        async with state.session_factory() as session:
            puzzle = (
                await session.execute(
                    select(models.Puzzle).where(models.Puzzle.print_date == date)
                )
            ).scalar_one_or_none()
            if puzzle is None:
                raise HTTPException(status_code=404, detail="no puzzle for that date")
            categories = (
                await session.execute(
                    select(models.Category)
                    .options(
                        selectinload(models.Category.words),
                        selectinload(models.Category.hint_word),
                    )
                    .where(models.Category.puzzle_id == puzzle.id)
                    .order_by(models.Category.colour_index)
                )
            ).scalars().all()

        body: list[str] = [
            "<h2>"
            f"{html.escape(puzzle.print_date)} — source id {html.escape(str(puzzle.source_id))}"
            f" — editor {html.escape(puzzle.editor)}</h2>"
        ]
        for category in categories:
            colour = _COLOUR_NAMES.get(
                category.colour_index, f"Colour {category.colour_index}"
            )
            words = ", ".join(
                word.content
                for word in sorted(category.words, key=lambda w: w.board_position)
            )
            hint = category.hint_word.word if category.hint_word else "—"
            body.append(
                "<section>"
                f"<h3>{html.escape(colour)} (index {category.colour_index}) — "
                f"{html.escape(category.title)}</h3>"
                f"<p>Words: {html.escape(words)}</p>"
                f"<p>Hint word: <strong>{html.escape(hint)}</strong></p>"
                "</section>"
            )
        return _no_body_for_head(
            request, HTMLResponse(_page(f"Puzzle {date}", "\n".join(body)))
        )

    # -- releases ----------------------------------------------------------------

    @router.api_route("/admin/releases", methods=["GET", "HEAD"])
    async def releases_list(request: Request) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        state = request.app.state
        error = request.query_params.get("error")
        current = releases.read_release(state.settings.releases_dir)

        body: list[str] = []
        if error:
            body.append(f'<p class="banner bad">{html.escape(error)}</p>')
        if request.query_params.get("result") == "uploaded":
            body.append('<p class="banner ok">Release published.</p>')

        body.append("<h2>Published APK</h2>")
        if current is None:
            body.append("<p>No release yet.</p>")
        else:
            body.append(
                '<table class="list"><thead><tr><th>version_code</th>'
                "<th>version_name</th><th>file</th><th>sha256</th>"
                "<th>size_bytes</th></tr></thead><tbody><tr>"
                f"<td>{current.version_code}</td>"
                f"<td>{html.escape(current.version_name)}</td>"
                f"<td>{html.escape(current.file)}</td>"
                f"<td><code>{html.escape(current.sha256)}</code></td>"
                f"<td>{current.size_bytes}</td>"
                "</tr></tbody></table>"
                '<p><a href="/download">Open the download page</a></p>'
            )

        csrf = admin_csrf_token(state.settings.jwt_secret, ctx.session.id)
        body.append("<h2>Replace with a new APK</h2>")
        body.append(
            '<form method="post" action="/admin/releases" '
            'enctype="multipart/form-data">'
            f"{_csrf_input(csrf)}"
            '<label>APK file <input type="file" name="file" accept=".apk" required></label>'
            '<label>version_code <input type="number" name="version_code" min="1" required></label>'
            '<label>version_name <input type="text" name="version_name" required></label>'
            '<label>sha256 (optional — validated against the uploaded file) '
            '<input type="text" name="sha256"></label>'
            '<button type="submit">Publish</button>'
            "</form>"
            '<p class="muted">Replaces the published APK. sha256 and size are '
            "computed server-side; a supplied sha256 must match. The usual way "
            "to publish is <code>deploy/publish-apk.ps1</code>.</p>"
        )
        return _no_body_for_head(request, HTMLResponse(_page("Releases", "\n".join(body))))

    @router.post("/admin/releases")
    async def upload_release(request: Request) -> Response:
        ctx = await require_admin_page(request)
        if isinstance(ctx, RedirectResponse):
            return ctx
        if not await _csrf_valid(request, ctx):
            raise _csrf_denied()
        state = request.app.state
        form = await request.form()

        file_entry = form.get("file")
        # ``request.form()`` yields *starlette* UploadFile instances; in this
        # FastAPI version ``fastapi.UploadFile`` is a subclass, so check the
        # starlette base class (fastapi's would reject them).
        if not isinstance(file_entry, StarletteUploadFile):
            return _releases_error("an APK file is required")
        if _safe_release_filename(file_entry.filename or "") is None:
            return _releases_error(
                "filename must be a bare .apk name (no paths, no '..')"
            )
        data = await file_entry.read()
        if not data:
            return _releases_error("uploaded file is empty")

        version_code_raw = str(form.get("version_code") or "").strip()
        try:
            version_code = int(version_code_raw)
        except ValueError:
            return _releases_error("version_code must be an integer")
        if version_code < 1:
            return _releases_error("version_code must be a positive integer")

        version_name = str(form.get("version_name") or "").strip()
        if not version_name:
            return _releases_error("version_name is required")
        if len(version_name) > 50:
            return _releases_error("version_name must be at most 50 characters")

        # Integrity: always computed server-side; a supplied sha256 is
        # validated against the computed value (mismatch → reject).
        computed_sha = hashlib.sha256(data).hexdigest()
        supplied_sha = str(form.get("sha256") or "").strip().lower()
        if supplied_sha and not hmac.compare_digest(computed_sha, supplied_sha):
            return _releases_error("sha256 does not match the uploaded file")

        current = releases.read_release(state.settings.releases_dir)
        if current is not None and version_code < current.version_code:
            return _releases_error(
                f"version_code {version_code} is lower than the published "
                f"{current.version_code}; installed apps would never be offered it"
            )
        releases.publish_release(
            state.settings.releases_dir, data, version_code, version_name, computed_sha
        )
        return RedirectResponse("/admin/releases?result=uploaded", status_code=303)

    return router