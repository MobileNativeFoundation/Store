@file:OptIn(org.mobilenativefoundation.store6.core.DelicateStoreApi::class)

package org.mobilenativefoundation.store6.interop.store5

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import org.mobilenativefoundation.store.store5.StoreReadResponse
import org.mobilenativefoundation.store.store5.StoreReadResponseOrigin
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store.store5.Fetcher as Store5Fetcher
import org.mobilenativefoundation.store.store5.FetcherResult as Store5FetcherResult

/**
 * Returns a Store 6 fetcher that calls this Store 5 fetcher.
 *
 * Each fetch takes the first result of the Store 5 flow and then stops collecting it. If the flow of
 * your fetcher emits more than one value, for example from a socket, collect it yourself and write
 * the values to the source of truth.
 *
 * - An empty flow becomes [FetcherResult.NotModified], which matches the `NoNewData` of Store 5.
 * - `FetcherResult.Error.Exception` keeps its exception as the cause of the [StoreError.Fetch].
 * - `FetcherResult.Error.Message` and `FetcherResult.Error.Custom` have no exception, so the cause is
 *   a [Store5FetcherException].
 * - A `CancellationException` that does not cancel the fetch, for example from `withTimeout`, is an
 *   error, as in Store 5. The cause is a [Store5FetcherException].
 * - The name in `FetcherResult.Data.origin` is dropped.
 *
 * @param key maps the key of the Store 6 store to the key of this fetcher
 * @param value converts a network value to the value of the store. In Store 5,
 * `Converter.fromNetworkToLocal` and the reader of the source of truth do this together. An exception
 * from it is a fetch error.
 */
@ExperimentalStoreApi
public fun <Key : Any, Network : Any, K : StoreKey, V : Any> Store5Fetcher<Key, Network>.asStore6Fetcher(
    key: (K) -> Key,
    value: suspend (Network) -> V,
): Fetcher<K, V> = Store5FetcherAdapter(this, key, value)

/**
 * A Store 5 fetcher error that is not a plain exception.
 *
 * [asStore6Fetcher] reports it as the cause of [StoreError.Fetch]. A store from [asStore5Store]
 * unwraps it, so Store 5 code receives the original error.
 *
 * @property result the error that the Store 5 fetcher returned
 */
@ExperimentalStoreApi
public class Store5FetcherException internal constructor(
    public val result: Store5FetcherResult.Error,
) : Exception(result.describe(), result.throwableOrNull())

@OptIn(ExperimentalStoreApi::class)
private class Store5FetcherAdapter<Key : Any, Network : Any, K : StoreKey, V : Any>(
    private val fetcher: Store5Fetcher<Key, Network>,
    private val toFetcherKey: (K) -> Key,
    private val toValue: suspend (Network) -> V,
) : Fetcher<K, V> {
    override suspend fun fetch(
        key: K,
        etag: String?,
    ): FetcherResult<V> =
        try {
            when (val result = fetcher(toFetcherKey(key)).firstOrNull()) {
                null -> FetcherResult.NotModified()
                is Store5FetcherResult.Data -> FetcherResult.Success(toValue(result.value))
                is Store5FetcherResult.Error.Exception -> FetcherResult.Error(result.error.asFetchFailure())
                is Store5FetcherResult.Error -> FetcherResult.Error(Store5FetcherException(result))
            }
        } catch (cancellation: CancellationException) {
            FetcherResult.Error(cancellation.asFetchFailure())
        }

    /** Store 6 cancels the callers of a fetch that fails with a cancellation. Store 5 does not. */
    private suspend fun Throwable.asFetchFailure(): Throwable {
        if (this !is CancellationException) return this
        currentCoroutineContext().ensureActive()
        return Store5FetcherException(Store5FetcherResult.Error.Exception(this))
    }
}

internal fun Store5FetcherResult.Error.toStore5Response(
    origin: StoreReadResponseOrigin,
): StoreReadResponse.Error =
    when (this) {
        is Store5FetcherResult.Error.Exception -> StoreReadResponse.Error.Exception(error, origin)
        is Store5FetcherResult.Error.Message -> StoreReadResponse.Error.Message(message, origin)
        is Store5FetcherResult.Error.Custom<*> -> StoreReadResponse.Error.Custom(error, origin)
    }

private fun Store5FetcherResult.Error.describe(): String =
    when (this) {
        is Store5FetcherResult.Error.Exception -> "The Store 5 fetcher failed: $error"
        is Store5FetcherResult.Error.Message -> message
        is Store5FetcherResult.Error.Custom<*> -> "The Store 5 fetcher returned a custom error: $error"
    }

private fun Store5FetcherResult.Error.throwableOrNull(): Throwable? =
    when (this) {
        is Store5FetcherResult.Error.Exception -> error
        is Store5FetcherResult.Error.Message -> null
        is Store5FetcherResult.Error.Custom<*> -> error as? Throwable
    }
