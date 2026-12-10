package io.github.jamesgallagher.wordgames.work

import io.github.jamesgallagher.wordgames.data.repo.GamesLoad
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
 */
class RefreshTask(
    private val repository: WordGamesRepository,
) {

    suspend fun run(): RefreshOutcome {
        val games = repository.loadGames()
        val puzzle = repository.loadTodayPuzzle()

        val networkDegraded =
            (games is GamesLoad.Loaded && games.fromCache) ||
                (puzzle is PuzzleLoad.Found && puzzle.fromCache)
        val failed = games is GamesLoad.Failed || puzzle is PuzzleLoad.Failed

        return when {
            // A 404 for today is *not* a failure: the server has not scraped
            // today's puzzle yet. Success — the periodic run tries again later.
            failed || networkDegraded -> RefreshOutcome.Retry
            else -> RefreshOutcome.Success
        }
    }
}
