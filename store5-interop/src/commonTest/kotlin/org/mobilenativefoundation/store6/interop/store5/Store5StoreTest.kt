@file:OptIn(
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    org.mobilenativefoundation.store.core5.ExperimentalStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.interop.store5

import app.cash.turbine.test
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store.store5.StoreBuilder
import org.mobilenativefoundation.store.store5.StoreReadRequest
import org.mobilenativefoundation.store.store5.StoreReadResponse
import org.mobilenativefoundation.store.store5.StoreReadResponseOrigin
import org.mobilenativefoundation.store.store5.impl.extensions.fresh
import org.mobilenativefoundation.store.store5.impl.extensions.get
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.store
import org.mobilenativefoundation.store6.testing.FakeBookkeeper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.mobilenativefoundation.store.store5.Fetcher as Store5Fetcher
import org.mobilenativefoundation.store.store5.FetcherResult as Store5FetcherResult
import org.mobilenativefoundation.store.store5.SourceOfTruth as Store5SourceOfTruth
import org.mobilenativefoundation.store.store5.Store as Store5

/** Sends Store 5 requests to a Store 6 store, and to a real Store 5 store for comparison. */
class Store5StoreTest {
    private class Api {
        var fetches = 0
        /** The result for the number of this fetch. `null` completes the flow without a result. */
        var result: suspend (Int) -> Store5FetcherResult<String>? = { Store5FetcherResult.Data("value $it") }

        val fetcher: Store5Fetcher<Int, String> =
            Store5Fetcher.ofResultFlow {
                flow {
                    delay(10)
                    fetches += 1
                    result(fetches)?.let { emit(it) }
                }
            }

        fun fail() {
            result = { Store5FetcherResult.Error.Exception(IllegalArgumentException("down $it")) }
        }

        fun emitNothing() {
            result = { null }
        }
    }

    private fun TestScope.store6(
        api: Api,
        table: UserTable,
    ): Store<UserKey, String> =
        store {
            fetcher(api.fetcher.asStore6Fetcher(UserKey::id) { it })
            persistence(table.live().adapted())
            dispatcher(StandardTestDispatcher(testScheduler))
            parentScope(backgroundScope)
        }

    private fun TestScope.view(
        api: Api,
        table: UserTable = UserTable(),
    ): Store5<Int, String> = store6(api, table).asStore5Store(::UserKey)

    private fun TestScope.store5(
        api: Api,
        source: Store5SourceOfTruth<Int, UserRow, String> = UserTable().live(),
    ): Store5<Int, String> =
        StoreBuilder
            .from(
                fetcher = api.fetcher,
                sourceOfTruth =
                    Store5SourceOfTruth.of(
                        reader = source::reader,
                        writer = { id: Int, name: String -> source.write(id, UserRow(name)) },
                        delete = source::delete,
                        deleteAll = source::deleteAll,
                    ),
            ).scope(backgroundScope)
            .build()

    /** The responses of the first second, plus `end` if the flow completes. */
    private suspend fun TestScope.responses(
        store: Store5<Int, String>,
        request: StoreReadRequest<Int>,
    ): List<String> {
        val responses = mutableListOf<String>()
        val collection =
            launch {
                store.stream(request).collect { responses += it.describe() }
                responses += "end"
            }
        advanceTimeBy(1_000)
        collection.cancel()
        return responses
    }

    private fun StoreReadResponse<String>.describe(): String =
        when (this) {
            is StoreReadResponse.Data -> "$value from ${origin.describe()}"
            is StoreReadResponse.Loading -> "loading"
            is StoreReadResponse.NoNewData -> "nothing new from ${origin.describe()}"
            is StoreReadResponse.Error.Exception -> "error ${error.message} from ${origin.describe()}"
            else -> toString()
        }

    private fun StoreReadResponseOrigin.describe(): String =
        when (this) {
            is StoreReadResponseOrigin.Cache -> "memory"
            is StoreReadResponseOrigin.SourceOfTruth -> "disk"
            is StoreReadResponseOrigin.Fetcher -> "fetcher"
            is StoreReadResponseOrigin.Initial -> "initial"
        }

    private enum class State { Empty, OldRow, Fetched }

    private enum class Outcome { Succeeds, Fails, EmitsNothing }

    /** Checks the responses of the view, and of Store 5 where the two differ. */
    private suspend fun TestScope.check(
        state: State,
        outcome: Outcome,
        request: StoreReadRequest<Int>,
        expected: List<String>,
        store5: List<String> = expected,
    ) {
        suspend fun run(create: TestScope.(Api, UserTable) -> Store5<Int, String>): List<String> {
            val api = Api()
            val store = create(api, UserTable(if (state == State.OldRow) mapOf(1 to "old") else emptyMap()))
            if (state == State.Fetched) responses(store, StoreReadRequest.fresh(1))
            when (outcome) {
                Outcome.Succeeds -> Unit
                Outcome.Fails -> api.fail()
                Outcome.EmitsNothing -> api.emitNothing()
            }
            return responses(store, request)
        }
        val scenario = "$request with $state when the fetch $outcome"
        assertEquals(expected, run { api, table -> view(api, table) }, "Store 6 view: $scenario")
        assertEquals(store5, run { api, table -> store5(api, table.live()) }, "Store 5: $scenario")
    }

    @Test
    fun cachedRequests() =
        runTest {
            val request = StoreReadRequest.cached(1, refresh = false)

            check(State.Empty, Outcome.Succeeds, request, listOf("loading", "value 1 from fetcher"))
            check(State.Empty, Outcome.Fails, request, listOf("loading", "error down 1 from fetcher"))
            // Store 6 does not know the age of a row that it did not fetch, so it fetches once.
            check(
                State.OldRow,
                Outcome.Succeeds,
                request,
                expected = listOf("old from disk", "loading", "value 1 from fetcher"),
                store5 = listOf("old from disk"),
            )
            check(
                State.OldRow,
                Outcome.Fails,
                request,
                expected = listOf("old from disk", "loading", "error down 1 from fetcher"),
                store5 = listOf("old from disk"),
            )
            check(
                State.Fetched,
                Outcome.Succeeds,
                request,
                expected = listOf("value 1 from memory"),
                store5 = listOf("value 1 from memory", "value 1 from disk"),
            )
        }

    @Test
    fun cachedRequestsWithRefresh() =
        runTest {
            val request = StoreReadRequest.cached(1, refresh = true)

            check(State.Empty, Outcome.Succeeds, request, listOf("loading", "value 1 from fetcher"))
            check(State.OldRow, Outcome.Succeeds, request, listOf("old from disk", "loading", "value 1 from fetcher"))
            check(State.OldRow, Outcome.Fails, request, listOf("old from disk", "loading", "error down 1 from fetcher"))
            check(
                State.Fetched,
                Outcome.Succeeds,
                request,
                expected = listOf("value 1 from memory", "loading", "value 2 from fetcher"),
                store5 = listOf("value 1 from memory", "value 1 from disk", "loading", "value 2 from fetcher"),
            )
        }

    @Test
    fun skipMemoryRequests() =
        runTest {
            check(
                State.Fetched,
                Outcome.Succeeds,
                StoreReadRequest.skipMemory(1, refresh = false),
                expected = listOf("value 1 from memory"),
                store5 = listOf("value 1 from disk"),
            )
            check(
                State.Fetched,
                Outcome.Succeeds,
                StoreReadRequest.skipMemory(1, refresh = true),
                expected = listOf("value 1 from memory", "loading", "value 2 from fetcher"),
                store5 = listOf("value 1 from disk", "loading", "value 2 from fetcher"),
            )
        }

    @Test
    fun freshRequests() =
        runTest {
            val request = StoreReadRequest.fresh(1)

            check(State.Empty, Outcome.Succeeds, request, listOf("loading", "value 1 from fetcher"))
            check(State.OldRow, Outcome.Succeeds, request, listOf("loading", "value 1 from fetcher"))
            check(State.Fetched, Outcome.Succeeds, request, listOf("loading", "value 2 from fetcher"))
            State.entries.forEach { state ->
                val error = if (state == State.Fetched) "error down 2" else "error down 1"
                check(state, Outcome.Fails, request, listOf("loading", "$error from fetcher"))
            }
        }

    @Test
    fun freshRequestsWithFallback() =
        runTest {
            val request = StoreReadRequest.fresh(1, fallBackToSourceOfTruth = true)

            check(State.Empty, Outcome.Fails, request, listOf("loading", "error down 1 from fetcher"))
            check(
                State.OldRow,
                Outcome.Fails,
                request,
                expected = listOf("loading", "error down 1 from fetcher", "old from memory"),
                store5 = listOf("loading", "error down 1 from fetcher", "old from disk"),
            )
            check(State.Fetched, Outcome.Succeeds, request, listOf("loading", "value 2 from fetcher"))
        }

    @Test
    fun localOnlyRequests() =
        runTest {
            val request = StoreReadRequest.localOnly(1)

            check(State.Empty, Outcome.Succeeds, request, listOf("nothing new from disk"))
            check(State.OldRow, Outcome.Succeeds, request, listOf("old from disk"))
            check(
                State.Fetched,
                Outcome.Succeeds,
                request,
                expected = listOf("value 1 from memory"),
                store5 = listOf("value 1 from memory", "value 1 from disk"),
            )
        }

    @Test
    fun fetcherThatEmitsNothing() =
        runTest {
            val fresh = StoreReadRequest.fresh(1)
            val refresh = StoreReadRequest.cached(1, refresh = true)
            suspend fun check(
                state: State,
                request: StoreReadRequest<Int>,
                expected: List<String>,
                store5: List<String> = expected,
            ) = check(state, Outcome.EmitsNothing, request, expected, store5)

            for (request in listOf(fresh, refresh)) {
                check(
                    State.Empty,
                    request,
                    expected = listOf("loading", "nothing new from disk"),
                    store5 = listOf("loading", "nothing new from fetcher"),
                )
            }
            check(
                State.OldRow,
                fresh,
                expected = listOf("loading", "old from fetcher", "nothing new from fetcher"),
                store5 = listOf("loading", "nothing new from fetcher", "old from disk"),
            )
            check(
                State.OldRow,
                refresh,
                expected = listOf("old from disk", "loading", "nothing new from fetcher"),
                store5 = listOf("old from disk", "loading", "nothing new from fetcher", "old from memory"),
            )
            check(
                State.Fetched,
                fresh,
                expected = listOf("loading", "value 1 from fetcher", "nothing new from fetcher"),
                store5 = listOf("loading", "nothing new from fetcher", "value 1 from memory", "value 1 from disk"),
            )
        }

    @Test
    fun freshRequestThatGotNoNewValueEmitsALaterChange() =
        runTest {
            val api = Api().apply { emitNothing() }
            val table = UserTable(mapOf(1 to "old"))

            view(api, table).stream(StoreReadRequest.fresh(1)).test {
                assertEquals("loading", awaitItem().describe())
                assertEquals("old from fetcher", awaitItem().describe())
                assertEquals("nothing new from fetcher", awaitItem().describe())
                runCurrent()
                expectNoEvents()

                api.fail()
                table.rows.value = mapOf(1 to "from a DAO")

                assertEquals("from a DAO from disk", awaitItem().describe())
                assertEquals("loading", awaitItem().describe())
                assertIs<StoreReadResponse.Error>(awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun freshRequestThatFoundNothingEmitsALaterChange() =
        runTest {
            val api = Api().apply { emitNothing() }
            val table = UserTable()

            view(api, table).stream(StoreReadRequest.fresh(1)).test {
                assertEquals("loading", awaitItem().describe())
                assertEquals("nothing new from disk", awaitItem().describe())
                runCurrent()

                table.rows.value = mapOf(1 to "from a DAO")

                assertEquals("from a DAO from disk", awaitItem().describe())
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun freshRequestEmitsALaterFetchAfterAnError() =
        runTest {
            val api = Api().apply { fail() }
            val store = view(api, UserTable(mapOf(1 to "old")))

            store.stream(StoreReadRequest.fresh(1)).test {
                assertIs<StoreReadResponse.Loading>(awaitItem())
                assertIs<StoreReadResponse.Error.Exception>(awaitItem())
                expectNoEvents()

                api.result = { Store5FetcherResult.Data("value $it") }
                assertEquals("value 2", store.fresh(1))

                assertEquals("value 2 from fetcher", awaitItem().describe())
                cancelAndIgnoreRemainingEvents()
            }
        }

    /** The other caller fetches while this collector is still handling the error. */
    @Test
    fun freshRequestWithASlowCollectorDoesNotMissALaterFetch() =
        runTest {
            val api = Api().apply { fail() }
            val store = view(api, UserTable(mapOf(1 to "old")))
            val responses = mutableListOf<String>()
            backgroundScope.launch {
                store.stream(StoreReadRequest.fresh(1)).collect {
                    responses += it.describe()
                    if (it is StoreReadResponse.Error) delay(500)
                }
            }
            advanceTimeBy(100)

            api.result = { Store5FetcherResult.Data("value $it") }
            store.fresh(1)
            advanceTimeBy(1_000)

            assertEquals(listOf("loading", "error down 1 from fetcher", "value 2 from fetcher"), responses)
        }

    @Test
    fun getAndFreshHelpers() =
        runTest {
            val api = Api()
            val store = view(api)

            assertEquals("value 1", store.get(1))
            assertEquals("value 1", store.get(1))
            assertEquals("value 2", store.fresh(1))

            api.fail()
            val failure = assertFailsWith<IllegalArgumentException> { store.fresh(1) }
            assertEquals("down 3", failure.message)
            assertEquals("value 2", store.get(1))

            // The row is still valid, so the fresh helper returns it, as in Store 5.
            api.emitNothing()
            assertEquals("value 2", store.fresh(1))
        }

    @Test
    fun fetcherErrorsKeepTheirStore5Type() =
        runTest {
            val api = Api()
            val store = view(api)
            suspend fun error() =
                store.stream(StoreReadRequest.fresh(1)).first { it is StoreReadResponse.Error }

            api.result = { Store5FetcherResult.Error.Message("maintenance") }
            assertEquals("maintenance", assertIs<StoreReadResponse.Error.Message>(error()).message)

            api.result = { Store5FetcherResult.Error.Custom(503) }
            assertEquals(503, assertIs<StoreReadResponse.Error.Custom<*>>(error()).error)

            api.result = { withTimeout(5) { awaitCancellation() } }
            assertIs<TimeoutCancellationException>(assertIs<StoreReadResponse.Error.Exception>(error()).error)
        }

    /** Builds a Store 6 view and a Store 5 store on equal sources of truth. */
    private fun TestScope.bothStores(
        api: () -> Api,
        source: () -> Store5SourceOfTruth<Int, UserRow, String>,
    ): Map<String, Store5<Int, String>> =
        mapOf(
            "Store 6 view" to
                store<UserKey, String> {
                    fetcher(api().fetcher.asStore6Fetcher(UserKey::id) { it })
                    persistence(source().adapted())
                    dispatcher(StandardTestDispatcher(testScheduler))
                    parentScope(backgroundScope)
                }.asStore5Store(::UserKey),
            "Store 5" to store5(api(), source()),
        )

    @Test
    fun failedWriteIsReportedAsInStore5() =
        runTest {
            val failure = IllegalStateException("disk full")
            val stores =
                bothStores(::Api) {
                    Store5SourceOfTruth.of(nonFlowReader = { null }, writer = { _, _ -> throw failure })
                }

            stores.forEach { (name, store) ->
                val response =
                    store.stream(StoreReadRequest.cached(1, refresh = false)).first { it is StoreReadResponse.Error }

                val error = assertIs<StoreReadResponse.Error.Exception>(response, name)
                assertIs<StoreReadResponseOrigin.SourceOfTruth>(error.origin, name)
                val exception = assertIs<Store5SourceOfTruth.WriteException>(error.error, name)
                assertEquals<Any?>(1, exception.key, name)
                assertEquals(failure.message, exception.cause?.message, name)
            }
        }

    @Test
    fun failedReadIsReportedAsInStore5() =
        runTest {
            val stores =
                bothStores(::Api) {
                    var reads = 0
                    val table = UserTable()
                    Store5SourceOfTruth.of(
                        nonFlowReader = { id ->
                            reads += 1
                            if (reads == 1) withTimeout(5) { awaitCancellation() }
                            table.rows.value[id]
                        },
                        writer = { id, row: UserRow -> table.rows.value += id to row.name },
                    )
                }

            stores.forEach { (name, store) ->
                val responses = responses(store, StoreReadRequest.cached(1, refresh = false))

                assertTrue("error Failed to read from Source of Truth. key: 1 from disk" in responses, "$name $responses")
                assertEquals("value 1 from fetcher", responses.last(), "$name $responses")
            }
        }

    /** Without the check of the adapter, this store fetches for as long as the stream is open. */
    @Test
    fun rowThatReadsBackDifferentDoesNotCauseEndlessFetches() =
        runTest {
            val api = Api()
            val table = UserTable(mapOf(1 to "old"))
            val store =
                store<UserKey, String> {
                    fetcher(api.fetcher.asStore6Fetcher(UserKey::id) { it })
                    persistence(table.live { id -> table.rows.map { it[id]?.plus(" + favorite") } }.adapted())
                    dispatcher(StandardTestDispatcher(testScheduler))
                    parentScope(backgroundScope)
                }.asStore5Store(::UserKey)

            val responses = responses(store, StoreReadRequest.cached(1, refresh = false))

            assertEquals(
                listOf(
                    "old + favorite from disk",
                    "loading",
                    "error Failed to write value to Source of Truth. key: 1 from disk",
                    "value 1 + favorite from disk",
                ),
                responses,
            )
            assertEquals(1, api.fetches)
        }

    @Test
    fun changeDuringAFetchDoesNotReportLoadingAgain() =
        runTest {
            val tables = mutableListOf<UserTable>()
            val stores = bothStores(::Api) { UserTable(mapOf(1 to "old")).also { tables += it }.live() }

            stores.entries.forEachIndexed { index, (name, store) ->
                store.stream(StoreReadRequest.cached(1, refresh = true)).test {
                    assertEquals("old from disk", awaitItem().describe(), name)
                    assertEquals("loading", awaitItem().describe(), name)
                    tables[index].rows.value = mapOf(1 to "from a DAO")
                    assertEquals("from a DAO from disk", awaitItem().describe(), name)
                    assertEquals("value 1 from fetcher", awaitItem().describe(), name)
                    cancelAndIgnoreRemainingEvents()
                }
            }
        }

    @Test
    fun changeByOtherCodeStartsAFetchThatReplacesIt() =
        runTest {
            val api = Api()
            val table = UserTable()
            val collected = mutableListOf<String>()
            val store = view(api, table)
            backgroundScope.launch {
                store.stream(StoreReadRequest.cached(1, refresh = false)).collect { collected += it.describe() }
            }
            advanceTimeBy(100)

            table.rows.value = mapOf(1 to "from a DAO")
            advanceTimeBy(100)

            assertEquals(
                listOf("loading", "value 1 from fetcher", "from a DAO from disk", "loading", "value 2 from fetcher"),
                collected,
            )
            assertEquals("value 2", table.rows.value[1])
        }

    @Test
    fun localOnlyRequestNeverReportsLoading() =
        runTest {
            for ((name, store) in bothStores(::Api) { UserTable(mapOf(1 to "old")).live() }) {
                store.stream(StoreReadRequest.localOnly(1)).test {
                    assertEquals("old from disk", awaitItem().describe(), name)
                    store.clear(1)
                    assertEquals("nothing new from disk", awaitItem().describe(), name)
                    cancelAndIgnoreRemainingEvents()
                }
            }
        }

    @Test
    fun refreshThatCannotBeRecordedStillReads() =
        runTest {
            val failure = IllegalStateException("bookkeeping failed")
            val store =
                store<UserKey, String> {
                    fetcher { "value" }
                    bookkeeper(FailingMarkBookkeeper(failure))
                    dispatcher(StandardTestDispatcher(testScheduler))
                    parentScope(backgroundScope)
                }.asStore5Store(::UserKey)

            assertEquals(
                listOf("error bookkeeping failed from disk", "loading", "value from fetcher"),
                responses(store, StoreReadRequest.cached(1, refresh = true)),
            )
        }

    @Test
    fun clearReachesBothSides() =
        runTest {
            val api = Api()
            val table = UserTable()
            val store = store6(api, table)
            val view = store.asStore5Store(::UserKey)
            view.fresh(1)
            view.fresh(2)

            view.clear(1)
            assertEquals(setOf(2), table.rows.value.keys)
            assertFailsWith<StoreException> { store.get(UserKey(1), Freshness.LocalOnly) }

            view.clear()
            assertEquals(emptyMap(), table.rows.value)
            assertFailsWith<StoreException> { store.get(UserKey(2), Freshness.LocalOnly) }
        }

    @Test
    fun bothSidesSeeOneFetch() =
        runTest {
            val api = Api()
            val store = store6(api, UserTable())
            val view = store.asStore5Store(::UserKey)

            val old = async { view.get(1) }
            val new = async { store.get(UserKey(1)) }

            assertEquals("value 1", old.await())
            assertEquals("value 1", new.await())
            assertEquals(1, api.fetches)
        }
}

private class FailingMarkBookkeeper(
    private val failure: Throwable,
    private val delegate: Bookkeeper = FakeBookkeeper(),
) : Bookkeeper by delegate {
    override suspend fun markStale(key: StoreKey) = throw failure
}
