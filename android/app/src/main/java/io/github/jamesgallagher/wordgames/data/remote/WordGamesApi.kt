package io.github.jamesgallagher.wordgames.data.remote

import io.github.jamesgallagher.wordgames.data.remote.dto.GamesResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardSubmitRequest
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.VersionResponse
import okhttp3.ResponseBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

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

    /**
     * The daily hint artwork bytes for a date (server contract:
     * ``GET /api/hint/{date}/image`` → FileResponse, 404 when no artwork).
     * Returned as a raw [ResponseBody] — Retrofit handles it natively, no
     * JSON converter involved. The repository caches the bytes into the
     * [io.github.jamesgallagher.wordgames.data.artwork.ArtworkCache].
     */
    @GET("api/hint/{date}/image")
    suspend fun hintImage(@Path("date") date: String): ResponseBody

    /**
     * Latest release manifest (server contract: ``GET /api/app/version`` →
     * ``{version_code, version_name, file, sha256, size_bytes}``). 404 when
     * no release has been published yet — the launch update check treats
     * that (and a 429 rate-limit) as "skip silently", never as an error
     * (Stage B4 / decision D17). Kept on this interface so the single
     * [io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi] boundary
     * covers every HTTP call the app makes (AGENTS.md D26).
     */
    @GET("api/app/version")
    suspend fun appVersion(): VersionResponse

    /**
     * Today's Family Leaderboard (D35), best first. [player] marks this
     * install's own row (``is_you``); the id itself is never returned.
     */
    @GET("api/leaderboard/today")
    suspend fun leaderboardToday(@Query("player") player: String?): LeaderboardResponse

    /**
     * Records a finished game for [date] and returns the board. The first
     * result per player per day stands, so a retry is harmless; 409 means
     * that day's board has closed (the day rolled over).
     */
    @POST("api/leaderboard/{date}")
    suspend fun submitLeaderboard(
        @Path("date") date: String,
        @Body result: LeaderboardSubmitRequest,
    ): LeaderboardResponse
}
