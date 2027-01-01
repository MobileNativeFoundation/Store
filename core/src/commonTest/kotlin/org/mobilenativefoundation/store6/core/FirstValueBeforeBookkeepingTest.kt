package org.mobilenativefoundation.store6.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.internal.DefaultFreshnessValidator
import org.mobilenativefoundation.store6.core.internal.InMemoryBookkeeper
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetchPlan
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.seam.FreshnessContext
import org.mobilenativefoundation.store6.core.seam.FreshnessValidator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)
class FirstValueBeforeBookkeepingTest {
    private val key = TestKey("1")

    /** The server answers "not modified" while the stream makes one of its plans. */
    @Test
    fun valueIsConfirmedWhileStreamOpens_isShownBeforeBookkeepingEnds() = runTest {
        var planWithAnswer = 0
        do {
            planWithAnswer += 1
            val answer = CompletableDeferred<Unit>()
            var opening = false
            var plans = 0
            var fetches = 0
            val records = InMemoryBookkeeper()
            val store = store<TestKey, String> {
                // The answer arrives inside the call to plan, not after it.
                dispatcher(Dispatchers.Unconfined)
                freshnessValidator(object : FreshnessValidator {
                    override fun plan(context: FreshnessContext): FetchPlan =
                        DefaultFreshnessValidator.plan(context).also {
                            if (opening && ++plans == planWithAnswer) answer.complete(Unit)
                        }
                })
                bookkeeper(object : Bookkeeper by records {
                    override suspend fun recordSuccess(key: StoreKey, meta: StoreMeta) {
                        if (opening) awaitCancellation()
                        records.recordSuccess(key, meta)
                    }
                })
                fetcherOfResult {
                    if (++fetches == 1) {
                        FetcherResult.Success("value", etag = "etag")
                    } else {
                        answer.await()
                        FetcherResult.NotModified("etag")
                    }
                }
            }
            store.get(key)
            store.invalidate(key)
            opening = true
            val results = mutableListOf<StoreResult<String>>()
            val stream = backgroundScope.launch { store.stream(key).collect { results += it } }
            runCurrent()

            val case = "answer during plan $planWithAnswer"
            val first = assertIs<StoreResult.Data<String>>(results.firstOrNull(), case)
            assertEquals("value", first.value, case)
            stream.cancel()
            store.close()
        } while (plans >= planWithAnswer)
    }
}
