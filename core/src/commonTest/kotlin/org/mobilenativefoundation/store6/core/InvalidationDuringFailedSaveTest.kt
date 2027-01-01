package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The app invalidates while the bookkeeper saves a success, and the bookkeeper then throws. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class InvalidationDuringFailedSaveTest {
    private val key = TestKey("1")

    @Test
    fun invalidate_causesAFetch() = causesAFetch { invalidate(key) }

    @Test
    fun invalidateNamespace_causesAFetch() = causesAFetch { invalidateNamespace(key.namespace) }

    @Test
    fun invalidateAll_causesAFetch() = causesAFetch { invalidateAll() }

    private fun causesAFetch(callInvalidation: suspend Store<TestKey, String>.() -> Unit) = runTest {
        val records = InMemoryBookkeeper()
        var saves = 0
        var fetches = 0
        val store = store<TestKey, String> {
            dispatcher(StandardTestDispatcher(testScheduler))
            fetcher { "value ${++fetches}" }
            bookkeeper(object : Bookkeeper by records {
                override suspend fun recordSuccess(key: StoreKey, meta: StoreMeta) {
                    delay(20)
                    records.recordSuccess(key, meta)
                    if (++saves == 1) error("The connection closed after the commit.")
                }
            })
        }
        val results = mutableListOf<StoreResult<String>>()
        backgroundScope.launch { store.stream(key).collect { results += it } }
        delay(10)

        store.callInvalidation()
        delay(5_000)

        assertEquals("value 2", assertIs<StoreResult.Data<String>>(results.last()).value)
        assertEquals("value 2", store.get(key))
        assertEquals(2, fetches)
        store.close()
    }
}
