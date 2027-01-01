@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations.drain

import kotlin.test.Test
import kotlin.test.assertEquals

/** An app handles an event that a later version of Store adds. */
class DrainAddedEventTest {
    @Test
    fun addedEvent_reachesTheElseBranch() {
        val event: DrainSchedulerEvent = AddedEvent()
        val description =
            when (event) {
                is DrainPassFailed -> "failed"
                is DrainPassCompleted -> "completed"
                else -> "other: ${event.storeName}"
            }

        assertEquals("other: users", description)
    }

    private class AddedEvent : DrainSchedulerEvent() {
        override val storeName: String = "users"
        override val occurredAtEpochMillis: Long = 1L
    }
}
