package org.mobilenativefoundation.store6.mutations.sqldelight.internal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val defaultTransactionDispatcher: CoroutineDispatcher
    get() = Dispatchers.IO
