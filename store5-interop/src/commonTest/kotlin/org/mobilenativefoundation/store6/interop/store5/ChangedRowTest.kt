@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.interop.store5

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store.store5.StoreReadRequest
import org.mobilenativefoundation.store.store5.StoreReadResponse
import org.mobilenativefoundation.store6.core.store
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.mobilenativefoundation.store.store5.SourceOfTruth as Store5SourceOfTruth

/**
 * Opens a stream on sources of truth whose rows do not read back equal to the written value. A store
 * on such a source fetches without a pause unless the adapter rejects the write.
 */
class ChangedRowTest {
    private class Plain(
        val name: String,
    )

    private class Table(
        initial: Map<Int, String>,
    ) {
        val version = MutableStateFlow(0)
        var rows = initial

        /** A copy of the rows that is 5 ms behind them while [updateCache] runs. */
        private val cache = MutableStateFlow(initial)

        suspend fun updateCache() {
            version.collect {
                delay(5)
                cache.value = rows
            }
        }

        fun write(
            id: Int,
            name: String,
        ) {
            rows += id to name
            version.update { it + 1 }
        }

        fun <V> readers(toValue: (String) -> V): Map<String, (Int) -> Flow<V?>> {
            val live = { id: Int -> version.map { rows[id]?.let(toValue) } }
            return mapOf(
                "reads once" to { id -> flow { emit(rows[id]?.let(toValue)) } },
                "emits after every change" to live,
                "emits distinct rows" to { id -> live(id).distinctUntilChanged() },
                "emits late" to { id -> live(id).onEach { delay(10) } },
                LATE_CACHE to { id -> cache.map { it[id]?.let(toValue) } },
            )
        }
    }

    private fun <V : Any> check(
        toValue: (String) -> V,
        toName: (V) -> String,
        fetched: (String) -> V = toValue,
        readers: Set<String> = Table(emptyMap()).readers(toValue).keys,
        alwaysDiffers: Boolean = true,
        maxFetches: Int = 3,
    ): TestResult =
        runTest {
            for (reader in readers) {
                for (initial in listOf(emptyMap(), mapOf(1 to "old"), mapOf(1 to "server"))) {
                    for (serverValue in listOf<(Int) -> String>({ "server" }, { "server $it" })) {
                        val table = Table(initial)
                        backgroundScope.launch { table.updateCache() }
                        var fetches = 0
                        var errors = 0
                        val store =
                            store<UserKey, V> {
                                fetcher {
                                    delay(10)
                                    fetches += 1
                                    fetched(serverValue(fetches))
                                }
                                persistence(
                                    Store5SourceOfTruth
                                        .of(
                                            reader = table.readers(toValue).getValue(reader),
                                            writer = { id: Int, name: String -> table.write(id, name) },
                                        ).asStore6SourceOfTruth(USERS, UserKey::id, toName),
                                )
                                dispatcher(StandardTestDispatcher(testScheduler))
                                parentScope(backgroundScope)
                            }.asStore5Store(::UserKey)
                        val collection =
                            launch {
                                store.stream(StoreReadRequest.cached(1, refresh = false)).collect {
                                    if (it is StoreReadResponse.Error) errors += 1
                                }
                            }

                        advanceTimeBy(5_000)

                        collection.cancel()
                        val case = "A reader that $reader, rows $initial, ${serverValue(1)}"
                        assertTrue(fetches in 1..maxFetches, "$case: $fetches fetches")
                        if (alwaysDiffers && reader != LATE_CACHE) assertTrue(errors > 0, "$case: no error")
                    }
                }
            }
        }

    @Test
    fun valueWithoutEquality() = check(::Plain, Plain::name)

    @Test
    fun arrayInADataClass() = check({ listOf(it) to it.encodeToByteArray() }, { it.first.single() })

    @Test
    fun columnFromAnotherTable() = check(toValue = { "$it + favorite" }, toName = { it }, fetched = { it })

    @Test
    fun rowThatIsNotThereYetWhenTheWriteReturns() =
        check(toValue = { it }, toName = { it }, readers = setOf(LATE_CACHE))

    @Test
    fun fieldThatChangesWithEveryRead(): TestResult {
        var reads = 0
        return check({ it to reads++ }, { it.first })
    }

    /**
     * Like a clock that shows the same time to reads that follow each other closely. Some writes read
     * back equal, and a later read then looks like a change by other code. So the number of fetches
     * depends on the number of reads.
     */
    @Test
    fun fieldThatChangesWithSomeReads(): TestResult {
        var reads = 0
        return check({ it to reads++ / 3 }, { it.first }, alwaysDiffers = false, maxFetches = 4)
    }

    /** The first row equals the fetched value, but the write changes the row. */
    @Test
    fun rowThatOnlyChangesWithTheWrite() =
        runTest {
            val table = Table(mapOf(1 to "Server"))
            var fetches = 0
            val store =
                store<UserKey, String> {
                    fetcher {
                        delay(10)
                        fetches += 1
                        "Server"
                    }
                    persistence(
                        Store5SourceOfTruth
                            .of(
                                reader = table.readers { it }.getValue("emits late"),
                                writer = { id: Int, name: String -> table.write(id, name.lowercase()) },
                            ).asStore6SourceOfTruth(USERS, UserKey::id) { it },
                    )
                    dispatcher(StandardTestDispatcher(testScheduler))
                    parentScope(backgroundScope)
                }.asStore5Store(::UserKey)
            val responses = mutableListOf<StoreReadResponse<String>>()
            backgroundScope.launch {
                store.stream(StoreReadRequest.cached(1, refresh = false)).collect { responses += it }
            }

            advanceTimeBy(5_000)

            assertEquals(1, fetches, "$responses")
            assertEquals(1, responses.count { it is StoreReadResponse.Error }, "$responses")
            assertEquals("server", responses.last().dataOrNull(), "$responses")
        }

    @Test
    fun severalFetchesBeforeALateCacheIsUpdated() =
        runTest {
            val rows = MutableStateFlow(mapOf(1 to "old"))
            val cache = MutableStateFlow(rows.value)
            backgroundScope.launch { rows.collectLateBy(50) { cache.value = it } }
            var fetches = 0
            val store =
                store<UserKey, String> {
                    fetcher {
                        delay(20)
                        fetches += 1
                        "server $fetches"
                    }
                    persistence(
                        Store5SourceOfTruth
                            .of(
                                reader = { id: Int -> cache.map { it[id] } },
                                writer = { id: Int, name: String -> rows.update { it + (id to name) } },
                            ).asStore6SourceOfTruth(USERS, UserKey::id) { it },
                    )
                    dispatcher(StandardTestDispatcher(testScheduler))
                    parentScope(backgroundScope)
                }.asStore5Store(::UserKey)
            backgroundScope.launch { store.stream(StoreReadRequest.cached(1, refresh = false)).collect {} }
            repeat(2) {
                backgroundScope.launch { store.stream(StoreReadRequest.fresh(1)).collect {} }
                advanceTimeBy(30)
            }

            advanceTimeBy(5_000)

            assertTrue(fetches in 2..4, "$fetches fetches")
        }

    private suspend fun <T> Flow<T>.collectLateBy(
        millis: Long,
        action: (T) -> Unit,
    ) = coroutineScope {
        collect { value ->
            launch {
                delay(millis)
                action(value)
            }
        }
    }

    private companion object {
        const val LATE_CACHE = "reads a cache that is updated late"
    }
}
