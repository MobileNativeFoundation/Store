@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.interop.store5

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import org.mobilenativefoundation.store.store5.StoreReadRequest
import org.mobilenativefoundation.store.store5.StoreReadResponse
import org.mobilenativefoundation.store.store5.StoreReadResponseOrigin
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.Origin
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store.core5.ExperimentalStoreApi as ExperimentalStore5Api
import org.mobilenativefoundation.store.store5.Store as Store5

/**
 * Returns a Store 5 view of this store, so that code written for Store 5 can read from Store 6.
 *
 * Both sides share one store. A value that one side fetches or clears changes for the other side
 * too. The view owns nothing, so close this store when neither side needs it.
 *
 * Requests map to [Freshness] as follows:
 *
 * - `StoreReadRequest.cached(key, refresh = false)` and `skipMemory(key, refresh = false)` read with
 *   [Freshness.CachedOrFetch].
 * - `cached(key, refresh = true)` and `skipMemory(key, refresh = true)` call [Store.invalidate]
 *   first. Other open streams of the key therefore refresh too.
 * - `fresh(key)` reads with [Freshness.MustBeFresh]. If the fetch fails, the flow stays open as in
 *   Store 5. With `fallBackToSourceOfTruth = true` it then emits the local value. Otherwise it emits
 *   the next fetched value. After the first `NoNewData` from the fetcher, the flow continues with
 *   [Freshness.CachedOrFetch].
 * - `localOnly(key)` reads with [Freshness.LocalOnly].
 *
 * Some responses differ from Store 5:
 *
 * - Store 6 always reads through its memory, so `skipMemory` can return a value from memory.
 * - Store 6 fetches when a stored row has no known age, which includes rows that Store 5 wrote. The
 *   flow emits the row first. The same happens when other code changes the row of an open stream, and
 *   the fetched value then replaces the change.
 * - After `clear`, an open stream of the key that is allowed to fetch does so again and saves the new
 *   value.
 * - If `cached(key, refresh = true)` starts while a fetch of the key runs, the store fetches once more
 *   after it.
 * - If the fetcher emits nothing, `fresh(key)` emits the local value from the fetcher and then
 *   `NoNewData`. Store 5 emits `NoNewData` first, and then the value from memory or the source of truth.
 * - `StoreReadResponseOrigin.Fetcher.name` is always `null`.
 * - `Store.clear` on the view throws [StoreException] if the source of truth fails.
 *
 * Errors keep the exception that Store 5 reports if the store uses [asStore6Fetcher] and
 * [asStore6SourceOfTruth]. With another source of truth, the exception is the one that it threw, without
 * the `ReadException` or `WriteException` of Store 5 around it.
 *
 * @param toStoreKey maps a Store 5 key to the key of this store. Equal keys must map to keys with the
 * same namespace and canonical id.
 */
@ExperimentalStoreApi
public fun <Key : Any, K : StoreKey, V : Any> Store<K, V>.asStore5Store(
    toStoreKey: (Key) -> K,
): Store5<Key, V> = Store5View(this, toStoreKey)

private class Store5View<Key : Any, K : StoreKey, V : Any>(
    private val store: Store<K, V>,
    private val toStoreKey: (Key) -> K,
) : Store5<Key, V> {
    override fun stream(request: StoreReadRequest<Key>): Flow<StoreReadResponse<V>> {
        val key = toStoreKey(request.key)
        return when {
            !request.fetch -> localResults(key).toStore5Responses()
            request.isFresh() -> freshResponses(key, request.fallBackToSourceOfTruth)
            request.refresh -> refreshedResponses(key)
            else -> store.stream(key, Freshness.CachedOrFetch).toStore5Responses()
        }
    }

    override suspend fun clear(key: Key) {
        store.clear(toStoreKey(key))
    }

    @ExperimentalStore5Api
    override suspend fun clear() {
        store.clearAll()
    }

    /** A local read reports a clear as loading and then missing, but it never loads anything. */
    private fun localResults(key: K): Flow<StoreResult<V>> =
        store.stream(key, Freshness.LocalOnly).filterNot { it is StoreResult.Loading }

    private fun refreshedResponses(key: K): Flow<StoreReadResponse<V>> =
        flow {
            try {
                store.invalidate(key)
            } catch (failure: StoreException) {
                emit(failure.error.toStore5Response())
            }
            emitAll(store.stream(key, Freshness.CachedOrFetch).toStore5Responses())
        }

    private fun freshResponses(
        key: K,
        fallBackToSourceOfTruth: Boolean,
    ): Flow<StoreReadResponse<V>> =
        flow {
            var shown: V? = null
            var confirmed = false
            var missing = false
            emitAll(
                store
                    .stream(key, Freshness.MustBeFresh)
                    .transformWhile { result ->
                        emit(result)
                        if (result !is StoreResult.Revalidated) shown = (result as? StoreResult.Data)?.value
                        missing = result is StoreResult.Error && result.error is StoreError.Missing
                        confirmed = result is StoreResult.Revalidated
                        return@transformWhile !confirmed
                    }.toStore5Responses(),
            )
            if (confirmed) {
                // The fetcher had no new value. As in Store 5, the flow then shows later changes by
                // other code at once, but a MustBeFresh stream would first wait for a fetch.
                emitAll(
                    store
                        .stream(key, Freshness.CachedOrFetch)
                        .dropWhile { it is StoreResult.Data && it.value == shown && !it.refreshing }
                        .toStore5Responses(),
                )
                return@flow
            }

            // A MustBeFresh stream completes only after its first fetch brought no value. Store 5
            // keeps the flow open in that case, so the flow continues without a fetch of its own.
            val local = localResults(key)
            val remaining =
                if (missing || fallBackToSourceOfTruth) {
                    local.dropWhile { it is StoreResult.Error && it.error is StoreError.Missing }
                } else {
                    local.dropWhile { it !is StoreResult.Data || it.origin != Origin.FETCHER }
                }
            emitAll(remaining.toStore5Responses())
        }
            // Without this buffer, a collector that is slow to handle the error would delay the
            // second stream, which could then miss a fetch by another caller.
            .buffer(FRESH_RESPONSE_BUFFER)
}

private const val FRESH_RESPONSE_BUFFER: Int = 4

/**
 * Store 5 does not expose which caches a request skips. `fresh` is the only factory that skips the
 * source of truth, so a request is fresh if it equals the request that `fresh` creates.
 */
private fun <Key : Any> StoreReadRequest<Key>.isFresh(): Boolean =
    this == StoreReadRequest.fresh(key, fallBackToSourceOfTruth)

private fun <V : Any> Flow<StoreResult<V>>.toStore5Responses(): Flow<StoreReadResponse<V>> =
    flow {
        var fetching = false
        collect { result ->
            when (result) {
                is StoreResult.Loading -> {
                    fetching = true
                    emit(StoreReadResponse.Loading(StoreReadResponseOrigin.Fetcher()))
                }
                is StoreResult.Data -> {
                    emit(StoreReadResponse.Data(result.value, result.origin.toStore5Origin()))
                    if (result.refreshing && !fetching) {
                        emit(StoreReadResponse.Loading(StoreReadResponseOrigin.Fetcher()))
                    }
                    fetching = result.refreshing
                }
                is StoreResult.Revalidated -> {
                    fetching = false
                    emit(StoreReadResponse.NoNewData(StoreReadResponseOrigin.Fetcher()))
                }
                is StoreResult.Error -> {
                    fetching = false
                    emit(result.error.toStore5Response())
                }
            }
        }
    }

private fun StoreError.toStore5Response(): StoreReadResponse<Nothing> =
    when (this) {
        is StoreError.Missing -> StoreReadResponse.NoNewData(StoreReadResponseOrigin.SourceOfTruth)
        is StoreError.Fetch -> failure(cause, message, StoreReadResponseOrigin.Fetcher())
        is StoreError.Persistence -> failure(cause, message, StoreReadResponseOrigin.SourceOfTruth)
        is StoreError.Conversion -> failure(cause, message, StoreReadResponseOrigin.Fetcher())
        is StoreError.FreshnessUnsatisfiable -> failure(null, message, StoreReadResponseOrigin.Fetcher())
        is StoreError.Conflict -> failure(null, message, StoreReadResponseOrigin.Fetcher())
    }

private fun failure(
    cause: Throwable?,
    message: String,
    origin: StoreReadResponseOrigin,
): StoreReadResponse.Error =
    when (cause) {
        null -> StoreReadResponse.Error.Message(message, origin)
        is Store5FetcherException -> cause.result.toStore5Response(origin)
        else -> StoreReadResponse.Error.Exception(cause, origin)
    }

private fun Origin.toStore5Origin(): StoreReadResponseOrigin =
    when (this) {
        Origin.MEMORY -> StoreReadResponseOrigin.Cache
        Origin.SOT -> StoreReadResponseOrigin.SourceOfTruth
        Origin.FETCHER -> StoreReadResponseOrigin.Fetcher()
        Origin.OVERLAY -> StoreReadResponseOrigin.SourceOfTruth
    }
