package org.mobilenativefoundation.store6.mutations.drain

import org.mobilenativefoundation.store6.core.ExperimentalStoreApi

/**
 * Asks the platform to keep the process running while a drain pass is in progress. Pass an
 * instance to [mutationDrainCoordinator]. The coordinator requests protection at the start of each
 * pass and releases it when the pass returns, fails, or is cancelled.
 *
 * When the platform withdraws the protection early, the coordinator stops draining and schedules a
 * follow-up for the remaining work.
 *
 * Only this library provides implementations. On iOS, call `backgroundTaskPassProtection()`.
 */
@ExperimentalStoreApi
public abstract class DrainPassProtection internal constructor() {
    /**
     * Requests protection for one pass named [passName]. Returns the function that releases it, or
     * null when the pass runs without protection.
     *
     * The platform can call [onExpiration] on any thread, including before this function returns.
     * If the coordinator already holds the release function, [onExpiration] calls it before it
     * returns, unless a pass that is ending is already calling it on another thread. Otherwise the
     * coordinator calls it as soon as it receives it. An implementation must not suspend after it
     * acquires the protection, because cancellation would then lose the release function.
     */
    internal abstract suspend fun acquire(
        passName: String,
        onExpiration: () -> Unit,
    ): (() -> Unit)?
}
