package org.mobilenativefoundation.store6.mutations.sqldelight.internal

import kotlinx.coroutines.CoroutineDispatcher

/** Platform dispatcher for blocking journal SQL. */
internal expect val defaultTransactionDispatcher: CoroutineDispatcher
