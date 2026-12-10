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
 * One cached registry entry. [endpointsJson] keeps the server's endpoint map
 * verbatim so unknown endpoint keys survive a cache round-trip (D13).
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
 * (``YYYY-MM-DD``). The raw server JSON is stored verbatim; parsing happens on
 * read so unknown fields never get lost to a lossy re-encode.
 */
@Entity(tableName = "puzzles")
data class PuzzleEntity(
    @PrimaryKey val date: String,
    val rawJson: String,
    val fetchedAt: Long,
)

/**
 * One cached hint payload (Stage B3 / D7), keyed by the Melbourne date. The
 * raw server JSON is stored verbatim — the four reveal words keyed by
 * ``colour_index`` (a null word means NYT has not published it) plus the
 * artwork URL survive cache round-trips exactly as the server sent them.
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

@Database(entities = [GameEntity::class, PuzzleEntity::class, HintEntity::class, HintRevealEntity::class, GameStateEntity::class], version = 2, exportSchema = true)
abstract class WordGamesDatabase : RoomDatabase() {
    abstract fun gameDao(): GameDao
    abstract fun puzzleDao(): PuzzleDao
    abstract fun hintDao(): HintDao
    abstract fun hintRevealDao(): HintRevealDao
    abstract fun gameStateDao(): GameStateDao

    companion object {
        /** Test-only in-memory database (real SQLite, never mocked — D26). */
        fun inMemory(
            context: android.content.Context,
        ): WordGamesDatabase = Room.inMemoryDatabaseBuilder(context, WordGamesDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }
}