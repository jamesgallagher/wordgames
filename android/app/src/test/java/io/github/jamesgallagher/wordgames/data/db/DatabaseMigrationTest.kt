package io.github.jamesgallagher.wordgames.data.db

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v1 → v2 migration test (Stage B3), as deep as practical **without adding
 * dependencies** (documented approach per the card):
 *
 * 1. A real file-based SQLite database is seeded with the *exact* v1 schema —
 *    the CREATE TABLE statements from the exported schema `1.json`, the v1
 *    identity hash in `room_master_table`, and real v1 rows — via raw SQL.
 * 2. The database is then opened through the real Room stack with
 *    [MIGRATION_1_2] registered, so Room itself runs the production migration
 *    (the same object [io.github.jamesgallagher.wordgames.di.AppContainer]
 *    registers).
 * 3. Assertions run through the real DAOs: v1 rows must survive untouched,
 *    and the three new v2 tables must be writable/readable.
 *
 * No mocks anywhere (AGENTS.md D26): real SQLite file, real Room, real
 * migration. Fresh-v2 behaviour is covered separately by [RoomCacheTest] and
 * [io.github.jamesgallagher.wordgames.data.repo.HintRepositoryTest] using the
 * in-memory pattern.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DatabaseMigrationTest {

    companion object {
        private const val DB_NAME = "wordgames-migration-test.db"

        // Exact v1 statements from the exported schema 1.json.
        private const val V1_GAMES_SQL =
            "CREATE TABLE IF NOT EXISTS `games` (`key` TEXT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL, `available` INTEGER NOT NULL, `endpointsJson` TEXT NOT NULL, `orderIndex` INTEGER NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))"
        private const val V1_PUZZLES_SQL =
            "CREATE TABLE IF NOT EXISTS `puzzles` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))"

        // v1 identity hash from 1.json's setupQueries.
        private const val V1_IDENTITY_HASH = "25d9d66ea09aecade9f6bb87f528e714"
    }

    @Test
    fun `v1 database migrates to v2 — old rows survive and the new tables work`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val dbFile = context.getDatabasePath(DB_NAME)
        dbFile.delete() // clean slate for this run

        try {
            // 1. Seed a real v1 database with raw SQL (schema + identity hash
            //    + rows), pinned to SQLite version 1 so Room sees an upgrade.
            context.openOrCreateDatabase(DB_NAME, 0, null).use { raw ->
                raw.version = 1
                raw.execSQL(V1_GAMES_SQL)
                raw.execSQL(V1_PUZZLES_SQL)
                raw.execSQL(
                    "CREATE TABLE IF NOT EXISTS room_master_table " +
                        "(id INTEGER PRIMARY KEY,identity_hash TEXT)",
                )
                raw.execSQL(
                    "INSERT OR REPLACE INTO room_master_table (id,identity_hash) " +
                        "VALUES(42, '$V1_IDENTITY_HASH')",
                )
                raw.execSQL(
                    "INSERT INTO games (`key`,name,description,available,endpointsJson,orderIndex,fetchedAt) " +
                        "VALUES ('connections','Connections','daily puzzle',1,'{\"puzzle\":\"/api/puzzle/today\"}',0,1000)",
                )
                raw.execSQL(
                    "INSERT INTO puzzles (date,rawJson,fetchedAt) VALUES ('2026-12-09','{\"date\":\"2026-12-09\"}',1000)",
                )
            }

            // 2. Open through the real Room stack with the production
            //    migration — Room runs MIGRATION_1_2 itself.
            val db = Room.databaseBuilder(context, WordGamesDatabase::class.java, DB_NAME)
                .addMigrations(MIGRATION_1_2)
                .allowMainThreadQueries()
                .build()

            runBlocking {
                // 3a. v1 rows survive, readable through the real DAOs.
                val games = db.gameDao().getAll()
                assertEquals(1, games.size)
                assertEquals("connections", games.single().key)
                assertEquals("Connections", games.single().name)
                val puzzle = db.puzzleDao().getByDate("2026-12-09")
                assertNotNull(puzzle)
                assertEquals("""{"date":"2026-12-09"}""", puzzle!!.rawJson)

                // 3b. The new v2 tables exist and work through the real DAOs.
                db.hintDao().upsert(
                    HintEntity(date = "2026-12-10", rawJson = """{"date":"2026-12-10"}""", fetchedAt = 7L),
                )
                assertEquals("""{"date":"2026-12-10"}""", db.hintDao().getByDate("2026-12-10")?.rawJson)
                assertNull(db.hintDao().getByDate("2026-12-11"))

                db.hintRevealDao().upsert(
                    HintRevealEntity(date = "2026-12-10", colourIndicesJson = "[0,2]", savedAt = 7L),
                )
                assertEquals("[0,2]", db.hintRevealDao().getByDate("2026-12-10")?.colourIndicesJson)

                db.gameStateDao().upsert(
                    GameStateEntity(date = "2026-12-10", stateJson = """{"mistakes":2}""", savedAt = 7L),
                )
                assertEquals("""{"mistakes":2}""", db.gameStateDao().getByDate("2026-12-10")?.stateJson)
            }

            db.close()
        } finally {
            dbFile.delete()
        }
    }
}