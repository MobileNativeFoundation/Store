@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import app.cash.turbine.test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.StoreTelemetry
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The server accepted a write, but the drain could not save the result or the journal step that
 * follows. The next drain of the same store finishes the write.
 */
class MutationAdoptionRetryTest {
    private enum class Answer { VALUE, REDIRECTED_VALUE, DELETION }

    @Test
    fun journalStepFails_thenAFetchSavesANewerValue_retryKeepsIt() =
        forEachAnswer { answer ->
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            journal.armFailTransaction(JournalFailPointBoundary.ADOPTION_ADVANCE)
            drainFails()
            assertEquals(if (answer == Answer.DELETION) null else "accepted", saved())

            fetched = "newer"
            assertEquals("newer", store.get(savedKey, Freshness.MustBeFresh))
            store.drain(key)

            assertFinished("newer")
            // The result was saved once, so nothing makes the newer value doubtful.
            assertEquals(false, assertNotNull(bookkeeper.status(savedKey)).durablyStale)
        }

    @Test
    fun saveFails_thenAFetchSavesANewerValue_retryKeepsIt() =
        forEachAnswer {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()

            fetched = "newer"
            assertEquals("newer", store.get(savedKey, Freshness.MustBeFresh))
            store.drain(key)

            assertFinished("newer")
            assertEquals(false, assertNotNull(bookkeeper.status(savedKey)).durablyStale)
        }

    @Test
    fun appRestartsBeforeTheSave_thenAFetchSavesANewerValue_nextDrainKeepsIt() =
        forEachAnswer {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()
            restart()

            fetched = "newer"
            assertEquals("newer", store.get(savedKey, Freshness.MustBeFresh))
            store.drain(key)

            assertFinished("newer")
            assertEquals(false, assertNotNull(bookkeeper.status(savedKey)).durablyStale)
        }

    @Test
    fun appRestartsBeforeTheSave_nothingIsFetched_nextDrainSavesTheResult() =
        forEachAnswer { answer ->
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()
            restart()
            store.drain(key)

            assertFinished(if (answer == Answer.DELETION) null else "accepted")
        }

    @Test
    fun drainIsCancelledBeforeTheSave_retryKeepsANewerValue() =
        forEachAnswer {
            store.mutate(key, set, "mine")
            source.cancelBeforeSave = true
            assertFailsWith<CancellationException> { store.drain(key) }

            fetched = "newer"
            store.get(savedKey, Freshness.MustBeFresh)
            store.drain(key)

            assertFinished("newer")
        }

    @Test
    fun saveFails_thenAFetchFindsTheKeyDeleted_retryDoesNotBringItBack() =
        withStore(Answer.VALUE) {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()

            fetched = null
            assertFailsWith<StoreException> { store.get(key, Freshness.MustBeFresh) }
            store.drain(key)

            assertFinished(null)
        }

    @Test
    fun saveFails_thenAFetchFails_retrySavesTheResultAsStale() =
        withStore(Answer.VALUE) {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()

            fetchFails = true
            assertFailsWith<StoreException> { store.get(key, Freshness.MustBeFresh) }
            store.drain(key)

            assertFinished("accepted")
            assertEquals(true, assertNotNull(bookkeeper.status(key)).durablyStale)
        }

    @Test
    fun bookkeeperCannotBeReadWhenTheFetchStarts_retrySavesTheResultAsStale() =
        withStore(Answer.VALUE) {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()

            fetched = "newer"
            onNextFetch = { bookkeeper.failures = 1 }
            store.get(key, Freshness.MustBeFresh)
            assertEquals(0, bookkeeper.failures)
            store.drain(key)

            assertFinished("accepted")
            assertEquals(true, assertNotNull(bookkeeper.status(key)).durablyStale)
        }

    @Test
    fun saveFails_journalStepOfTheRetryFails_nextRetryStillKeepsTheNewerValue() =
        forEachAnswer {
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()

            fetched = "newer"
            store.get(savedKey, Freshness.MustBeFresh)
            journal.armFailTransaction(JournalFailPointBoundary.ADOPTION_ADVANCE)
            drainFails()
            fetched = "newest"
            store.get(savedKey, Freshness.MustBeFresh)
            store.drain(key)

            assertFinished("newest")
        }

    @Test
    fun saveFailsTwice_fetchBeforeTheThirdAttempt_retryKeepsTheNewerValue() =
        forEachAnswer {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            source.failures = 2
            drainFails()
            drainFails()

            fetched = "newer"
            store.get(savedKey, Freshness.MustBeFresh)
            store.drain(key)

            assertFinished("newer")
        }

    @Test
    fun saveFails_nothingChanges_retrySavesTheResultAsFresh() =
        withStore(Answer.VALUE) {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()
            assertEquals("base", saved())
            store.drain(key)

            assertFinished("accepted")
            val status = assertNotNull(bookkeeper.status(key))
            assertEquals(false, status.durablyStale)
            assertEquals("accepted-etag", status.meta?.etag)
        }

    @Test
    fun saveFails_nothingChanges_retryDeletesTheRow() =
        withStore(Answer.DELETION) {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()
            assertEquals("base", saved())
            store.drain(key)

            assertFinished(null)
        }

    @Test
    fun drainCancelledAfterTheValueWasWritten_retryKeepsANewerValue() =
        withStore(Answer.VALUE) {
            store.mutate(key, set, "mine")
            source.cancelAfterWrite = true
            assertFailsWith<CancellationException> { store.drain(key) }
            assertEquals("accepted", saved())

            fetched = "newer"
            store.get(key, Freshness.MustBeFresh)
            store.drain(key)

            assertFinished("newer")
        }

    @Test
    fun journalStepFails_thenTheAppClearsTheKey_retryDoesNotBringTheValueBack() =
        withStore(Answer.VALUE) {
            store.mutate(key, set, "mine")
            journal.armFailTransaction(JournalFailPointBoundary.ADOPTION_ADVANCE)
            drainFails()
            store.clear(key)
            store.drain(key)

            assertFinished(null)
            assertFailsWith<StoreException> { store.get(key, Freshness.LocalOnly) }
        }

    @Test
    fun saveFails_openStreamShowsTheNewerValueAfterTheRetry() =
        withStore(Answer.VALUE) {
            store.stream(key).test {
                assertEquals("base", awaitConfirmed().value)
                store.mutate(key, set, "mine")
                assertEquals("mine", awaitData().value)
                source.failures = 1
                drainFails()
                fetched = "newer"
                store.get(key, Freshness.MustBeFresh)
                store.drain(key)

                assertEquals("newer", awaitConfirmed().value)
                cancelAndIgnoreRemainingEvents()
            }
            assertFinished("newer")
        }

    private fun forEachAnswer(block: suspend Fixture.(Answer) -> Unit) =
        runTest {
            for (answer in Answer.entries) {
                val fixture = Fixture(answer)
                try {
                    fixture.block(answer)
                } catch (failure: Throwable) {
                    throw AssertionError("answer $answer: ${failure.message}", failure)
                } finally {
                    fixture.store.close()
                }
            }
        }

    private fun withStore(
        answer: Answer,
        block: suspend Fixture.() -> Unit,
    ) = runTest {
        val fixture = Fixture(answer)
        try {
            fixture.block()
        } finally {
            fixture.store.close()
        }
    }

    private class Fixture(answer: Answer) {
        val key = MutationsTestKey("written")
        val savedKey =
            if (answer == Answer.REDIRECTED_VALUE) MutationsTestKey("canonical") else key
        val journal = FailPointJournalStorage(InMemoryMutationJournalStorage())
        val source = FailingSourceOfTruth()
        val bookkeeper = UnreadableBookkeeper()
        val backend =
            FakeBackend().apply {
                pushBehavior = { _, _ ->
                    when (answer) {
                        Answer.VALUE -> MutationPresentAck("accepted", "accepted-etag", null)
                        Answer.REDIRECTED_VALUE ->
                            MutationPresentAck("accepted", "accepted-etag", savedKey)
                        Answer.DELETION -> MutationAbsentAck("accepted-etag")
                    }
                }
            }

        /** What the server holds, or null if it deleted the key. */
        var fetched: String? = "base"
        var fetchFails = false
        var onNextFetch: () -> Unit = {}
        lateinit var set: MutatorRef<MutationsTestKey, String, String>
        private val registry =
            mutatorRegistry<MutationsTestKey, String> {
                set =
                    upsert(
                        id = "set",
                        version = 1,
                        codec = FixtureStringArgsCodec,
                        stales = noStales(),
                    ) { _, value -> MutationPresence.Present(value) }
            }
        var store = open()
            private set

        fun restart() {
            store.close()
            store = open()
        }

        private fun open(): MutationStore<MutationsTestKey, String> =
            mutationStore(
                registry = registry,
                server = backend,
                keyResolver = MutationsTestKeyResolver,
                valueCodecVersion = 1,
                valueCodec = FixtureStringArgsCodec,
            ) {
                fetcherOfResult {
                    check(!fetchFails) { "offline" }
                    fetched?.let { value -> FetcherResult.Success(value) } ?: FetcherResult.Deleted
                }
                persistence(source)
                bookkeeper(bookkeeper)
                telemetry(
                    object : StoreTelemetry {
                        override fun onFetchStarted(key: StoreKey) {
                            onNextFetch()
                            onNextFetch = {}
                        }
                    },
                )
                journalStorage(journal)
            }

        suspend fun saved(): String? = source.reader(savedKey).first()

        suspend fun drainFails() {
            assertTrue(runCatching { store.drain(key) }.isFailure, "the drain did not fail")
        }

        suspend fun assertFinished(expected: String?) {
            assertEquals(expected, saved())
            assertEquals(emptyList(), store.pending(key))
            assertEquals(1, backend.receivedPushes.size)
        }
    }

    /** Fails the next [failures] saves, or cancels one after it wrote. */
    private class FailingSourceOfTruth(
        private val delegate: SourceOfTruth<MutationsTestKey, String> = MutationSourceOfTruth(),
    ) : SourceOfTruth<MutationsTestKey, String> by delegate {
        var failures = 0
        var cancelBeforeSave = false
        var cancelAfterWrite = false

        override suspend fun write(
            key: MutationsTestKey,
            value: String,
        ) {
            failIfArmed()
            delegate.write(key, value)
            if (cancelAfterWrite) {
                cancelAfterWrite = false
                throw CancellationException("cancelled after the write")
            }
        }

        override suspend fun delete(key: MutationsTestKey) {
            failIfArmed()
            delegate.delete(key)
        }

        private fun failIfArmed() {
            if (cancelBeforeSave) {
                cancelBeforeSave = false
                throw CancellationException("cancelled before the save")
            }
            if (failures > 0) {
                failures -= 1
                throw IllegalStateException("disk full")
            }
        }
    }

    /** Fails its next [failures] reads. */
    private class UnreadableBookkeeper(
        private val delegate: Bookkeeper = MutationBookkeeper(),
    ) : Bookkeeper by delegate {
        var failures = 0

        override suspend fun status(key: StoreKey): KeyStatus? {
            if (failures > 0) {
                failures -= 1
                throw IllegalStateException("database is locked")
            }
            return delegate.status(key)
        }
    }
}
