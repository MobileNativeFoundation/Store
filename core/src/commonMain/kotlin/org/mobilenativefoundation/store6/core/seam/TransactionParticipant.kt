package org.mobilenativefoundation.store6.core.seam

import org.mobilenativefoundation.store6.core.InternalStoreApi

/**
 * A component whose writes can join a transaction that another component opened.
 *
 * Only Store's own adapters may implement this, because components that share a transaction must
 * also share a lock.
 */
@InternalStoreApi
public interface TransactionParticipant {
    /**
     * The handle of the database that this component writes to. Components that return the same
     * instance share a transaction.
     */
    public val transactionOwner: Any
}
