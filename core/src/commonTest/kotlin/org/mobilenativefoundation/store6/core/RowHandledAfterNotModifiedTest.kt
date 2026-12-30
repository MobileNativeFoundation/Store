package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.DefaultFreshnessValidator
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.KeyEngine
import org.mobilenativefoundation.store6.core.internal.KeyId
import org.mobilenativefoundation.store6.core.internal.ResultFetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.WallClock
import kotlin.test.Test
import kotlin.test.assertEquals

/** The engine handles the row of a save only after another caller's fetch answered "not modified". */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class RowHandledAfterNotModifiedTest {
    private val key = TestKey("1")

    @Test
    fun confirmFreshAfterTheAnswer_stillShowsTheRow() =
        forEachOverlay { engine, source, results ->
            val handleRows = holdRows()
            val write = backgroundScope.launch { engine.applyWrite("v2") }
            runCurrent()
            source.report("v2")
            source.finishWrite()
            write.join()

            assertEquals("v2", engine.get(Freshness.MustBeFresh))
            engine.confirmFresh("etag")
            handleRows.complete(Unit)
            advanceTimeBy(SETTLE)

            assertEquals(listOf("v1", "v2"), results)
        }

    /** The second report arrives after the write returned and before the engine has recorded that. */
    @Test
    fun secondReportOfTheRowAsTheWriteEnds_isShown() =
        forEachOverlay { engine, source, results ->
            val handleRows = holdRows()
            val write = backgroundScope.launch { engine.applyWrite("v2") }
            runCurrent()
            source.report("v2")
            // The engine reads the clock while it holds the lock that both the report and the end of
            // the write need.
            onNextClockRead = {
                val report = backgroundScope.launch { source.report("v2") }
                testScheduler.runCurrent()
                source.finishWrite()
                testScheduler.runCurrent()
                assertEquals(true, report.isCompleted && !write.isCompleted)
            }
            assertEquals("v1", engine.get(Freshness.LocalOnly))
            write.join()

            assertEquals("v2", engine.get(Freshness.MustBeFresh))
            handleRows.complete(Unit)
            advanceTimeBy(SETTLE)

            assertEquals(listOf("v1", "v2"), results)
        }

    private var handleRows = CompletableDeferred(Unit)
    private var onNextClockRead: (() -> Unit)? = null

    private fun holdRows() = CompletableDeferred<Unit>().also { handleRows = it }

    private fun forEachOverlay(
        test: suspend TestScope.(KeyEngine<TestKey, String>, ReportingSource, List<String>) -> Unit,
    ) = runTest {
        for (overlay in listOf(null, PassThroughOverlay)) {
            val source = ReportingSource()
            handleRows = CompletableDeferred(Unit)
            val engineScope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            val engine =
                KeyEngine(
                    key = key,
                    keyId = KeyId.from(key),
                    fetcher = ResultFetcher { FetcherResult.NotModified() },
                    sot = source,
                    bookkeeper = InMemoryBookkeeper(),
                    validator = DefaultFreshnessValidator,
                    wallClock =
                        object : WallClock {
                            override fun nowEpochMillis(): Long {
                                onNextClockRead?.also { onNextClockRead = null }?.invoke()
                                return 0L
                            }
                        },
                    engineScope = engineScope,
                    beforeReaderRecordMappingTestGate = { handleRows.await() },
                    overlay = overlay,
                )
            source.finishWrite()
            engine.applyWrite("v1")
            source.holdWrites()
            val results = mutableListOf<String>()
            backgroundScope.launch {
                engine.stream(Freshness.LocalOnly).collect { if (it is StoreResult.Data) results += it.value }
            }
            advanceTimeBy(SETTLE)
            assertEquals(listOf("v1"), results)
            try {
                test(engine, source, results)
            } catch (failure: AssertionError) {
                throw AssertionError("overlay = ${overlay != null}: ${failure.message}", failure)
            }
            engineScope.cancel()
        }
    }

    /** Reports the rows that the test tells it to report. A write ends when the test says so. */
    private class ReportingSource : SingleRowTestSourceOfTruth<String> {
        private var row: String? = null
        private val reports = MutableSharedFlow<String?>()
        private var writeEnd = CompletableDeferred<Unit>()

        suspend fun report(value: String) = reports.emit(value)

        fun finishWrite() {
            writeEnd.complete(Unit)
        }

        fun holdWrites() {
            writeEnd = CompletableDeferred()
        }

        override fun reader(key: TestKey): Flow<String?> = reports.onSubscription { emit(row) }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            row = value
            writeEnd.await()
        }

        override suspend fun delete(key: TestKey) {
            row = null
        }
    }

    private object PassThroughOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base
    }

    private companion object {
        const val SETTLE = 5_000L
    }
}
