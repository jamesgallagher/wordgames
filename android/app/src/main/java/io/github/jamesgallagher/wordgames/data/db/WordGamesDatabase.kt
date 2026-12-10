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

@Database(entities = [GameEntity::class, PuzzleEntity::class], version = 1, exportSchema = true)
abstract class WordGamesDatabase : RoomDatabase() {
    abstract fun gameDao(): GameDao
    abstract fun puzzleDao(): PuzzleDao

    companion object {
        /** Test-only in-memory database (real SQLite, never mocked — D26). */
        fun inMemory(
            context: android.content.Context,
        ): WordGamesDatabase = Room.inMemoryDatabaseBuilder(context, WordGamesDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }
}
