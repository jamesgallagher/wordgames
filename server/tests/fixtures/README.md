Recorded NYT payloads for tests — tests must never hit live NYT endpoints.

- `connections-2026-12-09.json` — puzzle JSON for 2026-12-09 (id 1399), live-verified 2026-12-09.
- `companion-2026-12-09.html` — full recorded Connections Companion page (No. 1277) for that puzzle; its `__preloadedData` holds the four `ExperimentalBlock_Reveal` hint words (GLANCE, REGULATOR, SCALES, STRING) and the artwork URLs.
- `wordle-2026-12-11.json` — Wordle svc endpoint response for 2026-12-11 (id 2383, solution "zilch", days_since_launch 2001); recorded 2026-12-11. Note: no `status` field on success.
- `wordle-review-2001.html` — full recorded Wordle Review article (published 2026-12-10) for that puzzle; its `__preloadedData` holds three `ExperimentalBlock_Reveal` blocks (two clue/answer hints, one spoiler with an empty `answer`) and the `mediumSquareAt3X` artwork JSON-LD.
