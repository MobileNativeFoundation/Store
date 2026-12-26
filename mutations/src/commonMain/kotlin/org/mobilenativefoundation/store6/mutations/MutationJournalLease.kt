@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    org.mobilenativefoundation.store6.core.InternalStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalTransaction
import org.mobilenativefoundation.store6.mutations.storage.TransactionalMutationJournalStorage

/**
 * One open store's exclusive use of one client's rows in [delegate]. The store reads and writes the
 * journal through the lease, which rejects every transaction that starts after [release].
 *
 * An engine allocates sequences and drains from its own copy of those rows, so a second engine on
 * the same rows reuses sequences and parks intents whose mutators or keys it doesn't know. The
 * lease covers this process only.
 *
 * @param adoptsClientId whether the store takes its client ID from [delegate] instead of
 * configuration
 */
internal class MutationJournalLease(
    private val delegate: MutationJournalStorage,
    private val adoptsClientId: Boolean,
) : MutationJournalStorage {
    private val released = MutableStateFlow(false)

    /**
     * Checks for release inside the storage transaction. A transaction that passed the check can
     * still commit after [release]. A store that then acquires the rows through the same storage
     * object waits for that commit, because the storages that Store ships run one transaction
     * at a time.
     *
     * @throws IllegalStateException if this lease was released
     */
    override suspend fun <R> transaction(block: (MutationJournalTransaction) -> R): R =
        delegate.transaction { transaction ->
            checkNotReleased()
            block(transaction)
        }

    /**
     * This lease's view of [delegate] when [delegate] can join an open transaction, or null. Like
     * [transaction], it checks for release inside the transaction.
     */
    val transactional: TransactionalMutationJournalStorage? =
        (delegate as? TransactionalMutationJournalStorage)?.let(::TransactionalView)

    private inner class TransactionalView(
        private val joinable: TransactionalMutationJournalStorage,
    ) : TransactionalMutationJournalStorage,
        MutationJournalStorage by this@MutationJournalLease {
        override val transactionOwner: Any
            get() = joinable.transactionOwner

        override fun <R> joinTransaction(block: (MutationJournalTransaction) -> R): R =
            joinable.joinTransaction { transaction ->
                checkNotReleased()
                block(transaction)
            }
    }

    /**
     * Takes the rows of [clientId] or fails without taking them. A second call replaces the first,
     * so hydration can run again after its transaction rolled back.
     *
     * @throws IllegalStateException if another open store holds the rows, or this lease was
     * released
     */
    fun acquire(clientId: String) {
        val held = Held(this, clientId)
        leases.update { current ->
            val others = current.filterNot { it.lease === this || it.lease.released.value }
            check(others.none { it.conflictsWith(held) }) {
                "Another open MutationStore already uses client ID '$clientId' in this mutation " +
                    "journal. Give each store its own journal storage. If this store replaces the " +
                    "other one, close the other one first."
            }
            others + held
        }
        // A concurrent release may have run before the update above.
        if (released.value) {
            drop()
            checkNotReleased()
        }
    }

    fun release() {
        released.value = true
        drop()
    }

    private fun checkNotReleased() {
        check(!released.value) { "Store is closed." }
    }

    private fun drop() {
        leases.update { current -> current.filterNot { it.lease === this } }
    }

    private class Held(
        val lease: MutationJournalLease,
        val clientId: String,
    ) {
        fun conflictsWith(other: Held): Boolean {
            if (clientId != other.clientId) return false
            if (lease.delegate === other.lease.delegate) return true
            // Two storage objects can wrap one database. An adopted ID is normally generated for one
            // journal, so another store that has it uses that journal. Early snapshots wrote the
            // fixed ID below into every journal, so it identifies none of them. Two stores that
            // both configured the ID can have separate journals.
            return clientId != DIRECT_CONSTRUCTION_CLIENT_ID &&
                (lease.adoptsClientId || other.lease.adoptsClientId)
        }
    }

    private companion object {
        val leases = MutableStateFlow<List<Held>>(emptyList())
    }
}
