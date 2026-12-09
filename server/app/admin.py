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

Release-upload decisions (not fixed in AGENTS.md/PLAN.md — decided +
documented here):

- sha256 and size are always computed **server-side** from the uploaded
  bytes; if the form also supplies a sha256 it is validated against the
  computed value and a mismatch rejects the upload.
- Filenames are sanitised: a bare basename only — no ``/``, ``\\``, ``..``,
  no absolute paths — and must end in ``.apk`` (case-insensitive).
- A duplicate ``version_code`` is **rejected**: Android versionCode semantics
  mean one row per build number; replacing an existing row would silently
  change what already-distributed installs point at.
- Stored filenames are **immutable per row**: ``{version_code}_{basename}``
  (``_release_storage_name``). Because ``version_code`` is unique, a second
  upload that reuses a basename under a different build number writes a
  *different* file, so the earlier row's sha256/size keep matching the bytes
  it actually published (D17: the app verifies sha256 against the served
  file). The row stores that name and ``/releases/{file}`` serves it.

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

from app import auth, jobs, models, scraper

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
    paths and anything not ending in ``.apk``. Returns ``None`` when the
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


def _release_storage_name(version_code: int, safe_name: str) -> str:
    """Immutable per-row storage filename: ``{version_code}_{basename}``.

    ``version_code`` is unique across releases (duplicates are rejected), so
    this name can never be shared with another row's file: re-uploading the
    same basename under a different build number writes a separate file and
    the earlier row's sha256/size stay valid for the bytes it served (D17).
    """
    return f"{version_code}_{safe_name}"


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
        if row is None or row.revoked_at is not None:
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
            run = (
                await session.execute(
                    select(models.ScrapeRun)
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

        if run is None and puzzle is None:
            body.append(
                "<p>Nothing scraped yet — use the manual trigger below, or "
                "wait for the 03:00 Melbourne job.</p>"
            )
        else:
            if run is not None:
                body.append("<h2>Latest scrape run</h2>")
                body.append(
                    _kv_table(
                        [
                            ("Status", run.status),
                            ("Attempts", str(run.attempts)),
                            ("Puzzle date", run.puzzle_date),
                            ("Started", _fmt_dt(run.started_at)),
                            ("Finished", _fmt_dt(run.finished_at)),
                            ("Error", run.error or "—"),
                        ]
                    )
                )
            if puzzle is not None:
                body.append("<h2>Latest puzzle</h2>")
                body.append(
                    _kv_table(
                        [
                            ("Date", puzzle.print_date),
                            ("NYT id", str(puzzle.nyt_id)),
                            ("Categories", str(category_count)),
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
            '<p class="muted">Leave the date empty to scrape Melbourne '
            "today.</p>"
        )
        return _no_body_for_head(request, HTMLResponse(_page("Dashboard", "\n".join(body))))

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
            target = scraper.melbourne_today(
                state.clock, state.settings.puzzle_timezone
            )

        # Runs through the *injected* client factory (create_app seam), reuses
        # the Stage A3 job so the ScrapeRun row + failure alert (D8) behave
        # exactly like the scheduled run.
        client = state.client_factory()
        try:
            result = await jobs.run_daily_scrape(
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

        if result is not None:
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

        if not puzzles:
            body = "<p>Nothing scraped yet.</p>"
        else:
            rows = "".join(
                "<tr>"
                f'<td><a href="/admin/puzzles/{html.escape(p.print_date)}">'
                f"{html.escape(p.print_date)}</a></td>"
                f"<td>{html.escape(str(p.nyt_id))}</td>"
                f"<td>{counts.get(p.id, 0)}</td>"
                "</tr>"
                for p in puzzles
            )
            body = (
                '<table class="list"><thead><tr><th>Date</th><th>NYT id</th>'
                "<th>Categories</th></tr></thead>"
                f"<tbody>{rows}</tbody></table>"
            )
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
            f"{html.escape(puzzle.print_date)} — NYT id {html.escape(str(puzzle.nyt_id))}"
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
        async with state.session_factory() as session:
            releases = (
                await session.execute(
                    select(models.Release).order_by(models.Release.version_code.desc())
                )
            ).scalars().all()

        body: list[str] = []
        if error:
            body.append(f'<p class="banner bad">{html.escape(error)}</p>')
        if request.query_params.get("result") == "uploaded":
            body.append('<p class="banner ok">Release uploaded.</p>')

        if not releases:
            body.append("<p>No releases yet.</p>")
        else:
            rows = "".join(
                "<tr>"
                f"<td>{html.escape(str(r.version_code))}</td>"
                f"<td>{html.escape(r.version_name)}</td>"
                f"<td>{html.escape(r.file)}</td>"
                f"<td><code>{html.escape(r.sha256)}</code></td>"
                f"<td>{html.escape(str(r.size_bytes))}</td>"
                "</tr>"
                for r in releases
            )
            body.append(
                '<table class="list"><thead><tr><th>version_code</th>'
                "<th>version_name</th><th>file</th><th>sha256</th>"
                f"<th>size_bytes</th></tr></thead><tbody>{rows}</tbody></table>"
            )

        csrf = admin_csrf_token(state.settings.jwt_secret, ctx.session.id)
        body.append("<h2>Upload release</h2>")
        body.append(
            '<form method="post" action="/admin/releases" '
            'enctype="multipart/form-data">'
            f"{_csrf_input(csrf)}"
            '<label>APK file <input type="file" name="file" accept=".apk" required></label>'
            '<label>version_code <input type="number" name="version_code" min="1" required></label>'
            '<label>version_name <input type="text" name="version_name" required></label>'
            '<label>sha256 (optional — validated against the uploaded file) '
            '<input type="text" name="sha256"></label>'
            '<button type="submit">Upload</button>'
            "</form>"
            '<p class="muted">sha256 and size are computed server-side; a '
            "supplied sha256 must match. Filenames must be bare ``.apk`` "
            "names; one release per version_code.</p>"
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
        safe_name = _safe_release_filename(file_entry.filename or "")
        if safe_name is None:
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

        # Integrity: always computed server-side; a supplied sha256 is
        # validated against the computed value (mismatch → reject).
        computed_sha = hashlib.sha256(data).hexdigest()
        supplied_sha = str(form.get("sha256") or "").strip().lower()
        if supplied_sha and not hmac.compare_digest(computed_sha, supplied_sha):
            return _releases_error("sha256 does not match the uploaded file")

        async with state.session_factory() as session:
            existing = (
                await session.execute(
                    select(models.Release).where(
                        models.Release.version_code == version_code
                    )
                )
            ).scalar_one_or_none()
            if existing is not None:
                return _releases_error(
                    f"version_code {version_code} already exists — one "
                    "release per build number"
                )
            releases_dir = Path(state.settings.releases_dir)
            releases_dir.mkdir(parents=True, exist_ok=True)
            # Immutable per-row name (unique version_code → unique file): an
            # upload reusing a basename under another build number must never
            # overwrite bytes an existing row's sha256/size describe (D17).
            storage_name = _release_storage_name(version_code, safe_name)
            (releases_dir / storage_name).write_bytes(data)
            session.add(
                models.Release(
                    version_code=version_code,
                    version_name=version_name,
                    file=storage_name,
                    sha256=computed_sha,
                    size_bytes=len(data),
                )
            )
            await session.commit()
        return RedirectResponse("/admin/releases?result=uploaded", status_code=303)

    return router