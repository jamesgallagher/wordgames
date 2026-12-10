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
import io.github.jamesgallagher.wordgames.data.remote.WordGamesApi
import io.github.jamesgallagher.wordgames.data.remote.dto.EndpointsResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.AppClock
import io.github.jamesgallagher.wordgames.domain.Game
import io.github.jamesgallagher.wordgames.domain.Hint
import io.github.jamesgallagher.wordgames.domain.Puzzle
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGameState
import io.github.jamesgallagher.wordgames.domain.melbourneToday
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
    private val artworkCache: ArtworkCache,
    private val clock: AppClock,
) {

    /** Load the game registry: network first, cache fallback. */
    suspend fun loadGames(): GamesLoad {
        return try {
            val response = api.games()
            val games = response.toDomain()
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
        val today = melbourneToday(clock).toString()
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
        val today = melbourneToday(clock).toString()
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
        val today = melbourneToday(clock).toString()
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

    /** Persists the engine snapshot for [date]; feedback is never stored. */
    suspend fun saveGame(date: String, state: ConnectionsGameState) {
        gameStateDao.upsert(
            GameStateEntity(
                date = date,
                stateJson = WordGamesJson.json.encodeToString(
                    SavedGameState.serializer(),
                    state.toSaved(),
                ),
                savedAt = clock.now().toEpochMilli(),
            ),
        )
    }

    companion object {
        const val HTTP_NOT_FOUND = 404
    }
}

// ---------------------------------------------------------------------------
// Domain ↔ entity mapping (cache round-trip keeps raw payloads verbatim)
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
    // Store the wire payload verbatim: unknown fields survive cache round-trips.
    rawJson = WordGamesJson.json.encodeToString(PuzzleResponse.serializer(), this),
    fetchedAt = fetchedAt,
)

private fun HintResponse.toEntity(fetchedAt: Long): HintEntity = HintEntity(
    date = date,
    // Store the wire payload verbatim: the reveal words (including nulls) and
    // the artwork URL survive cache round-trips exactly as the server sent them.
    rawJson = WordGamesJson.json.encodeToString(HintResponse.serializer(), this),
    fetchedAt = fetchedAt,
)

