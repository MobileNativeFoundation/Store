package org.mobilenativefoundation.store6.core.seam

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreResult

/**
 * Retrieves remote values for a [StoreKey] without mutating Store state.
 *
 * Implementations must be cooperative with coroutine cancellation and must not write Store
 * residence, persistence, or bookkeeping directly. The engine supplies a non-null `etag` if and
 * only if it selected [FetchPlan.Conditional]; return [FetcherResult.NotModified] to confirm that
 * the resident value is still current.
 *
 * A [CancellationException] from [fetch] cancels every `get` call and `stream` collector that waits
 * for the fetch, even when the coroutine of that caller is still active. `get` and `collect` throw
 * the exception, and the stream emits no [StoreResult.Error]. A `withTimeout` timeout inside
 * [fetch] has this effect, because [TimeoutCancellationException] is a [CancellationException].
 * [FetcherResult.Error] with a [CancellationException] as its cause does too. This does not apply to
 * a `get` that joined the fetch after a clear had superseded it. That `get` fetches again. To report
 * a timeout as a fetch failure, catch [TimeoutCancellationException] and return
 * [FetcherResult.Error] with a different exception as its cause.
 *
 * @param K the key type accepted by the fetcher
 * @param V the non-null value type produced by the fetcher
 */
@ExperimentalStoreApi
@SubclassOptInRequired(DelicateStoreApi::class)
public interface Fetcher<K : StoreKey, V : Any> {
    /** Retrieves [key], conditionally against [etag] when one is supplied by the engine. */
    // docs:snippet:guides-fetchers-seam-signature
    public suspend fun fetch(
        key: K,
        etag: String?,
    ): FetcherResult<V>
    // docs:snippet:end
}
