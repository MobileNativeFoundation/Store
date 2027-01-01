@file:OptIn(org.mobilenativefoundation.store6.core.DelicateStoreApi::class)

package org.mobilenativefoundation.store6.interop.store5

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEmpty
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store.store5.SourceOfTruth as Store5SourceOfTruth

/**
 * Returns a Store 6 source of truth that keeps its rows in this Store 5 source of truth, so a store
 * can move to Store 6 without a data migration.
 *
 * Store 5 has no namespaces. The adapter therefore holds the rows of one [namespace], and
 * `deleteNamespace` calls `deleteAll`. Reading, writing or deleting a key of another namespace fails
 * with [IllegalArgumentException].
 *
 * Requirements for this source of truth:
 *
 * - **A row must read back equal to the value that was written, as soon as the write returns.** Store 5
 *   has no such rule. Store 6 treats a different row as a change by other code, and it fetches again
 *   after such a change, without end. So the value type needs structural equality, [local] must keep
 *   every field that the reader returns, and the reader must not add data from another table. Combine
 *   such data with the store's stream instead. If a key is being read and its new row reads back
 *   different, the write throws [Store5SourceOfTruth.WriteException] although the row was saved. Open
 *   streams that show stale values then emit the error and the saved row, and do not fetch again for
 *   that row. The same happens if other code changes the row in the moment between the write and this
 *   check. After two such writes in a row, open streams also do not show changes by other code until a
 *   write or delete of the key succeeds.
 * - The reader must emit `null` if there is no row.
 * - It needs a `delete` and a `deleteAll` function. Both are optional in Store 5, which ignores a
 *   delete without them. The row then comes back with the next read.
 *
 * Both kinds of Store 5 reader work, `reader` and `nonFlowReader`. Changes made through this adapter
 * always reach its readers. A change made elsewhere, for example by a DAO, reaches them only if the
 * Store 5 reader is a flow that emits it, as in Store 5.
 *
 * A failed read throws [Store5SourceOfTruth.ReadException] and a failed write throws
 * [Store5SourceOfTruth.WriteException], as in Store 5.
 *
 * The adapter runs one write or delete at a time. After one starts, cancelling its caller does not
 * stop it.
 *
 * Rows that Store 5 wrote have no known age. Store 6 serves such a row as stale and fetches once.
 *
 * @param namespace the namespace of every key that this adapter accepts
 * @param key maps the key of the Store 6 store to the key of this source of truth
 * @param local converts a value of the store to the type that this source of truth writes, like
 * `Converter.fromOutputToLocal` in Store 5
 */
@ExperimentalStoreApi
public fun <Key : Any, Local : Any, K : StoreKey, V : Any> Store5SourceOfTruth<Key, Local, V>.asStore6SourceOfTruth(
    namespace: StoreNamespace,
    key: (K) -> Key,
    local: (V) -> Local,
): SourceOfTruth<K, V> = Store5SourceOfTruthAdapter(this, namespace, key, local)

/**
 * Publishes each mutation to the active readers itself, because a Store 5 reader can be a one shot
 * read, can skip an equal rewrite and can report a change late.
 *
 * A row from the Store 5 reader can therefore repeat a mutation that a collection already emitted, or
 * be older than it. A collection drops a row that equals its last emission. For any other row it reads
 * the source again and emits that result, and it waits while a mutation runs.
 */
@OptIn(ExperimentalStoreApi::class)
private class Store5SourceOfTruthAdapter<Key : Any, Local : Any, K : StoreKey, V : Any>(
    private val source: Store5SourceOfTruth<Key, Local, V>,
    private val namespace: StoreNamespace,
    private val toSourceKey: (K) -> Key,
    private val toLocal: (V) -> Local,
) : SourceOfTruth<K, V> {
    private class Row<V>(
        val value: V?,
    )

    /** A write that was saved, but whose [row] did not read back equal to the [written] value. */
    private class Rejected<V>(
        val written: V,
        val row: V?,
        /** Whether the write before this one was rejected too. */
        val again: Boolean,
    )

    /** What the readers of one key know about mutations. Every change creates a new instance. */
    private class Mutations<V>(
        val running: Boolean = false,
        /** Counts the mutations that were applied. [row] is the result of the last one. */
        val applied: Long = 0L,
        val row: V? = null,
        /** Counts the mutations that failed. */
        val failed: Long = 0L,
        /** The last rejected write, or `null` if a later mutation was applied. */
        val rejected: Rejected<V>? = null,
    )

    private class ActiveKey<Key : Any, V : Any>(
        val sourceKey: Key,
    ) {
        var readers: Int = 0
        val mutations = MutableStateFlow(Mutations<V>())

        /** Whether a write was rejected since the first of the current readers started. */
        val rejectedForReaders = MutableStateFlow(false)

        fun started() {
            mutations.update { Mutations(running = true, it.applied, it.row, it.failed, it.rejected) }
        }

        fun applied(row: V?) {
            mutations.update { Mutations(running = false, it.applied + 1L, row, it.failed, rejected = null) }
        }

        fun failed() {
            mutations.update { Mutations(running = false, it.applied, it.row, it.failed + 1L, it.rejected) }
        }

        fun rejected(
            written: V,
            row: V?,
        ) {
            rejectedForReaders.value = true
            mutations.update {
                val rejected = Rejected(written, row, again = it.rejected != null)
                Mutations(running = true, it.applied, it.row, it.failed, rejected)
            }
        }
    }

    private sealed interface Signal<V> {
        class Mutated<V>(
            val mutations: Mutations<V>,
        ) : Signal<V>

        class FromSource<V>(
            val row: V?,
        ) : Signal<V>
    }

    private val mutationLock = Mutex()
    private val activeKeysLock = Mutex()
    private val activeKeys = HashMap<String, ActiveKey<Key, V>>()

    override fun reader(key: K): Flow<V?> =
        flow {
            requireNamespace(key)
            val id = key.canonicalId()
            val active = register(id, toSourceKey(key))
            try {
                emitRows(active)
            } finally {
                withContext(NonCancellable) { unregister(id, active) }
            }
        }

    private suspend fun FlowCollector<V?>.emitRows(active: ActiveKey<Key, V>) {
        val subscribed = CompletableDeferred<Unit>()
        var last: Row<V>? = null
        var seen: Mutations<V>? = null
        var mustCheck = false
        // A rejected write after which other code changed the row. Its rows are ordinary rows again.
        var released: Rejected<V>? = null

        suspend fun emitRow(row: V?) {
            last = Row(row)
            emit(row)
        }

        merge<Signal<V>>(
            active.mutations.map { Signal.Mutated(it) },
            // A read that starts before the first signal could miss a mutation in between.
            flow {
                subscribed.await()
                emitAll(rows(active.sourceKey).map { Signal.FromSource(it) })
            },
        ).collect { signal ->
            when (signal) {
                is Signal.Mutated -> {
                    val mutations = signal.mutations
                    val previous = seen
                    seen = mutations
                    if (previous == null) {
                        subscribed.complete(Unit)
                    } else {
                        // One signal can stand for several mutations.
                        if (mutations.applied > previous.applied) emitRow(mutations.row)
                        // A mutation that failed can still have changed the row.
                        if (mutations.failed > previous.failed) mustCheck = true
                    }
                }
                is Signal.FromSource ->
                    if (last == null) {
                        emitRow(signal.row)
                    } else if (signal.row != last?.value) {
                        mustCheck = true
                    }
            }

            if (!mustCheck || last == null) return@collect
            // A newer state is a signal that is still on its way. It runs this check again.
            val settled = active.mutations.value
            if (settled.running || settled !== seen) return@collect
            val current = readRow(active.sourceKey)
            if (active.mutations.value !== settled) return@collect
            val rejected = settled.rejected
            val hide =
                current != last?.value &&
                    rejected != null &&
                    rejected !== released &&
                    isRejected(active, rejected, current)
            // That read the source again, so a mutation can have started since the check above.
            if (active.mutations.value !== settled) return@collect
            mustCheck = false
            if (current == last?.value) return@collect
            if (hide) {
                last = Row(current)
            } else {
                released = rejected
                emitRow(current)
            }
        }
    }

    /**
     * Returns whether [row] belongs to a rejected write. Such a row must not reach the store, which
     * would fetch and write again. The written value itself can arrive if the source reports it late.
     * If the type has no equality, two reads of one row differ. After two rejected writes in a row, the
     * source breaks the rule in a way that can produce any row, so every row counts as rejected.
     */
    private suspend fun isRejected(
        active: ActiveKey<Key, V>,
        rejected: Rejected<V>,
        row: V?,
    ): Boolean =
        rejected.again ||
            row == rejected.row ||
            row == rejected.written ||
            row != readRow(active.sourceKey)

    override suspend fun write(
        key: K,
        value: V,
    ) {
        requireNamespace(key)
        val sourceKey = toSourceKey(key)
        val local = toLocal(value)
        val id = key.canonicalId()
        mutate(id, row = value) {
            try {
                source.write(sourceKey, local)
            } catch (failure: Throwable) {
                // This block is not cancellable, so a timeout comes from the writer itself.
                if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                throw failure as? Store5SourceOfTruth.WriteException
                    ?: Store5SourceOfTruth.WriteException(sourceKey, local, failure)
            }
            read(id)?.let { active ->
                if (!readsBack(active, value)) {
                    throw Store5SourceOfTruth.WriteException(sourceKey, local, changedRowFailure(sourceKey))
                }
            }
        }
    }

    /**
     * Returns whether the source still has [value] after a write. If not, it marks the row as rejected,
     * because an open stream would otherwise fetch and write without end.
     */
    private suspend fun readsBack(
        active: ActiveKey<Key, V>,
        value: V,
    ): Boolean {
        val row =
            try {
                readRow(active.sourceKey)
            } catch (_: Store5SourceOfTruth.ReadException) {
                // The write itself succeeded. The reader reports the failed read.
                return true
            }
        if (row != value) active.rejected(written = value, row = row)
        return row == value
    }

    private fun changedRowFailure(sourceKey: Key) =
        IllegalStateException(
            "The Store 5 source of truth saved the value for the key $sourceKey, but the row reads back " +
                "different from it. Store 6 would fetch again after every such write. Make the reader " +
                "return a value that equals the written one.",
        )

    override suspend fun delete(key: K) {
        requireNamespace(key)
        mutate(id = key.canonicalId(), row = null) {
            reportTimeouts { source.delete(toSourceKey(key)) }
        }
    }

    override suspend fun deleteNamespace(namespace: StoreNamespace) {
        if (namespace.value == this.namespace.value) deleteAll()
    }

    override suspend fun deleteAll() {
        mutate(id = null, row = null) { reportTimeouts { source.deleteAll() } }
    }

    /** Store 6 would treat a timeout of the source as a cancellation of the caller. */
    private suspend fun reportTimeouts(delete: suspend () -> Unit) {
        try {
            delete()
        } catch (timeout: TimeoutCancellationException) {
            throw IllegalStateException("The Store 5 source of truth timed out.", timeout)
        }
    }

    /** Runs [block] for the key with [id], or for all keys if [id] is `null`. */
    private suspend fun mutate(
        id: String?,
        row: V?,
        block: suspend () -> Unit,
    ) {
        mutationLock.withLock {
            // Cancellation after this point could hide from the caller that the source changed.
            withContext(NonCancellable) {
                matching(id).forEach { it.started() }
                try {
                    block()
                } catch (failure: Throwable) {
                    matching(id).forEach { it.failed() }
                    throw failure
                }
                // This includes readers that started during the mutation. They may have read the old
                // row, and a one shot reader does not read again.
                matching(id).forEach { it.applied(row) }
                forgetUnread(id)
            }
        }
    }

    private suspend fun matching(id: String?): List<ActiveKey<Key, V>> =
        activeKeysLock.withLock {
            if (id == null) activeKeys.values.toList() else listOfNotNull(activeKeys[id])
        }

    /** Returns the key with [id] if it has a reader. */
    private suspend fun read(id: String): ActiveKey<Key, V>? =
        activeKeysLock.withLock { activeKeys[id]?.takeIf { it.readers > 0 } }

    /** Drops the mark of a rejected write for keys without a reader, because a later mutation succeeded. */
    private suspend fun forgetUnread(id: String?) =
        activeKeysLock.withLock {
            val ids = if (id == null) activeKeys.keys.toList() else listOf(id)
            ids.forEach { if (activeKeys[it]?.readers == 0) activeKeys.remove(it) }
        }

    private suspend fun readRow(sourceKey: Key): V? = rows(sourceKey).first()

    /**
     * Reports every failure of the Store 5 reader as a [Store5SourceOfTruth.ReadException]. If a
     * `CancellationException` of the reader itself, for example from `withTimeout`, got through, it
     * would end the collection without an error.
     */
    private fun rows(sourceKey: Key): Flow<V?> =
        flow { emitAll(source.reader(sourceKey)) }
            .onEmpty { emit(null) }
            .catch { failure ->
                throw failure as? Store5SourceOfTruth.ReadException
                    ?: Store5SourceOfTruth.ReadException(sourceKey, failure)
            }

    private suspend fun register(
        id: String,
        sourceKey: Key,
    ): ActiveKey<Key, V> =
        activeKeysLock.withLock {
            activeKeys.getOrPut(id) { ActiveKey(sourceKey) }.also {
                if (it.readers == 0) it.rejectedForReaders.value = false
                it.readers += 1
            }
        }

    /**
     * Store 6 replaces its reader after a write that failed. The next reader still has to know about a
     * rejected write, so the key stays until that reader stops too.
     */
    private suspend fun unregister(
        id: String,
        active: ActiveKey<Key, V>,
    ) {
        activeKeysLock.withLock {
            active.readers -= 1
            if (active.readers == 0 && !active.rejectedForReaders.value) activeKeys.remove(id)
        }
    }

    private fun requireNamespace(key: K) {
        require(key.namespace.value == namespace.value) {
            "The key ${key.canonicalId()} has the namespace ${key.namespace.value}, but this adapter " +
                "holds the rows of ${namespace.value}. Use one Store 5 source of truth per namespace."
        }
    }
}
