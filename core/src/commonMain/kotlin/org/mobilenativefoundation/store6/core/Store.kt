package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.flow.Flow

/**
 * Provides asynchronous access to non-null values identified by [StoreKey] instances.
 *
 * Create stores through the [store] DSL. Implementing this interface directly is a delicate
 * operation: implementations must uphold every documented semantic, including the one-failure-
 * channel rule ([stream] emits retrieval failures and never throws them, while [get] throws and
 * never emits) and the completion postconditions of the maintenance operations.
 *
 * @param K the key type accepted by this store
 * @param V the non-null value type produced by this store
 */
@SubclassOptInRequired(DelicateStoreApi::class)
public interface Store<K : StoreKey, out V : Any> {
    /**
     * Observes retrieval state and values for [key].
     *
     * Fetcher and source-of-truth failures encountered while retrieving [key] are emitted as
     * [StoreResult.Error] values rather than thrown to the collector. A
     * [Freshness.MustBeFresh] initial-cycle fetch or revalidation failure emits one error and
     * completes the flow; every other failure leaves the flow live. Otherwise, the flow remains
     * active until its collector is cancelled, the store is closed, or a fetch that it waits for
     * throws a `CancellationException`, and continues to report later values, including refetches
     * triggered by invalidation and the absent-value transition after a clear. Concurrent
     * collectors and callers for one key share a single fetch.
     *
     * [Freshness.CachedOrFetch] serves a resident value and refreshes it after invalidation;
     * [Freshness.MaxAge] withholds an invalidated or over-age resident until a fetch succeeds;
     * [Freshness.MustBeFresh] always withholds residence and treats an initial-cycle failure as
     * terminal, while a clear that discards its fetch makes it fetch again;
     * [Freshness.StaleIfError] serves invalidated residence while reporting a failed
     * refresh; and [Freshness.LocalOnly] never fetches. [Freshness] describes when a flow emits a
     * written value that [Freshness.MaxAge] or [Freshness.MustBeFresh] would withhold.
     *
     * The age of a value counts from before its save, so a save that takes longer than a
     * [Freshness.MaxAge] bound ends with a value that is already over the bound. A flow accepts the
     * value anyway if the save began after the collection started: for one more bound after the end
     * of a save that took longer than the bound, and for at least one second after the end of every
     * save. The flow can therefore emit a value that is over the bound, with
     * [StoreResult.Data.isStale] set.
     *
     * When the value gets too old while a [Freshness.MaxAge] flow is collected, the flow emits
     * [StoreResult.Loading], fetches again and emits the outcome. If that fetch fails, the flow emits
     * the error, withholds the old value and fetches again after one more bound, or after one second
     * for a shorter bound. If another caller refreshes the value first, the flow emits that value.
     * With a bound shorter than one second, a value from before the collection can stay visible for
     * up to one second after the flow first sees it. A value without freshness metadata counts as
     * too old. The flow does not repeat a failed fetch for a key that has no value. Flows of one key
     * share a fetch that is in progress. The flow stops fetching when its collection ends.
     *
     * @param key the key to observe
     * @param freshness the freshness policy applied to this observation
     * @return a flow of loading, data, revalidation, and error results for the key
     * @throws IllegalStateException if the store is closed before this call or before collection
     * begins
     */
    public fun stream(
        key: K,
        freshness: Freshness = Freshness.CachedOrFetch,
    ): Flow<StoreResult<V>>

    /**
     * Returns the value for [key] according to [freshness].
     *
     * [Freshness.CachedOrFetch] returns residence immediately and refreshes it in the background
     * after invalidation. [Freshness.MaxAge] and [Freshness.MustBeFresh] block for a qualifying
     * fetch. [Freshness.StaleIfError] blocks after invalidation and returns the resident value only
     * when the refresh fails. [Freshness.LocalOnly] never fetches.
     *
     * This read is never projected by a configured overlay; overlays apply only to [stream].
     *
     * @param key the key whose value is requested
     * @param freshness the freshness policy applied to this read
     * @return the resolved value
     * @throws StoreException when no value can be returned because fetching or source-of-truth
     * access failed, a [clear], [clearNamespace], or [clearAll] superseded the fetch
     * while this call waited for it, [Freshness.LocalOnly] found no local value, or the server
     * reported deletion ([StoreError.Missing])
     * @throws IllegalStateException if the store is already closed
     */
    public suspend fun get(
        key: K,
        freshness: Freshness = Freshness.CachedOrFetch,
    ): V

    /**
     * Marks the value for [key] stale without removing it.
     *
     * On return, active streams of [key] have been signaled and will observe refetched data;
     * the resident value is kept and served as stale in the meantime. Invalidation is
     * level-triggered monotone state, so a signal issued during any race window is never lost.
     *
     * The stale mark is durable and survives process restart until a later successful fetch or
     * revalidation clears it.
     *
     * Do not call this function, [invalidateNamespace], or [invalidateAll] in a fetcher. If the
     * fetch succeeds, it clears the stale mark that its own fetcher set for its own key. In these
     * cases a key can stay stale, and active streams can fetch again without end:
     * - The fetch fails.
     * - The fetcher makes the call in another coroutine scope, such as an application scope.
     * - The fetchers of two or more keys make each other's keys stale.
     *
     * @param key the key to invalidate
     * @throws StoreException if persisting the stale mark fails; resident state is not signaled
     * @throws IllegalStateException if the store is already closed
     */
    public suspend fun invalidate(key: K)

    /**
     * Marks every key in [namespace] stale without removing values.
     *
     * The durable namespace watermark covers keys whether or not they are currently resident.
     * Resident streams are signaled on return unless a later successful fetch already superseded
     * the watermark.
     *
     * Do not call this function in a fetcher, because active streams can then fetch again without
     * end. [invalidate] describes the cases.
     *
     * @param namespace the namespace to invalidate
     * @throws StoreException if persisting the namespace watermark fails; resident state is not
     * signaled
     * @throws IllegalStateException if the store is already closed
     */
    public suspend fun invalidateNamespace(namespace: StoreNamespace)

    /**
     * Marks every key in this store stale without removing values.
     *
     * The durable global watermark covers every namespace, including keys that are not currently
     * resident. Resident streams are signaled on return unless a later successful fetch already
     * superseded the watermark.
     *
     * Do not call this function in a fetcher, because active streams can then fetch again without
     * end. [invalidate] describes the cases.
     *
     * @throws StoreException if persisting the global watermark fails; resident state is not
     * signaled
     * @throws IllegalStateException if the store is already closed
     */
    public suspend fun invalidateAll()

    /**
     * Destructively removes the value for [key].
     *
     * On return, the resident value is gone: active streams observe the absent-value transition
     * ([StoreResult.Loading]) and then refetched data, and an in-flight fetch that started
     * before the clear can no longer commit. A [get] that was waiting when the clear superseded
     * its fetch fails with [StoreError.Missing]. A [get] that starts after this call returns and
     * needs a fetch waits for an older fetch that is still running, discards its result, and then
     * fetches again. A [stream] that waits for the older fetch also fetches again.
     * While the call is in flight, an active collector may receive one queued duplicate
     * [StoreResult.Data] frame; under a fast refetch that frame may carry the refetched value
     * and interleave with the [StoreResult.Loading] transition. A stream started after clear
     * returns never replays pre-clear data.
     *
     * Removal includes the configured source-of-truth row and its freshness bookkeeping for
     * [key].
     *
     * @param key the key to clear
     * @throws StoreException if deleting the configured source-of-truth row fails (engine state
     * remains unchanged), or if freshness cleanup fails after the row and resident state were
     * removed
     * @throws IllegalStateException if the store is already closed
     */
    public suspend fun clear(key: K)

    /**
     * Destructively removes every value in [namespace].
     *
     * A scoped fence drains affected commit atoms before a resident supersede sweep, blocks new
     * affected commits through the source-of-truth delete and bookkeeping cleanup, then performs
     * a purge sweep. A fetcher call may finish while fenced, but its commit waits.
     *
     * A fetch is superseded when it launched before the purge finished and had not begun its commit
     * when the fence closed. Its value is discarded. A [get] that was waiting when the clear
     * superseded its fetch fails with [StoreError.Missing]. A [get] that starts after this call
     * returns and needs a fetch waits for a superseded fetch that is still running, discards its
     * result, and then fetches again. A [stream] stays open and fetches again if it still needs a
     * value.
     *
     * While the call is in flight, an already-running read may briefly observe the old row and an
     * active collector may receive one queued duplicate old [StoreResult.Data]. The purge closes the
     * registry-snapshot and rehydration window before normal return. Fetches that launch after the
     * purge and writes made outside this Store remain later authority.
     *
     * @param namespace the namespace to clear
     * @throws StoreException if durable deletion or bookkeeping cleanup fails; completed earlier
     * steps remain applied and conservative
     * @throws IllegalStateException if the store is already closed
     */
    public suspend fun clearNamespace(namespace: StoreNamespace)

    /**
     * Destructively removes every value in this store.
     *
     * A global fence drains every commit atom before a resident supersede sweep, blocks new commits
     * through the source-of-truth delete and bookkeeping cleanup, then performs a purge sweep. A
     * fetcher call may finish while fenced, but its commit waits. Fetches are superseded, and their
     * waiters are answered, as for [clearNamespace].
     *
     * While the call is in flight, an already-running read may briefly observe the old row and an
     * active collector may receive one queued duplicate old [StoreResult.Data]. The purge closes the
     * registry-snapshot and rehydration window before normal return. Fetches that launch after the
     * purge and writes made outside this Store remain later authority.
     *
     * @throws StoreException if durable deletion or bookkeeping cleanup fails; completed earlier
     * steps remain applied and conservative
     * @throws IllegalStateException if the store is already closed
     */
    public suspend fun clearAll()

    /**
     * Releases resources owned by this store and cancels its in-flight work.
     *
     * Collectors and value requests waiting on in-flight work are cancelled. Subsequent calls
     * to any operation fail with [IllegalStateException] and the message `Store is closed.`
     * Calling `close()` more than once has no additional effect.
     *
     * `close()` does not wait for the cancelled work. A save to the source of truth that has
     * already started can still finish after `close()` returns.
     *
     * Before you close a database that this store uses, wait until nothing uses it anymore. On native
     * targets, using a closed database can crash the process. Two kinds of work can still use it:
     * - Background work, such as saving a fetched value. To wait for it, pass a scope with its own
     *   [kotlinx.coroutines.Job] to [StoreBuilder.parentScope], and call `cancelAndJoin` on that job.
     * - Your own calls, such as [get], [invalidate] and [clear], and your collections of [stream]. They
     *   use the database in the coroutine that makes them, and that job doesn't wait for them. Wait
     *   for those coroutines too.
     */
    public fun close()
}
