Recorded NYT payloads for tests — tests must never hit live NYT endpoints.

- `connections-2026-12-09.json` — puzzle JSON for 2026-12-09 (id 1399), live-verified 2026-12-09.
- `companion-2026-12-09.html` — full recorded Connections Companion page (No. 1277) for that puzzle; its `__preloadedData` holds the four `ExperimentalBlock_Reveal` hint words (GLANCE, REGULATOR, SCALES, STRING) and the artwork URLs.
- `wordle-2026-12-11.json` — Wordle svc endpoint response for 2026-12-11 (id 2383, solution "zilch", days_since_launch 2001); recorded 2026-12-11. Note: no `status` field on success.
- `wordle-review-2001.html` — full recorded Wordle Review article (published 2026-12-10) for that puzzle; its `__preloadedData` holds three `ExperimentalBlock_Reveal` blocks (two clue/answer hints, one spoiler with an empty `answer`) and the `mediumSquareAt3X` artwork JSON-LD.
- `strands-2026-12-12.json` — Strands svc endpoint response for 2026-12-12 (id 1225); recorded 2026-12-12. Credits (`editor`, `constructors`) replaced with placeholders per the privacy rules; everything else verbatim, including `solutions` (694 words) and the answer cell paths.
- `strands-sidekick-1014.html` — full recorded Strands Sidekick article (No. 1014, published 2026-12-11 11:00 UTC) for the 2026-12-12 puzzle; used for artwork extraction (`mediumSquareAt3X` JSON-LD + `og:image`). Reader comments are not in the recorded initial HTML (they load client-side) and no staff names appear in it.
- Note: recorded HTML fixtures also carry placeholder (`"Sam"`) artwork/staff credits in place of real photographer names. `test_fixture_privacy.py` scans secret VALUES only, so real names are not caught by the guard — review must check them, and any re-recorded fixture must strip both secrets and names.
