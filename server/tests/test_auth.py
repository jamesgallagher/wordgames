"""OTP auth tests (Stage A4).

Real temp-file SQLite (conftest engine fixtures), real token crypto, real
rate limiter — the only injected boundaries are the **clock** (TTL/rate
windows) and the **SMTP sender** (never opens a socket). No live network.
"""

import re
from contextlib import asynccontextmanager
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import httpx
import pytest
from sqlalchemy import func, select

from app import models
from app.auth import (
    CODE_TTL_SECONDS,
    MAX_CODE_ATTEMPTS,
    MAX_CODES_PER_EMAIL_HOUR,
    MAX_OTP_REQUESTS_PER_IP_HOUR,
    hash_sign_in_code,
)
from app.main import create_app
from app.mailer import create_mailer

ADMIN_EMAIL = "admin@example.com"
OTHER_EMAIL = "other@example.com"
SECRET = "test-jwt-secret-0123456789abcdef0123456789ab"  # >= 32 bytes (RFC 7518)

_CODE_RE = re.compile(r"code is (\d{6})")


class FakeClock:
    """Injectable clock: TTL/rate windows advance without real sleeps."""

    def __init__(self, start: datetime):
        self._now = start

    def __call__(self) -> datetime:
        return self._now

    def advance(self, seconds: float) -> None:
        self._now = self._now + timedelta(seconds=seconds)


@asynccontextmanager
async def _auth_app(tmp_path, monkeypatch, make_settings, configured_admin_email: str):
    """App with temp SQLite, fake clock (based on real now so JWT exp checks
    behave) and a capturing SMTP sender. *configured_admin_email* becomes
    ``settings.admin_email`` (the D14 bootstrap gate)."""
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'auth-test.db'}"
    monkeypatch.setenv("DATABASE_URL", db_url)
    # Base on real wall-clock time: pyjwt verifies access-token exp against
    # real time; the fake clock only drives OTP TTL / rate windows.
    clock = FakeClock(datetime.now(timezone.utc).replace(microsecond=0))
    sent: list[tuple[str, str, str, str]] = []

    def sender(from_addr: str, to: str, subject: str, text: str) -> None:
        sent.append((from_addr, to, subject, text))

    settings = make_settings(
        database_url=db_url, jwt_secret=SECRET, admin_email=configured_admin_email
    )
    app = create_app(
        settings_factory=lambda: settings,
        clock_factory=clock,
        mailer_factory=lambda s: create_mailer(s, sender=sender),
    )
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app, client=("9.9.9.9", 123)),
            base_url="http://testserver",
        ) as client:
            yield SimpleNamespace(
                client=client,
                clock=clock,
                sent=sent,
                state=app.state,
                app=app,
                db_url=db_url,
            )


@pytest.fixture
async def auth_env(tmp_path, monkeypatch, make_settings):
    """Auth app with ``ADMIN_EMAIL`` configured to :data:`ADMIN_EMAIL`."""
    async with _auth_app(tmp_path, monkeypatch, make_settings, ADMIN_EMAIL) as env:
        yield env


@pytest.fixture
async def no_admin_email_env(tmp_path, monkeypatch, make_settings):
    """Auth app with a blank ``ADMIN_EMAIL``: bootstrap must fail closed."""
    async with _auth_app(tmp_path, monkeypatch, make_settings, "") as env:
        yield env


async def _request_code(client: httpx.AsyncClient, email: str = ADMIN_EMAIL) -> None:
    response = await client.post("/v1/auth/otp/request", json={"email": email})
    assert response.status_code == 204


def _latest_code(sent, email: str) -> str:
    texts = [text for _, to, _, text in sent if to == email]
    assert texts, f"no code email sent to {email}"
    match = _CODE_RE.search(texts[-1])
    assert match is not None
    return match.group(1)


async def _bootstrap_admin(env) -> dict:
    """Request + verify a code for ADMIN_EMAIL; returns the verify response."""
    await _request_code(env.client)
    code = _latest_code(env.sent, ADMIN_EMAIL)
    response = await env.client.post(
        "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": code}
    )
    assert response.status_code == 200
    return response.json()


async def _admin_count(env) -> int:
    async with env.state.session_factory() as session:
        return (
            await session.execute(select(func.count()).select_from(models.Admin))
        ).scalar_one()


async def _plant_code(env, email: str, code: str = "123456") -> str:
    """Write a real, valid OTP row for *email*, bypassing the request endpoint.

    Lets a test reach the verify-side gate even when the request endpoint
    (correctly) refuses to issue a code — real SQLite, real code hashing.
    """
    async with env.state.session_factory() as session:
        session.add(
            models.OtpCode(
                email=email,
                code_hash=hash_sign_in_code(SECRET, email, code),
                expires_at=env.clock() + timedelta(seconds=CODE_TTL_SECONDS),
            )
        )
        await session.commit()
    return code


# --- request endpoint ---------------------------------------------------------


async def test_request_always_answers_204_and_sends_code(auth_env):
    await _request_code(auth_env.client)
    assert len(auth_env.sent) == 1
    to = auth_env.sent[0][1]
    assert to == ADMIN_EMAIL
    assert _CODE_RE.search(auth_env.sent[0][3])


async def test_request_unknown_email_after_admin_still_204_and_no_mail(auth_env):
    await _bootstrap_admin(auth_env)
    sent_before = len(auth_env.sent)

    # No enumeration: 204 even though this email may never sign in…
    response = await auth_env.client.post(
        "/v1/auth/otp/request", json={"email": OTHER_EMAIL}
    )
    assert response.status_code == 204
    # …and no code is generated/sent for a non-admin email.
    assert len(auth_env.sent) == sent_before


# --- rate limits ---------------------------------------------------------------


async def test_ip_rate_limit_20_per_hour(auth_env):
    # Distinct emails so the per-email limit never interferes.
    for i in range(20):
        response = await auth_env.client.post(
            "/v1/auth/otp/request", json={"email": f"user{i}@example.com"}
        )
        assert response.status_code == 204, i
    response = await auth_env.client.post(
        "/v1/auth/otp/request", json={"email": "user20@example.com"}
    )
    assert response.status_code == 429


async def test_ip_rate_limit_isolated_between_ips(auth_env):
    """Exhausting one IP's window must not throttle another IP — in either
    direction — and the injected clock rolls each window independently."""
    limit = MAX_OTP_REQUESTS_PER_IP_HOUR

    # Exhaust IP A (the fixture client, 9.9.9.9) with distinct emails.
    for i in range(limit):
        response = await auth_env.client.post(
            "/v1/auth/otp/request", json={"email": f"a{i}@example.com"}
        )
        assert response.status_code == 204, i
    response = await auth_env.client.post(
        "/v1/auth/otp/request", json={"email": "a-blocked@example.com"}
    )
    assert response.status_code == 429

    # IP B is a second transport with a different client address.
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=auth_env.app, client=("8.8.8.8", 456)),
        base_url="http://testserver",
    ) as other:
        # B is still served while A is throttled.
        response = await other.post(
            "/v1/auth/otp/request", json={"email": "b0@example.com"}
        )
        assert response.status_code == 204

        # Exhaust B too; A stays blocked (B's hits never top up A's window).
        for i in range(1, limit):
            response = await other.post(
                "/v1/auth/otp/request", json={"email": f"b{i}@example.com"}
            )
            assert response.status_code == 204, i
        response = await other.post(
            "/v1/auth/otp/request", json={"email": "b-blocked@example.com"}
        )
        assert response.status_code == 429
        response = await auth_env.client.post(
            "/v1/auth/otp/request", json={"email": "a-blocked-2@example.com"}
        )
        assert response.status_code == 429

    # The injected clock rolls the window: A is served again.
    auth_env.clock.advance(3601)
    response = await auth_env.client.post(
        "/v1/auth/otp/request", json={"email": "a-again@example.com"}
    )
    assert response.status_code == 204


async def test_email_rate_limit_5_codes_per_hour(auth_env):
    for i in range(MAX_CODES_PER_EMAIL_HOUR):
        response = await auth_env.client.post(
            "/v1/auth/otp/request", json={"email": ADMIN_EMAIL}
        )
        assert response.status_code == 204, i
    response = await auth_env.client.post(
        "/v1/auth/otp/request", json={"email": ADMIN_EMAIL}
    )
    assert response.status_code == 429


async def test_email_rate_limit_window_expires(auth_env):
    for _ in range(MAX_CODES_PER_EMAIL_HOUR):
        await auth_env.client.post(
            "/v1/auth/otp/request", json={"email": ADMIN_EMAIL}
        )
    auth_env.clock.advance(3600 + 1)
    response = await auth_env.client.post(
        "/v1/auth/otp/request", json={"email": ADMIN_EMAIL}
    )
    assert response.status_code == 204


# --- first-login bootstrap (D14) -----------------------------------------------


async def test_first_verified_otp_creates_exactly_one_admin(auth_env):
    await _bootstrap_admin(auth_env)
    assert await _admin_count(auth_env) == 1
    async with auth_env.state.session_factory() as session:
        admin = (await session.execute(select(models.Admin))).scalar_one()
        assert admin.email == ADMIN_EMAIL


async def test_bootstrap_requires_admin_email(auth_env):
    """Bootstrap is tied to ADMIN_EMAIL: with no admin row, another address is
    neither sent a code nor able to claim admin (security hardening)."""
    response = await auth_env.client.post(
        "/v1/auth/otp/request", json={"email": OTHER_EMAIL}
    )
    assert response.status_code == 204  # no enumeration
    assert auth_env.sent == []  # …and no code for a non-ADMIN_EMAIL address

    # Even a valid code planted for that address cannot claim admin.
    code = await _plant_code(auth_env, OTHER_EMAIL)
    response = await auth_env.client.post(
        "/v1/auth/otp/verify", json={"email": OTHER_EMAIL, "code": code}
    )
    assert response.status_code == 401
    assert await _admin_count(auth_env) == 0

    # ADMIN_EMAIL itself still bootstraps.
    await _bootstrap_admin(auth_env)
    assert await _admin_count(auth_env) == 1
    async with auth_env.state.session_factory() as session:
        admin = (await session.execute(select(models.Admin))).scalar_one()
        assert admin.email == ADMIN_EMAIL


async def test_bootstrap_succeeds_for_admin_email(auth_env):
    """With ADMIN_EMAIL configured, that address bootstraps and becomes the
    sole admin (and only it may sign in afterwards)."""
    tokens = await _bootstrap_admin(auth_env)
    assert tokens["token_type"] == "bearer"
    assert await _admin_count(auth_env) == 1
    async with auth_env.state.session_factory() as session:
        admin = (await session.execute(select(models.Admin))).scalar_one()
        assert admin.email == ADMIN_EMAIL

    # The bootstrapped admin may sign in again; another address may not.
    response = await auth_env.client.post(
        "/v1/auth/otp/request", json={"email": OTHER_EMAIL}
    )
    assert response.status_code == 204
    planted = await _plant_code(auth_env, OTHER_EMAIL)
    response = await auth_env.client.post(
        "/v1/auth/otp/verify", json={"email": OTHER_EMAIL, "code": planted}
    )
    assert response.status_code == 401
    assert await _admin_count(auth_env) == 1


async def test_bootstrap_matches_admin_email_case_and_whitespace(auth_env):
    """ADMIN_EMAIL is compared normalized, so casing/padding in the request
    (or the env var) must not lock the legitimate admin out."""
    auth_env.state.settings = replace(
        auth_env.state.settings, admin_email="  ADMIN@Example.COM  "
    )
    await _request_code(auth_env.client, "Admin@Example.Com")
    code = _latest_code(auth_env.sent, ADMIN_EMAIL)
    response = await auth_env.client.post(
        "/v1/auth/otp/verify", json={"email": "Admin@Example.Com", "code": code}
    )
    assert response.status_code == 200
    async with auth_env.state.session_factory() as session:
        admin = (await session.execute(select(models.Admin))).scalar_one()
        assert admin.email == ADMIN_EMAIL  # stored normalized


async def test_bootstrap_disabled_when_admin_email_empty(no_admin_email_env):
    """Fail closed: with no ADMIN_EMAIL configured, no email can claim admin —
    not even a valid code planted in the database."""
    env = no_admin_email_env

    for email in (ADMIN_EMAIL, OTHER_EMAIL):
        response = await env.client.post("/v1/auth/otp/request", json={"email": email})
        assert response.status_code == 204
    assert env.sent == []  # no code is ever generated/sent

    # The verify-side gate rejects even a real, unexpired, correct code.
    code = await _plant_code(env, ADMIN_EMAIL)
    response = await env.client.post(
        "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": code}
    )
    assert response.status_code == 401
    assert await _admin_count(env) == 0


async def test_second_email_rejected_once_admin_exists(auth_env):
    await _bootstrap_admin(auth_env)

    # The other email gets 204 (no enumeration) but no code…
    await _request_code(auth_env.client, OTHER_EMAIL)
    # …so verification fails, even with a plausible code.
    response = await auth_env.client.post(
        "/v1/auth/otp/verify", json={"email": OTHER_EMAIL, "code": "123456"}
    )
    assert response.status_code == 401
    assert await _admin_count(auth_env) == 1  # no second admin created

    # The admin itself can still sign in again.
    await _request_code(auth_env.client, ADMIN_EMAIL)
    code = _latest_code(auth_env.sent, ADMIN_EMAIL)
    response = await auth_env.client.post(
        "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": code}
    )
    assert response.status_code == 200


# --- code TTL and attempt caps ---------------------------------------------------


async def test_expired_code_rejected(auth_env):
    await _request_code(auth_env.client)
    code = _latest_code(auth_env.sent, ADMIN_EMAIL)
    auth_env.clock.advance(CODE_TTL_SECONDS + 1)
    response = await auth_env.client.post(
        "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": code}
    )
    assert response.status_code == 401
    assert await _admin_count(auth_env) == 0


async def test_code_valid_until_ttl(auth_env):
    await _request_code(auth_env.client)
    code = _latest_code(auth_env.sent, ADMIN_EMAIL)
    auth_env.clock.advance(CODE_TTL_SECONDS - 1)
    response = await auth_env.client.post(
        "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": code}
    )
    assert response.status_code == 200


async def test_max_five_attempts_then_code_dead(auth_env):
    await _request_code(auth_env.client)
    code = _latest_code(auth_env.sent, ADMIN_EMAIL)

    for attempt in range(1, MAX_CODE_ATTEMPTS + 1):
        response = await auth_env.client.post(
            "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": "000000"}
        )
        assert response.status_code == 401, attempt

    # The 6th attempt — and even the correct code now — is rejected.
    response = await auth_env.client.post(
        "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": "000000"}
    )
    assert response.status_code == 401
    response = await auth_env.client.post(
        "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": code}
    )
    assert response.status_code == 401
    assert await _admin_count(auth_env) == 0


async def test_one_live_code_per_email(auth_env):
    await _request_code(auth_env.client)
    await _request_code(auth_env.client)  # second request supersedes the first
    async with auth_env.state.session_factory() as session:
        live = (
            await session.execute(
                select(models.OtpCode).where(
                    models.OtpCode.email == ADMIN_EMAIL,
                    models.OtpCode.consumed_at.is_(None),
                )
            )
        ).scalars().all()
    assert len(live) == 1


# --- tokens, refresh rotation, logout, /v1/me ------------------------------------


async def test_access_token_issued_and_verified_on_me(auth_env):
    tokens = await _bootstrap_admin(auth_env)
    assert tokens["token_type"] == "bearer"
    response = await auth_env.client.get(
        "/v1/me", headers={"Authorization": f"Bearer {tokens['access_token']}"}
    )
    assert response.status_code == 200
    assert response.json()["email"] == ADMIN_EMAIL


async def test_protected_routes_reject_missing_and_invalid_tokens(auth_env):
    for headers in ({}, {"Authorization": "Bearer not-a-jwt"}, {"Authorization": ADMIN_EMAIL}):
        response = await auth_env.client.get("/v1/me", headers=headers)
        assert response.status_code == 401
    response = await auth_env.client.post("/v1/auth/logout")
    assert response.status_code == 401


async def test_refresh_rotation_invalidates_old_token(auth_env):
    tokens = await _bootstrap_admin(auth_env)
    old_refresh = tokens["refresh_token"]

    response = await auth_env.client.post(
        "/v1/auth/refresh", json={"refresh_token": old_refresh}
    )
    assert response.status_code == 200
    rotated = response.json()
    assert rotated["refresh_token"] != old_refresh

    # Old token stops working; the new one works.
    response = await auth_env.client.post(
        "/v1/auth/refresh", json={"refresh_token": old_refresh}
    )
    assert response.status_code == 401
    response = await auth_env.client.post(
        "/v1/auth/refresh", json={"refresh_token": rotated["refresh_token"]}
    )
    assert response.status_code == 200


async def test_refresh_via_httponly_cookie(auth_env):
    tokens = await _bootstrap_admin(auth_env)
    cookie = auth_env.client.cookies.get("wg_refresh")
    assert cookie is not None and cookie == tokens["refresh_token"]
    # The web app sends {} and relies on the cookie (ScreenTime pattern).
    response = await auth_env.client.post("/v1/auth/refresh", json={})
    assert response.status_code == 200


async def test_logout_revokes_session(auth_env):
    tokens = await _bootstrap_admin(auth_env)
    access = tokens["access_token"]
    refresh = tokens["refresh_token"]

    response = await auth_env.client.post(
        "/v1/auth/logout", headers={"Authorization": f"Bearer {access}"}
    )
    assert response.status_code == 204

    # Access token's session is revoked → /v1/me fails…
    response = await auth_env.client.get(
        "/v1/me", headers={"Authorization": f"Bearer {access}"}
    )
    assert response.status_code == 401
    # …and the refresh token no longer works.
    response = await auth_env.client.post(
        "/v1/auth/refresh", json={"refresh_token": refresh}
    )
    assert response.status_code == 401


async def test_forged_token_with_different_secret_rejected(auth_env):
    import jwt as pyjwt

    forged = pyjwt.encode(
        {"sub": "1", "sid": "1", "iat": 0, "exp": 9999999999},
        "wrong-secret-0123456789abcdef0123456789",
        algorithm="HS256",
    )
    response = await auth_env.client.get(
        "/v1/me", headers={"Authorization": f"Bearer {forged}"}
    )
    assert response.status_code == 401


async def test_tampered_access_token_rejected(auth_env):
    """Flipping a character in either the payload or the signature invalidates
    the HMAC, so the real-crypto verifier rejects the token."""
    tokens = await _bootstrap_admin(auth_env)
    header, payload, signature = tokens["access_token"].split(".")

    def _flip(segment: str) -> str:
        # Change an early character: late base64url characters carry padding
        # bits, so an early one is guaranteed to change decoded bytes.
        replacement = "A" if segment[0] != "A" else "B"
        return replacement + segment[1:]

    tampered_tokens = (
        f"{header}.{_flip(payload)}.{signature}",
        f"{header}.{payload}.{_flip(signature)}",
    )
    for tampered in tampered_tokens:
        response = await auth_env.client.get(
            "/v1/me", headers={"Authorization": f"Bearer {tampered}"}
        )
        assert response.status_code == 401


async def test_correctly_signed_but_expired_token_rejected(auth_env):
    """A token signed with the *right* secret but a past ``exp`` is rejected."""
    import jwt as pyjwt

    tokens = await _bootstrap_admin(auth_env)
    claims = pyjwt.decode(tokens["access_token"], SECRET, algorithms=["HS256"])
    past = int((datetime.now(timezone.utc) - timedelta(hours=1)).timestamp())
    expired = pyjwt.encode(
        {"sub": claims["sub"], "sid": claims["sid"], "iat": past - 60, "exp": past},
        SECRET,
        algorithm="HS256",
    )
    response = await auth_env.client.get(
        "/v1/me", headers={"Authorization": f"Bearer {expired}"}
    )
    assert response.status_code == 401


async def test_session_lasts_30_days_for_bearer_and_refresh(auth_env):
    """D33: a sign-in is good for 30 days, then every path rejects it."""
    tokens = await _bootstrap_admin(auth_env)
    auth_env.clock.advance(29 * 24 * 60 * 60)
    response = await auth_env.client.get(
        "/v1/me", headers={"Authorization": f"Bearer {tokens['access_token']}"}
    )
    assert response.status_code == 200

    auth_env.clock.advance(24 * 60 * 60 + 1)  # 30 days + 1 s after sign-in
    response = await auth_env.client.get(
        "/v1/me", headers={"Authorization": f"Bearer {tokens['access_token']}"}
    )
    assert response.status_code == 401
    response = await auth_env.client.post(
        "/v1/auth/refresh", json={"refresh_token": tokens["refresh_token"]}
    )
    assert response.status_code == 401


async def test_refresh_never_extends_a_sign_in_past_30_days(auth_env):
    tokens = await _bootstrap_admin(auth_env)
    auth_env.clock.advance(20 * 24 * 60 * 60)
    response = await auth_env.client.post(
        "/v1/auth/refresh", json={"refresh_token": tokens["refresh_token"]}
    )
    assert response.status_code == 200
    rotated = response.json()

    auth_env.clock.advance(10 * 24 * 60 * 60 + 1)  # 30 days + 1 s after sign-in
    response = await auth_env.client.post(
        "/v1/auth/refresh", json={"refresh_token": rotated["refresh_token"]}
    )
    assert response.status_code == 401


async def test_refresh_cookie_attributes(auth_env):
    """The web refresh cookie is HttpOnly, SameSite=Strict, path-scoped to
    /v1/auth, and carries the same token returned in the body."""
    await _request_code(auth_env.client, ADMIN_EMAIL)
    code = _latest_code(auth_env.sent, ADMIN_EMAIL)
    response = await auth_env.client.post(
        "/v1/auth/otp/verify", json={"email": ADMIN_EMAIL, "code": code}
    )
    assert response.status_code == 200
    set_cookie = response.headers.get("set-cookie")
    assert set_cookie is not None
    lowered = set_cookie.lower()
    assert lowered.startswith("wg_refresh=")
    assert "httponly" in lowered
    assert "samesite=strict" in lowered
    assert "path=/v1/auth" in lowered
    assert "max-age=2592000" in lowered  # 30 days (D33)
    assert response.json()["refresh_token"] in set_cookie
