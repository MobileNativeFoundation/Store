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
     * Requests protection for one pass named [passName]. If the platform grants it, this function
     * passes the function that releases it to [hold]. Otherwise the pass runs without protection.
     *
     * The platform can call [onExpiration] on any thread. After [hold] returns, [onExpiration]
     * releases the protection before it returns, unless a pass that is ending is already releasing
     * it on another thread. If [onExpiration] runs before [hold], [hold] releases the protection.
     * The platform can require the release before [onExpiration] returns. An implementation for such
     * a platform must call [hold] before [onExpiration] can run. No implementation may suspend
     * between acquiring the protection and calling [hold], because cancellation would then lose the
     * release function.
     */
    internal abstract suspend fun acquire(
        passName: String,
        onExpiration: () -> Unit,
        hold: (release: () -> Unit) -> Unit,
    )
}
