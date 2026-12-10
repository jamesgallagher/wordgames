package io.github.jamesgallagher.wordgames.data.repo

import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.db.GameDao
import io.github.jamesgallagher.wordgames.data.db.GameEntity
import io.github.jamesgallagher.wordgames.data.db.PuzzleDao
import io.github.jamesgallagher.wordgames.data.db.PuzzleEntity
import io.github.jamesgallagher.wordgames.data.remote.WordGamesApi
import io.github.jamesgallagher.wordgames.data.remote.dto.EndpointsResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.AppClock
import io.github.jamesgallagher.wordgames.domain.Game
import io.github.jamesgallagher.wordgames.domain.Puzzle
import io.github.jamesgallagher.wordgames.domain.melbourneToday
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

