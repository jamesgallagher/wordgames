"""melbourne_today with an injectable clock, across the Melbourne DST boundary.

Australia/Melbourne ends daylight saving (AEDT→AEST) on the first Sunday of
April, when clocks fall back from 03:00 to 02:00 local. The tests pin the
clock to instants on both sides of that switch (and to a midnight roll) to
prove the date conversion is correct regardless of the offset.
"""

from datetime import date, datetime, timedelta, timezone
from zoneinfo import ZoneInfo

from app import scraper

MELBOURNE = ZoneInfo("Australia/Melbourne")


def _clock(utc_now: datetime):
    """A fixed clock returning the given instant."""
    return lambda: utc_now


def test_fixed_clock_returns_melbourne_date():
    # 2026-12-08T12:00Z = 2026-12-08 23:00 AEDT (UTC+11 in December).
    assert (
        scraper.melbourne_today(_clock(datetime(2026, 12, 8, 12, 0, tzinfo=timezone.utc)))
        == date(2026, 12, 8)
    )
    # One hour later the Melbourne calendar date rolls over.
    assert (
        scraper.melbourne_today(_clock(datetime(2026, 12, 8, 13, 0, tzinfo=timezone.utc)))
        == date(2026, 12, 9)
    )


def test_naive_clock_is_read_as_utc():
    # 2026-12-08 14:30 naive = 2026-12-09 01:30 AEDT.
    assert scraper.melbourne_today(_clock(datetime(2026, 12, 8, 14, 30))) == date(2026, 12, 9)


def test_winter_offset_is_aest():
    # July is standard time (AEST, UTC+10).
    utc = datetime(2026, 7, 4, 14, 0, tzinfo=timezone.utc)
    assert utc.astimezone(MELBOURNE).utcoffset() == timedelta(hours=10)
    assert scraper.melbourne_today(_clock(utc)) == date(2026, 7, 5)


def test_dst_boundary_first_sunday_of_april():
    # Australia/Melbourne switches AEDT→AEST on the first Sunday of April.
    # 2026-04-05 is that Sunday; the switch happens at 2026-04-05 03:00 AEDT
    # = 2026-04-04T16:00Z, when clocks fall back to 02:00 AEST.
    assert date(2026, 4, 5).weekday() == 6  # sanity: it is a Sunday
    transition = datetime(2026, 4, 4, 16, 0, tzinfo=timezone.utc)

    # Midnight roll the evening before the switch (still AEDT, UTC+11).
    assert (
        scraper.melbourne_today(_clock(datetime(2026, 4, 4, 12, 0, tzinfo=timezone.utc)))
        == date(2026, 4, 4)
    )
    assert (
        scraper.melbourne_today(_clock(datetime(2026, 4, 4, 13, 0, tzinfo=timezone.utc)))
        == date(2026, 4, 5)
    )

    # One second on each side of the DST switch.
    before = transition - timedelta(seconds=1)
    after = transition + timedelta(seconds=1)

    local_before = before.astimezone(MELBOURNE)
    local_after = after.astimezone(MELBOURNE)

    # The offsets really do differ: AEDT (UTC+11) before, AEST (UTC+10) after.
    assert local_before.utcoffset() == timedelta(hours=11)
    assert local_after.utcoffset() == timedelta(hours=10)

    # The Melbourne calendar date is correct on both sides — the clock change
    # neither skips nor duplicates a date.
    assert scraper.melbourne_today(_clock(before)) == date(2026, 4, 5)
    assert scraper.melbourne_today(_clock(after)) == date(2026, 4, 5)