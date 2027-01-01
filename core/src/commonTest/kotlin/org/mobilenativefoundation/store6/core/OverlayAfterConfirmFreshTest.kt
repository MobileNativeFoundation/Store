package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.hours

/** An open stream follows the overlay, however often the value was confirmed without a new row. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class OverlayAfterConfirmFreshTest {
    private val key = TestKey("1")

    private enum class Event { NotModified, ConfirmFresh, SameRow }

    private val policies =
        listOf(
            Freshness.LocalOnly,
            Freshness.CachedOrFetch,
            Freshness.StaleIfError,
            Freshness.MustBeFresh,
            Freshness.MaxAge(1.hours),
        )

    @Test
    fun laterOverlayChange_isShownAfterEachOrderOfConfirmations() =
        runTest {
            val orders =
                listOf(
                    listOf(Event.NotModified, Event.ConfirmFresh),
                    listOf(Event.ConfirmFresh, Event.NotModified),
                    listOf(Event.NotModified, Event.NotModified, Event.ConfirmFresh),
                    listOf(Event.NotModified, Event.ConfirmFresh, Event.ConfirmFresh),
                    listOf(Event.NotModified, Event.SameRow, Event.ConfirmFresh),
                )
            for (freshness in policies) {
                for (order in orders) {
                    for (savedBefore in listOf(false, true)) {
                        val run = Run(this, savedBefore)
                        run.open(freshness)
                        advanceTimeBy(SETTLE)
                        for (event in order) {
                            run.send(event)
                            advanceTimeBy(SETTLE)
                        }
                        run.assertShowsOverlayChange("$freshness, $order, savedBefore = $savedBefore")
                    }
                }
            }
        }

    @Test
    fun laterOverlayChange_isShownAfterAnAnswerWhileTheStreamOpens() =
        runTest {
            for (freshness in policies) {
                for (answerDelay in 0L..4L) {
                    val run = Run(this)
                    run.open(freshness)
                    advanceTimeBy(answerDelay)
                    run.send(Event.NotModified)
                    advanceTimeBy(SETTLE)
                    run.send(Event.ConfirmFresh)
                    advanceTimeBy(SETTLE)
                    run.assertShowsOverlayChange("$freshness, answer after $answerDelay ms")
                }
            }
        }

    private inner class Run(
        private val scope: TestScope,
        /** The row is there before the store starts, so no fetch returns the value. */
        private val savedBefore: Boolean = false,
    ) {
        private var fetches = if (savedBefore) 1 else 0
        private val overlay = SuffixOverlay()
        private val source = RepeatingSource(if (savedBefore) "v1" else null)
        private val values = mutableListOf<String>()
        private val store =
            store<TestKey, String> {
                dispatcher(StandardTestDispatcher(scope.testScheduler))
                persistence(source)
                bookkeeper(SlowStatusBookkeeper())
                fetcherOfResult {
                    if (++fetches == 1) {
                        FetcherResult.Success("v1", etag = "etag")
                    } else {
                        FetcherResult.NotModified("etag")
                    }
                }
                overlay(overlay)
            }

        suspend fun open(freshness: Freshness) {
            store.get(key, if (savedBefore) Freshness.LocalOnly else Freshness.CachedOrFetch)
            scope.backgroundScope.launch {
                store.stream(key, freshness).collect { if (it is StoreResult.Data) values += it.value }
            }
        }

        suspend fun send(event: Event) {
            when (event) {
                Event.NotModified -> store.get(key, Freshness.MustBeFresh)
                Event.ConfirmFresh -> assertNotNull(store.runtime()).writeHandle.confirmFresh(key, "etag")
                Event.SameRow -> source.repeatRow()
            }
        }

        fun assertShowsOverlayChange(case: String) {
            overlay.change(" (edited)")
            scope.advanceTimeBy(SETTLE)
            assertEquals("v1 (edited)", values.lastOrNull(), "$case: $values")
            store.close()
        }
    }

    /** Takes 1 ms to read the status, as a database does. */
    private class SlowStatusBookkeeper(
        private val records: Bookkeeper = InMemoryBookkeeper(),
    ) : Bookkeeper by records {
        override suspend fun status(key: StoreKey): KeyStatus? = records.status(key).also { delay(1) }
    }

    /** Can report its row again without a change. */
    private class RepeatingSource(private var row: String?) : SingleRowTestSourceOfTruth<String> {
        private val reports = MutableSharedFlow<String?>(extraBufferCapacity = 8)

        override fun reader(key: TestKey): Flow<String?> = reports.onSubscription { emit(row) }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            row = value
            repeatRow()
        }

        override suspend fun delete(key: TestKey) {
            row = null
            repeatRow()
        }

        suspend fun repeatRow() = reports.emit(row)
    }

    private class SuffixOverlay : Overlay<TestKey, String> {
        private var suffix = ""
        override val changes = MutableSharedFlow<StoreKey>(extraBufferCapacity = 1)

        fun change(newSuffix: String) {
            suffix = newSuffix
            changes.tryEmit(TestKey("1"))
        }

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base?.plus(suffix)
    }

    private companion object {
        const val SETTLE = 1_000L
    }
}
