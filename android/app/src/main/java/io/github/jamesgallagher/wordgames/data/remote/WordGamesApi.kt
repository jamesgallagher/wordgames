package io.github.jamesgallagher.wordgames.data.remote

import io.github.jamesgallagher.wordgames.data.remote.dto.GamesResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardSubmitRequest
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.SudokuResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.StrandsHintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.StrandsPuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.VersionResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.WordleHintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.WordlePuzzleResponse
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

    // -- Wordle (W1b server / W2 app foundation) ------------------------------
    // Kept on this single interface so the one FakeWordGamesApi boundary covers
    // every HTTP call the app makes (AGENTS.md D26). Shapes mirror
    // ``server/app/api.py`` exactly.

    /** Today's Wordle puzzle on the server's Melbourne clock; 404 until scraped. */
    @GET("api/wordle/today")
    suspend fun wordlePuzzleToday(): WordlePuzzleResponse

    /** Wordle puzzle for an explicit ``YYYY-MM-DD``; 404 missing, 422 malformed. */
    @GET("api/wordle/{date}")
    suspend fun wordlePuzzle(@Path("date") date: String): WordlePuzzleResponse

    /**
     * Wordle hints + spoiler + artwork URL for a date; 404 missing. [imageUrl]
     * is ``/api/wordle/{date}/image`` or null (no artwork → hide the block).
     */
    @GET("api/wordle/{date}/hint")
    suspend fun wordleHint(@Path("date") date: String): WordleHintResponse

    /**
     * The Wordle artwork bytes for a date (server contract:
     * ``GET /api/wordle/{date}/image`` → raw bytes, 404 missing). Returned as a
     * raw [ResponseBody] (no JSON converter); the repository caches the bytes
     * into the game-prefixed [io.github.jamesgallagher.wordgames.data.artwork.ArtworkCache].
     */
    @GET("api/wordle/{date}/image")
    suspend fun wordleHintImage(@Path("date") date: String): ResponseBody

    // -- Strands (T1d server / T2 app foundation / T5 hint artwork) ------------
    // Kept on this single interface so the one FakeWordGamesApi boundary covers
    // every HTTP call the app makes (AGENTS.md D26). Shapes mirror
    // ``server/app/strands/api.py`` exactly. T5 wires the Sidekick artwork
    // endpoint below (S2 added ``GET /api/strands/{date}/image`` + the hint
    // payload's non-null ``image_url`` when an image exists, D43).

    /** Today's Strands puzzle on the server's Melbourne clock; 404 until made. */
    @GET("api/strands/today")
    suspend fun strandsPuzzleToday(): StrandsPuzzleResponse

    /** Strands puzzle for an explicit ``YYYY-MM-DD``; 404 when missing. */
    @GET("api/strands/{date}")
    suspend fun strandsPuzzle(@Path("date") date: String): StrandsPuzzleResponse

    /**
     * The four Strands lightbulb rows + artwork URL for a date; 404 missing.
     * [StrandsHintResponse.imageUrl] is null until the server has artwork for
     * the date (no artwork → the hint screen hides the block).
     */
    @GET("api/strands/{date}/hint")
    suspend fun strandsHint(@Path("date") date: String): StrandsHintResponse

    /**
     * The day's Sidekick artwork bytes for a date (S2 server contract:
     * ``GET /api/strands/{date}/image`` → FileResponse, 404 when the article
     * was missing or the artwork file is gone, D43). A raw [ResponseBody] —
     * Retrofit handles it natively, no JSON converter involved. The repository
     * caches the bytes under the **strands** key in the game-prefixed
     * [io.github.jamesgallagher.wordgames.data.artwork.ArtworkCache], so a
     * date's Connections/Wordle/Strands images never collide (T2-N1).
     */
    @GET("api/strands/{date}/image")
    suspend fun strandsHintImage(@Path("date") date: String): ResponseBody

    // -- Sudoku (S1 server / A1 app foundation) --------------------------------
    // Kept on this single interface so the one FakeWordGamesApi boundary covers
    // every HTTP call the app makes (AGENTS.md D26). Shapes mirror
    // ``server/app/api.py`` exactly (plan §4.3). Sudoku has no artwork and no
    // hint endpoint the app calls — the reveal order and the solutions ship in
    // the puzzle payload so check/reveal/hint run offline (D7); the spoiler
    // gate is UI-level (D47).

    /** Today's Sudoku puzzles on the server's Melbourne clock; 404 until scraped. */
    @GET("api/sudoku/today")
    suspend fun sudokuPuzzleToday(): SudokuResponse

    /** Sudoku puzzles for an explicit ``YYYY-MM-DD``; 404 when missing. */
    @GET("api/sudoku/{date}")
    suspend fun sudokuPuzzle(@Path("date") date: String): SudokuResponse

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
     * install's own row (``is_you``); the id itself is never returned. [game]
     * selects the board (W1b/W2): absent → connections (the server default),
     * ``"wordle"`` → the Wordle board; an unknown key is a 422.
     */
    @GET("api/leaderboard/today")
    suspend fun leaderboardToday(
        @Query("player") player: String?,
        @Query("game") game: String?,
    ): LeaderboardResponse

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
