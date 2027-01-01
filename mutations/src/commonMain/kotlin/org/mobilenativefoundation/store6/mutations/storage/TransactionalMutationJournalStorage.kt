package org.mobilenativefoundation.store6.mutations.storage

import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.InternalStoreApi
import org.mobilenativefoundation.store6.core.seam.TransactionParticipant

/**
 * Journal storage that can write inside a transaction that is already open.
 *
 * Only Store's own adapters may implement this, for the reason that [TransactionParticipant] gives.
 */
@InternalStoreApi
@ExperimentalStoreApi
@OptIn(DelicateStoreApi::class)
@SubclassOptInRequired(DelicateStoreApi::class)
public interface TransactionalMutationJournalStorage : MutationJournalStorage, TransactionParticipant {
    /**
     * Runs [block] inside the transaction that is open on [transactionOwner], on the calling thread.
     * The open transaction decides whether the writes of [block] commit. If [block] throws, let the
     * failure propagate out of the open transaction so that it rolls back.
     *
     * The caller must hold the lock that the adapters on [transactionOwner] share. A source of truth
     * holds it for its whole transaction.
     *
     * @throws IllegalStateException if no transaction is open on [transactionOwner]
     */
    public fun <R> joinTransaction(block: (MutationJournalTransaction) -> R): R
}
