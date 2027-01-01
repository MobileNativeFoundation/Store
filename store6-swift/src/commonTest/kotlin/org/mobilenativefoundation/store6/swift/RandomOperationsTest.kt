package org.mobilenativefoundation.store6.swift

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds

/** Uses a store from several threads. */
class RandomOperationsTest {
    private val keys = listOf("a", "b", "c")
    private val policies =
        listOf(
            ReadPolicy.CachedOrFetch,
            ReadPolicy.StaleIfError,
            ReadPolicy.MaxAge(seconds = 1.0),
            ReadPolicy.MustBeFresh,
            ReadPolicy.LocalOnly,
        )

    @Test
    fun noChangeIsLostRepeatedOrUndone() = forEachSeed(SEEDS) { seed -> changeEverywhere(seed, keys) }

    @Test
    fun noChangeIsLostRepeatedOrUndoneByNewKeys() =
        forEachSeed(SEEDS) { seed -> changeEverywhere(seed, keys.map { "new-$it" }) }

    @Test
    fun noChangeIsLostOrRepeatedByClear() = forEachSeed(SEEDS) { seed -> changeEverywhere(seed, keys, clears = true) }

    @Test
    fun streamsShowTheServersValueAfterDeletions() =
        forEachSeed(SEEDS) { seed -> changeEverywhere(seed, keys, clears = seed % 2 == 0, deletes = true) }

    @Test
    fun aPushLeavesNoChangeIfTheServerNeverFails() =
        runBlocking {
            val server = RandomServer(seed = 0).apply { isReliable = true }
            server.add("a", "first")
            val fetches = MutableStateFlow(0)
            val fetch = server.app.onFetch
            server.app.onFetch = { key, etag -> fetches.update { it + 1 }.let { fetch(key, etag) } }
            val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
            Snapshots(engine, "a").first { it.value != null }
            repeat(40) { round ->
                engine.mutate("a", addWord("$round"))
                complete { engine.clear("a", it) }
                assertEquals(true, engine.pushPendingWrites(), "round $round")
            }
            engine.close()
            // The stream fetches the value at the start and after each clear. The changes need no other fetch.
            assertEquals(41, fetches.value)
        }

    @Test
    fun aPushLeavesNoChangeIfTheAppClearsTheValueMeanwhile() =
        runBlocking {
            val server = RandomServer(seed = 0).apply { isReliable = true }
            server.add("a", "first")
            val random = Random(seed = 0)
            val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
            Snapshots(engine, "a").first { it.value != null }
            repeat(100) { round ->
                engine.mutate("a", addWord("$round"))
                complete { engine.clear("a", it) }
                val pause = random.nextInt(2_000).microseconds
                val clear = launch(Dispatchers.Default) { delay(pause).also { complete { engine.clear("a", it) } } }
                assertEquals(true, engine.pushPendingWrites(), "round $round")
                clear.join()
            }
            engine.close()
        }

    @Test
    fun aPushSendsChangesThatArriveWhileItRuns() =
        runBlocking {
            val fetches = MutableStateFlow(0)
            val app =
                FakeApp(
                    onFetch = { _, _ -> fetches.update { it + 1 }.let { FetchAnswer.Missing } },
                    onPush = { PushAnswer.Saved("milk", etag = null, key = null) },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            repeat(50) { round ->
                val change = launch(Dispatchers.Default) { engine.mutate("$round", Edit.Append("milk")) }
                assertEquals(true, engine.pushPendingWrites(), "round $round")
                change.join()
            }
            engine.close()
            assertEquals(0, fetches.value)
        }

    private suspend fun changeEverywhere(
        seed: Int,
        keys: List<String>,
        clears: Boolean = false,
        deletes: Boolean = false,
    ) {
        val server = RandomServer(seed)
        val engine = StoreEngine(server.app, directory = null, pushesAutomatically = seed % 2 == 0)
        val problems = MutableStateFlow(emptyList<String>())
        val streams =
            keys.associateWith { key ->
                policies.map { policy ->
                    val hidesOldValues = policy == ReadPolicy.MustBeFresh || policy is ReadPolicy.MaxAge
                    val onlyGrows = !hidesOldValues && !clears && !deletes
                    WordStream(engine, key, policy, onlyGrows) { problem -> problems.update { it + problem } }
                }
            }
        val written = keys.associateWith { MutableStateFlow(emptyList<String>()) }
        inParallel(tasks = 4) { task ->
            val random = Random(seed * 100 + task)
            repeat(20) { step ->
                val key = keys.random(random)
                when (random.nextInt(if (deletes) 12 else 10)) {
                    in 0..4 -> {
                        val word = "$task.$step"
                        engine.mutate(key, addWord(word))
                        written.getValue(key).update { it + word }
                    }
                    5 -> complete { if (clears) engine.clear(key, it) else engine.invalidate(key, it) }
                    6 -> server.add(key, "server.$task.$step")
                    7 -> ignoringFailures { engine.get(key, ReadPolicy.MustBeFresh) }
                    8 -> ignoringFailures { engine.pushPendingWrites() }
                    9 -> delay(random.nextInt(500).microseconds)
                    10 -> engine.mutate(key, Edit.Delete)
                    11 -> server.remove(key)
                }
            }
        }

        server.isReliable = true
        // A request that is already running can still fail.
        withTimeout(20.seconds) { while (!engine.pushPendingWrites()) yield() }
        if (!deletes) assertEquals(written.values.sumOf { it.value.size }, server.acceptedCount())
        withTimeout(20.seconds) { streams.values.flatten().forEach { it.awaitRest() } }
        for (key in keys) {
            val words = server.words(key)
            // A task waits for each of its changes, so the server gets them in this order.
            for (task in 0..<4) {
                val isMine = { word: String -> word.startsWith("$task.") }
                if (!deletes) assertEquals(written.getValue(key).value.filter(isMine), words.filter(isMine), key)
            }
            ignoringMissing { engine.get(key, ReadPolicy.MustBeFresh) }
            withTimeout(20.seconds) { streams.getValue(key).forEach { it.awaitFinal(words) } }
        }
        engine.close()
        assertEquals(emptyList(), problems.value)
    }

    @Test
    fun closeAnswersEachCallOnceAndStopsTheApp() = forEachSeed(SEEDS * 2, ::closeAtAnyTime)

    private suspend fun closeAtAnyTime(seed: Int) {
        val server = RandomServer(seed)
        val engine = StoreEngine(server.app, directory = null, pushesAutomatically = seed % 2 == 0)
        val answers = List(4) { MutableStateFlow(emptyMap<Int, Int>()) }
        inParallel(tasks = 5) { task ->
            val random = Random(seed * 100 + task)
            if (task == 4) {
                delay(random.nextInt(8_000).microseconds)
                engine.close()
                assertEquals(0, server.running.value)
                return@inParallel
            }
            repeat(20) { step ->
                val key = keys.random(random)
                val finish = { answers[task].update { it + (step to it.getOrElse(step) { 0 } + 1) } }
                when (random.nextInt(9)) {
                    0, 1 -> addWord("$task.$step").let { edit -> engine.mutate(key, edit, edit.json) { finish() } }
                    2 -> engine.get(key, ReadPolicy.MustBeFresh) { _, _ -> finish() }
                    3 -> engine.stream(key, ReadPolicy.CachedOrFetch) { if (it == null) finish() }
                    4 -> engine.pendingWrites { if (it == null) finish() }
                    5 -> engine.pushPendingWrites { _, _ -> finish() }
                    6 -> engine.clear(key) { finish() }
                    7 -> engine.reset { finish() }
                    8 -> engine.invalidateAll({ finish() })
                }
                delay(random.nextInt(500).microseconds)
            }
        }
        engine.close()
        withTimeout(20.seconds) { answers.forEach { counts -> counts.first { it.size == 20 } } }
        assertEquals(List(4) { (0..<20).associateWith { 1 } }, answers.map { it.value })
        assertEquals(0, server.running.value)
        assertEquals(0, server.app.activities.value)
    }

    private suspend fun inParallel(
        tasks: Int,
        operation: suspend (Int) -> Unit,
    ) = withContext(Dispatchers.Default) {
        withTimeout(20.seconds) { coroutineScope { repeat(tasks) { launch { operation(it) } } } }
    }
}

private suspend fun ignoringMissing(operation: suspend () -> Unit) {
    try {
        operation()
    } catch (exception: EngineException) {
        assertEquals(EngineFailureKind.MISSING, exception.failure.kind)
    }
}

internal suspend fun ignoringFailures(operation: suspend () -> Unit) {
    try {
        operation()
    } catch (_: EngineException) {
        // The server is offline, or the store is closed.
    }
}

private const val SEEDS = 5
