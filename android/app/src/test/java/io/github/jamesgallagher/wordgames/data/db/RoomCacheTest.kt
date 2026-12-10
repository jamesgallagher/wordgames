package io.github.jamesgallagher.wordgames.data.db

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Real in-memory Room under Robolectric (AGENTS.md D26: SQLite is never
 * mocked) — write/read games + puzzles, freshness timestamps, overwrite on
 * re-fetch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RoomCacheTest {

    private lateinit var db: WordGamesDatabase

    @Before
    fun setUp() {
        db = WordGamesDatabase.inMemory(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun gameEntity(
        key: String,
        order: Int,
        fetchedAt: Long = 1_760_000_000_000L,
        name: String = key.replaceFirstChar { it.uppercase() },
    ) = GameEntity(
        key = key,
        name = name,
        description = "desc $key",
        available = true,
        endpointsJson = "",
        orderIndex = order,
        fetchedAt = fetchedAt,
    )

    @Test
    fun `games are written and read back in server order with freshness timestamps`() =
        runBlocking {
            val dao = db.gameDao()
            val fetchedAt = 1_760_000_000_000L
            // Inserted out of order; reads come back ordered by orderIndex.
            dao.replaceAll(
                listOf(
                    gameEntity("strands", order = 1, fetchedAt = fetchedAt),
                    gameEntity("connections", order = 0, fetchedAt = fetchedAt),
                ),
            )
            val all = dao.getAll()
            assertEquals(listOf("connections", "strands"), all.map { it.key })
            assertEquals(fetchedAt, all.first().fetchedAt)
            assertEquals(2, dao.count())
        }

    @Test
    fun `replaceAll overwrites the previous registry (removed game disappears)`() =
        runBlocking {
            val dao = db.gameDao()
            dao.replaceAll(
                listOf(gameEntity("connections", order = 0), gameEntity("wordle", order = 1)),
            )
            assertEquals(2, dao.count())

            // Re-fetch: wordle is gone from the server, connections renamed.
            dao.replaceAll(listOf(gameEntity("connections", order = 0, name = "Connections v2")))

            val all = dao.getAll()
            assertEquals(1, all.size)
            assertEquals("Connections v2", all.single().name)
        }

    @Test
    fun `puzzles are keyed by date and re-fetch overwrites the payload`() =
        runBlocking {
            val dao = db.puzzleDao()
            val fetchedAt = 1_760_000_000_000L
            dao.upsert(
                PuzzleEntity(
                    date = "2026-12-09",
                    rawJson = TestFixtures.puzzleRaw(),
                    fetchedAt = fetchedAt,
                ),
            )

            val stored = requireNotNull(dao.getByDate("2026-12-09"))
            assertEquals(TestFixtures.puzzleRaw(), stored.rawJson)
            assertEquals(fetchedAt, stored.fetchedAt)
            assertNull(dao.getByDate("2026-12-10"))

            // Overwrite on re-fetch: same key, newer payload + timestamp.
            dao.upsert(
                PuzzleEntity(
                    date = "2026-12-09",
                    rawJson = """{"date":"2026-12-09","categories":[]}""",
                    fetchedAt = fetchedAt + 1,
                ),
            )
            val refreshed = requireNotNull(dao.getByDate("2026-12-09"))
            assertEquals("""{"date":"2026-12-09","categories":[]}""", refreshed.rawJson)
            assertEquals(fetchedAt + 1, refreshed.fetchedAt)
            assertEquals(1, dao.count())
            assertNotNull(dao.getByDate("2026-12-09"))
        }

    @Test
    fun `hints are keyed by date and re-fetch overwrites the payload`() =
        runBlocking {
            val dao = db.hintDao()
            val fetchedAt = 1_760_000_000_000L
            dao.upsert(
                HintEntity(
                    date = "2026-12-09",
                    rawJson = TestFixtures.hintRaw(),
                    fetchedAt = fetchedAt,
                ),
            )

            val stored = requireNotNull(dao.getByDate("2026-12-09"))
            assertEquals(TestFixtures.hintRaw(), stored.rawJson)
            assertEquals(fetchedAt, stored.fetchedAt)
            assertNull(dao.getByDate("2026-12-10"))

            // Overwrite on re-fetch: same key, newer payload + timestamp.
            dao.upsert(
                HintEntity(
                    date = "2026-12-09",
                    rawJson = """{"date":"2026-12-09","hints":[]}""",
                    fetchedAt = fetchedAt + 1,
                ),
            )
            val refreshed = requireNotNull(dao.getByDate("2026-12-09"))
            assertEquals("""{"date":"2026-12-09","hints":[]}""", refreshed.rawJson)
            assertEquals(fetchedAt + 1, refreshed.fetchedAt)
            assertEquals(1, dao.count())
        }

    @Test
    fun `hint reveals persist per date and re-save overwrites the set`() =
        runBlocking {
            val dao = db.hintRevealDao()
            val savedAt = 1_760_000_000_000L
            dao.upsert(HintRevealEntity(date = "2026-12-09", colourIndicesJson = "[0,2]", savedAt = savedAt))

            val stored = requireNotNull(dao.getByDate("2026-12-09"))
            assertEquals("[0,2]", stored.colourIndicesJson)
            assertEquals(savedAt, stored.savedAt)
            assertNull(dao.getByDate("2026-12-10")) // per-date rows

            // Re-save replaces the previous set for the date.
            dao.upsert(HintRevealEntity(date = "2026-12-09", colourIndicesJson = "[1]", savedAt = savedAt + 1))
            assertEquals("[1]", requireNotNull(dao.getByDate("2026-12-09")).colourIndicesJson)
            assertEquals(1, dao.count())
        }

    @Test
    fun `game states persist per date and re-save overwrites the snapshot`() =
        runBlocking {
            val dao = db.gameStateDao()
            val savedAt = 1_760_000_000_000L
            dao.upsert(
                GameStateEntity(
                    date = "2026-12-09",
                    stateJson = """{"selected":[0,10],"mistakes":1,"solvedColourIndices":[],"outcome":"Ongoing"}""",
                    savedAt = savedAt,
                ),
            )

            val stored = requireNotNull(dao.getByDate("2026-12-09"))
            assertTrue(stored.stateJson.contains("\"mistakes\":1"))
            assertEquals(savedAt, stored.savedAt)
            assertNull(dao.getByDate("2026-12-10")) // per-date rows

            // Re-save replaces the previous snapshot for the date.
            dao.upsert(
                GameStateEntity(
                    date = "2026-12-09",
                    stateJson = """{"selected":[],"mistakes":4,"solvedColourIndices":[0,1,2,3],"outcome":"Won"}""",
                    savedAt = savedAt + 1,
                ),
            )
            val refreshed = requireNotNull(dao.getByDate("2026-12-09"))
            assertEquals(
                """{"selected":[],"mistakes":4,"solvedColourIndices":[0,1,2,3],"outcome":"Won"}""",
                refreshed.stateJson,
            )
            assertEquals(1, dao.count())
        }
}
