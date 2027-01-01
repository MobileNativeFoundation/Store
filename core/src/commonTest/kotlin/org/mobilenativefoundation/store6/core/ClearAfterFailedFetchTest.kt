package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The app clears a key right after an open stream emitted the error of a failed fetch. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class ClearAfterFailedFetchTest {
    private val key = TestKey("1")

    @Test
    fun openStream_fetchesOnceAfterTheClear() = runTest {
        for (freshness in listOf(Freshness.CachedOrFetch, Freshness.StaleIfError, Freshness.MustBeFresh)) {
            val records = InMemoryBookkeeper()
            var fetches = 0
            val store = store<TestKey, String> {
                dispatcher(StandardTestDispatcher(testScheduler))
                persistence(SlowDeleteSource())
                bookkeeper(object : Bookkeeper by records {
                    override suspend fun status(key: StoreKey): KeyStatus? {
                        delay(10)
                        return records.status(key)
                    }
                })
                fetcher {
                    delay(5)
                    val number = ++fetches
                    if (number == 2) error("The server is not available.")
                    "value $number"
                }
            }
            val results = mutableListOf<StoreResult<String>>()
            var clears = 0
            backgroundScope.launch {
                store.stream(key, freshness).collect { result ->
                    results += result
                    if (result is StoreResult.Error && ++clears == 1) {
                        this@runTest.launch { store.clear(key) }
                    }
                }
            }
            delay(1_000)
            store.invalidate(key)
            delay(1_000)

            assertEquals(1, clears, "$freshness: $results")
            assertEquals(3, fetches, "$freshness: $results")
            assertEquals("value 3", assertIs<StoreResult.Data<String>>(results.last()).value, "$freshness")
            store.close()
        }
    }

    @Test
    fun readsDuringTheClear_doNotWaitForIt() = runTest {
        val started = CompletableDeferred<Unit>()
        var fetches = 0
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            persistence(SlowDeleteSource(onDelete = { started.complete(Unit) }))
            fetcher { "value ${++fetches}" }
        }
        store.get(key)
        store.invalidate(key)
        val clear = launch { store.clear(key) }
        started.await()

        assertEquals("value 1", store.get(key))
        assertEquals("value 1", assertIs<StoreResult.Data<String>>(store.stream(key).first()).value)

        assertTrue(clear.isActive)
        clear.join()
        store.close()
    }

    /** Reports the deleted row at once, but [delete] returns later. */
    private class SlowDeleteSource(private val onDelete: () -> Unit = {}) : SingleRowTestSourceOfTruth<String> {
        private val row = MutableStateFlow<String?>(null)

        override fun reader(key: TestKey): Flow<String?> = row

        override suspend fun write(
            key: TestKey,
            value: String,
        ) {
            row.value = value
        }

        override suspend fun delete(key: TestKey) {
            row.value = null
            onDelete()
            delay(50)
        }
    }
}
