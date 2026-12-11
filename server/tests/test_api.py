"""Public API tests (Stage A4, D20: open, no auth).

The puzzle/hint data comes from the **recorded fixture** scraped into the
app's real temp SQLite via ``httpx.MockTransport`` (the same pattern as
``test_scrape_store.py``) — real parsers, real database, no live network,
no mocks of our own logic. Only the clock is injected (Melbourne date).
"""

import hashlib
import json
import os
import re
from datetime import date, datetime, timezone
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest

from app import api, http as http_module, releases, scraper
from app.main import create_app

FIXTURES = Path(__file__).parent / "fixtures"
PUZZLE_DATE = date(2026, 12, 9)
# Melbourne 2026-12-09 10:30 AEDT == 2026-12-08 23:30 UTC.
CLOCK_INSTANT = datetime(2026, 12, 8, 23, 30, tzinfo=timezone.utc)
JPEG_BYTES = b"\xff\xd8\xff\xe0\x00\x10JFIF\xff\xd9"


def _mock_client() -> httpx.AsyncClient:
    """MockTransport client serving the recorded fixtures (test_scrape_store pattern)."""
    puzzle_bytes = (FIXTURES / "connections-2026-12-09.json").read_bytes()
    companion_bytes = (FIXTURES / "companion-2026-12-09.html").read_bytes()
    artwork_url = scraper.parse_companion(companion_bytes.decode("utf-8")).artwork_url
    routes = {
        scraper.puzzle_url(PUZZLE_DATE): (200, puzzle_bytes),
        scraper.companion_url(PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE)): (
            200,
            companion_bytes,
        ),
        artwork_url: (200, JPEG_BYTES),
    }

    def handler(request: httpx.Request) -> httpx.Response:
        status, body = routes.get(str(request.url), (404, b"not found"))
        return httpx.Response(status, content=body)

    return http_module.make_client(transport=httpx.MockTransport(handler))


@pytest.fixture
async def api_env(tmp_path, monkeypatch, make_settings):
    """App over a temp SQLite DB, clock pinned to Melbourne 2026-12-09,
    with the recorded fixture scraped into that DB first."""
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'api-test.db'}"
    monkeypatch.setenv("DATABASE_URL", db_url)
    images_dir = tmp_path / "images"
    releases_dir = tmp_path / "releases"
    settings = make_settings(
        database_url=db_url,
        images_dir=str(images_dir),
        releases_dir=str(releases_dir),
    )
    app = create_app(
        settings_factory=lambda: settings,
        clock_factory=lambda: CLOCK_INSTANT,
    )
    async with app.router.lifespan_context(app):
        # Scrape the fixture into the app's real database (MockTransport only).
        async with app.state.session_factory() as session:
            await scraper.scrape_date(session, _mock_client(), PUZZLE_DATE, images_dir)
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://testserver"
        ) as client:
            yield SimpleNamespace(
                client=client,
                state=app.state,
                images_dir=images_dir,
                releases_dir=releases_dir,
            )


# --- games registry (D13) --------------------------------------------------------


async def test_games_registry_shape(api_env):
    response = await api_env.client.get("/api/games")  # no auth needed (D20)
    assert response.status_code == 200
    data = response.json()
    assert data["registry_version"] == api.REGISTRY_VERSION
    games = data["games"]
    assert isinstance(games, list)
    assert [g["key"] for g in games] == ["connections", "trails"]  # Trails appended (D37)
    connections = games[0]
    assert connections["key"] == "connections"
    assert connections["name"] == "Connections"
    assert connections["available"] is True
    # Future games are additive: each entry carries its own endpoints.
    assert connections["endpoints"]["puzzle"] == "/api/puzzle/{date}"
    assert connections["endpoints"]["hint"] == "/api/hint/{date}"
    trails = games[1]
    assert trails["available"] is True
    assert trails["endpoints"] == {
        "puzzle": "/api/trails/{date}",
        "hint": "/api/trails/{date}/hint",
    }


# --- puzzle endpoints ---------------------------------------------------------------


async def test_puzzle_today_returns_fixture_puzzle(api_env):
    response = await api_env.client.get("/api/puzzle/today")
    assert response.status_code == 200
    data = response.json()
    assert data["date"] == "2026-12-09"
    assert data["nyt_id"] == 1399
    assert data["editor"] == "Wyna Liu"
    categories = data["categories"]
    assert [c["colour_index"] for c in categories] == [0, 1, 2, 3]
    assert [c["title"] for c in categories] == [
        "GLIMPSE",
        "SCUBA GEAR",
        "ZODIAC SYMBOLS",
        "SILLY ___",
    ]
    words = [w for c in categories for w in c["words"]]
    assert len(words) == 16
    positions = {w["content"]: w["board_position"] for w in words}
    assert positions["GLANCE"] == 15
    assert sorted(positions.values()) == list(range(16))


async def test_puzzle_by_date_matches_today(api_env):
    today = await api_env.client.get("/api/puzzle/today")
    explicit = await api_env.client.get("/api/puzzle/2026-12-09")
    assert explicit.status_code == 200
    assert explicit.json() == today.json()


async def test_puzzle_missing_date_is_404(api_env):
    response = await api_env.client.get("/api/puzzle/2026-12-10")
    assert response.status_code == 404


async def test_malformed_dates_are_422(api_env):
    for bad in ("not-a-date", "2026-12-9", "2026-13-40", "20261209"):
        response = await api_env.client.get(f"/api/puzzle/{bad}")
        assert response.status_code == 422, bad


# --- hint endpoint --------------------------------------------------------------------


async def test_hint_returns_four_words_at_colour_indices(api_env):
    response = await api_env.client.get("/api/hint/2026-12-09")
    assert response.status_code == 200
    data = response.json()
    assert data["date"] == "2026-12-09"
    # NYT's exact words (D11) mapped to colour indices 0=Yellow…3=Purple (D5).
    assert data["hints"] == [
        {"colour_index": 0, "word": "GLANCE"},
        {"colour_index": 1, "word": "REGULATOR"},
        {"colour_index": 2, "word": "SCALES"},
        {"colour_index": 3, "word": "STRING"},
    ]
    assert data["image_url"] == "/api/hint/2026-12-09/image"


async def test_hint_artwork_served_from_images_dir(api_env):
    response = await api_env.client.get("/api/hint/2026-12-09/image")
    assert response.status_code == 200
    assert response.headers["content-type"].startswith("image/")
    assert response.content == JPEG_BYTES


async def test_hint_missing_date_404(api_env):
    response = await api_env.client.get("/api/hint/2026-12-10")
    assert response.status_code == 404


# --- app version + download -------------------------------------------------------------


def _publish(env, version_code: int, version_name: str, data: bytes = b"fake-apk-bytes") -> str:
    """Publish like deploy/publish-apk.ps1 / the admin upload: the real
    ``releases.publish_release`` (APK first, manifest last, older APKs gone)."""
    sha = hashlib.sha256(data).hexdigest()
    release = releases.publish_release(env.releases_dir, data, version_code, version_name, sha)
    return release.file


def _write_manifest(env, manifest: object) -> None:
    env.releases_dir.mkdir(parents=True, exist_ok=True)
    (env.releases_dir / releases.MANIFEST_NAME).write_text(json.dumps(manifest))


async def test_app_version_404_then_200(api_env):
    response = await api_env.client.get("/api/app/version")
    assert response.status_code == 404

    data = b"apk-one"
    _publish(api_env, 1, "1.0", data)
    response = await api_env.client.get("/api/app/version")
    assert response.status_code == 200
    assert response.json() == {
        "version_code": 1,
        "version_name": "1.0",
        "file": "wordgames-1.apk",
        "sha256": hashlib.sha256(data).hexdigest(),
        "size_bytes": len(data),
    }

    # A new publish replaces it — no restart, read on every request.
    _publish(api_env, 2, "1.1", b"apk-two")
    response = await api_env.client.get("/api/app/version")
    assert response.status_code == 200
    assert response.json()["version_code"] == 2
    assert response.json()["file"] == "wordgames-2.apk"


async def test_publish_keeps_a_single_apk(api_env):
    _publish(api_env, 1, "1.0", b"apk-one")
    _publish(api_env, 2, "1.1", b"apk-two")
    (api_env.releases_dir / "stray-old.apk").write_bytes(b"stray")
    _publish(api_env, 3, "1.2", b"apk-three")
    apks = sorted(p.name for p in api_env.releases_dir.glob("*.apk"))
    assert apks == ["wordgames-3.apk"]
    assert not list(api_env.releases_dir.glob("*.new"))
    manifest = json.loads((api_env.releases_dir / releases.MANIFEST_NAME).read_text())
    assert manifest == {
        "versionCode": 3,
        "versionName": "1.2",
        "file": "wordgames-3.apk",
        "sha256": hashlib.sha256(b"apk-three").hexdigest(),
        "sizeBytes": len(b"apk-three"),
    }


async def test_download_page_no_release(api_env):
    response = await api_env.client.get("/download")
    assert response.status_code == 200
    assert "text/html" in response.headers["content-type"]
    assert "No release yet" in response.text
    response = await api_env.client.get("/download/apk")
    assert response.status_code == 404


async def test_download_page_shows_published_version(api_env):
    data = b"x" * 3 * 1024 * 1024
    _publish(api_env, 3, "1.2", data)
    response = await api_env.client.get("/download")
    assert response.status_code == 200
    assert response.headers["cache-control"] == "no-store"
    assert 'href="/download/apk"' in response.text
    assert "Version <strong>1.2</strong> (build 3)" in response.text
    assert "3.0 MB" in response.text
    assert hashlib.sha256(data).hexdigest() in response.text


async def test_download_page_escapes_version_name(api_env):
    _publish(api_env, 4, "<b>1.3</b>")
    response = await api_env.client.get("/download")
    assert "<b>1.3</b>" not in response.text
    assert "&lt;b&gt;1.3&lt;/b&gt;" in response.text


async def test_download_apk_serves_current_file_with_versioned_name(api_env):
    _publish(api_env, 3, "1.2", b"apk-three")
    response = await api_env.client.get("/download/apk")
    assert response.status_code == 200
    assert response.headers["content-type"].startswith("application/vnd.android")
    assert 'filename="WordGames-1.2.apk"' in response.headers["content-disposition"]
    assert response.content == b"apk-three"

    _publish(api_env, 4, "1.3", b"apk-four")
    response = await api_env.client.get("/download/apk")
    assert response.content == b"apk-four"
    assert 'filename="WordGames-1.3.apk"' in response.headers["content-disposition"]


async def test_release_file_served(api_env):
    file = _publish(api_env, 3, "1.2", b"fake-apk-bytes")
    response = await api_env.client.get(f"/releases/{file}")
    assert response.status_code == 200
    assert response.headers["content-type"].startswith("application/vnd.android")
    assert response.content == b"fake-apk-bytes"

    # Anything but the published APK → 404, even a file sitting in the dir.
    (api_env.releases_dir / "other.apk").write_bytes(b"other")
    for name in ("nope.apk", "other.apk", releases.MANIFEST_NAME):
        response = await api_env.client.get(f"/releases/{name}")
        assert response.status_code == 404, name


@pytest.mark.parametrize(
    "manifest",
    [
        "not json at all",
        [],
        {"versionCode": 1, "versionName": "1.0", "file": "wordgames-1.apk", "sha256": "a" * 64},
        {"versionCode": 0, "versionName": "1.0", "file": "wordgames-1.apk", "sha256": "a" * 64, "sizeBytes": 1},
        {"versionCode": True, "versionName": "1.0", "file": "wordgames-1.apk", "sha256": "a" * 64, "sizeBytes": 1},
        {"versionCode": 1, "versionName": "", "file": "wordgames-1.apk", "sha256": "a" * 64, "sizeBytes": 1},
        {"versionCode": 1, "versionName": "1.0", "file": "../outside.apk", "sha256": "a" * 64, "sizeBytes": 1},
        {"versionCode": 1, "versionName": "1.0", "file": "wordgames-1.exe", "sha256": "a" * 64, "sizeBytes": 1},
        {"versionCode": 1, "versionName": "1.0", "file": "wordgames-1.apk", "sha256": "XYZ", "sizeBytes": 1},
        {"versionCode": 1, "versionName": "1.0", "file": "missing.apk", "sha256": "a" * 64, "sizeBytes": 1},
    ],
)
async def test_invalid_or_dangling_manifest_means_no_release(api_env, manifest):
    api_env.releases_dir.mkdir(parents=True, exist_ok=True)
    (api_env.releases_dir / "wordgames-1.apk").write_bytes(b"apk")
    if isinstance(manifest, str):
        (api_env.releases_dir / releases.MANIFEST_NAME).write_text(manifest)
    else:
        _write_manifest(api_env, manifest)
    assert (await api_env.client.get("/api/app/version")).status_code == 404
    assert "No release yet" in (await api_env.client.get("/download")).text
    assert (await api_env.client.get("/download/apk")).status_code == 404
    assert (await api_env.client.get("/releases/wordgames-1.apk")).status_code == 404


async def test_release_file_encoded_traversal_is_404(api_env):
    """Encoded traversal stays rejected even though it decodes to a basename
    that differs from the raw path parameter."""
    _publish(api_env, 1, "1.0")
    outside = api_env.images_dir.parent / "outside.apk"
    outside.write_bytes(b"outside-secret")
    for attempt in ("..%2Foutside.apk", "%2E%2E%2Foutside.apk", "..%5Coutside.apk"):
        response = await api_env.client.get(f"/releases/{attempt}")
        assert response.status_code == 404, attempt
        assert response.content != b"outside-secret", attempt


async def test_manifest_naming_symlink_escape_is_no_release(api_env):
    """A manifest naming a symlink in the releases dir that points outside it
    is treated as no release (symlinks are resolved before containment)."""
    releases_dir = api_env.releases_dir
    releases_dir.mkdir(parents=True, exist_ok=True)
    outside = api_env.images_dir.parent / "outside-secret.apk"
    outside.write_bytes(b"outside-secret")
    link = releases_dir / "escape.apk"
    try:
        link.symlink_to(outside)
    except (OSError, NotImplementedError) as exc:  # Windows without symlink rights
        pytest.skip(f"symlinks unavailable on this platform: {exc}")
    _write_manifest(
        api_env,
        {"versionCode": 1, "versionName": "1.0", "file": "escape.apk", "sha256": "a" * 64, "sizeBytes": 14},
    )
    for path in ("/releases/escape.apk", "/download/apk"):
        response = await api_env.client.get(path)
        assert response.status_code == 404, path
        assert response.content != b"outside-secret", path


def test_resolve_release_file_containment(tmp_path):
    """Direct containment check: only real files under the resolved root pass."""
    root = tmp_path / "releases"
    root.mkdir()
    inside = root / "ok.apk"
    inside.write_bytes(b"ok")
    (tmp_path / "outside.apk").write_bytes(b"outside")

    resolve = releases.resolve_release_file
    assert resolve(root, "ok.apk") == Path(os.path.realpath(inside))
    assert resolve(root, "missing.apk") is None
    assert resolve(root, ".") is None
    assert resolve(root, "..") is None
    assert resolve(root, "../outside.apk") is None
    assert resolve(root, "sub/../../outside.apk") is None


# --- public rate limiting --------------------------------------------------------------


async def test_public_rate_limit(api_env):
    limit = api.PUBLIC_REQUESTS_PER_HOUR
    for i in range(limit):
        response = await api_env.client.get("/api/games")
        assert response.status_code == 200, i
    response = await api_env.client.get("/api/games")
    assert response.status_code == 429
