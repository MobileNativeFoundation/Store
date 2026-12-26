package org.mobilenativefoundation.store6.mutations

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MutationClearTrackerTest {
    private val tracker = MutationClearTracker()
    private val identity = KeyIdentity("notes", "1")

    @Test
    fun clearInsideRead_overlaps() = runTest {
        tracker.reading(identity) { overlapped ->
            assertFalse(overlapped())
            tracker.clearing(ClearScope("notes", "1")) { assertTrue(overlapped()) }
            assertTrue(overlapped())
        }
    }

    @Test
    fun clearThatStartedBeforeRead_overlapsUntilItEnds() = runTest {
        val release = CompletableDeferred<Unit>()
        val clearing =
            launch(start = CoroutineStart.UNDISPATCHED) { tracker.clearing(ClearScope()) { release.await() } }

        tracker.reading(identity) { overlapped ->
            assertTrue(overlapped())
            release.complete(Unit)
            clearing.join()
            assertTrue(overlapped())
        }
        tracker.reading(identity) { overlapped -> assertFalse(overlapped()) }
    }

    @Test
    fun clearThatFails_overlapsAndEnds() = runTest {
        tracker.reading(identity) { overlapped ->
            assertFailsWith<IllegalStateException> {
                tracker.clearing(ClearScope("notes")) { error("delete failed") }
            }
            assertTrue(overlapped())
        }
        tracker.reading(identity) { overlapped -> assertFalse(overlapped()) }
    }

    @Test
    fun equalClears_overlapUntilBothEnd() = runTest {
        val release = CompletableDeferred<Unit>()
        val clearing =
            launch(start = CoroutineStart.UNDISPATCHED) { tracker.clearing(ClearScope()) { release.await() } }
        tracker.clearing(ClearScope()) {}

        tracker.reading(identity) { overlapped -> assertTrue(overlapped()) }
        release.complete(Unit)
        clearing.join()
        tracker.reading(identity) { overlapped -> assertFalse(overlapped()) }
    }

    @Test
    fun scopeCoversOnlyItsKeys() {
        val scopes =
            listOf(
                ClearScope() to true,
                ClearScope("notes") to true,
                ClearScope("notes", "1") to true,
                ClearScope("notes", "2") to false,
                ClearScope("users") to false,
                ClearScope("users", "1") to false,
            )
        scopes.forEach { (scope, covers) -> assertEquals(covers, scope.covers(identity), "$scope") }
    }
}
