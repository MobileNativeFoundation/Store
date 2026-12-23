package org.mobilenativefoundation.store6.paging

import androidx.paging.PagingSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.store
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Pages that a [Freshness.MaxAge] policy lets expire while they are shown. Uses real time, because
 * the paging source collects on a real dispatcher.
 */
@OptIn(ExperimentalStoreApi::class)
class PagingMaxAgeExpiryTest {
    @Test
    fun pageGetsTooOld_reloadsAboutOncePerBound() =
        assertReloadRate(bound = 1.seconds, fetchesPerSecond = 1)

    @Test
    fun boundIsZero_reloadsAboutOncePerSecond() =
        // A new generation can start during a save, and then needs a second fetch.
        assertReloadRate(bound = Duration.ZERO, fetchesPerSecond = 2)

    @Test
    fun boundIsShorterThanOneSecond_reloadsAboutOncePerSecond() =
        assertReloadRate(bound = 100.milliseconds, fetchesPerSecond = 2)

    @Test
    fun reloadFails_doesNotReloadWithoutEnd() =
        assertReloadRate(bound = Duration.ZERO, fetchesPerSecond = 2, failsAfterFirstLoad = true)

    private fun assertReloadRate(
        bound: Duration,
        fetchesPerSecond: Int,
        failsAfterFirstLoad: Boolean = false,
    ) =
        runBlocking(Dispatchers.Default) {
            val fetches = AtomicInteger()
            val store =
                store<PageKey, Page> {
                    fetcher {
                        val fetch = fetches.incrementAndGet()
                        check(!failsAfterFirstLoad || fetch == 1) { "fetch $fetch failed" }
                        Page(listOf("item-$fetch"), next = null, prev = null)
                    }
                }
            val factory = store.standardPagingFactory { freshness { Freshness.MaxAge(bound) } }
            val start = TimeSource.Monotonic.markNow()
            var generations = 0
            var errors = 0
            // Loads a new generation whenever the previous one is invalidated, as a pager does.
            withTimeoutOrNull(RUN) {
                while (true) {
                    val source = factory()
                    val invalidated = CompletableDeferred<Unit>()
                    source.registerInvalidatedCallback { invalidated.complete(Unit) }
                    generations += 1
                    val result =
                        source.load(
                            PagingSource.LoadParams.Refresh(
                                key = null,
                                loadSize = 3,
                                placeholdersEnabled = false,
                            ),
                        )
                    if (result is PagingSource.LoadResult.Error) errors += 1
                    invalidated.await()
                }
            }
            factory.invalidate()
            store.close()

            val seconds = start.elapsedNow().inWholeSeconds.toInt()
            val summary = "$generations generations, $errors errors, ${fetches.get()} fetches in $seconds s"
            assertTrue(generations >= 2, summary)
            assertTrue(fetches.get() <= fetchesPerSecond * (seconds + 1), summary)
            assertTrue(generations <= fetchesPerSecond * (seconds + 1), summary)
        }

    private companion object {
        val RUN: Duration = 2.seconds + 500.milliseconds
    }
}
