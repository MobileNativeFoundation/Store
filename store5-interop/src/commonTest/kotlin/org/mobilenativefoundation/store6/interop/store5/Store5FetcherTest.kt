@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.interop.store5

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.mobilenativefoundation.store.store5.Fetcher as Store5Fetcher
import org.mobilenativefoundation.store.store5.FetcherResult as Store5FetcherResult

class Store5FetcherTest {
    private suspend fun fetch(
        fetcher: Store5Fetcher<Int, Int>,
        value: suspend (Int) -> String = { "user $it" },
    ): FetcherResult<String> = fetcher.asStore6Fetcher(UserKey::id, value).fetch(UserKey(7), etag = null)

    private suspend fun fetchFailure(fetcher: Store5Fetcher<Int, Int>): Throwable =
        assertIs<FetcherResult.Error>(fetch(fetcher)).cause

    @Test
    fun valueIsConverted() =
        runTest {
            val result = fetch(Store5Fetcher.of { id -> id * 10 })

            assertEquals("user 70", assertIs<FetcherResult.Success<String>>(result).value)
        }

    @Test
    fun onlyTheFirstValueIsTaken() =
        runTest {
            val result =
                fetch(
                    Store5Fetcher.ofFlow {
                        flow {
                            emit(1)
                            error("the adapter kept collecting")
                        }
                    },
                )

            assertEquals("user 1", assertIs<FetcherResult.Success<String>>(result).value)
        }

    @Test
    fun emptyFlowIsNotModified() =
        runTest {
            assertNull(assertIs<FetcherResult.NotModified>(fetch(Store5Fetcher.ofFlow { emptyFlow() })).etag)
        }

    @Test
    fun fallbackFetcherIsUsed() =
        runTest {
            val fetcher =
                Store5Fetcher.withFallback<Int, Int>(
                    name = "primary",
                    fallback = Store5Fetcher.of { 2 },
                ) { error("down") }

            assertEquals("user 2", assertIs<FetcherResult.Success<String>>(fetch(fetcher)).value)
        }

    @Test
    fun exceptionIsKept() =
        runTest {
            val failure = IllegalArgumentException("down")

            assertSame(failure, fetchFailure(Store5Fetcher.of { throw failure }))
        }

    @Test
    fun messageAndCustomErrorsAreKept() =
        runTest {
            val message = Store5FetcherResult.Error.Message("maintenance")
            val custom = Store5FetcherResult.Error.Custom(503)

            val messageFailure = fetchFailure(Store5Fetcher.ofResultFlow { flowOf(message) })
            val customFailure = fetchFailure(Store5Fetcher.ofResultFlow { flowOf(custom) })

            assertEquals(message, assertIs<Store5FetcherException>(messageFailure).result)
            assertEquals("maintenance", messageFailure.message)
            assertEquals(custom, assertIs<Store5FetcherException>(customFailure).result)
        }

    @Test
    fun timeoutIsAnErrorAndNotACancellation() =
        runTest {
            suspend fun timeOut(): Nothing = withTimeout(5) { awaitCancellation() }

            val fetchers =
                listOf<Store5Fetcher<Int, Int>>(
                    Store5Fetcher.of { timeOut() },
                    Store5Fetcher.ofResultFlow { flow { timeOut() } },
                )
            fetchers.forEach { fetcher ->
                val failure = assertIs<Store5FetcherException>(fetchFailure(fetcher))
                assertIs<TimeoutCancellationException>(failure.cause)
            }
        }

    @Test
    fun cancellingTheFetchIsNotAnError() =
        runTest {
            val started = CompletableDeferred<Unit>()
            var outcome: Result<FetcherResult<String>>? = null
            val fetch =
                launch {
                    outcome =
                        runCatching {
                            fetch(
                                Store5Fetcher.ofResultFlow {
                                    flow {
                                        started.complete(Unit)
                                        awaitCancellation()
                                    }
                                },
                            )
                        }
                }
            started.await()

            fetch.cancelAndJoin()

            assertIs<CancellationException>(outcome?.exceptionOrNull())
        }
}
