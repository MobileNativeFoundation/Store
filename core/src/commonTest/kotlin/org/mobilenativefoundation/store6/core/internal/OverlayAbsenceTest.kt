package org.mobilenativefoundation.store6.core.internal

import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.TestKey
import org.mobilenativefoundation.store6.core.seam.Bookkeeper
import org.mobilenativefoundation.store6.core.seam.FetchPlan
import org.mobilenativefoundation.store6.core.seam.FreshnessContext
import org.mobilenativefoundation.store6.core.seam.FreshnessValidator
import org.mobilenativefoundation.store6.core.seam.KeyStatus
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.seam.SourceOfTruth
import org.mobilenativefoundation.store6.core.seam.runtime
import org.mobilenativefoundation.store6.core.store
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a stream of a store with an overlay reports when the key has no confirmed value. */
@OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class, ExperimentalCoroutinesApi::class)
class OverlayAbsenceTest {
    private val key = TestKey("absent")

    @Test
    fun skippedFetch_reportsMissingAtStartAndAfterRetiredCreate() = runTest {
        val overlay = SwitchableOverlay({ base -> base })
        val store = skippingStore(overlay) { FetchPlan.Skip }

        try {
            store.stream(key).test {
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Missing>(assertIs<StoreResult.Error>(awaitItem()).error)
                overlay.signals.emit(key)
                runCurrent()
                expectNoEvents()

                overlay.transform = { base -> base ?: "create" }
                overlay.signals.emit(key)
                assertEquals("create", assertIs<StoreResult.Data<String>>(awaitItem()).value)

                overlay.transform = { base -> base }
                overlay.signals.emit(key)
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Missing>(assertIs<StoreResult.Error>(awaitItem()).error)
                runCurrent()
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun skippedFetch_keepsExistingCreateVisible() = runTest {
        val store = skippingStore(SwitchableOverlay({ base -> base ?: "create" })) { FetchPlan.Skip }

        try {
            store.stream(key).test {
                var item = awaitItem()
                if (item is StoreResult.Loading) item = awaitItem()
                assertEquals("create", assertIs<StoreResult.Data<String>>(item).value)
                runCurrent()
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun skippedFetchAfterFailure_reportsFailureThenMissingAfterRetiredCreate() = runTest {
        val overlay = SwitchableOverlay({ base -> base })
        var failed = false
        val store =
            skippingStore(
                overlay = overlay,
                fetcher = {
                    failed = true
                    error("offline")
                },
            ) { if (failed) FetchPlan.Skip else FetchPlan.Fetch(servesResidentWhileFetching = true) }

        try {
            store.stream(key).test {
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Fetch>(assertIs<StoreResult.Error>(awaitItem()).error)
                assertIs<StoreError.Missing>(assertIs<StoreResult.Error>(awaitItem()).error)
                runCurrent()
                expectNoEvents()

                overlay.transform = { base -> base ?: "create" }
                overlay.signals.emit(key)
                assertEquals("create", assertIs<StoreResult.Data<String>>(awaitItem()).value)

                overlay.transform = { base -> base }
                overlay.signals.emit(key)
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Missing>(assertIs<StoreResult.Error>(awaitItem()).error)
                runCurrent()
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun retiredCreateAfterValidatorStopsSkipping_reportsMissing() = runTest {
        val overlay = SwitchableOverlay({ base -> base })
        var online = false
        val store =
            skippingStore(overlay) {
                if (online) FetchPlan.Fetch(servesResidentWhileFetching = true) else FetchPlan.Skip
            }

        try {
            store.stream(key).test {
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Missing>(assertIs<StoreResult.Error>(awaitItem()).error)
                overlay.transform = { base -> base ?: "create" }
                overlay.signals.emit(key)
                assertEquals("create", assertIs<StoreResult.Data<String>>(awaitItem()).value)

                // Nothing asks for a fetch when only the projection changes.
                online = true
                overlay.transform = { base -> base }
                overlay.signals.emit(key)
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Missing>(assertIs<StoreResult.Error>(awaitItem()).error)
                runCurrent()
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun retiredCreateAfterFailedFetch_reportsTheFailureAgain() = runTest {
        val overlay = SwitchableOverlay({ base -> base })
        val store = store(overlay) { error("offline") }

        try {
            store.stream(key).test {
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Fetch>(assertIs<StoreResult.Error>(awaitItem()).error)
                overlay.transform = { base -> base ?: "create" }
                overlay.signals.emit(key)
                assertEquals("create", assertIs<StoreResult.Data<String>>(awaitItem()).value)

                overlay.transform = { base -> base }
                overlay.signals.emit(key)
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Fetch>(assertIs<StoreResult.Error>(awaitItem()).error)
                runCurrent()
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun createRetiredWhileFailureIsDelivered_endsOnTheFailure() = runTest {
        val overlay = SwitchableOverlay({ base -> base ?: "create" })
        val fetched = CompletableDeferred<String>()
        val statusGate = CompletableDeferred<Unit>()
        var failureRecorded = false
        val bookkeeper =
            object : Bookkeeper by InMemoryBookkeeper() {
                override suspend fun recordFailure(
                    key: StoreKey,
                    atEpochMillis: Long,
                ) {
                    failureRecorded = true
                }

                override suspend fun status(key: StoreKey): KeyStatus? {
                    if (failureRecorded) statusGate.await()
                    return null
                }
            }
        val store =
            store<TestKey, String> {
                fetcher { fetched.await() }
                overlay(overlay)
                bookkeeper(bookkeeper)
                dispatcher(StandardTestDispatcher(testScheduler))
            }

        try {
            store.stream(key).test {
                while (awaitItem() !is StoreResult.Data) Unit
                fetched.completeExceptionally(IllegalStateException("offline"))
                runCurrent()
                overlay.transform = { base -> base }
                overlay.signals.emit(key)
                statusGate.complete(Unit)
                runCurrent()

                assertIs<StoreError.Fetch>(
                    assertIs<StoreResult.Error>(expectMostRecentItem()).error,
                )
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun retiredCreateWhileFetchRuns_staysLoadingWhenValidatorNowSkips() = runTest {
        val overlay = SwitchableOverlay({ base -> base ?: "create" })
        val fetched = CompletableDeferred<String>()
        var launched = false
        val store =
            skippingStore(
                overlay = overlay,
                fetcher = {
                    launched = true
                    fetched.await()
                },
            ) { if (launched) FetchPlan.Skip else FetchPlan.Fetch(servesResidentWhileFetching = true) }

        try {
            store.stream(key).test {
                while (awaitItem() !is StoreResult.Data) Unit
                assertTrue(launched)
                runCurrent()
                expectNoEvents()

                overlay.transform = { base -> base }
                overlay.signals.emit(key)
                assertIs<StoreResult.Loading>(awaitItem())
                runCurrent()
                expectNoEvents()

                fetched.complete("fetched")
                assertEquals("fetched", assertIs<StoreResult.Data<String>>(awaitItem()).value)
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun rowRemovedAfterFailedRefresh_staysLoadingWhileTheNextFetchRuns() = runTest {
        val source = InMemorySourceOfTruth<TestKey, String>()
        var fetches = 0
        val store =
            store(SwitchableOverlay({ it }), source) {
                when (++fetches) {
                    1 -> "v1"
                    2 -> error("offline")
                    else -> awaitCancellation()
                }
            }

        try {
            store.stream(key).test {
                while (awaitItem() !is StoreResult.Data) Unit
                store.invalidate(key)
                while (awaitItem() !is StoreResult.Error) Unit
                source.delete(key)

                assertIs<StoreResult.Loading>(awaitItem())
                runCurrent()
                expectNoEvents()
                assertEquals(3, fetches)
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun rowRemovedUnderUnchangedCreate_staysLoadingWhileTheNextFetchRuns() = runTest {
        val source = InMemorySourceOfTruth<TestKey, String>()
        val overlay = SwitchableOverlay({ "create" })
        var fetches = 0
        val store =
            store(overlay, source) { if (++fetches == 1) error("offline") else awaitCancellation() }

        try {
            store.stream(key).test {
                while (awaitItem() !is StoreResult.Error) Unit
                assertEquals("create", assertIs<StoreResult.Data<String>>(awaitItem()).value)
                store.runtime()!!.writeHandle.apply(key, "confirmed")
                runCurrent()

                overlay.transform = { it }
                source.delete(key)
                overlay.signals.emit(key)
                runCurrent()
                assertIs<StoreResult.Loading>(expectMostRecentItem())
                assertEquals(2, fetches)
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun skippedFetch_reportsMissingAgainAfterReaderRecovers() = runTest {
        val source = FailingReader()
        val store =
            store<TestKey, String> {
                fetcher { error("a skipped fetch must not run") }
                overlay(SwitchableOverlay({ it }))
                persistence(source)
                dispatcher(StandardTestDispatcher(testScheduler))
                freshnessValidator(validator { FetchPlan.Skip })
            }

        try {
            store.stream(key).test {
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Missing>(assertIs<StoreResult.Error>(awaitItem()).error)
                source.failing.value = true
                assertIs<StoreError.Persistence>(assertIs<StoreResult.Error>(awaitItem()).error)

                source.failing.value = false
                assertIs<StoreResult.Loading>(awaitItem())
                assertIs<StoreError.Missing>(assertIs<StoreResult.Error>(awaitItem()).error)
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            store.close()
        }
    }

    /** Builds a store with the default validator on the test scheduler. */
    private fun TestScope.store(
        overlay: SwitchableOverlay,
        source: SourceOfTruth<TestKey, String> = InMemorySourceOfTruth(),
        fetcher: suspend () -> String,
    ) = store<TestKey, String> {
        fetcher { fetcher() }
        overlay(overlay)
        persistence(source)
        dispatcher(StandardTestDispatcher(testScheduler))
    }

    /** Builds a store on the test scheduler whose validator returns [plan] for every read. */
    private fun TestScope.skippingStore(
        overlay: SwitchableOverlay,
        fetcher: suspend () -> String = { error("a skipped fetch must not run") },
        plan: () -> FetchPlan,
    ) = store<TestKey, String> {
        fetcher { fetcher() }
        overlay(overlay)
        dispatcher(StandardTestDispatcher(testScheduler))
        freshnessValidator(validator(plan))
    }

    private fun validator(plan: () -> FetchPlan) =
        object : FreshnessValidator {
            override fun plan(context: FreshnessContext): FetchPlan = plan()
        }

    /** Projects through [transform]. Emit the key to [signals] after changing it. */
    private class SwitchableOverlay(
        var transform: (String?) -> String?,
    ) : Overlay<TestKey, String> {
        val signals = MutableSharedFlow<StoreKey>()

        override fun apply(
            key: TestKey,
            base: String?,
        ): String? = transform(base)

        override val changes: Flow<StoreKey> = signals
    }

    /** Has no rows, and its readers fail while [failing] is true. */
    private class FailingReader(
        private val rows: SourceOfTruth<TestKey, String> = InMemorySourceOfTruth(),
    ) : SourceOfTruth<TestKey, String> by rows {
        val failing = MutableStateFlow(false)

        override fun reader(key: TestKey): Flow<String?> =
            failing.flatMapLatest { failed ->
                flow {
                    if (failed) throw IllegalStateException("reader failed")
                    emitAll(rows.reader(key))
                }
            }
    }
}
