@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations.sqldelight

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.mutations.storage.MutationClientRecord
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class SqlDelightJournalDispatcherTest {
    @Test
    fun transactionDoesNotTouchTheDriverOnTheCallerThreadByDefault() = runTest(timeout = 25.seconds) {
        val driver = ThreadRecordingDriver(freshJournalHarness().driver)
        val harness = JournalHarness(driver)
        try {
            val storage = harness.storage()
            driver.takeThreadIds()

            storage.transaction { it.insertClient(CLIENT) }

            val threadIds = driver.takeThreadIds()
            assertTrue(threadIds.isNotEmpty())
            assertFalse(currentTestThreadId() in threadIds)
        } finally {
            driver.close()
        }
    }

    @Test
    fun transactionRunsOnTheSuppliedDispatcher() = runTest(timeout = 25.seconds) {
        val driver = ThreadRecordingDriver(freshJournalHarness().driver)
        val harness = JournalHarness(driver)
        try {
            val dispatcher = ThreadRecordingDispatcher()
            val storage = harness.storage(dispatcher)
            assertEquals(emptyList(), dispatcher.threadIds)
            driver.takeThreadIds()

            storage.transaction { it.insertClient(CLIENT) }

            assertEquals(dispatcher.threadIds.single(), driver.takeThreadIds().single())
        } finally {
            driver.close()
        }
    }

    @Test
    fun callerCancelledDuringTransactionStillReceivesTheCommittedResult() =
        runTest(timeout = 25.seconds) {
            val harness = freshJournalHarness()
            try {
                val storage = harness.storage()
                var returned: String? = null
                val caller = Job()

                launch(caller) {
                    returned =
                        storage.transaction { transaction ->
                            transaction.insertClient(CLIENT)
                            caller.cancel()
                            "committed"
                        }
                }.join()

                assertTrue(caller.isCancelled)
                assertEquals("committed", returned)
                assertEquals(
                    listOf(CLIENT.clientId),
                    storage.transaction { it.clients() }.map { it.clientId },
                )
            } finally {
                harness.driver.close()
            }
        }

    @Test
    fun otherTransactionsProceedBeforeTheCallerIsResumed() = runTest(timeout = 25.seconds) {
        val harness = freshJournalHarness()
        val callerDispatcher = QueueingDispatcher()
        val transactionDispatcher = QueueingDispatcher()
        try {
            val storage = harness.storage(transactionDispatcher)
            // A detached job, so that a caller left waiting fails the test and does not hang it.
            val caller =
                launch(callerDispatcher + Job()) {
                    storage.transaction { it.insertClient(CLIENT) }
                }
            callerDispatcher.tasks.receive().run()
            transactionDispatcher.tasks.receive().run()
            // The transaction has settled, and its caller has not run again.
            val resumption = callerDispatcher.tasks.receive()

            assertEquals(1, harness.storage().transaction { it.clients() }.size)

            assertTrue(caller.isActive)
            resumption.run()
            caller.join()
        } finally {
            harness.driver.close()
        }
    }

    @Test
    fun rejectedDispatchReleasesTheDriver() = runTest(timeout = 25.seconds) {
        val harness = freshJournalHarness()
        try {
            val rejecting =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ): Unit = throw IllegalStateException("dispatcher closed")
                }

            assertFails { harness.storage(rejecting).transaction { it.insertClient(CLIENT) } }

            assertEquals(0, harness.storage().transaction { it.clients() }.size)
        } finally {
            harness.driver.close()
        }
    }

    @Test
    fun transactionRethrowsTheSameFailureInstanceAcrossTheDispatch() = runTest(timeout = 25.seconds) {
        val harness = freshJournalHarness()
        try {
            // Coroutine stack trace recovery can copy this type because it has a message constructor.
            val failure = IllegalStateException("callback failed")

            val caught =
                assertFailsWith<IllegalStateException> {
                    harness.storage().transaction<Unit> { throw failure }
                }

            assertSame(failure, caught)
        } finally {
            harness.driver.close()
        }
    }

    /** Runs work on [Dispatchers.Default] and records the thread of each dispatched task. */
    private class ThreadRecordingDispatcher : CoroutineDispatcher() {
        val threadIds: MutableList<Long> = mutableListOf()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            Dispatchers.Default.dispatch(
                context,
                Runnable {
                    threadIds += currentTestThreadId()
                    block.run()
                },
            )
        }
    }

    /** Holds each dispatched task until the test runs it. */
    private class QueueingDispatcher : CoroutineDispatcher() {
        val tasks: Channel<Runnable> = Channel(Channel.UNLIMITED)

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.trySend(block)
        }
    }

    private companion object {
        val CLIENT = MutationClientRecord(1, "client", 0, 0, 0, 1)
    }
}
