package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.seam.Overlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours

/** The overlay adds a value while the first fetch of a stream still runs. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class HiddenOverlayCreateTest {
    private val key = TestKey("1")

    @Test
    fun createDuringTheFirstFetch_isShownByEveryStream() =
        runTest {
            for (first in POLICIES) {
                for (second in POLICIES) {
                    val overlay = CreatingOverlay()
                    val store = open(overlay)
                    val firstResults = collect(store, first)
                    val secondResults = collect(store, second)

                    overlay.change("draft")
                    runCurrent()
                    assertEquals("draft", firstResults.last(), "$first before $second")
                    assertEquals("draft", secondResults.last(), "$second after $first")

                    overlay.change("draft 2")
                    runCurrent()
                    assertEquals("draft 2", firstResults.last(), "$first before $second")
                    assertEquals("draft 2", secondResults.last(), "$second after $first")
                    store.close()
                }
            }
        }

    private fun TestScope.open(overlay: Overlay<TestKey, String>): Store<TestKey, String> =
        store {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcher { awaitCancellation() }
            overlay(overlay)
        }

    private fun TestScope.collect(
        store: Store<TestKey, String>,
        freshness: Freshness,
    ): List<String> {
        val results = mutableListOf<String>()
        backgroundScope.launch {
            store.stream(key, freshness).collect {
                results += if (it is StoreResult.Data) it.value else it.toString()
            }
        }
        runCurrent()
        return results
    }

    private class CreatingOverlay : Overlay<TestKey, String> {
        private var created: String? = null
        override val changes = MutableSharedFlow<StoreKey>(extraBufferCapacity = 1)

        fun change(value: String) {
            created = value
            changes.tryEmit(TestKey("1"))
        }

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base ?: created
    }

    private companion object {
        val POLICIES =
            listOf(
                Freshness.CachedOrFetch,
                Freshness.StaleIfError,
                Freshness.MustBeFresh,
                Freshness.MaxAge(1.hours),
            )
    }
}
