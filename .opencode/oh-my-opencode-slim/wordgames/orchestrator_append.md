# Project routing rules — WordGames

Scope this project's work to the right persona and enforce the review gate.

1. Route by work type:
   - Scrape pipeline, FastAPI endpoints, scheduler, auth/OTP, SQLite schema, Docker/Unraid template → `fixer` for a single scoped card; `builder-heavy` when the change spans several modules or is ambiguous.
   - Codebase scouting, puzzle-source endpoint/quirk research, dependency questions → `explorer`.
   - Architecture decisions, debugging, simplification passes → `oracle`.
   - Android Compose UI: game menu, board screen, hint screen, icon/layout polish → `designer`.
   - Acceptance review of any completed card → `card-reviewer`. Never review your own work.
2. Do not mark work complete without a `card-reviewer` verdict (PASS / FAIL / UNVERIFIED). A FAIL or UNVERIFIED means the card is not done.
3. Every card must state its verification commands (server: `pytest`; app: `./gradlew test`) and include tests for the behaviour it changes.
4. Keep changes inside the card's scope. No opportunistic refactors.
5. When a decision is missing, stop and ask — never guess. Record the decision in `AGENTS.md` (append to the decision log with the next free number).
6. Do not modify `C:\Users\dev\OpenCode\Testing\ScreenTime`; it is a read-only pattern reference.
