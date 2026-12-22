package org.mobilenativefoundation.store6.mutations.drain.internal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import platform.Foundation.NSNotificationCenter
import platform.Network.nw_path_get_status
import platform.Network.nw_path_monitor_cancel
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfied
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.darwin.dispatch_queue_create

/** Emits whether the system reports a usable network path, starting with the current state. */
internal fun networkAvailability(): Flow<Boolean> =
    callbackFlow {
        val monitor = nw_path_monitor_create()
        nw_path_monitor_set_update_handler(monitor) { path ->
            trySend(nw_path_get_status(path) == nw_path_status_satisfied)
        }
        nw_path_monitor_set_queue(
            monitor,
            dispatch_queue_create("org.mobilenativefoundation.store6.mutations.drain.network", null),
        )
        nw_path_monitor_start(monitor)
        awaitClose { nw_path_monitor_cancel(monitor) }
    }.buffer(Int.MAX_VALUE)

/** Emits whether the app is outside the background state, starting with the current state. */
internal fun applicationForeground(): Flow<Boolean> =
    callbackFlow {
        val center = NSNotificationCenter.defaultCenter
        val observers =
            listOf(
                UIApplicationWillEnterForegroundNotification to true,
                // Covers a collection that starts between the two foreground notifications.
                UIApplicationDidBecomeActiveNotification to true,
                UIApplicationDidEnterBackgroundNotification to false,
            ).map { (name, foreground) ->
                center.addObserverForName(name = name, `object` = null, queue = null) {
                    trySend(foreground)
                }
            }
        trySend(
            UIApplication.sharedApplication.applicationState !=
                UIApplicationState.UIApplicationStateBackground,
        )
        awaitClose { observers.forEach(center::removeObserver) }
    }.buffer(Int.MAX_VALUE).flowOn(Dispatchers.Main)
