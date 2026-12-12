package io.github.jamesgallagher.wordgames.data.db

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        // Descriptive name is safe: the Gradle test config points Windows
        // unit-test JVMs at a short java.io.tmpdir, so Robolectric's temp dir
        // (which embeds the test-method name) never approaches MAX_PATH even
        // with Room's journal/wal suffixes — the rule-6 class fix for
        // robolectric/robolectric#3838, not a per-test workaround.
        private const val V2_DB_NAME = "wordgames-migration-v2v3-test.db"
        private const val V3_DB_NAME = "wordgames-migration-v3v4-test.db"

        // Exact v1 statements from the exported schema 1.json.
        private const val V1_GAMES_SQL =
            "CREATE TABLE IF NOT EXISTS `games` (`key` TEXT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL, `available` INTEGER NOT NULL, `endpointsJson` TEXT NOT NULL, `orderIndex` INTEGER NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))"
        private const val V1_PUZZLES_SQL =
            "CREATE TABLE IF NOT EXISTS `puzzles` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))"

        // v1 identity hash from 1.json's setupQueries.
        private const val V1_IDENTITY_HASH = "25d9d66ea09aecade9f6bb87f528e714"

        // v2 identity hash from the exported schema 2.json (the schema after
        // MIGRATION_1_2: games, puzzles, hints, hint_reveals, game_states).
        private const val V2_IDENTITY_HASH = "595459a666d87522f7cbaef18cc01eef"

        // v3 identity hash from the exported schema 3.json (the schema after
        // MIGRATION_2_3: the v2 tables + the four Wordle tables).
        private const val V3_IDENTITY_HASH = "9fe845d98de67535ed9fd658bf3e727f"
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
            //    migrations — Room runs MIGRATION_1_2 then MIGRATION_2_3 then
            //    MIGRATION_3_4 itself (the database is now v4, so a v1 install
            //    upgrades all the way).
            val db = Room.databaseBuilder(context, WordGamesDatabase::class.java, DB_NAME)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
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

                // 3c. The v3 Wordle tables exist and work through the real DAOs
                //     (the full v1 → v2 → v3 → v4 path an upgraded install
                //     takes; the v4 Trails tables are covered by the v3 → v4
                //     test below).
                db.wordlePuzzleDao().upsert(
                    WordlePuzzleEntity(
                        date = "2026-12-10",
                        rawJson = """{"date":"2026-12-10","solution":"ZILCH"}""",
                        fetchedAt = 7L,
                    ),
                )
                assertEquals(
                    """{"date":"2026-12-10","solution":"ZILCH"}""",
                    db.wordlePuzzleDao().getByDate("2026-12-10")?.rawJson,
                )
            }

            db.close()
        } finally {
            dbFile.delete()
        }
    }

    /**
     * v2 → v3 migration test (W2 — Android Wordle foundation), mirroring the
     * v1 → v2 test above as deeply as practical without new dependencies
     * (AGENTS.md D26: real file-based SQLite, real Room, real migration — no
     * mocks):
     *
     * 1. A real file-based database is seeded with the *exact* v2 schema (the
     *    v1 tables + the [MIGRATION_1_2_STATEMENTS]), the v2 identity hash from
     *    the exported schema `2.json`, and real v2 rows — via raw SQL.
     * 2. The database is opened through the real Room stack with the production
     *    migrations registered, so Room itself runs [MIGRATION_2_3] then
     *    [MIGRATION_3_4] (the same objects
     *    [io.github.jamesgallagher.wordgames.di.AppContainer] registers).
     * 3. Assertions: the migration's statements are exactly the four Wordle
     *    tables; existing v2 rows survive untouched; the new tables carry the
     *    exact generic opaque-JSON schema (date PK + JSON payload + timestamp)
     *    and work through the real DAOs.
     */
    @Test
    fun `v2 migrates to v3 keeping rows and Wordle tables`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val dbFile = context.getDatabasePath(V2_DB_NAME)
        dbFile.delete() // clean slate for this run

        try {
            // 1. Seed a real v2 database with raw SQL: the exact v2 schema
            //    (v1 tables + MIGRATION_1_2), the v2 identity hash, and real v2
            //    rows — pinned to SQLite version 2 so Room sees an upgrade to 3.
            context.openOrCreateDatabase(V2_DB_NAME, 0, null).use { raw ->
                raw.version = 2
                raw.execSQL(V1_GAMES_SQL)
                raw.execSQL(V1_PUZZLES_SQL)
                MIGRATION_1_2_STATEMENTS.forEach { raw.execSQL(it) }
                raw.execSQL(
                    "CREATE TABLE IF NOT EXISTS room_master_table " +
                        "(id INTEGER PRIMARY KEY,identity_hash TEXT)",
                )
                raw.execSQL(
                    "INSERT OR REPLACE INTO room_master_table (id,identity_hash) " +
                        "VALUES(42, '$V2_IDENTITY_HASH')",
                )
                // Real v2 rows across the shipped Connections tables.
                raw.execSQL(
                    "INSERT INTO games (`key`,name,description,available,endpointsJson,orderIndex,fetchedAt) " +
                        "VALUES ('connections','Connections','daily puzzle',1,'{\"puzzle\":\"/api/puzzle/today\"}',0,1000)",
                )
                raw.execSQL(
                    "INSERT INTO puzzles (date,rawJson,fetchedAt) " +
                        "VALUES ('2026-12-09','{\"date\":\"2026-12-09\"}',1000)",
                )
                raw.execSQL(
                    "INSERT INTO hints (date,rawJson,fetchedAt) " +
                        "VALUES ('2026-12-09','{\"date\":\"2026-12-09\"}',1000)",
                )
                raw.execSQL(
                    "INSERT INTO hint_reveals (date,colourIndicesJson,savedAt) " +
                        "VALUES ('2026-12-09','[0,2]',1000)",
                )
                raw.execSQL(
                    "INSERT INTO game_states (date,stateJson,savedAt) " +
                        "VALUES ('2026-12-09','{\"mistakes\":2}',1000)",
                )
            }

            // 2. Open through the real Room stack with the production
            //    migrations — Room sees version 2 and runs MIGRATION_2_3 then
            //    MIGRATION_3_4 itself.
            val db = Room.databaseBuilder(context, WordGamesDatabase::class.java, V2_DB_NAME)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .allowMainThreadQueries()
                .build()

            runBlocking {
                // 3a. The migration's statements are exactly the four Wordle
                //     tables (pinned so any schema drift fails the test).
                assertEquals(
                    listOf(
                        "CREATE TABLE IF NOT EXISTS `wordle_puzzles` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
                        "CREATE TABLE IF NOT EXISTS `wordle_hints` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
                        "CREATE TABLE IF NOT EXISTS `wordle_game_states` (`date` TEXT NOT NULL, `stateJson` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
                        "CREATE TABLE IF NOT EXISTS `wordle_hint_reveals` (`date` TEXT NOT NULL, `revealedJson` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
                    ),
                    MIGRATION_2_3_STATEMENTS,
                )

                // 3b. Existing v2 rows survive, readable through the real DAOs.
                assertEquals(1, db.gameDao().getAll().size)
                assertNotNull(db.puzzleDao().getByDate("2026-12-09"))
                assertNotNull(db.hintDao().getByDate("2026-12-09"))
                assertEquals("[0,2]", db.hintRevealDao().getByDate("2026-12-09")?.colourIndicesJson)
                assertEquals("""{"mistakes":2}""", db.gameStateDao().getByDate("2026-12-09")?.stateJson)

                // 3c. The four new v3 tables carry the exact generic schema and
                //     work through the real DAOs.
                assertOpaqueJsonTable(db, "wordle_puzzles", "rawJson", "fetchedAt")
                assertOpaqueJsonTable(db, "wordle_hints", "rawJson", "fetchedAt")
                assertOpaqueJsonTable(db, "wordle_game_states", "stateJson", "savedAt")
                assertOpaqueJsonTable(db, "wordle_hint_reveals", "revealedJson", "savedAt")

                db.wordlePuzzleDao().upsert(
                    WordlePuzzleEntity(
                        date = "2026-12-09",
                        rawJson = """{"date":"2026-12-09","solution":"ZILCH"}""",
                        fetchedAt = 7L,
                    ),
                )
                assertEquals(
                    """{"date":"2026-12-09","solution":"ZILCH"}""",
                    db.wordlePuzzleDao().getByDate("2026-12-09")?.rawJson,
                )

                db.wordleHintDao().upsert(
                    WordleHintEntity(date = "2026-12-09", rawJson = """{"date":"2026-12-09"}""", fetchedAt = 7L),
                )
                assertEquals("""{"date":"2026-12-09"}""", db.wordleHintDao().getByDate("2026-12-09")?.rawJson)

                db.wordleGameStateDao().upsert(
                    WordleGameStateEntity(date = "2026-12-09", stateJson = """{"guesses":3}""", savedAt = 7L),
                )
                assertEquals("""{"guesses":3}""", db.wordleGameStateDao().getByDate("2026-12-09")?.stateJson)

                db.wordleHintRevealDao().upsert(
                    WordleHintRevealEntity(date = "2026-12-09", revealedJson = "[0,1]", savedAt = 7L),
                )
                assertEquals("[0,1]", db.wordleHintRevealDao().getByDate("2026-12-09")?.revealedJson)
            }

            db.close()
        } finally {
            dbFile.delete()
        }
    }

    /**
     * v3 → v4 migration test (T2 — Trails app foundation), mirroring the
     * v2 → v3 test above as deeply as practical without new dependencies
     * (AGENTS.md D26: real file-based SQLite, real Room, real migration — no
     * mocks):
     *
     * 1. A real file-based database is seeded with the *exact* v3 schema (the
     *    v1 tables + [MIGRATION_1_2_STATEMENTS] + [MIGRATION_2_3_STATEMENTS]),
     *    the v3 identity hash from the exported schema `3.json`, and real v3
     *    rows — via raw SQL.
     * 2. The database is opened through the real Room stack with the production
     *    migrations registered, so Room itself runs [MIGRATION_3_4] (the same
     *    object [io.github.jamesgallagher.wordgames.di.AppContainer] registers).
     * 3. Assertions: the migration's statements are exactly the three Trails
     *    tables; existing v3 rows survive untouched; the new tables carry the
     *    exact generic opaque-JSON schema (date PK + JSON payload + timestamp)
     *    and work through the real DAOs.
     */
    @Test
    fun `v3 migrates to v4 keeping rows and Trails tables`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val dbFile = context.getDatabasePath(V3_DB_NAME)
        dbFile.delete() // clean slate for this run

        try {
            // 1. Seed a real v3 database with raw SQL: the exact v3 schema
            //    (v1 tables + MIGRATION_1_2 + MIGRATION_2_3), the v3 identity
            //    hash, and real v3 rows — pinned to SQLite version 3 so Room
            //    sees an upgrade to 4.
            context.openOrCreateDatabase(V3_DB_NAME, 0, null).use { raw ->
                raw.version = 3
                raw.execSQL(V1_GAMES_SQL)
                raw.execSQL(V1_PUZZLES_SQL)
                MIGRATION_1_2_STATEMENTS.forEach { raw.execSQL(it) }
                MIGRATION_2_3_STATEMENTS.forEach { raw.execSQL(it) }
                raw.execSQL(
                    "CREATE TABLE IF NOT EXISTS room_master_table " +
                        "(id INTEGER PRIMARY KEY,identity_hash TEXT)",
                )
                raw.execSQL(
                    "INSERT OR REPLACE INTO room_master_table (id,identity_hash) " +
                        "VALUES(42, '$V3_IDENTITY_HASH')",
                )
                // Real v3 rows across the shipped Connections and Wordle tables.
                raw.execSQL(
                    "INSERT INTO games (`key`,name,description,available,endpointsJson,orderIndex,fetchedAt) " +
                        "VALUES ('connections','Connections','daily puzzle',1,'{\"puzzle\":\"/api/puzzle/today\"}',0,1000)",
                )
                raw.execSQL(
                    "INSERT INTO puzzles (date,rawJson,fetchedAt) " +
                        "VALUES ('2026-12-09','{\"date\":\"2026-12-09\"}',1000)",
                )
                raw.execSQL(
                    "INSERT INTO hints (date,rawJson,fetchedAt) " +
                        "VALUES ('2026-12-09','{\"date\":\"2026-12-09\"}',1000)",
                )
                raw.execSQL(
                    "INSERT INTO hint_reveals (date,colourIndicesJson,savedAt) " +
                        "VALUES ('2026-12-09','[0,2]',1000)",
                )
                raw.execSQL(
                    "INSERT INTO game_states (date,stateJson,savedAt) " +
                        "VALUES ('2026-12-09','{\"mistakes\":2}',1000)",
                )
                raw.execSQL(
                    "INSERT INTO wordle_puzzles (date,rawJson,fetchedAt) " +
                        "VALUES ('2026-12-09','{\"date\":\"2026-12-09\",\"solution\":\"ZILCH\"}',1000)",
                )
                raw.execSQL(
                    "INSERT INTO wordle_hints (date,rawJson,fetchedAt) " +
                        "VALUES ('2026-12-09','{\"date\":\"2026-12-09\"}',1000)",
                )
                raw.execSQL(
                    "INSERT INTO wordle_game_states (date,stateJson,savedAt) " +
                        "VALUES ('2026-12-09','{\"guesses\":3}',1000)",
                )
                raw.execSQL(
                    "INSERT INTO wordle_hint_reveals (date,revealedJson,savedAt) " +
                        "VALUES ('2026-12-09','[0,1]',1000)",
                )
            }

            // 2. Open through the real Room stack with the production
            //    migrations — Room sees version 3 and runs MIGRATION_3_4 itself.
            val db = Room.databaseBuilder(context, WordGamesDatabase::class.java, V3_DB_NAME)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .allowMainThreadQueries()
                .build()

            runBlocking {
                // 3a. The migration's statements are exactly the three Trails
                //     tables (pinned so any schema drift fails the test).
                assertEquals(
                    listOf(
                        "CREATE TABLE IF NOT EXISTS `trails_puzzles` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
                        "CREATE TABLE IF NOT EXISTS `trails_hints` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
                        "CREATE TABLE IF NOT EXISTS `trails_game_states` (`date` TEXT NOT NULL, `stateJson` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
                    ),
                    MIGRATION_3_4_STATEMENTS,
                )

                // 3b. Existing v3 rows survive, readable through the real DAOs.
                assertEquals(1, db.gameDao().getAll().size)
                assertNotNull(db.puzzleDao().getByDate("2026-12-09"))
                assertNotNull(db.hintDao().getByDate("2026-12-09"))
                assertEquals("[0,2]", db.hintRevealDao().getByDate("2026-12-09")?.colourIndicesJson)
                assertEquals("""{"mistakes":2}""", db.gameStateDao().getByDate("2026-12-09")?.stateJson)
                assertNotNull(db.wordlePuzzleDao().getByDate("2026-12-09"))
                assertNotNull(db.wordleHintDao().getByDate("2026-12-09"))
                assertEquals("""{"guesses":3}""", db.wordleGameStateDao().getByDate("2026-12-09")?.stateJson)
                assertEquals("[0,1]", db.wordleHintRevealDao().getByDate("2026-12-09")?.revealedJson)

                // 3c. The three new v4 tables carry the exact generic schema and
                //     work through the real DAOs.
                assertOpaqueJsonTable(db, "trails_puzzles", "rawJson", "fetchedAt")
                assertOpaqueJsonTable(db, "trails_hints", "rawJson", "fetchedAt")
                assertOpaqueJsonTable(db, "trails_game_states", "stateJson", "savedAt")

                db.trailsPuzzleDao().upsert(
                    TrailsPuzzleEntity(
                        date = "2026-12-09",
                        rawJson = """{"date":"2026-12-09","number":1}""",
                        fetchedAt = 7L,
                    ),
                )
                assertEquals(
                    """{"date":"2026-12-09","number":1}""",
                    db.trailsPuzzleDao().getByDate("2026-12-09")?.rawJson,
                )

                db.trailsHintDao().upsert(
                    TrailsHintEntity(date = "2026-12-09", rawJson = """{"date":"2026-12-09"}""", fetchedAt = 7L),
                )
                assertEquals("""{"date":"2026-12-09"}""", db.trailsHintDao().getByDate("2026-12-09")?.rawJson)

                db.trailsGameStateDao().upsert(
                    TrailsGameStateEntity(date = "2026-12-09", stateJson = """{"found":["STORM"]}""", savedAt = 7L),
                )
                assertEquals(
                    """{"found":["STORM"]}""",
                    db.trailsGameStateDao().getByDate("2026-12-09")?.stateJson,
                )
            }

            db.close()
        } finally {
            dbFile.delete()
        }
    }

    /**
     * Asserts a migrated table has exactly the generic opaque-JSON schema the
     * Wordle tables share: a `date` TEXT primary key (not null), one JSON
     * payload column ([payloadColumn], TEXT) and one timestamp column
     * ([timestampColumn], INTEGER) — and nothing else. Reads the live schema
     * through SQLite's `PRAGMA table_info` (real DB, never mocked — D26).
     */
    private fun assertOpaqueJsonTable(
        db: WordGamesDatabase,
        table: String,
        payloadColumn: String,
        timestampColumn: String,
    ) {
        val cursor = db.openHelper.readableDatabase.query("PRAGMA table_info(`$table`)")
        val columns = mutableListOf<String>()
        var sawDatePk = false
        try {
            // PRAGMA table_info columns: cid, name, type, notnull, dflt_value, pk
            while (cursor.moveToNext()) {
                val name = cursor.getString(1)
                val type = cursor.getString(2)
                val notNull = cursor.getInt(3) == 1
                val pk = cursor.getInt(5) == 1
                columns += name
                if (name == "date") {
                    assertEquals("date must be TEXT", "TEXT", type)
                    assertTrue("date must be NOT NULL", notNull)
                    assertTrue("date must be the primary key", pk)
                    sawDatePk = true
                }
            }
        } finally {
            cursor.close()
        }
        assertTrue("$table is missing the date primary key", sawDatePk)
        assertTrue("$table is missing the payload column $payloadColumn", columns.contains(payloadColumn))
        assertTrue("$table is missing the timestamp column $timestampColumn", columns.contains(timestampColumn))
        assertEquals(
            "$table must be exactly date + payload + timestamp",
            3,
            columns.size,
        )
    }
}