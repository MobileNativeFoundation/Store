package org.mobilenativefoundation.store6.mutations.drain

import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.mutations.drain.internal.BackgroundTaskHost
import org.mobilenativefoundation.store6.mutations.drain.internal.UIKitBackgroundTaskHost
import platform.UIKit.UIBackgroundTaskInvalid

/**
 * Returns a [DrainPassProtection] that holds a `UIApplication` background task for each pass that
 * starts while the app is in the foreground. If the app then moves to the background, the pass keeps
 * running until it finishes or iOS ends the extra time. iOS limits that time and doesn't guarantee
 * any amount.
 *
 * When the time runs out, the pass stops and the remaining writes stay in the journal for a later
 * pass. A write whose push was interrupted can be sent again under the same idempotency key.
 *
 * A pass that starts in the background gets no background task. It runs in the time that iOS gave
 * the launch that started it, such as a `BGProcessingTask`.
 *
 * Each pass reads the app state on the main thread before it drains. Don't block the main thread
 * while you wait for a pass, because the pass then can't start.
 *
 * It requires `UIApplication`, so don't use it in an app extension.
 */
@ExperimentalStoreApi
public fun backgroundTaskPassProtection(): DrainPassProtection =
    BackgroundTaskPassProtection(UIKitBackgroundTaskHost)

@OptIn(ExperimentalStoreApi::class)
internal class BackgroundTaskPassProtection(
    private val host: BackgroundTaskHost,
) : DrainPassProtection() {
    override suspend fun acquire(
        passName: String,
        onExpiration: () -> Unit,
    ): (() -> Unit)? {
        // A background task that starts in the background can expire before a BGProcessingTask
        // does, and its expiration would stop a pass that still has time to run.
        if (host.isInBackground()) return null
        val identifier = host.begin(name = "store6-drain-$passName", onExpiration = onExpiration)
        if (identifier == UIBackgroundTaskInvalid) return null
        return { host.end(identifier) }
    }
}
