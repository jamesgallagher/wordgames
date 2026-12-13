"""Who is calling: the address the per-IP rate limits count (D45).

Public traffic reaches the container through the Cloudflare tunnel, so the
socket peer is the tunnel (seen as Docker's bridge gateway) for EVERY visitor
and cannot tell them apart. Cloudflare puts the visitor's address in
``CF-Connecting-IP`` and overwrites any value the visitor sent, so the header
is trustworthy, but only on connections that come from the tunnel. Anyone who
connects directly could write whatever they like in it, so it is ignored
unless the peer is in ``Settings.trusted_proxies``.
"""

from __future__ import annotations

import ipaddress

from fastapi import Request

CLIENT_IP_HEADER = "CF-Connecting-IP"

# One home or phone usually holds a whole IPv6 /64 and can hop between its
# addresses at will, so the /64 is what counts as one visitor.
IPV6_PREFIX = 64


def _parse(value: str) -> ipaddress.IPv4Address | ipaddress.IPv6Address | None:
    try:
        address = ipaddress.ip_address(value.strip())
    except ValueError:
        return None
    if isinstance(address, ipaddress.IPv6Address) and address.ipv4_mapped:
        return address.ipv4_mapped
    return address


def rate_limit_key(request: Request) -> str:
    """The visitor's IPv4 address or IPv6 /64, for use as a limiter key.

    A missing or malformed header falls back to the peer address: such
    requests share one limit rather than escaping it.
    """
    if request.client is None:
        return "unknown"
    peer = _parse(request.client.host)
    if peer is None:
        return request.client.host
    address = peer
    if str(peer) in request.app.state.settings.trusted_proxies:
        address = _parse(request.headers.get(CLIENT_IP_HEADER, "")) or peer
    if isinstance(address, ipaddress.IPv6Address):
        return str(ipaddress.ip_network((int(address), IPV6_PREFIX), strict=False))
    return str(address)
