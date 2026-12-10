package io.github.jamesgallagher.wordgames.work

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * WorkManager enqueue boundary. An interface (not the WorkManager singleton)
 * so tests fake the enqueue side while the refresh *logic* is exercised for
 * real (AGENTS.md D26).
 */
interface WorkEnqueuer {
    /** Register the periodic background refresh (idempotent — KEEP policy). */
    fun enqueuePeriodicRefresh()

    /** Enqueue a one-time refresh for app launch (REPLACE: always freshest). */
    fun enqueueLaunchRefresh()
}

class WorkManagerEnqueuer(private val context: Context) : WorkEnqueuer {

    override fun enqueuePeriodicRefresh() {
        val request = PeriodicWorkRequestBuilder<RefreshWorker>(
            REFRESH_INTERVAL_HOURS,
            TimeUnit.HOURS,
        )
            .addTag(PERIODIC_TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(
                PERIODIC_TAG,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
    }

    override fun enqueueLaunchRefresh() {
        val request = OneTimeWorkRequestBuilder<RefreshWorker>()
            .addTag(LAUNCH_TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(LAUNCH_TAG, ExistingWorkPolicy.REPLACE, request)
    }

    companion object {
        const val PERIODIC_TAG = "wordgames-periodic-refresh"
        const val LAUNCH_TAG = "wordgames-launch-refresh"

        /**
         * Refresh interval. The daily puzzle lands once a day (3 AM Melbourne,
         * D2), and the public API is rate-limited (~120 req/hour/IP), so six
         * hours gives four attempts a day — enough to pick up the puzzle
         * shortly after it is scraped without hammering the server.
         */
        const val REFRESH_INTERVAL_HOURS = 6L
    }
}
