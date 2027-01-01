@file:OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)

package org.mobilenativefoundation.store6.core.internal

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreBuilder
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.TestKey
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.WallClock
import org.mobilenativefoundation.store6.core.seam.runtime
import org.mobilenativefoundation.store6.core.store
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The engine can replace the envelope of a value without changing the value, for example after
 * another caller's NotModified answer. An open stream of a store with an overlay must go on.
 */
class OverlayStreamRecoveryTest {
    private val key = TestKey("recovery")

    @Test
    fun laterFetchFails_streamReportsTheError() = runTest {
        var fetches = 0
        val overlay = SuffixOverlay()
        val store = virtualTimeStore(overlay) {
            fetcherOfResult {
                when (++fetches) {
                    1 -> FetcherResult.Success("v1", etag = "etag")
                    2 -> FetcherResult.NotModified("etag")
                    else -> FetcherResult.Error(IllegalStateException("The server is offline."))
                }
            }
        }
        val shown = collect(store)
        delay(10)
        assertEquals("v1", store.get(key, Freshness.MustBeFresh))
        delay(10)

        store.invalidate(key)
        delay(10)
        assertEquals(listOf("v1", "Error"), shown)

        overlay.change("+edit")
        delay(10)
        assertEquals(listOf("v1", "Error", "v1+edit"), shown)
        store.close()
    }

    @Test
    fun answerArrivesBeforeTheStreamShowsItsOwnFetch_streamShowsThatValue() = runTest {
        var fetches = 0
        val bookkeeper = InMemoryBookkeeper()
        val overlay = SuffixOverlay()
        val store = virtualTimeStore(overlay) {
            fetcherOfResult {
                val fetch = ++fetches
                delay(1)
                if (fetch <= 2) FetcherResult.Success("v$fetch", etag = "etag") else FetcherResult.NotModified("etag")
            }
            bookkeeper(
                object : Bookkeeper by bookkeeper {
                    override suspend fun status(key: StoreKey): KeyStatus? {
                        delay(20)
                        return bookkeeper.status(key)
                    }
                },
            )
        }
        val shown = collect(store)
        delay(500)
        assertEquals(listOf("v1"), shown)

        backgroundScope.launch { store.invalidate(key) }
        delay(20)
        assertEquals("v2", store.get(key, Freshness.MustBeFresh))
        delay(500)
        assertEquals(listOf("v1", "v2"), shown)

        overlay.change("+edit")
        delay(10)
        assertEquals(listOf("v1", "v2", "v2+edit"), shown)
        store.close()
    }

    /** The reader reports a new row late, so the stream still holds the old value when the fetch fails. */
    @Test
    fun fetchFailsBeforeTheReaderReportsANewRow_streamReportsTheError() = runTest {
        var fetches = 0
        val rows = MutableSharedFlow<String?>(replay = 1).also { check(it.tryEmit("v1")) }
        val store = virtualTimeStore(SuffixOverlay()) {
            fetcherOfResult {
                if (++fetches <= 2) {
                    FetcherResult.NotModified("etag")
                } else {
                    FetcherResult.Error(IllegalStateException("The server is offline."))
                }
            }
            persistence(
                object : SourceOfTruth<TestKey, String> {
                    override fun reader(key: TestKey): Flow<String?> = rows

                    override suspend fun write(key: TestKey, value: String) {
                        backgroundScope.launch {
                            delay(200)
                            rows.emit(value)
                        }
                    }

                    override suspend fun delete(key: TestKey) = rows.emit(null)

                    override suspend fun deleteNamespace(namespace: StoreNamespace) = rows.emit(null)

                    override suspend fun deleteAll() = rows.emit(null)
                },
            )
        }
        val shown = collect(store)
        delay(10)
        checkNotNull(store.runtime()).writeHandle.apply(key, "v2")
        delay(10)
        assertEquals("v2", store.get(key, Freshness.MustBeFresh))
        delay(10)

        store.invalidate(key)
        delay(10)
        assertEquals(listOf("v1", "Error"), shown)
        store.close()
    }

    private fun TestScope.collect(store: Store<TestKey, String>): List<String> {
        val shown = mutableListOf<String>()
        backgroundScope.launch {
            store.stream(key).collect { result ->
                when (result) {
                    is StoreResult.Data -> shown += result.value
                    is StoreResult.Error -> shown += "Error"
                    else -> Unit
                }
            }
        }
        return shown
    }

    /** A delivery loop that never suspends would hang the test, so the clock ends it with a failure. */
    private fun TestScope.virtualTimeStore(
        overlay: Overlay<TestKey, String>,
        configure: StoreBuilder<TestKey, String>.() -> Unit,
    ): Store<TestKey, String> {
        var clockReads = 0
        return store {
            dispatcher(StandardTestDispatcher(testScheduler))
            overlay(overlay)
            wallClock(
                object : WallClock {
                    override fun nowEpochMillis(): Long {
                        check(++clockReads < MAX_CLOCK_READS) { "The stream is in an endless loop." }
                        return testScheduler.currentTime
                    }
                },
            )
            configure()
        }
    }

    private class SuffixOverlay : Overlay<TestKey, String> {
        private var suffix = ""
        override val changes = MutableSharedFlow<StoreKey>()

        override fun apply(key: TestKey, base: String?): String? = base?.plus(suffix)

        suspend fun change(suffix: String) {
            this.suffix = suffix
            changes.emit(TestKey("recovery"))
        }
    }

    private companion object {
        const val MAX_CLOCK_READS = 20_000
    }
}
