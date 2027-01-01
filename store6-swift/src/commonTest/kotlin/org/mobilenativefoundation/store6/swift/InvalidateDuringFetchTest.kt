package org.mobilenativefoundation.store6.swift

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Marks a value as out of date while the app fetches it or sends a change of it. The server's answer can be
 * older than the mark, so the store needs a new one.
 */
class InvalidateDuringFetchTest {
    private val requests = Channel<CompletableDeferred<FetchAnswer>>(Channel.UNLIMITED)
    private val pushes = Channel<CompletableDeferred<PushAnswer>>(Channel.UNLIMITED)
    private val app =
        FakeApp(
            onFetch = { _, _ -> CompletableDeferred<FetchAnswer>().also { requests.send(it) }.await() },
            onPush = { CompletableDeferred<PushAnswer>().also { pushes.send(it) }.await() },
        )
    private val engine = StoreEngine(app, directory = null, pushesAutomatically = false)

    /** Waits until the store asks the app for a value, and returns what takes the answer. */
    private suspend fun nextRequest(): CompletableDeferred<FetchAnswer> = withTimeout(20.seconds) { requests.receive() }

    private suspend fun invalidate(key: String = "a") = complete { engine.invalidate(key, it) }

    private fun value(text: String) = FetchAnswer.Value(text, etag = text)

    /**
     * Makes a change and waits until the store asks the app to send it. Returns a function that takes the
     * server's answer and waits until the store has saved it.
     */
    private suspend fun CoroutineScope.push(
        edit: Edit,
        key: String = "a",
    ): suspend (PushAnswer) -> Unit {
        engine.mutate(key, edit)
        val push = async { engine.pushPendingWrites() }
        val request = withTimeout(20.seconds) { pushes.receive() }
        return { answer ->
            request.complete(answer)
            assertEquals(true, push.await())
        }
    }

    @Test
    fun aStreamShowsTheAnswerAndFetchesOnceMore() =
        runBlocking {
            val snapshots = Snapshots(engine, "a")
            val request = nextRequest()
            repeat(3) { invalidate() }
            request.complete(value("v1"))
            assertEquals("v1, fetching", snapshots.first { it.value != null }.describe())
            nextRequest().complete(value("v2"))
            assertEquals("v2", snapshots.first { !it.isFetching }.describe())
            engine.close()
        }

    @Test
    fun invalidateAllCountsForEachRunningFetch() =
        runBlocking {
            val streams = listOf("a", "b").map { Snapshots(engine, it) }
            val answers = List(2) { nextRequest() }
            complete(engine::invalidateAll)
            answers.forEach { it.complete(value("v1")) }
            repeat(2) { nextRequest().complete(value("v2")) }
            for (stream in streams) assertEquals("v2", stream.first { !it.isFetching }.describe())
            engine.close()
        }

    @Test
    fun aConfirmedValueStaysOutOfDate() =
        runBlocking {
            val firstRead = async { engine.get("a") }
            nextRequest().complete(value("v1"))
            assertEquals("v1", firstRead.await())
            val read = async { engine.get("a", ReadPolicy.MustBeFresh) }
            val request = nextRequest()
            invalidate()
            request.complete(FetchAnswer.NotModified)
            assertEquals("v1", read.await())
            val nextRead = async { engine.get("a", ReadPolicy.StaleIfError) }
            nextRequest().complete(value("v2"))
            assertEquals("v2", nextRead.await())
            engine.close()
        }

    @Test
    fun aMissingValueIsNotReportedBeforeTheNextAnswer() =
        runBlocking {
            val snapshots = Snapshots(engine, "a")
            val request = nextRequest()
            invalidate()
            request.complete(FetchAnswer.Missing)
            nextRequest().complete(value("v1"))
            assertEquals("v1", snapshots.first { it.isMissing || !it.isFetching }.describe())
            engine.close()
        }

    @Test
    fun aFailedFetchIsFollowedByAnotherOne() =
        runBlocking {
            val snapshots = Snapshots(engine, "a")
            val request = nextRequest()
            invalidate()
            request.complete(FetchAnswer.Failed(appFailure("offline")))
            nextRequest().complete(value("v1"))
            assertEquals("v1", snapshots.first { !it.isFetching }.describe())
            engine.close()
        }

    @Test
    fun aStreamThatHidesOldValuesWaitsForTheNextAnswer() =
        runBlocking {
            val policies = listOf(ReadPolicy.MustBeFresh, ReadPolicy.MaxAge(seconds = 60.0))
            val streams = policies.map { Snapshots(engine, "a", it) }
            val request = nextRequest()
            invalidate()
            request.complete(value("v1"))
            nextRequest().complete(value("v2"))
            for (stream in streams) assertEquals("v2", stream.first { it.value != null }.describe())
            engine.close()
        }

    /** The store must not start a fetch for each `invalidate` of a function that always makes one. */
    @Test
    fun aFetchThatInvalidatesItsOwnValueIsNotRepeated() =
        runBlocking {
            for (all in listOf(false, true)) {
                var fetches = 0
                lateinit var store: StoreEngine
                val app = FakeApp()
                app.onFetch = { key, _ ->
                    fetches++
                    val id = app.fetchId
                    // Without this limit, a store that repeats the fetch would never come to an end.
                    if (fetches < 10) {
                        complete { if (all) store.invalidateAll(it, id) else store.invalidate(key, it, id) }
                    }
                    value("v$fetches")
                }
                store = StoreEngine(app, directory = null, pushesAutomatically = false)
                val snapshots = Snapshots(store, "a")
                assertEquals("v1", snapshots.first { !it.isFetching }.describe())
                delay(100.milliseconds)
                assertEquals("v1", store.get("a", ReadPolicy.StaleIfError))
                assertEquals(1, fetches)
                store.close()
            }
        }

    /** A task that the app's function started can go on after that function has answered. */
    @Test
    fun aFetchCanInvalidateItsValueWhileTheAnswerIsSaved() =
        runBlocking {
            val encoding = CompletableDeferred<Unit>()
            val mayEncode = CompletableDeferred<Unit>()
            var fetches = 0
            val fake = FakeApp(onFetch = { _, _ -> value("v${++fetches}") })
            val app =
                object : StoreDelegate by fake {
                    override fun encodeValue(value: Any): EncodingAnswer {
                        encoding.complete(Unit)
                        runBlocking { mayEncode.await() }
                        return fake.encodeValue(value)
                    }
                }
            val store = StoreEngine(app, directory = null, pushesAutomatically = false)
            val read = async { store.get("a") }
            withTimeout(20.seconds) { encoding.await() }
            complete { store.invalidate("a", it, fake.fetchId) }
            mayEncode.complete(Unit)
            assertEquals("v1", read.await())
            assertEquals("v2", store.get("a", ReadPolicy.StaleIfError))
            store.close()
        }

    /** The queue fetches after a conflict while a read's fetch of the same key can come to its end. */
    @Test
    fun aFetchAfterAConflictCountsAsCurrentWithoutAnInvalidate() =
        runBlocking {
            val pushed = Channel<Unit>(Channel.UNLIMITED)
            val app =
                FakeApp(
                    onFetch = { _, _ -> value("milk, eggs").also { pause() } },
                    onPush = {
                        pushed.send(Unit)
                        pause()
                        PushAnswer.Conflict
                    },
                )
            val store = StoreEngine(app, directory = null, pushesAutomatically = false)
            repeat(300) { round ->
                val snapshots = Snapshots(store, "$round", ReadPolicy.MaxAge(seconds = 60.0))
                snapshots.first { it.value != null && !it.isFetching }
                store.mutate("$round", Edit.Append("eggs"))
                coroutineScope {
                    launch(Dispatchers.Default) { store.pushPendingWrites() }
                    launch(Dispatchers.Default) {
                        pushed.receive()
                        store.get("$round", ReadPolicy.MustBeFresh)
                    }
                }
                // A stream with this policy hides a value that is out of date.
                val end = snapshots.first { it.value == null || (!it.isFetching && !it.hasPendingWrites) }
                assertEquals("milk, eggs", end.value, "round $round")
                snapshots.cancel()
            }
            store.close()
        }

    /** Keeps the thread busy for up to 0.4 ms, because a delay is too coarse to hit each order of events. */
    private fun pause() {
        val duration = Random.nextInt(400).microseconds
        val start = TimeSource.Monotonic.markNow()
        while (start.elapsedNow() < duration) Unit
    }

    @Test
    fun laterReadsWaitForTheNextAnswer() =
        runBlocking {
            val earlierRead = async { engine.get("a", ReadPolicy.MustBeFresh) }
            val request = nextRequest()
            val laterReads =
                List(2) {
                    invalidate()
                    async(start = CoroutineStart.UNDISPATCHED) { engine.get("a", ReadPolicy.MustBeFresh) }
                }
            request.complete(value("v1"))
            assertEquals("v1", earlierRead.await())
            nextRequest().complete(value("v2"))
            assertEquals(listOf<Any?>("v2", "v2"), withTimeout(20.seconds) { laterReads.awaitAll() })
            engine.close()
        }

    @Test
    fun withoutAStreamTheNextReadFetches() =
        runBlocking {
            val read = async { engine.get("a") }
            val request = nextRequest()
            invalidate()
            request.complete(value("v1"))
            assertEquals("v1", read.await())
            val nextRead = async { engine.get("a", ReadPolicy.StaleIfError) }
            nextRequest().complete(value("v2"))
            assertEquals("v2", nextRead.await())
            engine.close()
        }

    @Test
    fun aClearEndsTheReadsThatWaitForTheNextAnswer() =
        runBlocking {
            val earlierRead = async { assertFailsWith<EngineException> { engine.get("a") } }
            nextRequest()
            invalidate()
            val laterRead =
                async(start = CoroutineStart.UNDISPATCHED) { assertFailsWith<EngineException> { engine.get("a") } }
            complete { engine.clear("a", it) }
            for (read in listOf(earlierRead, laterRead)) {
                assertEquals(EngineFailureKind.MISSING, withTimeout(20.seconds) { read.await() }.failure.kind)
            }
            engine.close()
        }

    @Test
    fun theFetchAfterAnAcceptedChangeIsNewer() =
        runBlocking {
            val read = async { engine.get("a", ReadPolicy.MustBeFresh) }
            val request = nextRequest()
            invalidate()
            val answerPush = push(Edit.Append("v2"))
            answerPush(PushAnswer.Saved("v2", etag = null, key = null))
            // The store drops this answer, because it can be older than the change, and asks again.
            request.complete(value("v1"))
            nextRequest().complete(value("v3"))
            assertEquals("v3", read.await())
            // If the value were out of date, this read would wait for a fetch.
            assertEquals("v3", withTimeout(20.seconds) { engine.get("a", ReadPolicy.StaleIfError) })
            engine.close()
        }

    @Test
    fun theAnswerToAChangeStaysOutOfDate() =
        runBlocking {
            val answerPush = push(Edit.Append("v1"))
            invalidate()
            answerPush(PushAnswer.Saved("v1", etag = null, key = null))
            val read = async { engine.get("a", ReadPolicy.StaleIfError) }
            nextRequest().complete(value("v2"))
            assertEquals("v2", read.await())
            assertEquals("v2", withTimeout(20.seconds) { engine.get("a", ReadPolicy.StaleIfError) })
            engine.close()
        }

    @Test
    fun theAnswerToAChangeOfAnotherKeyIsCurrent() =
        runBlocking {
            val answerPush = push(Edit.Append("v1"))
            invalidate("b")
            answerPush(PushAnswer.Saved("v1", etag = null, key = null))
            assertEquals("v1", withTimeout(20.seconds) { engine.get("a", ReadPolicy.StaleIfError) })
            engine.close()
        }

    @Test
    fun theAnswerToAChangeUnderANewKeyStaysOutOfDate() =
        runBlocking {
            // Null stands for all keys.
            for ((index, invalidatedKey) in listOf("old 0", "new 1", null).withIndex()) {
                val answerPush = push(Edit.Append("v1"), key = "old $index")
                if (invalidatedKey == null) complete(engine::invalidateAll) else invalidate(invalidatedKey)
                answerPush(PushAnswer.Saved("v1", etag = null, key = EncodingAnswer("new $index", null)))
                val read = async { engine.get("new $index", ReadPolicy.StaleIfError) }
                nextRequest().complete(value("v2"))
                assertEquals("v2", read.await())
            }
            engine.close()
        }

    /** The server answers with a key that it has replaced itself. */
    @Test
    fun theAnswerToAChangeUnderAReplacedKeyStaysOutOfDate() =
        runBlocking {
            push(Edit.Append("v1"), key = "b")(PushAnswer.Saved("v1", etag = null, key = EncodingAnswer("c", null)))
            val answerPush = push(Edit.Append("v1"))
            invalidate()
            answerPush(PushAnswer.Saved("v1", etag = null, key = EncodingAnswer("b", null)))
            val read = async { engine.get("a", ReadPolicy.StaleIfError) }
            nextRequest().complete(value("v2"))
            assertEquals("v2", read.await())
            engine.close()
        }

    /** A read waits for the end of an older fetch while the server replaces the key. */
    @Test
    fun theFetchUnderANewKeyStaysOutOfDate() =
        runBlocking {
            val answerPush = push(Edit.Append("v0"))
            val firstRead = async { engine.get("a", ReadPolicy.MustBeFresh) }
            val request = nextRequest()
            invalidate()
            val read = async(start = CoroutineStart.UNDISPATCHED) { engine.get("a", ReadPolicy.MustBeFresh) }
            answerPush(PushAnswer.Saved("v0", etag = null, key = EncodingAnswer("b", null)))
            request.complete(value("v1"))
            firstRead.await()
            val nextRequest = nextRequest()
            invalidate("b")
            nextRequest.complete(value("v2"))
            assertEquals("v2", read.await())
            val nextRead = async { engine.get("b", ReadPolicy.StaleIfError) }
            nextRequest().complete(value("v3"))
            assertEquals("v3", nextRead.await())
            engine.close()
        }

    /** The old fetch returns a value after a stream has fetched the value with the new key. */
    @Test
    fun aStreamFetchesAfterAFetchWithAnOldKey() =
        runBlocking {
            val answerPush = push(Edit.Append("v0"))
            val read = async { engine.get("a", ReadPolicy.MustBeFresh) }
            val request = nextRequest()
            invalidate()
            answerPush(PushAnswer.Saved("v0", etag = null, key = EncodingAnswer("b", null)))
            val snapshots = Snapshots(engine, "a")
            nextRequest().complete(value("v1"))
            snapshots.first { it.value == "v1" && !it.isFetching }
            request.complete(value("v2"))
            nextRequest().complete(value("v3"))
            snapshots.first { it.value == "v3" && !it.isFetching }
            read.await()
            engine.close()
        }

    @Test
    fun aStreamFetchesAfterTheAnswerToAChange() =
        runBlocking {
            val answers = listOf(PushAnswer.Saved("v1x", etag = null, key = null), PushAnswer.Deleted)
            for ((edit, answer) in listOf(Edit.Append("x"), Edit.Delete).zip(answers)) {
                val snapshots = Snapshots(engine, "a")
                nextRequest().complete(value("v1"))
                snapshots.first { !it.isFetching }
                val answerPush = push(edit)
                invalidate()
                snapshots.first { it.isFetching }
                nextRequest().complete(value("v2"))
                snapshots.first { !it.isFetching }
                answerPush(answer)
                nextRequest().complete(value("v3"))
                assertEquals("v3", snapshots.first { it.value == "v3" && !it.isFetching }.describe())
                snapshots.cancel()
                complete { engine.clear("a", it) }
            }
            engine.close()
        }

    @Test
    fun theStoreFetchesAgainAfterADeletionThatEndsAFetch() =
        runBlocking {
            val snapshots = Snapshots(engine, "a")
            nextRequest().complete(value("v1"))
            snapshots.first { !it.isFetching }
            val answerPush = push(Edit.Delete)
            invalidate()
            val request = nextRequest()
            val read = async(start = CoroutineStart.UNDISPATCHED) { engine.get("a", ReadPolicy.MustBeFresh) }
            answerPush(PushAnswer.Deleted)
            // The Kotlin store drops this answer.
            request.complete(value("v2"))
            nextRequest().complete(value("v3"))
            assertEquals("v3", read.await())
            assertEquals("v3", snapshots.first { it.value != null }.describe())
            engine.close()
        }

    @Test
    fun aRejectedChangeNeedsNoFetch() =
        runBlocking {
            val snapshots = Snapshots(engine, "a")
            nextRequest().complete(value("v1"))
            snapshots.first { !it.isFetching }
            engine.mutate("a", Edit.Append("x"))
            val push = async { engine.pushPendingWrites() }
            val request = withTimeout(20.seconds) { pushes.receive() }
            invalidate()
            snapshots.first { it.isFetching }
            nextRequest().complete(value("v2"))
            snapshots.first { !it.isFetching }
            request.complete(PushAnswer.Rejected("no"))
            assertEquals(true, push.await())
            assertEquals("v2", snapshots.first { !it.hasPendingWrites }.describe())
            engine.close()
        }

    @Test
    fun aFetchCanEndWhenTheAnswerToAChangeArrives() =
        runBlocking {
            val snapshots = Snapshots(engine, "a")
            nextRequest().complete(value("v0"))
            snapshots.first { !it.isFetching }
            repeat(20) { round ->
                val answerPush = push(Edit.Append("x"))
                invalidate()
                nextRequest().complete(value("old $round"))
                answerPush(PushAnswer.Saved("old $round", etag = null, key = null))
                val server = launch { for (request in requests) request.complete(value("new $round")) }
                snapshots.first { it.value == "new $round" && !it.isFetching }
                server.cancelAndJoin()
            }
            engine.close()
        }

    @Test
    fun aFetchThatTheAnswerToAChangeOvertakesIsEnough() =
        runBlocking {
            val snapshots = Snapshots(engine, "a")
            nextRequest().complete(value("v1"))
            snapshots.first { !it.isFetching }
            val answerPush = push(Edit.Append("x"))
            invalidate()
            val request = nextRequest()
            answerPush(PushAnswer.Saved("v1x", etag = null, key = null))
            snapshots.first { !it.hasPendingWrites }
            request.complete(value("v1"))
            val nextRequest = nextRequest()
            // The stream doesn't wait for the answer to show another change.
            engine.mutate("a", Edit.Append("z"))
            assertEquals("v1xz, fetching, pending", snapshots.first { it.hasPendingWrites }.describe())
            nextRequest.complete(value("v1xy"))
            assertEquals("v1xyz, pending", snapshots.first { !it.isFetching }.describe())
            assertEquals(null, requests.tryReceive().getOrNull())
            engine.close()
        }

    /** The store fetches after a conflict, and that fetch can begin while another one comes to its end. */
    @Test
    fun aFetchAfterAConflictStaysOutOfDate() =
        runBlocking {
            val random = Random(seed = 0)
            repeat(20) { round ->
                val key = "$round"
                val answerPush = push(Edit.Append("v1"), key)
                val read = async { engine.get(key, ReadPolicy.MustBeFresh) }
                val request = nextRequest()
                launch(Dispatchers.Default) {
                    delay(random.nextInt(8).milliseconds)
                    request.complete(value("v1"))
                }
                val push = async(Dispatchers.Default) { answerPush(PushAnswer.Conflict) }
                // There is none if the store uses the answer to the first one after the conflict.
                val nextRequest =
                    withTimeout(20.seconds) {
                        select {
                            requests.onReceive { it }
                            push.onAwait { null }
                        }
                    }
                if (nextRequest != null) {
                    invalidate(key)
                    nextRequest.complete(value("v1"))
                }
                push.await()
                read.await()
                if (nextRequest != null) {
                    val nextRead = async { engine.get(key, ReadPolicy.StaleIfError) }
                    nextRequest().complete(value("v2"))
                    assertEquals("v2", nextRead.await())
                }
            }
            engine.close()
        }

    /** Another client changes the value while the server's answer to a change arrives. */
    @Test
    fun noInvalidateIsLostWhileAnAnswerArrives() =
        runBlocking {
            val texts = MutableStateFlow(emptyMap<String, String>())
            val app =
                FakeApp(
                    onFetch = { key, _ ->
                        texts.value[key]?.let { FetchAnswer.Value(it, etag = null) } ?: FetchAnswer.Missing
                    },
                    onPush = { CompletableDeferred<PushAnswer>().also { pushes.send(it) }.await() },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            val random = Random(seed = 0)
            repeat(60) { round ->
                val key = "old $round"
                val newKey = if (round % 3 == 0) "new $round" else key
                val snapshots = if (round % 2 == 0) Snapshots(engine, key) else null
                snapshots?.first { !it.isFetching }
                engine.mutate(key, Edit.Append("v1"))
                val push = async(Dispatchers.Default) { engine.pushPendingWrites() }
                val request = withTimeout(20.seconds) { pushes.receive() }
                launch(Dispatchers.Default) {
                    request.complete(PushAnswer.Saved("v1", etag = null, key = EncodingAnswer(newKey, null)))
                }
                val pause = random.nextInt(3_000).microseconds
                withContext(Dispatchers.Default) {
                    val start = TimeSource.Monotonic.markNow()
                    while (start.elapsedNow() < pause) Unit
                    texts.update { it + (newKey to "v2") }
                    complete { engine.invalidate(key, it) }
                }
                assertEquals(true, push.await())
                if (snapshots == null) {
                    assertEquals("v2", engine.get(newKey, ReadPolicy.StaleIfError), "round $round")
                } else {
                    assertEquals("v2", snapshots.first { it.value == "v2" && !it.isFetching }.describe())
                    snapshots.cancel()
                }
            }
            engine.close()
        }

    @Test
    fun streamsEndWithTheNewestValue() =
        forEachSeed(count = 5) { seed ->
            val server = RandomServer(seed).apply { isReliable = true }
            val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
            val policies = listOf(ReadPolicy.CachedOrFetch, ReadPolicy.MustBeFresh, ReadPolicy.MaxAge(seconds = 60.0))
            val streams =
                listOf("a", "b", "c").associateWith { key ->
                    policies.map { WordStream(engine, key, it, onlyGrows = false) {} }
                }
            coroutineScope {
                repeat(4) { task ->
                    launch(Dispatchers.Default) {
                        val random = Random(seed * 100 + task)
                        repeat(20) { step ->
                            val key = streams.keys.random(random)
                            server.add(key, "$task.$step")
                            complete { if (step % 5 == 0) engine.invalidateAll(it) else engine.invalidate(key, it) }
                        }
                    }
                }
            }
            for ((key, streams) in streams) {
                val words = server.words(key)
                withTimeout(20.seconds) { streams.forEach { it.awaitFinal(words) } }
            }
            engine.close()
        }
}
