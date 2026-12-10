package io.github.jamesgallagher.wordgames.testing

import io.github.jamesgallagher.wordgames.data.remote.WordGamesApi
import io.github.jamesgallagher.wordgames.data.remote.dto.GamesResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse
import okhttp3.MediaType.Companion.toMediaType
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

    var gamesCalls = 0
    var puzzleCalls = 0
    var hintCalls = 0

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
        return hintResponse ?: error("FakeWordGamesApi: no hint response configured")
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
    }
}
