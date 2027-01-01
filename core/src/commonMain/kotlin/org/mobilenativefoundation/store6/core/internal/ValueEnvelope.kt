package org.mobilenativefoundation.store6.core.internal

import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Origin
import org.mobilenativefoundation.store6.core.StoreMeta
import org.mobilenativefoundation.store6.core.seam.SourceAdoption

/** An immutable resident value paired with the provenance needed for honest emissions. */
@OptIn(ExperimentalStoreApi::class)
internal data class ValueEnvelope<V : Any>(
    val value: V,
    val origin: Origin,

    /**
     * Freshness metadata recorded when this value was committed, or `null` when provenance is
     * unknown (an external source-of-truth row or a hydrated pre-existing row). Null meta is a
     * conservative posture: the value reports `isStale = true`, age zero, and never
     * satisfies demand without a revalidation (see the null-meta planning rule).
     */
    val meta: StoreMeta?,

    /** The key's stale epoch stamped when this envelope was produced. */
    val staleEpochAtCommit: Long,

    /** Ticket whose no-row 304 direct-send path exclusively owns this exact envelope identity. */
    val directRevalidationOwner: FetchTicket? = null,
    val sourceAdoption: SourceAdoption? = null,

    /**
     * True for a new row that the source reported while a fetched answer was saved, or after that save
     * failed. An answer is a value or a deletion.
     */
    val canBeRowOfFailedFetch: Boolean = false,
)
