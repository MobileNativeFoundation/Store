package org.mobilenativefoundation.store6.mutations.drain


/** Per-store scheduling policy. */
public class DrainPolicy(
    public val constraints: DrainConstraints = DrainConstraints(),
    public val backoff: DrainBackoff = DrainBackoff(),

    /**
     * When true, `watch` runs an immediate in-process pass on every journal enqueue. This
     * fast path does not persist a pre-pass safety activation. When false, `watch` only
     * schedules an activation with `Duration.ZERO` delay. Default true.
     */
    public val drainOnEnqueue: Boolean = true,
)
