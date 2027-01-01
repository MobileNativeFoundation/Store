package org.mobilenativefoundation.store6.mutations.sqldelight.internal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

// This adapter has no JavaScript driver, and the platform has no I/O dispatcher.
internal actual val defaultTransactionDispatcher: CoroutineDispatcher
    get() = Dispatchers.Default
