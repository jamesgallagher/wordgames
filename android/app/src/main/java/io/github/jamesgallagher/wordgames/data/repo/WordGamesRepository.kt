package io.github.jamesgallagher.wordgames.data.repo

import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.artwork.ArtworkCache
import io.github.jamesgallagher.wordgames.data.db.GameDao
import io.github.jamesgallagher.wordgames.data.db.GameEntity
import io.github.jamesgallagher.wordgames.data.db.GameStateDao
import io.github.jamesgallagher.wordgames.data.db.GameStateEntity
import io.github.jamesgallagher.wordgames.data.db.HintDao
import io.github.jamesgallagher.wordgames.data.db.HintEntity
import io.github.jamesgallagher.wordgames.data.db.HintRevealDao
import io.github.jamesgallagher.wordgames.data.db.HintRevealEntity
import io.github.jamesgallagher.wordgames.data.db.PuzzleDao
import io.github.jamesgallagher.wordgames.data.db.PuzzleEntity
import io.github.jamesgallagher.wordgames.data.db.WordleGameStateDao
import io.github.jamesgallagher.wordgames.data.db.WordleGameStateEntity
import io.github.jamesgallagher.wordgames.data.db.WordleHintDao
import io.github.jamesgallagher.wordgames.data.db.WordleHintEntity
import io.github.jamesgallagher.wordgames.data.db.WordlePuzzleDao
import io.github.jamesgallagher.wordgames.data.db.WordlePuzzleEntity
import io.github.jamesgallagher.wordgames.data.db.StrandsGameStateDao
import io.github.jamesgallagher.wordgames.data.db.StrandsGameStateEntity
import io.github.jamesgallagher.wordgames.data.db.StrandsHintDao
import io.github.jamesgallagher.wordgames.data.db.StrandsHintEntity
import io.github.jamesgallagher.wordgames.data.db.StrandsPuzzleDao
import io.github.jamesgallagher.wordgames.data.db.StrandsPuzzleEntity
import io.github.jamesgallagher.wordgames.data.db.SudokuGameStateDao
import io.github.jamesgallagher.wordgames.data.db.SudokuGameStateEntity
import io.github.jamesgallagher.wordgames.data.db.SudokuPuzzleDao
import io.github.jamesgallagher.wordgames.data.db.SudokuPuzzleEntity
import io.github.jamesgallagher.wordgames.data.remote.WordGamesApi
import io.github.jamesgallagher.wordgames.data.remote.dto.EndpointsResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardSubmitRequest
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.SudokuResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.StrandsHintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.StrandsPuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.WordleHintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.WordlePuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.AppClock
import io.github.jamesgallagher.wordgames.domain.DEFAULT_DAY_ROLL_HOUR
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_STRANDS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import io.github.jamesgallagher.wordgames.domain.Leaderboard
import io.github.jamesgallagher.wordgames.domain.LeaderboardEntry
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.Game
import io.github.jamesgallagher.wordgames.domain.Hint
import io.github.jamesgallagher.wordgames.domain.Puzzle
import io.github.jamesgallagher.wordgames.domain.SudokuDay
import io.github.jamesgallagher.wordgames.domain.StrandsHint
import io.github.jamesgallagher.wordgames.domain.WordleHint
import io.github.jamesgallagher.wordgames.domain.WordlePuzzle
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGameState
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import io.github.jamesgallagher.wordgames.domain.game.SudokuGameState
import io.github.jamesgallagher.wordgames.domain.game.SudokuPuzzle
import io.github.jamesgallagher.wordgames.domain.game.StrandsGame
import io.github.jamesgallagher.wordgames.domain.game.StrandsGameState
import io.github.jamesgallagher.wordgames.domain.game.StrandsPuzzle
import io.github.jamesgallagher.wordgames.domain.game.WordleGame
import io.github.jamesgallagher.wordgames.domain.game.WordleGameState
import io.github.jamesgallagher.wordgames.domain.puzzleDay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.IntArraySerializer
import okhttp3.ResponseBody
import retrofit2.HttpException
import java.io.IOException

/** Outcome of a registry load: fresh from the network, or served from cache. */
sealed interface GamesLoad {
    /** [fromCache] = true means the network failed and the cache answered. */
    data class Loaded(val games: List<Game>, val fromCache: Boolean) : GamesLoad

    /** Network failed *and* the cache is empty — the UI shows error + retry. */
    data class Failed(val message: String) : GamesLoad
}

/** Outcome of a Family Leaderboard load or result submission (D35). */
sealed interface LeaderboardLoad {
    data class Loaded(val board: Leaderboard) : LeaderboardLoad

    /** Offline, rate-limited or a server error — the screen offers a retry. */
    data class Failed(val message: String) : LeaderboardLoad
}

/** Outcome of a puzzle load for one date. */
sealed interface PuzzleLoad {
    data class Found(val puzzle: Puzzle, val fromCache: Boolean) : PuzzleLoad

    /** Server answered 404: no puzzle for that date has been scraped yet. */
    data object NotFound : PuzzleLoad

    /** Network failed and nothing is cached for that date. */
    data class Failed(val message: String) : PuzzleLoad
}

/** Outcome of a hint load for one date — mirrors [PuzzleLoad] exactly (D7). */
sealed interface HintLoad {
    data class Found(val hint: Hint, val fromCache: Boolean) : HintLoad

    /** Server answered 404: no hints for that date (nothing scraped yet). */
    data object NotFound : HintLoad

    /** Network failed and nothing is cached for that date. */
    data class Failed(val message: String) : HintLoad
}

/** Outcome of an artwork load for one date. */
sealed interface ArtworkLoad {
    /** [path] is a local file the UI can load offline (D7). */
    data class Found(val path: String, val fromCache: Boolean) : ArtworkLoad

    /** Server answered 404: no artwork for that date — a documented state. */
    data object NotFound : ArtworkLoad

    /** Network failed and no artwork file is cached for that date. */
    data class Failed(val message: String) : ArtworkLoad
}

/**
 * Outcome of a Wordle puzzle load for one date (W2) — mirrors [PuzzleLoad]
 * exactly (offline-first; 404 is authoritative, 429/IOException keep the cache).
 */
sealed interface WordlePuzzleLoad {
    data class Found(val puzzle: WordlePuzzle, val fromCache: Boolean) : WordlePuzzleLoad

    /** Server answered 404: no Wordle puzzle for that date has been scraped yet. */
    data object NotFound : WordlePuzzleLoad

    /** Network failed and nothing is cached for that date. */
    data class Failed(val message: String) : WordlePuzzleLoad
}

/**
 * Outcome of a Wordle hint load for one date (W2) — mirrors [HintLoad] exactly.
 */
sealed interface WordleHintLoad {
    data class Found(val hint: WordleHint, val fromCache: Boolean) : WordleHintLoad

    /** Server answered 404: no Wordle hints for that date (nothing scraped yet). */
    data object NotFound : WordleHintLoad

    /** Network failed and nothing is cached for that date. */
    data class Failed(val message: String) : WordleHintLoad
}

/**
 * Outcome of a Strands puzzle load for one date (T2) — mirrors
 * [WordlePuzzleLoad] exactly (offline-first; 404 is authoritative,
 * 429/IOException keep the cache).
 */
sealed interface StrandsPuzzleLoad {
    data class Found(val puzzle: StrandsPuzzle, val fromCache: Boolean) : StrandsPuzzleLoad

    /** Server answered 404: no Strands puzzle for that date has been made yet. */
    data object NotFound : StrandsPuzzleLoad

    /** Network failed and nothing is cached for that date. */
    data class Failed(val message: String) : StrandsPuzzleLoad
}

/**
 * Outcome of a Strands hint load for one date (T2) — mirrors [WordleHintLoad]
 * exactly.
 */
sealed interface StrandsHintLoad {
    data class Found(val hint: StrandsHint, val fromCache: Boolean) : StrandsHintLoad

    /** Server answered 404: no Strands hints for that date (nothing made yet). */
    data object NotFound : StrandsHintLoad

    /** Network failed and nothing is cached for that date. */
    data class Failed(val message: String) : StrandsHintLoad
}

/**
 * Outcome of a Sudoku puzzle load for one date (A1) — mirrors
 * [WordlePuzzleLoad] exactly (offline-first; 404 is authoritative,
 * 429/IOException keep the cache). [SudokuDay] carries the day's three
 * puzzles (easy/medium/hard, plan §4.3) — one fetch covers the whole day.
 */
sealed interface SudokuPuzzlesLoad {
    data class Found(val day: SudokuDay, val fromCache: Boolean) : SudokuPuzzlesLoad

    /** Server answered 404: no Sudoku puzzles for that date have been scraped yet. */
    data object NotFound : SudokuPuzzlesLoad

    /** Network failed and nothing is cached for that date. */
    data class Failed(val message: String) : SudokuPuzzlesLoad
}

/**
 * Offline-first repository (decision D7): every read tries the network first,
 * writes through to Room, and falls back to the cache on failure.
 *
 * Error handling matches the server contract (server/app/api.py):
 * - **404** on a puzzle → [PuzzleLoad.NotFound] ("no puzzle for today yet"),
 *   a distinct state, never an error.
 * - **429** (public rate limit ~120 req/hour/IP) → treated like any other
 *   transport/HTTP failure: keep serving cache, never crash.
 */
class WordGamesRepository(
    private val api: WordGamesApi,
    private val gameDao: GameDao,
    private val puzzleDao: PuzzleDao,
    private val hintDao: HintDao,
    private val hintRevealDao: HintRevealDao,
    private val gameStateDao: GameStateDao,
    private val wordlePuzzleDao: WordlePuzzleDao,
    private val wordleHintDao: WordleHintDao,
    private val wordleGameStateDao: WordleGameStateDao,
    private val strandsPuzzleDao: StrandsPuzzleDao,
    private val strandsHintDao: StrandsHintDao,
    private val strandsGameStateDao: StrandsGameStateDao,
    private val sudokuPuzzleDao: SudokuPuzzleDao,
    private val sudokuGameStateDao: SudokuGameStateDao,
    private val artworkCache: ArtworkCache,
    private val clock: AppClock,
    /** Hour the puzzle day starts (D35), as last reported by the server. */
    private val dayRollHour: suspend () -> Int = { DEFAULT_DAY_ROLL_HOUR },
    /** Remembers the hour the server reports in the game registry. */
    private val saveDayRollHour: suspend (Int) -> Unit = {},
) {

    /**
     * Today's puzzle date (D35): the **Melbourne** date, rolling over at the
     * server's scrape hour rather than midnight — the same rule as the
     * server's ``scraper.puzzle_day``.
     */
    suspend fun today(): String = puzzleDay(clock, dayRollHour()).toString()

    /** One result submission at a time, so a finish and a leaderboard open never both post. */
    private val submitLock = Mutex()

    /** Saves read the row they replace, so they run one at a time, in order. */
    private val savedGameLock = Mutex()

    /** Wordle saves read the row they replace (W3), so they run one at a time, in order. */
    private val wordleGameLock = Mutex()

    /** Strands saves read the row they replace (T2), so they run one at a time, in order. */
    private val strandsGameLock = Mutex()

    /** Sudoku saves read the row they replace (A1), keyed by (date, difficulty). */
    private val sudokuGameLock = Mutex()

    /** Load the game registry: network first, cache fallback. */
    suspend fun loadGames(): GamesLoad {
        return try {
            val response = api.games()
            val games = response.toDomain()
            response.dayRollHour?.let { saveDayRollHour(it) }
            val fetchedAt = clock.now().toEpochMilli()
            gameDao.replaceAll(games.mapIndexed { index, game -> game.toEntity(index, fetchedAt) })
            GamesLoad.Loaded(games, fromCache = false)
        } catch (e: HttpException) {
            // Includes 429 (rate limited) and 5xx: keep the cache, do not crash.
            gamesFromCacheOr(e)
        } catch (e: IOException) {
            gamesFromCacheOr(e)
        }
    }

    private suspend fun gamesFromCacheOr(cause: Exception): GamesLoad {
        val cached = gameDao.getAll()
        return if (cached.isNotEmpty()) {
            GamesLoad.Loaded(cached.map { it.toDomain() }, fromCache = true)
        } else {
            GamesLoad.Failed(cause.message ?: "network error")
        }
    }

    /** Today's puzzle, where "today" is the **Melbourne** date from the clock. */
    suspend fun loadTodayPuzzle(): PuzzleLoad {
        val today = today()
        return fetchPuzzle(today) { api.puzzleToday() }
    }

    /** Puzzle for an explicit ``YYYY-MM-DD``. */
    suspend fun loadPuzzle(date: String): PuzzleLoad =
        fetchPuzzle(date) { api.puzzle(date) }

    private suspend fun fetchPuzzle(
        date: String,
        call: suspend () -> PuzzleResponse,
    ): PuzzleLoad {
        return try {
            val response = call()
            puzzleDao.upsert(response.toEntity(clock.now().toEpochMilli()))
            PuzzleLoad.Found(response.toDomain(), fromCache = false)
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) {
                // Distinct state per the card: the server has not scraped this
                // date yet. The cache is *not* consulted — 404 is authoritative.
                PuzzleLoad.NotFound
            } else {
                // 429 and everything else: keep serving cache, do not crash.
                cachedPuzzleOr(date, e)
            }
        } catch (e: IOException) {
            cachedPuzzleOr(date, e)
        }
    }

    private suspend fun cachedPuzzleOr(date: String, cause: Exception): PuzzleLoad {
        val cached = puzzleDao.getByDate(date) ?: return PuzzleLoad.Failed(
            cause.message ?: "network error",
        )
        return try {
            val parsed = WordGamesJson.json.decodeFromString<PuzzleResponse>(cached.rawJson)
            PuzzleLoad.Found(parsed.toDomain(), fromCache = true)
        } catch (e: Exception) {
            PuzzleLoad.Failed("cached puzzle for $date could not be decoded")
        }
    }

    // ------------------------------------------------------------------
    // Hints (Stage B3 / D7): offline-first, mirroring the puzzle path exactly
    // ------------------------------------------------------------------

    /** Today's hints, where "today" is the **Melbourne** date from the clock. */
    suspend fun loadTodayHint(): HintLoad {
        val today = today()
        return fetchHint(today) { api.hint(today) }
    }

    /** Hints for an explicit ``YYYY-MM-DD``. */
    suspend fun loadHint(date: String): HintLoad =
        fetchHint(date) { api.hint(date) }

    private suspend fun fetchHint(
        date: String,
        call: suspend () -> HintResponse,
    ): HintLoad {
        return try {
            val response = call()
            hintDao.upsert(response.toEntity(clock.now().toEpochMilli()))
            HintLoad.Found(response.toDomain(), fromCache = false)
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) {
                // Distinct state per the card: the server has not scraped this
                // date yet. The cache is *not* consulted — 404 is authoritative.
                HintLoad.NotFound
            } else {
                // 429 and everything else: keep serving cache, do not crash.
                cachedHintOr(date, e)
            }
        } catch (e: IOException) {
            cachedHintOr(date, e)
        }
    }

    private suspend fun cachedHintOr(date: String, cause: Exception): HintLoad {
        val cached = hintDao.getByDate(date) ?: return HintLoad.Failed(
            cause.message ?: "network error",
        )
        return try {
            val parsed = WordGamesJson.json.decodeFromString<HintResponse>(cached.rawJson)
            HintLoad.Found(parsed.toDomain(), fromCache = true)
        } catch (e: Exception) {
            HintLoad.Failed("cached hints for $date could not be decoded")
        }
    }

    // ------------------------------------------------------------------
    // Artwork (D3/D7): bytes over HTTP → file cache → local path for the UI
    // ------------------------------------------------------------------

    /** Today's artwork; "today" is the **Melbourne** date from the clock. */
    suspend fun loadTodayArtwork(): ArtworkLoad {
        val today = today()
        return fetchArtwork(today) { api.hintImage(today) }
    }

    /** Artwork for an explicit ``YYYY-MM-DD``. */
    suspend fun loadArtwork(date: String): ArtworkLoad =
        fetchArtwork(date) { api.hintImage(date) }

    private suspend fun fetchArtwork(
        date: String,
        call: suspend () -> ResponseBody,
    ): ArtworkLoad {
        return try {
            val bytes = call().bytes()
            val path = artworkCache.save(date, bytes)
            ArtworkLoad.Found(path, fromCache = false)
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) {
                // No artwork for that date — a documented state, cache not
                // consulted (404 is authoritative, same rule as puzzles).
                ArtworkLoad.NotFound
            } else {
                cachedArtworkOr(date, e)
            }
        } catch (e: IOException) {
            cachedArtworkOr(date, e)
        }
    }

    private suspend fun cachedArtworkOr(date: String, cause: Exception): ArtworkLoad {
        val cached = artworkCache.path(date) ?: return ArtworkLoad.Failed(
            cause.message ?: "network error",
        )
        return ArtworkLoad.Found(cached, fromCache = true)
    }

    // ------------------------------------------------------------------
    // Wordle (W2): puzzle + hint + artwork, mirroring the Connections paths
    // exactly — offline-first (network → write-through to Room → cache
    // fallback); 404 → NotFound (authoritative); 429/IOException → keep serving
    // cache, never crash. Artwork is game-prefixed in the cache so a date's
    // Connections and Wordle images never collide.
    // ------------------------------------------------------------------

    /** Today's Wordle puzzle; "today" is the **Melbourne** date from the clock. */
    suspend fun loadTodayWordlePuzzle(): WordlePuzzleLoad {
        val today = today()
        return fetchWordlePuzzle(today) { api.wordlePuzzleToday() }
    }

    /** Wordle puzzle for an explicit ``YYYY-MM-DD``. */
    suspend fun loadWordlePuzzle(date: String): WordlePuzzleLoad =
        fetchWordlePuzzle(date) { api.wordlePuzzle(date) }

    private suspend fun fetchWordlePuzzle(
        date: String,
        call: suspend () -> WordlePuzzleResponse,
    ): WordlePuzzleLoad {
        return try {
            val response = call()
            wordlePuzzleDao.upsert(response.toEntity(clock.now().toEpochMilli()))
            WordlePuzzleLoad.Found(response.toDomain(), fromCache = false)
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) {
                // 404 is authoritative — the server has not scraped this date.
                WordlePuzzleLoad.NotFound
            } else {
                // 429 and everything else: keep serving cache, do not crash.
                cachedWordlePuzzleOr(date, e)
            }
        } catch (e: IOException) {
            cachedWordlePuzzleOr(date, e)
        }
    }

    private suspend fun cachedWordlePuzzleOr(date: String, cause: Exception): WordlePuzzleLoad {
        val cached = wordlePuzzleDao.getByDate(date) ?: return WordlePuzzleLoad.Failed(
            cause.message ?: "network error",
        )
        return try {
            val parsed = WordGamesJson.json.decodeFromString<WordlePuzzleResponse>(cached.rawJson)
            WordlePuzzleLoad.Found(parsed.toDomain(), fromCache = true)
        } catch (e: Exception) {
            WordlePuzzleLoad.Failed("cached wordle puzzle for $date could not be decoded")
        }
    }

    /** Today's Wordle hints; "today" is the **Melbourne** date from the clock. */
    suspend fun loadTodayWordleHint(): WordleHintLoad {
        val today = today()
        return fetchWordleHint(today) { api.wordleHint(today) }
    }

    /** Wordle hints for an explicit ``YYYY-MM-DD``. */
    suspend fun loadWordleHint(date: String): WordleHintLoad =
        fetchWordleHint(date) { api.wordleHint(date) }

    private suspend fun fetchWordleHint(
        date: String,
        call: suspend () -> WordleHintResponse,
    ): WordleHintLoad {
        return try {
            val response = call()
            wordleHintDao.upsert(response.toEntity(clock.now().toEpochMilli()))
            WordleHintLoad.Found(response.toDomain(), fromCache = false)
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) {
                WordleHintLoad.NotFound
            } else {
                cachedWordleHintOr(date, e)
            }
        } catch (e: IOException) {
            cachedWordleHintOr(date, e)
        }
    }

    private suspend fun cachedWordleHintOr(date: String, cause: Exception): WordleHintLoad {
        val cached = wordleHintDao.getByDate(date) ?: return WordleHintLoad.Failed(
            cause.message ?: "network error",
        )
        return try {
            val parsed = WordGamesJson.json.decodeFromString<WordleHintResponse>(cached.rawJson)
            WordleHintLoad.Found(parsed.toDomain(), fromCache = true)
        } catch (e: Exception) {
            WordleHintLoad.Failed("cached wordle hints for $date could not be decoded")
        }
    }

    /** Today's Wordle artwork; "today" is the **Melbourne** date from the clock. */
    suspend fun loadTodayWordleArtwork(): ArtworkLoad {
        val today = today()
        return fetchWordleArtwork(today) { api.wordleHintImage(today) }
    }

    /** Wordle artwork for an explicit ``YYYY-MM-DD``. */
    suspend fun loadWordleArtwork(date: String): ArtworkLoad =
        fetchWordleArtwork(date) { api.wordleHintImage(date) }

    private suspend fun fetchWordleArtwork(
        date: String,
        call: suspend () -> ResponseBody,
    ): ArtworkLoad {
        return try {
            val bytes = call().bytes()
            // Game-prefixed cache key: Wordle artwork never collides with the
            // Connections file for the same date (see FileArtworkCache).
            val path = artworkCache.save(date, bytes, GAME_KEY_WORDLE)
            ArtworkLoad.Found(path, fromCache = false)
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) {
                ArtworkLoad.NotFound
            } else {
                cachedWordleArtworkOr(date, e)
            }
        } catch (e: IOException) {
            cachedWordleArtworkOr(date, e)
        }
    }

    private suspend fun cachedWordleArtworkOr(date: String, cause: Exception): ArtworkLoad {
        val cached = artworkCache.path(date, GAME_KEY_WORDLE)
            ?: return ArtworkLoad.Failed(cause.message ?: "network error")
        return ArtworkLoad.Found(cached, fromCache = true)
    }

    // ------------------------------------------------------------------
    // Strands (T2 puzzle + hint; T5 Sidekick artwork) — mirroring the Wordle
    // paths exactly: offline-first (network → write-through to Room → cache
    // fallback); 404 → NotFound (authoritative); 429/IOException → keep
    // serving cache, never crash. Artwork is game-prefixed in the cache so a
    // date's Connections/Wordle/Strands images never collide (T2-N1/D43).
    // ------------------------------------------------------------------

    /** Today's Strands puzzle; "today" is the **Melbourne** date from the clock. */
    suspend fun loadTodayStrandsPuzzle(): StrandsPuzzleLoad {
        val today = today()
        return fetchStrandsPuzzle(today) { api.strandsPuzzleToday() }
    }

    /** Strands puzzle for an explicit ``YYYY-MM-DD``. */
    suspend fun loadStrandsPuzzle(date: String): StrandsPuzzleLoad =
        fetchStrandsPuzzle(date) { api.strandsPuzzle(date) }

    private suspend fun fetchStrandsPuzzle(
        date: String,
        call: suspend () -> StrandsPuzzleResponse,
    ): StrandsPuzzleLoad {
        return try {
            val response = call()
            strandsPuzzleDao.upsert(response.toEntity(clock.now().toEpochMilli()))
            StrandsPuzzleLoad.Found(response.toDomain(), fromCache = false)
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) {
                // 404 is authoritative — the server has not made this date.
                StrandsPuzzleLoad.NotFound
            } else {
                // 429 and everything else: keep serving cache, do not crash.
                cachedStrandsPuzzleOr(date, e)
            }
        } catch (e: IOException) {
            cachedStrandsPuzzleOr(date, e)
        }
    }

    private suspend fun cachedStrandsPuzzleOr(date: String, cause: Exception): StrandsPuzzleLoad {
        val cached = strandsPuzzleDao.getByDate(date) ?: return StrandsPuzzleLoad.Failed(
            cause.message ?: "network error",
        )
        return try {
            val parsed = WordGamesJson.json.decodeFromString<StrandsPuzzleResponse>(cached.rawJson)
            StrandsPuzzleLoad.Found(parsed.toDomain(), fromCache = true)
        } catch (e: Exception) {
            StrandsPuzzleLoad.Failed("cached strands puzzle for $date could not be decoded")
        }
    }

    /** Today's Strands hints; "today" is the **Melbourne** date from the clock. */
    suspend fun loadTodayStrandsHint(): StrandsHintLoad {
        val today = today()
        return fetchStrandsHint(today) { api.strandsHint(today) }
    }

    /** Strands hints for an explicit ``YYYY-MM-DD``. */
    suspend fun loadStrandsHint(date: String): StrandsHintLoad =
        fetchStrandsHint(date) { api.strandsHint(date) }

    private suspend fun fetchStrandsHint(
        date: String,
        call: suspend () -> StrandsHintResponse,
    ): StrandsHintLoad {
        return try {
            val response = call()
            strandsHintDao.upsert(response.toEntity(clock.now().toEpochMilli()))
            StrandsHintLoad.Found(response.toDomain(), fromCache = false)
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) {
                StrandsHintLoad.NotFound
            } else {
                cachedStrandsHintOr(date, e)
            }
        } catch (e: IOException) {
            cachedStrandsHintOr(date, e)
        }
    }

    private suspend fun cachedStrandsHintOr(date: String, cause: Exception): StrandsHintLoad {
        val cached = strandsHintDao.getByDate(date) ?: return StrandsHintLoad.Failed(
            cause.message ?: "network error",
        )
        return try {
            val parsed = WordGamesJson.json.decodeFromString<StrandsHintResponse>(cached.rawJson)
            StrandsHintLoad.Found(parsed.toDomain(), fromCache = true)
        } catch (e: Exception) {
            StrandsHintLoad.Failed("cached strands hints for $date could not be decoded")
        }
    }

    /**
     * Today's Strands Sidekick artwork (T5 / T2-N1); "today" is the Melbourne
     * date from the clock. The server only advertises ``image_url`` when the
     * article's image exists, so callers gate the request on that (D43).
     * Bytes over HTTP → game-prefixed file cache → local path for the UI.
     */
    suspend fun loadTodayStrandsArtwork(): ArtworkLoad {
        val today = today()
        return fetchStrandsArtwork(today) { api.strandsHintImage(today) }
    }

    /** Strands artwork for an explicit ``YYYY-MM-DD``. */
    suspend fun loadStrandsArtwork(date: String): ArtworkLoad =
        fetchStrandsArtwork(date) { api.strandsHintImage(date) }

    private suspend fun fetchStrandsArtwork(
        date: String,
        call: suspend () -> ResponseBody,
    ): ArtworkLoad {
        return try {
            val bytes = call().bytes()
            val path = artworkCache.save(date, bytes, GAME_KEY_STRANDS)
            ArtworkLoad.Found(path, fromCache = false)
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) {
                // No Sidekick artwork for that day — documented, cache not
                // consulted (404 is authoritative, same rule as puzzles).
                ArtworkLoad.NotFound
            } else {
                cachedStrandsArtworkOr(date, e)
            }
        } catch (e: IOException) {
            cachedStrandsArtworkOr(date, e)
        }
    }

    private suspend fun cachedStrandsArtworkOr(date: String, cause: Exception): ArtworkLoad {
        val cached = artworkCache.path(date, GAME_KEY_STRANDS)
            ?: return ArtworkLoad.Failed(cause.message ?: "network error")
        return ArtworkLoad.Found(cached, fromCache = true)
    }

    // ------------------------------------------------------------------
    // Sudoku (A1): the day's three puzzles — mirroring the Wordle/Strands
    // paths exactly: offline-first (network → write-through to Room → cache
    // fallback); 404 → NotFound (authoritative); 429/IOException → keep
    // serving cache, never crash. One fetch covers the whole day (the server
    // serves easy/medium/hard together, plan §4.3), so the write-through
    // replaces every row for the date in one transaction. There is no Sudoku
    // artwork (plan §1: hints are grid-based, no companion article) — no image
    // path — and the hint endpoint is not called by the app: the reveal order
    // and the solutions ship in the payload so check/reveal/hint run offline
    // (the spoiler gate is UI-level, D47).
    // ------------------------------------------------------------------

    /** Today's Sudoku puzzles; "today" is the **Melbourne** date from the clock. */
    suspend fun loadTodaySudokuPuzzles(): SudokuPuzzlesLoad {
        val today = today()
        return fetchSudokuPuzzles(today) { api.sudokuPuzzleToday() }
    }

    /** Sudoku puzzles for an explicit ``YYYY-MM-DD``. */
    suspend fun loadSudokuPuzzles(date: String): SudokuPuzzlesLoad =
        fetchSudokuPuzzles(date) { api.sudokuPuzzle(date) }

    private suspend fun fetchSudokuPuzzles(
        date: String,
        call: suspend () -> SudokuResponse,
    ): SudokuPuzzlesLoad {
        return try {
            val response = call()
            response.dayRollHour?.let { saveDayRollHour(it) }
            sudokuPuzzleDao.replaceByDate(date, response.toEntities(clock.now().toEpochMilli()))
            SudokuPuzzlesLoad.Found(response.toDomain(), fromCache = false)
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) {
                // 404 is authoritative — the server has not scraped this date.
                SudokuPuzzlesLoad.NotFound
            } else {
                // 429 and everything else: keep serving cache, do not crash.
                cachedSudokuPuzzlesOr(date, e)
            }
        } catch (e: IOException) {
            cachedSudokuPuzzlesOr(date, e)
        }
    }

    private suspend fun cachedSudokuPuzzlesOr(date: String, cause: Exception): SudokuPuzzlesLoad {
        val rows = sudokuPuzzleDao.getByDate(date)
        if (rows.isEmpty()) {
            return SudokuPuzzlesLoad.Failed(cause.message ?: "network error")
        }
        return try {
            SudokuPuzzlesLoad.Found(rows.toDay(date), fromCache = true)
        } catch (e: Exception) {
            SudokuPuzzlesLoad.Failed("cached sudoku puzzles for $date could not be decoded")
        }
    }

    // ------------------------------------------------------------------
    // Local user state (D30): hint reveals + in-progress game, per date
    // ------------------------------------------------------------------

    /** Colour indices whose hint word the player revealed for [date]. */
    suspend fun loadHintReveals(date: String): Set<Int> {
        val stored = hintRevealDao.getByDate(date) ?: return emptySet()
        return runCatching {
            WordGamesJson.json
                .decodeFromString(IntArraySerializer(), stored.colourIndicesJson)
                .toSet()
        }.getOrDefault(emptySet())
    }

    /** Persists the reveal set for [date] (overwrites the previous set). */
    suspend fun saveHintReveals(date: String, colourIndices: Set<Int>) {
        hintRevealDao.upsert(
            HintRevealEntity(
                date = date,
                colourIndicesJson = WordGamesJson.json.encodeToString(
                    IntArraySerializer(),
                    colourIndices.toIntArray(),
                ),
                savedAt = clock.now().toEpochMilli(),
            ),
        )
    }

    /** The persisted in-progress game for [date], or null when none exists. */
    suspend fun loadSavedGame(date: String): SavedGameState? {
        val stored = gameStateDao.getByDate(date) ?: return null
        return runCatching {
            WordGamesJson.json.decodeFromString(SavedGameState.serializer(), stored.stateJson)
        }.getOrNull()
    }

    /**
     * Persists the engine snapshot for [date] with the play time so far;
     * feedback is never stored. Whether the result already reached the
     * leaderboard is kept from the row being replaced.
     */
    suspend fun saveGame(date: String, state: ConnectionsGameState, elapsedMs: Long = 0) {
        savedGameLock.withLock {
            val submitted = loadSavedGame(date)?.resultSubmitted ?: false
            writeSaved(date, state.toSaved().copy(elapsedMs = elapsedMs, resultSubmitted = submitted))
        }
    }

    /** Marks the latest saved row for [date] as sent to the leaderboard. */
    private suspend fun markSubmitted(date: String) {
        savedGameLock.withLock {
            val latest = loadSavedGame(date) ?: return
            writeSaved(date, latest.copy(resultSubmitted = true))
        }
    }

    private suspend fun writeSaved(date: String, saved: SavedGameState) {
        gameStateDao.upsert(
            GameStateEntity(
                date = date,
                stateJson = WordGamesJson.json.encodeToString(SavedGameState.serializer(), saved),
                savedAt = clock.now().toEpochMilli(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // Wordle local user state (W3 / D30): the in-progress Wordle game, per
    // date — mirrors the Connections saved-game pattern exactly (opaque JSON
    // payload in wordle_game_states; the resultSubmitted flag is kept from the
    // row being replaced so a finished game is sent to the leaderboard once).
    // ------------------------------------------------------------------

    /** The persisted in-progress Wordle game for [date], or null when none exists. */
    suspend fun loadWordleGame(date: String): SavedWordleGameState? {
        val stored = wordleGameStateDao.getByDate(date) ?: return null
        return runCatching {
            WordGamesJson.json.decodeFromString(SavedWordleGameState.serializer(), stored.stateJson)
        }.getOrNull()
    }

    /**
     * Persists the Wordle engine snapshot for [date] with the play time so far
     * (D35); whether the result already reached the leaderboard is kept from
     * the row being replaced (mirrors [saveGame]).
     */
    suspend fun saveWordleGame(date: String, state: WordleGameState, elapsedMs: Long = 0) {
        wordleGameLock.withLock {
            val submitted = loadWordleGame(date)?.resultSubmitted ?: false
            writeSavedWordle(
                date,
                state.toSaved().copy(elapsedMs = elapsedMs, resultSubmitted = submitted),
            )
        }
    }

    /** Marks the latest saved Wordle row for [date] as sent to the leaderboard. */
    private suspend fun markWordleSubmitted(date: String) {
        wordleGameLock.withLock {
            val latest = loadWordleGame(date) ?: return
            writeSavedWordle(date, latest.copy(resultSubmitted = true))
        }
    }

    private suspend fun writeSavedWordle(date: String, saved: SavedWordleGameState) {
        wordleGameStateDao.upsert(
            WordleGameStateEntity(
                date = date,
                stateJson = WordGamesJson.json.encodeToString(
                    SavedWordleGameState.serializer(),
                    saved,
                ),
                savedAt = clock.now().toEpochMilli(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // Strands local user state (T2 / D30): the in-progress Strands game, per
    // date — mirrors the Wordle saved-game pattern exactly (opaque JSON
    // payload in strands_game_states; the resultSubmitted flag is kept from the
    // row being replaced so a finished game is sent to the leaderboard once).
    // T5 closed the dormant submit seam (with markStrandsSubmitted) — exactly
    // as W3 closed W2's dormant Wordle seam; an unknown game key still
    // submits nothing.
    // ------------------------------------------------------------------

    /** The persisted in-progress Strands game for [date], or null when none exists. */
    suspend fun loadStrandsGame(date: String): SavedStrandsGameState? {
        val stored = strandsGameStateDao.getByDate(date) ?: return null
        return runCatching {
            WordGamesJson.json.decodeFromString(SavedStrandsGameState.serializer(), stored.stateJson)
        }.getOrNull()
    }

    /**
     * Persists the Strands engine snapshot for [date] with the play time so far
     * (D35); whether the result already reached the leaderboard is kept from
     * the row being replaced (mirrors [saveWordleGame]). Transient engine
     * state (the path being traced, the last submission's feedback) is dropped
     * by [StrandsGameState.toSaved] — a restore never resurrects a flash.
     */
    suspend fun saveStrandsGame(date: String, state: StrandsGameState, elapsedMs: Long = 0) {
        strandsGameLock.withLock {
            val submitted = loadStrandsGame(date)?.resultSubmitted ?: false
            writeSavedStrands(
                date,
                state.toSaved().copy(elapsedMs = elapsedMs, resultSubmitted = submitted),
            )
        }
    }

    private suspend fun writeSavedStrands(date: String, saved: SavedStrandsGameState) {
        strandsGameStateDao.upsert(
            StrandsGameStateEntity(
                date = date,
                stateJson = WordGamesJson.json.encodeToString(
                    SavedStrandsGameState.serializer(),
                    saved,
                ),
                savedAt = clock.now().toEpochMilli(),
            ),
        )
    }

    /** Marks the latest saved Strands row for [date] as sent to the leaderboard. */
    private suspend fun markStrandsSubmitted(date: String) {
        strandsGameLock.withLock {
            val latest = loadStrandsGame(date) ?: return
            writeSavedStrands(date, latest.copy(resultSubmitted = true))
        }
    }

    // ------------------------------------------------------------------
    // Sudoku local user state (A1 / D30): the in-progress Sudoku game, per
    // (Melbourne date, difficulty) — a day carries three puzzles, so the row
    // is keyed by the pair. Mirrors the Wordle/Strands saved-game pattern:
    // opaque JSON payload in sudoku_game_state; the resultSubmitted flag is
    // kept from the row being replaced so a finished game is sent to the
    // leaderboard once (A4 submits per difficulty). The play clock is folded
    // at save time (a running stretch joins the accumulated time; the start
    // stamp is never persisted), so a restore can never count the time the
    // app was away (D35).
    // ------------------------------------------------------------------

    /** The persisted in-progress Sudoku game for [date]/[difficulty], or null when none exists. */
    suspend fun loadSudokuGame(date: String, difficulty: String): SavedSudokuGameState? {
        val stored = sudokuGameStateDao.getByDateAndDifficulty(date, difficulty) ?: return null
        return runCatching {
            WordGamesJson.json.decodeFromString(SavedSudokuGameState.serializer(), stored.stateJson)
        }.getOrNull()
    }

    /**
     * Persists the Sudoku engine snapshot for [date]/[difficulty] (D30) with
     * the play clock folded in (D35); whether the result already reached the
     * leaderboard is kept from the row being replaced (mirrors
     * [saveWordleGame]). Derived engine state (outcome/stars) is not stored —
     * [SudokuGameState.toSaved] drops it and the engine re-derives it on
     * restore (D39 pattern).
     */
    suspend fun saveSudokuGame(date: String, difficulty: String, state: SudokuGameState) {
        sudokuGameLock.withLock {
            val submitted = loadSudokuGame(date, difficulty)?.resultSubmitted ?: false
            writeSavedSudoku(
                date,
                difficulty,
                state.toSaved(clock.now().toEpochMilli()).copy(resultSubmitted = submitted),
            )
        }
    }

    private suspend fun writeSavedSudoku(date: String, difficulty: String, saved: SavedSudokuGameState) {
        sudokuGameStateDao.upsert(
            SudokuGameStateEntity(
                puzzleDate = date,
                difficulty = difficulty,
                stateJson = WordGamesJson.json.encodeToString(
                    SavedSudokuGameState.serializer(),
                    saved,
                ),
                savedAt = clock.now().toEpochMilli(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // Family Leaderboard (D35)
    // ------------------------------------------------------------------

    /**
     * Sends the finished game saved for [date] to the leaderboard, once, for
     * [game] (D35; W2 generalises the game key). Returns null when there is
     * nothing to send (still playing, or already sent). A 409 (the day rolled
     * over) or 422 can never succeed, so the result is marked sent; offline and
     * other failures are retried next time.
     *
     * **Connections** (the default) is unchanged: the result is derived from the
     * saved in-progress state and the row's `resultSubmitted` flag keeps it from
     * being sent twice; the request carries no `game` (the server defaults to
     * connections — the deployed 0.2.0 behaviour). **Wordle** (W3): the result
     * is derived from the saved Wordle state in `wordle_game_states` and the
     * request carries `game = GAME_KEY_WORDLE`, so it lands on the Wordle board.
     * **Strands** (T5): the result is derived from the saved Strands state in
     * `strands_game_states` and the request carries `game = GAME_KEY_STRANDS`.
     *
     * **Sudoku** (A4): the saved row is keyed by (date, **difficulty**) — a day
     * carries three puzzles and each completed difficulty is its own board
     * entry (plan §0, S2). [difficulty] names the row to send; null (the
     * leaderboard board's retry, which does not know which difficulties were
     * played) scans the day's cached puzzles and sends every finished, unsent
     * one — the server keeps one entry per (day, game, player, difficulty), so
     * each difficulty is its own POST and the `resultSubmitted` flag still
     * keeps each to once.
     */
    suspend fun submitResultIfNeeded(
        date: String,
        player: PlayerIdentity,
        game: String = GAME_KEY_CONNECTIONS,
        difficulty: String? = null,
    ): LeaderboardLoad? =
        submitLock.withLock {
            when (game) {
                GAME_KEY_CONNECTIONS -> {
                    val saved = loadSavedGame(date) ?: return@withLock null
                    if (saved.outcome == SavedOutcome.Ongoing || saved.resultSubmitted) {
                        return@withLock null
                    }
                    val lost = saved.outcome == SavedOutcome.Lost
                    val request = LeaderboardSubmitRequest(
                        playerId = player.id,
                        name = player.name,
                        stars = ConnectionsGame.starsFor(lost, saved.mistakes, saved.hintUsed),
                        solved = !lost,
                        seconds = (saved.elapsedMs / 1000).coerceIn(0, MAX_RESULT_SECONDS).toInt(),
                    )
                    try {
                        val board = api.submitLeaderboard(date, request).toDomain()
                        markSubmitted(date)
                        LeaderboardLoad.Loaded(board)
                    } catch (e: HttpException) {
                        if (e.code() == HTTP_CONFLICT || e.code() == HTTP_UNPROCESSABLE) {
                            markSubmitted(date)
                        }
                        LeaderboardLoad.Failed(e.message ?: "server error")
                    } catch (e: IOException) {
                        LeaderboardLoad.Failed(e.message ?: "network error")
                    }
                }

                GAME_KEY_WORDLE -> submitWordleResultLocked(date, player)

                GAME_KEY_STRANDS -> submitStrandsResultLocked(date, player)

                GAME_KEY_SUDOKU -> submitSudokuResultsLocked(date, player, difficulty)

                // An unknown game key never reaches the server (it would 422):
                // there is nothing to send until that game's codec lands.
                else -> null
            }
        }

    /**
     * Wordle leaderboard submit (W3 — closes the W2 dormant seam). Reads the
     * saved Wordle state for [date], derives stars / solved / seconds from the
     * persisted primitives (the star rule [WordleGame.starsFor] is the source
     * of truth — the payload's star snapshot is not read back, see
     * [SavedWordleGameState]), and submits with `game = GAME_KEY_WORDLE` so the
     * result lands on the Wordle board. The row's `resultSubmitted` flag keeps
     * a finished game from being sent twice; a 409 (the day rolled over) or
     * 422 can never succeed, so the result is marked sent; offline and other
     * failures are retried next time — exactly the Connections semantics.
     */
    private suspend fun submitWordleResultLocked(
        date: String,
        player: PlayerIdentity,
    ): LeaderboardLoad? {
        val saved = loadWordleGame(date) ?: return null
        if (saved.outcome == SavedOutcome.Ongoing || saved.resultSubmitted) {
            return null
        }
        // Giving up takes the player out of the day's competition (D47).
        if (saved.gaveUp) return null
        val lost = saved.outcome == SavedOutcome.Lost
        val wrongGuesses = saved.guessesUsed - if (saved.solved) 1 else 0
        val request = LeaderboardSubmitRequest(
            playerId = player.id,
            name = player.name,
            stars = WordleGame.starsFor(lost, wrongGuesses, saved.hintUsed),
            solved = !lost,
            seconds = (saved.elapsedMs / 1000).coerceIn(0, MAX_RESULT_SECONDS).toInt(),
            game = GAME_KEY_WORDLE,
        )
        return try {
            val board = api.submitLeaderboard(date, request).toDomain()
            markWordleSubmitted(date)
            LeaderboardLoad.Loaded(board)
        } catch (e: HttpException) {
            if (e.code() == HTTP_CONFLICT || e.code() == HTTP_UNPROCESSABLE) {
                markWordleSubmitted(date)
            }
            LeaderboardLoad.Failed(e.message ?: "server error")
        } catch (e: IOException) {
            LeaderboardLoad.Failed(e.message ?: "network error")
        }
    }

    /**
     * Strands leaderboard submit (T5 — closes T2's dormant seam). Reads the
     * saved Strands state AND the cached puzzle for [date], then restores the
     * real [StrandsGame] engine so its **derived** outcome and stars (D39's
     * single source of truth, [StrandsGame.starsFor]) decide the payload — the
     * UI never recomputes stars. Only a finished game is sent; the row's
     * `resultSubmitted` flag keeps it to once; a 409 (the day rolled over)
     * or 422 can never succeed, so the result is marked sent; offline and
     * other failures are retried next time — exactly the Wordle semantics.
     */
    private suspend fun submitStrandsResultLocked(
        date: String,
        player: PlayerIdentity,
    ): LeaderboardLoad? {
        val saved = loadStrandsGame(date) ?: return null
        if (saved.resultSubmitted) return null
        // Giving up takes the player out of the day's competition (D48).
        if (saved.gaveUp) return null
        val cached = strandsPuzzleDao.getByDate(date) ?: return null
        val puzzle = runCatching {
            WordGamesJson.json.decodeFromString<StrandsPuzzleResponse>(cached.rawJson).toDomain()
        }.getOrNull() ?: return null
        val engine = StrandsGame(puzzle)
        engine.restore(saved.toEngineState(puzzle))
        val outcome = engine.state.outcome
        if (outcome == GameOutcome.Ongoing) return null

        val request = LeaderboardSubmitRequest(
            playerId = player.id,
            name = player.name,
            stars = engine.state.stars,
            solved = outcome == GameOutcome.Won,
            seconds = (saved.elapsedMs / 1000).coerceIn(0, MAX_RESULT_SECONDS).toInt(),
            game = GAME_KEY_STRANDS,
        )
        return try {
            val board = api.submitLeaderboard(date, request).toDomain()
            markStrandsSubmitted(date)
            LeaderboardLoad.Loaded(board)
        } catch (e: HttpException) {
            if (e.code() == HTTP_CONFLICT || e.code() == HTTP_UNPROCESSABLE) {
                markStrandsSubmitted(date)
            }
            LeaderboardLoad.Failed(e.message ?: "server error")
        } catch (e: IOException) {
            LeaderboardLoad.Failed(e.message ?: "network error")
        }
    }

    /**
     * Sudoku leaderboard submit (A4 — closes the A1 dormant seam). A Sudoku day
     * carries three puzzles, so the saved row is keyed by (date, **difficulty**)
     * and each completed difficulty is its own board entry (plan §0, S2).
     *
     * [difficulty] null (the leaderboard board's retry — [LeaderboardViewModel]
     * does not know which difficulties were played) scans the day's cached
     * puzzles and sends every finished, unsent one; a non-null difficulty sends
     * exactly that row. A failure on any difficulty marks the whole retry
     * pending, so the board's "added when you're back online" line covers the
     * lot; the per-row `resultSubmitted` flag still keeps each difficulty to
     * one POST (D35).
     */
    private suspend fun submitSudokuResultsLocked(
        date: String,
        player: PlayerIdentity,
        difficulty: String?,
    ): LeaderboardLoad? {
        val difficulties = difficulty?.let { listOf(it) }
            ?: sudokuPuzzleDao.getByDate(date).map { it.difficulty }
        var failed: LeaderboardLoad.Failed? = null
        var loaded: LeaderboardLoad.Loaded? = null
        for (key in difficulties) {
            when (val result = submitSudokuResultLocked(date, player, key)) {
                is LeaderboardLoad.Failed -> failed = result
                is LeaderboardLoad.Loaded -> loaded = result
                null -> Unit // nothing to send for this difficulty
            }
        }
        return failed ?: loaded
    }

    /**
     * One Sudoku difficulty's submit, mirroring [submitStrandsResultLocked]:
     * reads the saved (date, difficulty) row AND the cached puzzle, restores
     * the real [SudokuGame] engine so its **derived** outcome and stars (D39's
     * single source of truth, [SudokuGame.starsFor] — the play screen's live
     * projection is never read back) decide the payload, and submits with
     * `game = GAME_KEY_SUDOKU` + `difficulty` so the result lands as its own
     * entry on the Sudoku board. Only a finished game is sent; a give-up is
     * never sent (D47/D48); the row's `resultSubmitted` flag keeps it to once;
     * a 409 (the day rolled over) or 422 can never succeed, so the result is
     * marked sent; offline and other failures are retried next time.
     */
    private suspend fun submitSudokuResultLocked(
        date: String,
        player: PlayerIdentity,
        difficulty: String,
    ): LeaderboardLoad? {
        val saved = loadSudokuGame(date, difficulty) ?: return null
        if (saved.resultSubmitted) return null
        // Giving up takes the player out of the day's competition (D47/D48).
        if (saved.gaveUp) return null
        val cached = sudokuPuzzleDao.getByDate(date).firstOrNull { it.difficulty == difficulty }
            ?: return null
        val puzzle = runCatching { cached.toPuzzle() }.getOrNull() ?: return null
        val engine = SudokuGame(puzzle)
        engine.restore(saved.toEngineState(puzzle))
        val outcome = engine.state.outcome
        if (outcome == GameOutcome.Ongoing) return null

        val request = LeaderboardSubmitRequest(
            playerId = player.id,
            name = player.name,
            // The engine's FINAL derived stars (D39) — the elapsed time the
            // stars were derived from, so the payload can never disagree with
            // the board's star rule.
            stars = engine.state.stars,
            solved = outcome == GameOutcome.Won,
            seconds = (engine.elapsedMs / 1000).coerceIn(0, MAX_RESULT_SECONDS).toInt(),
            game = GAME_KEY_SUDOKU,
            difficulty = difficulty,
        )
        return try {
            val board = api.submitLeaderboard(date, request).toDomain()
            markSudokuSubmitted(date, difficulty)
            LeaderboardLoad.Loaded(board)
        } catch (e: HttpException) {
            if (e.code() == HTTP_CONFLICT || e.code() == HTTP_UNPROCESSABLE) {
                markSudokuSubmitted(date, difficulty)
            }
            LeaderboardLoad.Failed(e.message ?: "server error")
        } catch (e: IOException) {
            LeaderboardLoad.Failed(e.message ?: "network error")
        }
    }

    private suspend fun markSudokuSubmitted(date: String, difficulty: String) {
        sudokuGameLock.withLock {
            val latest = loadSudokuGame(date, difficulty) ?: return
            writeSavedSudoku(date, difficulty, latest.copy(resultSubmitted = true))
        }
    }

    /**
     * Today's leaderboard for [game], with [playerId]'s own row marked. Network
     * only. [game] selects the board (W1b/W2/T5): null → connections (the
     * server default — Connections is unchanged), ``"wordle"`` → the Wordle
     * board, ``"strands"`` → the Strands board; an unknown key is a 422 (never
     * sent by the app).
     */
    suspend fun loadLeaderboard(playerId: String?, game: String? = null): LeaderboardLoad = try {
        LeaderboardLoad.Loaded(api.leaderboardToday(playerId, game).toDomain())
    } catch (e: HttpException) {
        LeaderboardLoad.Failed(e.message ?: "server error")
    } catch (e: IOException) {
        LeaderboardLoad.Failed(e.message ?: "network error")
    }

    companion object {
        const val HTTP_NOT_FOUND = 404
        const val HTTP_CONFLICT = 409
        const val HTTP_UNPROCESSABLE = 422

        /** The server's longest accepted game: one day. */
        const val MAX_RESULT_SECONDS = 24L * 60 * 60
    }
}

// ---------------------------------------------------------------------------
// Domain ↔ entity mapping (the cache stores re-encoded DTO payloads; the
// fields the DTO declares round-trip, unknown fields are dropped)
// ---------------------------------------------------------------------------

private fun Game.toEntity(orderIndex: Int, fetchedAt: Long): GameEntity {
    val endpoints = if (puzzleEndpoint != null || hintEndpoint != null) {
        EndpointsResponse(puzzle = puzzleEndpoint, hint = hintEndpoint)
    } else {
        null
    }
    return GameEntity(
        key = key,
        name = name,
        description = description,
        available = available,
        endpointsJson = endpoints?.let {
            WordGamesJson.json.encodeToString(EndpointsResponse.serializer(), it)
        } ?: "",
        orderIndex = orderIndex,
        fetchedAt = fetchedAt,
    )
}

private fun GameEntity.toDomain(): Game {
    val endpoints = if (endpointsJson.isBlank()) {
        null
    } else {
        runCatching {
            WordGamesJson.json.decodeFromString(EndpointsResponse.serializer(), endpointsJson)
        }.getOrNull()
    }
    return Game(
        key = key,
        name = name,
        description = description,
        available = available,
        puzzleEndpoint = endpoints?.puzzle,
        hintEndpoint = endpoints?.hint,
    )
}

private fun PuzzleResponse.toEntity(fetchedAt: Long): PuzzleEntity = PuzzleEntity(
    date = date,
    // The known wire payload is stored re-encoded: the fields the DTO
    // declares round-trip through the cache; unknown fields are dropped.
    rawJson = WordGamesJson.json.encodeToString(PuzzleResponse.serializer(), this),
    fetchedAt = fetchedAt,
)

private fun HintResponse.toEntity(fetchedAt: Long): HintEntity = HintEntity(
    date = date,
    // The known wire payload is stored re-encoded: the reveal words
    // (including nulls) and the artwork URL round-trip through the cache;
    // unknown fields are dropped.
    rawJson = WordGamesJson.json.encodeToString(HintResponse.serializer(), this),
    fetchedAt = fetchedAt,
)

private fun WordlePuzzleResponse.toEntity(fetchedAt: Long): WordlePuzzleEntity = WordlePuzzleEntity(
    date = date,
    // The known wire payload is stored re-encoded: the fields the DTO
    // declares round-trip through the cache; unknown fields are dropped.
    rawJson = WordGamesJson.json.encodeToString(WordlePuzzleResponse.serializer(), this),
    fetchedAt = fetchedAt,
)

private fun WordleHintResponse.toEntity(fetchedAt: Long): WordleHintEntity = WordleHintEntity(
    date = date,
    // The known wire payload is stored re-encoded: the clues, spoiler and
    // artwork URL round-trip through the cache; unknown fields are dropped.
    rawJson = WordGamesJson.json.encodeToString(WordleHintResponse.serializer(), this),
    fetchedAt = fetchedAt,
)

private fun StrandsPuzzleResponse.toEntity(fetchedAt: Long): StrandsPuzzleEntity = StrandsPuzzleEntity(
    date = date,
    // The known wire payload is stored re-encoded: the fields the DTO
    // declares round-trip through the cache; unknown fields are dropped.
    rawJson = WordGamesJson.json.encodeToString(StrandsPuzzleResponse.serializer(), this),
    fetchedAt = fetchedAt,
)

private fun StrandsHintResponse.toEntity(fetchedAt: Long): StrandsHintEntity = StrandsHintEntity(
    date = date,
    // The known wire payload is stored re-encoded: the four rows (including a
    // null image_url) round-trip through the cache; unknown fields are dropped.
    rawJson = WordGamesJson.json.encodeToString(StrandsHintResponse.serializer(), this),
    fetchedAt = fetchedAt,
)

// ---------------------------------------------------------------------------
// Sudoku mapping (A1): the day's payload is stored as one row per difficulty
// (the cache table is keyed by (date, difficulty) — plan §4.2's row shape).
// The content columns are JSON arrays of the 81 board digits / the reveal
// order; the source identity rides alongside. Cache reads reconstruct the day:
// the difficulty options come back in the server's canonical order (easy,
// medium, hard — the order the server serves, sudoku.DIFFICULTIES), with any
// unexpected key after it.
// ---------------------------------------------------------------------------

/** The canonical difficulty order the server serves (plan §4.3). */
private val SUDOKU_DIFFICULTY_ORDER = listOf("easy", "medium", "hard")

private fun SudokuResponse.toEntities(fetchedAt: Long): List<SudokuPuzzleEntity> =
    puzzles.map { (difficulty, puzzle) ->
        SudokuPuzzleEntity(
            puzzleDate = date,
            difficulty = difficulty,
            givensJson = WordGamesJson.json.encodeToString(
                IntArraySerializer(),
                puzzle.givens.toIntArray(),
            ),
            solutionJson = WordGamesJson.json.encodeToString(
                IntArraySerializer(),
                puzzle.solution.toIntArray(),
            ),
            hintsJson = WordGamesJson.json.encodeToString(
                IntArraySerializer(),
                puzzle.hints.toIntArray(),
            ),
            sourceId = puzzle.sourceId,
            version = puzzle.version,
            fetchedAt = fetchedAt,
        )
    }

/**
 * One cached row → the engine's play shape (the submit branch rebuilds the
 * engine from it, A4). Decoding failures surface to the caller, which guards
 * them with [runCatching] exactly like [toDay] does for a cache read.
 */
private fun SudokuPuzzleEntity.toPuzzle(): SudokuPuzzle = SudokuPuzzle(
    date = puzzleDate,
    difficulty = difficulty,
    givens = WordGamesJson.json
        .decodeFromString(IntArraySerializer(), givensJson)
        .toList(),
    solution = WordGamesJson.json
        .decodeFromString(IntArraySerializer(), solutionJson)
        .toList(),
    hints = WordGamesJson.json
        .decodeFromString(IntArraySerializer(), hintsJson)
        .toList(),
)

private fun List<SudokuPuzzleEntity>.toDay(date: String): SudokuDay {
    val puzzles = map { row ->
        row.difficulty to row.toPuzzle().copy(date = date)
    }.toMap()
    val options = SUDOKU_DIFFICULTY_ORDER.filter { it in puzzles } +
        puzzles.keys.filterNot { it in SUDOKU_DIFFICULTY_ORDER }
    return SudokuDay(date = date, difficultyOptions = options, puzzles = puzzles)
}

private fun LeaderboardResponse.toDomain(): Leaderboard = Leaderboard(
    date = date,
    title = title,
    entries = entries.map {
        LeaderboardEntry(
            rank = it.rank,
            name = it.name,
            stars = it.stars,
            solved = it.solved,
            seconds = it.seconds,
            isYou = it.isYou,
            // S2/A4: the Sudoku board tags each entry with its difficulty;
            // every other game's rows carry null (the server sends the key,
            // defensively defaulted here).
            difficulty = it.difficulty,
        )
    },
)
