package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.DefaultFreshnessValidator
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.KeyEngine
import org.mobilenativefoundation.store6.core.internal.KeyId
import org.mobilenativefoundation.store6.core.internal.ResultFetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The store saves a server deletion while a stream handles a row from before the deletion. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class DeletionDuringRowDeliveryTest {
    private val key = TestKey("1")
    private val source = RepeatingSource()
    private val results = mutableListOf<StoreResult<String>>()
    private var fetches = 0

    @Test
    fun deletedRow_emitsOneMissingErrorAndFetchesOnce() = runTest {
        deleteWhileStreamHandlesRow()

        val error = assertIs<StoreResult.Error>(results.last())
        assertIs<StoreError.Missing>(error.error)
        assertEquals(1, results.count { it is StoreResult.Error }, "$results")
        assertEquals(2, fetches)
    }

    @Test
    fun rowThatAnotherWriterSavedAfterTheDeletion_isFetchedAgain() = runTest {
        deleteWhileStreamHandlesRow(afterDeletion = { source.save("value 1") })

        assertEquals("value 3", assertIs<StoreResult.Data<String>>(results.last()).value)
        assertEquals(1, results.count { it is StoreResult.Error }, "$results")
        assertEquals(3, fetches)
    }

    /** The server deletes the value with the second fetch. */
    private suspend fun TestScope.deleteWhileStreamHandlesRow(afterDeletion: () -> Unit = {}) {
        var deliveryIsSlow = false
        val engine =
            KeyEngine(
                key = key,
                keyId = KeyId.from(key),
                fetcher =
                    ResultFetcher<TestKey, String> {
                        val number = ++fetches
                        delay(10)
                        if (number == 2) FetcherResult.Deleted else FetcherResult.Success("value $number")
                    },
                sot = source,
                bookkeeper = InMemoryBookkeeper(),
                validator = DefaultFreshnessValidator,
                wallClock = FakeWallClock(now = 0L),
                engineScope = backgroundScope,
                afterReaderRecordResolutionTestGate = {
                    if (deliveryIsSlow) {
                        deliveryIsSlow = false
                        delay(100)
                        afterDeletion()
                    }
                },
            )
        backgroundScope.launch { engine.stream(Freshness.CachedOrFetch).collect { results += it } }
        delay(1_000)
        assertEquals("value 1", assertIs<StoreResult.Data<String>>(results.last()).value)

        engine.invalidate()
        delay(1)
        deliveryIsSlow = true
        source.save("value 1")
        delay(1_000)
    }

    /** One row. Every save is reported, also an equal one. */
    private class RepeatingSource : SingleRowTestSourceOfTruth<String> {
        private val rows = MutableStateFlow<Pair<Int, String?>>(0 to null)

        fun save(value: String?) = rows.update { it.first + 1 to value }

        override fun reader(key: TestKey): Flow<String?> = rows.map { it.second }

        override suspend fun write(
            key: TestKey,
            value: String,
        ) = save(value)

        override suspend fun delete(key: TestKey) = save(null)
    }
}
