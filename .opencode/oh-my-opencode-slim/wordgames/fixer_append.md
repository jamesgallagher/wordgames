# Implementation rules — WordGames

1. Every change ships with tests that prove the behaviour it claims.
   - Server: `pytest`. App: `./gradlew test`.
2. Mock only at external boundaries, never at your own module boundaries:
   - **Mock**: puzzle-source HTTP responses, companion-page HTML, Brevo SMTP delivery, image downloads, the clock/scheduler trigger.
   - **Do not mock**: SQLite access, parser logic, game rules, API handlers. Use a real temp SQLite file and recorded fixtures for scraped payloads.
3. Fixtures live under `server/tests/fixtures/` (recorded source JSON + companion HTML). Never hit the live source endpoints from tests.
4. Time-sensitive code must be injectable: puzzle dates and scheduler triggers take a clock/timezone parameter (`Australia/Melbourne`) so DST and the 3 AM roll are testable.
5. Run the card's verification commands and report real output. Never claim a check passed unless you ran it.
6. Report: files changed, tests added, commands run with output, acceptance criteria addressed, anything deliberately left out.
