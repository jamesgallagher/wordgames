package io.github.jamesgallagher.wordgames.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the uniform load guard (rule-6 robustness card). The guard
 * is the one mechanism every screen load path runs through, so its contract
 * is proven here directly: unexpected exceptions reach the handler (the VM
 * publishes its terminal Error state), and [CancellationException] ALWAYS
 * propagates — a cancelled job never reaches the handler and never becomes
 * an error state (structured concurrency).
 */
class LoadGuardTest {

    @Test
    fun `a successful block runs untouched and never reaches the handler`() = runBlocking {
        var ran = false
        var handled: Exception? = null
        loadGuarded({ handled = it }) { ran = true }
        assertTrue(ran)
        assertNull(handled)
    }

    @Test
    fun `an unexpected exception reaches the handler and is not rethrown`() = runBlocking {
        var handled: Exception? = null
        // The genuine exception class the production Retrofit converter
        // raises on a malformed payload (AGENTS.md D26: real parser types).
        loadGuarded({ handled = it }) { throw SerializationException("malformed payload") }
        assertNotNull(handled)
        assertTrue(handled is SerializationException)
    }

    @Test
    fun `job cancellation propagates and never reaches the handler`() = runBlocking {
        var handled: Exception? = null
        val job = launch {
            loadGuarded({ handled = it }) {
                // Suspends forever — exactly the suspension point at which a
                // cancelled job throws CancellationException.
                awaitCancellation()
            }
        }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertNull(handled) // cancellation must never be mapped to an error
    }

    @Test
    fun `a CancellationException thrown inside the block propagates out of the guard`() = runBlocking {
        var handled: Exception? = null
        val thrown = runCatching {
            loadGuarded({ handled = it }) { throw CancellationException("cancelled") }
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
        assertNull(handled)
    }
}
