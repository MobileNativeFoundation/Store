package org.mobilenativefoundation.store6.core

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyEvents
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.StoreTelemetry
import org.mobilenativefoundation.store6.core.seam.StoreWriteHandle
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** A write that is saved while a fetch runs. The fetch can have read the server before the write. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class WriteDuringFetchConformanceTest {
    private val key = TestKey("1")
    private val fetches = GatedFetcher()

    @Test
    fun olderAnswer_neverReplacesTheWrite() = runTest {
        val olderAnswers =
            listOf(
                FetcherResult.Success("old", etag = "old-etag"),
                FetcherResult.NotModified(etag = "first-etag"),
                FetcherResult.Deleted,
            )
        val writes: List<suspend (StoreWriteHandle<TestKey, String>) -> Unit> =
            listOf(
                { handle -> handle.apply(key, "written") },
                { handle -> handle.confirm("written") },
                { handle -> handle.applyAcknowledgement(key, "written", "written-etag") },
            )
        for (olderAnswer in olderAnswers) {
            for (write in writes) {
                val fetches = GatedFetcher()
                val store = open(fetches)
                try {
                    val first = async { store.get(key) }
                    runCurrent()
                    fetches.answer(1, FetcherResult.Success("first", etag = "first-etag"))
                    assertEquals("first", first.await())
                    store.invalidate(key)
                    assertEquals("first", store.get(key))
                    runCurrent()
                    assertEquals(2, fetches.count)

                    write(assertNotNull(store.runtime()).writeHandle)
                    fetches.answer(2, olderAnswer)
                    runCurrent()

                    assertEquals("written", store.get(key, Freshness.LocalOnly))
                } finally {
                    store.close()
                }
            }
        }
    }

    @Test
    fun droppedAnswer_leavesTheMetadataOfTheWrite_andEndsTheFetchInTelemetry() = runTest {
        val reported = mutableListOf<String>()
        val bookkeeper = InMemoryBookkeeper()
        val store =
            open {
                bookkeeper(bookkeeper)
                telemetry(
                    object : StoreTelemetry {
                        override fun onFetchStarted(key: StoreKey) {
                            reported += "started"
                        }

                        override fun onFetchSucceeded(
                            key: StoreKey,
                            duration: Duration,
                        ) {
                            reported += "succeeded"
                        }

                        override fun onFetchFailed(
                            key: StoreKey,
                            error: StoreError,
                            duration: Duration,
                        ) {
                            reported += "failed"
                        }
                    },
                )
            }
        try {
            val runtime = assertNotNull(store.runtime())
            backgroundScope.launch {
                runtime.keyEvents.collect { event ->
                    reported += "written ${assertIs<KeyEvents.Written>(event).origin}"
                }
            }
            val read = async { store.get(key) }
            runCurrent()

            runtime.writeHandle.confirm("written")
            fetches.answer(1, FetcherResult.Success("old", etag = "old-etag"))
            runCurrent()

            assertEquals("written", read.await())
            assertEquals(listOf("started", "written SOT", "succeeded"), reported)
            assertEquals("written-etag", bookkeeper.status(key)?.meta?.etag)
        } finally {
            store.close()
        }
    }

    @Test
    fun get_returnsTheConfirmedWrite_withoutAnotherFetch() = runTest {
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.StaleIfError, Freshness.MaxAge(1.hours))) {
            val fetches = GatedFetcher()
            val store = open(fetches)
            try {
                val read = async { store.get(key, freshness) }
                runCurrent()

                assertNotNull(store.runtime()).writeHandle.confirm("written")
                fetches.answer(1, FetcherResult.Success("old"))

                assertEquals("written", read.await())
                runCurrent()
                assertEquals(1, fetches.count)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun mustBeFreshGet_fetchesAgain() = withStore { store, handle ->
        val read = async { store.get(key, Freshness.MustBeFresh) }
        runCurrent()

        handle.confirm("written")
        // This read starts after the write, but it shares the fetch that started before it.
        val laterRead = async { store.get(key, Freshness.MustBeFresh) }
        runCurrent()
        fetches.answer(1, FetcherResult.Success("old"))
        runCurrent()
        assertEquals(listOf(null, "written-etag"), fetches.etags)
        fetches.answer(2, FetcherResult.Success("newer"))

        assertEquals("newer", read.await())
        assertEquals("newer", laterRead.await())
        assertEquals(2, fetches.count)
    }

    @Test
    fun mustBeFreshGet_writesDuringTwoFetches_returnsTheLastWrite() = withStore { store, handle ->
        val read = async { store.get(key, Freshness.MustBeFresh) }
        runCurrent()
        handle.confirm("written 1")
        fetches.answer(1, FetcherResult.Success("old"))
        runCurrent()
        handle.confirm("written 2")
        fetches.answer(2, FetcherResult.Success("written 1"))

        assertEquals("written 2", read.await())
        runCurrent()
        assertEquals(2, fetches.count)
    }

    @Test
    fun saveThatStopsBeforeTheWrite_keepsTheAnswerOfTheFetch() = runTest {
        val bookkeeper =
            object : Bookkeeper by InMemoryBookkeeper() {
                override suspend fun markStale(key: StoreKey): Unit = error("disk full")
            }
        val store = open { bookkeeper(bookkeeper) }
        try {
            val read = async { store.get(key) }
            runCurrent()

            assertFailsWith<StoreException> {
                assertNotNull(store.runtime()).writeHandle
                    .applyAcknowledgement(key, "written", etag = null, freshnessEvidence = null)
            }
            fetches.answer(1, FetcherResult.Success("fetched"))

            assertEquals("fetched", read.await())
            assertEquals(1, fetches.count)
        } finally {
            store.close()
        }
    }

    /** The store can't tell whether the source saved the value, so it drops the answer. */
    @Test
    fun saveThatEndsWithAnExceptionAfterTheWrite_dropsTheAnswerOfTheFetch() = runTest {
        for (cancelled in listOf(true, false)) {
            val saved = InMemorySourceOfTruth<TestKey, String>()
            val source =
                object : SourceOfTruth<TestKey, String> by saved {
                    override suspend fun write(
                        key: TestKey,
                        value: String,
                    ) {
                        saved.write(key, value)
                        if (value == "written") {
                            if (cancelled) awaitCancellation() else error("a listener failed")
                        }
                    }
                }
            val fetches = GatedFetcher()
            val store = open(fetches) { persistence(source) }
            try {
                val read = async { store.get(key) }
                runCurrent()

                val write =
                    async {
                        runCatching { assertNotNull(store.runtime()).writeHandle.confirm("written") }
                    }
                runCurrent()
                if (cancelled) write.cancel()
                runCurrent()
                fetches.answer(1, FetcherResult.Success("old"))

                assertEquals("written", read.await(), "cancelled=$cancelled")
                assertEquals("written", saved.reader(key).first(), "cancelled=$cancelled")
            } finally {
                store.close()
            }
        }
    }

    /** The server accepted the write before it is saved, so this fetch reads it or a newer value. */
    @Test
    fun fetchThatStartsDuringTheSave_replacesTheWrite() = runTest {
        val saved = InMemorySourceOfTruth<TestKey, String>()
        val saveStarted = CompletableDeferred<Unit>()
        val finishSave = CompletableDeferred<Unit>()
        val source =
            object : SourceOfTruth<TestKey, String> by saved {
                override suspend fun write(
                    key: TestKey,
                    value: String,
                ) {
                    if (value == "written") {
                        saveStarted.complete(Unit)
                        finishSave.await()
                    }
                    saved.write(key, value)
                }
            }
        val store = open { persistence(source) }
        try {
            val handle = assertNotNull(store.runtime()).writeHandle
            handle.confirm("first")
            val write = async { handle.confirm("written") }
            saveStarted.await()
            val read = async { store.get(key, Freshness.MustBeFresh) }
            runCurrent()
            fetches.answer(1, FetcherResult.Success("newer"))
            runCurrent()
            finishSave.complete(Unit)
            write.await()

            assertEquals("newer", read.await())
            assertEquals("newer", store.get(key, Freshness.LocalOnly))
            assertEquals(1, fetches.count)
        } finally {
            store.close()
        }
    }

    /** The save waits for a bulk invalidation. The server accepted the write before that wait. */
    @Test
    fun fetchThatStartsWhileTheSaveWaits_replacesTheWrite() = runTest {
        val finishInvalidation = CompletableDeferred<Unit>()
        val books = InMemoryBookkeeper()
        val bookkeeper =
            object : Bookkeeper by books {
                override suspend fun advanceStaleWatermark(namespace: StoreNamespace) {
                    finishInvalidation.await()
                    books.advanceStaleWatermark(namespace)
                }
            }
        val store = open { bookkeeper(bookkeeper) }
        try {
            val handle = assertNotNull(store.runtime()).writeHandle
            val evidence = handle.captureFreshness(key)
            val invalidation = launch { store.invalidateNamespace(key.namespace) }
            runCurrent()
            val write = launch { handle.applyAcknowledgement(key, "written", etag = null, evidence) }
            runCurrent()
            val read = async { store.get(key) }
            runCurrent()
            finishInvalidation.complete(Unit)
            invalidation.join()
            write.join()
            fetches.answer(1, FetcherResult.Success("newer"))

            assertEquals("newer", read.await())
            assertEquals("newer", store.get(key, Freshness.LocalOnly))
            assertEquals(1, fetches.count)
        } finally {
            store.close()
        }
    }

    @Test
    fun fetcherThatSavesItsOwnKey_keepsItsAnswer() = runTest {
        val writes: List<suspend (StoreWriteHandle<TestKey, String>) -> Unit> =
            listOf(
                { handle -> handle.apply(key, "partial") },
                { handle -> handle.confirm("partial") },
                { handle -> withContext(Dispatchers.Default) { handle.applyAcknowledgement(key, "partial", null) } },
            )
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.MustBeFresh)) {
            for (write in writes) {
                lateinit var handle: StoreWriteHandle<TestKey, String>
                var count = 0
                val store =
                    open(
                        object : Fetcher<TestKey, String> {
                            override suspend fun fetch(
                                key: TestKey,
                                etag: String?,
                            ): FetcherResult<String> {
                                count++
                                write(handle)
                                return FetcherResult.Success("full")
                            }
                        },
                    )
                try {
                    handle = assertNotNull(store.runtime()).writeHandle
                    store.observe(freshness) {
                        while ((awaitItem() as? StoreResult.Data)?.value != "full") Unit
                        runCurrent()
                        expectNoEvents()
                    }
                    assertEquals("full", store.get(key, Freshness.LocalOnly))
                    assertEquals(1, count)
                } finally {
                    store.close()
                }
            }
        }
    }

    @Test
    fun stream_showsTheConfirmedWrite_andNothingElse() = runTest {
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.StaleIfError, Freshness.MaxAge(1.hours))) {
            val fetches = GatedFetcher()
            val store = open(fetches)
            try {
                store.observe(freshness) {
                    assertIs<StoreResult.Loading>(awaitItem())
                    assertNotNull(store.runtime()).writeHandle.confirm("written")
                    awaitData("written", refreshing = false)

                    fetches.answer(1, FetcherResult.Success("old"))
                    runCurrent()
                    expectNoEvents()
                    assertEquals(1, fetches.count)
                }
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun stream_fetchesAgain_whenTheWriteIsNotConfirmed() = withStore { store, handle ->
        store.observe(Freshness.CachedOrFetch) {
            assertIs<StoreResult.Loading>(awaitItem())
            handle.applyAcknowledgement(key, "written", etag = null, freshnessEvidence = null)
            awaitData("written", refreshing = true)

            fetches.answer(1, FetcherResult.Success("old"))
            runCurrent()
            expectNoEvents()
            fetches.answer(2, FetcherResult.Success("newer"))
            awaitData("newer", refreshing = false)
            assertEquals(2, fetches.count)
        }
    }

    @Test
    fun stream_fetchesAgain_whenTheKeyIsInvalidatedAfterTheWrite() = withStore { store, handle ->
        store.observe(Freshness.CachedOrFetch) {
            assertIs<StoreResult.Loading>(awaitItem())
            handle.confirm("written")
            awaitData("written", refreshing = false)
            store.invalidate(key)

            fetches.answer(1, FetcherResult.Success("old"))
            runCurrent()
            expectNoEvents()
            fetches.answer(2, FetcherResult.Success("newer"))
            awaitData("newer", refreshing = false)
            assertEquals(2, fetches.count)
        }
    }

    @Test
    fun mustBeFreshStream_fetchesAgain_andAcceptsAWriteDuringTheSecondFetch() =
        withStore { store, handle ->
            store.observe(Freshness.MustBeFresh) {
                assertIs<StoreResult.Loading>(awaitItem())
                handle.confirm("written 1")
                fetches.answer(1, FetcherResult.Success("old"))
                runCurrent()
                expectNoEvents()

                handle.confirm("written 2")
                fetches.answer(2, FetcherResult.Success("written 1"))
                awaitData("written 2", refreshing = false)
                runCurrent()
                expectNoEvents()
                assertEquals(2, fetches.count)

                store.invalidate(key)
                assertIs<StoreResult.Loading>(awaitItem())
                fetches.answer(3, FetcherResult.Success("newer"))
                awaitData("newer", refreshing = false)
            }
        }

    /** Otherwise the stream would show no value until the writes stop. */
    @Test
    fun streamThatWithholdsStaleValues_showsTheWritesAfterTwoDroppedAnswers() = runTest {
        for (freshness in listOf(Freshness.MustBeFresh, Freshness.MaxAge(1.hours))) {
            val fetches = GatedFetcher()
            val store = open(fetches)
            try {
                val handle = assertNotNull(store.runtime()).writeHandle
                store.observe(freshness) {
                    assertIs<StoreResult.Loading>(awaitItem())
                    for (number in 1..4) {
                        handle.applyAcknowledgement(key, "written $number", etag = null)
                        runCurrent()
                        fetches.answer(number, FetcherResult.Success("old $number"))
                        runCurrent()
                    }
                    awaitData("written 2", refreshing = true, isStale = true)
                    awaitData("written 3", refreshing = true, isStale = true)
                    awaitData("written 4", refreshing = true, isStale = true)

                    fetches.answer(5, FetcherResult.Success("newer"))
                    awaitData("newer", refreshing = false)
                    store.invalidate(key)
                    assertIs<StoreResult.Loading>(awaitItem())
                    assertEquals(6, fetches.count)
                }
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun mustBeFreshStreamWithAHiddenValue_stopsFetchingAfterTwoDroppedAnswers() = runTest {
        val store =
            open {
                overlay(
                    object : Overlay<TestKey, String> {
                        override fun apply(
                            key: TestKey,
                            base: String?,
                        ): String? = null

                        override val changes: Flow<StoreKey> = emptyFlow()
                    },
                )
            }
        try {
            val handle = assertNotNull(store.runtime()).writeHandle
            store.observe(Freshness.MustBeFresh) {
                assertIs<StoreResult.Loading>(awaitItem())
                for (number in 1..2) {
                    handle.confirm("written $number")
                    fetches.answer(number, FetcherResult.Success("old"))
                    runCurrent()
                }
                assertEquals(2, fetches.count)

                store.invalidate(key)
                runCurrent()
                assertEquals(3, fetches.count)
                expectNoEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun openMustBeFreshStream_acceptsAConfirmedWriteDuringALaterFetch() = withStore { store, handle ->
        store.observe(Freshness.MustBeFresh) {
            assertIs<StoreResult.Loading>(awaitItem())
            fetches.answer(1, FetcherResult.Success("first"))
            awaitData("first", refreshing = false)
            store.invalidate(key)
            assertIs<StoreResult.Loading>(awaitItem())

            handle.confirm("written")
            awaitData("written", refreshing = false)
            fetches.answer(2, FetcherResult.Success("first"))
            runCurrent()
            expectNoEvents()
            assertEquals(2, fetches.count)
        }
    }

    @Test
    fun overlayThatHidesTheWrite_stopsReportingAFetch() = runTest {
        val store =
            open {
                overlay(
                    object : Overlay<TestKey, String> {
                        override fun apply(
                            key: TestKey,
                            base: String?,
                        ): String = "draft"

                        override val changes: Flow<StoreKey> = emptyFlow()
                    },
                )
            }
        try {
            store.observe(Freshness.CachedOrFetch) {
                assertIs<StoreResult.Loading>(awaitItem())
                awaitData("draft", refreshing = true)
                assertNotNull(store.runtime()).writeHandle.confirm("written")
                runCurrent()
                expectNoEvents()

                fetches.answer(1, FetcherResult.Success("old"))
                awaitData("draft", refreshing = false)
                runCurrent()
                expectNoEvents()
                assertEquals(1, fetches.count)
            }
        } finally {
            store.close()
        }
    }

    /** Neither stream waits for the fetch, so neither would learn that its answer was dropped. */
    @Test
    fun streamThatDoesNotWaitForTheFetch_reportsNoFetchWithTheWrite() = withStore { store, handle ->
        val read = async { store.get(key) }
        runCurrent()
        store.observe(Freshness.LocalOnly) {
            assertIs<StoreError.Missing>(assertIs<StoreResult.Error>(awaitItem()).error)
            handle.confirm("written")
            awaitData("written", refreshing = false)

            store.observe(Freshness.CachedOrFetch) { awaitData("written", refreshing = false) }

            fetches.answer(1, FetcherResult.Success("old"))
            assertEquals("written", read.await())
            runCurrent()
            expectNoEvents()
        }
    }

    /** [StoreWriteHandle.apply] keeps the stale mark, but this stream doesn't fetch for it again. */
    @Test
    fun streamThatDoesNotWaitForTheFetch_reportsNoFetchForAStaleKey() = withStore { store, handle ->
        handle.confirm("first")
        store.observe(Freshness.CachedOrFetch) {
            awaitData("first", refreshing = false)
            store.invalidate(key)
            runCurrent()
            fetches.answer(1, FetcherResult.Error(IllegalStateException("offline")))
            assertIs<StoreResult.Error>(awaitItem())

            val read = async { store.get(key, Freshness.MustBeFresh) }
            runCurrent()
            handle.apply(key, "written")
            awaitData("written", refreshing = false)

            fetches.answer(2, FetcherResult.Success("old"))
            runCurrent()
            expectNoEvents()
            fetches.answer(3, FetcherResult.Success("newer"))
            assertEquals("newer", read.await())
            awaitData("newer", refreshing = false)
        }
    }

    private suspend fun StoreWriteHandle<TestKey, String>.confirm(value: String) =
        applyAcknowledgement(key, value, "written-etag", captureFreshness(key))

    /** Collects on a queued dispatcher, because Turbine's own one would change the task order. */
    private suspend fun Store<TestKey, String>.observe(
        freshness: Freshness,
        validate: suspend ReceiveTurbine<StoreResult<String>>.() -> Unit,
    ) {
        val queued = StandardTestDispatcher(checkNotNull(currentCoroutineContext()[TestCoroutineScheduler]))
        stream(key, freshness).flowOn(queued).test {
            validate()
            cancelAndIgnoreRemainingEvents()
        }
    }

    private suspend fun ReceiveTurbine<StoreResult<String>>.awaitData(
        value: String,
        refreshing: Boolean,
        isStale: Boolean? = null,
    ) {
        val data = assertIs<StoreResult.Data<String>>(awaitItem())
        assertEquals(value, data.value)
        assertEquals(refreshing, data.refreshing, "refreshing of '$value'")
        if (isStale != null) assertEquals(isStale, data.isStale, "isStale of '$value'")
    }

    private fun TestScope.open(
        fetcher: Fetcher<TestKey, String> = fetches,
        configure: StoreBuilder<TestKey, String>.() -> Unit = {},
    ): Store<TestKey, String> {
        return store {
            fetcher(fetcher)
            dispatcher(StandardTestDispatcher(testScheduler))
            configure()
        }
    }

    private fun withStore(
        block: suspend TestScope.(Store<TestKey, String>, StoreWriteHandle<TestKey, String>) -> Unit,
    ) = runTest {
        val store = open()
        try {
            block(store, assertNotNull(store.runtime()).writeHandle)
        } finally {
            store.close()
        }
    }

    /** Each fetch waits until the test answers it. */
    private class GatedFetcher : Fetcher<TestKey, String> {
        val etags = mutableListOf<String?>()
        val count: Int get() = answers.size
        private val answers = mutableListOf<CompletableDeferred<FetcherResult<String>>>()

        override suspend fun fetch(
            key: TestKey,
            etag: String?,
        ): FetcherResult<String> {
            val answer = CompletableDeferred<FetcherResult<String>>()
            etags += etag
            answers += answer
            return answer.await()
        }

        fun answer(
            number: Int,
            result: FetcherResult<String>,
        ) {
            answers[number - 1].complete(result)
        }
    }
}
