package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.mobilenativefoundation.store6.core.seam.WallClock
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** The server confirms a value while the overlay hides it, and the overlay then shows it again. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class WithdrawnDeleteAfterNotModifiedTest {
    private val key = TestKey("1")

    private enum class Confirmation { Refetch, OtherRead, ConfirmFresh }

    @Test
    fun valueIsShownAgain() =
        runTest {
            val steps = Confirmation.entries
            val orders = steps.map { listOf(it) } + steps.flatMap { first -> steps.map { listOf(first, it) } }
            for (freshness in POLICIES) {
                for (order in orders) {
                    for (withSecondStream in listOf(false, true)) {
                        valueIsShownAgain(freshness, order, withSecondStream)
                    }
                }
            }
        }

    /** The answer to another caller comes while the stream reads the status for its own refetch. */
    @Test
    fun valueIsShownAgain_afterAnAnswerThatEndsTheStreamsOwnRefetch() =
        runTest {
            for (freshness in POLICIES) {
                for (gap in 0L..15L) {
                    val records = InMemoryBookkeeper()
                    val overlay = ChangingOverlay()
                    var fetches = 0
                    val store =
                        store<TestKey, String> {
                            dispatcher(StandardTestDispatcher(testScheduler))
                            bookkeeper(
                                object : Bookkeeper by records {
                                    override suspend fun status(key: StoreKey): KeyStatus? =
                                        records.status(key).also { delay(10) }
                                },
                            )
                            fetcherOfResult {
                                if (++fetches == 1) FetcherResult.Success("v1") else FetcherResult.NotModified()
                            }
                            overlay(overlay)
                        }
                    store.get(key)
                    val results = mutableListOf<String>()
                    backgroundScope.launch { store.stream(key, freshness).collect { results += name(it) } }
                    advanceTimeBy(SETTLE)
                    overlay.change { null }
                    advanceTimeBy(SETTLE)
                    backgroundScope.launch { runCatching { store.get(key, Freshness.MustBeFresh) } }
                    advanceTimeBy(gap)
                    store.invalidate(key)
                    advanceTimeBy(SETTLE)
                    overlay.change { it }
                    advanceTimeBy(SETTLE)

                    assertEquals("v1", results.last { it != "Revalidated" }, "$freshness, $gap ms: $results")
                    store.close()
                }
            }
        }

    /** The answer comes 50 minutes after the save, and the change is withdrawn 20 minutes later. */
    @Test
    fun valueShownAgain_hasTheAgeOfTheConfirmation() =
        runTest {
            for (freshness in POLICIES) {
                for ((optimistic, invalidates) in listOf(null to false, null to true, "edited" to false)) {
                    val overlay = ChangingOverlay()
                    var fetches = 0
                    val store =
                        store<TestKey, String> {
                            dispatcher(StandardTestDispatcher(testScheduler))
                            wallClock(
                                object : WallClock {
                                    override fun nowEpochMillis(): Long = testScheduler.currentTime
                                },
                            )
                            fetcherOfResult {
                                if (++fetches == 1) FetcherResult.Success("v1") else FetcherResult.NotModified()
                            }
                            overlay(overlay)
                        }
                    store.get(key)
                    var last: StoreResult.Data<String>? = null
                    backgroundScope.launch {
                        store.stream(key, freshness).collect { if (it is StoreResult.Data) last = it }
                    }
                    advanceTimeBy(SETTLE)
                    overlay.change { optimistic }
                    advanceTimeBy(50.minutes)
                    if (invalidates) store.invalidate(key)
                    runCatching { store.get(key, Freshness.MustBeFresh) }
                    advanceTimeBy(20.minutes)
                    last = null
                    overlay.change { it }
                    advanceTimeBy(SETTLE)

                    val case = "$freshness, optimistic = $optimistic, invalidates = $invalidates"
                    val shown = assertNotNull(last, case)
                    assertEquals(20L, shown.age.inWholeMinutes, case)
                    assertFalse(shown.isStale, case)
                    store.close()
                }
            }
        }

    private suspend fun TestScope.valueIsShownAgain(
        freshness: Freshness,
        order: List<Confirmation>,
        withSecondStream: Boolean,
    ) {
        var fetches = 0
        val overlay = ChangingOverlay()
        val store =
            store<TestKey, String> {
                dispatcher(StandardTestDispatcher(testScheduler))
                fetcherOfResult {
                    delay(20)
                    if (++fetches == 1) FetcherResult.Success("v1", etag = "etag") else FetcherResult.NotModified()
                }
                overlay(overlay)
            }
        store.get(key)
        val results = mutableListOf<String>()
        backgroundScope.launch { store.stream(key, freshness).collect { results += name(it) } }
        if (withSecondStream) backgroundScope.launch { store.stream(key).collect {} }
        advanceTimeBy(SETTLE)

        overlay.change { null }
        advanceTimeBy(SETTLE)
        for (confirmation in order) {
            when (confirmation) {
                Confirmation.Refetch -> store.invalidate(key)
                // The overlay hides the value from this read, but the answer still confirms it.
                Confirmation.OtherRead -> runCatching { store.get(key, Freshness.MustBeFresh) }
                Confirmation.ConfirmFresh ->
                    assertNotNull(store.runtime()).writeHandle.confirmFresh(key, "etag")
            }
            advanceTimeBy(SETTLE)
        }
        overlay.change { it }
        advanceTimeBy(SETTLE)

        val case = "$freshness, $order, withSecondStream = $withSecondStream: $results"
        assertEquals("v1", results.last { it != "Revalidated" }, case)
        store.close()
    }

    private fun name(result: StoreResult<String>): String =
        when (result) {
            is StoreResult.Data -> result.value
            is StoreResult.Loading -> "Loading"
            is StoreResult.Revalidated -> "Revalidated"
            is StoreResult.Error -> "Error"
        }

    /** Hides or edits the value, as a queued delete or update does. */
    private class ChangingOverlay : Overlay<TestKey, String> {
        private var apply: (String?) -> String? = { it }
        override val changes = MutableSharedFlow<StoreKey>(extraBufferCapacity = 1)

        fun change(newApply: (String?) -> String?) {
            apply = newApply
            changes.tryEmit(TestKey("1"))
        }

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = apply(base)
    }

    private companion object {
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
