package org.mobilenativefoundation.store6.mutations.drain

import kotlin.time.Duration

/** The truthful result of one coordinator pass, derived from journal state after the pass. */
public sealed interface DrainPassOutcome {
    /**
     * No nonterminal intents remain, and the pass observed no retirement-checkpoint failure and was
     * not stopped by an expired [DrainPassProtection]. Dead letters may exist because they are terminal.
     */
    public class Cleared : DrainPassOutcome

    /** Work remains, and the coordinator attempted to schedule a follow-up. */
    public class Remaining(
        /** Count of nonterminal intents after the pass, or 0 when only checkpoint work remains. */
        public val pendingIntents: Int,

        /**
         * The follow-up delay the coordinator scheduled, or null when [DrainScheduler.schedule]
         * threw. In the failure case, a [DrainScheduleFailed] event reports the failure, and the
         * next enqueue, manual trigger, or launch pass can recover.
         */
        public val scheduledDelay: Duration?,
    ) : DrainPassOutcome

    /**
     * The registration name is unavailable, the coordinator is closed, or its store is closed and
     * reports `IllegalStateException("Store is closed.")`. This can be transient during app
     * startup when a scheduler activation fires before host registration completes.
     */
    public class Unavailable(
        public val storeName: String,
        public val reason: String,
    ) : DrainPassOutcome
}
