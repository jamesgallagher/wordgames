"""Rate-limiter tests (Stage A4): per-key (per-IP) isolation and window
expiry, driven by the **injected clock** — the real limiter, no sleeps."""

from datetime import datetime, timedelta, timezone

from app.ratelimit import SlidingWindowLimiter


class FakeClock:
    def __init__(self, start: datetime) -> None:
        self._now = start

    def __call__(self) -> datetime:
        return self._now

    def advance(self, seconds: float) -> None:
        self._now = self._now + timedelta(seconds=seconds)


def _clock() -> FakeClock:
    return FakeClock(datetime(2026, 12, 9, 12, 0, tzinfo=timezone.utc))


def test_limits_a_single_key():
    clock = _clock()
    limiter = SlidingWindowLimiter(3, 3600, clock)

    assert [limiter.hit("1.2.3.4") for _ in range(3)] == [True, True, True]
    assert limiter.hit("1.2.3.4") is False


def test_per_ip_isolation():
    """Exhausting IP A's window leaves IP B fully served, and vice versa."""
    clock = _clock()
    limiter = SlidingWindowLimiter(2, 3600, clock)

    # Exhaust A.
    assert limiter.hit("1.2.3.4") is True
    assert limiter.hit("1.2.3.4") is True
    assert limiter.hit("1.2.3.4") is False

    # B is untouched by A's window.
    assert limiter.hit("5.6.7.8") is True
    assert limiter.hit("5.6.7.8") is True
    assert limiter.hit("5.6.7.8") is False

    # Exhausting B did not free A, and A's state did not change B.
    assert limiter.hit("1.2.3.4") is False
    assert limiter.hit("5.6.7.8") is False


def test_window_expiry_is_per_key():
    clock = _clock()
    limiter = SlidingWindowLimiter(2, 60, clock)

    assert limiter.hit("1.2.3.4") is True
    clock.advance(30)
    assert limiter.hit("1.2.3.4") is True
    assert limiter.hit("1.2.3.4") is False

    # A different key is unaffected by A's window position.
    assert limiter.hit("5.6.7.8") is True

    # 60s after A's first hit the oldest entry slides out (leaving the t=30
    # hit), so exactly one more A hit is allowed, then A is throttled again.
    clock.advance(31)
    assert limiter.hit("1.2.3.4") is True
    assert limiter.hit("1.2.3.4") is False

    # A further 60s empties both keys' windows independently.
    clock.advance(60)
    assert limiter.hit("5.6.7.8") is True
    assert limiter.hit("1.2.3.4") is True


def test_reset_clears_all_keys():
    clock = _clock()
    limiter = SlidingWindowLimiter(1, 3600, clock)
    assert limiter.hit("1.2.3.4") is True
    assert limiter.hit("1.2.3.4") is False
    limiter.reset()
    assert limiter.hit("1.2.3.4") is True


def test_idle_keys_are_forgotten_but_active_ones_keep_their_hits():
    clock = _clock()
    limiter = SlidingWindowLimiter(2, 60, clock)
    limiter.hit("1.2.3.4")
    clock.advance(30)
    assert limiter.hit("5.6.7.8") and limiter.hit("5.6.7.8")
    clock.advance(30)

    assert limiter.hit("5.6.7.8") is False
    assert set(limiter._hits) == {"5.6.7.8"}
