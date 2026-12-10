package io.github.jamesgallagher.wordgames.ui

import kotlinx.coroutines.CancellationException

/**
 * The one uniform guard for screen load paths (rule-6 robustness card).
 *
 * **Bug class:** an unexpected non-cancellation exception escaping a load
 * coroutine (e.g. `kotlinx.serialization.SerializationException` from a
 * malformed payload raised by the Retrofit converter, or a Room failure) left
 * the UI stranded in a non-terminal state — `Loading` forever — because the
 * repository only maps `HttpException`/`IOException` and nothing above it
 * caught anything else.
 *
 * [loadGuarded] runs [block] and, when any other [Exception] escapes, hands
 * it to [onUnexpected] — the ViewModel publishes its existing terminal Error
 * state with the exception's message. Nothing rethrows, so the load coroutine
 * always reaches a terminal state.
 *
 * [CancellationException] **always propagates** (structured concurrency):
 * catching cancellation and mapping it to an error would turn a cancelled
 * load into a visible failure and break coroutine cancellation semantics
 * (AGENTS.md rule 6 — the card's cancellation requirement).
 *
 * The mechanism lives at the **ViewModel level** (one wrapper per load
 * coroutine, shared by all three screens); the repository is unchanged, so
 * unexpected exceptions still propagate out of it and are caught here.
 */
suspend fun loadGuarded(onUnexpected: (Exception) -> Unit, block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e // never map cancellation to an error state
    } catch (e: Exception) {
        onUnexpected(e)
    }
}
