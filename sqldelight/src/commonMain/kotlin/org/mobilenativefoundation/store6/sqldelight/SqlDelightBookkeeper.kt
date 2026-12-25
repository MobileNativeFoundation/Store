package org.mobilenativefoundation.store6.sqldelight

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.SqlDriver
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.InternalStoreApi
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.TransactionParticipant
import org.mobilenativefoundation.store6.sqldelight.internal.DriverAccess
import org.mobilenativefoundation.store6.sqldelight.internal.MetaSidecar
import kotlin.coroutines.cancellation.CancellationException

/**
 * Durable SQLDelight [Bookkeeper] backed by adapter-owned sidecar tables.
 *
 * Canonical identity is exclusively `(namespace.value, canonicalId())`. Every instance backed by
 * the same database shares one monotone sequence across all keys, namespaces, stale marks, and
 * watermarks.
 *
 * This adapter is the leaf lock owner: it acquires no Store locks and serializes each operation in
 * a SQLite transaction. Suspend operations sharing a driver also share one bounded access gate
 * with [SqlDelightSourceOfTruth]. Construct adapters before exposing the driver to concurrent work:
 * sidecar schema setup is synchronous at construction time. Use one logical Store per
 * database/namespace-set. Multiple logical stores sharing a database also share its monotone
 * sequence as one store-local order.
 *
 * [recordSuccess], [recordFailure], and [forget] absorb non-cancellation storage failures, except
 * inside [SqlDelightSourceOfTruth.withTransaction] on the same driver. There they throw, because
 * the failure also affects the other writes in that transaction. In a transaction that the app
 * opened with SQLDelight, they absorb the failure, and SQLDelight can roll that transaction back.
 * [status] propagates storage failures so callers can distinguish unavailable metadata from a
 * missing record. Explicitly thrown cancellation and virtual-machine failures (kotlin.Error)
 * propagate. After cancellable admission, mutations settle their transaction before returning
 * even if the caller is cancelled. Maintenance operations rethrow storage failures so their
 * transactions remain exception-atomic.
 */
@ExperimentalStoreApi
@OptIn(DelicateStoreApi::class, InternalStoreApi::class)
public class SqlDelightBookkeeper(
    private val driver: SqlDriver,
    private val transacter: Transacter,
) : Bookkeeper, TransactionParticipant {
    private val sidecar = MetaSidecar(driver, transacter)
    private val driverAccess = DriverAccess.forDriver(driver)

    @InternalStoreApi
    override val transactionOwner: Any
        get() = driver

    public override suspend fun recordSuccess(key: StoreKey, meta: StoreMeta) {
        val ns = key.namespace
        val canonicalId = key.canonicalId()
        absorbingUnlessJoined { sidecar.recordSuccess(ns.value, canonicalId, meta) }
    }

    public override suspend fun recordFailure(key: StoreKey, atEpochMillis: Long) {
        val ns = key.namespace
        val canonicalId = key.canonicalId()
        absorbingUnlessJoined { sidecar.recordFailure(ns.value, canonicalId, atEpochMillis) }
    }

    public override suspend fun status(key: StoreKey): KeyStatus? {
        val ns = key.namespace
        val canonicalId = key.canonicalId()
        return driverAccess.withAccess {
            transacter.transactionWithResult { sidecar.readStatus(ns.value, canonicalId) }
        }
    }

    public override suspend fun forget(key: StoreKey) {
        val ns = key.namespace
        val canonicalId = key.canonicalId()
        absorbingUnlessJoined { sidecar.forget(ns.value, canonicalId) }
    }

    public override suspend fun markStale(key: StoreKey) {
        val ns = key.namespace
        val canonicalId = key.canonicalId()
        driverAccess.withMutationAccess {
            transacter.transaction { sidecar.markStale(ns.value, canonicalId) }
        }
    }

    public override suspend fun advanceStaleWatermark(namespace: StoreNamespace) {
        driverAccess.withMutationAccess {
            transacter.transaction { sidecar.advanceNamespaceWatermark(namespace.value) }
        }
    }

    public override suspend fun advanceGlobalStaleWatermark() {
        driverAccess.withMutationAccess {
            transacter.transaction { sidecar.advanceGlobalWatermark() }
        }
    }

    public override suspend fun forgetNamespace(namespace: StoreNamespace) {
        driverAccess.withMutationAccess {
            transacter.transaction { sidecar.forgetNamespace(namespace.value) }
        }
    }

    public override suspend fun forgetAll() {
        driverAccess.withMutationAccess {
            transacter.transaction { sidecar.forgetAll() }
        }
    }

    private suspend fun absorbingUnlessJoined(statements: () -> Unit) {
        // An open transaction alone is not proof: an in-memory JDBC driver also reports one that
        // another thread opened. The lease alone is not either, because drivers can share a gate.
        val joined = driverAccess.isHeldByCaller() && driver.currentTransaction() != null
        try {
            driverAccess.withMutationAccess {
                transacter.transaction { statements() }
            }
        } catch (exception: Throwable) {
            // Standalone storage failures stay absorbed; cancellation and kotlin.Error propagate.
            if (joined || exception is CancellationException || exception is Error) throw exception
        }
    }
}
