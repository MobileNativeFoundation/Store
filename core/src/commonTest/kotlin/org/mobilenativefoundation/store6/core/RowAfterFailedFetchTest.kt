package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours

/** The source of truth reports a row, or that the row is gone, after the fetch for it has failed. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class RowAfterFailedFetchTest {
    private val key = TestKey("1")

    @Test
    fun clear_endsOnTheError() = runTest {
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.StaleIfError)) {
            for (overlay in listOf(null, PassThroughOverlay)) {
                val source = SlowSource(reportMillis = 20)
                val stream = open(source, freshness, statusMillis = 5, successfulFetches = 2, overlay = overlay)

                launch { stream.store.invalidate(key) }
                delay(25)
                launch { stream.store.invalidate(key) }
                delay(12)
                stream.store.clear(key)

                stream.assertEndsOnError("$freshness, overlay = ${overlay != null}")
            }
        }
    }

    @Test
    fun otherWriterSavesTwice_endsOnTheError() = runTest {
        for (freshness in listOf(Freshness.MaxAge(1.hours), Freshness.MustBeFresh)) {
            for (secondRow in listOf("other 2", null)) {
                val source = SlowSource(reportMillis = 0)
                val stream = open(source, freshness, statusMillis = 20, successfulFetches = 1)

                source.save("other 1")
                delay(30)
                source.save(secondRow)

                stream.assertEndsOnError("$freshness, second row $secondRow")
            }
        }
    }

    @Test
    fun withdrawnCreate_emitsTheErrorOnce() = runTest {
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.MaxAge(1.hours))) {
            val source = SlowSource(reportMillis = 0)
            val overlay = CreateOverlay()
            val stream = open(source, freshness, statusMillis = 0, successfulFetches = 0, overlay = overlay)
            val before = stream.results.size
            assertEquals("created", assertIs<StoreResult.Data<String>>(stream.results.last()).value)

            overlay.created = null
            overlay.changes.emit(key)
            source.save(null)
            delay(2_000)

            val after = stream.results.drop(before)
            assertEquals(1, after.count { it is StoreResult.Error }, "$freshness: $after")
            assertIs<StoreResult.Error>(after.last(), "$freshness: $after")
            stream.store.close()
        }
    }

    private class OpenStream(
        val store: Store<TestKey, String>,
        val results: List<StoreResult<String>>,
    )

    private suspend fun OpenStream.assertEndsOnError(case: String) {
        delay(2_000)
        assertIs<StoreResult.Error>(results.last(), "$case: $results")
        store.close()
    }

    /** Opens a stream and waits. All fetches after the first [successfulFetches] fail. */
    private suspend fun TestScope.open(
        source: SlowSource,
        freshness: Freshness,
        statusMillis: Long,
        successfulFetches: Int,
        overlay: Overlay<TestKey, String>? = null,
    ): OpenStream {
        val records = InMemoryBookkeeper()
        var fetches = 0
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            persistence(source)
            overlay?.let { overlay(it) }
            bookkeeper(object : Bookkeeper by records {
                override suspend fun status(key: StoreKey): KeyStatus? {
                    delay(statusMillis)
                    return records.status(key)
                }

                override suspend fun recordSuccess(
                    key: StoreKey,
                    meta: StoreMeta,
                ) {
                    delay(1)
                    records.recordSuccess(key, meta)
                }
            })
            fetcher { if (++fetches <= successfulFetches) "value $fetches" else error("The server is not available.") }
        }
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key, freshness).collect { results += it } }
        delay(200)
        return OpenStream(store, results)
    }

    /** Reports each row [reportMillis] late. */
    private class SlowSource(private val reportMillis: Long) : SingleRowTestSourceOfTruth<String> {
        private val changes = MutableSharedFlow<String?>(extraBufferCapacity = 100)
        private var row: String? = null

        suspend fun save(value: String?) {
            row = value
            changes.emit(value)
        }

        override fun reader(key: TestKey): Flow<String?> =
            changes.onSubscription { emit(row) }.onEach { delay(reportMillis) }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            delay(1)
            save(value)
            delay(1)
        }

        override suspend fun delete(key: TestKey) {
            save(null)
            delay(1)
        }
    }

    private object PassThroughOverlay : Overlay<TestKey, String> {
        override val changes: Flow<StoreKey> = emptyFlow()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base
    }

    private class CreateOverlay : Overlay<TestKey, String> {
        var created: String? = "created"
        override val changes = MutableSharedFlow<StoreKey>(extraBufferCapacity = 1)

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = base ?: created
    }
}
