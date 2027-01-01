package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.runtime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** The server answers "not modified" before the stream has shown a value. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class FirstValueAfterNotModifiedTest {
    private val key = TestKey("1")
    private val clock = FakeWallClock(now = 0L)

    /** The policies that withhold the resident value until the server confirms it. */
    @Test
    fun firstAnswerNotModified_showsTheConfirmedValue() =
        runTest {
            for (freshness in listOf(Freshness.MustBeFresh, Freshness.MaxAge(Duration.ZERO))) {
                for (overlay in listOf(null, PassThroughOverlay)) {
                    val store = open(LateSource(), overlay) { FetcherResult.NotModified() }
                    assertNotNull(store.runtime()).writeHandle.apply(key, "v1")
                    clock.now += 1L // Otherwise the value is not older than zero.

                    val results = mutableListOf<String>()
                    val stream = backgroundScope.launch { store.stream(key, freshness).collect { results += name(it) } }
                    advanceTimeBy(100)
                    stream.cancel()

                    assertEquals(
                        listOf("Loading", "v1", "Revalidated"),
                        results,
                        "$freshness, overlay = ${overlay != null}",
                    )
                    store.close()
                }
            }
        }

    /** The first fetch failed, and the source reports the row of a later save late. */
    @Test
    fun valueSavedAfterAFailedFetch_isShownBeforeItsConfirmation() =
        runTest {
            val policies =
                listOf(Freshness.CachedOrFetch, Freshness.StaleIfError, Freshness.MaxAge(1.hours))
            for (freshness in policies) {
                for (overlay in listOf(null, PassThroughOverlay)) {
                    val source = LateSource()
                    var online = false
                    val store =
                        open(source, overlay) {
                            if (online) FetcherResult.NotModified() else FetcherResult.Error(IllegalStateException("offline"))
                        }
                    val results = mutableListOf<String>()
                    backgroundScope.launch { store.stream(key, freshness).collect { results += name(it) } }
                    advanceTimeBy(100)

                    online = true
                    source.reportMillis = 200L
                    assertNotNull(store.runtime()).writeHandle.apply(key, "v1")
                    store.get(key, Freshness.MustBeFresh)
                    store.invalidate(key)
                    advanceTimeBy(5_000)

                    val case = "$freshness, overlay = ${overlay != null}: $results"
                    assertEquals("v1", results.first { it != "Loading" && it != "Error" }, case)
                    store.close()
                }
            }
        }

    private fun TestScope.open(
        source: LateSource,
        overlay: Overlay<TestKey, String>?,
        answer: () -> FetcherResult<String>,
    ): Store<TestKey, String> =
        store {
            dispatcher(StandardTestDispatcher(testScheduler))
            wallClock(clock)
            fetcherOfResult { answer() }
            persistence(source)
            overlay?.let { overlay(it) }
        }

    private fun name(result: StoreResult<String>): String =
        when (result) {
            is StoreResult.Data -> result.value
            is StoreResult.Loading -> "Loading"
            is StoreResult.Revalidated -> "Revalidated"
            is StoreResult.Error -> "Error"
        }

    /** Reports each row [reportMillis] after it was written. */
    private class LateSource : SingleRowTestSourceOfTruth<String> {
        private val row = MutableStateFlow<String?>(null)
        var reportMillis = 0L

        override fun reader(key: TestKey): Flow<String?> = row.onEach { delay(reportMillis) }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            row.value = value
        }

        override suspend fun delete(key: TestKey) {
            row.value = null
        }
    }

    private object PassThroughOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base
    }
}
