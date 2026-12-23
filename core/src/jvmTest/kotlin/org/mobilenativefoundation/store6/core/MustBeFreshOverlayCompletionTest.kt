package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.Overlay
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class)
class MustBeFreshOverlayCompletionTest {
    @Test
    fun overlayChangesDuringTerminalError_doNotFailTheStream() =
        runBlocking(Dispatchers.Default) {
            // The last overlay change races the end of the stream, so one round proves nothing.
            withTimeout(60.seconds) {
                repeat(ROUNDS / PARALLEL_ROUNDS) {
                    List(PARALLEL_ROUNDS) { async { collectWhileOverlayChanges() } }
                        .awaitAll()
                        .forEach { results ->
                            val last = assertIs<StoreResult.Error>(results.last())
                            assertIs<StoreError.Missing>(last.error)
                        }
                }
            }
        }

    private suspend fun collectWhileOverlayChanges(): List<StoreResult<String>> {
        val key = TestKey("must-be-fresh-overlay")
        val revision = AtomicInteger()
        val signals = MutableSharedFlow<StoreKey>(extraBufferCapacity = 64)
        val store =
            store<TestKey, String> {
                fetcherOfResult { FetcherResult.Deleted }
                overlay(
                    object : Overlay<TestKey, String> {
                        override fun apply(
                            key: TestKey,
                            base: String?,
                        ): String = "optimistic-${revision.incrementAndGet()}"

                        override val changes: Flow<StoreKey> = signals
                    },
                )
            }
        return try {
            coroutineScope {
                val changes =
                    launch {
                        while (true) {
                            signals.tryEmit(key)
                            yield()
                        }
                    }
                store.stream(key, Freshness.MustBeFresh).toList().also { changes.cancel() }
            }
        } finally {
            store.close()
        }
    }

    private companion object {
        const val ROUNDS = 1_000
        const val PARALLEL_ROUNDS = 20
    }
}
