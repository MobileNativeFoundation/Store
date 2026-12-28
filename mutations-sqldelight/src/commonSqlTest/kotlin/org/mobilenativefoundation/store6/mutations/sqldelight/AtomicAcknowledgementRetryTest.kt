@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.Query
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.mutations.MutationStore
import org.mobilenativefoundation.store6.mutations.sqldelight.SteppingDriver.Step
import org.mobilenativefoundation.store6.mutations.storage.MutationExecutionPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private fun String.changesItem(): Boolean =
    startsWith("INSERT OR REPLACE INTO item") || startsWith("DELETE FROM item")

/** A fetch saves its answer between a failed acknowledgement transaction and its retry. */
class AtomicAcknowledgementRetryTest {
    @Test
    fun transactionFails_retryKeepsTheNewerValue() =
        forEachAnswer { savedKey ->
            failTheJournalStep()

            fetched = "newer"
            assertEquals("newer", store.get(savedKey, Freshness.MustBeFresh))
            store.drain(true)

            assertFinished(savedKey, "newer")
            assertEquals(false, assertNotNull(database.status(savedKey)).durablyStale)
        }

    /** The store keeps the answer of a running fetch if a write inside the transaction throws. */
    @Test
    fun transactionFails_thenAnOlderFetchSavesItsAnswer_retrySavesTheAcceptedValue() =
        forEachAnswer(ServerAnswer.SAME_KEY, ServerAnswer.DELETED) { savedKey ->
            coroutineScope {
                val fetchReadTheServer = CompletableDeferred<Unit>()
                val answerArrives = CompletableDeferred<Unit>()
                beforeTheAnswer = {
                    fetchReadTheServer.complete(Unit)
                    answerArrives.await()
                }
                val read = async { runCatching { store.get(savedKey, Freshness.MustBeFresh) } }
                fetchReadTheServer.await()
                failTheJournalStep()
                answerArrives.complete(Unit)
                read.await()
                assertEquals("base", database.value(savedKey))
                beforeTheAnswer = {}
                store.drain(true)

                val accepted = "accepted-1".takeIf { answer != ServerAnswer.DELETED }
                assertFinished(savedKey, accepted)
            }
        }

    @Test
    fun commitThrowsAfterItSaved_retryKeepsTheNewerValue() =
        forEachAnswer { savedKey ->
            var thrown = false
            driver.addListener(
                "item",
                listener =
                    Query.Listener {
                        if (!thrown) {
                            thrown = true
                            throw IllegalStateException("listener failed")
                        }
                    },
            )
            runCatching { store.drain(true) }
            assertTrue(thrown)

            fetched = "newer"
            assertEquals("newer", store.get(savedKey, Freshness.MustBeFresh))
            store.drain(true)

            assertFinished(savedKey, "newer")
            // The journal proves that the accepted result was saved before the fetch.
            assertEquals(false, assertNotNull(database.status(savedKey)).durablyStale)
        }

    private fun forEachAnswer(
        vararg answers: ServerAnswer = ServerAnswer.entries.toTypedArray(),
        block: suspend Fixture.(savedKey: AckKey) -> Unit,
    ) =
        runTest(timeout = 25.seconds) {
            for (answer in answers) {
                val fixture = Fixture(answer)
                try {
                    fixture.store.get(WRITTEN_KEY, Freshness.MustBeFresh)
                    fixture.store.mutate(WRITTEN_KEY, fixture.mutators.set, "mine")
                    fixture.block(
                        if (answer == ServerAnswer.DIFFERENT_KEY) CANONICAL_KEY else WRITTEN_KEY,
                    )
                } catch (failure: Throwable) {
                    throw AssertionError("answer $answer: ${failure.message}", failure)
                } finally {
                    fixture.driver.onStep = {}
                    fixture.store.close()
                    fixture.driver.close()
                }
            }
        }

    private class Fixture(val answer: ServerAnswer) {
        val driver = SteppingDriver(freshJournalHarness().driver)
        val database = AckDatabase(driver)
        val server = AckServer(answer)
        val mutators = ackMutators()
        var fetched = "base"
        var beforeTheAnswer: suspend () -> Unit = {}
        val store: MutationStore<AckKey, String> =
            openAckStore(database, server, mutators, fetch = {
                val answer = fetched
                beforeTheAnswer()
                answer
            })

        suspend fun failTheJournalStep() {
            var resultWritten = false
            var failed = false
            driver.onStep = { step ->
                if (!failed && resultWritten && step is Step.Statement &&
                    step.sql.startsWith("UPDATE store6_mutation_execution")
                ) {
                    failed = true
                    throw IllegalStateException("disk full")
                }
                if (step is Step.StatementDone && step.sql.changesItem()) resultWritten = true
            }
            runCatching { store.drain(true) }
            assertTrue(failed)
            assertEquals(listOf(MutationExecutionPhase.ACKED), database.phases())
        }

        suspend fun assertFinished(
            savedKey: AckKey,
            expected: String?,
        ) {
            assertEquals(expected, database.value(savedKey))
            assertEquals(emptyList(), store.pending(WRITTEN_KEY))
            assertEquals(1, server.pushes)
        }
    }
}
