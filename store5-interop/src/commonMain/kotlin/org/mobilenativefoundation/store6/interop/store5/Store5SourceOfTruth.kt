@file:OptIn(org.mobilenativefoundation.store6.core.DelicateStoreApi::class)

package org.mobilenativefoundation.store6.interop.store5

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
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
 * - Rows need structural equality, as in a data class. If two reads of an unchanged row are not equal,
 *   the adapter compares the results of [local]. Open streams then show a change in a field that [local]
 *   drops only after the next write of the key. If the results of [local] are not equal either, each
 *   emission of the reader looks like a change by other code, and the store can fetch again after each of
 *   them.
 * - Saving one key must not change the rows of other keys, for example through a column that shows the
 *   last write of the whole table. Two open streams of such keys fetch again and again.
 * - Use it in one Store 6 store only. Open streams of the same key in two such stores can fetch again and
 *   again.
 * - If the reader returns rows from a cache, the cache must be updated within 100 milliseconds of a write.
 *   Otherwise an open stream can show the old row again, and it can fetch again and again.
 * - A row must not contain a value that changes without a write, such as the current time. Otherwise the
 *   store can fetch again each time the reader emits the row.
 * - The reader must emit `null` if there is no row.
 * - It needs a `delete` and a `deleteAll` function. Both are optional in Store 5, which ignores a
 *   delete without them. The row then comes back with the next read.
 *
 * A row can read back different from the value that was written, for example because a column rounds a
 * field or because the reader adds data from another table. Open streams can then show the written
 * value for a moment before the row. If the row is the same as before the write, or if the key is
 * written again within that time, they show it until about 100 milliseconds after the last write. If
 * the reader returns no row after a write, for example because its query hides it, open streams keep
 * the written value. They can therefore also miss a deletion by other code in the first 100
 * milliseconds after a write. A later change of the row is a change by other code, also if it comes
 * from another table, so the store emits it and fetches again.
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
 * `Converter.fromOutputToLocal` in Store 5. The adapter also uses it to compare rows, so it must
 * accept each row that the reader returns and must not have side effects.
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
 * the source again and emits that result, and it waits while a mutation runs. It also reads the source
 * after each mutation, because the source can save another row than the written value.
 */
@OptIn(ExperimentalStoreApi::class, ExperimentalCoroutinesApi::class)
private class Store5SourceOfTruthAdapter<Key : Any, Local : Any, K : StoreKey, V : Any>(
    private val source: Store5SourceOfTruth<Key, Local, V>,
    private val namespace: StoreNamespace,
    private val toSourceKey: (K) -> Key,
    private val toLocal: (V) -> Local,
) : SourceOfTruth<K, V> {
    private class Row<V>(
        val value: V?,
    )

    /** What the readers of one key know about mutations. Every change creates a new instance. */
    private class Mutations<V>(
        val running: Boolean = false,
        /** Counts the mutations that were applied. [row] is the result of the last one. */
        val applied: Long = 0L,
        val row: V? = null,
        /** Counts the mutations that failed. */
        val failed: Long = 0L,
    )

    private class ActiveKey<Key : Any, V : Any>(
        val sourceKey: Key,
    ) {
        var readers: Int = 0
        val mutations = MutableStateFlow(Mutations<V>())

        fun started() {
            mutations.update { Mutations(running = true, it.applied, it.row, it.failed) }
        }

        fun applied(row: V?) {
            mutations.update { Mutations(running = false, it.applied + 1L, row, it.failed) }
        }

        fun failed() {
            mutations.update { Mutations(running = false, it.applied, it.row, it.failed + 1L) }
        }
    }

    private sealed interface Signal<V> {
        class Mutated<V>(
            val mutations: Mutations<V>,
        ) : Signal<V>

        class FromSource<V>(
            val row: V?,
        ) : Signal<V>

        /** [mutations] did not change for [WAIT_MILLIS]. */
        class Waited<V>(
            val mutations: Mutations<V>,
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
        // Whether the source reported another row, or can have changed it in a mutation that failed.
        var reported = false
        // The last mutation, until a check shows what the source really saved.
        var unchecked: Unchecked<V>? = null
        // Whether the source had no row right after the last write.
        var missing = false
        var waited: Mutations<V>? = null
        // The store reads a row back after a save. A value that is written before the source reported a row
        // must not look like that row, so it is not emitted. A value that is written later is emitted at
        // once, because constant writes could otherwise delay the first row without end.
        var hasRow = false
        var hasEmitted = false

        suspend fun emitRow(row: V?) {
            last = Row(row)
            if (hasRow) {
                hasEmitted = true
                emit(row)
            }
        }

        merge<Signal<V>>(
            active.mutations.map { Signal.Mutated(it) },
            // A read that starts before the first signal could miss a mutation in between.
            flow {
                subscribed.await()
                emitAll(rows(active.sourceKey).map { Signal.FromSource(it) })
            },
            active.mutations.mapLatest {
                delay(WAIT_MILLIS)
                Signal.Waited(it)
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
                        if (mutations.applied > previous.applied) {
                            val isOnly = unchecked == null && mutations.applied == previous.applied + 1L
                            unchecked = Unchecked(before = last.takeIf { isOnly })
                            emitRow(mutations.row)
                        }
                        // A mutation that failed can still have changed the row.
                        if (mutations.failed > previous.failed) reported = true
                    }
                }
                is Signal.FromSource -> {
                    hasRow = true
                    if (last == null) {
                        emitRow(signal.row)
                    } else if (signal.row != last?.value) {
                        reported = true
                    } else {
                        missing = false
                    }
                }
                is Signal.Waited -> waited = signal.mutations
            }

            val shown = last
            if (!hasRow || shown == null || !reported && unchecked == null) return@collect
            // A newer state is a signal that is still on its way. It runs this check again.
            val settled = active.mutations.value
            if (settled.running || settled !== seen) return@collect
            val check =
                try {
                    check(active, shown.value, unchecked, missing, mustWait = waited !== settled)
                } catch (failure: Store5SourceOfTruth.ReadException) {
                    // The source did not report a change, so the written value stays if a second try fails too.
                    if (reported) throw failure
                    if (waited === settled) Check.Keep() else Check.Wait()
                }
            // A mutation can have started during these reads.
            if (active.mutations.value !== settled) return@collect
            if (check is Check.Wait) return@collect
            reported = false
            unchecked = null
            missing = check is Check.Missing
            if (check is Check.Emit) emitRow(check.row) else if (!hasEmitted) emitRow(last?.value)
        }
    }

    /**
     * A mutation that no check followed yet. [before] is the row that the source had before it. It is
     * `null` if that row is not known, because there were several mutations or no row was shown before.
     */
    private class Unchecked<V>(
        val before: Row<V>?,
    )

    private sealed interface Check<V> {
        class Emit<V>(
            val row: V?,
        ) : Check<V>

        /** The source saved no row for the last write. */
        class Missing<V> : Check<V>

        class Keep<V> : Check<V>

        /** Check again when the source had time to report the row of the last write. */
        class Wait<V> : Check<V>
    }

    /**
     * Compares the row of the source with the one that is [shown]. The store takes the first other row
     * after a write for the row of that write. It takes each later one, and a missing row, for a change by
     * other code and fetches again. If that fetch leads to another such row, the fetches never end.
     */
    private suspend fun check(
        active: ActiveKey<Key, V>,
        shown: V?,
        unchecked: Unchecked<V>?,
        missing: Boolean,
        mustWait: Boolean,
    ): Check<V> {
        val row = readRow(active.sourceKey)
        if (row == shown) return Check.Keep()
        // Two reads of a row are never equal if its class has no equality.
        val comparable = row == readRow(active.sourceKey)
        if (unchecked == null) {
            if (row == null && missing) return Check.Missing()
            val isRepeated = !comparable && isSameLocal(row, shown)
            return if (isRepeated) Check.Keep() else Check.Emit(row)
        }
        val before = unchecked.before
        val isOld = before == null || row == before.value || !comparable && isSameLocal(row, before.value)
        // An old row means that the mutation left it as it was, or that the source is a cache that still
        // has to be updated.
        if (isOld && mustWait && !isSameLocal(row, shown)) return Check.Wait()
        return if (row == null) Check.Missing() else Check.Emit(row)
    }

    /** Returns whether both rows exist and the source would save the same for them. */
    private fun isSameLocal(
        first: V?,
        second: V?,
    ): Boolean = first != null && second != null && toLocal(first) == toLocal(second)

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
        }
    }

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
            }
        }
    }

    private suspend fun matching(id: String?): List<ActiveKey<Key, V>> =
        activeKeysLock.withLock {
            if (id == null) activeKeys.values.toList() else listOfNotNull(activeKeys[id])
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
            activeKeys.getOrPut(id) { ActiveKey(sourceKey) }.also { it.readers += 1 }
        }

    private suspend fun unregister(
        id: String,
        active: ActiveKey<Key, V>,
    ) {
        activeKeysLock.withLock {
            active.readers -= 1
            if (active.readers == 0) activeKeys.remove(id)
        }
    }

    private fun requireNamespace(key: K) {
        require(key.namespace.value == namespace.value) {
            "The key ${key.canonicalId()} has the namespace ${key.namespace.value}, but this adapter " +
                "holds the rows of ${namespace.value}. Use one Store 5 source of truth per namespace."
        }
    }

    private companion object {
        /** How long a source that returns the old row after a mutation has time to return the new one. */
        const val WAIT_MILLIS = 100L
    }
}
