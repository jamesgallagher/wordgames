Recorded puzzle-source payloads for tests — tests must never hit live source
endpoints (AGENTS.md D26). The HTML fixtures are compact, sanitised recordings:
puzzle shape, dates, ids and payload structure are verbatim; hosts are
`example.test` placeholders, credits are placeholder names, and analytics
secrets are the `REDACTED` placeholder (`test_fixture_privacy.py` guards this).

- `connections-2026-12-09.json` — puzzle JSON for 2026-12-09 (id 1399), live-verified 2026-12-09.
- `companion-2026-12-09.html` — Connections Companion page (No. 1277) for that puzzle; its `__preloadedData` holds the four `ExperimentalBlock_Reveal` hint words (GLANCE, REGULATOR, SCALES, STRING) and the artwork URLs (JSON-LD `mediumSquareAt3X` + `og:image` fallback).
- `wordle-2026-12-11.json` — Wordle svc endpoint response for 2026-12-11 (id 2383, solution "zilch", days_since_launch 2001); recorded 2026-12-11. Note: no `status` field on success.
- `wordle-review-2001.html` — Wordle Review article (published 2026-12-10) for that puzzle; its `__preloadedData` holds three `ExperimentalBlock_Reveal` blocks (two clue/answer hints, one spoiler with an empty `answer`) and the `mediumSquareAt3X` artwork JSON-LD.
- `strands-2026-12-12.json` — Strands svc endpoint response for 2026-12-12 (id 1225); recorded 2026-12-12. Credits (`editor`, `constructors`) replaced with placeholders per the privacy rules; everything else verbatim, including `solutions` (694 words) and the answer cell paths.
- `strands-2026-12-16.json` — Strands svc endpoint response for 2026-12-16 (id 1226); recorded 2026-12-16. Theme word `PENNYSAVER` is missing from the source's own `solutions` (the D55 regression case). Credits replaced with placeholders; everything else verbatim.
- `strands-sidekick-1014.html` — Strands Sidekick article (No. 1014, published 2026-12-11 11:00 UTC) for the 2026-12-12 puzzle; used for artwork extraction (`mediumSquareAt3X` JSON-LD + `og:image`). Reader comments are not in the recorded initial HTML (they load client-side) and no staff names appear in it.
- `sudoku-2026-12-21.html` — compacted page shell carrying the recorded `window.gameData` for 2026-12-21 (all three difficulties); research/sudoku-plan.md §1.
- Note: the recorded HTML fixtures carry placeholder (`"Sam"`) values in place of real photographer credits AND commenter names/credits embedded in `__preloadedData` (swept 2026-12-12 across companion, wordle-review, spotlight and sidekick fixtures). `test_fixture_privacy.py` scans secret VALUES only, so real names are not caught by the guard — review must check them, and any re-recorded fixture must strip both secrets and names.