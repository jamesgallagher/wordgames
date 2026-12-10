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
import re
from datetime import datetime, timedelta, timezone
from pathlib import Path
from types import SimpleNamespace

import httpx
import jwt as pyjwt
import pytest
from sqlalchemy import select

from app import admin, auth, models, scraper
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
    """MockTransport client serving the recorded fixtures (test_api pattern)."""
    from datetime import date as _date

    puzzle_bytes = (FIXTURES / "connections-2026-12-09.json").read_bytes()
    companion_bytes = (FIXTURES / "companion-2026-12-09.html").read_bytes()
    artwork_url = scraper.parse_companion(companion_bytes.decode("utf-8")).artwork_url
    fixture_date = _date(2026, 12, 9)
    routes = {
        scraper.puzzle_url(fixture_date): (200, puzzle_bytes),
        scraper.companion_url(fixture_date, scraper.companion_number(fixture_date)): (
            200,
            companion_bytes,
        ),
        artwork_url: (200, JPEG_BYTES),
    }

    def handler(request: httpx.Request) -> httpx.Response:
        status, body = routes.get(str(request.url), (404, b"not found"))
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
    # The cookie carries the access token and dies with it (15 min TTL).
    assert response.json()["access_token"] in admin_cookie
    assert f"max-age={auth.ACCESS_TOKEN_TTL_SECONDS}" in lowered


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
    assert response.headers["location"] == f"/admin?result=success&date={PUZZLE_DATE}"

    # A ScrapeRun row was written (real DB), and the puzzle persisted.
    async with admin_env.state.session_factory() as session:
        run = (
            await session.execute(
                select(models.ScrapeRun).order_by(models.ScrapeRun.id.desc())
            )
        ).scalars().first()
        puzzle = (
            await session.execute(select(models.Puzzle))
        ).scalar_one_or_none()
    assert run is not None
    assert run.status == "success"
    assert run.attempts == 1
    assert run.puzzle_date == PUZZLE_DATE
    assert run.error is None
    assert puzzle is not None
    assert puzzle.nyt_id == 1399

    # The dashboard now shows the run + puzzle summary.
    response = await admin_env.client.get("/admin")
    assert response.status_code == 200
    assert "success" in response.text
    assert PUZZLE_DATE in response.text
    assert "1399" in response.text
    # Latest puzzle summary shows the category count (4).
    assert ">4</td>" in response.text


async def test_manual_trigger_default_date_is_melbourne_today(admin_env):
    """No date field → the scrape targets ``melbourne_today(clock)``.

    The clock seam is pinned (after sign-in — JWT ``exp`` is verified against
    real wall-clock time) to an instant whose Melbourne date is the recorded
    fixture date, so the empty-date path is fully deterministic: it succeeds
    against the fixture instead of depending on what day the suite runs.
    """
    await _sign_in(admin_env)
    fixed = datetime(2026, 12, 9, 0, 0, tzinfo=timezone.utc)  # 11:00 AEDT
    admin_env.state.clock = lambda: fixed
    assert (
        scraper.melbourne_today(
            lambda: fixed, admin_env.settings.puzzle_timezone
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
        run = (
            await session.execute(
                select(models.ScrapeRun).order_by(models.ScrapeRun.id.desc())
            )
        ).scalars().first()
    assert run is not None
    assert run.puzzle_date == PUZZLE_DATE
    assert run.status == "success"


async def test_manual_trigger_failure_records_failed_run_and_redirect(admin_env):
    """A fixed date with no recorded fixture fails deterministically.

    Asserts the whole failure path — the redirect carries ``result=failed``,
    the ScrapeRun row records ``status="failed"`` with every attempt and the
    last error text — with no dependence on today's date.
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
        run = (
            await session.execute(
                select(models.ScrapeRun).order_by(models.ScrapeRun.id.desc())
            )
        ).scalars().first()
    assert run is not None
    assert run.puzzle_date == UNAVAILABLE_DATE
    assert run.status == "failed"
    # Every configured attempt was made (retry delays are pinned to 0).
    assert run.attempts == admin_env.settings.scrape_max_attempts
    assert run.error
    assert "puzzle fetch failed" in run.error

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


async def test_puzzle_browser_detail_shows_words_colours_and_hints(admin_env):
    await _scrape_fixture_into_db(admin_env)
    await _sign_in(admin_env)
    response = await admin_env.client.get(f"/admin/puzzles/{PUZZLE_DATE}")
    assert response.status_code == 200
    # NYT's exact hint words (D11) at colour indices 0=Yellow…3=Purple (D5).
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


async def _release_count(env) -> int:
    async with env.state.session_factory() as session:
        return len((await session.execute(select(models.Release))).scalars().all())


async def test_release_upload_valid_creates_row_and_file(admin_env):
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    response = await _upload_release(admin_env, filename="wordgames-1.0.apk", csrf=csrf)
    assert response.status_code == 303
    assert response.headers["location"] == "/admin/releases?result=uploaded"

    # sha256 + size computed server-side from the uploaded bytes.
    expected_sha = hashlib.sha256(APK_BYTES).hexdigest()
    async with admin_env.state.session_factory() as session:
        release = (await session.execute(select(models.Release))).scalar_one()
    assert release.version_code == 1
    assert release.version_name == "1.0"
    # Immutable per-row storage name: {version_code}_{basename}.
    assert release.file == "1_wordgames-1.0.apk"
    assert release.sha256 == expected_sha
    assert release.size_bytes == len(APK_BYTES)

    # The file itself lives in RELEASES_DIR with the uploaded bytes.
    stored = admin_env.releases_dir / release.file
    assert stored.is_file()
    assert stored.read_bytes() == APK_BYTES

    # …and the releases page lists it.
    response = await admin_env.client.get("/admin/releases")
    assert response.status_code == 200
    assert "1_wordgames-1.0.apk" in response.text
    assert expected_sha in response.text
    assert str(len(APK_BYTES)) in response.text


async def test_release_upload_supplied_sha256_mismatch_rejected(admin_env):
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    response = await _upload_release(
        admin_env, filename="wordgames-1.0.apk", csrf=csrf, sha256="0" * 64
    )
    assert response.status_code == 303
    assert response.headers["location"].startswith("/admin/releases?error=")
    assert await _release_count(admin_env) == 0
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
    assert await _release_count(admin_env) == 1
    assert (admin_env.releases_dir / "1_wordgames-1.0.apk").is_file()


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
    assert await _release_count(admin_env) == 0, filename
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
    ``evil.apk`` during parsing (verified against the wire bytes), so the
    upload lands as a safe basename *inside* RELEASES_DIR — no escape — and
    the sanitizer itself rejects the raw form (unit test above)."""
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    response = await _upload_release(admin_env, filename="C:\\evil.apk", csrf=csrf)
    assert response.status_code == 303
    assert response.headers["location"] == "/admin/releases?result=uploaded"
    async with admin_env.state.session_factory() as session:
        release = (await session.execute(select(models.Release))).scalar_one()
    assert release.file == "1_evil.apk"  # basename only, inside the releases dir
    assert (admin_env.releases_dir / "1_evil.apk").is_file()
    assert not (admin_env.releases_dir.parent / "evil.apk").exists()


async def test_release_upload_duplicate_version_code_rejected(admin_env):
    """Documented decision: one row per version_code — the second upload is
    rejected rather than replacing the first."""
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")
    response = await _upload_release(
        admin_env, filename="wordgames-1.0.apk", version_code="2", csrf=csrf
    )
    assert response.status_code == 303
    assert response.headers["location"] == "/admin/releases?result=uploaded"

    response = await _upload_release(
        admin_env,
        filename="wordgames-1.1.apk",
        version_code="2",
        version_name="1.1",
        csrf=csrf,
    )
    assert response.status_code == 303
    assert response.headers["location"].startswith("/admin/releases?error=")
    assert await _release_count(admin_env) == 1
    async with admin_env.state.session_factory() as session:
        release = (await session.execute(select(models.Release))).scalar_one()
    assert release.file == "2_wordgames-1.0.apk"  # the original is untouched
    assert (admin_env.releases_dir / "2_wordgames-1.0.apk").is_file()


async def test_release_same_basename_different_version_codes_stay_independent(admin_env):
    """Reusing a basename under a new version_code must not overwrite the
    earlier release's file.

    Stored names are ``{version_code}_{basename}`` (immutable per row), so
    each row's sha256/size keep describing the bytes it actually published —
    the integrity contract the app's download-and-verify update relies on
    (D17). ``/releases/{file}`` serves exactly the row's stored path.
    """
    await _sign_in(admin_env)
    csrf = await _csrf_from_page(admin_env, "/admin/releases")

    response = await _upload_release(
        admin_env,
        filename="wordgames.apk",
        version_code="4",
        version_name="1.4",
        csrf=csrf,
        content=APK_BYTES,
    )
    assert response.headers["location"] == "/admin/releases?result=uploaded"
    response = await _upload_release(
        admin_env,
        filename="wordgames.apk",
        version_code="5",
        version_name="1.5",
        csrf=csrf,
        content=SECOND_APK_BYTES,
    )
    assert response.headers["location"] == "/admin/releases?result=uploaded"

    async with admin_env.state.session_factory() as session:
        rows = (
            await session.execute(
                select(models.Release).order_by(models.Release.version_code)
            )
        ).scalars().all()
    assert [row.version_code for row in rows] == [4, 5]
    # Two distinct stored files — no shared name to overwrite.
    assert [row.file for row in rows] == ["4_wordgames.apk", "5_wordgames.apk"]
    assert len({row.file for row in rows}) == 2

    for row, content in zip(rows, (APK_BYTES, SECOND_APK_BYTES)):
        stored = admin_env.releases_dir / row.file
        assert stored.is_file()
        # Each row's metadata matches its own file's bytes …
        assert stored.read_bytes() == content
        assert hashlib.sha256(stored.read_bytes()).hexdigest() == row.sha256
        assert stored.stat().st_size == row.size_bytes
        # … and the served path is the row's stored file.
        response = await admin_env.client.get(f"/releases/{row.file}")
        assert response.status_code == 200
        assert response.content == content

    # The earlier row (v4) still describes its original bytes after v5 landed.
    earlier = rows[0]
    assert earlier.sha256 == hashlib.sha256(APK_BYTES).hexdigest()
    assert earlier.size_bytes == len(APK_BYTES)
    assert (admin_env.releases_dir / earlier.file).read_bytes() == APK_BYTES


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
    assert await _release_count(admin_env) == 0