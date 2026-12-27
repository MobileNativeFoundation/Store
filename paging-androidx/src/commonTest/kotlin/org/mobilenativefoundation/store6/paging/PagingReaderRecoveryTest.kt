@file:OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class)

package org.mobilenativefoundation.store6.paging

import androidx.paging.PagingSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.store
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** The source of truth's reader fails under a loaded page, and then works again. */
class PagingReaderRecoveryTest {
    private val source = UnreliablePageSource()

    /** The results that the watcher of the generation has handled. */
    private val handled = MutableStateFlow(emptyList<StoreResult<Page>>())

    @Test
    fun unchangedPage_keepsTheGeneration() =
        runTest {
            withGeneration { generation, _ ->
                repeat(2) { failAndRecover() }

                assertFalse(generation.invalid)
            }
        }

    @Test
    fun unchangedPageThatTheServerConfirmed_keepsTheGeneration() =
        runTest {
            // The first result of this load is `Revalidated`, so the page comes from the saved value.
            source.row.value = page("v1")
            withGeneration(Freshness.MustBeFresh, FetcherResult.NotModified()) { generation, _ ->
                repeat(2) { failAndRecover() }

                assertFalse(generation.invalid)
            }
        }

    @Test
    fun changedPage_invalidatesTheGeneration() =
        runTest {
            withGeneration { _, invalidated ->
                source.fails.value = true
                handled.first { it.last() is StoreResult.Error }
                source.row.value = page("v2")
                source.fails.value = false

                invalidated.await()
            }
        }

    @Test
    fun pageThatChangesAfterTheRecovery_invalidatesTheGeneration() =
        runTest {
            withGeneration { generation, invalidated ->
                failAndRecover()
                assertFalse(generation.invalid)
                source.row.value = page("v2")

                invalidated.await()
            }
        }

    private suspend fun failAndRecover() {
        val before = handled.value.size
        source.fails.value = true
        handled.first { it.size > before && it.last() is StoreResult.Error }
        source.fails.value = false
        handled.first { it.last() is StoreResult.Data }
    }

    private suspend fun withGeneration(
        freshness: Freshness = Freshness.CachedOrFetch,
        answer: FetcherResult<Page> = FetcherResult.Success(page("v1")),
        test: suspend (PagingSource<Int, String>, invalidated: CompletableDeferred<Unit>) -> Unit,
    ) {
        val key = PageKey("query", cursor = null, limit = 3)
        val fetcher = ScriptedPageFetcher().apply { enqueue(key, answer) }
        val delegate =
            store<PageKey, Page> {
                fetcher(fetcher)
                persistence(source)
            }
        val recording =
            object : Store<PageKey, Page> by delegate {
                override fun stream(
                    key: PageKey,
                    freshness: Freshness,
                ): Flow<StoreResult<Page>> =
                    flow {
                        delegate.stream(key, freshness).collect { result ->
                            emit(result)
                            handled.update { it + result }
                        }
                    }
            }
        val factory = recording.standardPagingFactory { freshness { freshness } }
        try {
            val generation = factory()
            val invalidated = CompletableDeferred<Unit>()
            generation.registerInvalidatedCallback { invalidated.complete(Unit) }
            val loaded =
                generation.load(
                    PagingSource.LoadParams.Refresh(
                        key = null,
                        loadSize = key.limit,
                        placeholdersEnabled = false,
                    ),
                )
            assertEquals(listOf("v1"), assertIs<PagingSource.LoadResult.Page<Int, String>>(loaded).data)
            handled.first { it.lastOrNull().let { last -> last is StoreResult.Data || last is StoreResult.Revalidated } }
            test(generation, invalidated)
        } finally {
            factory.invalidate()
            delegate.close()
        }
    }

    private fun page(item: String) = Page(listOf(item), next = null, prev = null)

    private class UnreliablePageSource : SourceOfTruth<PageKey, Page> {
        val row = MutableStateFlow<Page?>(null)
        val fails = MutableStateFlow(false)

        override fun reader(key: PageKey): Flow<Page?> =
            combine(row, fails) { row, fails ->
                check(!fails) { "reader outage" }
                row
            }

        override suspend fun write(
            key: PageKey,
            value: Page,
        ) {
            row.value = value
        }

        override suspend fun delete(key: PageKey) {
            row.value = null
        }

        override suspend fun deleteNamespace(namespace: StoreNamespace) {
            row.value = null
        }

        override suspend fun deleteAll() {
            row.value = null
        }
    }
}
