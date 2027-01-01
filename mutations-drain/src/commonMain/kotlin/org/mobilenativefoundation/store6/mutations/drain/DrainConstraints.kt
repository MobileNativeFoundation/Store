package org.mobilenativefoundation.store6.mutations.drain


/** OS execution constraints for a scheduled drain activation. */
public class DrainConstraints(
    /** Require network connectivity before an activation runs. Default true. */
    public val requiresNetwork: Boolean = true,

    /** Require external power before an activation runs. Default false. */
    public val requiresCharging: Boolean = false,
)
