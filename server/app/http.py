"""httpx client factory for outbound puzzle-source requests (Stage A2).

Carries realistic desktop-browser headers so the source's bot protection sees
ordinary traffic (AGENTS.md etiquette: ~2–3 requests/day, realistic UA).
No retry logic lives here — Stage A3 owns retries/backoff. Tests inject
``httpx.MockTransport`` via the ``transport`` argument so no test ever
hits the live network.
"""

import httpx

# Realistic desktop Chrome user agent (AGENTS.md "Verified technical facts").
USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)

DEFAULT_HEADERS = {
    "User-Agent": USER_AGENT,
    "Accept": (
        "text/html,application/xhtml+xml,application/xml;q=0.9,"
        "image/avif,image/webp,image/apng,*/*;q=0.8,"
        "application/signed-exchange;v=b3;q=0.7"
    ),
    "Accept-Language": "en-US,en;q=0.9",
}

# 30 s overall, 10 s to establish the connection.
DEFAULT_TIMEOUT = httpx.Timeout(30.0, connect=10.0)


def make_client(transport: httpx.AsyncBaseTransport | None = None) -> httpx.AsyncClient:
    """Return an ``httpx.AsyncClient`` with browser-like headers and a timeout.

    ``transport`` is injectable so tests can substitute ``httpx.MockTransport``;
    in production it stays ``None`` (the real network transport).
    """
    return httpx.AsyncClient(
        headers=DEFAULT_HEADERS,
        timeout=DEFAULT_TIMEOUT,
        transport=transport,
        follow_redirects=True,
    )