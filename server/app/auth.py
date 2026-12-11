"""OTP sign-in with first-login admin bootstrap (decisions D14/D20/D24).

Pattern reference: ScreenTime's ``server/src/auth/routes.ts`` + ``tokens.ts``
— **reimplemented idiomatically here (D18), not copied**.

Flow:

- ``POST /v1/auth/otp/request`` emails a 6-digit code and **always answers
  204**, whether or not the email may sign in, so the endpoint cannot be
  used to enumerate the admin address. Codes are only generated/sent for an
  allowed email (bootstrap: only the configured ``ADMIN_EMAIL`` while no
  admin exists; afterwards only the admin's email) — an arbitrary address
  never receives mail.
- ``POST /v1/auth/otp/verify`` checks the newest unexpired unconsumed code.
  **First-login bootstrap**: if no admin row exists, the first verified OTP
  for the configured ``ADMIN_EMAIL`` creates the admin account; afterwards
  only that admin's email may sign in. A blank ``ADMIN_EMAIL`` disables
  bootstrap entirely (**fail closed**), so a deployment that forgets to set
  it cannot have admin claimed by whoever signs in first.
- Access token: short-TTL HS256 JWT — **``pyjwt``** (the card's stated
  dependency choice; the HMAC-free alternative was not needed).
- Refresh token: opaque 32 random bytes; only its SHA-256 hash is stored;
  it **rotates** on every refresh (the old hash stops working). Web clients
  also receive it in an HttpOnly, SameSite=Strict, path-scoped cookie
  (``Path=/v1/auth``), mirroring ScreenTime's web pattern.

Limits (in-memory, single container — see ``app/ratelimit.py``):

- 20 OTP requests per hour per IP.
- 5 codes per hour per email.
- 10-minute code TTL, max 5 verification attempts per code.

All time-dependent behaviour reads the app's **injectable clock**
(``app.state.clock``), so TTL/rate windows are testable without sleeps.
Access-token expiry itself is verified by pyjwt against wall-clock time
(standard HS256 semantics).
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import logging
import secrets
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone

import jwt
from fastapi import APIRouter, Depends, HTTPException, Request, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel
from sqlalchemy import select

from app import models
from app.ratelimit import SlidingWindowLimiter

logger = logging.getLogger(__name__)

# --- Policy constants (ScreenTime pattern, AGENTS.md D14) -------------------
CODE_TTL_SECONDS = 10 * 60
MAX_CODE_ATTEMPTS = 5
MAX_CODES_PER_EMAIL_HOUR = 5
MAX_OTP_REQUESTS_PER_IP_HOUR = 20
ACCESS_TOKEN_TTL_SECONDS = 15 * 60

# D33: one OTP sign-in lasts 30 days. A session row older than this is no
# longer accepted anywhere (bearer, admin cookie, refresh) — checked against
# the session's created_at with the injectable clock, so revocation (sign-out)
# still takes effect immediately.
SESSION_TTL_SECONDS = 30 * 24 * 60 * 60

REFRESH_COOKIE_NAME = "wg_refresh"
REFRESH_COOKIE_PATH = "/v1/auth"
REFRESH_COOKIE_MAX_AGE_SECONDS = SESSION_TTL_SECONDS

# Stage A4b: browser admin-session cookie — set at OTP verify so the
# server-rendered admin pages (app/admin.py) work without JS token plumbing.
# D33: it carries its own access token for the same session, signed for the
# whole session lifetime, so the browser stays signed in for 30 days (the
# JSON ``access_token`` for bearer clients stays short-lived).
ADMIN_COOKIE_NAME = "wg_admin"
ADMIN_COOKIE_PATH = "/admin"
ADMIN_COOKIE_MAX_AGE_SECONDS = SESSION_TTL_SECONDS

_JWT_ALGORITHM = "HS256"


# --- Token helpers (real crypto; never mocked in tests) ---------------------


def normalize_email(email: str) -> str:
    return email.strip().lower()


def bootstrap_email_allowed(configured_admin_email: str, email: str) -> bool:
    """D14 bootstrap gate: only the configured ``ADMIN_EMAIL`` may claim admin.

    **Fail closed**: a blank/whitespace ``ADMIN_EMAIL`` disables bootstrap
    entirely, so a misconfigured deployment cannot be taken over by whoever
    signs in first. Both sides are compared normalized (trimmed, lowercased).
    """
    configured = normalize_email(configured_admin_email)
    return bool(configured) and configured == normalize_email(email)


def new_sign_in_code() -> str:
    """A random 6-digit sign-in code, with leading zeros."""
    return f"{secrets.randbelow(1_000_000):06d}"


def hash_sign_in_code(secret: str, email: str, code: str) -> str:
    """Codes have only a million values, so they are keyed with the server
    secret (HMAC), not just hashed — mirrors ScreenTime's ``hashSignInCode``."""
    return hmac.new(secret.encode(), f"{email}:{code}".encode(), hashlib.sha256).hexdigest()


def hash_refresh_token(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def new_refresh_token() -> str:
    """An opaque refresh token: 32 random bytes, base64url. Only its hash
    is stored."""
    return base64.urlsafe_b64encode(secrets.token_bytes(32)).decode().rstrip("=")


def sign_access_token(
    secret: str,
    admin_id: int,
    session_id: int,
    now: datetime,
    ttl_seconds: int = ACCESS_TOKEN_TTL_SECONDS,
) -> str:
    """Signs an HS256 access token. Claims: ``sub`` admin id, ``sid`` session."""
    now_sec = int(now.timestamp())
    claims = {
        "sub": str(admin_id),
        "sid": str(session_id),
        "iat": now_sec,
        "exp": now_sec + ttl_seconds,
    }
    return jwt.encode(claims, secret, algorithm=_JWT_ALGORITHM)


def verify_access_token(secret: str, token: str) -> dict | None:
    """Returns the claims of a valid, unexpired token, else ``None``."""
    try:
        claims = jwt.decode(token, secret, algorithms=[_JWT_ALGORITHM])
    except jwt.PyJWTError:
        return None
    if not isinstance(claims.get("sub"), str) or not isinstance(claims.get("sid"), str):
        return None
    return claims


def _utc(dt: datetime) -> datetime:
    """SQLite may hand back naive datetimes; treat them as UTC."""
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)


def session_active(row: models.Session | None, now: datetime) -> bool:
    """True for a session that is not revoked and younger than 30 days (D33)."""
    if row is None or row.revoked_at is not None:
        return False
    return _utc(now) < _utc(row.created_at) + timedelta(seconds=SESSION_TTL_SECONDS)


# --- Request bodies ----------------------------------------------------------


class OtpRequest(BaseModel):
    email: str


class OtpVerifyRequest(BaseModel):
    email: str
    code: str


class RefreshRequest(BaseModel):
    refresh_token: str | None = None


# --- Guard for protected routes ----------------------------------------------


@dataclass(frozen=True)
class AdminContext:
    admin: models.Admin
    session: models.Session


async def require_admin(request: Request) -> AdminContext:
    """Dependency helper for protected routes: bearer access token → admin.

    Rejects missing/malformed/forged/expired tokens and tokens whose session
    has been revoked (logout/rotation). Reusable by later admin routes (A4b).
    """
    state = request.app.state
    header = request.headers.get("authorization", "")
    scheme, _, token = header.partition(" ")
    if scheme.lower() != "bearer" or not token.strip():
        raise HTTPException(status_code=401, detail="missing bearer token")
    claims = verify_access_token(state.settings.jwt_secret, token.strip())
    if claims is None:
        raise HTTPException(status_code=401, detail="invalid token")
    try:
        session_id = int(claims["sid"])
    except ValueError:
        raise HTTPException(status_code=401, detail="invalid token") from None
    async with state.session_factory() as session:
        row = (
            await session.execute(
                select(models.Session).where(models.Session.id == session_id)
            )
        ).scalar_one_or_none()
        if not session_active(row, state.clock()):
            raise HTTPException(status_code=401, detail="session revoked or expired")
        admin = (
            await session.execute(
                select(models.Admin).where(models.Admin.id == row.admin_id)
            )
        ).scalar_one_or_none()
        if admin is None:
            raise HTTPException(status_code=401, detail="invalid token")
    return AdminContext(admin=admin, session=row)


# --- Router -------------------------------------------------------------------


def create_auth_router() -> APIRouter:
    """Auth routes; everything reads ``request.app.state`` (settings,
    session_factory, clock, mailer, rate limiters) wired by ``create_app``."""
    router = APIRouter()

    def _unauthorized() -> HTTPException:
        # One generic message everywhere: no enumeration of which check failed.
        return HTTPException(status_code=401, detail="invalid or expired code")

    @router.post("/v1/auth/otp/request", status_code=204)
    async def otp_request(body: OtpRequest, request: Request) -> Response:
        state = request.app.state
        ip = request.client.host if request.client else "unknown"
        if not state.otp_ip_limiter.hit(ip):
            raise HTTPException(status_code=429, detail="too many OTP requests from this IP")
        email = normalize_email(body.email)
        if not state.otp_email_limiter.hit(email):
            raise HTTPException(status_code=429, detail="too many codes requested for this email")

        allowed = False
        code = ""
        async with state.session_factory() as session:
            admin = (await session.execute(select(models.Admin))).scalar_one_or_none()
            # Bootstrap: only the configured ADMIN_EMAIL may sign in while no
            # admin exists (blank ADMIN_EMAIL disables bootstrap); afterwards
            # only the admin's own email. Either way the answer stays 204.
            if admin is None:
                allowed = bootstrap_email_allowed(state.settings.admin_email, email)
            else:
                allowed = admin.email == email
            if allowed:
                code = new_sign_in_code()
                # One live code per email: consume any previous live codes.
                live = (
                    await session.execute(
                        select(models.OtpCode).where(
                            models.OtpCode.email == email,
                            models.OtpCode.consumed_at.is_(None),
                        )
                    )
                ).scalars().all()
                for old in live:
                    old.consumed_at = state.clock()
                session.add(
                    models.OtpCode(
                        email=email,
                        code_hash=hash_sign_in_code(state.settings.jwt_secret, email, code),
                        expires_at=state.clock() + timedelta(seconds=CODE_TTL_SECONDS),
                    )
                )
                await session.commit()

        if allowed:
            try:
                await state.mailer.send_sign_in_code(email, code)
            except Exception:
                # A broken mail relay must not change the 204 answer.
                logger.exception("failed to send sign-in code to %r", email)
        return Response(status_code=204)

    @router.post("/v1/auth/otp/verify")
    async def otp_verify(body: OtpVerifyRequest, request: Request) -> Response:
        state = request.app.state
        now = state.clock()
        email = normalize_email(body.email)

        async with state.session_factory() as session:
            codes = (
                await session.execute(
                    select(models.OtpCode)
                    .where(
                        models.OtpCode.email == email,
                        models.OtpCode.consumed_at.is_(None),
                    )
                    .order_by(models.OtpCode.id.desc())
                )
            ).scalars().all()
            # Newest unexpired, attempt-cap-not-exceeded code.
            code = next(
                (
                    candidate
                    for candidate in codes
                    if _utc(candidate.expires_at) > now
                    and candidate.attempts < MAX_CODE_ATTEMPTS
                ),
                None,
            )
            if code is None:
                raise _unauthorized()

            if not hmac.compare_digest(
                code.code_hash,
                hash_sign_in_code(state.settings.jwt_secret, email, body.code.strip()),
            ):
                code.attempts += 1
                if code.attempts >= MAX_CODE_ATTEMPTS:
                    code.consumed_at = now  # the code is now dead
                await session.commit()
                raise _unauthorized()

            code.consumed_at = now

            admin = (await session.execute(select(models.Admin))).scalar_one_or_none()
            if admin is None:
                # First-login bootstrap (D14): only the configured ADMIN_EMAIL
                # may claim admin, and a blank ADMIN_EMAIL disables bootstrap
                # altogether (fail closed).
                if not bootstrap_email_allowed(state.settings.admin_email, email):
                    raise _unauthorized()
                admin = models.Admin(email=email)
                session.add(admin)
                await session.flush()
            elif admin.email != email:
                raise _unauthorized()

            refresh = new_refresh_token()
            session_row = models.Session(
                admin_id=admin.id,
                refresh_token_hash=hash_refresh_token(refresh),
                client="web",
                created_at=now,
            )
            session.add(session_row)
            await session.commit()

            access = sign_access_token(
                state.settings.jwt_secret, admin.id, session_row.id, now
            )
            # D33: the browser cookie's token lives as long as the session.
            browser_access = sign_access_token(
                state.settings.jwt_secret,
                admin.id,
                session_row.id,
                now,
                ttl_seconds=SESSION_TTL_SECONDS,
            )

        response = JSONResponse(
            {
                "access_token": access,
                "refresh_token": refresh,
                "token_type": "bearer",
            }
        )
        response.set_cookie(
            REFRESH_COOKIE_NAME,
            refresh,
            max_age=REFRESH_COOKIE_MAX_AGE_SECONDS,
            path=REFRESH_COOKIE_PATH,
            httponly=True,
            samesite="strict",
        )
        # Stage A4b: an access token for this session in a path-scoped cookie
        # so the browser admin pages (app/admin.py) authenticate without JS;
        # D33: valid for the whole 30-day session.
        response.set_cookie(
            ADMIN_COOKIE_NAME,
            browser_access,
            max_age=ADMIN_COOKIE_MAX_AGE_SECONDS,
            path=ADMIN_COOKIE_PATH,
            httponly=True,
            samesite="strict",
        )
        return response

    @router.post("/v1/auth/refresh")
    async def refresh(body: RefreshRequest, request: Request) -> Response:
        state = request.app.state
        token = body.refresh_token or request.cookies.get(REFRESH_COOKIE_NAME)
        if not token:
            raise HTTPException(status_code=401, detail="missing refresh token")

        async with state.session_factory() as session:
            row = (
                await session.execute(
                    select(models.Session).where(
                        models.Session.refresh_token_hash == hash_refresh_token(token),
                        models.Session.revoked_at.is_(None),
                    )
                )
            ).scalar_one_or_none()
            if not session_active(row, state.clock()):
                raise HTTPException(status_code=401, detail="invalid refresh token")

            # Rotation: the old hash stops working.
            row.revoked_at = state.clock()
            new_refresh = new_refresh_token()
            # The rotated session keeps the original sign-in time: refreshing
            # never stretches a sign-in past 30 days (D33).
            new_session = models.Session(
                admin_id=row.admin_id,
                refresh_token_hash=hash_refresh_token(new_refresh),
                client=row.client,
                created_at=row.created_at,
            )
            session.add(new_session)
            await session.commit()
            access = sign_access_token(
                state.settings.jwt_secret, row.admin_id, new_session.id, state.clock()
            )

        response = JSONResponse(
            {
                "access_token": access,
                "refresh_token": new_refresh,
                "token_type": "bearer",
            }
        )
        response.set_cookie(
            REFRESH_COOKIE_NAME,
            new_refresh,
            max_age=REFRESH_COOKIE_MAX_AGE_SECONDS,
            path=REFRESH_COOKIE_PATH,
            httponly=True,
            samesite="strict",
        )
        return response

    @router.post("/v1/auth/logout", status_code=204)
    async def logout(request: Request, auth: AdminContext = Depends(require_admin)) -> Response:
        state = request.app.state
        async with state.session_factory() as session:
            row = (
                await session.execute(
                    select(models.Session).where(models.Session.id == auth.session.id)
                )
            ).scalar_one_or_none()
            if row is not None:
                row.revoked_at = state.clock()
                await session.commit()
        response = Response(status_code=204)
        response.delete_cookie(REFRESH_COOKIE_NAME, path=REFRESH_COOKIE_PATH)
        return response

    @router.get("/v1/me")
    async def me(auth: AdminContext = Depends(require_admin)) -> dict[str, object]:
        return {"email": auth.admin.email, "session_id": auth.session.id}

    return router
