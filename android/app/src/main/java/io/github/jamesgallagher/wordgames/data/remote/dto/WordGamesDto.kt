package io.github.jamesgallagher.wordgames.data.remote.dto

import io.github.jamesgallagher.wordgames.domain.Category
import io.github.jamesgallagher.wordgames.domain.Game
import io.github.jamesgallagher.wordgames.domain.Hint
import io.github.jamesgallagher.wordgames.domain.HintEntry
import io.github.jamesgallagher.wordgames.domain.Puzzle
import io.github.jamesgallagher.wordgames.domain.ReleaseInfo
import io.github.jamesgallagher.wordgames.domain.Word
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire DTOs for the public API (server/app/api.py). ``ignoreUnknownKeys`` in
 * [io.github.jamesgallagher.wordgames.data.WordGamesJson] means fields the app
 * does not know about — new registry entries, new endpoint keys — never crash
 * parsing (decision D13: server-driven registry).
 */

@Serializable
data class GamesResponse(
    @SerialName("registry_version") val registryVersion: Int = 0,
    val games: List<GameResponse> = emptyList(),
    /** Hour the puzzle day starts (the server's SCRAPE_HOUR, D35); null on older servers. */
    @SerialName("day_roll_hour") val dayRollHour: Int? = null,
)

/** ``GET /api/leaderboard/today`` and the ``POST`` reply (D35). */
@Serializable
data class LeaderboardResponse(
    val date: String,
    val title: String = "Family Leaderboard",
    val entries: List<LeaderboardEntryResponse> = emptyList(),
)

@Serializable
data class LeaderboardEntryResponse(
    val rank: Int,
    val name: String,
    val stars: Int,
    val solved: Boolean,
    val seconds: Int,
    @SerialName("is_you") val isYou: Boolean = false,
)

/** A finished game sent to ``POST /api/leaderboard/{date}``. */
@Serializable
data class LeaderboardSubmitRequest(
    @SerialName("player_id") val playerId: String,
    val name: String,
    val stars: Int,
    val solved: Boolean,
    val seconds: Int,
)

@Serializable
data class GameResponse(
    val key: String,
    val name: String,
    val description: String = "",
    val available: Boolean = true,
    val endpoints: EndpointsResponse? = null,
)

@Serializable
data class EndpointsResponse(
    val puzzle: String? = null,
    val hint: String? = null,
)

@Serializable
data class PuzzleResponse(
    val date: String,
    @SerialName("nyt_id") val nytId: Int? = null,
    val editor: String? = null,
    val categories: List<CategoryResponse> = emptyList(),
)

@Serializable
data class CategoryResponse(
    @SerialName("colour_index") val colourIndex: Int,
    val title: String,
    val words: List<WordResponse> = emptyList(),
)

@Serializable
data class WordResponse(
    val content: String,
    @SerialName("board_position") val boardPosition: Int,
)

@Serializable
data class HintResponse(
    val date: String,
    val hints: List<HintEntryResponse> = emptyList(),
    @SerialName("image_url") val imageUrl: String? = null,
)

@Serializable
data class HintEntryResponse(
    @SerialName("colour_index") val colourIndex: Int,
    val word: String? = null,
)

/**
 * Latest release manifest (``GET /api/app/version``). The server answers 404
 * until a release is published — the launch update check treats that as
 * "no release yet" and skips silently (Stage B4 / D17).
 */
@Serializable
data class VersionResponse(
    @SerialName("version_code") val versionCode: Int,
    @SerialName("version_name") val versionName: String,
    val file: String,
    val sha256: String,
    @SerialName("size_bytes") val sizeBytes: Long,
)

// ---------------------------------------------------------------------------
// DTO → domain mapping (defensive ordering: colour index, then board position)
// ---------------------------------------------------------------------------

fun GameResponse.toDomain(): Game = Game(
    key = key,
    name = name,
    description = description,
    available = available,
    puzzleEndpoint = endpoints?.puzzle,
    hintEndpoint = endpoints?.hint,
)

fun GamesResponse.toDomain(): List<Game> = games.map { it.toDomain() }

fun PuzzleResponse.toDomain(): Puzzle = Puzzle(
    date = date,
    nytId = nytId,
    editor = editor,
    categories = categories
        .sortedBy { it.colourIndex }
        .map { it.toDomain() },
)

fun CategoryResponse.toDomain(): Category = Category(
    colourIndex = colourIndex,
    title = title,
    words = words.sortedBy { it.boardPosition }.map { it.toDomain() },
)

fun WordResponse.toDomain(): Word = Word(
    content = content,
    boardPosition = boardPosition,
)

fun HintResponse.toDomain(): Hint = Hint(
    date = date,
    hints = hints
        .sortedBy { it.colourIndex }
        .map { it.toDomain() },
    imageUrl = imageUrl,
)

fun HintEntryResponse.toDomain(): HintEntry = HintEntry(
    colourIndex = colourIndex,
    word = word,
)

fun VersionResponse.toDomain(): ReleaseInfo = ReleaseInfo(
    versionCode = versionCode,
    versionName = versionName,
    file = file,
    sha256 = sha256,
    sizeBytes = sizeBytes,
)
