@file:OptIn(ExperimentalStoreApi::class, DelicateStoreApi::class)

package org.mobilenativefoundation.store6.core.internal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.TestKey
import org.mobilenativefoundation.store6.core.seam.Overlay
import org.mobilenativefoundation.store6.core.store
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** A stream that is starting must show a change to its key even when another key changes next. */
class OverlaySignalAtStartTest {
    @Test
    fun changesToTwoKeysWhileAStreamStarts_streamShowsItsOwnChange() {
        val missed = (0 until SCHEDULES).filterNot(::showsItsOwnChange)

        assertEquals(emptyList(), missed, "Seeds of the schedules in which the stream missed the change")
    }

    private fun showsItsOwnChange(seed: Int): Boolean {
        val dispatcher = RandomOrderDispatcher(seed)
        val pending = mutableMapOf<String, String>()
        val signals = MutableSharedFlow<StoreKey>(replay = 1)
        val store = store<TestKey, String> {
            dispatcher(dispatcher)
            fetcher { error("A LocalOnly stream must not fetch.") }
            overlay(
                object : Overlay<TestKey, String> {
                    override fun apply(key: TestKey, base: String?): String? = pending[key.canonicalId()] ?: base

                    override val changes: Flow<StoreKey> = signals
                },
            )
        }
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        var shown = false
        scope.launch {
            store.stream(TestKey("own"), Freshness.LocalOnly).collect { result ->
                if (result is StoreResult.Data) shown = true
            }
        }
        dispatcher.runAllButHeld()
        scope.launch {
            for (id in listOf("own", "other")) {
                pending[id] = "pending"
                signals.emit(TestKey(id))
            }
        }
        dispatcher.runAll()

        scope.cancel()
        store.close()
        dispatcher.runAll()
        return shown
    }

    /** Runs tasks in a random order and can hold one task back until the others are done. */
    private class RandomOrderDispatcher(seed: Int) : CoroutineDispatcher() {
        private val random = Random(seed)
        private val heldIndex = random.nextInt(MAX_HELD_INDEX)
        private val queue = mutableListOf<Runnable>()
        private var held: Runnable? = null
        private var dispatched = 0

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (dispatched++ == heldIndex) held = block else queue += block
        }

        fun runAllButHeld() {
            while (queue.isNotEmpty()) queue.removeAt(random.nextInt(queue.size)).run()
        }

        fun runAll() {
            runAllButHeld()
            held?.let { task ->
                held = null
                task.run()
            }
            runAllButHeld()
        }
    }

    private companion object {
        const val SCHEDULES = 200
        const val MAX_HELD_INDEX = 15
    }
}
