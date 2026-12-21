"""Admin UI tests (Stage A4b).

Real temp-file SQLite, real OTP sign-in (capturing SMTP sender), real token
crypto, real CSRF derivation — the only injected boundaries are HTTP
(``httpx.MockTransport`` serving the recorded fixtures), the clock and the
SMTP sender. No live network; no mocks of our own logic.

Note on the clock: access-token ``exp`` is verified by pyjwt against **real**
wall-clock time, so the fixture's clock starts at real now (like
``test_auth``). The default-date test signs in first, then pins
``app.state.clock`` (read per request) to the fixture's Melbourne day, so the
empty-date path is deterministic instead of depending on the day the suite
runs. The failure path uses a fixed date with no recorded fixture.
"""

import hashlib
import json
import re
from datetime import datetime, timedelta, timezone
from pathlib import Path
from types import SimpleNamespace

import httpx
import jwt as pyjwt
import pytest
from sqlalchemy import select

from app import admin, auth, models, releases, scraper, sudoku, wordle
from app.main import create_app
from app.mailer import create_mailer

ADMIN_EMAIL = "admin@example.com"
SECRET = "test-jwt-secret-0123456789abcdef0123456789ab"  # >= 32 bytes (RFC 7518)
PUZZLE_DATE = "2026-12-09"
# A date with no recorded fixture: the MockTransport 404s it, so the scrape
# always fails — used by the failure-path test so it never depends on today.
UNAVAILABLE_DATE = "2020-01-02"
JPEG_BYTES = b"\xff\xd8\xff\xe0\x00\x10JFIF\xff\xd9"
APK_BYTES = b"PK\x03\x04fake-apk-payload-for-integrity-tests"
# Different bytes for the second build, so an accidental overwrite is visible.
SECOND_APK_BYTES = b"PK\x03\x04second-build-different-apk-payload"

FIXTURES = Path(__file__).parent / "fixtures"
_CODE_RE = re.compile(r"code is (\d{6})")
_CSRF_RE = re.compile(r'name="csrf_token" value="([0-9a-f]+)"')


def _mock_client() -> httpx.AsyncClient:
    """MockTransport client serving the recorded fixtures (test_api pattern).

    W1b: serves BOTH games for the fixture date — Connections (puzzle JSON +
    companion + artwork) and Wordle (svc JSON pinned to the fixture date +
    the recorded Wordle Review + its artwork). S2: Strands joins the daily
    job, so the Strands svc JSON (pinned to the fixture date) + the recorded
    Sidekick article + its artwork are served too. S1: Sudoku joins too —
    the recorded page with its print_date repinned to the fixture date.
    """
    from datetime import date as _date

    from app import sudoku
    from app.strands import scraper as strands_scraper
    from test_jobs_retry import sudoku_html_for

    puzzle_bytes = (FIXTURES / "connections-2026-12-09.json").read_bytes()
    companion_bytes = (FIXTURES / "companion-2026-12-09.html").read_bytes()
    review_bytes = (FIXTURES / "wordle-review-2001.html").read_bytes()
    sidekick_bytes = (FIXTURES / "strands-sidekick-1014.html").read_bytes()
    artwork_url = scraper.parse_companion(companion_bytes.decode("utf-8")).artwork_url
    wordle_artwork_url = wordle.parse_wordle_review(review_bytes.decode("utf-8")).artwork_url
    fixture_date = _date(2026, 12, 9)
    # The recorded Wordle fixture is for 2026-12-11; pin ``print_date`` to the
    # fixture date the manual trigger targets (solution stays "zilch" so the
    # review's spoiler cross-check passes).
    wordle_payload = json.dumps(
        {
            "id": 2383,
            "solution": "zilch",
            "print_date": fixture_date.isoformat(),
            "days_since_launch": 2001,
            "editor": "Sam",
        }
    ).encode("utf-8")
    # The recorded Strands fixture is for 2026-12-12; pin ``printDate`` the
    # same way (board + placeholder credits unchanged).
    strands_payload = json.loads(
        (FIXTURES / "strands-2026-12-12.json").read_text(encoding="utf-8")
    )
    strands_payload["printDate"] = fixture_date.isoformat()
    routes = {
        scraper.puzzle_url(fixture_date): (200, puzzle_bytes),
        scraper.companion_url(fixture_date, scraper.companion_number(fixture_date)): (
            200,
            companion_bytes,
        ),
        artwork_url: (200, JPEG_BYTES),
        wordle.wordle_puzzle_url(fixture_date): (200, wordle_payload),
        wordle.wordle_review_url(2001, fixture_date): (200, review_bytes),
        wordle_artwork_url: (200, JPEG_BYTES),
        strands_scraper.strands_puzzle_url(fixture_date): (
            200,
            json.dumps(strands_payload).encode("utf-8"),
        ),
        strands_scraper.sidekick_url(
            strands_scraper.puzzle_number(fixture_date), fixture_date
        ): (
            200,
            sidekick_bytes,
        ),
        # S1: Sudoku joins the daily job — the recorded page with every
        # difficulty's print_date repinned. Pinned to fixture_date − 1 (D−1,
        # the scheduled-scrape shape): it is accepted for the fixture-date
        # target (D) AND rejected for the no-fixture 2026-12-10 target, so
        # the failure-path tests stay deterministic.
        sudoku.sudoku_page_url(): (
            200,
            sudoku_html_for((fixture_date - timedelta(days=1)).isoformat()),
        ),
    }

    def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        # Sidekick artwork download: the recorded article's artwork URLs all
        # carry "strands-art" (S1 fixture rule).
        if "strands-art" in url:
            return httpx.Response(200, content=JPEG_BYTES)
        status, body = routes.get(url, (404, b"not found"))
        return httpx.Response(status, content=body)

    from app import http as http_module

    return http_module.make_client(transport=httpx.MockTransport(handler))


@pytest.fixture
async def admin_env(tmp_path, monkeypatch, make_settings):
    """App over a temp SQLite DB with the admin seams wired: clock based on
    real now (JWT exp is verified against real time), capturing SMTP sender,
    MockTransport client factory, temp images/releases dirs.

    ``scrape_retry_delays=(0,)`` keeps the manual-trigger *failure* path
    instant in tests (the success path never sleeps anyway).
    """
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'admin-test.db'}"
    monkeypatch.setenv("DATABASE_URL", db_url)
    images_dir = tmp_path / "images"
    releases_dir = tmp_path / "releases"
    sent: list[tuple[str, str, str, str]] = []

    def sender(from_addr: str, to: str, subject: str, text: str) -> None:
        sent.append((from_addr, to, subject, text))

    settings = make_settings(
        database_url=db_url,
        jwt_secret=SECRET,
        admin_email=ADMIN_EMAIL,
        images_dir=str(images_dir),
        releases_dir=str(releases_dir),
        scrape_retry_delays=(0,),
    )
    app = create_app(
        settings_factory=lambda: settings,
        client_factory=_mock_client,
        clock_factory=lambda: datetime.now(timezone.utc),
        mailer_factory=lambda s: create_mailer(s, sender=sender),
    )
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://testserver"
        ) as client:
            yield SimpleNamespace(
                client=client,
                sent=sent,
                state=app.state,
                app=app,
                settings=settings,
                images_dir=images_dir,
                releases_dir=releases_dir,
            )


async def _sign_in(env) -> str:
    """Bootstrap the admin via the real OTP flow; returns the access token.

    The client's cookie jar then holds ``wg_admin`` (set at verify), so
    subsequent requests authenticate as the browser would.
    """
    response = await env.client.post(
        "/v1/auth/otp/request", json={"email": ADMIN_EMAIL}
    )
    assert response.status_code == 204
    texts = [text for _, to, _, text in env.sent if to == ADMIN_EMAIL]
    assert texts, "no code email sent"
    code = _CODE_RE.search(texts[-1]).group(1)
    response = await env.client.post(
        "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": code}
    )
    assert response.status_code == 200
    return response.json()["access_token"]


def _csrf_for(env, access_token: str) -> str:
    """The CSRF token the server expects for this session (real derivation)."""
    claims = auth.verify_access_token(SECRET, access_token)
    assert claims is not None
    return admin.admin_csrf_token(SECRET, int(claims["sid"]))


async def _csrf_from_page(env, path: str) -> str:
    """Extract the CSRF token embedded in a rendered admin page."""
    response = await env.client.get(path)
    assert response.status_code == 200
    match = _CSRF_RE.search(response.text)
    assert match is not None, f"no csrf_token field on {path}"
    return match.group(1)


async def _scrape_fixture_into_db(env) -> None:
    """Scrape the recorded fixture into the app's real DB (MockTransport)."""
    from datetime import date as _date

    async with env.state.session_factory() as session:
        await scraper.scrape_date(
            session, _mock_client(), _date(2026, 12, 9), env.images_dir
        )


async def _scrape_wordle_fixture_into_db(env) -> None:
    """W1b: scrape the recorded Wordle fixture into the app's real DB."""
    from datetime import date as _date

    async with env.state.session_factory() as session:
        await wordle.scrape_wordle_date(
            session, _mock_client(), _date(2026, 12, 9), env.images_dir
        )


# --- sign-in page is public ----------------------------------------------------


async def test_sign_in_page_is_public(admin_env):
    response = await admin_env.client.get("/admin/sign-in")
    assert response.status_code == 200
    assert "text/html" in response.headers["content-type"]
    assert "Admin sign-in" in response.text
    # The page itself leaks no puzzle/scrape data.
    assert "1399" not in response.text


# --- unauthenticated access: redirect for GET, 401 for POST, no leak ------------


async def test_unauthenticated_admin_pages_redirect_to_sign_in(admin_env):
    # Data exists in the DB, so a leak would be visible.
    await _scrape_fixture_into_db(admin_env)
    for path in ("/admin", "/admin/puzzles", "/admin/releases",
                 "/admin/puzzles/2026-12-09"):
        response = await admin_env.client.get(path)
        assert response.status_code == 303, path
        assert response.headers["location"] == "/admin/sign-in", path
        # No data leaks through the redirect (body or otherwise).
        assert "1399" not in response.text, path
        assert "GLANCE" not in response.text, path


async def test_unauthenticated_admin_pages_head_redirects_with_no_body(admin_env):
    """HEAD on the protected pages must 303 to sign-in, not 405.

    FastAPI's ``APIRoute`` does not register HEAD for a GET route (plain
    Starlette ``Route`` does), so the routes are registered for GET *and*
    HEAD explicitly; a HEAD response carries no body.
    """
    await _scrape_fixture_into_db(admin_env)
    for path in ("/admin", "/admin/puzzles", "/admin/releases",
                 "/admin/puzzles/2026-12-09"):
        response = await admin_env.client.head(path)
        assert response.status_code == 303, path
        assert response.headers["location"] == "/admin/sign-in", path
        assert response.content == b"", path
        assert "1399" not in response.text, path


async def test_authenticated_head_has_status_and_headers_but_no_body(admin_env):
    await _sign_in(admin_env)
    get_response = await admin_env.client.get("/admin")
    head_response = await admin_env.client.head("/admin")
    assert head_response.status_code == 200
    assert head_response.content == b""
    assert head_response.headers["content-type"] == (
        get_response.headers["content-type"]
    )
    # Same entity: content-length still describes the GET representation.
    assert head_response.headers["content-length"] == str(
        len(get_response.content)
    )


async def test_unauthenticated_admin_posts_rejected(admin_env):
    response = await admin_env.client.post("/admin/scrape", data={})
    assert response.status_code == 401
    response = await admin_env.client.post("/admin/releases", data={})
    assert response.status_code == 401


# --- wg_admin cookie attributes (set at OTP verify) -----------------------------


async def test_otp_verify_sets_wg_admin_cookie_attributes(admin_env):
    await admin_env.client.post(
        "/v1/auth/otp/request", json={"email": ADMIN_EMAIL}
    )
    texts = [text for _, to, _, text in admin_env.sent if to == ADMIN_EMAIL]
    code = _CODE_RE.search(texts[-1]).group(1)
    response = await admin_env.client.post(
        "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": code}
    )
    assert response.status_code == 200
    cookies = response.headers.get_list("set-cookie")
    admin_cookie = next(c for c in cookies if c.lower().startswith("wg_admin="))
    lowered = admin_cookie.lower()
    assert "httponly" in lowered
    assert "samesite=strict" in lowered
    assert "path=/admin" in lowered
    # D33: the cookie lasts the whole 30-day session, and carries its own
    # token for the same session (the JSON bearer token stays 15 minutes).
    assert f"max-age={auth.SESSION_TTL_SECONDS}" in lowered
    assert auth.SESSION_TTL_SECONDS == 30 * 24 * 60 * 60
    cookie_token = admin_cookie.split(";", 1)[0].split("=", 1)[1]
    cookie_claims = auth.verify_access_token(SECRET, cookie_token)
    bearer_claims = auth.verify_access_token(SECRET, response.json()["access_token"])
    assert cookie_claims["sid"] == bearer_claims["sid"]
    assert cookie_claims["exp"] - cookie_claims["iat"] == auth.SESSION_TTL_SECONDS
    assert bearer_claims["exp"] - bearer_claims["iat"] == auth.ACCESS_TOKEN_TTL_SECONDS


# --- D33: one sign-in lasts 30 days --------------------------------------------


def _shift_clock(env, **delta) -> None:
    start = datetime.now(timezone.utc)
    env.state.clock = lambda: start + timedelta(**delta)


async def test_browser_stays_signed_in_for_29_days(admin_env):
    await _sign_in(admin_env)
    # Well past the old 15-minute token, still inside the month.
    for later in (timedelta(hours=1), timedelta(days=7), timedelta(days=29, hours=23)):
        _shift_clock(admin_env, seconds=later.total_seconds())
        response = await admin_env.client.get("/admin")
        assert response.status_code == 200, later
        assert "Dashboard" in response.text


async def test_browser_must_sign_in_again_after_30_days(admin_env):
    await _sign_in(admin_env)
    _shift_clock(admin_env, days=30, seconds=1)
    response = await admin_env.client.get("/admin")
    assert response.status_code == 303
    assert response.headers["location"] == admin.SIGN_IN_PATH
    response = await admin_env.client.post("/admin/scrape", data={})
    assert response.status_code == 401


async def test_sign_out_ends_the_session_at_once(admin_env):
    token = await _sign_in(admin_env)
    response = await admin_env.client.get("/admin")
    assert "/admin/sign-out" in response.text
    # Without CSRF the sign-out is refused like every admin POST.
    response = await admin_env.client.post("/admin/sign-out", data={})
    assert response.status_code == 403

    cookie_token = admin_env.client.cookies.get("wg_admin")
    response = await admin_env.client.post(
        "/admin/sign-out", data={"csrf_token": _csrf_for(admin_env, token)}
    )
    assert response.status_code == 303
    assert response.headers["location"] == admin.SIGN_IN_PATH
    assert admin_env.client.cookies.get("wg_admin") is None
    # The old cookie token is dead server-side too (session revoked).
    response = await admin_env.client.get("/admin", headers={"Cookie": f"wg_admin={cookie_token}"})
    assert response.status_code == 303


# --- guard accepts the browser cookie and Bearer alike --------------------------


async def test_dashboard_accessible_via_cookie_after_sign_in(admin_env):
    await _sign_in(admin_env)
    response = await admin_env.client.get("/admin")
    assert response.status_code == 200
    assert "Dashboard" in response.text


async def test_dashboard_accessible_via_bearer(admin_env):
    token = await _sign_in(admin_env)
    response = await admin_env.client.get(
        "/admin", headers={"Authorization": f"Bearer {token}"}
    )
    assert response.status_code == 200
    assert "Dashboard" in response.text


async def test_revoked_session_cookie_is_rejected(admin_env):
    token = await _sign_in(admin_env)
    # Logout revokes the session (real A4 behaviour) …
    response = await admin_env.client.post(
        "/v1/auth/logout", headers={"Authorization": f"Bearer {token}"}
    )
    assert response.status_code == 204
    # … so the browser cookie no longer authenticates.
    response = await admin_env.client.get("/admin")
    assert response.status_code == 303
    assert response.headers["location"] == "/admin/sign-in"


async def test_forged_and_expired_cookie_tokens_are_rejected(admin_env):
    forged = pyjwt.encode(
        {"sub": "1", "sid": "1", "iat": 0, "exp": 9999999999},
        "wrong-secret-0123456789abcdef0123456789",
        algorithm="HS256",
    )
    response = await admin_env.client.get(
        "/admin", headers={"Cookie": f"wg_admin={forged}"}
    )
    assert response.status_code == 303

    past = int((datetime.now(timezone.utc) - timedelta(hours=1)).timestamp())
    expired = pyjwt.encode(
        {"sub": "1", "sid": "1", "iat": past - 60, "exp": past},
        SECRET,
        algorithm="HS256",
    )
    response = await admin_env.client.get(
        "/admin", headers={"Cookie": f"wg_admin={expired}"}
    )
    assert response.status_code == 303
    assert response.headers["location"] == "/admin/sign-in"


# --- dashboard: empty state, then latest run after a mocked scrape --------------


async def test_dashboard_empty_state_before_any_scrape(admin_env):
    await _sign_in(admin_env)
    response = await admin_env.client.get("/admin")
    assert response.status_code == 200
    assert "Nothing scraped yet" in response.text
    # The manual trigger form is offered, with a CSRF field.
    assert 'action="/admin/scrape"' in response.text
    assert _CSRF_RE.search(response.text) is not None


async def test_manual_trigger_scrapes_fixture_and_writes_scrape_run(admin_env):
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin")
    response = await admin_env.client.post(
        "/admin/scrape", data={"csrf_token": csrf, "date": PUZZLE_DATE}
    )
    assert response.status_code == 303
    # W1b/S2/S1: success only when NO game failed — all four fixture sets are
    # served (Connections + Wordle + Strands + Sudoku), so all games succeed.
    assert response.headers["location"] == f"/admin?result=success&date={PUZZLE_DATE}"

    # A ScrapeRun row PER GAME was written (real DB), and both puzzles
    # persisted.
    async with admin_env.state.session_factory() as session:
        runs = (
            await session.execute(select(models.ScrapeRun))
        ).scalars().all()
        puzzle = (
            await session.execute(select(models.Puzzle))
        ).scalar_one_or_none()
        wordle_row = (
            await session.execute(select(models.WordlePuzzle))
        ).scalar_one_or_none()
    by_game = {run.game: run for run in runs}
    assert set(by_game) == {"connections", "wordle", "strands", "sudoku"}
    for game in ("connections", "wordle", "strands", "sudoku"):
        run = by_game[game]
        assert run.status == "success"
        assert run.attempts == 1
        assert run.puzzle_date == PUZZLE_DATE
        assert run.error is None
    assert puzzle is not None
    assert puzzle.source_id == 1399
    assert wordle_row is not None
    assert wordle_row.solution == "ZILCH"
    assert wordle_row.puzzle_number == 2001
    # S2: the Strands scrape persisted too (real DB).
    async with admin_env.state.session_factory() as session:
        strands_row = (
            await session.execute(select(models.StrandsPuzzle))
        ).scalar_one_or_none()
        # S1: all three Sudoku difficulties persisted (real DB).
        sudoku_rows = (
            await session.execute(select(models.SudokuPuzzle))
        ).scalars().all()
    assert strands_row is not None
    assert strands_row.puzzle_date == PUZZLE_DATE
    assert strands_row.source == "scraped"
    assert {row.difficulty for row in sudoku_rows} == set(sudoku.DIFFICULTIES)
    assert all(row.puzzle_date == PUZZLE_DATE for row in sudoku_rows)

    # The dashboard now shows the per-game runs + puzzle summaries.
    response = await admin_env.client.get("/admin")
    assert response.status_code == 200
    assert "success" in response.text
    assert PUZZLE_DATE in response.text
    assert "1399" in response.text
    # Latest puzzle summary shows the category count (4).
    assert ">4</td>" in response.text
    # W1b/S2 review N2: per-game run rows for ALL THREE games (the runs table
    # iterates ``jobs.GAMES``) + the Wordle summary (solution omitted).
    assert "<th>connections</th>" in response.text
    assert "<th>wordle</th>" in response.text
    assert "<th>strands</th>" in response.text
    assert ">2001</td>" in response.text
    assert "ZILCH" not in response.text


async def test_dashboard_shows_strands_run_row_not_empty_state(admin_env):
    """S2 review N2: the runs table covers EVERY game in ``jobs.GAMES``. A
    strands-only run — e.g. a strands-only failure on a fresh DB — must show a
    strands row, not the "Nothing scraped yet" empty state, so the manual
    trigger's "see the latest run below" banner always has a row to point at.
    Games without a run yet still get their row."""
    await _sign_in(admin_env)
    now = datetime.now(timezone.utc)
    async with admin_env.state.session_factory() as session:
        session.add(
            models.ScrapeRun(
                puzzle_date=PUZZLE_DATE, game="strands", status="failed",
                attempts=5, started_at=now, finished_at=now,
                error="strands fetch failed: HTTP 404",
            )
        )
        await session.commit()
    response = await admin_env.client.get("/admin")
    assert response.status_code == 200
    assert "Nothing scraped yet" not in response.text
    assert "<th>strands</th>" in response.text
    assert "HTTP 404" in response.text
    assert "<th>connections</th>" in response.text
    assert "<th>wordle</th>" in response.text
    assert "no run yet" in response.text  # the other two games get their row


async def test_manual_trigger_default_date_is_puzzle_day(admin_env):
    """No date field → the scrape targets ``puzzle_day(clock, tz, scrape_hour)``.

    D35 (W1b cycle 3 class fix): the puzzle day starts at the scrape hour, not
    at midnight, so the default target is resolved through ``puzzle_day`` —
    never ``melbourne_today`` (which flips at midnight and would scrape the
    wrong day between 00:00 and the roll). The clock seam is pinned (after
    sign-in — JWT ``exp`` is verified against real wall-clock time) to an
    instant whose puzzle day is the recorded fixture date, so the empty-date
    path is fully deterministic: it succeeds against the fixture instead of
    depending on what day the suite runs.
    """
    await _sign_in(admin_env)
    fixed = datetime(2026, 12, 9, 0, 0, tzinfo=timezone.utc)  # 11:00 AEDT
    admin_env.state.clock = lambda: fixed
    assert (
        scraper.puzzle_day(
            lambda: fixed,
            admin_env.settings.puzzle_timezone,
            admin_env.settings.scrape_hour,
        ).isoformat()
        == PUZZLE_DATE
    )

    csrf = await _csrf_from_page(admin_env, "/admin")
    response = await admin_env.client.post(
        "/admin/scrape", data={"csrf_token": csrf}
    )
    assert response.status_code == 303
    assert response.headers["location"] == f"/admin?result=success&date={PUZZLE_DATE}"

    async with admin_env.state.session_factory() as session:
        runs = (await session.execute(select(models.ScrapeRun))).scalars().all()
    # W1b/S2/S1: all four games ran for the puzzle-day target.
    assert {run.game for run in runs} == {"connections", "wordle", "strands", "sudoku"}
    for run in runs:
        assert run.puzzle_date == PUZZLE_DATE
        assert run.status == "success"


async def test_manual_trigger_default_date_before_roll_targets_previous_day(admin_env):
    """Class test (D35 roll boundary): 02:59 Melbourne → YESTERDAY's puzzle day.

    Melbourne 2026-12-10 02:59 AEDT == 2026-12-09 15:59 UTC: the *calendar*
    date has already flipped to 2026-12-10, but the active puzzle day is
    still 2026-12-09 — the recorded fixture date. The manual trigger's
    default target must be the puzzle day, so the scrape succeeds against
    the fixture. Under the old ``melbourne_today`` default this window would
    target 2026-12-10 (no fixture) and fail — this test pins the fix.
    """
    await _sign_in(admin_env)
    fixed = datetime(2026, 12, 9, 15, 59, tzinfo=timezone.utc)  # 02:59 AEDT Dec 10
    admin_env.state.clock = lambda: fixed
    # The calendar date has flipped; the puzzle day has NOT (roll hour 3).
    assert (
        scraper.melbourne_today(lambda: fixed, admin_env.settings.puzzle_timezone).isoformat()
        == "2026-12-10"
    )
    assert (
        scraper.puzzle_day(
            lambda: fixed,
            admin_env.settings.puzzle_timezone,
            admin_env.settings.scrape_hour,
        ).isoformat()
        == PUZZLE_DATE
    )

    csrf = await _csrf_from_page(admin_env, "/admin")
    response = await admin_env.client.post("/admin/scrape", data={"csrf_token": csrf})
    assert response.status_code == 303
    assert response.headers["location"] == f"/admin?result=success&date={PUZZLE_DATE}"

    # The ScrapeRun rows (real DB) and all puzzles carry the PUZZLE day.
    async with admin_env.state.session_factory() as session:
        runs = (await session.execute(select(models.ScrapeRun))).scalars().all()
        puzzle = (await session.execute(select(models.Puzzle))).scalar_one_or_none()
        wordle_row = (await session.execute(select(models.WordlePuzzle))).scalar_one_or_none()
    assert {run.game for run in runs} == {"connections", "wordle", "strands", "sudoku"}
    for run in runs:
        assert run.puzzle_date == PUZZLE_DATE
        assert run.status == "success"
    assert puzzle is not None
    assert puzzle.print_date == PUZZLE_DATE
    assert wordle_row is not None
    assert wordle_row.print_date == PUZZLE_DATE


async def test_manual_trigger_default_date_at_roll_targets_new_day(admin_env):
    """Class test (D35 roll boundary): 03:00 Melbourne → the NEW puzzle day.

    Melbourne 2026-12-10 03:00 AEDT == 2026-12-09 16:00 UTC: the roll has
    happened, so the default target advances to 2026-12-10. No fixture
    exists for that date, so the trigger must fail *for 2026-12-10* — the
    redirect and the per-game ScrapeRun rows record the rolled-over target,
    proving the resolution follows ``puzzle_day`` through the roll.
    """
    await _sign_in(admin_env)
    fixed = datetime(2026, 12, 9, 16, 0, tzinfo=timezone.utc)  # 03:00 AEDT Dec 10
    admin_env.state.clock = lambda: fixed
    # At the roll the puzzle day and the calendar date coincide.
    assert (
        scraper.puzzle_day(
            lambda: fixed,
            admin_env.settings.puzzle_timezone,
            admin_env.settings.scrape_hour,
        ).isoformat()
        == "2026-12-10"
    )
    assert (
        scraper.melbourne_today(lambda: fixed, admin_env.settings.puzzle_timezone).isoformat()
        == "2026-12-10"
    )

    csrf = await _csrf_from_page(admin_env, "/admin")
    response = await admin_env.client.post("/admin/scrape", data={"csrf_token": csrf})
    assert response.status_code == 303
    assert response.headers["location"] == "/admin?result=failed&date=2026-12-10"

    async with admin_env.state.session_factory() as session:
        runs = (await session.execute(select(models.ScrapeRun))).scalars().all()
    # W1b/S2/S1: ALL games were attempted for the rolled-over target.
    by_game = {run.game: run for run in runs}
    assert set(by_game) == {"connections", "wordle", "strands", "sudoku"}
    for run in runs:
        assert run.puzzle_date == "2026-12-10"
        assert run.status == "failed"


async def test_manual_trigger_failure_records_failed_run_and_redirect(admin_env):
    """A fixed date with no recorded fixture fails deterministically.

    Asserts the whole failure path — the redirect carries ``result=failed``,
    a ``ScrapeRun`` row PER GAME records ``status="failed"`` with every
    attempt and the last error text (W1b) — with no dependence on today's
    date.
    """
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin")
    response = await admin_env.client.post(
        "/admin/scrape", data={"csrf_token": csrf, "date": UNAVAILABLE_DATE}
    )
    assert response.status_code == 303
    assert response.headers["location"] == (
        f"/admin?result=failed&date={UNAVAILABLE_DATE}"
    )

    async with admin_env.state.session_factory() as session:
        runs = (await session.execute(select(models.ScrapeRun))).scalars().all()
    # W1b/S2/S1: ALL games were attempted and all failed for the unavailable
    # date (Sudoku's dateless page serves the recorded print_date, which is
    # neither D nor D−1 for 2020-01-02 — a retryable mismatch).
    by_game = {run.game: run for run in runs}
    assert set(by_game) == {"connections", "wordle", "strands", "sudoku"}
    assert by_game["connections"].puzzle_date == UNAVAILABLE_DATE
    assert by_game["connections"].status == "failed"
    # Every configured attempt was made (retry delays are pinned to 0).
    assert by_game["connections"].attempts == admin_env.settings.scrape_max_attempts
    assert by_game["connections"].error
    assert "puzzle fetch failed" in by_game["connections"].error
    assert by_game["wordle"].puzzle_date == UNAVAILABLE_DATE
    assert by_game["wordle"].status == "failed"
    assert by_game["wordle"].attempts == admin_env.settings.scrape_max_attempts
    assert by_game["wordle"].error
    assert "wordle fetch failed" in by_game["wordle"].error
    # S2: strands failed the same way. Review N1: the fallback now imports the
    # seed bank ITSELF before generating, so a fresh DB gets a generated
    # fallback board for the failed day (the seed file ships with the server)
    # — "no puzzle" is only reported when the bank genuinely has no ready
    # themes.
    assert by_game["strands"].puzzle_date == UNAVAILABLE_DATE
    assert by_game["strands"].status == "failed"
    assert by_game["strands"].attempts == admin_env.settings.scrape_max_attempts
    assert by_game["strands"].error
    assert "strands fetch failed" in by_game["strands"].error
    # S1: sudoku failed the same way — its dateless page serves the recorded
    # print_date, which is neither D nor D−1 for 2020-01-02 (retryable).
    assert by_game["sudoku"].puzzle_date == UNAVAILABLE_DATE
    assert by_game["sudoku"].status == "failed"
    assert by_game["sudoku"].attempts == admin_env.settings.scrape_max_attempts
    assert by_game["sudoku"].error
    assert "print_date mismatch" in by_game["sudoku"].error
    async with admin_env.state.session_factory() as session:
        strands_row = (
            await session.execute(select(models.StrandsPuzzle).where(
                models.StrandsPuzzle.puzzle_date == UNAVAILABLE_DATE))
        ).scalar_one_or_none()
    assert strands_row is not None
    assert strands_row.source == "generated"

    # The dashboard's failure outcome is what the redirect points at.
    response = await admin_env.client.get(
        f"/admin?result=failed&date={UNAVAILABLE_DATE}"
    )
    assert response.status_code == 200
    assert "failed" in response.text
    assert UNAVAILABLE_DATE in response.text


async def test_manual_trigger_invalid_date_rejected(admin_env):
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin")
    response = await admin_env.client.post(
        "/admin/scrape", data={"csrf_token": csrf, "date": "not-a-date"}
    )
    assert response.status_code == 303
    assert response.headers["location"].startswith("/admin?error=")
    async with admin_env.state.session_factory() as session:
        runs = (await session.execute(select(models.ScrapeRun))).scalars().all()
    assert runs == []  # no run was attempted


# --- puzzle browser --------------------------------------------------------------


async def test_puzzle_browser_list_shows_fixture_data(admin_env):
    await _scrape_fixture_into_db(admin_env)
    await _sign_in(admin_env)
    response = await admin_env.client.get("/admin/puzzles")
    assert response.status_code == 200
    assert PUZZLE_DATE in response.text
    assert "1399" in response.text
    assert ">4</td>" in response.text  # category count
    assert f'/admin/puzzles/{PUZZLE_DATE}' in response.text  # detail link


async def test_puzzle_browser_shows_minimal_wordle_list(admin_env):
    """W1b: the puzzle browser gains a minimal Wordle view (dates + puzzle
    numbers + editor); the Connections browser is unchanged and the Wordle
    solution is never rendered (spoiler safety)."""
    await _scrape_fixture_into_db(admin_env)
    await _scrape_wordle_fixture_into_db(admin_env)
    await _sign_in(admin_env)
    response = await admin_env.client.get("/admin/puzzles")
    assert response.status_code == 200
    # Connections section unchanged.
    assert PUZZLE_DATE in response.text
    assert "1399" in response.text
    assert f'/admin/puzzles/{PUZZLE_DATE}' in response.text
    # Wordle section.
    assert "<h2>Wordle</h2>" in response.text
    assert ">2001</td>" in response.text
    assert "ZILCH" not in response.text


async def test_puzzle_browser_wordle_empty_state(admin_env):
    """No Wordle puzzles yet: the Connections browser still works and the
    Wordle section says so."""
    await _scrape_fixture_into_db(admin_env)
    await _sign_in(admin_env)
    response = await admin_env.client.get("/admin/puzzles")
    assert response.status_code == 200
    assert "1399" in response.text
    assert "No Wordle puzzles yet." in response.text


async def test_puzzle_browser_detail_shows_words_colours_and_hints(admin_env):
    await _scrape_fixture_into_db(admin_env)
    await _sign_in(admin_env)
    response = await admin_env.client.get(f"/admin/puzzles/{PUZZLE_DATE}")
    assert response.status_code == 200
    # The source's exact hint words (D11) at colour indices 0=Yellow…3=Purple (D5).
    for hint in ("GLANCE", "REGULATOR", "SCALES", "STRING"):
        assert hint in response.text
    for colour in ("Yellow", "Green", "Blue", "Purple"):
        assert colour in response.text
    # Category titles from the recorded fixture.
    assert "SCUBA GEAR" in response.text
    assert "1399" in response.text


async def test_puzzle_browser_missing_and_malformed_dates(admin_env):
    await _scrape_fixture_into_db(admin_env)
    await _sign_in(admin_env)
    response = await admin_env.client.get("/admin/puzzles/2026-12-10")
    assert response.status_code == 404
    response = await admin_env.client.get("/admin/puzzles/nope")
    assert response.status_code == 422


# --- release upload ----------------------------------------------------------------


async def _upload_release(env, *, filename, version_code="1", version_name="1.0",
                          sha256=None, csrf=None, content=APK_BYTES):
    files = {"file": (filename, content, "application/vnd.android.package-archive")}
    form: dict[str, str] = {"version_code": version_code, "version_name": version_name}
    if sha256 is not None:
        form["sha256"] = sha256
    if csrf is not None:
        form["csrf_token"] = csrf
    return await env.client.post("/admin/releases", data=form, files=files)


def _published(env):
    """The release the public endpoints see (``wordgames.json``), or None."""
    return releases.read_release(env.releases_dir)


def _apks(env) -> list[str]:
    if not env.releases_dir.exists():
        return []
    return sorted(p.name for p in env.releases_dir.glob("*.apk"))


async def test_release_upload_publishes_single_apk(admin_env):
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    response = await _upload_release(admin_env, filename="app-release.apk", csrf=csrf)
    assert response.status_code == 303
    assert response.headers["location"] == "/admin/releases?result=uploaded"

    # sha256 + size computed server-side; stored under its build number.
    expected_sha = hashlib.sha256(APK_BYTES).hexdigest()
    release = _published(admin_env)
    assert release is not None
    assert (release.version_code, release.version_name) == (1, "1.0")
    assert release.file == "wordgames-1.apk"
    assert release.sha256 == expected_sha
    assert release.size_bytes == len(APK_BYTES)
    assert (admin_env.releases_dir / release.file).read_bytes() == APK_BYTES

    # The releases page shows it…
    response = await admin_env.client.get("/admin/releases")
    assert response.status_code == 200
    assert "wordgames-1.apk" in response.text
    assert expected_sha in response.text
    # …and the public endpoints serve it.
    response = await admin_env.client.get("/api/app/version")
    assert response.json()["sha256"] == expected_sha
    response = await admin_env.client.get("/download/apk")
    assert response.content == APK_BYTES


async def test_release_upload_replaces_previous_apk(admin_env):
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    await _upload_release(admin_env, filename="a.apk", version_code="4",
                          version_name="1.4", csrf=csrf, content=APK_BYTES)
    response = await _upload_release(admin_env, filename="a.apk", version_code="5",
                                     version_name="1.5", csrf=csrf,
                                     content=SECOND_APK_BYTES)
    assert response.headers["location"] == "/admin/releases?result=uploaded"
    assert _apks(admin_env) == ["wordgames-5.apk"]
    release = _published(admin_env)
    assert release.version_code == 5
    assert release.sha256 == hashlib.sha256(SECOND_APK_BYTES).hexdigest()
    response = await admin_env.client.get("/releases/wordgames-5.apk")
    assert response.content == SECOND_APK_BYTES
    assert (await admin_env.client.get("/releases/wordgames-4.apk")).status_code == 404


async def test_release_upload_same_version_code_republishes(admin_env):
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    await _upload_release(admin_env, filename="a.apk", version_code="2", csrf=csrf)
    response = await _upload_release(admin_env, filename="a.apk", version_code="2",
                                     version_name="1.0.1", csrf=csrf,
                                     content=SECOND_APK_BYTES)
    assert response.headers["location"] == "/admin/releases?result=uploaded"
    assert _apks(admin_env) == ["wordgames-2.apk"]
    release = _published(admin_env)
    assert release.version_name == "1.0.1"
    assert release.sha256 == hashlib.sha256(SECOND_APK_BYTES).hexdigest()


async def test_release_upload_lower_version_code_rejected(admin_env):
    """Installed apps only update to a higher versionCode, so a downgrade would
    strand them: rejected, and the published release is untouched."""
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    await _upload_release(admin_env, filename="a.apk", version_code="3", csrf=csrf)
    response = await _upload_release(admin_env, filename="a.apk", version_code="2",
                                     csrf=csrf, content=SECOND_APK_BYTES)
    assert response.headers["location"].startswith("/admin/releases?error=")
    assert _apks(admin_env) == ["wordgames-3.apk"]
    assert _published(admin_env).sha256 == hashlib.sha256(APK_BYTES).hexdigest()


async def test_release_upload_supplied_sha256_mismatch_rejected(admin_env):
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    response = await _upload_release(
        admin_env, filename="wordgames-1.0.apk", csrf=csrf, sha256="0" * 64
    )
    assert response.status_code == 303
    assert response.headers["location"].startswith("/admin/releases?error=")
    assert _published(admin_env) is None
    assert not admin_env.releases_dir.exists() or list(
        admin_env.releases_dir.iterdir()
    ) == []

    # The *correct* sha256 is accepted.
    response = await _upload_release(
        admin_env,
        filename="wordgames-1.0.apk",
        csrf=csrf,
        sha256=hashlib.sha256(APK_BYTES).hexdigest(),
    )
    assert response.status_code == 303
    assert _published(admin_env) is not None
    assert _apks(admin_env) == ["wordgames-1.apk"]


@pytest.mark.parametrize(
    "filename",
    [
        "../evil.apk",          # traversal
        "..\\evil.apk",         # traversal (windows separator)
        "/tmp/evil.apk",        # absolute (posix)
        "sub/dir/evil.apk",     # nested path
        "wordgames.exe",        # not an APK
        "evil",                 # no extension
        "",                     # empty (parses as a plain field, not a file)
    ],
)
async def test_release_upload_unsafe_filenames_rejected(admin_env, filename):
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    response = await _upload_release(admin_env, filename=filename, csrf=csrf)
    assert response.status_code == 303, filename
    assert response.headers["location"].startswith("/admin/releases?error="), filename
    assert _published(admin_env) is None, filename
    # Nothing was written anywhere — inside or outside the releases dir.
    if admin_env.releases_dir.exists():
        assert list(admin_env.releases_dir.iterdir()) == [], filename
    assert not (admin_env.releases_dir.parent / "evil.apk").exists()
    assert not (admin_env.releases_dir.parent / "evil").exists()


def test_safe_release_filename_rejects_raw_windows_paths():
    """Unit check on the sanitizer itself: the raw forms are rejected even
    though ``python-multipart`` usually reduces drive-letter paths to a
    basename before the handler ever sees them (see the HTTP test below)."""
    assert admin._safe_release_filename("C:\\evil.apk") is None
    assert admin._safe_release_filename("..\\..\\windows\\evil.apk") is None
    assert admin._safe_release_filename("/etc/evil.apk") is None
    assert admin._safe_release_filename("wordgames-1.0.apk") == "wordgames-1.0.apk"


async def test_release_upload_windows_drive_filename_is_neutralised(admin_env):
    """``python-multipart`` normalises ``C:\\evil.apk`` to the basename
    ``evil.apk`` during parsing, so it passes the check; the uploaded name is
    never used for storage anyway (always ``wordgames-<code>.apk``)."""
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    response = await _upload_release(admin_env, filename="C:\\evil.apk", csrf=csrf)
    assert response.status_code == 303
    assert response.headers["location"] == "/admin/releases?result=uploaded"
    assert _apks(admin_env) == ["wordgames-1.apk"]
    assert not (admin_env.releases_dir.parent / "evil.apk").exists()


# --- CSRF on every admin POST ------------------------------------------------------


async def test_scrape_post_without_csrf_rejected(admin_env):
    await _sign_in(admin_env)
    response = await admin_env.client.post(
        "/admin/scrape", data={"date": PUZZLE_DATE}
    )
    assert response.status_code == 403
    response = await admin_env.client.post(
        "/admin/scrape", data={"csrf_token": "f" * 64, "date": PUZZLE_DATE}
    )
    assert response.status_code == 403
    async with admin_env.state.session_factory() as session:
        runs = (await session.execute(select(models.ScrapeRun))).scalars().all()
    assert runs == []


async def test_release_post_without_csrf_rejected(admin_env):
    await _sign_in(admin_env)
    response = await _upload_release(admin_env, filename="wordgames-1.0.apk")
    assert response.status_code == 403
    assert _published(admin_env) is None