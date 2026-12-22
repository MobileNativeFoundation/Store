package org.mobilenativefoundation.store6.mutations.drain

import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.mutations.drain.internal.applicationForeground
import org.mobilenativefoundation.store6.mutations.drain.internal.networkAvailability

/**
 * Runs one pass for each registered store when the network becomes available while the app is in
 * the foreground, and when the app enters the foreground with the network available. iOS doesn't
 * run BGTaskScheduler work in the foreground, so a scheduled follow-up can't cover these cases.
 *
 * Collection covers stores that are registered later. If both conditions already hold when this
 * function is called, it runs one pass immediately. A pass ignores retry backoff, so it also
 * attempts a write whose backoff is still open. It continues with the other keys in the namespace
 * after that write succeeds. Passes for one store never overlap, and network changes during a pass
 * cause at most one further pass.
 *
 * This function doesn't repeat a pass that fails while the network stays available. It doesn't
 * evaluate [DrainPolicy.constraints], so a store that requires charging also drains on
 * battery.
 *
 * Keep at most one call active for each coordinator. If one of two concurrent calls is cancelled,
 * a pass that it queued for both is lost.
 *
 * This function never returns normally. Closing the coordinator completes it with
 * `CancellationException`. It requires `UIApplication`, so don't call it from an app extension.
 *
 * @throws IllegalStateException if this coordinator is closed
 */
@ExperimentalStoreApi
public suspend fun MutationDrainCoordinator.watchForegroundReconnects(): Nothing =
    watchReconnects(
        online = networkAvailability(),
        foreground = applicationForeground(),
    )
