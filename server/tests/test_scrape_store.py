"""Persistence tests: real temp-file SQLite from conftest — no mocks.

``scrape_date`` runs against httpx.MockTransport serving the recorded
fixtures; the database is the real engine/session from conftest.
"""

import json
from datetime import date
from pathlib import Path

import httpx
from sqlalchemy import func, select

from app import http as http_module
from app import models, scraper

FIXTURES = Path(__file__).parent / "fixtures"
PUZZLE_DATE = date(2026, 12, 9)


def _client() -> httpx.AsyncClient:
    puzzle_bytes = (FIXTURES / "connections-2026-12-09.json").read_bytes()
    companion_bytes = (FIXTURES / "companion-2026-12-09.html").read_bytes()
    companion_html = companion_bytes.decode("utf-8")
    # The artwork URL comes from the real parser over the recorded fixture.
    artwork_url = scraper.parse_companion(companion_html).artwork_url
    routes = {
        scraper.puzzle_url(PUZZLE_DATE): (200, puzzle_bytes),
        scraper.companion_url(PUZZLE_DATE, scraper.companion_number(PUZZLE_DATE)): (
            200,
            companion_bytes,
        ),
        artwork_url: (200, b"\xff\xd8\xff\xe0\x00\x10JFIF\xff\xd9"),  # tiny JPEG payload
    }

    def handler(request: httpx.Request) -> httpx.Response:
        status, body = routes.get(str(request.url), (404, b"not found"))
        return httpx.Response(status, content=body)

    return http_module.make_client(transport=httpx.MockTransport(handler))


async def test_scrape_date_persists_puzzle_categories_words_hints_image(
    session_factory, tmp_path
):
    images_dir = tmp_path / "images"
    async with session_factory() as session:
        result = await scraper.scrape_date(session, _client(), PUZZLE_DATE, images_dir)

    # Result summary.
    assert result.date == PUZZLE_DATE
    assert result.nyt_id == 1399
    assert result.hint_words == ("GLANCE", "REGULATOR", "SCALES", "STRING")
    assert result.image_path.parent == images_dir
    assert result.image_path.exists() and result.image_path.stat().st_size > 0

    async with session_factory() as session:
        puzzle = (await session.execute(select(models.Puzzle))).scalar_one()
        assert puzzle.print_date == "2026-12-09"
        assert puzzle.nyt_id == 1399
        assert puzzle.editor == "Wyna Liu"
        assert json.loads(puzzle.raw_json)["id"] == 1399

        categories = (
            await session.execute(
                select(models.Category).order_by(models.Category.colour_index)
            )
        ).scalars().all()
        assert [c.colour_index for c in categories] == [0, 1, 2, 3]
        assert [c.title for c in categories] == [
            "GLIMPSE",
            "SCUBA GEAR",
            "ZODIAC SYMBOLS",
            "SILLY ___",
        ]

        words = (await session.execute(select(models.Word))).scalars().all()
        assert len(words) == 16
        positions = {w.content: w.board_position for w in words}
        assert positions["GLANCE"] == 15
        assert positions["STRING"] == 1
        assert sorted(positions.values()) == list(range(16))

        # Hint words keyed by their category's colour index.
        hint_words = (await session.execute(select(models.HintWord))).scalars().all()
        assert len(hint_words) == 4
        category_ids = {c.id: c.colour_index for c in categories}
        hint_by_colour = {category_ids[hw.category_id]: hw.word for hw in hint_words}
        assert hint_by_colour == {
            0: "GLANCE",
            1: "REGULATOR",
            2: "SCALES",
            3: "STRING",
        }

        image = (await session.execute(select(models.Image))).scalar_one()
        assert image.path == str(result.image_path)
        assert image.rendition == "mediumSquareAt3X"
        assert image.credit == "Calum Heath"


async def test_scrape_date_is_idempotent(session_factory, tmp_path):
    images_dir = tmp_path / "images"

    async with session_factory() as session:
        first = await scraper.scrape_date(session, _client(), PUZZLE_DATE, images_dir)
    async with session_factory() as session:
        second = await scraper.scrape_date(session, _client(), PUZZLE_DATE, images_dir)

    # Same logical result both times.
    assert second.nyt_id == first.nyt_id
    assert second.hint_words == first.hint_words

    async with session_factory() as session:
        counts = {}
        for model in (
            models.Puzzle,
            models.Category,
            models.Word,
            models.HintWord,
            models.Image,
        ):
            counts[model.__tablename__] = (
                await session.execute(select(func.count()).select_from(model))
            ).scalar_one()

    assert counts == {
        "puzzles": 1,
        "categories": 4,
        "words": 16,
        "hint_words": 4,
        "images": 1,
    }

    # The image file is written once under the temp images dir.
    assert [p.name for p in images_dir.iterdir()] == [first.image_path.name]


async def test_scrape_date_updates_existing_puzzle_fields(session_factory, tmp_path):
    """A re-run replaces rows instead of colliding on unique constraints."""
    images_dir = tmp_path / "images"
    async with session_factory() as session:
        await scraper.scrape_date(session, _client(), PUZZLE_DATE, images_dir)
        # Corrupt a stored title; a re-run must replace it with the fixture value.
        category = (
            await session.execute(
                select(models.Category).where(models.Category.colour_index == 0)
            )
        ).scalar_one()
        category.title = "WRONG TITLE"
        await session.commit()

    async with session_factory() as session:
        await scraper.scrape_date(session, _client(), PUZZLE_DATE, images_dir)

    async with session_factory() as session:
        category = (
            await session.execute(
                select(models.Category).where(models.Category.colour_index == 0)
            )
        ).scalar_one()
        assert category.title == "GLIMPSE"
        words = (
            await session.execute(
                select(func.count()).select_from(models.Word).where(
                    models.Word.category_id == category.id
                )
            )
        ).scalar_one()
        assert words == 4