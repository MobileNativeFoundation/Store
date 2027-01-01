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
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store.store5.StoreReadRequest
import org.mobilenativefoundation.store.store5.StoreReadResponse
import org.mobilenativefoundation.store6.core.store
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.mobilenativefoundation.store.store5.SourceOfTruth as Store5SourceOfTruth

/** Opens streams on sources of truth whose rows do not read back equal to the written value. */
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
                "reads a cache that is updated late" to { id -> cache.map { it[id]?.let(toValue) } },
            )
        }
    }

    /** Checks that streams of two keys fetch once each, report no error and end with the saved row. */
    private fun <V : Any> check(
        toValue: TestScope.(String) -> V,
        toName: (V) -> String,
        fetched: TestScope.(String) -> V = toValue,
        isRow: (V) -> Boolean = { true },
    ): TestResult =
        runTest {
            val readers = Table(emptyMap()).readers { toValue(it) }.keys
            for (reader in readers) {
                for (initial in listOf(emptyMap(), mapOf(1 to "old"), mapOf(1 to "server"))) {
                    for (serverValue in listOf<(Int) -> String>({ "server" }, { "server $it" })) {
                        val table = Table(initial)
                        backgroundScope.launch { table.updateCache() }
                        val fetches = mutableMapOf<Int, Int>()
                        val store =
                            store<UserKey, V> {
                                fetcher { key ->
                                    delay(10)
                                    fetches[key.id] = (fetches[key.id] ?: 0) + 1
                                    fetched(serverValue(fetches.getValue(key.id)))
                                }
                                persistence(
                                    Store5SourceOfTruth
                                        .of(
                                            reader = table.readers { toValue(it) }.getValue(reader),
                                            writer = { id: Int, name: String -> table.write(id, name) },
                                        ).asStore6SourceOfTruth(USERS, UserKey::id, toName),
                                )
                                dispatcher(StandardTestDispatcher(testScheduler))
                                parentScope(backgroundScope)
                            }.asStore5Store(::UserKey)
                        val responses = listOf(1, 2).associateWith { mutableListOf<StoreReadResponse<V>>() }
                        val collections =
                            responses.map { (id, responses) ->
                                launch {
                                    val request = StoreReadRequest.cached(id, refresh = false)
                                    store.stream(request).collect { responses += it }
                                }
                            }

                        advanceTimeBy(5_000)

                        collections.forEach { it.cancel() }
                        for ((id, all) in responses) {
                            val case = "Key $id, a reader that $reader, rows $initial, ${serverValue(1)}: $all"
                            assertEquals(1, fetches[id], case)
                            assertTrue(all.none { it is StoreReadResponse.Error }, case)
                            val shown = assertNotNull(all.mapNotNull { it.dataOrNull() }.lastOrNull(), case)
                            assertEquals(serverValue(1), toName(shown), case)
                            assertTrue(isRow(shown), case)
                        }
                    }
                }
            }
        }

    @Test
    fun valueWithoutEquality() = check({ Plain(it) }, Plain::name)

    @Test
    fun arrayInADataClass() = check({ listOf(it) to it.encodeToByteArray() }, { it.first.single() })

    @Test
    fun columnFromAnotherTable() =
        check(
            toValue = { it to "favorite" },
            toName = { it.first },
            fetched = { it to "" },
            isRow = { it.second == "favorite" },
        )

    @Test
    fun rowThatIsEqualButCanComeLate() = check({ it }, { it })

    @Test
    fun fieldThatChangesWithEveryRead(): TestResult {
        var reads = 0
        return check({ it to reads++ }, { it.first })
    }

    @Test
    fun clockThatShowsSeconds() = check({ it to currentTime / 1_000 }, { it.first })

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
            assertEquals(0, responses.count { it is StoreReadResponse.Error }, "$responses")
            assertEquals("server", responses.last().dataOrNull(), "$responses")
        }

    /** Checks the last value that a stream shows if [save] or [read] change the row. */
    private fun checkShown(
        expected: Set<String>,
        initial: String,
        server: (Int) -> String,
        read: (String) -> String? = { it },
        save: (old: String?, new: String) -> String = { _, new -> new },
        maxFetches: Int = 1,
    ): TestResult =
        runTest {
            val readers = Table(emptyMap()).readers { it }.keys
            for (reader in readers) {
                for (writeMillis in listOf(0L, 5L)) {
                    val table = Table(mapOf(1 to initial))
                    backgroundScope.launch { table.updateCache() }
                    val rows = table.readers { it }.getValue(reader)
                    var fetches = 0
                    val store =
                        store<UserKey, String> {
                            fetcher {
                                delay(10)
                                fetches += 1
                                server(fetches)
                            }
                            persistence(
                                Store5SourceOfTruth
                                    .of(
                                        reader = { id: Int -> rows(id).map { row -> row?.let(read) } },
                                        writer = { id: Int, name: String ->
                                            table.write(id, save(table.rows[id], name))
                                            delay(writeMillis)
                                        },
                                    ).asStore6SourceOfTruth(USERS, UserKey::id) { it },
                            )
                            dispatcher(StandardTestDispatcher(testScheduler))
                            parentScope(backgroundScope)
                        }.asStore5Store(::UserKey)
                    val responses = mutableListOf<StoreReadResponse<String>>()
                    val collection =
                        launch {
                            store.stream(StoreReadRequest.cached(1, refresh = false)).collect { responses += it }
                        }

                    advanceTimeBy(5_000)

                    collection.cancel()
                    val case = "A reader that $reader, a write of $writeMillis ms: $responses"
                    assertTrue(fetches in 1..maxFetches, "$case: $fetches fetches")
                    assertTrue(responses.none { it is StoreReadResponse.Error }, case)
                    assertTrue(responses.mapNotNull { it.dataOrNull() }.last() in expected, case)
                }
            }
        }

    @Test
    fun columnThatShortensTheValueToTheOldRow() =
        checkShown(expected = setOf("a"), initial = "a", server = { "a$it" }, save = { _, new -> new.take(1) })

    @Test
    fun writerThatKeepsTheOldRow() =
        checkShown(expected = setOf("new"), initial = "new", server = { "old $it" }, save = { old, new -> old ?: new })

    /** The stream shows the value of the server, because the source has no row for it. */
    @Test
    fun queryThatHidesTheSavedRow() =
        checkShown(
            expected = setOf("blocked 1", "blocked 2"),
            initial = "active",
            server = { "blocked $it" },
            read = { row -> row.takeIf { it == "active" } },
            maxFetches = 2,
        )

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

    @Test
    fun twoStoresWithOneSourceOfTruth() =
        runTest {
            for (queryMillis in listOf(0L, 3L, 20L)) {
                val rows = MutableStateFlow(emptyMap<Int, String>())
                val source =
                    Store5SourceOfTruth
                        .of(
                            reader = { id: Int -> rows.map { it[id] }.onStart { delay(queryMillis) } },
                            writer = { id: Int, name: String -> rows.update { it + (id to name.uppercase()) } },
                        ).asStore6SourceOfTruth(USERS, UserKey::id) { it }
                var fetches = 0
                val collections =
                    listOf(10L, 11L).map { fetchMillis ->
                        val store =
                            store<UserKey, String> {
                                fetcher {
                                    delay(fetchMillis)
                                    fetches += 1
                                    "server"
                                }
                                persistence(source)
                                dispatcher(StandardTestDispatcher(testScheduler))
                                parentScope(backgroundScope)
                            }.asStore5Store(::UserKey)
                        launch { store.stream(StoreReadRequest.cached(1, refresh = false)).collect {} }
                    }

                advanceTimeBy(5_000)

                collections.forEach { it.cancel() }
                // The save of one store can look like a change by other code to the other one.
                assertTrue(fetches in 2..3, "A query of $queryMillis ms: $fetches fetches")
            }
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
}
