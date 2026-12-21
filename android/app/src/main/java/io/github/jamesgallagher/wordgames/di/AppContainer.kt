package io.github.jamesgallagher.wordgames.di

import android.content.Context
import io.github.jamesgallagher.wordgames.BuildConfig
import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.MIGRATION_1_2
import io.github.jamesgallagher.wordgames.data.db.MIGRATION_2_3
import io.github.jamesgallagher.wordgames.data.db.MIGRATION_3_4
import io.github.jamesgallagher.wordgames.data.db.MIGRATION_4_5
import io.github.jamesgallagher.wordgames.data.db.MIGRATION_5_6
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.prefs.AppPreferences
import io.github.jamesgallagher.wordgames.data.remote.WordGamesApi
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.update.ApkInstaller
import io.github.jamesgallagher.wordgames.data.update.SystemApkInstaller
import io.github.jamesgallagher.wordgames.data.update.UpdateDownloader
import io.github.jamesgallagher.wordgames.data.wordle.WordleWordList
import io.github.jamesgallagher.wordgames.domain.AppClock
import io.github.jamesgallagher.wordgames.domain.SystemAppClock
import io.github.jamesgallagher.wordgames.work.WorkEnqueuer
import io.github.jamesgallagher.wordgames.work.WorkManagerEnqueuer
import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import androidx.room.Room
import java.io.File

/**
 * Manual dependency graph (decision D29: no Hilt). Everything is constructed
 * here and injected by constructor; tests swap the clock and the WorkManager
 * enqueue boundary for fakes and keep the real Room/JSON/API stack.
 */
class AppContainer(
    context: Context,
    val clock: AppClock = SystemAppClock(),
    private val enqueuer: WorkEnqueuer = WorkManagerEnqueuer(context),
) {

    private val appContext: Context = context.applicationContext

    val json: Json = WordGamesJson.json

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder().build()

    /**
     * Base URL comes from the Gradle property ``wordgames.serverBaseUrl``
     * (committed default: the ``example.com`` placeholder — the real value
     * belongs in git-ignored local config per the privacy rules).
     */
    val api: WordGamesApi = Retrofit.Builder()
        .baseUrl(BuildConfig.SERVER_BASE_URL)
        .client(okHttpClient)
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(WordGamesApi::class.java)

    val database: WordGamesDatabase =
        Room.databaseBuilder(appContext, WordGamesDatabase::class.java, "wordgames.db")
            // v1 → v2 (Stage B3): hint cache + hint reveals + game states (D30).
            // v2 → v3 (W2): the four Wordle tables (puzzle/hint caches, game
            // state, hint reveals) — Connections tables untouched (D30 discipline).
            // v3 → v4 (T2): the three per-date tables (puzzle/hint caches, game
            // state) — Connections and Wordle tables untouched (D30 discipline).
            // v4 → v5 (A1): the two Sudoku tables (puzzle cache keyed by
            // (date, difficulty), in-progress game state keyed by the same
            // pair) — every shipped table untouched (D30 discipline).
            // v5 → v6: the Strands rename — the three per-date tables and the
            // Sudoku source-id column renamed in place (rows preserved).
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
            .build()

    /** Lazily created: DataStore allows one instance per file per JVM. */
    val preferences: AppPreferences by lazy { AppPreferences(appContext) }

    /** Real file cache for the daily hint artwork (D7; boundary injected). */
    val artworkCache: FileArtworkCache = FileArtworkCache(appContext.filesDir)

    /**
     * Update flow (Stage B4 / D17): downloads release APKs into the app's
     * cache directory (``cacheDir/downloads`` — UpdateDownloader appends the
     * ``downloads`` subfolder; the FileProvider path in ``apk_paths.xml``
     * matches it) and hands verified files to the system installer boundary.
     */
    val updateDownloader: UpdateDownloader = UpdateDownloader(
        client = okHttpClient,
        baseUrl = BuildConfig.SERVER_BASE_URL,
        downloadDir = appContext.cacheDir,
    )

    val apkInstaller: ApkInstaller = SystemApkInstaller(appContext)

    val repository: WordGamesRepository = WordGamesRepository(
        api = api,
        gameDao = database.gameDao(),
        puzzleDao = database.puzzleDao(),
        hintDao = database.hintDao(),
        hintRevealDao = database.hintRevealDao(),
        gameStateDao = database.gameStateDao(),
        wordlePuzzleDao = database.wordlePuzzleDao(),
        wordleHintDao = database.wordleHintDao(),
        wordleGameStateDao = database.wordleGameStateDao(),
        strandsPuzzleDao = database.strandsPuzzleDao(),
        strandsHintDao = database.strandsHintDao(),
        strandsGameStateDao = database.strandsGameStateDao(),
        sudokuPuzzleDao = database.sudokuPuzzleDao(),
        sudokuGameStateDao = database.sudokuGameStateDao(),
        artworkCache = artworkCache,
        clock = clock,
        dayRollHour = { preferences.dayRollHour() },
        saveDayRollHour = { preferences.setDayRollHour(it) },
    )

    /** This install's player for the Family Leaderboard (D35); null before a name is set. */
    suspend fun player(): PlayerIdentity? {
        val name = preferences.playerName.first() ?: return null
        return PlayerIdentity(id = preferences.playerId(), name = name)
    }

    /**
     * The bundled Wordle guess dictionary (W4) behind an injected seam — the
     * asset IO boundary (WordleWordList.load reads `Context.assets`). The
     * Wordle ViewModel receives this and builds a GuessValidator per puzzle
     * load; tests swap it for a small injected list (AGENTS.md D26).
     */
    val wordleWordList: suspend () -> Set<String> = {
        withContext(Dispatchers.IO) { WordleWordList.load(appContext) }
    }

    /** Called from [io.github.jamesgallagher.wordgames.WordGamesApp]. */
    fun schedulePeriodicRefresh() {
        enqueuer.enqueuePeriodicRefresh()
    }

    /** Called from [io.github.jamesgallagher.wordgames.MainActivity]. */
    fun triggerLaunchRefresh() {
        enqueuer.enqueueLaunchRefresh()
    }
}
