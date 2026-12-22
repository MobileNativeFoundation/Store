package org.mobilenativefoundation.store6.mutations.drain.internal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * Releases one acquired pass protection exactly once. Expiration and pass completion can race on
 * different threads, and expiration can arrive before the release function does.
 */
internal class DrainPassLease {
    private sealed interface State {
        data object Unacquired : State

        class Held(
            val release: () -> Unit,
        ) : State

        data object Released : State
    }

    private val state = MutableStateFlow<State>(State.Unacquired)

    fun hold(release: () -> Unit) {
        if (!state.compareAndSet(State.Unacquired, State.Held(release))) release()
    }

    fun release() {
        val previous = state.getAndUpdate { State.Released }
        if (previous is State.Held) previous.release()
    }
}
