package io.github.jamesgallagher.wordgames.work

import io.github.jamesgallagher.wordgames.data.repo.ArtworkLoad
import io.github.jamesgallagher.wordgames.data.repo.GamesLoad
import io.github.jamesgallagher.wordgames.data.repo.HintLoad
import io.github.jamesgallagher.wordgames.data.repo.PuzzleLoad
import io.github.jamesgallagher.wordgames.data.repo.TrailsHintLoad
import io.github.jamesgallagher.wordgames.data.repo.TrailsPuzzleLoad
import io.github.jamesgallagher.wordgames.data.repo.WordleHintLoad
import io.github.jamesgallagher.wordgames.data.repo.WordlePuzzleLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository

/** What the background refresh decided WorkManager should do next. */
sealed interface RefreshOutcome {
    /** Everything refreshed (or today's puzzle is simply not scraped yet). */
    data object Success : RefreshOutcome

    /** Network degraded or failed — let WorkManager back off and retry. */
    data object Retry : RefreshOutcome
}

/**
 * The refresh *logic*, free of Android/WorkManager types so it is unit-testable
 * with fake boundaries only (fake HTTP via the repository's API seam). The
 * clock the repository uses internally decides "today" in Melbourne.
 * [RefreshWorker] is a thin adapter over this.
 *
 * Stage B3 extends the refresh to **today's hints + artwork** alongside the
 * registry and puzzle (D7). W2 extends it to **today's Wordle puzzle + hint +
 * artwork** as well, mirroring the Connections rules exactly. T2 extends it to
 * **today's Trails puzzle + hint** (no artwork: the server has no trails image
 * endpoint until S2/S3 wire the Sidekick artwork, D43). For all games:
 * - a 404 for today (puzzle, hints or artwork) is *not* a failure — the
 *   server has not scraped today yet; success, the periodic run retries later;
 * - served-from-cache or cold-cache failure → [RefreshOutcome.Retry].
 *
 * The artwork request is only made when the hint payload carries an artwork
 * URL — the server derives `image_url` from the puzzle's artwork, so a null
 * URL means the image endpoint would 404 anyway (etiquette: keep the request
 * count low). Connections and Wordle artwork are cached under game-prefixed
 * keys, so the two never collide for the same date.
 */
class RefreshTask(
    private val repository: WordGamesRepository,
) {

    suspend fun run(): RefreshOutcome {
        val games = repository.loadGames()
        val puzzle = repository.loadTodayPuzzle()
        val hint = repository.loadTodayHint()

        val artwork = if (hint is HintLoad.Found && hint.hint.imageUrl != null) {
            repository.loadTodayArtwork()
        } else {
            null
        }

        // W2: today's Wordle puzzle + hint, and the artwork only when the hint
        // carries an image_url — the same rules as the Connections path above.
        val wordlePuzzle = repository.loadTodayWordlePuzzle()
        val wordleHint = repository.loadTodayWordleHint()
        val wordleArtwork = if (wordleHint is WordleHintLoad.Found && wordleHint.hint.imageUrl != null) {
            repository.loadTodayWordleArtwork()
        } else {
            null
        }

        // T2: today's Trails puzzle + hint. NO artwork request: the server has
        // no trails image endpoint until S2/S3 wire the Sidekick artwork
        // (D43), and the hint payload's image_url is null until then — an
        // image request would 404 by construction. The 404/degraded/failed
        // rules mirror the other games exactly.
        val trailsPuzzle = repository.loadTodayTrailsPuzzle()
        val trailsHint = repository.loadTodayTrailsHint()

        val networkDegraded =
            (games is GamesLoad.Loaded && games.fromCache) ||
                (puzzle is PuzzleLoad.Found && puzzle.fromCache) ||
                (hint is HintLoad.Found && hint.fromCache) ||
                (artwork is ArtworkLoad.Found && artwork.fromCache) ||
                (wordlePuzzle is WordlePuzzleLoad.Found && wordlePuzzle.fromCache) ||
                (wordleHint is WordleHintLoad.Found && wordleHint.fromCache) ||
                (wordleArtwork is ArtworkLoad.Found && wordleArtwork.fromCache) ||
                (trailsPuzzle is TrailsPuzzleLoad.Found && trailsPuzzle.fromCache) ||
                (trailsHint is TrailsHintLoad.Found && trailsHint.fromCache)
        val failed =
            games is GamesLoad.Failed ||
                puzzle is PuzzleLoad.Failed ||
                hint is HintLoad.Failed ||
                artwork is ArtworkLoad.Failed ||
                wordlePuzzle is WordlePuzzleLoad.Failed ||
                wordleHint is WordleHintLoad.Failed ||
                wordleArtwork is ArtworkLoad.Failed ||
                trailsPuzzle is TrailsPuzzleLoad.Failed ||
                trailsHint is TrailsHintLoad.Failed

        return when {
            // A 404 for today is *not* a failure: the server has not scraped
            // today yet. Success — the periodic run tries again later.
            failed || networkDegraded -> RefreshOutcome.Retry
            else -> RefreshOutcome.Success
        }
    }
}