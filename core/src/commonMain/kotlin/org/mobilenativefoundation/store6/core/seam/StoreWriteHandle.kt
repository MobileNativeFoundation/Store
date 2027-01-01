package org.mobilenativefoundation.store6.core.seam

import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey

/**
 * Engine-backed acknowledgement path for committing and refreshing source-of-truth values.
 *
 * [apply], [applyAcknowledgement], and [commitAcknowledgement] save what the server already
 * accepted. A fetch that is in flight when one of them is called can have read the server earlier.
 * Once the value is saved, the engine therefore drops the answer of that fetch. It also drops the
 * answer if the call throws and can have saved the value. A read or stream that still needs a
 * fetched value then fetches again.
 *
 * A fetcher can call one of them to save a value for the key that it fetches. The engine keeps its
 * answer if the call runs in the fetcher's own coroutine or a child of it, and the fetcher then
 * returns a value. That value must not be older than the saved one. Otherwise, for example after
 * "not modified" or a deletion through [commitAcknowledgement], the answer can be dropped, and
 * streams can fetch again without end.
 *
 * @param K the key type accepted by the owning Store
 * @param V the non-null value type committed by the owning Store
 */
@ExperimentalStoreApi
@SubclassOptInRequired(DelicateStoreApi::class)
public interface StoreWriteHandle<K : StoreKey, V : Any> {
    /**
     * Commits [value] to the source of truth for [key] under the engine write lock.
     *
     * This acknowledgement path publishes synthetic-ticket attribution from committing through
     * committed so streams observe `Data(origin = SOT)`. It never fetches or calls the network and
     * does not record bookkeeping success. Use [applyAcknowledgement] to commit an acknowledged
     * value together with its metadata.
     *
     * Cancellation propagates after the synthetic owner state is terminalized. Other persistence
     * failures throw [StoreException] carrying [StoreError.Persistence] and retain the original
     * cause. The store then reads the source of truth again. If the source saved the row anyway,
     * open streams show it. Otherwise the resident value and its metadata stay unchanged.
     */
    public suspend fun apply(
        key: K,
        value: V,
    )

    /**
     * Captures opaque freshness evidence before sending a request that can acknowledge [key].
     *
     * The engine returns evidence for its current key residency. The default returns `null`,
     * which supplies no freshness authority. Capture new evidence only for a new logical request.
     * Retransmissions of the same logical request and adoption retries retain the original evidence.
     */
    public suspend fun captureFreshness(key: K): FreshnessEvidence? = null

    /**
     * Adopts [value] and its [etag] under one engine commit fence.
     *
     * Current [freshnessEvidence] permits recording success and clearing earlier stale marks.
     * Missing or expired evidence first marks the key durably stale, then writes the value without
     * recording success. A failed stale mark aborts before writing. If marking succeeds and the
     * write fails, the previous value remains durably stale. Ordinary persistence failures throw
     * [StoreException] with [StoreError.Persistence]; cancellation remains transparent.
     *
     * The engine attaches [adoption] only to observations proven to include this source commit.
     * The default implementation conservatively marks stale and calls [apply]; it never confirms
     * freshness or supplies adoption observation identity. Implementations that supply these
     * stronger guarantees must override this method.
     */
    public suspend fun applyAcknowledgement(
        key: K,
        value: V,
        etag: String?,
        freshnessEvidence: FreshnessEvidence? = null,
        adoption: SourceAdoption? = null,
    ) {
        markStale(key)
        apply(key, value)
    }

    /**
     * Commits an acknowledged [value], its metadata, and [transaction] in one transaction of the
     * source of truth, in that order. A null [value] is a deletion that the server confirmed.
     *
     * The source of truth and the bookkeeper must report the same transaction owner. Otherwise this
     * throws [IllegalStateException] before it writes. Among the implementations that ship with
     * Store, only the SQLDelight adapters report one, and only two adapters on the same driver
     * report the same one.
     *
     * [freshnessEvidence] and [adoption] have the meaning that [applyAcknowledgement] gives them. If
     * the evidence is missing or expired, the durable stale mark commits before this transaction,
     * and the transaction records no success. A deletion ignores both.
     *
     * If the transaction rolls back, no value, metadata, or [transaction] write is saved. A failure
     * from [AcknowledgementTransaction.write] propagates as that function describes. Other ordinary
     * persistence failures throw [StoreException] with [StoreError.Persistence]. Cancellation
     * remains transparent. If the caller is cancelled during the transaction, the transaction still
     * saves everything or nothing.
     *
     * This can also throw after the commit, for example because a query listener of the app threw.
     * No [KeyEvents] report the change then. Open streams, and reads while a stream is open, show the
     * saved value once the source's reader delivers it. Other reads load it from the source.
     *
     * The default implementation throws [UnsupportedOperationException].
     */
    public suspend fun commitAcknowledgement(
        key: K,
        value: V?,
        etag: String?,
        freshnessEvidence: FreshnessEvidence?,
        adoption: SourceAdoption?,
        transaction: AcknowledgementTransaction,
    ): Unit =
        throw UnsupportedOperationException(
            "This StoreWriteHandle does not implement commitAcknowledgement.",
        )

    /**
     * Marks [key] durably stale with semantics identical to `Store.invalidate(key)`.
     *
     * Active streams are signaled to refetch, and the engine produces both
     * [KeyEvents.Invalidated] and the configured invalidation telemetry callback.
     */
    public suspend fun markStale(key: K)

    /**
     * Confirms the resident value for [key] as fresh without fetching.
     *
     * When residence exists, this records bookkeeping success, clears durable staleness like a
     * `304 Not Modified`, and refreshes resident metadata and its commit epoch. Active streams may
     * observe one data re-emission with refreshed flags. With no resident value this does nothing.
     * This call alone is not an observation mechanism. It does not bind freshness to an earlier
     * writer or request. Acknowledgement callers use [applyAcknowledgement] with evidence captured
     * before sending their request.
     */
    public suspend fun confirmFresh(
        key: K,
        etag: String?,
    )
}
