package io.github.jamesgallagher.wordgames.testing

import io.github.jamesgallagher.wordgames.data.remote.WordGamesApi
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
import kotlinx.coroutines.CompletableDeferred
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/**
 * Fake at the **external HTTP boundary** only (AGENTS.md D26): JSON parsing,
 * Room, the repository and the ViewModels all run for real on top of it.
 */
class FakeWordGamesApi : WordGamesApi {

    var gamesResponse: GamesResponse? = null
    var gamesFailure: Exception? = null
    var puzzleResponse: PuzzleResponse? = null
    var puzzleFailure: Exception? = null
    var hintResponse: HintResponse? = null
    var hintFailure: Exception? = null
    var imageResponse: ResponseBody? = null
    var imageFailure: Exception? = null
    var versionResponse: VersionResponse? = null
    var versionFailure: Exception? = null
    /** Optional gate held on the version-check call — lets a test make the
     *  response arrive LATE (e.g. during gameplay), exercising the deferral
     *  gate (rule-6 bug class: modal offer over active gameplay). */
    var versionGate: CompletableDeferred<Unit>? = null

    // -- Wordle (W2): the same external-boundary seam as Connections ----------
    var wordlePuzzleResponse: WordlePuzzleResponse? = null
    var wordlePuzzleFailure: Exception? = null
    var wordleHintResponse: WordleHintResponse? = null
    var wordleHintFailure: Exception? = null
    var wordleImageResponse: ResponseBody? = null
    var wordleImageFailure: Exception? = null

    // -- Strands (T2 / T5 artwork): the same external-boundary seam as the
    // other games now that S2 serves the Sidekick image endpoint (D43).
    var strandsPuzzleResponse: StrandsPuzzleResponse? = null
    var strandsPuzzleFailure: Exception? = null
    var strandsHintResponse: StrandsHintResponse? = null
    var strandsHintFailure: Exception? = null
    var strandsImageResponse: ResponseBody? = null
    var strandsImageFailure: Exception? = null

    // -- Sudoku (A1): the same external-boundary seam as the other games.
    // Sudoku has no artwork and no app-called hint endpoint (plan §1: hints
    // are grid-based; the reveal order + solutions ship in the puzzle
    // payload, D7), so the day's puzzles are the only boundary.
    var sudokuResponse: SudokuResponse? = null
    var sudokuFailure: Exception? = null
    var sudokuCalls = 0

    var leaderboardResponse: LeaderboardResponse? = null
    var leaderboardFailure: Exception? = null
    var submitFailure: Exception? = null
    /** Every result posted, as (date, body). */
    val submissions = mutableListOf<Pair<String, LeaderboardSubmitRequest>>()
    /** The player id each leaderboard read asked about. */
    val leaderboardPlayers = mutableListOf<String?>()
    /** The game key each leaderboard read asked about (W2; null → connections). */
    val leaderboardGames = mutableListOf<String?>()

    var gamesCalls = 0
    var puzzleCalls = 0
    var hintCalls = 0
    var imageCalls = 0
    var versionCalls = 0
    var wordlePuzzleCalls = 0
    var wordleHintCalls = 0
    var wordleImageCalls = 0
    var strandsPuzzleCalls = 0
    var strandsHintCalls = 0
    var strandsImageCalls = 0

    override suspend fun games(): GamesResponse {
        gamesCalls++
        gamesFailure?.let { throw it }
        return gamesResponse ?: error("FakeWordGamesApi: no games response configured")
    }

    override suspend fun puzzleToday(): PuzzleResponse {
        puzzleCalls++
        puzzleFailure?.let { throw it }
        return puzzleResponse ?: error("FakeWordGamesApi: no puzzle response configured")
    }

    override suspend fun puzzle(date: String): PuzzleResponse {
        puzzleCalls++
        puzzleFailure?.let { throw it }
        return puzzleResponse ?: error("FakeWordGamesApi: no puzzle response configured")
    }

    override suspend fun hint(date: String): HintResponse {
        hintCalls++
        hintFailure?.let { throw it }
        return hintResponse ?: error("FakeWordGamesApi: no hint response configured")
    }

    override suspend fun hintImage(date: String): ResponseBody {
        imageCalls++
        imageFailure?.let { throw it }
        return imageResponse ?: error("FakeWordGamesApi: no image response configured")
    }

    override suspend fun wordlePuzzleToday(): WordlePuzzleResponse {
        wordlePuzzleCalls++
        wordlePuzzleFailure?.let { throw it }
        return wordlePuzzleResponse
            ?: error("FakeWordGamesApi: no wordle puzzle response configured")
    }

    override suspend fun wordlePuzzle(date: String): WordlePuzzleResponse {
        wordlePuzzleCalls++
        wordlePuzzleFailure?.let { throw it }
        return wordlePuzzleResponse
            ?: error("FakeWordGamesApi: no wordle puzzle response configured")
    }

    override suspend fun wordleHint(date: String): WordleHintResponse {
        wordleHintCalls++
        wordleHintFailure?.let { throw it }
        return wordleHintResponse ?: error("FakeWordGamesApi: no wordle hint response configured")
    }

    override suspend fun wordleHintImage(date: String): ResponseBody {
        wordleImageCalls++
        wordleImageFailure?.let { throw it }
        return wordleImageResponse ?: error("FakeWordGamesApi: no wordle image response configured")
    }

    override suspend fun strandsPuzzleToday(): StrandsPuzzleResponse {
        strandsPuzzleCalls++
        strandsPuzzleFailure?.let { throw it }
        return strandsPuzzleResponse
            ?: error("FakeWordGamesApi: no strands puzzle response configured")
    }

    override suspend fun strandsPuzzle(date: String): StrandsPuzzleResponse {
        strandsPuzzleCalls++
        strandsPuzzleFailure?.let { throw it }
        return strandsPuzzleResponse
            ?: error("FakeWordGamesApi: no strands puzzle response configured")
    }

    override suspend fun strandsHint(date: String): StrandsHintResponse {
        strandsHintCalls++
        strandsHintFailure?.let { throw it }
        return strandsHintResponse ?: error("FakeWordGamesApi: no strands hint response configured")
    }

    override suspend fun strandsHintImage(date: String): ResponseBody {
        strandsImageCalls++
        strandsImageFailure?.let { throw it }
        return strandsImageResponse ?: error("FakeWordGamesApi: no strands image response configured")
    }

    override suspend fun sudokuPuzzleToday(): SudokuResponse {
        sudokuCalls++
        sudokuFailure?.let { throw it }
        return sudokuResponse ?: error("FakeWordGamesApi: no sudoku response configured")
    }

    override suspend fun sudokuPuzzle(date: String): SudokuResponse {
        sudokuCalls++
        sudokuFailure?.let { throw it }
        return sudokuResponse ?: error("FakeWordGamesApi: no sudoku response configured")
    }

    override suspend fun appVersion(): VersionResponse {
        versionCalls++
        versionGate?.await()
        versionFailure?.let { throw it }
        return versionResponse ?: error("FakeWordGamesApi: no version response configured")
    }

    override suspend fun leaderboardToday(
        player: String?,
        game: String?,
    ): LeaderboardResponse {
        leaderboardPlayers += player
        leaderboardGames += game
        leaderboardFailure?.let { throw it }
        return leaderboardResponse ?: error("FakeWordGamesApi: no leaderboard response configured")
    }

    override suspend fun submitLeaderboard(
        date: String,
        result: LeaderboardSubmitRequest,
    ): LeaderboardResponse {
        submitFailure?.let { throw it }
        submissions += date to result
        return leaderboardResponse ?: LeaderboardResponse(date = date)
    }

    companion object {
        /** A genuine retrofit2.HttpException for a status code (404/429/...). */
        fun httpError(code: Int): HttpException = HttpException(
            Response.error<Any>(
                code,
                "".toResponseBody("application/json".toMediaType()),
            ),
        )

        /** Transport-level failure, e.g. device offline. */
        fun offline(): IOException = IOException("unable to resolve host")

        /** Artwork bytes as a genuine OkHttp ResponseBody (the image boundary). */
        fun imageBytes(bytes: ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte())): ResponseBody =
            bytes.toResponseBody("image/jpeg".toMediaType())
    }
}
