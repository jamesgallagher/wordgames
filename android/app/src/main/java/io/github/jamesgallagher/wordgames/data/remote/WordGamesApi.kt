package io.github.jamesgallagher.wordgames.data.remote

import io.github.jamesgallagher.wordgames.data.remote.dto.GamesResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse
import retrofit2.http.GET
import retrofit2.http.Path

/**
 * The public WordGames API (decision D20: open, no login). Shapes mirror
 * ``server/app/api.py`` exactly; the server rate-limits public endpoints
 * (~120 req/hour/IP) and answers 429 — the repository treats that as
 * "keep serving cache", never as a crash.
 */
interface WordGamesApi {

    /** Game registry — the menu renders whatever list comes back (D13). */
    @GET("api/games")
    suspend fun games(): GamesResponse

    /** Today's puzzle on the server's Melbourne clock; 404 until scraped. */
    @GET("api/puzzle/today")
    suspend fun puzzleToday(): PuzzleResponse

    /** Puzzle for an explicit ``YYYY-MM-DD``; 404 when missing. */
    @GET("api/puzzle/{date}")
    suspend fun puzzle(@Path("date") date: String): PuzzleResponse

    /** Hint reveal words + artwork URL for a date; UI lands in Stage B3. */
    @GET("api/hint/{date}")
    suspend fun hint(@Path("date") date: String): HintResponse
}
