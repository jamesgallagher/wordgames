package io.github.jamesgallagher.wordgames.work

import io.github.jamesgallagher.wordgames.data.repo.ArtworkLoad
import io.github.jamesgallagher.wordgames.data.repo.GamesLoad
import io.github.jamesgallagher.wordgames.data.repo.HintLoad
import io.github.jamesgallagher.wordgames.data.repo.PuzzleLoad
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
 * registry and puzzle (D7). Rules mirror the puzzle path exactly:
 * - a 404 for today (puzzle, hints or artwork) is *not* a failure — the
 *   server has not scraped today yet; success, the periodic run retries later;
 * - served-from-cache or cold-cache failure → [RefreshOutcome.Retry].
 *
 * The artwork request is only made when the hint payload carries an artwork
 * URL — the server derives `image_url` from the puzzle's artwork, so a null
 * URL means the image endpoint would 404 anyway (etiquette: ~2–3 requests/day).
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

        val networkDegraded =
            (games is GamesLoad.Loaded && games.fromCache) ||
                (puzzle is PuzzleLoad.Found && puzzle.fromCache) ||
                (hint is HintLoad.Found && hint.fromCache) ||
                (artwork is ArtworkLoad.Found && artwork.fromCache)
        val failed =
            games is GamesLoad.Failed ||
                puzzle is PuzzleLoad.Failed ||
                hint is HintLoad.Failed ||
                artwork is ArtworkLoad.Failed

        return when {
            // A 404 for today is *not* a failure: the server has not scraped
            // today yet. Success — the periodic run tries again later.
            failed || networkDegraded -> RefreshOutcome.Retry
            else -> RefreshOutcome.Success
        }
    }
}