package org.mobilenativefoundation.store6.mutations.drain

import kotlin.time.Duration

/** One request for one future constraint-gated activation. */
public class DrainRequest(
    /** The coordinator registration name, stable across process restarts. */
    public val storeName: String,

    public val constraints: DrainConstraints,

    /** Earliest execution delay from now. [Duration.ZERO] means as soon as constraints hold. */
    public val earliestDelay: Duration,
)
