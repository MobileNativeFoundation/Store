package org.mobilenativefoundation.store6.core.seam

import kotlinx.coroutines.flow.Flow
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreKey

/**
 * Projects confirmed stream residence through one engine-owned writer per key.
 *
 * [apply] receives the latest confirmed value, or `null` when there is none. Returning that
 * same value by equality preserves its envelope, origin, age, staleness, and refresh state.
 * Returning a different non-null value emits it from the overlay with zero age and without
 * staleness; its `refreshing` flag is computed as for a confirmed value. Returning `null` exposes
 * the normal absent/loading transition. Consequently a
 * non-null result over a null base is an optimistic create, while a null result over a non-null
 * base is an optimistic delete. `Store.get` is intentionally not projected.
 *
 * | Confirmed base | [apply] result | Stream projection |
 * |---|---|---|
 * | non-null | equal value | pass through the confirmed envelope and its metadata |
 * | non-null | different non-null value | overlay data |
 * | non-null | `null` | absence (optimistic delete) |
 * | `null` | non-null value | overlay data (optimistic create) |
 * | `null` | `null` | confirmed absence |
 *
 * The key's single writer invokes [apply] once for each trigger it handles, independent of
 * collector count. The writer starts when the Store creates its state for the key, which happens
 * again after an idle key is evicted. It handles a trigger when it starts, when the engine accepts
 * a confirmed value, a confirmed absence, or a metadata refresh, and when [changes] emits a
 * matching key. An accepted value or absence is a trigger even when it equals the current one.
 * Confirmed changes that arrive close together can share one trigger.
 *
 * Each call receives the confirmed value that is current when the writer handles the trigger, so
 * [apply] can receive the same value more than once and can miss a value that was replaced. The
 * call at the start can receive `null` before the Store has read the source, so `null` does not
 * always mean confirmed absence.
 *
 * [apply] must be pure, non-blocking, and no-throw, and must not call back into the Store. It runs
 * outside Store locks. [changes] is filtered by canonical key identity; it may complete normally,
 * but it must not fail. The writer subscribes to it before the first [apply] call, so collecting
 * it must not block. The producer must update the state that [apply] reads before it emits a key,
 * because the writer can miss a key emitted before that subscription. The mutations extension is
 * the intended producer of change signals after its confirmed-commit-then-retire ordering.
 *
 * A defensive violation by [apply] or [changes], including a self-originated cancellation while
 * the engine remains active, terminalizes projection for that key. Every current or future
 * projected stream then fails with a deterministic internal exception retaining the cause; the
 * engine never silently falls back to an unprojected value.
 */
// docs:snippet:guides-extending-overlay-seam
@ExperimentalStoreApi
@SubclassOptInRequired(DelicateStoreApi::class)
public interface Overlay<K : StoreKey, V : Any> {
    /** Computes the current projected value for [key] from confirmed [base] or absence. */
    public fun apply(
        key: K,
        base: V?,
    ): V?

    /**
     * Projects [base] with optional proof that its observation includes one source adoption.
     *
     * A non-null [adoption] identifies an exact committed source observation, including its
     * metadata-only successors. Null supplies no adoption proof. The default delegates to [apply]
     * without inspecting identity. Implementations must satisfy the same purity and failure
     * contract as the two-argument overload.
     */
    public fun apply(
        key: K,
        base: V?,
        adoption: SourceAdoption?,
    ): V? = apply(key, base)

    /** Signals keys whose projection inputs changed without changing confirmed residence. */
    public val changes: Flow<StoreKey>
}
// docs:snippet:end
