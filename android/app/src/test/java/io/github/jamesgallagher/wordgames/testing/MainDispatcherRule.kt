package io.github.jamesgallagher.wordgames.testing

import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * Deterministic test rule for the ViewModel test suite — the single fix for the
 * "Dispatchers.Main is used concurrently with setting it" harness race.
 *
 * The race: async [androidx.lifecycle.ViewModel.viewModelScope] work (per-
 * keystroke persistence, loads) outlives a test method and resumes on the test
 * `Dispatchers.Main` while a LATER class's teardown calls `resetMain()`. This
 * rule owns one [StandardTestDispatcher] for the whole test: `Dispatchers.Main`
 * is set to it on apply, and on finish the queued work is drained and every
 * ViewModel's scope is cancelled BEFORE `resetMain`, so nothing can resume on
 * the test Main after it is torn down.
 *
 * Teardown order (exact): `advanceUntilIdle` → `store.clear()` →
 * `advanceUntilIdle` → `resetMain`. The first drain runs everything still
 * queued on the test scheduler; [store] clears the ViewModels created through
 * it (cancelling their `viewModelScope`s); the second drain processes the
 * cancellations; only then is Main reset.
 *
 * [store] is the ViewModelStore-owner seam (the approach proven in
 * `LeaderboardGameKeyingTest`): tests retrieve their ViewModels through
 * `ViewModelProvider(rule.store, factory)[key, ...]` so the rule can clear
 * them. Tests drive time with `runTest(rule.testDispatcher) { ... }` +
 * `advanceUntilIdle()` — no `Thread.sleep`, no deadline polling.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    val testDispatcher: TestDispatcher = StandardTestDispatcher(),
) : TestRule {

    /** ViewModels created through this store are cleared (scopes cancelled) on finish. */
    val store = ViewModelStore()

    override fun apply(base: Statement, description: Description): Statement =
        object : Statement() {
            override fun evaluate() {
                Dispatchers.setMain(testDispatcher)
                try {
                    base.evaluate()
                } finally {
                    advanceUntilIdle()
                    store.clear()
                    advanceUntilIdle()
                    Dispatchers.resetMain()
                }
            }
        }

    /**
     * Runs every coroutine still queued on the test scheduler — including
     * `viewModelScope` work launched by the test body but not yet run. Tests
     * call this from their own `@After` (before closing the database) so no
     * pending persistence can land on a closed database, whichever side of the
     * rule boundary the `@After` runs on.
     */
    fun advanceUntilIdle() {
        testDispatcher.scheduler.advanceUntilIdle()
    }
}