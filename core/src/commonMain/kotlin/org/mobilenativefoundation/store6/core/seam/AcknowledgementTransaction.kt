package org.mobilenativefoundation.store6.core.seam

import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi

/**
 * Work that commits in the same transaction as an acknowledged value and its metadata.
 *
 * Pass it to [StoreWriteHandle.commitAcknowledgement]. Both functions run in the coroutine context
 * of that call, and neither can suspend.
 */
@ExperimentalStoreApi
@SubclassOptInRequired(DelicateStoreApi::class)
public interface AcknowledgementTransaction {
    /**
     * Runs inside the transaction, after the value and its metadata. If it throws, the transaction
     * rolls back, and [StoreWriteHandle.commitAcknowledgement] throws that failure without wrapping
     * it in a `StoreException`. Coroutines can replace it with a copy that has it as the cause.
     */
    public fun write()

    /**
     * Runs once after the commit and after the Store updates its own state. It must not throw. It
     * does not run if the call that commits throws, even if the commit itself succeeded.
     */
    public fun onCommitted()
}
