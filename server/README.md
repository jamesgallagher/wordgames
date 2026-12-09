# Word Games server

FastAPI + SQLAlchemy (aiosqlite) backend for the Word Games app (daily NYT Connections puzzle).
Stage A1 scaffold: schema + health endpoint only. Scraper, scheduler, auth and Docker come in later cards.

## Run

```sh
pip install -e .
uvicorn app.main:create_app --factory
```

## Test

```sh
pip install -e ".[test]"   # pyyaml: parsed by the deploy-artefact tests
python -m pytest -q
```

Tests use a real temp-file SQLite database and recorded fixtures (`tests/fixtures/`); they never hit live NYT endpoints.

## Environment variables

| Variable | Default | Purpose |
|---|---|---|
| `DATABASE_URL` | `sqlite+aiosqlite:///./wordgames.db` | SQLite database URL |
| `DATA_DIR` | `./data` | Data directory |
| `IMAGES_DIR` | `./data/images` | Puzzle hint artwork |
| `RELEASES_DIR` | `./data/releases` | APK releases |
| `SMTP_HOST` / `SMTP_PORT` | — / `587` | Brevo SMTP relay |
| `SMTP_USER` / `SMTP_PASS` | — | Brevo credentials (env only, never committed) |
| `SMTP_FROM` / `SMTP_FROM_NAME` | — | Mailer identity |
| `ADMIN_EMAIL` | — | Scrape-failure alert recipient |
| `JWT_SECRET` | — | Session/JWT signing secret (env only) |
| `PUZZLE_TIMEZONE` | `Australia/Melbourne` | Puzzle "today" timezone |
