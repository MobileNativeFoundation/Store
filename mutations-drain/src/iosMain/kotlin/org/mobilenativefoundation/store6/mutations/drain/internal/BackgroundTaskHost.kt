package org.mobilenativefoundation.store6.mutations.drain.internal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationState
import platform.UIKit.UIBackgroundTaskIdentifier

internal interface BackgroundTaskHost {
    /** Runs [block] on the main thread without a gap in which other main thread work can run. */
    suspend fun onMainThread(block: () -> Unit)

    /** Call this only on the main thread. */
    fun isInBackground(): Boolean

    fun begin(
        name: String,
        onExpiration: () -> Unit,
    ): UIBackgroundTaskIdentifier

    fun end(identifier: UIBackgroundTaskIdentifier)
}

internal object UIKitBackgroundTaskHost : BackgroundTaskHost {
    // UIKit allows applicationState only on the main thread. It allows beginning and ending a
    // background task on any thread.
    override suspend fun onMainThread(block: () -> Unit) {
        withContext(Dispatchers.Main.immediate) { block() }
    }

    override fun isInBackground(): Boolean =
        UIApplication.sharedApplication.applicationState ==
            UIApplicationState.UIApplicationStateBackground

    override fun begin(
        name: String,
        onExpiration: () -> Unit,
    ): UIBackgroundTaskIdentifier =
        UIApplication.sharedApplication.beginBackgroundTaskWithName(
            taskName = name,
            expirationHandler = onExpiration,
        )

    override fun end(identifier: UIBackgroundTaskIdentifier) {
        UIApplication.sharedApplication.endBackgroundTask(identifier)
    }
}
