package org.mobilenativefoundation.store6.mutations.drain


/**
 * An advisory scheduler lifecycle event scoped to a coordinator registration name.
 *
 * Only the library creates events. A minor release can add event types, so a `when` over an event
 * needs an `else` branch.
 */
public abstract class DrainSchedulerEvent internal constructor() {
    /** The coordinator registration name. */
    public abstract val storeName: String

    /** The observation time in Unix epoch milliseconds. */
    public abstract val occurredAtEpochMillis: Long
}

/** A future activation was scheduled. */
public class DrainActivationScheduled internal constructor(
    public override val storeName: String,
    public override val occurredAtEpochMillis: Long,

    /** The requested delay in milliseconds. */
    public val delayMillis: Long,
) : DrainSchedulerEvent()

/** A drain activation started its pass. */
public class DrainActivationStarted internal constructor(
    public override val storeName: String,
    public override val occurredAtEpochMillis: Long,
) : DrainSchedulerEvent()

/** A drain pass completed and reported the remaining journal counts. */
public class DrainPassCompleted internal constructor(
    public override val storeName: String,
    public override val occurredAtEpochMillis: Long,

    /** The number of nonterminal intents after the pass. */
    public val pendingIntents: Int,

    /** The number of terminal dead letters after the pass. */
    public val deadLetters: Int,
) : DrainSchedulerEvent()

/**
 * The pass itself failed because draining threw, its [DrainPassProtection] expired, or its store was
 * closed or unregistered.
 */
public class DrainPassFailed internal constructor(
    public override val storeName: String,
    public override val occurredAtEpochMillis: Long,

    /** The failure message. */
    public val message: String,
) : DrainSchedulerEvent()

/** [DrainScheduler.schedule] threw, so no pending activation is tracked for the store. */
public class DrainScheduleFailed internal constructor(
    public override val storeName: String,
    public override val occurredAtEpochMillis: Long,

    /** The failure message. */
    public val message: String,
) : DrainSchedulerEvent()

/**
 * A tracked, still-pending request was cancelled when a registration was removed or a cleared pass
 * cancelled its safety activation. Replacing a request and a `CancellationException` inside a pass
 * do not emit this event.
 */
public class DrainActivationCancelled internal constructor(
    public override val storeName: String,
    public override val occurredAtEpochMillis: Long,
) : DrainSchedulerEvent()
