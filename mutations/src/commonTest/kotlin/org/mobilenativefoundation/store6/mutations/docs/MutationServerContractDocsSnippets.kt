package org.mobilenativefoundation.store6.mutations.docs

import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.mutations.MutationConflictException

private fun signalConflict(
    serverMeta: StoreMeta?,
    message: String,
    cause: Throwable?,
): Nothing {
    // docs:snippet:mutations-server-conflict-signal
    throw MutationConflictException(message, serverMeta, cause)
    // docs:snippet:end
}
