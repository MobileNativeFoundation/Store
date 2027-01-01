package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.mobilenativefoundation.store6.core.StoreMeta

/**
 * Read-only, in-process advisory mutation telemetry.
 *
 * Delivery is best-effort: replay `0`, extra buffer capacity `64`, oldest dropped on overflow,
 * emitted with non-blocking `tryEmit` only. Events may drop under pressure, a new collector
 * receives no history, and restart replays no completed events. This flow is never a drain,
 * acknowledgement, retry, or settlement protocol; durable truth remains `pending`,
 * `pendingWrites`, `deadLetters`, and the journal. No event carries a raw `Throwable` or
 * `StoreError`.
 *
 * Only the library creates events. A minor release can add event types, so a `when` over an event
 * needs an `else` branch.
 */
public abstract class MutationEvent internal constructor() {
    /** The observation time in Unix epoch milliseconds. */
    public abstract val occurredAtEpochMillis: Long
}

/**
 * An advisory event scoped to one mutation intent.
 *
 * [identity] is the normalized terminal pair stored when enqueue commits until an attempt
 * exists, then the immutable push identity for that generation. An acknowledgement that
 * introduces a canonical target does not rewrite an already-sent generation's event identity.
 *
 * A minor release can add event types, so a `when` over an event needs an `else` branch.
 */
public abstract class MutationIntentEvent internal constructor() : MutationEvent() {
    /** The opaque public id assigned at enqueue. */
    public abstract val mutationId: String

    /** The effective durable identity pair for this event's generation. */
    public abstract val identity: MutationKeyIdentity
}

/** One intent durably entered the journal. */
public class MutationEnqueued internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The durable per-client sequence allocated at enqueue. */
    public val clientSequence: Long,

    /** The registered mutator storage identity. */
    public val mutatorId: String,
) : MutationIntentEvent()

/**
 * One transport invocation began. `attempt` is the one-based transport invocation ordinal,
 * attempted after the `INFLIGHT` transition becomes durable but before transport.
 */
public class MutationAttempted internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The semantic generation being transmitted. */
    public val generation: Int,

    /** The one-based transport invocation ordinal for `generation`. */
    public val attempt: Int,
) : MutationIntentEvent()

/** The backend reported a precondition conflict for one generation. */
public class MutationConflictObserved internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The conflicted generation. */
    public val generation: Int,

    /** The server-reported metadata receipt, when one exists. */
    public val serverMeta: StoreMeta?,
) : MutationIntentEvent()

/** A successful acknowledgement became durable. */
public class MutationAcknowledged internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The acknowledged generation. */
    public val generation: Int,

    /** The authoritative presence the backend confirmed. */
    public val presence: MutationPresenceState,
) : MutationIntentEvent()

/**
 * A durable acknowledgement was adopted into the Store.
 *
 * The store keeps the result of a fetch that started after the acknowledgement arrived, if it was
 * saved first. [presence] always describes the acknowledgement.
 */
public class MutationAdopted internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The adopted generation. */
    public val generation: Int,

    /** The adopted authoritative presence. */
    public val presence: MutationPresenceState,
) : MutationIntentEvent()

/** One durable invalidation effect reached its terminal `APPLIED` disposition. */
public class MutationEffectApplied internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The generation whose effect completed. */
    public val generation: Int,

    /** The stable normalized index of the completed effect record. */
    public val effectIndex: Int,
) : MutationIntentEvent()

/** One durable invalidation effect was terminally `SKIPPED` by conflict server-wins. */
public class MutationEffectSkipped internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The generation whose effect was skipped. */
    public val generation: Int,

    /** The stable normalized index of the skipped effect record. */
    public val effectIndex: Int,
) : MutationIntentEvent()

/** An active retryable failure that did not park. */
public class MutationFailed internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The generation current when the failure was recorded. */
    public val generation: Int,

    /** The public active state retained by the failure. */
    public val state: MutationPendingState,

    /** The normalized failure evidence. */
    public val failure: MutationFailure,
) : MutationIntentEvent()

/** One intent durably parked and left the executable FIFO. */
public class MutationParked internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The generation current when the intent parked; 0 before first preparation. */
    public val generation: Int,

    /** The normalized terminal parked reason. */
    public val failure: MutationFailure,
) : MutationIntentEvent()

/** One dead letter was durably removed, either discarded or replaced by a new intent. */
public class MutationDiscarded internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The generation current when the intent parked, or 0 before first preparation. */
    public val generation: Int,

    /** The public id of the intent that replaced this one, or null if it was discarded. */
    public val requeuedAs: String?,
) : MutationIntentEvent()

/** One intent durably retired and the contiguous local high-water advanced. */
public class MutationRetired internal constructor(
    public override val mutationId: String,
    public override val identity: MutationKeyIdentity,
    public override val occurredAtEpochMillis: Long,

    /** The retired generation. */
    public val generation: Int,

    /** The contiguous locally retired prefix after this retirement. */
    public val retiredThroughSequence: Long,
) : MutationIntentEvent()

/**
 * A validated and persisted retirement-checkpoint receipt. Client-scoped: checkpoint
 * events intentionally do not fabricate a mutation id, key identity, or generation after all
 * mutations have retired.
 */
public class MutationCheckpointConfirmed internal constructor(
    public override val occurredAtEpochMillis: Long,

    /** The stable installation/journal identity whose prefix was confirmed. */
    public val clientId: String,

    /** The prefix offered by the checkpoint request. */
    public val requestedThroughSequence: Long,

    /** The persisted server-confirmed prefix. */
    public val confirmedThroughSequence: Long,
) : MutationEvent()

/**
 * A non-cancellation checkpoint transport, protocol, or persistence failure. Client-scoped
 * and ephemeral: it creates no intent-owned failure row and invents no retired mutation
 * identity.
 */
public class MutationCheckpointFailed internal constructor(
    public override val occurredAtEpochMillis: Long,

    /** The stable installation/journal identity whose checkpoint failed. */
    public val clientId: String,

    /** The prefix offered by the failed checkpoint request. */
    public val requestedThroughSequence: Long,

    /** The normalized ephemeral failure carrier. */
    public val failure: MutationFailure,
) : MutationEvent()

/**
 * The internal advisory event bus backing `MutationStore.events`.
 *
 * A `MutableSharedFlow` configured with [BufferOverflow] carries the events. Emission is
 * [tryEmit]-only, so lifecycle work can never block or suspend on telemetry: replay `0`, extra
 * buffer capacity `64`, and [BufferOverflow.DROP_OLDEST] make every emission complete immediately,
 * dropping the oldest buffered event under pressure. Dropping an event never changes state; within
 * one accepted-state handoff, lifecycle events are attempted only after the corresponding state
 * becomes observable.
 */
internal class MutationEventBus {
    private val sink =
        MutableSharedFlow<MutationEvent>(
            replay = 0,
            extraBufferCapacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    /** The read-only advisory view republished by the facade. */
    internal val events: SharedFlow<MutationEvent> = sink.asSharedFlow()

    /** Non-blocking advisory emission; always completes immediately under DROP_OLDEST. */
    internal fun tryEmit(event: MutationEvent): Boolean = sink.tryEmit(event)
}
