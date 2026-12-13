"""Per-visitor rate limiting behind the Cloudflare tunnel (D45).

Real app, real limiters: only the peer address and the request headers vary.
"""

import httpx
import pytest

from app import api
from app.auth import MAX_OTP_REQUESTS_PER_IP_HOUR
from app.main import create_app

TUNNEL = "172.17.0.1"  # the default trusted proxy
DIRECT = "192.0.2.50"
HEADER = "CF-Connecting-IP"


@pytest.fixture
async def visit(tmp_path, make_settings):
    """``visit(peer, header)`` → status of one public request."""
    settings = make_settings(
        database_url=f"sqlite+aiosqlite:///{tmp_path / 'ip-test.db'}",
        jwt_secret="unit-test-signing-secret-32-characters-min",
    )
    app = create_app(settings_factory=lambda: settings)
    async with app.router.lifespan_context(app):

        async def _visit(peer, header=None, *, otp_email=None):
            transport = httpx.ASGITransport(app=app, client=(peer, 1234))
            headers = {} if header is None else {HEADER: header}
            async with httpx.AsyncClient(
                transport=transport, base_url="http://testserver", headers=headers
            ) as client:
                if otp_email:
                    response = await client.post(
                        "/v1/auth/otp/request", json={"email": otp_email}
                    )
                else:
                    response = await client.get("/api/games")
            return response.status_code

        yield _visit


async def _exhaust(visit, peer, header=None):
    for _ in range(api.PUBLIC_REQUESTS_PER_HOUR):
        assert await visit(peer, header) == 200
    assert await visit(peer, header) == 429


async def test_visitors_behind_the_tunnel_have_separate_limits(visit):
    await _exhaust(visit, TUNNEL, "192.0.2.1")
    assert await visit(TUNNEL, "192.0.2.2") == 200


async def test_direct_caller_cannot_dodge_the_limit_with_a_forged_header(visit):
    await _exhaust(visit, DIRECT, "192.0.2.1")
    assert await visit(DIRECT, "192.0.2.2") == 429
    # ...nor use up the forged visitor's allowance.
    assert await visit(TUNNEL, "192.0.2.1") == 200


@pytest.mark.parametrize("bad", ["", "not-an-ip", "192.0.2.1, 192.0.2.2"])
async def test_missing_or_malformed_header_shares_the_peer_limit(visit, bad):
    await _exhaust(visit, TUNNEL)
    assert await visit(TUNNEL, bad) == 429


async def test_ipv6_is_limited_per_64(visit):
    await _exhaust(visit, TUNNEL, "2001:db8:0:1::1")
    assert await visit(TUNNEL, "2001:db8:0:1:ffff::9") == 429
    assert await visit(TUNNEL, "2001:db8:0:2::1") == 200


async def test_ipv4_mapped_ipv6_is_the_same_visitor(visit):
    await _exhaust(visit, f"::ffff:{TUNNEL}", "::ffff:192.0.2.1")
    assert await visit(TUNNEL, "192.0.2.1") == 429
    assert await visit(TUNNEL, "192.0.2.2") == 200


async def test_sign_in_code_limit_is_per_visitor(visit):
    for i in range(MAX_OTP_REQUESTS_PER_IP_HOUR):
        assert await visit(TUNNEL, "192.0.2.1", otp_email=f"a{i}@example.com") == 204
    assert await visit(TUNNEL, "192.0.2.1", otp_email="b@example.com") == 429
    assert await visit(TUNNEL, "192.0.2.2", otp_email="c@example.com") == 204
