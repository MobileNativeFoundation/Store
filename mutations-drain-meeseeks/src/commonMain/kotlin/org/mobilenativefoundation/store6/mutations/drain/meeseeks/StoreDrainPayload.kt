package org.mobilenativefoundation.store6.mutations.drain.meeseeks

import dev.mattramotar.meeseeks.runtime.TaskPayload
import kotlinx.serialization.Serializable

/**
 * Serialized activation payload containing the coordinator registration name. Only
 * [MeeseeksDrainScheduler] creates it. Apps use the type in `register<StoreDrainPayload>`.
 */
@Serializable
public class StoreDrainPayload internal constructor(
    public val storeName: String,
) : TaskPayload
