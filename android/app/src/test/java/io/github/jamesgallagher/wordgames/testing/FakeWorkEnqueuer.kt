package io.github.jamesgallagher.wordgames.testing

import io.github.jamesgallagher.wordgames.work.WorkEnqueuer

/** WorkManager enqueue boundary fake (AGENTS.md D26). */
class FakeWorkEnqueuer : WorkEnqueuer {

    var periodicCalls = 0
    var launchCalls = 0

    override fun enqueuePeriodicRefresh() {
        periodicCalls++
    }

    override fun enqueueLaunchRefresh() {
        launchCalls++
    }
}
