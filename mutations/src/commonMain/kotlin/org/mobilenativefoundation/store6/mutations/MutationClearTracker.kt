@file:OptIn(
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace

/**
 * Tells a read whether a clear of its key overlapped it.
 *
 * Core reports a value that a clear discarded and a value that the server deleted with the same
 * `StoreError.Missing`. Only the first one says nothing about the server.
 */
internal class MutationClearTracker {
    private val runningClears = MutableStateFlow(emptyList<ClearScope>())
    private val activeReads = MutableStateFlow(emptyList<TrackedRead>())

    /** Runs [clear], which removes the values in [scope]. */
    suspend fun clearing(
        scope: ClearScope,
        clear: suspend () -> Unit,
    ) {
        runningClears.update { it + scope }
        try {
            clear()
        } finally {
            // Mark the reads first. A read checks the running clears first, so it sees this clear
            // in at least one of the two places.
            activeReads.value.forEach { read -> if (scope.covers(read.identity)) read.cleared.value = true }
            runningClears.update { it - scope }
        }
    }

    /**
     * Runs [read]. Its argument returns true when a clear that covers [identity] is running or
     * finished after [read] started.
     */
    suspend fun <R> reading(
        identity: KeyIdentity,
        read: suspend (clearOverlapped: () -> Boolean) -> R,
    ): R {
        val tracked = TrackedRead(identity)
        activeReads.update { it + tracked }
        return try {
            read { runningClears.value.any { it.covers(identity) } || tracked.cleared.value }
        } finally {
            activeReads.update { it - tracked }
        }
    }

    private class TrackedRead(
        val identity: KeyIdentity,
    ) {
        val cleared = MutableStateFlow(false)
    }
}

/** The keys that one clear removes. A null [namespace] or [canonicalId] matches every key. */
internal data class ClearScope(
    val namespace: String? = null,
    val canonicalId: String? = null,
) {
    fun covers(identity: KeyIdentity): Boolean =
        (namespace == null || namespace == identity.namespace) &&
            (canonicalId == null || canonicalId == identity.canonicalId)
}

/** Reports every clear that an app requests to [tracker]. */
internal class ClearTrackingStore<K : StoreKey, V : Any>(
    private val delegate: Store<K, V>,
    private val tracker: MutationClearTracker,
) : Store<K, V> by delegate {
    override suspend fun clear(key: K) {
        val identity = key.identity()
        tracker.clearing(ClearScope(identity.namespace, identity.canonicalId)) { delegate.clear(key) }
    }

    override suspend fun clearNamespace(namespace: StoreNamespace) {
        tracker.clearing(ClearScope(namespace.value)) { delegate.clearNamespace(namespace) }
    }

    override suspend fun clearAll() {
        tracker.clearing(ClearScope()) { delegate.clearAll() }
    }
}
