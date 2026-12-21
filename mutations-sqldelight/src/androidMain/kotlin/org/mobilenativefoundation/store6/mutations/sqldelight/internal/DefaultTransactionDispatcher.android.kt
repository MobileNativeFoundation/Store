package org.mobilenativefoundation.store6.mutations.sqldelight.internal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val defaultTransactionDispatcher: CoroutineDispatcher
    get() = Dispatchers.IO
