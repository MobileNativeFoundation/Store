package org.mobilenativefoundation.store6.core.internal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/** Describes whether a key currently owns a fetch operation. */
internal sealed interface FetchSlot {
    /** No fetch is active for the key. */
    data object Idle : FetchSlot

    /** A fetch is active and represented by [ticket]. */
    class InFlight(
        val ticket: FetchTicket,

        /** The key's clear epoch when this fetch launched; a later clear supersedes the commit. */
        val clearEpochAtLaunch: Long,

        /** Whether a later write was or can have been saved, so that the answer can be older. */
        val overtaken: Boolean = false,
    ) : FetchSlot
}

/**
 * Identifies one fetch attempt and exposes its one-shot completion to all waiters.
 *
 * [outcome] reaches a terminal state either when the owning coroutine publishes its result or
 * when the parent engine begins cancellation.
 */
@OptIn(ExperimentalStoreApi::class)
internal class FetchTicket(
    val outcome: CompletableDeferred<FetchOutcome>,

    /** Residence revision whose demand this ticket reserved, including an absent revision. */
    val requestRevision: Long = 0L,

    /** Residence revision used as the baseline for a NotModified response, when one existed. */
    val residenceRevisionAtLaunch: Long? = null,

    /** Exact resident envelope captured with the nullable NotModified baseline. */
    val residenceEnvelopeAtLaunch: Any? = null,

    /** Stale epoch used to plan this ticket's pre-fetch baseline. */
    val staleEpochAtLaunch: Long = 0L,

    /** Wall-clock instant used to plan this ticket's pre-fetch baseline. */
    val nowEpochMillisAtLaunch: Long = 0L,

    /** Durable bookkeeping posture used to plan this ticket's pre-fetch baseline. */
    val statusAtLaunch: KeyStatus? = null,

    /** Bulk clear versions current at launch; null for a synthetic ticket that never fetches. */
    val clearVersionsAtLaunch: Pair<Any?, Any>? = null,

    /** Invalidation count at launch; a later invalidation keeps this fetch's result stale. */
    val invalidationEpochAtLaunch: Long = 0L,

    /** Freshness versions at launch; null for a synthetic ticket that never fetches. */
    freshnessVersionsAtLaunch: Pair<Any?, Any>? = null,

    /** Number of the last [ValueSave] that began before this fetch launched. */
    val lastSaveAtLaunch: Long = 0L,
) {
    /**
     * KMP-safe early classification published with slot settlement, before ordered outcome tails.
     * Reader delivery uses it to preserve ticket ownership and wake a durable causal commit row;
     * [outcome] remains authoritative.
     */
    val disposition = MutableStateFlow<FetchDisposition>(FetchDisposition.InFlight)

    private val coveredVersions = MutableStateFlow(freshnessVersionsAtLaunch)

    /**
     * Freshness versions that this fetch's answer covers. A namespace or global invalidation that
     * changes the current versions keeps the answer stale.
     */
    val coveredFreshnessVersions: Pair<Any?, Any>?
        get() = coveredVersions.value

    /**
     * Lets the answer cover a namespace or global invalidation that its own fetcher made. If
     * another caller's invalidation came before it, [before] does not match and the answer stays
     * stale. A coroutine that outlives the fetch cannot change what a saved answer covers.
     */
    fun coverOwnInvalidation(
        before: Pair<Any?, Any>,
        after: Pair<Any?, Any>,
    ) {
        if (disposition.value == FetchDisposition.InFlight) {
            coveredVersions.compareAndSet(before, after)
        }
    }
}

/** Marks the coroutine that runs the fetcher for [ticket], whose key is in [namespace]. */
internal class RunningFetch(
    val ticket: FetchTicket,
    val namespace: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RunningFetch>
}

/** Slot-settled ticket identity visible before persistence/bookkeeping tails complete. */
internal sealed interface FetchDisposition {
    data object InFlight : FetchDisposition

    class Committing(
        val attribution: AttributionTag,
        /** Completed-write sequence visible before this write returned from persistence. */
        val successfulWriteSequenceAtStart: Long,
    ) : FetchDisposition

    class Committed(
        val successfulWriteSequence: Long,
        val attribution: AttributionTag,
        /** Reader generation whose raw observations were closed by this commit. */
        val rawReaderGen: Long,
        /** Latest raw observation ordered before the durable commit boundary. */
        val rawCommitCutoff: Long,
        /** Exact pre-return raw observation authorized after convergence, when one exists. */
        val authoritativeRawSequence: Long?,
    ) : FetchDisposition

    class Revalidated(
        val envelope: Any,
        /** True when an invalidation arrived after launch and before this revalidation committed. */
        val keptInvalidationAtCommit: Boolean,
    ) : FetchDisposition

    data object Deleted : FetchDisposition

    data object Failed : FetchDisposition

    data object Cancelled : FetchDisposition

    /**
     * A write inside a joint transaction threw. A reader row that matches the write can be the
     * current row, because this write or an earlier attempt committed and threw afterwards. It can
     * also be older than a newer commit. The engine drops the row and queries the source again.
     */
    data object JointWriteFailed : FetchDisposition

    data object ObsoleteRevalidation : FetchDisposition

    data object Overtaken : FetchDisposition

    data object Superseded : FetchDisposition
}

/** The terminal result of a fetch attempt. */
internal sealed interface FetchOutcome {
    /** The fetched value was committed before the outcome became observable. */
    class Committed(
        val value: Any,
        /** Successful SoT-write sequence that became current before this outcome was published. */
        val successfulWriteSequence: Long,
        /** Exact tag stamped for this commit, used to classify observations made during write. */
        val attribution: AttributionTag,
        /** Reader generation whose raw observations were closed by this commit. */
        val rawReaderGen: Long,
        /** Latest raw observation ordered before the durable commit boundary. */
        val rawCommitCutoff: Long,
        /** Exact pre-return raw observation authorized after convergence, when one exists. */
        val authoritativeRawSequence: Long?,
    ) : FetchOutcome

    /** The fetch failed with [exception] at [atEpochMillis]. */
    class Failed(
        val exception: StoreException,
        val atEpochMillis: Long,
        val bookkeepingRecorded: Boolean = false,
    ) : FetchOutcome

    /** The fetch succeeded but a clear advanced the clear epoch after launch; the value was discarded. */
    data object Superseded : FetchOutcome

    /** The fetcher reported not-modified; resident metadata was refreshed in place. */
    class Revalidated(
        val residenceRevision: Long,
        /** Exact refreshed envelope; same-value reader replays preserve this identity. */
        val envelope: Any,
        /** Elapsed time since the value's previous commit, measured at revalidation. */
        val age: Duration,
        /** True when an invalidation arrived after launch and before this revalidation committed. */
        val keptInvalidationAtCommit: Boolean = false,
    ) : FetchOutcome

    /** A NotModified baseline changed before commit and must be planned again. */
    data object ObsoleteRevalidation : FetchOutcome

    /**
     * A later write was or can have been saved before the fetch ended. The answer can be older than
     * the write, so it was dropped.
     */
    data object Overtaken : FetchOutcome

    /**
     * The fetcher reported server-side deletion; [residenceRevision] names exact absence.
     * [invalidationKept] is true when an invalidation arrived after the fetch launched, so open
     * demand needs one more fetch instead of treating the absence as settled.
     */
    class Deleted(
        val residenceRevision: Long,
        val invalidationKept: Boolean = false,
    ) : FetchOutcome
}
