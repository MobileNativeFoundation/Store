@file:OptIn(
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.StoreResults
import org.mobilenativefoundation.store6.testing.TestWallClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** Clears that run while a conflicted write reads the server value again for `merge`. */
class MutationConflictRefreshClearTest {
    @Test
    fun clearDuringRefresh_mergeReceivesServerValue() = runTest {
        assertMergeReceivesServerValue { clear(KEY) }
    }

    @Test
    fun clearNamespaceDuringRefresh_mergeReceivesServerValue() = runTest {
        assertMergeReceivesServerValue { clearNamespace(KEY.namespace) }
    }

    @Test
    fun clearAllDuringRefresh_mergeReceivesServerValue() = runTest {
        assertMergeReceivesServerValue { clearAll() }
    }

    @Test
    fun serverDeletion_mergeReceivesAbsentAfterOneFetch() = runTest {
        val refresh = refreshConflict(results = listOf(FetcherResult.Deleted))

        assertSame(MutationPresence.Absent, refresh.theirs)
        assertEquals(1, refresh.fetches)
    }

    @Test
    fun clearDuringRefreshOfDeletedValue_mergeReceivesAbsentAfterSecondFetch() = runTest {
        val refresh =
            refreshConflict(results = listOf(FetcherResult.Deleted, FetcherResult.Deleted)) { clear(KEY) }

        assertSame(MutationPresence.Absent, refresh.theirs)
        assertEquals(2, refresh.fetches)
    }

    @Test
    fun clearOfOtherKeysDuringRefresh_doesNotFetchAgain() = runTest {
        val refresh =
            refreshConflict(results = listOf(FetcherResult.Deleted)) {
                clear(MutationsTestKey("other"))
                clearNamespace(StoreNamespace("other"))
            }

        assertSame(MutationPresence.Absent, refresh.theirs)
        assertEquals(1, refresh.fetches)
    }

    @Test
    fun clearDuringEveryRefresh_failsTheDrainAndKeepsTheWrite() = runTest {
        val refresh =
            refreshConflict(
                results = List(MAX_CONFLICT_THEIRS_READS + 1) { FetcherResult.Success("discarded") },
                duringLaterFetches = { clear(KEY) },
            ) { clear(KEY) }

        assertIs<StoreError.FreshnessUnsatisfiable>(
            assertIs<StoreException>(refresh.drainFailure).error,
        )
        assertEquals(MAX_CONFLICT_THEIRS_READS, refresh.fetches)
        assertNull(refresh.theirs)
        assertEquals(1, refresh.pendingWrites)
    }

    @Test
    fun clearWithFailedDeleteDuringRefresh_mergeReceivesServerValueAndNotTheStoredRow() = runTest {
        val rows = MutationSourceOfTruth<MutationsTestKey, String>()
        val refresh =
            refreshConflict(
                results = listOf(FetcherResult.Success("discarded"), FetcherResult.Success("server")),
                sourceOfTruth =
                    object : SourceOfTruth<MutationsTestKey, String> by rows {
                        override suspend fun deleteNamespace(namespace: StoreNamespace): Unit =
                            error("delete failed")
                    },
            ) { assertFailsWith<StoreException> { clearNamespace(KEY.namespace) } }

        assertEquals("server", assertIs<MutationPresence.Present<String>>(refresh.theirs).value)
        assertEquals(2, refresh.fetches)
    }

    @Test
    fun clearWithFailedCleanupDuringRefresh_mergeReceivesServerValue() = runTest {
        val records = MutationBookkeeper()
        val refresh =
            refreshConflict(
                results = listOf(FetcherResult.Success("discarded"), FetcherResult.Success("server")),
                bookkeeper =
                    object : Bookkeeper by records {
                        override suspend fun forget(key: StoreKey): Unit = error("cleanup failed")
                    },
            ) { assertFailsWith<StoreException> { clear(KEY) } }

        assertEquals("server", assertIs<MutationPresence.Present<String>>(refresh.theirs).value)
        assertEquals(2, refresh.fetches)
    }

    @Test
    fun clearDuringRefreshWithoutMergePolicy_doesNotFetchAgain() = runTest {
        val refresh =
            refreshConflict(results = listOf(FetcherResult.Success("discarded")), merges = false) {
                clear(KEY)
            }

        assertNull(refresh.drainFailure)
        assertEquals(1, refresh.fetches)
        assertEquals(0, refresh.pendingWrites)
    }

    @Test
    fun clearDiscardsUncopyableValue_mergeReceivesServerValue() = runTest {
        val refresh =
            refreshConflict(
                results = listOf(FetcherResult.Success(UNCOPYABLE), FetcherResult.Success("server")),
                valueCodec = UncopyableValueCodec,
            ) { clear(KEY) }

        assertNull(refresh.drainFailure)
        assertEquals("server", assertIs<MutationPresence.Present<String>>(refresh.theirs).value)
        assertEquals(2, refresh.fetches)
        assertEquals(emptyList(), refresh.deadLetters)
    }

    @Test
    fun uncopyableValueAfterClearDuringRefresh_movesTheWriteToDeadLetters() = runTest {
        val refresh =
            refreshConflict(
                results = listOf(FetcherResult.Success("discarded"), FetcherResult.Success(UNCOPYABLE)),
                valueCodec = UncopyableValueCodec,
            ) { clear(KEY) }

        assertNull(refresh.drainFailure)
        assertNull(refresh.theirs)
        assertEquals(2, refresh.fetches)
        assertEquals(0, refresh.pendingWrites)
        assertEquals("conflict-server-value-codec", refresh.deadLetters.single().failure.detail)
    }

    @Test
    fun clearDiscardsUncopyableValueInEveryRefresh_failsTheDrainAndKeepsTheWrite() = runTest {
        val refresh =
            refreshConflict(
                results = List(MAX_CONFLICT_THEIRS_READS + 1) { FetcherResult.Success(UNCOPYABLE) },
                valueCodec = UncopyableValueCodec,
                duringLaterFetches = { clear(KEY) },
            ) { clear(KEY) }

        assertIs<StoreError.FreshnessUnsatisfiable>(
            assertIs<StoreException>(refresh.drainFailure).error,
        )
        assertEquals(MAX_CONFLICT_THEIRS_READS, refresh.fetches)
        assertEquals(1, refresh.pendingWrites)
        assertEquals(emptyList(), refresh.deadLetters)
    }

    private suspend fun TestScope.assertMergeReceivesServerValue(
        clear: suspend MutationStore<MutationsTestKey, String>.() -> Unit,
    ) {
        val refresh =
            refreshConflict(
                results = listOf(FetcherResult.Success("discarded"), FetcherResult.Success("server")),
                duringFirstFetch = clear,
            )

        assertEquals("server", assertIs<MutationPresence.Present<String>>(refresh.theirs).value)
        assertEquals(2, refresh.fetches)
    }

    /** Conflicts one write, then runs [duringFirstFetch] while its first refresh fetch is held. */
    private suspend fun TestScope.refreshConflict(
        results: List<FetcherResult<String>>,
        sourceOfTruth: SourceOfTruth<MutationsTestKey, String> = MutationSourceOfTruth(),
        bookkeeper: Bookkeeper = MutationBookkeeper(),
        valueCodec: MutationCodec<String> = FixtureStringArgsCodec,
        merges: Boolean = true,
        duringLaterFetches: suspend MutationStore<MutationsTestKey, String>.() -> Unit = {},
        duringFirstFetch: suspend MutationStore<MutationsTestKey, String>.() -> Unit = {},
    ): Refresh {
        val firstFetchStarted = CompletableDeferred<Unit>()
        val releaseFirstFetch = CompletableDeferred<Unit>()
        var refreshing = false
        var fetches = 0
        var received: MutationPresence<String>? = null
        val clock = TestWallClock(100L)
        val backend = FakeBackend()
        backend.pushBehavior = { _, _ ->
            throw StoreResults.exception(
                StoreResults.conflict(null, "conflict"),
                IllegalStateException("conflict"),
            )
        }
        lateinit var set: MutatorRef<MutationsTestKey, String, String>
        lateinit var store: MutationStore<MutationsTestKey, String>
        store =
            mutationStore(
                registry =
                    mutatorRegistry {
                        set =
                            upsert(
                                id = "set",
                                version = 1,
                                codec = FixtureStringArgsCodec,
                                stales = noStales(),
                            ) { _, value -> MutationPresence.Present(value) }
                    },
                server = backend,
                keyResolver = MutationsTestKeyResolver,
                valueCodecVersion = 1,
                valueCodec = valueCodec,
            ) {
                wallClock(clock)
                persistence(sourceOfTruth)
                bookkeeper(bookkeeper)
                fetcherOfResult {
                    if (!refreshing) {
                        FetcherResult.Success("base")
                    } else {
                        val result = results[fetches++]
                        if (fetches == 1) {
                            firstFetchStarted.complete(Unit)
                            releaseFirstFetch.await()
                        } else {
                            store.duringLaterFetches()
                        }
                        result
                    }
                }
                if (merges) {
                    conflicts {
                        merge { _, _, theirs ->
                            received = theirs
                            MutationConflictResolution.ServerWins
                        }
                    }
                }
            }
        try {
            store.get(KEY, Freshness.MustBeFresh)
            store.mutate(KEY, set, "mine")
            store.drain(KEY)
            clock.advanceBy(2.seconds)
            refreshing = true

            val resolving = async { runCatching { store.drain(KEY) } }
            firstFetchStarted.await()
            store.duringFirstFetch()
            releaseFirstFetch.complete(Unit)
            val drained = resolving.await()

            return Refresh(
                theirs = received,
                fetches = fetches,
                drainFailure = drained.exceptionOrNull(),
                pendingWrites = store.pending(KEY).size,
                deadLetters = store.deadLetters(),
            )
        } finally {
            releaseFirstFetch.complete(Unit)
            store.close()
        }
    }

    private class Refresh(
        val theirs: MutationPresence<String>?,
        val fetches: Int,
        val drainFailure: Throwable?,
        val pendingWrites: Int,
        val deadLetters: List<DeadLetter>,
    )

    /** Can't encode [UNCOPYABLE], so the store can't copy that value for a merge. */
    private object UncopyableValueCodec : MutationCodec<String> by FixtureStringArgsCodec {
        override fun encode(value: String): ByteArray {
            check(value != UNCOPYABLE) { "value can't be encoded" }
            return FixtureStringArgsCodec.encode(value)
        }
    }

    private companion object {
        const val UNCOPYABLE = "uncopyable"
        val KEY = MutationsTestKey("1")
    }
}
