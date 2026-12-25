package org.mobilenativefoundation.store6.sqldelight

import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.sync.Mutex
import org.mobilenativefoundation.store6.core.InternalStoreApi

/**
 * The lock that every Store adapter holds while it uses [driver].
 *
 * Every call with the same driver returns the same lock. Two drivers can also share one, because
 * the locks come from a fixed set that keeps no reference to a driver. That can only make unrelated
 * adapters wait for each other, so never acquire a second lock while you hold one.
 */
@InternalStoreApi
public fun sqlDelightDriverLock(driver: SqlDriver): Mutex =
    driverLocks[driver.hashCode() and (driverLocks.size - 1)]

private val driverLocks: Array<Mutex> = Array(64) { Mutex() }
