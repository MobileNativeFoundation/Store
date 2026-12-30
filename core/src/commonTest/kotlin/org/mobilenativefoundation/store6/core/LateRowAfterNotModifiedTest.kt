package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.DefaultFreshnessValidator
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.KeyEngine
import org.mobilenativefoundation.store6.core.internal.KeyId
import org.mobilenativefoundation.store6.core.internal.ResultFetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.hours

/**
 * Another caller's fetch answers "not modified" for a saved value before the reader reports the row
 * of that value to an open stream.
 */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class LateRowAfterNotModifiedTest {
    private val key = TestKey("1")

    @Test
    fun writtenValue_isShownWhenTheReaderReportsIt() =
        forEachStream { freshness, overlay ->
            val source = LateSourceOfTruth()
            // The first answer is the value that the stream shows. LocalOnly gets it from `get`.
            val store = open(source, overlay) { if (it == 1) success("v1") else FetcherResult.NotModified() }
            assertEquals("v1", store.get(key))
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            results.clear()

            source.reportTime = REPORT_TIME
            assertNotNull(store.runtime()).writeHandle.apply(key, "v2")
            assertEquals("v2", store.get(key, Freshness.MustBeFresh))
            assertEquals(emptyList(), results)
            advanceTimeBy(SETTLE)

            assertEquals(listOf("v2"), results)
            store.close()
        }

    @Test
    fun fetchedValue_isShownWhenTheReaderReportsIt() =
        forEachStream { freshness, overlay ->
            val source = LateSourceOfTruth()
            val store = open(source, overlay) { if (it <= 2) success("v$it") else FetcherResult.NotModified() }
            assertEquals("v1", store.get(key))
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            val shownBefore = results.last()
            results.clear()

            source.reportTime = REPORT_TIME
            // A MustBeFresh stream already fetched v2.
            val saved = if (freshness == Freshness.MustBeFresh) "v2" else store.get(key, Freshness.MustBeFresh)
            assertEquals(saved, store.get(key, Freshness.MustBeFresh))
            advanceTimeBy(SETTLE)

            assertEquals("v2", results.lastOrNull() ?: shownBefore)
            store.close()
        }

    /** The stream's own "not modified" answer confirms a value that the stream has not shown. */
    @Test
    fun ownNotModifiedAnswer_showsTheSavedValueFirst() =
        forEachStream(
            listOf(Freshness.CachedOrFetch, Freshness.StaleIfError, Freshness.MustBeFresh, Freshness.MaxAge(1.hours)),
        ) { freshness, overlay ->
            val source = LateSourceOfTruth()
            val store = open(source, overlay) { if (it == 1) success("v1") else FetcherResult.NotModified() }
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            assertEquals(listOf("Loading", "v1"), results)
            results.clear()

            source.reportTime = REPORT_TIME
            assertNotNull(store.runtime()).writeHandle.apply(key, "v2")
            assertEquals("v2", store.get(key, Freshness.MustBeFresh))
            store.invalidate(key)
            advanceTimeBy(REPORT_TIME / 2)
            val beforeTheRow = results.toList()
            advanceTimeBy(SETTLE)

            assertEquals(listOf("v2", "Revalidated"), beforeTheRow.filter { it != "Loading" && it != "v1" })
            assertEquals(beforeTheRow, results)
            store.close()
        }

    /** The overlay applies to the saved instance, so the stream has to accept it for later changes. */
    @Test
    fun equalWrittenValue_keepsTheStreamOnTheOverlay() =
        forEachStream(overlays = { listOf(QueuedWriteOverlay()) }) { freshness, overlay ->
            val source = LateSourceOfTruth()
            val store = open(source, overlay) { if (it == 1) success("v1") else FetcherResult.NotModified() }
            assertEquals("v1", store.get(key))
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)

            source.reportTime = REPORT_TIME
            assertNotNull(store.runtime()).writeHandle.apply(key, charArrayOf('v', '1').concatToString())
            assertEquals("v1", store.get(key, Freshness.MustBeFresh))
            advanceTimeBy(SETTLE)
            assertEquals("v1", results.last { it != "Revalidated" })
            (overlay as QueuedWriteOverlay).queue("queued")
            advanceTimeBy(SETTLE)

            assertEquals("queued", results.last())
            store.close()
        }

    @Test
    fun rowThatIsLateBecauseTheReaderFailed_isShown() =
        forEachStream { freshness, overlay ->
            val source = LateSourceOfTruth()
            val store = open(source, overlay) { if (it == 1) success("v1") else FetcherResult.NotModified() }
            assertEquals("v1", store.get(key))
            val results = collect(store, freshness)
            advanceTimeBy(SETTLE)
            results.clear()

            source.readerFails.value = true
            advanceTimeBy(SETTLE)
            assertEquals(listOf("Error"), results)
            assertNotNull(store.runtime()).writeHandle.apply(key, "v2")
            assertEquals("v2", store.get(key, Freshness.MustBeFresh))
            source.readerFails.value = false
            advanceTimeBy(SETTLE)

            assertEquals(listOf("Error", "v2"), results)
            store.close()
        }

    /** The reader reports the row during the save, but the engine handles it after the answer. */
    @Test
    fun rowThatTheEngineHandlesAfterTheAnswer_isShown() =
        runTest {
            for (overlay in listOf(null, PassThroughOverlay)) {
                val source = LateSourceOfTruth()
                var handleRows = CompletableDeferred(Unit)
                val engineScope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
                val engine =
                    KeyEngine(
                        key = key,
                        keyId = KeyId.from(key),
                        fetcher = ResultFetcher { FetcherResult.NotModified() },
                        sot = source,
                        bookkeeper = InMemoryBookkeeper(),
                        validator = DefaultFreshnessValidator,
                        wallClock = FakeWallClock(now = 0L),
                        engineScope = engineScope,
                        beforeReaderRecordMappingTestGate = { handleRows.await() },
                        overlay = overlay,
                    )
                engine.applyWrite("v1")
                val results = mutableListOf<String>()
                backgroundScope.launch { engine.stream(Freshness.LocalOnly).collect { results += name(it) } }
                advanceTimeBy(SETTLE)
                assertEquals(listOf("v1"), results)

                handleRows = CompletableDeferred()
                source.saveTime = 1L
                engine.applyWrite("v2")
                assertEquals("v2", engine.get(Freshness.MustBeFresh))
                handleRows.complete(Unit)
                advanceTimeBy(SETTLE)

                assertEquals(listOf("v1", "v2"), results, "overlay = ${overlay != null}")
                engineScope.cancel()
            }
        }

    private fun forEachStream(
        policies: List<Freshness> = POLICIES,
        overlays: () -> List<Overlay<TestKey, String>?> = { listOf(null, PassThroughOverlay) },
        test: suspend TestScope.(Freshness, Overlay<TestKey, String>?) -> Unit,
    ) = runTest {
        for (freshness in policies) {
            for (overlay in overlays()) {
                try {
                    test(freshness, overlay)
                } catch (failure: AssertionError) {
                    throw AssertionError("$freshness, overlay = ${overlay != null}: ${failure.message}", failure)
                }
            }
        }
    }

    private fun TestScope.open(
        source: SourceOfTruth<TestKey, String>,
        overlay: Overlay<TestKey, String>?,
        answer: (fetch: Int) -> FetcherResult<String>,
    ): Store<TestKey, String> {
        var fetches = 0
        return store {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcherOfResult { answer(++fetches) }
            persistence(source)
            overlay?.let { overlay(it) }
        }
    }

    private fun TestScope.collect(
        store: Store<TestKey, String>,
        freshness: Freshness,
    ): MutableList<String> {
        val results = mutableListOf<String>()
        backgroundScope.launch {
            store.stream(key, freshness).collect { results += name(it) }
        }
        return results
    }

    private fun name(result: StoreResult<String>): String =
        when (result) {
            is StoreResult.Data -> result.value
            is StoreResult.Loading -> "Loading"
            is StoreResult.Revalidated -> "Revalidated"
            is StoreResult.Error -> "Error"
        }

    private fun success(value: String) = FetcherResult.Success(value, etag = "etag")

    /** Reports each row [reportTime] ms after it was written, as a database that queries again does. */
    private class LateSourceOfTruth : SingleRowTestSourceOfTruth<String> {
        var reportTime = 0L
        var saveTime = 0L
        val readerFails = MutableStateFlow(false)
        private val row = MutableStateFlow(Row(null))

        override fun reader(key: TestKey): Flow<String?> =
            combine(row, readerFails) { row, fails ->
                check(!fails) { "reader outage" }
                row.value
            }.onEach { delay(reportTime) }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            row.value = Row(value)
            delay(saveTime)
        }

        override suspend fun delete(key: TestKey) {
            row.value = Row(null)
        }

        /** Has no `equals`, so the reader also reports a row that repeats the last value. */
        private class Row(val value: String?)
    }

    private object PassThroughOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base
    }

    private class QueuedWriteOverlay : Overlay<TestKey, String> {
        private var queued: String? = null
        override val changes = MutableSharedFlow<StoreKey>(extraBufferCapacity = 1)

        fun queue(value: String) {
            queued = value
            changes.tryEmit(TestKey("1"))
        }

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = queued ?: base
    }

    private companion object {
        const val REPORT_TIME = 200L

        /** Longer than the time after which the store reads a failed reader again. */
        const val SETTLE = 5_000L

        val POLICIES =
            listOf(
                Freshness.CachedOrFetch,
                Freshness.StaleIfError,
                Freshness.LocalOnly,
                Freshness.MustBeFresh,
                Freshness.MaxAge(1.hours),
            )
    }
}
