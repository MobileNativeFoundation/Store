package org.mobilenativefoundation.store6.swift

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Closes and opens stores, and lets SQLite triggers fail. */
class SavedStateTest {
    private val folder = Files.createTempDirectory("store6").toFile()
    private val directory =
        object : StoreDirectory {
            override fun create(): DirectoryAnswer {
                folder.mkdirs()
                return DirectoryAnswer(folder.canonicalPath, null)
            }

            override fun clear(): String? {
                folder.deleteRecursively()
                return create().problem
            }
        }

    @AfterTest
    fun deleteFolder() {
        folder.deleteRecursively()
    }

    private fun sql(statement: String) {
        DriverManager.getConnection("jdbc:sqlite:$folder/store.sqlite").use { connection ->
            connection.createStatement().use { it.execute(statement) }
        }
    }

    /** Opens a store that has nothing to do yet. Its tables exist when this returns. */
    private suspend fun open(app: FakeApp): StoreEngine =
        StoreEngine(app, directory, pushesAutomatically = false).also { it.pushPendingWrites() }

    private suspend fun storageFailure(operation: suspend () -> Unit): String {
        val failure = assertFailsWith<EngineException> { operation() }.failure
        assertEquals(EngineFailureKind.STORAGE, failure.kind)
        return failure.message
    }

    @Test
    fun aFetchFailsUntilItsValueCanBeSaved() =
        runBlocking {
            val engine = open(FakeApp(onFetch = { _, _ -> FetchAnswer.Value("milk", etag = null) }))
            sql("CREATE TRIGGER fail BEFORE INSERT ON store6_swift_value BEGIN SELECT RAISE(ABORT, 'full'); END")
            storageFailure { engine.get("a") }
            val snapshots = Snapshots(engine, "a")
            snapshots.first { it.failure?.kind == EngineFailureKind.STORAGE && !it.isFetching }

            sql("DROP TRIGGER fail")
            assertEquals("milk", engine.get("a"))
            snapshots.first { it.value == "milk" && it.failure == null }
            engine.close()
        }

    @Test
    fun aClearThatFailsDoesNotEndTheFetch() =
        runBlocking {
            val app = FakeApp(onFetch = { _, _ -> FetchAnswer.Value("milk", etag = null) })
            val engine = open(app)
            engine.get("a")
            sql("CREATE TRIGGER fail BEFORE DELETE ON store6_swift_value BEGIN SELECT RAISE(ABORT, 'full'); END")
            val request = CompletableDeferred<Job>()
            val gate = CompletableDeferred<Unit>()
            app.onFetch = { _, _ ->
                request.complete(currentCoroutineContext().job)
                gate.await()
                FetchAnswer.Failed(appFailure("offline"))
            }
            val snapshots = Snapshots(engine, "a")
            val get = async { storageFailure { engine.get("a", ReadPolicy.MustBeFresh) } }
            snapshots.first { it.isFetching }
            request.await()
            storageFailure { complete { engine.clear("a", it) } }
            withTimeout(20.seconds) { get.await() }
            assertTrue(request.await().isActive)
            gate.complete(Unit)
            assertEquals("milk, APP: offline", snapshots.first { !it.isFetching }.describe())
            engine.close()
        }

    @Test
    fun aGetWaitsForAClearThatIsRunning() =
        runBlocking {
            var fetches = 0
            val hasFetched = CompletableDeferred<Unit>()
            val app =
                FakeApp(
                    onFetch = { _, _ ->
                        hasFetched.complete(Unit)
                        FetchAnswer.Value("milk ${++fetches}", etag = null)
                    },
                )
            val engine = open(app)

            suspend fun waitUntilAllCallsHaveStarted() {
                val hasStarted = CompletableDeferred<Unit>()
                engine.pendingWrites { hasStarted.complete(Unit) }
                hasStarted.await()
            }
            val value = CompletableDeferred<Any?>()
            DriverManager.getConnection("jdbc:sqlite:$folder/store.sqlite").use { connection ->
                val statement = connection.createStatement()
                // The store can't save the first value before the commit, and the clears wait for that.
                statement.execute("BEGIN IMMEDIATE")
                engine.get("a", ReadPolicy.CachedOrFetch) { _, _ -> }
                hasFetched.await()
                delay(500.milliseconds)
                engine.clear("a") {}
                // The next clear ends this before its fetch starts.
                engine.get("a", ReadPolicy.MustBeFresh) { _, _ -> }
                waitUntilAllCallsHaveStarted()
                engine.clear("a") {}
                engine.get("a", ReadPolicy.MustBeFresh) { newValue, _ -> value.complete(newValue) }
                waitUntilAllCallsHaveStarted()
                statement.execute("COMMIT")
            }
            assertEquals("milk 2", withTimeout(20.seconds) { value.await() })
            engine.close()
        }

    @Test
    fun aResetThatCannotDeleteTheFolder() =
        runBlocking {
            val directory =
                object : StoreDirectory by directory {
                    override fun clear(): String = "The folder is in use."
                }
            val engine = StoreEngine(FakeApp(onFetch = { _, _ -> FetchAnswer.Value("milk", null) }), directory, false)
            val snapshots = Snapshots(engine, "a")
            snapshots.first { it.value == "milk" }
            assertEquals("The folder is in use.", storageFailure { complete(engine::reset) })
            assertEquals("null, STORAGE: The folder is in use.", snapshots.next()?.describe())
            engine.mutate("a", Edit.Append(", eggs"))
            snapshots.first { it.value == "milk, eggs" }
            engine.close()
        }

    @Test
    fun aResetThatCannotOpenTheNewFile() =
        runBlocking {
            val directory =
                object : StoreDirectory by directory {
                    override fun clear(): String? = directory.clear().also { File(folder, "store.sqlite").mkdir() }
                }
            val engine = StoreEngine(FakeApp(), directory, false)
            engine.mutate("a", Edit.Append("milk"))
            val counts = Channel<Int?>(Channel.UNLIMITED)
            engine.pendingWrites { counts.trySend(it?.size) }
            assertEquals(1, counts.receive())
            storageFailure { complete(engine::reset) }
            assertEquals(0, withTimeout(20.seconds) { counts.receive() })
            File(folder, "store.sqlite").delete()
            assertEquals(true, engine.pushPendingWrites())
            engine.close()
        }

    @Test
    fun aChangeThatCannotBeSavedFails() =
        runBlocking {
            val engine = open(FakeApp())
            sql("CREATE TRIGGER fail BEFORE INSERT ON store6_mutation_intent BEGIN SELECT RAISE(ABORT, 'full'); END")
            storageFailure { engine.mutate("a", Edit.Append("milk")) }
            assertEquals(true, engine.pushPendingWrites())
            engine.close()
        }

    @Test
    fun aSavedChangeDoesNotFailIfTheStoreCannotReadItBack() =
        runBlocking {
            val engine = open(FakeApp())
            sql(
                "CREATE TRIGGER damage AFTER INSERT ON store6_mutation_execution " +
                    "BEGIN UPDATE store6_mutation_execution SET phase = 'BROKEN', current_generation = 1; END",
            )
            engine.mutate("a", Edit.Append("milk"))
            storageFailure { engine.get("a") }
            sql("DROP TRIGGER damage")
            sql("UPDATE store6_mutation_execution SET phase = 'UNPREPARED', current_generation = 0")
            assertEquals("milk", engine.get("a"))
            engine.close()
        }

    @Test
    fun aValueThatTheStoreCannotReadBackIsShownLater() =
        runBlocking {
            val app = FakeApp(onFetch = { _, _ -> FetchAnswer.Value("milk", etag = null) })
            val engine = open(app)
            engine.get("a")
            engine.mutate("b", Edit.Append("eggs"))
            sql(
                "CREATE TRIGGER damage AFTER INSERT ON store6_swift_value " +
                    "BEGIN UPDATE store6_mutation_execution SET phase = 'BROKEN', current_generation = 1; END",
            )
            app.onFetch = { _, _ -> FetchAnswer.Value("bread", etag = null) }
            storageFailure { engine.get("a", ReadPolicy.MustBeFresh) }
            sql("DROP TRIGGER damage")
            sql("UPDATE store6_mutation_execution SET phase = 'UNPREPARED', current_generation = 0")
            assertEquals("bread", engine.get("a"))
            engine.close()
        }

    @Test
    fun anAcceptedChangeIsFinishedAfterARestart() =
        runBlocking {
            var requests = 0
            val old =
                FakeApp(
                    onFetch = { _, _ -> FetchAnswer.Value("milk", etag = null) },
                    onPush = {
                        requests++
                        PushAnswer.Saved("bread", etag = null, key = null)
                    },
                )
            val engine = open(old)
            engine.get("a")
            engine.mutate("a", Edit.Append(", eggs"))
            sql(
                "CREATE TRIGGER fail BEFORE UPDATE ON store6_mutation_execution WHEN NEW.phase = 'EFFECTS_PENDING' " +
                    "BEGIN SELECT RAISE(ABORT, 'full'); END",
            )
            assertEquals(false, engine.pushPendingWrites())
            engine.close()
            sql("DROP TRIGGER fail")

            val new = FakeApp(onFetch = { _, _ -> FetchAnswer.Value("tea", etag = null) }, onPush = old.onPush)
            new.unreadable = "eggs"
            val next = StoreEngine(new, directory, pushesAutomatically = false)
            val snapshots = Snapshots(next, "a")
            assertEquals("milk, pending", snapshots.next()?.describe())
            assertEquals(true, next.pushPendingWrites())
            // The app can have invalidated or fetched the value before it ended.
            assertEquals("bread, fetching", snapshots.next()?.describe())
            assertEquals("tea", snapshots.next()?.describe())
            assertEquals(1, requests)
            next.close()
        }

    /** Nobody knows how old the server's answer to a change is if the app ended before the store saved it. */
    @Test
    fun anAnswerThatIsSavedAfterARestartIsOutOfDate() =
        runBlocking {
            val app = FakeApp(onFetch = { _, _ -> FetchAnswer.Value("milk", etag = null) })
            app.onPush = { PushAnswer.Saved("milk, eggs", etag = null, key = EncodingAnswer("b", null)) }
            val engine = open(app)
            engine.get("a")
            engine.mutate("a", Edit.Append(", eggs"))
            sql("CREATE TRIGGER fail BEFORE INSERT ON store6_swift_value BEGIN SELECT RAISE(ABORT, 'full'); END")
            assertEquals(false, engine.pushPendingWrites())
            engine.close()
            sql("DROP TRIGGER fail")

            var fetches = 0
            app.onFetch = { _, _ -> FetchAnswer.Value("bread ${++fetches}", etag = null) }
            val next = StoreEngine(app, directory, pushesAutomatically = false)
            next.get("a", ReadPolicy.MustBeFresh)
            // This value is current, although the older answer isn't saved yet.
            next.get("a", ReadPolicy.StaleIfError)
            assertEquals(1, fetches)
            assertEquals(true, next.pushPendingWrites())
            assertEquals("bread 2", next.get("a", ReadPolicy.StaleIfError))
            next.close()
        }

    @Test
    fun aValueThatAFetchOvertookIsOutOfDateAfterARestart() =
        runBlocking {
            val server = OvertakingServer(fetchedDuringPush = "milk, eggs, tea")
            val engine = open(server.app)
            assertEquals("milk", engine.get("a"))
            engine.mutate("a", Edit.Append(", eggs"))
            server.pushWhileFetching(engine)
            engine.close()

            val next = StoreEngine(server.app, directory, pushesAutomatically = false)
            val snapshots = Snapshots(next, "a")
            assertEquals("milk, eggs, fetching", snapshots.next()?.describe())
            assertEquals("milk, eggs, tea", snapshots.next()?.describe())
            next.close()
        }

    @Test
    fun theAnswerOfAPushFromBeforeARestartIsOutOfDate() =
        runBlocking {
            for (newKey in listOf(null, "server-a")) {
                var fetches = 0
                val isPushing = CompletableDeferred<Unit>()
                val app = FakeApp()
                app.onFetch = { _, _ ->
                    fetches++
                    FetchAnswer.Value("milk, tea", etag = null)
                }
                app.onPush = {
                    isPushing.complete(Unit)
                    awaitCancellation()
                }
                val engine = open(app)
                engine.mutate("a", Edit.Append("milk"))
                val push = async(Dispatchers.Default) { runCatching { engine.pushPendingWrites() } }
                isPushing.await()
                engine.close()
                push.await()

                app.onPush = { PushAnswer.Saved("milk", etag = null, key = newKey?.let { EncodingAnswer(it, null) }) }
                val next = StoreEngine(app, directory, pushesAutomatically = false)
                assertEquals(true, next.pushPendingWrites())
                assertEquals("milk", next.get("a", ReadPolicy.LocalOnly))
                assertEquals(0, fetches)
                assertEquals("milk, tea", next.get("a", ReadPolicy.StaleIfError))
                next.close()
                folder.deleteRecursively()
            }
        }

    @Test
    fun fetchesAgainIfThePushIsAnsweredWhileAFetchEnds() =
        runBlocking {
            val fetches = MutableStateFlow(emptyList<String>())
            val isPushing = MutableStateFlow(emptySet<String>())
            val app =
                FakeApp(
                    onFetch = { key, _ ->
                        val number = fetches.updateAndGet { it + key }.count { it == key }
                        FetchAnswer.Value("value $number", etag = null)
                    },
                    onPush = {
                        isPushing.update { keys -> keys + it.key }
                        // The fetch has saved its value then, but often it has not ended yet.
                        waitUntilSaved(it.key, "value 2")
                        PushAnswer.Saved("answer", etag = null, key = null)
                    },
                )
            val engine = open(app)
            // The race goes both ways, so this tries it more than once.
            for (key in List(8) { "key $it" }) {
                val snapshots = Snapshots(engine, key)
                snapshots.first { it.value == "value 1" }
                engine.mutate(key, Edit.Append("!"))
                val push = async(Dispatchers.Default) { engine.pushPendingWrites() }
                isPushing.first { key in it }
                engine.get(key, ReadPolicy.MustBeFresh)
                assertEquals(true, push.await())
                snapshots.first { it.value == "value 3" && !it.isFetching }
                assertEquals(3, fetches.value.count { it == key })
            }
            engine.close()
        }

    private fun waitUntilSaved(
        key: String,
        value: String,
    ) {
        val limit = TimeSource.Monotonic.markNow() + 20.seconds
        DriverManager.getConnection("jdbc:sqlite:$folder/store.sqlite").use { connection ->
            connection.prepareStatement("SELECT 1 FROM store6_swift_value WHERE id = ? AND payload = ?").use { query ->
                query.setString(1, key)
                query.setString(2, value)
                while (!query.executeQuery().use { it.next() }) {
                    check(limit.hasNotPassedNow()) { "The store didn't save '$value'." }
                }
            }
        }
    }

    @Test
    fun aChangeThatNeedsNoValueFetchesNone() =
        runBlocking {
            var fetches = 0
            val app =
                FakeApp(
                    onFetch = { _, _ ->
                        fetches++
                        FetchAnswer.Missing
                    },
                    onPush = { PushAnswer.Saved("milk", etag = null, key = null) },
                )
            val engine = open(app)
            engine.mutate("a", Edit.Append("milk"))
            // The server accepts the change, but the store can't finish it.
            sql(
                "CREATE TRIGGER fail BEFORE UPDATE ON store6_mutation_execution WHEN NEW.phase = 'EFFECTS_PENDING' " +
                    "BEGIN SELECT RAISE(ABORT, 'full'); END",
            )
            assertEquals(false, engine.pushPendingWrites())
            assertEquals(0, fetches)
            engine.close()
        }

    @Test
    fun aValueKeepsItsKeyUntilTheAnswerWithTheNewOneIsSaved() =
        runBlocking {
            val app =
                FakeApp(
                    onFetch = { _, _ -> FetchAnswer.Value("milk", etag = null) },
                    onPush = { PushAnswer.Saved(it.value!!, etag = null, key = EncodingAnswer("b", null)) },
                )
            val engine = open(app)
            engine.get("a")
            engine.mutate("a", Edit.Append(", eggs"))
            sql("CREATE TRIGGER fail BEFORE INSERT ON store6_swift_value BEGIN SELECT RAISE(ABORT, 'full'); END")
            assertEquals(false, engine.pushPendingWrites())
            engine.close()

            val next = open(app)
            assertEquals("milk, eggs", next.get("a", ReadPolicy.LocalOnly))
            sql("DROP TRIGGER fail")
            assertEquals(true, next.pushPendingWrites())
            assertEquals("milk, eggs", next.get("b", ReadPolicy.LocalOnly))
            next.close()
        }

    @Test
    fun aValueThatANewVersionOfTheAppCannotDecodeIsFetchedWithoutItsETag() =
        runBlocking {
            val old = open(FakeApp(onFetch = { _, _ -> FetchAnswer.Value("milk", etag = "1") }))
            old.get("a")
            old.close()

            val new =
                FakeApp(
                    onFetch = { _, etag ->
                        if (etag == "1") FetchAnswer.NotModified else FetchAnswer.Value("bread", etag = "1")
                    },
                )
            new.unreadable = "milk"
            val engine = open(new)
            assertEquals("bread", engine.get("a"))
            engine.close()
        }

    @Test
    fun anAnswerThatCannotBeUsedMakesTheValueOutOfDateAlsoAfterARestart() =
        runBlocking {
            val app = FakeApp(onFetch = { _, _ -> FetchAnswer.Value("milk", etag = null) })
            app.onPush = { PushAnswer.Saved("secret", etag = null, key = null) }
            val engine = open(app)
            engine.get("a")
            engine.mutate("a", Edit.Append(", eggs"))
            sql("CREATE TRIGGER fail BEFORE UPDATE ON store6_swift_value BEGIN SELECT RAISE(ABORT, 'full'); END")
            storageFailure { engine.pushPendingWrites() }
            engine.close()
            sql("DROP TRIGGER fail")

            app.onFetch = { _, _ -> FetchAnswer.Value("bread", etag = null) }
            val next = StoreEngine(app, directory, pushesAutomatically = false)
            assertEquals("bread", next.get("a", ReadPolicy.StaleIfError))
            next.close()
        }

    @Test
    fun aRequestThatCloseCancelledIsSentAgainUnchanged() =
        runBlocking {
            val first = CompletableDeferred<EngineRequest>()
            val engine =
                open(
                    FakeApp(
                        onPush = {
                            first.complete(it)
                            awaitCancellation()
                        },
                    ),
                )
            engine.mutate("a", Edit.Append("milk"))
            engine.pushPendingWrites { _, _ -> }
            first.await()
            engine.close()

            val second = CompletableDeferred<EngineRequest>()
            val next =
                open(
                    FakeApp(
                        onPush = {
                            second.complete(it)
                            PushAnswer.Saved(it.value!!, etag = null, key = null)
                        },
                    ),
                )
            val describe = { request: EngineRequest -> listOf(request.idempotencyKey, request.value, request.attempt) }
            assertEquals(describe(first.await()), describe(second.await()))
            next.close()
        }

    @Test
    fun noChangeIsLostOrRepeatedByRestarts() = forEachSeed(3, ::restart)

    private suspend fun restart(seed: Int) {
        val server = RandomServer(seed)
        val saved = mutableListOf<String>()
        val random = Random(seed)
        repeat(8) { round ->
            val engine = StoreEngine(server.app, directory, pushesAutomatically = true)
            engine.pendingWrites { }
            val closing = random.nextInt(12)
            for (step in 0..<15) {
                val word = "$round.$step"
                if (step == closing) engine.close { }
                ignoringFailures {
                    engine.mutate("a", addWord(word))
                    saved += word
                }
                if (random.nextInt(5) == 0) server.add("a", "server.$word")
            }
            engine.close()
        }
        server.isReliable = true
        val engine = StoreEngine(server.app, directory, pushesAutomatically = false)
        ignoringFailures { engine.get("a", ReadPolicy.MustBeFresh) }
        assertEquals(true, engine.pushPendingWrites())
        assertEquals(saved, server.words("a").filterNot { it.startsWith("server") })
        assertEquals(saved.size, server.acceptedCount())
        engine.close()
        folder.deleteRecursively()
    }
}
