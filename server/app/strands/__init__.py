"""Strands: the daily word-search game — scraped source boards plus our own
generated theme-bank fallback.

The package holds the whole game:

- :mod:`app.strands.scraper` — the daily scrape pipeline (fetch, validate,
  persist; D43/D55).
- :mod:`app.strands.board` — grid geometry, path checks, side-touch checks.
- :mod:`app.strands.words` — the dictionary, the family-safe blocklist, the
  every-word-on-the-board finder and the answer-uniqueness check.
- :mod:`app.strands.generator` — the theme-bank board generator (fallback).
- :mod:`app.strands.daily` — theme bank import, on-demand day generation,
  low-bank health signal.
- :mod:`app.strands.api` / :mod:`app.strands.admin` — public routes and the
  OTP-gated admin pages.

Nothing in the engine touches the database, the network or the clock, so
every rule is tested for real (AGENTS.md D26).
"""