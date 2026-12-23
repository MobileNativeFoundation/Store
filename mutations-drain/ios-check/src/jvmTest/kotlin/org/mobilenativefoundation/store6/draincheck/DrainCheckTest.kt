@file:OptIn(ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.draincheck

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi

class DrainCheckTest {
    @Volatile private var online = true
    private lateinit var scope: CoroutineScope

    private fun check(test: suspend (DrainCheck) -> Unit) =
        runBlocking {
            scope = CoroutineScope(Dispatchers.Default + Job())
            val check =
                DrainCheck(
                    scope = scope,
                    now = System::currentTimeMillis,
                    formatTime = Long::toString,
                    sendRequest = { check(online) { "offline" } },
                    protection = null,
                    tickMillis = 100,
                )
            try {
                withTimeout(20.seconds) { test(check) }
            } finally {
                scope.cancel()
            }
        }

    private suspend fun DrainCheck.result(kind: CheckKind): CheckResult =
        state.first { it.results[kind] != null && it.results[kind] != CheckResult.Running }
            .results
            .getValue(kind)

    @Test
    fun reconnect_passesWhenAFailedWriteDrainsInTheForeground() =
        check { check ->
            online = false
            check.start(CheckKind.RECONNECT)
            check.state.first { state -> state.log.any { "failed" in it } }
            online = true
            check.store.drain(overrideBackoff = true)
            assertEquals(CheckResult.Passed, check.result(CheckKind.RECONNECT))
        }

    @Test
    fun reconnect_doesNotPassWhenThePhoneWasOnline() =
        check { check ->
            check.start(CheckKind.RECONNECT)
            assertIs<CheckResult.Failed>(check.result(CheckKind.RECONNECT))
        }

    @Test
    fun reconnect_passesWhenTheFirstRequestAfterTheReconnectFails() =
        check { check ->
            online = false
            check.start(CheckKind.RECONNECT)
            check.state.first { state -> state.log.any { "failed" in it } }
            val drain = scope.launch { check.store.drain(overrideBackoff = true) }
            check.state.first { state -> state.log.any { "trying again" in it } }
            online = true
            drain.join()
            assertEquals(CheckResult.Passed, check.result(CheckKind.RECONNECT))
        }

    @Test
    fun several_passesWhenOneReconnectPassSendsEveryWrite() =
        check { check ->
            queueThreeWritesOffline(check)
            delay(1_500) // reconcile() respects the first retry backoff, unlike a reconnect pass.
            check.coordinator.reconcile()
            assertEquals(CheckResult.Passed, check.result(CheckKind.SEVERAL))
        }

    @Test
    fun several_doesNotPassWhenOnlyOneWriteIsSent() =
        check { check ->
            queueThreeWritesOffline(check)
            check.store.drain(overrideBackoff = true)
            check.onPassCompleted()
            assertIs<CheckResult.Failed>(check.result(CheckKind.SEVERAL))
        }

    @Test
    fun several_doesNotPassWhenASecondPassSendsTheOtherWrites() =
        check { check ->
            queueThreeWritesOffline(check)
            check.store.drain(overrideBackoff = true)
            check.onPassCompleted()
            check.store.drain(overrideBackoff = true)
            check.onPassCompleted()
            assertIs<CheckResult.Failed>(check.result(CheckKind.SEVERAL))
        }

    private suspend fun queueThreeWritesOffline(check: DrainCheck) {
        online = false
        check.start(CheckKind.SEVERAL)
        check.state.first { state -> state.log.any { "failed" in it } }
        while (check.store.pendingWrites().size < 3) delay(10)
        online = true
    }

    @Test
    fun background_passesWhenThePushRunsInTheBackground() =
        check { check ->
            check.start(CheckKind.BACKGROUND)
            check.onEnterBackground()
            assertEquals(CheckResult.Passed, check.result(CheckKind.BACKGROUND))
        }

    @Test
    fun background_doesNotPassWhenTheAppStaysOpen() =
        check { check ->
            check.start(CheckKind.BACKGROUND)
            assertIs<CheckResult.Failed>(check.result(CheckKind.BACKGROUND))
        }
}
