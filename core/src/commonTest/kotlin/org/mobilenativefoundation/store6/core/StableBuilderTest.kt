package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.DefaultFreshnessValidator
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.internal.InMemorySourceOfTruth
import org.mobilenativefoundation.store6.core.internal.SystemWallClock
import org.mobilenativefoundation.store6.core.seam.FetchPlan
import org.mobilenativefoundation.store6.core.seam.Fetcher
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.FreshnessContext
import org.mobilenativefoundation.store6.core.seam.FreshnessValidator
import org.mobilenativefoundation.store6.core.seam.StoreTelemetry
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * This file must not opt in to `ExperimentalStoreApi`. It fails to compile if a function of the builder,
 * except `overlay`, needs that opt in.
 */
class StableBuilderTest {
    @Test
    fun builder_takesEachExtensionWithoutTheExperimentalOptIn() =
        runTest {
            var plans = 0
            val countingValidator =
                @OptIn(DelicateStoreApi::class)
                object : FreshnessValidator {
                    override fun plan(context: FreshnessContext): FetchPlan {
                        plans += 1
                        return DefaultFreshnessValidator.plan(context)
                    }
                }
            val constantFetcher =
                @OptIn(DelicateStoreApi::class)
                object : Fetcher<Key, String> {
                    override suspend fun fetch(
                        key: Key,
                        etag: String?,
                    ): FetcherResult<String> = FetcherResult.Success("value")
                }
            val store =
                store<Key, String> {
                    fetcherOfResult { FetcherResult.Success("replaced by the next call") }
                    fetcher(constantFetcher)
                    persistence(InMemorySourceOfTruth())
                    bookkeeper(InMemoryBookkeeper())
                    freshnessValidator(countingValidator)
                    telemetry(
                        @OptIn(DelicateStoreApi::class)
                        object : StoreTelemetry {},
                    )
                    wallClock(SystemWallClock)
                }

            assertEquals("value", store.get(Key))
            assertEquals(true, plans > 0)
            store.close()
        }

    private object Key : StoreKey {
        override val namespace: StoreNamespace = StoreNamespace("stable")

        override fun canonicalId(): String = "key"
    }
}
