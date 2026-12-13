"""In-memory sliding-window rate limiter (Stage A4).

The deployment is a **single container** (D21/D22), so limits live in
process memory and reset on restart — a documented trade-off; no external
store is needed for a personal-use app behind one hostname.

The window is measured with the app's **injectable clock** (AGENTS.md
conventions), so tests can age hits forward without real sleeps.
"""

from collections.abc import Callable
from collections import deque
from datetime import datetime


class SlidingWindowLimiter:
    """Counts *max_hits* events per *key* per rolling *window_seconds*.

    ``hit(key)`` returns ``True`` when the event is allowed (and records it),
    ``False`` when the key has already reached the limit inside the window.
    """

    def __init__(
        self,
        max_hits: int,
        window_seconds: float,
        clock: Callable[[], datetime],
    ) -> None:
        self._max_hits = max_hits
        self._window_seconds = window_seconds
        self._clock = clock
        self._hits: dict[str, deque[float]] = {}
        self._last_sweep = clock().timestamp()

    def hit(self, key: str) -> bool:
        now = self._clock().timestamp()
        if now - self._last_sweep >= self._window_seconds:
            self._sweep(now)
        hits = self._hits.setdefault(key, deque())
        while hits and now - hits[0] >= self._window_seconds:
            hits.popleft()
        if len(hits) >= self._max_hits:
            return False
        hits.append(now)
        return True

    def _sweep(self, now: float) -> None:
        """Drop keys idle for a whole window, so old visitors don't pile up."""
        self._hits = {
            key: hits
            for key, hits in self._hits.items()
            if hits and now - hits[-1] < self._window_seconds
        }
        self._last_sweep = now

    def reset(self) -> None:
        """Forget all recorded hits (useful between tests)."""
        self._hits.clear()
