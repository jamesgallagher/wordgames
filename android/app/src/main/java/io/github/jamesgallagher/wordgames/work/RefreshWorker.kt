package io.github.jamesgallagher.wordgames.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.jamesgallagher.wordgames.WordGamesApp

/**
 * WorkManager entry point. WorkManager instantiates workers reflectively with
 * a `(Context, WorkerParameters)` constructor, so dependencies come from the
 * application container; all decision logic lives in [RefreshTask] and is
 * tested separately.
 */
class RefreshWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as? WordGamesApp)?.container
            ?: return Result.retry()
        val outcome = runCatching {
            RefreshTask(container.repository).run()
        }.getOrElse { RefreshOutcome.Retry }
        return when (outcome) {
            RefreshOutcome.Success -> Result.success()
            RefreshOutcome.Retry -> Result.retry()
        }
    }
}
