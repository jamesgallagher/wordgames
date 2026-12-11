"""Trails: a themed word-search game with our own generated puzzles.

Card T1a (this package's first slice) is the pure board engine:

- :mod:`app.trails.board` — grid geometry, path checks, side-touch checks.
- :mod:`app.trails.words` — the dictionary, the family-safe blocklist, the
  every-word-on-the-board finder and the answer-uniqueness check.

Nothing here touches the database, the network or the clock, so every rule is
tested for real (AGENTS.md D26). The plan is ``research/trails-plan.md``.
"""
