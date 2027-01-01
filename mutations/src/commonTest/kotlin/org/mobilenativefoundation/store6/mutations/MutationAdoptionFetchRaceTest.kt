@file:OptIn(
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.StoreTelemetry
import org.mobilenativefoundation.store6.mutations.storage.InMemoryMutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalStorage
import org.mobilenativefoundation.store6.mutations.storage.MutationJournalTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Fetches that overlap with the server's answer to a write. The drain must not lose the accepted
 * value to an older fetch, and it must not record an older value as fresh.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MutationAdoptionFetchRaceTest {
    private val key = MutationsTestKey("written")

    @Test
    fun olderFetchStillSaves_whileANewerFetchStartsAndFails_drainSavesTheResult() =
        withStore {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            // This fetch reads the server before the write. Its answer arrives while the write is on
            // its way, and saving that answer is slow.
            val answer = Hold()
            fetch = {
                answer.pause()
                FetcherResult.Success("older")
            }
            val older = start { store.get(key, Freshness.MustBeFresh) }
            answer.reached.await()
            val olderSave = source.holdNextWrite()
            onPush = {
                answer.release()
                olderSave.reached.await()
            }

            val receipt = journal.holdNextTransactionAfter(firstAnswer)
            val drain = start { store.drain(key) }
            receipt.reached.await()
            fetch = { error("offline") }
            val newer = start { store.get(key, Freshness.MustBeFresh) }
            runCurrent()
            olderSave.release()
            older.join()
            newer.join()
            assertEquals("older", saved())
            receipt.release()
            drain.join()

            assertFinished("accepted mine", stale = true)
        }

    @Test
    fun fetchRunsWhenTheAnswerArrives_andSavesBeforeTheDrainDoes_drainMarksTheKeyStale() =
        withStore {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            val answer = Hold()
            fetch = {
                answer.pause()
                FetcherResult.Success("unknown age")
            }
            val running = start { store.get(key, Freshness.MustBeFresh) }
            answer.reached.await()
            val receipt = journal.holdNextTransactionAfter(firstAnswer)
            val drain = start { store.drain(key) }
            receipt.reached.await()
            answer.release()
            running.join()
            assertEquals("unknown age", saved())
            receipt.release()
            drain.join()

            assertFinished("accepted mine", stale = true)
        }

    @Test
    fun runningFetchSavesDuringThePush_drainMarksTheKeyStale() =
        withStore {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            val answer = Hold()
            fetch = {
                answer.pause()
                FetcherResult.Success("unknown age")
            }
            val running = start { store.get(key, Freshness.MustBeFresh) }
            answer.reached.await()
            onPush = {
                answer.release()
                running.join()
            }
            store.drain(key)

            assertFinished("accepted mine", stale = true)
        }

    @Test
    fun runningFetchStillSavesWhenTheDrainChecks_drainMarksTheKeyStale() =
        withStore {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            val answer = Hold()
            fetch = {
                answer.pause()
                FetcherResult.Success("unknown age")
            }
            val running = start { store.get(key, Freshness.MustBeFresh) }
            answer.reached.await()
            val save = source.holdNextWrite()
            onPush = {
                answer.release()
                save.reached.await()
            }
            val drain = start { store.drain(key) }
            save.reached.await()
            runCurrent()
            save.release()
            running.join()
            drain.join()

            assertFinished("accepted mine", stale = true)
        }

    @Test
    fun runningFetchSavesAfterTheDrainHasChecked_drainMarksTheKeyStale() =
        fetchEndsAfterTheDrainHasChecked(FetcherResult.Success("unknown age"), savedByFetch = "unknown age")

    @Test
    fun runningFetchFindsNoChangeAfterTheDrainHasChecked_drainMarksTheKeyStale() =
        fetchEndsAfterTheDrainHasChecked(FetcherResult.NotModified(null), savedByFetch = "base")

    private fun fetchEndsAfterTheDrainHasChecked(
        fetched: FetcherResult<String>,
        savedByFetch: String,
    ) =
        withStore {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            val answer = Hold()
            fetch = {
                answer.pause()
                fetched
            }
            val running = start { store.get(key, Freshness.MustBeFresh) }
            answer.reached.await()
            // The drain compares the successes and then saves the result. Hold it between the two.
            val check = bookkeeper.holdReadAfter { answers == 1 }
            val drain = start { store.drain(key) }
            check.reached.await()
            answer.release()
            running.join()
            assertEquals(savedByFetch, saved())
            check.release()
            drain.join()

            assertFinished("accepted mine", stale = true)
        }

    @Test
    fun keyWithoutASuccess_fetchFindsItDeletedDuringThePush_drainMarksTheKeyStale() =
        withStore {
            // The first result under a new key counts as stale, so the bookkeeper has no success for it.
            val newKey = MutationsTestKey("new")
            canonicalKeys[key] = newKey
            store.mutate(key, set, "first")
            store.drain(key)

            store.mutate(newKey, set, "mine")
            fetch = { FetcherResult.Deleted }
            onPush = { runCatching { store.get(newKey, Freshness.MustBeFresh) } }
            store.drain(newKey)

            assertFinished("accepted mine", stale = true, pushes = 2, savedKey = newKey)
        }

    @Test
    fun fetchSavesBetweenAFailedPushAndTheNextOne_drainMarksTheKeyStale() =
        withStore {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            onPush = { error("the answer got lost") }
            store.drain(key)
            assertEquals(1, store.pending(key).size)

            // The server may have accepted the first push, so this can be newer than its answer.
            fetch = { FetcherResult.Success("unknown age") }
            store.get(key, Freshness.MustBeFresh)
            onPush = {}
            store.drain(overrideBackoff = true)

            assertFinished("accepted mine", stale = true)
        }

    @Test
    fun fetchStartsBetweenTwoWrites_failedFetchDoesNotHideTheSecondResult() =
        withStore {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "one")
            store.mutate(key, set, "two")
            val firstReceipt = journal.holdNextTransactionAfter(firstAnswer)
            val drain = start { store.drain(key) }
            firstReceipt.reached.await()

            // The fetch reads the bookkeeper before the first result is saved, and gets the reply
            // after the server has answered the second write.
            val fetched = CompletableDeferred<Unit>()
            fetch = {
                fetched.complete(Unit)
                error("offline")
            }
            val statusRead = bookkeeper.holdReadAfterFetchStart()
            val fetch = start { store.get(key, Freshness.MustBeFresh) }
            statusRead.reached.await()
            val secondReceipt = journal.holdNextTransactionAfter { answers == 2 }
            firstReceipt.release()
            secondReceipt.reached.await()
            statusRead.release()
            fetched.await()
            fetch.join()
            secondReceipt.release()
            drain.join()

            assertFinished("accepted two", stale = true, pushes = 2)
        }

    @Test
    fun keyWithoutASuccess_newerFetchFindsItDeleted_retryMarksTheResultStale() =
        withStore {
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()

            fetch = { FetcherResult.Deleted }
            runCatching { store.get(key, Freshness.MustBeFresh) }
            store.drain(key)

            assertFinished("accepted mine", stale = true)
        }

    @Test
    fun canonicalKeyIsRedirectedItself_retryKeepsTheNewerValue() =
        redirectedCanonicalKey(restarts = false)

    @Test
    fun canonicalKeyIsRedirectedItself_drainAfterARestartKeepsTheNewerValue() =
        redirectedCanonicalKey(restarts = true)

    private fun redirectedCanonicalKey(restarts: Boolean) =
        withStore {
            val middle = MutationsTestKey("middle")
            val last = MutationsTestKey("last")
            canonicalKeys[middle] = last
            store.mutate(middle, set, "first")
            store.drain(middle)
            assertEquals("accepted first", saved(last))

            canonicalKeys[key] = middle
            store.mutate(key, set, "mine")
            source.failures = 1
            drainFails()
            if (restarts) restart()
            fetch = { FetcherResult.Success("newer") }
            assertEquals("newer", store.get(middle, Freshness.MustBeFresh))
            store.drain(key)

            assertFinished("newer", stale = false, pushes = 2, savedKey = last)
        }

    @Test
    fun receiptFails_thenAFetchSavesANewerValue_repeatedAnswerDoesNotReplaceIt() =
        withStore {
            store.get(key, Freshness.MustBeFresh)
            store.mutate(key, set, "mine")
            journal.failPoints.armFailTransaction(JournalFailPointBoundary.ACK_RECEIPT)
            drainFails()

            fetch = { FetcherResult.Success("newer") }
            assertEquals("newer", store.get(key, Freshness.MustBeFresh))
            store.drain(key)

            assertFinished("newer", stale = false, pushes = 2)
        }

    private fun withStore(block: suspend Fixture.() -> Unit) =
        runTest {
            val fixture = Fixture(this)
            try {
                fixture.block()
            } finally {
                fixture.store.close()
            }
        }

    private inner class Fixture(private val scope: TestScope) {
        val source = HoldingSourceOfTruth()
        val bookkeeper = HoldingBookkeeper()
        val journal = HoldingJournal()
        val canonicalKeys = mutableMapOf<MutationsTestKey, MutationsTestKey>()
        var fetch: suspend () -> FetcherResult<String> = { FetcherResult.Success("base") }
        var onPush: suspend () -> Unit = {}
        var answers = 0
            private set
        val firstAnswer: () -> Boolean = { answers == 1 }
        lateinit var set: MutatorRef<MutationsTestKey, String, String>
        private val server =
            object : MutationServer<MutationsTestKey, String> {
                override suspend fun push(
                    request: MutationPush<MutationsTestKey, String>,
                ): MutationAck<MutationsTestKey, String> {
                    onPush()
                    answers += 1
                    val mine = (request.mine as MutationPresence.Present).value
                    return MutationPresentAck(
                        "accepted $mine",
                        "etag $mine",
                        canonicalKeys[request.key],
                    )
                }

                override suspend fun retire(request: MutationRetirement): MutationRetirementAck =
                    MutationRetirementAck(request.retiredThroughSequence)
            }
        var store = open()
            private set

        fun restart() {
            store.close()
            store = open()
        }

        private fun open(): MutationStore<MutationsTestKey, String> =
            mutationStore(
                registry =
                    mutatorRegistry<MutationsTestKey, String> {
                        set =
                            upsert(
                                id = "set",
                                version = 1,
                                codec = FixtureStringArgsCodec,
                                stales = noStales(),
                            ) { _, value -> MutationPresence.Present(value) }
                    },
                server = server,
                keyResolver = MutationsTestKeyResolver,
                valueCodecVersion = 1,
                valueCodec = FixtureStringArgsCodec,
            ) {
                fetcherOfResult { fetch() }
                persistence(source)
                bookkeeper(bookkeeper)
                telemetry(
                    object : StoreTelemetry {
                        override fun onFetchStarted(key: StoreKey) = bookkeeper.onFetchStarted()
                    },
                )
                journalStorage(journal)
                dispatcher(StandardTestDispatcher(scope.testScheduler))
            }

        fun start(block: suspend () -> Unit): Job = scope.launch { runCatching { block() } }

        fun runCurrent() = scope.runCurrent()

        suspend fun saved(savedKey: MutationsTestKey = key): String? = source.reader(savedKey).first()

        suspend fun drainFails() {
            assertTrue(runCatching { store.drain(key) }.isFailure, "the drain did not fail")
        }

        suspend fun assertFinished(
            expected: String,
            stale: Boolean,
            pushes: Int = 1,
            savedKey: MutationsTestKey = key,
        ) {
            assertEquals(expected, saved(savedKey))
            assertEquals(stale, bookkeeper.status(savedKey)?.durablyStale)
            assertEquals(emptyList(), store.pending(key))
            assertEquals(pushes, answers)
        }
    }

    /** Stops the code that calls [pause] until [release]. */
    private class Hold {
        val reached = CompletableDeferred<Unit>()
        private val released = CompletableDeferred<Unit>()

        fun release() {
            released.complete(Unit)
        }

        suspend fun pause() {
            reached.complete(Unit)
            released.await()
        }
    }

    private class HoldingSourceOfTruth(
        private val delegate: SourceOfTruth<MutationsTestKey, String> = MutationSourceOfTruth(),
    ) : SourceOfTruth<MutationsTestKey, String> by delegate {
        var failures = 0
        private var hold: Hold? = null

        fun holdNextWrite(): Hold = Hold().also { hold = it }

        override suspend fun write(
            key: MutationsTestKey,
            value: String,
        ) {
            if (failures > 0) {
                failures -= 1
                error("disk full")
            }
            hold?.also { hold = null }?.pause()
            delegate.write(key, value)
        }
    }

    private class HoldingBookkeeper(
        private val delegate: Bookkeeper = MutationBookkeeper(),
    ) : Bookkeeper by delegate {
        private var hold: Hold? = null
        private var isFetchStarted = false
        private var ready: () -> Boolean = { false }

        /** Holds the reply of the first read after the next fetch starts. */
        fun holdReadAfterFetchStart(): Hold {
            isFetchStarted = false
            return holdReadAfter { isFetchStarted }
        }

        /** Holds the reply of the first read once [condition] is true. */
        fun holdReadAfter(condition: () -> Boolean): Hold {
            ready = condition
            return Hold().also { hold = it }
        }

        fun onFetchStarted() {
            isFetchStarted = true
        }

        override suspend fun status(key: StoreKey): KeyStatus? {
            val status = delegate.status(key)
            if (ready()) hold?.also { hold = null }?.pause()
            return status
        }
    }

    private class HoldingJournal(
        val failPoints: FailPointJournalStorage =
            FailPointJournalStorage(InMemoryMutationJournalStorage()),
    ) : MutationJournalStorage by failPoints {
        private var hold: Hold? = null
        private var ready: () -> Boolean = { false }

        /** Holds the first transaction that starts once [condition] is true. */
        fun holdNextTransactionAfter(condition: () -> Boolean): Hold {
            ready = condition
            return Hold().also { hold = it }
        }

        override suspend fun <R> transaction(block: (MutationJournalTransaction) -> R): R {
            if (ready()) hold?.also { hold = null }?.pause()
            return failPoints.transaction(block)
        }
    }
}
