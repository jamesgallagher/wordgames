package io.github.jamesgallagher.wordgames.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration

/**
 * One cached registry entry. [endpointsJson] stores the endpoint map
 * re-encoded from the DTO the app reads (puzzle + hint); unknown endpoint keys
 * are dropped on the round-trip (D13).
 * [fetchedAt] is epoch millis from the injected clock (freshness indicator).
 */
@Entity(tableName = "games")
data class GameEntity(
    @PrimaryKey val key: String,
    val name: String,
    val description: String,
    val available: Boolean,
    val endpointsJson: String,
    /** Server list order — the menu renders the registry in this order. */
    val orderIndex: Int,
    val fetchedAt: Long,
)

/**
 * One cached puzzle payload, keyed by the Melbourne date string
 * (``YYYY-MM-DD``). The known wire payload is stored re-encoded from the DTO
 * and decoded on read; the fields the DTO declares round-trip, unknown fields
 * are dropped.
 */
@Entity(tableName = "puzzles")
data class PuzzleEntity(
    @PrimaryKey val date: String,
    val rawJson: String,
    val fetchedAt: Long,
)

/**
 * One cached hint payload (Stage B3 / D7), keyed by the Melbourne date. The
 * known wire payload is stored re-encoded from the DTO — the four reveal words
 * keyed by ``colour_index`` (a null word means NYT has not published it) plus
 * the artwork URL round-trip through the cache; unknown fields are dropped.
 */
@Entity(tableName = "hints")
data class HintEntity(
    @PrimaryKey val date: String,
    val rawJson: String,
    val fetchedAt: Long,
)

/**
 * Local user state (D30): the hint-screen reveal flags for one date — the
 * colour indices whose word the player has revealed. Persisted so reopening
 * the screen the same day shows previously revealed words. Kept in its own
 * table (same mechanism as [GameStateEntity], separate row) because the write
 * cadence differs from the server payload caches and from the game state.
 */
@Entity(tableName = "hint_reveals")
data class HintRevealEntity(
    @PrimaryKey val date: String,
    /** JSON array of revealed colour indices (0–3). */
    val colourIndicesJson: String,
    val savedAt: Long,
)

/**
 * Local user state (D30): the in-progress Connections game for one Melbourne
 * date — selection, mistakes count, solved categories and outcome. Feedback
 * is deliberately NOT part of the persisted payload (it is transient). The
 * payload is the [io.github.jamesgallagher.wordgames.data.repo.SavedGameState]
 * JSON; [savedAt] is epoch millis from the injected clock.
 */
@Entity(tableName = "game_states")
data class GameStateEntity(
    @PrimaryKey val date: String,
    val stateJson: String,
    val savedAt: Long,
)

// ---------------------------------------------------------------------------
// Wordle tables (W2 migration 2→3). The shipped Connections tables above are
// NOT re-keyed or altered (D30 migration discipline): Wordle gets its own
// per-date tables so a second game can coexist on the same Melbourne puzzle
// date. The puzzle/hint caches store the known wire payload re-encoded from
// the DTO (decoded on read; unknown fields dropped); the game-state and
// hint-reveal tables use the same generic opaque-JSON
// schema as their Connections counterparts (date PK + a JSON payload column +
// a timestamp) so W3 (engine) and W5 (hint screen) persist into them without
// this card forcing a Wordle payload shape (the state codec belongs to W3).
// ---------------------------------------------------------------------------

/**
 * One cached Wordle puzzle payload, keyed by the Melbourne date
 * (``YYYY-MM-DD``). The known wire payload is stored re-encoded from the DTO
 * and decoded on read; the fields the DTO declares round-trip, unknown fields
 * are dropped.
 */
@Entity(tableName = "wordle_puzzles")
data class WordlePuzzleEntity(
    @PrimaryKey val date: String,
    val rawJson: String,
    val fetchedAt: Long,
)

/**
 * One cached Wordle hint payload (clues + spoiler + artwork URL), keyed by the
 * Melbourne date. Known wire payload stored re-encoded from the DTO (W5 hint
 * screen / D7); unknown fields are dropped.
 */
@Entity(tableName = "wordle_hints")
data class WordleHintEntity(
    @PrimaryKey val date: String,
    val rawJson: String,
    val fetchedAt: Long,
)

/**
 * Local user state (D30): the in-progress Wordle game for one Melbourne date.
 * Generic opaque-JSON schema mirroring [GameStateEntity] — [stateJson] is the
 * engine snapshot payload, whose shape is defined by W3's Wordle state codec
 * (not by this card). [savedAt] is epoch millis from the injected clock.
 */
@Entity(tableName = "wordle_game_states")
data class WordleGameStateEntity(
    @PrimaryKey val date: String,
    val stateJson: String,
    val savedAt: Long,
)

/**
 * Local user state (D30): the Wordle hint-screen reveal flags for one date.
 * Generic opaque-JSON schema mirroring [HintRevealEntity]'s separate-row
 * mechanism — [revealedJson] is the revealed-hint payload, whose shape is
 * defined by W5 (not by this card). Kept in its own table because the write
 * cadence differs from the server payload caches and from the game state.
 */
@Entity(tableName = "wordle_hint_reveals")
data class WordleHintRevealEntity(
    @PrimaryKey val date: String,
    val revealedJson: String,
    val savedAt: Long,
)

// ---------------------------------------------------------------------------
// Trails tables (T2 migration 3→4). Same discipline as the Wordle tables:
// Trails gets its own per-date tables so the third game coexists on the same
// Melbourne puzzle date without touching any shipped table. The puzzle/hint
// caches store the known wire payload re-encoded from the DTO (parse on read;
// unknown fields dropped); the game-state
// table uses the same generic opaque-JSON schema (date PK + JSON payload +
// timestamp) — the Trails state codec (TrailsGameStateCodec) defines what goes
// inside it. There is no trails hint-reveal table: the T2 persistence list
// (handover/trails-data-store.md) does not include hint-screen reveal flags —
// T5 defines that shape when the hint screen ships.
// ---------------------------------------------------------------------------

/**
 * One cached Trails puzzle payload, keyed by the Melbourne date
 * (``YYYY-MM-DD``). The known wire payload is stored re-encoded from the DTO
 * and decoded on read; the fields the DTO declares round-trip, unknown fields
 * are dropped.
 */
@Entity(tableName = "trails_puzzles")
data class TrailsPuzzleEntity(
    @PrimaryKey val date: String,
    val rawJson: String,
    val fetchedAt: Long,
)

/**
 * One cached Trails hint payload (the four lightbulb rows + artwork URL),
 * keyed by the Melbourne date. Known wire payload stored re-encoded from the
 * DTO (T5 hint screen / D7); unknown fields are dropped.
 */
@Entity(tableName = "trails_hints")
data class TrailsHintEntity(
    @PrimaryKey val date: String,
    val rawJson: String,
    val fetchedAt: Long,
)

/**
 * Local user state (D30): the in-progress Trails game for one Melbourne date.
 * Generic opaque-JSON schema mirroring [WordleGameStateEntity] — [stateJson]
 * is the engine snapshot payload defined by [TrailsGameStateCodec] (found
 * answers, bonus words, active hint, hintsUsed, bulbUsed, gaveUp, elapsedMs
 * and the event log — see that file for the exact shape). [savedAt] is epoch
 * millis from the injected clock.
 */
@Entity(tableName = "trails_game_states")
data class TrailsGameStateEntity(
    @PrimaryKey val date: String,
    val stateJson: String,
    val savedAt: Long,
)

// ---------------------------------------------------------------------------
// Sudoku tables (A1 migration 4→5). Same discipline as the Wordle/Trails
// tables: Sudoku gets its own tables so the fourth game coexists on the same
// Melbourne puzzle date without touching any shipped table. Unlike the sibling
// games (one puzzle per date), a Sudoku day carries three puzzles
// (easy/medium/hard, plan §4.3), so the cache table is keyed by the
// (puzzleDate, difficulty) pair and stores the puzzle content as JSON columns
// (plan §4.2's row shape); the in-progress game-state table is keyed by the
// same pair (D30 — each difficulty is its own game, so each keeps its own
// row). The game-state payload column is generic opaque JSON — the Sudoku
// state codec ([io.github.jamesgallagher.wordgames.data.repo.SudokuGameStateCodec])
// defines what goes inside it.
// ---------------------------------------------------------------------------

/**
 * One cached Sudoku puzzle, keyed by the (Melbourne date, difficulty) pair.
 * The day's payload (``GET /api/sudoku/{date}``) carries all three
 * difficulties; the repository writes one row per difficulty.
 * [givensJson]/[solutionJson]/[hintsJson] are JSON arrays — the 81 board
 * digits (0 = blank given), the 81 solution digits and NYT's reveal order
 * (the blank-cell indices, plan §1); [nytId]/[version] are the NYT puzzle
 * identity (plan §4.2). [fetchedAt] is epoch millis from the injected clock
 * (freshness indicator).
 */
@Entity(tableName = "sudoku_puzzles", primaryKeys = ["puzzleDate", "difficulty"])
data class SudokuPuzzleEntity(
    val puzzleDate: String,
    /** easy | medium | hard. */
    val difficulty: String,
    /** JSON array of the 81 givens (0 = blank). */
    val givensJson: String,
    /** JSON array of the 81 solution digits. */
    val solutionJson: String,
    /** JSON array of NYT's reveal order (blank-cell indices). */
    val hintsJson: String,
    /** NYT puzzle id; null when the payload omits it. */
    val nytId: Int?,
    /** NYT correction version. */
    val version: Int,
    val fetchedAt: Long,
)

/**
 * Local user state (D30): the in-progress Sudoku game for one
 * (Melbourne date, difficulty) pair — a day carries three puzzles, so each
 * difficulty has its own row. [stateJson] is the
 * [io.github.jamesgallagher.wordgames.data.repo.SavedSudokuGameState] JSON
 * payload (defined by [io.github.jamesgallagher.wordgames.data.repo.SudokuGameStateCodec]);
 * [savedAt] is epoch millis from the injected clock.
 */
@Entity(tableName = "sudoku_game_state", primaryKeys = ["puzzleDate", "difficulty"])
data class SudokuGameStateEntity(
    val puzzleDate: String,
    val difficulty: String,
    val stateJson: String,
    val savedAt: Long,
)

@Dao
interface GameDao {

    @Query("SELECT * FROM games ORDER BY orderIndex ASC")
    suspend fun getAll(): List<GameEntity>

    @Query("SELECT COUNT(*) FROM games")
    suspend fun count(): Int

    // NOTE: Room 2.6.x + KSP2 throws "unexpected jvm signature V" on suspend
    // DAO methods returning Unit, so these return Int/Long instead (AGENTS.md
    // D29 pins Room 2.6.1 for compileSdk 34).
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<GameEntity>): List<Long>

    @Query("DELETE FROM games")
    suspend fun deleteAll(): Int

    /**
     * Registry refresh is a full replace: the server owns the list, so a
     * removed game must disappear from the cache too.
     */
    @Transaction
    suspend fun replaceAll(items: List<GameEntity>): Int {
        deleteAll()
        return insertAll(items).size
    }
}

@Dao
interface PuzzleDao {

    @Query("SELECT * FROM puzzles WHERE date = :date")
    suspend fun getByDate(date: String): PuzzleEntity?

    @Query("SELECT COUNT(*) FROM puzzles")
    suspend fun count(): Int

    /** Re-fetching the same date overwrites the cached payload. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PuzzleEntity): Long
}

@Dao
interface HintDao {

    @Query("SELECT * FROM hints WHERE date = :date")
    suspend fun getByDate(date: String): HintEntity?

    @Query("SELECT COUNT(*) FROM hints")
    suspend fun count(): Int

    /** Re-fetching the same date overwrites the cached payload. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: HintEntity): Long
}

@Dao
interface HintRevealDao {

    @Query("SELECT * FROM hint_reveals WHERE date = :date")
    suspend fun getByDate(date: String): HintRevealEntity?

    @Query("SELECT COUNT(*) FROM hint_reveals")
    suspend fun count(): Int

    /** Saving the reveal set for a date overwrites the previous set. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: HintRevealEntity): Long
}

@Dao
interface GameStateDao {

    @Query("SELECT * FROM game_states WHERE date = :date")
    suspend fun getByDate(date: String): GameStateEntity?

    @Query("SELECT COUNT(*) FROM game_states")
    suspend fun count(): Int

    /** Saving progress for a date overwrites the previous snapshot. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: GameStateEntity): Long
}

@Dao
interface WordlePuzzleDao {

    @Query("SELECT * FROM wordle_puzzles WHERE date = :date")
    suspend fun getByDate(date: String): WordlePuzzleEntity?

    @Query("SELECT COUNT(*) FROM wordle_puzzles")
    suspend fun count(): Int

    /** Re-fetching the same date overwrites the cached payload. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WordlePuzzleEntity): Long
}

@Dao
interface WordleHintDao {

    @Query("SELECT * FROM wordle_hints WHERE date = :date")
    suspend fun getByDate(date: String): WordleHintEntity?

    @Query("SELECT COUNT(*) FROM wordle_hints")
    suspend fun count(): Int

    /** Re-fetching the same date overwrites the cached payload. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WordleHintEntity): Long
}

@Dao
interface WordleGameStateDao {

    @Query("SELECT * FROM wordle_game_states WHERE date = :date")
    suspend fun getByDate(date: String): WordleGameStateEntity?

    @Query("SELECT COUNT(*) FROM wordle_game_states")
    suspend fun count(): Int

    /** Saving progress for a date overwrites the previous snapshot (W3). */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WordleGameStateEntity): Long
}

@Dao
interface WordleHintRevealDao {

    @Query("SELECT * FROM wordle_hint_reveals WHERE date = :date")
    suspend fun getByDate(date: String): WordleHintRevealEntity?

    @Query("SELECT COUNT(*) FROM wordle_hint_reveals")
    suspend fun count(): Int

    /** Saving the reveal set for a date overwrites the previous set (W5). */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WordleHintRevealEntity): Long
}

@Dao
interface TrailsPuzzleDao {

    @Query("SELECT * FROM trails_puzzles WHERE date = :date")
    suspend fun getByDate(date: String): TrailsPuzzleEntity?

    @Query("SELECT COUNT(*) FROM trails_puzzles")
    suspend fun count(): Int

    /** Re-fetching the same date overwrites the cached payload. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrailsPuzzleEntity): Long
}

@Dao
interface TrailsHintDao {

    @Query("SELECT * FROM trails_hints WHERE date = :date")
    suspend fun getByDate(date: String): TrailsHintEntity?

    @Query("SELECT COUNT(*) FROM trails_hints")
    suspend fun count(): Int

    /** Re-fetching the same date overwrites the cached payload. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrailsHintEntity): Long
}

@Dao
interface TrailsGameStateDao {

    @Query("SELECT * FROM trails_game_states WHERE date = :date")
    suspend fun getByDate(date: String): TrailsGameStateEntity?

    @Query("SELECT COUNT(*) FROM trails_game_states")
    suspend fun count(): Int

    /** Saving progress for a date overwrites the previous snapshot (T2). */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrailsGameStateEntity): Long
}

@Dao
interface SudokuPuzzleDao {

    @Query("SELECT * FROM sudoku_puzzles WHERE puzzleDate = :date ORDER BY difficulty ASC")
    suspend fun getByDate(date: String): List<SudokuPuzzleEntity>

    @Query("SELECT COUNT(*) FROM sudoku_puzzles WHERE puzzleDate = :date")
    suspend fun countByDate(date: String): Int

    @Query("DELETE FROM sudoku_puzzles WHERE puzzleDate = :date")
    suspend fun deleteByDate(date: String): Int

    /** Re-fetching the same date overwrites the cached puzzles. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<SudokuPuzzleEntity>): List<Long>

    /**
     * A day's puzzles are fetched as one payload: the refresh replaces every
     * row for the date in one transaction, so a difficulty the server stopped
     * serving cannot linger in the cache (mirrors [GameDao.replaceAll]).
     */
    @Transaction
    suspend fun replaceByDate(date: String, entities: List<SudokuPuzzleEntity>): List<Long> {
        deleteByDate(date)
        return upsertAll(entities)
    }
}

@Dao
interface SudokuGameStateDao {

    @Query("SELECT * FROM sudoku_game_state WHERE puzzleDate = :date AND difficulty = :difficulty")
    suspend fun getByDateAndDifficulty(date: String, difficulty: String): SudokuGameStateEntity?

    @Query("SELECT COUNT(*) FROM sudoku_game_state")
    suspend fun count(): Int

    /** Saving progress for a (date, difficulty) overwrites the previous snapshot (A1). */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SudokuGameStateEntity): Long
}

/**
 * v1 → v2 (Stage B3): adds the hint payload cache, the hint reveal flags and
 * the in-progress game state (D30). Existing v1 rows are untouched — the
 * migration only creates new tables, so an upgraded install keeps its cached
 * registry and puzzles.
 *
 * The SQL statements are exposed separately ([MIGRATION_1_2_STATEMENTS]) so
 * the migration test can assert on the exact schema it applies; [migrate]
 * runs the same statements through Room's real database handle.
 */
val MIGRATION_1_2_STATEMENTS: List<String> = listOf(
    "CREATE TABLE IF NOT EXISTS `hints` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
    "CREATE TABLE IF NOT EXISTS `hint_reveals` (`date` TEXT NOT NULL, `colourIndicesJson` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
    "CREATE TABLE IF NOT EXISTS `game_states` (`date` TEXT NOT NULL, `stateJson` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
)

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        MIGRATION_1_2_STATEMENTS.forEach { db.execSQL(it) }
    }
}

/**
 * v2 → v3 (W2 — Android Wordle foundation): adds the four Wordle tables
 * (puzzle cache, hint cache, in-progress game state, hint reveal flags). The
 * shipped Connections tables are **not** re-keyed or altered (D30 migration
 * discipline) — Wordle gets its own per-date tables so a second game can
 * coexist on the same Melbourne puzzle date. Existing v2 rows are untouched:
 * the migration only creates new tables, so an upgraded install keeps its
 * cached registry, puzzles, hints, reveals and game states.
 *
 * The SQL statements are exposed separately ([MIGRATION_2_3_STATEMENTS]) so
 * the migration test can assert on the exact schema it applies; [migrate]
 * runs the same statements through Room's real database handle. The payload
 * columns are generic opaque JSON — the Wordle state codec (W3) and hint-screen
 * reveal shape (W5) define what goes inside them, not this migration.
 */
val MIGRATION_2_3_STATEMENTS: List<String> = listOf(
    "CREATE TABLE IF NOT EXISTS `wordle_puzzles` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
    "CREATE TABLE IF NOT EXISTS `wordle_hints` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
    "CREATE TABLE IF NOT EXISTS `wordle_game_states` (`date` TEXT NOT NULL, `stateJson` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
    "CREATE TABLE IF NOT EXISTS `wordle_hint_reveals` (`date` TEXT NOT NULL, `revealedJson` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
)

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        MIGRATION_2_3_STATEMENTS.forEach { db.execSQL(it) }
    }
}

/**
 * v3 → v4 (T2 — Trails app foundation): adds the three Trails tables (puzzle
 * cache, hint cache, in-progress game state). The shipped Connections and
 * Wordle tables are **not** re-keyed or altered (D30 migration discipline) —
 * Trails gets its own per-date tables so a third game can coexist on the same
 * Melbourne puzzle date. Existing v3 rows are untouched: the migration only
 * creates new tables, so an upgraded install keeps its cached registry,
 * puzzles, hints, reveals and game states.
 *
 * The SQL statements are exposed separately ([MIGRATION_3_4_STATEMENTS]) so
 * the migration test can assert on the exact schema it applies; [migrate]
 * runs the same statements through Room's real database handle. The payload
 * columns are generic opaque JSON — the Trails state codec
 * ([io.github.jamesgallagher.wordgames.data.repo.TrailsGameStateCodec]) defines
 * what goes inside the game-state payload, not this migration. There is no
 * trails hint-reveal table: the T2 persistence list does not include
 * hint-screen reveal flags (T5 defines that shape when the hint screen ships).
 */
val MIGRATION_3_4_STATEMENTS: List<String> = listOf(
    "CREATE TABLE IF NOT EXISTS `trails_puzzles` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
    "CREATE TABLE IF NOT EXISTS `trails_hints` (`date` TEXT NOT NULL, `rawJson` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
    "CREATE TABLE IF NOT EXISTS `trails_game_states` (`date` TEXT NOT NULL, `stateJson` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
)

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        MIGRATION_3_4_STATEMENTS.forEach { db.execSQL(it) }
    }
}

/**
 * v4 → v5 (A1 — Sudoku app foundation): adds the two Sudoku tables (puzzle
 * cache keyed by (date, difficulty), in-progress game state keyed by the same
 * pair — D30). The shipped Connections/Wordle/Trails tables are **not**
 * re-keyed or altered (D30 migration discipline) — Sudoku gets its own tables
 * so the fourth game can coexist on the same Melbourne puzzle date. Existing
 * v4 rows are untouched: the migration only creates new tables, so an upgraded
 * install keeps its cached registry, puzzles, hints, reveals and game states.
 *
 * The SQL statements are exposed separately ([MIGRATION_4_5_STATEMENTS]) so
 * the migration test can assert on the exact schema it applies; [migrate]
 * runs the same statements through Room's real database handle. The puzzle
 * cache stores the content as JSON columns (the per-difficulty payload shape
 * of plan §4.2/§4.3); the game-state payload column is generic opaque JSON —
 * the Sudoku state codec
 * ([io.github.jamesgallagher.wordgames.data.repo.SudokuGameStateCodec])
 * defines what goes inside it.
 */
val MIGRATION_4_5_STATEMENTS: List<String> = listOf(
    "CREATE TABLE IF NOT EXISTS `sudoku_puzzles` (`puzzleDate` TEXT NOT NULL, `difficulty` TEXT NOT NULL, `givensJson` TEXT NOT NULL, `solutionJson` TEXT NOT NULL, `hintsJson` TEXT NOT NULL, `nytId` INTEGER, `version` INTEGER NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`puzzleDate`, `difficulty`))",
    "CREATE TABLE IF NOT EXISTS `sudoku_game_state` (`puzzleDate` TEXT NOT NULL, `difficulty` TEXT NOT NULL, `stateJson` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`puzzleDate`, `difficulty`))",
)

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        MIGRATION_4_5_STATEMENTS.forEach { db.execSQL(it) }
    }
}

@Database(
    entities = [
        GameEntity::class,
        PuzzleEntity::class,
        HintEntity::class,
        HintRevealEntity::class,
        GameStateEntity::class,
        WordlePuzzleEntity::class,
        WordleHintEntity::class,
        WordleGameStateEntity::class,
        WordleHintRevealEntity::class,
        TrailsPuzzleEntity::class,
        TrailsHintEntity::class,
        TrailsGameStateEntity::class,
        SudokuPuzzleEntity::class,
        SudokuGameStateEntity::class,
    ],
    version = 5,
    exportSchema = true,
)
abstract class WordGamesDatabase : RoomDatabase() {
    abstract fun gameDao(): GameDao
    abstract fun puzzleDao(): PuzzleDao
    abstract fun hintDao(): HintDao
    abstract fun hintRevealDao(): HintRevealDao
    abstract fun gameStateDao(): GameStateDao
    abstract fun wordlePuzzleDao(): WordlePuzzleDao
    abstract fun wordleHintDao(): WordleHintDao
    abstract fun wordleGameStateDao(): WordleGameStateDao
    abstract fun wordleHintRevealDao(): WordleHintRevealDao
    abstract fun trailsPuzzleDao(): TrailsPuzzleDao
    abstract fun trailsHintDao(): TrailsHintDao
    abstract fun trailsGameStateDao(): TrailsGameStateDao
    abstract fun sudokuPuzzleDao(): SudokuPuzzleDao
    abstract fun sudokuGameStateDao(): SudokuGameStateDao

    companion object {
        /**
         * Test-only in-memory database (real SQLite, never mocked — D26).
         *
         * [queryExecutor] and [transactionExecutor] are optional test-
         * determinism seams, not behaviour changes: tests pass a **direct
         * executor** for queries so Room never spawns background query threads
         * that can race the test teardown, and — if the test path uses
         * `withTransaction` — a single-thread transaction executor the test
         * drains at teardown. Both default to null, i.e. Room's real executors,
         * so every existing call site (and the production database, which is
         * built elsewhere) is unchanged.
         */
        fun inMemory(
            context: android.content.Context,
            queryExecutor: java.util.concurrent.Executor? = null,
            transactionExecutor: java.util.concurrent.Executor? = null,
        ): WordGamesDatabase {
            val builder =
                Room.inMemoryDatabaseBuilder(context, WordGamesDatabase::class.java)
                    .allowMainThreadQueries()
            queryExecutor?.let { builder.setQueryExecutor(it) }
            transactionExecutor?.let { builder.setTransactionExecutor(it) }
            return builder.build()
        }
    }
}