package org.mobilenativefoundation.store6.mutations.drain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store6.mutations.drain.internal.networkAvailability
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class NetworkAvailabilityTest {
    @Test
    fun pathMonitor_reportsTheCurrentStateToEachCollector() = runTest {
        // Default uses real time. The path monitor doesn't observe the test scheduler.
        withContext(Dispatchers.Default) {
            repeat(2) {
                withTimeout(10.seconds) { networkAvailability().first() }
            }
        }
    }
}
