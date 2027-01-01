package org.mobilenativefoundation.store6.swift

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTime

class StoreEngineTest {
    @Test
    fun fetchesAndShowsAValue() =
        runBlocking {
            val app = FakeApp(onFetch = { key, _ -> FetchAnswer.Value("value of $key", etag = "1") })
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            val snapshots = Snapshots(engine, "a")

            assertEquals("null, fetching", snapshots.next()?.describe())
            assertEquals("value of a", snapshots.next()?.describe())
            assertEquals("value of a", engine.get("a"))
            engine.close()
            assertEquals(null, snapshots.next())
        }

    @Test
    fun showsAChangeAndSendsIt() =
        runBlocking {
            val requests = mutableListOf<EngineRequest>()
            val app =
                FakeApp(
                    onFetch = { _, _ -> FetchAnswer.Value("milk", etag = "1") },
                    onPush = {
                        requests += it
                        PushAnswer.Saved(it.value!!, etag = "2", key = null)
                    },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            val snapshots = Snapshots(engine, "a")
            snapshots.first { it.value == "milk" }

            engine.mutate("a", Edit.Append(", eggs"))
            assertEquals("milk, eggs, pending", snapshots.next()?.describe())
            assertEquals("milk, eggs", engine.get("a"))

            assertEquals(true, engine.pushPendingWrites())
            assertEquals("milk, eggs", snapshots.next()?.describe())
            val request = requests.single()
            val sent = listOf(request.base, request.value, request.etag, request.attempt)
            assertEquals(listOf<Any?>("milk", "milk, eggs", "1", 1), sent)
            engine.close()
        }

    @Test
    fun showsTheFetchAfterAConflict() =
        runBlocking {
            var answer: FetchAnswer = FetchAnswer.Value("milk", etag = "1")
            val app =
                FakeApp(
                    onFetch = { _, _ -> answer },
                    onPush = { if (it.etag == "2") saved(it) else PushAnswer.Conflict },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            val snapshots = Snapshots(engine, "a")
            snapshots.first { it.value == "milk" }
            engine.mutate("a", Edit.Append(", eggs"))
            assertEquals("milk, eggs, pending", snapshots.next()?.describe())

            answer = FetchAnswer.Failed(appFailure("offline"))
            assertEquals(false, engine.pushPendingWrites())
            assertEquals("milk, eggs, fetching, pending", snapshots.next()?.describe())
            assertEquals("milk, eggs, pending, APP: offline", snapshots.next()?.describe())

            answer = FetchAnswer.Value("milk, tea", etag = "2")
            assertEquals(true, engine.pushPendingWrites())
            assertEquals("milk, eggs, fetching, pending, APP: offline", snapshots.next()?.describe())
            assertEquals("milk, tea, eggs, pending", snapshots.next()?.describe())
            assertEquals("milk, tea, eggs", snapshots.next()?.describe())
            engine.close()
        }

    @Test
    fun onlyAnAcceptedChangeMakesUpForAFailedFetch() =
        runBlocking {
            val app = FakeApp(onFetch = { _, _ -> milk })
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.get("a")
            complete { engine.invalidate("a", it) }
            app.onFetch = { _, _ -> offline }
            val snapshots = Snapshots(engine, "a", ReadPolicy.MaxAge(3600.0))
            assertEquals("null, fetching", snapshots.next()?.describe())
            assertEquals("null, APP: offline", snapshots.next()?.describe())

            for ((answer, result) in listOf("refused" to "null, APP: offline", "saved" to "milk, saved")) {
                app.onPush = { if (answer == "saved") saved(it) else PushAnswer.Rejected(answer) }
                engine.mutate("a", Edit.Append(", $answer"))
                assertEquals("null, pending, APP: offline", snapshots.next()?.describe())
                assertEquals(true, engine.pushPendingWrites())
                assertEquals(result, snapshots.next()?.describe())
            }
            engine.close()
        }

    @Test
    fun finishesAWriteWhoseConflictLeavesNothingToChange() =
        runBlocking {
            var answer: FetchAnswer = FetchAnswer.Value("milk", etag = null)
            var requests = 0
            val app =
                FakeApp(
                    onFetch = { _, _ -> answer },
                    onPush = {
                        requests++
                        PushAnswer.Conflict
                    },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.get("a")
            engine.mutate("a", Edit.Delete)
            answer = FetchAnswer.Missing

            assertEquals(true, engine.pushPendingWrites())
            assertEquals(1, requests)
            assertEquals("null, missing", Snapshots(engine, "a").first { !it.isFetching }.describe())
            engine.close()
        }

    @Test
    fun aChangeFailsIfItsNewResultCannotBeSaved() =
        runBlocking {
            var serverText = "milk"
            val app =
                FakeApp(
                    onFetch = { _, _ -> FetchAnswer.Value(serverText, etag = null) },
                    onPush = { PushAnswer.Conflict },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            for (key in listOf("conflict", "newer value")) {
                engine.get(key)
                engine.mutate(key, Edit.Append("et"))
            }
            serverText = "secr"
            engine.get("newer value", ReadPolicy.MustBeFresh)

            assertEquals(true, engine.pushPendingWrites())
            val failedWrites = CompletableDeferred<List<EngineFailedWrite>?>()
            engine.failedWrites { failedWrites.complete(it) }
            assertEquals(
                listOf("conflict", "newer value").map {
                    Triple(it, EngineFailureReason.NOT_APPLICABLE, "The text is secret.")
                },
                failedWrites.await()?.map { Triple(it.key, it.reason, it.message) },
            )
            engine.close()
        }

    @Test
    fun aNewKeyThatCannotBeEncodedMakesTheValueOutOfDate() =
        runBlocking {
            var serverText = "milk"
            val app =
                FakeApp(
                    onFetch = { _, _ -> FetchAnswer.Value(serverText, etag = null) },
                    onPush = {
                        serverText = "bread"
                        PushAnswer.Saved(serverText, etag = null, key = EncodingAnswer(null, "The key is secret."))
                    },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.get("a")
            engine.mutate("a", Edit.Append(", eggs"))
            assertEquals(true, engine.pushPendingWrites())
            assertEquals("milk", engine.get("a", ReadPolicy.LocalOnly))
            assertEquals("bread", engine.get("a", ReadPolicy.StaleIfError))
            engine.close()
        }

    @Test
    fun aFetchThatADeletionOvertookIsNoFailure() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            var fetches = 0
            val app =
                FakeApp(
                    onFetch = { _, _ ->
                        fetches++
                        if (fetches == 2) gate.await()
                        if (fetches > 2) FetchAnswer.Missing else FetchAnswer.Value("milk", etag = null)
                    },
                    onPush = { PushAnswer.Deleted },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            val snapshots = Snapshots(engine, "a")
            snapshots.first { it.value == "milk" }
            engine.mutate("a", Edit.Delete)
            val read = async { assertFailsWith<EngineException> { engine.get("a", ReadPolicy.MustBeFresh) } }
            snapshots.first { it.isFetching }

            assertEquals(true, engine.pushPendingWrites())
            assertEquals("null, missing, fetching", snapshots.next()?.describe())
            complete { engine.invalidate("a", it) }
            assertEquals("null, fetching", snapshots.next()?.describe())
            gate.complete(Unit)
            assertEquals("null, missing", snapshots.next()?.describe())
            assertEquals(EngineFailureKind.MISSING, read.await().failure.kind)
            assertEquals(3, fetches)
            engine.close()
        }

    @Test
    fun fetchesAgainIfAFetchOvertookTheAnswerOfAPush() =
        runBlocking {
            for (policy in listOf(ReadPolicy.CachedOrFetch, ReadPolicy.MaxAge(3600.0))) {
                val server = OvertakingServer(fetchedDuringPush = "milk, eggs, tea")
                val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
                val snapshots = Snapshots(engine, "a", policy)
                snapshots.first { it.value == "milk" }
                engine.mutate("a", Edit.Append(", eggs"))
                server.pushWhileFetching(engine)

                // The answer of the push doesn't contain the tea that another client added.
                snapshots.first { it.value == "milk, eggs" && !it.hasPendingWrites }
                assertEquals("milk, eggs, tea", snapshots.first { !it.isFetching }.value)
                assertEquals(3, server.fetches.value)
                engine.close()
            }
        }

    @Test
    fun aValueThatAFetchOvertookIsOutOfDate() =
        runBlocking {
            val policies = listOf(ReadPolicy.CachedOrFetch, ReadPolicy.StaleIfError, ReadPolicy.MaxAge(3600.0))
            for (policy in policies) {
                val server = OvertakingServer(fetchedDuringPush = "milk, eggs, tea")
                val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
                assertEquals("milk", engine.get("a"))
                engine.mutate("a", Edit.Append(", eggs"))
                server.pushWhileFetching(engine)
                assertEquals("milk, eggs", engine.get("a", ReadPolicy.LocalOnly))
                assertEquals(2, server.fetches.value)

                engine.get("a", policy)
                withTimeout(20.seconds) { server.fetches.first { it == 3 } }
                engine.close()
            }
        }

    @Test
    fun fetchesAgainIfAnotherClientDeletedTheValueDuringAPush() =
        runBlocking {
            val server = OvertakingServer(fetchedDuringPush = null)
            val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
            val snapshots = Snapshots(engine, "a")
            snapshots.first { it.value == "milk" }
            engine.mutate("a", Edit.Append(", eggs"))
            server.pushWhileFetching(engine)

            snapshots.first { !it.hasPendingWrites && it.isMissing && !it.isFetching }
            assertEquals(3, server.fetches.value)
            engine.close()
        }

    @Test
    fun fetchesAgainIfTheAppClearedAValueThatAFetchReturnedDuringAPush() =
        runBlocking {
            val server = OvertakingServer(fetchedDuringPush = "milk, eggs, tea")
            val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
            assertEquals("milk", engine.get("a"))
            engine.mutate("a", Edit.Append(", eggs"))
            server.pushWhileFetching(engine) { complete { engine.clear("a", it) } }
            assertEquals("milk, eggs", engine.get("a", ReadPolicy.LocalOnly))

            assertEquals("milk, eggs, tea", engine.get("a", ReadPolicy.StaleIfError))
            assertEquals(3, server.fetches.value)
            engine.close()
        }

    @Test
    fun fetchesAgainIfAFetchOvertookTheAnswerOfADeletion() =
        runBlocking {
            val server = OvertakingServer(fetchedDuringPush = "tea")
            val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
            val snapshots = Snapshots(engine, "a")
            snapshots.first { it.value == "milk" }
            engine.mutate("a", Edit.Delete)
            server.pushWhileFetching(engine)

            // Another client created the value again.
            snapshots.first { !it.hasPendingWrites && it.value == "tea" && !it.isFetching }
            assertEquals(3, server.fetches.value)
            engine.close()
        }

    @Test
    fun fetchesAgainIfTwoPushesOvertookARead() =
        runBlocking {
            for (policy in listOf(ReadPolicy.CachedOrFetch, ReadPolicy.MaxAge(3600.0))) {
                val server = SlowServer()
                val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
                val snapshots = Snapshots(engine, "a", policy)
                server.nextFetch().complete(text("milk"))
                snapshots.first { it.value == "milk" && !it.isFetching }
                val read = async { engine.get("a", ReadPolicy.MustBeFresh) }
                server.answerFetchAfterPush(engine, Edit.Append(", eggs"), text("milk, eggs"))
                server.answerFetchAfterPush(engine, Edit.Append(", tea"), text("milk, eggs, tea, jam"))

                // Another client added the jam. The read doesn't wait for it, and the stream hides nothing.
                assertEquals("milk, eggs, tea", withTimeout(20.seconds) { read.await() })
                val fetch = server.nextFetch()
                val stream = Snapshots(engine, "a", ReadPolicy.LocalOnly)
                assertEquals("milk, eggs, tea, fetching", stream.next()?.describe())
                fetch.complete(text("milk, eggs, tea, jam"))
                val shown = mutableListOf<Any?>()
                snapshots.first { snapshot ->
                    shown += snapshot.value
                    snapshot.value == "milk, eggs, tea, jam" && !snapshot.isFetching
                }
                assertTrue(null !in shown, "$shown")
                engine.close()
            }
        }

    @Test
    fun aValueIsOutOfDateIfTheStoreDroppedANewerAnswer() =
        runBlocking {
            val answers =
                listOf(
                    text("milk, eggs, tea, jam") to true,
                    FetchAnswer.Missing to true,
                    text("milk, eggs, tea") to false,
                )
            for ((answer, isNewer) in answers) {
                val server = SlowServer()
                val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
                val read = async { engine.get("a", ReadPolicy.MustBeFresh) }
                server.answerFetchAfterPush(engine, Edit.Append("milk, eggs"), text("milk, eggs"))
                server.answerFetchAfterPush(engine, Edit.Append(", tea"), answer)
                assertEquals("milk, eggs, tea", withTimeout(20.seconds) { read.await() })

                assertEquals(isNewer, Snapshots(engine, "a").next()?.isFetching, "$answer")
                engine.close()
            }
        }

    @Test
    fun aValueIsOutOfDateIfTheFetchAfterADroppedAnswerFails() =
        runBlocking {
            val server = SlowServer()
            val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
            val read = async { runCatching { engine.get("a", ReadPolicy.MustBeFresh) } }
            server.answerFetchAfterPush(engine, Edit.Append("milk"), text("milk, tea"))
            server.nextFetch().complete(FetchAnswer.Failed(appFailure("offline")))
            assertEquals("APP: offline", withTimeout(20.seconds) { read.await() }.exceptionOrNull()?.message)

            assertEquals("milk, fetching, APP: offline", Snapshots(engine, "a").next()?.describe())
            engine.close()
        }

    @Test
    fun aValueThatWasSavedAfterADroppedAnswerIsUpToDate() =
        runBlocking {
            val server = SlowServer()
            val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
            val read = async { runCatching { engine.get("a", ReadPolicy.MustBeFresh) } }
            server.answerFetchAfterPush(engine, Edit.Append("milk"), text("milk"))
            val failure = FetchAnswer.Failed(appFailure("offline"))
            server.answerFetchAfterPush(engine, Edit.Append(", tea"), failure)
            assertEquals("APP: offline", withTimeout(20.seconds) { read.await() }.exceptionOrNull()?.message)

            val snapshots = Snapshots(engine, "a", ReadPolicy.MaxAge(3600.0))
            assertEquals("milk, tea, APP: offline", snapshots.next()?.describe())
            engine.close()
        }

    @Test
    fun aReadWaitsForAnotherFetchIfTheAnswerOfAPushIsOutOfDate() =
        runBlocking {
            val server = SlowServer()
            val accept = server.app.onPush
            val pushes = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
            server.app.onPush = { request ->
                CompletableDeferred<Unit>().also { pushes.send(it) }.await()
                accept(request)
            }
            val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
            val read = async { engine.get("a", ReadPolicy.MustBeFresh) }
            val first = server.nextFetch()
            engine.mutate("a", Edit.Append("milk"))
            engine.mutate("a", Edit.Append(", eggs"))
            val push = async { engine.pushPendingWrites() }
            withTimeout(20.seconds) { pushes.receive() }.complete(Unit)
            val secondPush = withTimeout(20.seconds) { pushes.receive() }
            // This answer can be newer than the answer of the second push.
            first.complete(text("milk"))
            val second = server.nextFetch()
            secondPush.complete(Unit)
            assertEquals(true, push.await())
            second.complete(text("milk, eggs, tea"))
            server.nextFetch().complete(text("milk, eggs, tea"))
            assertEquals("milk, eggs, tea", withTimeout(20.seconds) { read.await() })
            engine.close()
        }

    @Test
    fun fetchesAgainIfADeletionOvertookARead() =
        runBlocking {
            for (hasStream in listOf(false, true)) {
                val server = SlowServer()
                val engine = StoreEngine(server.app, directory = null, pushesAutomatically = false)
                val first = async { engine.get("a") }
                server.nextFetch().complete(text("milk"))
                first.await()
                val snapshots = if (hasStream) Snapshots(engine, "a") else null
                val read = async { runCatching { engine.get("a", ReadPolicy.MustBeFresh) } }
                server.answerFetchAfterPush(engine, Edit.Delete, text("tea"))
                val failure = withTimeout(20.seconds) { read.await() }.exceptionOrNull()
                assertEquals("MISSING: The value does not exist.", failure?.message)

                // Another client created the value again.
                val newSnapshots = snapshots ?: Snapshots(engine, "a")
                if (!hasStream) assertEquals("null, fetching", newSnapshots.next()?.describe())
                server.nextFetch().complete(text("tea"))
                newSnapshots.first { it.value == "tea" && !it.isFetching }
                engine.close()
            }
        }

    private fun text(text: String) = FetchAnswer.Value(text, etag = null)

    @Test
    fun theAnswerOfAPushIsOutOfDateIfSomethingNewerArrivedBefore() =
        runBlocking {
            for (newKey in listOf(null, "server-a")) {
                assertEquals(false, isOutdatedAfterPush(newKey, milkAndTea) {})
                assertEquals(true, isOutdatedAfterPush(newKey, milkAndTea) { it.get("a", ReadPolicy.MustBeFresh) })
                assertEquals(
                    true,
                    isOutdatedAfterPush(newKey, milkAndTea) { engine -> complete { engine.invalidate("a", it) } },
                )
                assertEquals(
                    true,
                    isOutdatedAfterPush(newKey, milkAndTea) { engine -> complete { engine.invalidateAll(it) } },
                )
            }
        }

    @Test
    fun aNewKeyIsOutOfDateOnlyIfTheStoreAlreadyFetchedIt() =
        runBlocking {
            assertEquals(true, isOutdatedAfterPush("server-a", milkAndTea) { it.get("server-a") })
            // The server doesn't know the old key.
            assertEquals(
                false,
                isOutdatedAfterPush("server-a", FetchAnswer.Missing) { engine ->
                    runCatching { engine.get("a", ReadPolicy.MustBeFresh) }
                },
            )
        }

    @Test
    fun aRepeatedPushKnowsWhatArrivedSinceTheFirstTry() =
        runBlocking {
            val isOutdated =
                isOutdatedAfterPush(null, milkAndTea, failsFirst = true) { it.get("a", ReadPolicy.MustBeFresh) }
            assertEquals(true, isOutdated)
        }

    @Test
    fun anInvalidateIsNotLostWhileTheStoreSavesANewKey() =
        runBlocking {
            repeat(10) { round ->
                val isOutdated =
                    isOutdatedAfterPush("server-a", milkAndTea, afterAnswer = { engine ->
                        delay((round / 2).milliseconds)
                        complete { engine.invalidate("a", it) }
                    })
                assertEquals(true, isOutdated, "round $round")
            }
        }

    @Test
    fun fetchesAgainIfAFetchWithTheOldKeyEndsAfterThePush() =
        runBlocking {
            var isOnline = false
            val isFetching = CompletableDeferred<Unit>()
            val mayAnswer = CompletableDeferred<Unit>()
            val app =
                FakeApp(
                    onFetch = { key, _ ->
                        if (key == "a") {
                            isFetching.complete(Unit)
                            mayAnswer.await()
                        }
                        if (key == "a" || isOnline) milkAndTea else FetchAnswer.Failed(appFailure("offline"))
                    },
                    onPush = { PushAnswer.Saved(it.value!!, etag = null, key = EncodingAnswer("server-a", null)) },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.mutate("a", Edit.Append("milk"))
            val fetch = async(Dispatchers.Default + SupervisorJob()) { engine.get("a", ReadPolicy.MustBeFresh) }
            isFetching.await()
            assertEquals(true, engine.pushPendingWrites())
            assertEquals("milk", engine.get("a"))
            val snapshots = Snapshots(engine, "a", ReadPolicy.MaxAge(3600.0))
            assertEquals("milk", snapshots.next()?.describe())
            mayAnswer.complete(Unit)
            // The read waits for the value with the new key.
            assertFailsWith<EngineException> { fetch.await() }
            // The stream doesn't hide the value while the store can't fetch the newer one.
            assertEquals("milk, fetching", snapshots.next()?.describe())
            assertEquals("milk, APP: offline", snapshots.next()?.describe())
            isOnline = true
            assertEquals("milk, tea", engine.get("a", ReadPolicy.StaleIfError))
            engine.close()
        }

    private val milkAndTea = FetchAnswer.Value("milk, tea", etag = null)

    /**
     * Pushes a new value with the key "a", which gets [newKey]. Runs [beforeAnswer] while the server works on
     * the push, and [afterAnswer] when it has answered. Returns whether the store then fetches the value again.
     */
    private suspend fun isOutdatedAfterPush(
        newKey: String?,
        fetched: FetchAnswer,
        failsFirst: Boolean = false,
        afterAnswer: suspend (StoreEngine) -> Unit = {},
        beforeAnswer: suspend (StoreEngine) -> Unit = {},
    ): Boolean =
        coroutineScope {
            var fetches = 0
            var pushes = 0
            val isPushing = CompletableDeferred<Unit>()
            val mayAnswer = CompletableDeferred<Unit>()
            val app =
                FakeApp(
                    onFetch = { _, _ ->
                        fetches++
                        fetched
                    },
                    onPush = { request ->
                        pushes++
                        isPushing.complete(Unit)
                        mayAnswer.await()
                        val key = newKey?.let { EncodingAnswer(it, null) }
                        if (failsFirst && pushes == 1) {
                            PushAnswer.Failed(appFailure("timeout"))
                        } else {
                            PushAnswer.Saved(request.value!!, etag = null, key = key)
                        }
                    },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.mutate("a", Edit.Append("milk"))
            val push = async(Dispatchers.Default) { engine.pushPendingWrites() }
            isPushing.await()
            beforeAnswer(engine)
            mayAnswer.complete(Unit)
            afterAnswer(engine)
            assertEquals(!failsFirst, push.await())
            if (failsFirst) assertEquals(true, engine.pushPendingWrites())
            assertEquals("milk", engine.get("a", ReadPolicy.LocalOnly))
            val before = fetches
            // This waits for the fetch if the value is out of date.
            engine.get("a", ReadPolicy.StaleIfError)
            engine.close()
            fetches > before
        }

    @Test
    fun aNewValueWithAKeyOfTheServerIsNotFetchedAgain() =
        runBlocking {
            var fetches = 0
            val app =
                FakeApp(
                    onFetch = { _, _ ->
                        fetches++
                        FetchAnswer.Missing
                    },
                    onPush = { PushAnswer.Saved(it.value!!, etag = null, key = EncodingAnswer("a", null)) },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.mutate("new-a", Edit.Append("milk"))
            assertEquals(true, engine.pushPendingWrites())
            assertEquals("milk", engine.get("new-a"))
            assertEquals("milk", engine.get("a"))
            delay(50.milliseconds)
            assertEquals(0, fetches)
            engine.close()
        }

    @Test
    fun aMaxAgeThatIsNotANumberCountsAsZero() =
        runBlocking {
            var fetches = 0
            val app =
                FakeApp(
                    onFetch = { _, _ ->
                        fetches++
                        FetchAnswer.Value("milk", etag = null)
                    },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            repeat(2) { engine.get("a", ReadPolicy.MaxAge(Double.NaN)) }
            assertEquals(2, fetches)
            engine.close()
        }

    @Test
    fun aMaxAgeStreamFetchesAgainAfterAFailure() =
        runBlocking {
            val old = FetchAnswer.Value("old", etag = null)
            val new = FetchAnswer.Value("new", etag = null)
            val answers = ArrayDeque(listOf(offline, old, offline, new))
            val times = mutableListOf<TimeSource.Monotonic.ValueTimeMark>()
            val app =
                FakeApp(
                    onFetch = { _, _ ->
                        times += TimeSource.Monotonic.markNow()
                        answers.removeFirst()
                    },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            val snapshots = Snapshots(engine, "a", ReadPolicy.MaxAge(seconds = 0.0))

            for (value in listOf("old", "new")) {
                assertEquals("null, fetching", snapshots.next()?.describe())
                assertEquals("null, APP: offline", snapshots.next()?.describe())
                assertEquals("null, fetching, APP: offline", snapshots.next()?.describe())
                assertEquals(value, snapshots.next()?.describe())
            }
            snapshots.cancel()
            assertTrue(times.zipWithNext { first, second -> second - first }.all { it > 0.9.seconds })
            engine.close()
        }

    @Test
    fun aFetchedValueThatCannotBeDecodedIsAFailure() =
        runBlocking {
            var fetches = 0
            val app =
                FakeApp(
                    onFetch = { _, etag ->
                        fetches++
                        if (etag == null) FetchAnswer.Value("unreadable", etag = "1") else FetchAnswer.NotModified
                    },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            val message = "STORAGE: The app can't decode the fetched value from its own JSON."
            val snapshots = Snapshots(engine, "a")
            assertEquals("null, $message", snapshots.first { !it.isFetching }.describe())
            assertEquals(message, assertFailsWith<EngineException> { engine.get("a") }.message)
            assertEquals("null, $message", snapshots.first { !it.isFetching }.describe())
            delay(50.milliseconds)
            assertEquals(2, fetches)
            engine.close()
        }

    @Test
    fun aClearFetchesAgainForAStreamThatShowsAFailure() =
        runBlocking {
            val app = FakeApp(onFetch = { _, _ -> offline })
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            val snapshots = Snapshots(engine, "a")
            snapshots.first { it.failure != null }
            app.onFetch = { _, _ -> milk }
            complete { engine.clear("a", it) }
            assertEquals("milk", snapshots.first { it.value != null }.describe())
            engine.close()
        }

    @Test
    fun aFetchThatAClearCancelledDoesNotEndTheNextOne() =
        runBlocking {
            val fetches = Channel<CompletableDeferred<FetchAnswer>>(capacity = 10)
            val app =
                FakeApp(
                    onFetch = { _, _ -> CompletableDeferred<FetchAnswer>().also { fetches.send(it) }.await() },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.mutate("a", Edit.Append(", eggs"))
            val snapshots = Snapshots(engine, "a")
            fetches.receive()
            complete { engine.clear("a", it) }
            val next = fetches.receive()
            delay(50.milliseconds)
            next.complete(milk)
            val shown = mutableListOf<String>()
            snapshots.first { shown.add(it.describe()) && it.value == "milk, eggs" }
            assertEquals(listOf(", eggs, fetching, pending", "milk, eggs, pending"), shown.takeLast(2))
            engine.close()
        }

    @Test
    fun holdsAnActivityWhileItSendsAutomatically() =
        runBlocking {
            val activities = CompletableDeferred<Int>()
            val app = FakeApp()
            app.onPush = {
                activities.complete(app.activities.value)
                PushAnswer.Saved(it.value!!, etag = null, key = null)
            }
            val engine = StoreEngine(app, directory = null, pushesAutomatically = true)
            engine.mutate("a", Edit.Append("milk"))
            assertEquals(1, activities.await())
            app.activities.first { it == 0 }
            engine.close()
        }

    @Test
    fun aWakeUpEndsThePauseAfterAFailureAndANewChangeDoesNot() =
        runBlocking {
            val attempts = Channel<Int>(capacity = 10)
            val app =
                FakeApp(
                    onPush = {
                        attempts.send(it.attempt)
                        PushAnswer.Failed(appFailure("offline"))
                    },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = true)
            engine.mutate("a", Edit.Append("milk"))
            assertEquals(1, attempts.receive())
            app.activities.first { it == 0 }
            engine.mutate("b", Edit.Append("bread"))
            assertEquals(null, withTimeoutOrNull(0.3.seconds) { attempts.receive() })
            engine.wake()
            // Without the signal, the store waits for 30 seconds.
            assertEquals(2, withTimeout(20.seconds) { attempts.receive() })
            engine.close()
        }

    @Test
    fun waitsTwiceAsLongAfterEachFailureUpToALimit() =
        runBlocking {
            // The eleven pauses take 2047 milliseconds, and 1420 with the lower limit.
            assertTrue(timeOfTwelveAttempts(1.milliseconds..1.hours) > 2.seconds)
            assertTrue(timeOfTwelveAttempts(20.milliseconds..160.milliseconds) > 1.4.seconds)
        }

    private suspend fun timeOfTwelveAttempts(pauses: ClosedRange<Duration>): Duration {
        val attempts = Channel<Unit>(capacity = 20)
        val app =
            FakeApp(
                onPush = {
                    attempts.send(Unit)
                    PushAnswer.Failed(appFailure("offline"))
                },
            )
        val engine = StoreEngine(app, directory = null, pauses)
        val time =
            measureTime {
                engine.mutate("a", Edit.Append("milk"))
                withTimeout(20.seconds) { repeat(12) { attempts.receive() } }
            }
        engine.close()
        return time
    }

    @Test
    fun aFailedChangeCanBeRetriedOrDiscardedAtOnce() =
        runBlocking {
            val app = FakeApp(onPush = { PushAnswer.Rejected("no") })
            val engine = StoreEngine(app, directory = null, pushesAutomatically = true)
            val edit = Edit.Append("milk")
            var failures = 0
            var mostAtOnce = 0
            val isDone = CompletableDeferred<Unit>()
            engine.failedWrites { writes ->
                val id = writes?.firstOrNull()?.id ?: return@failedWrites
                mostAtOnce = maxOf(mostAtOnce, writes.size)
                when {
                    ++failures == 40 -> isDone.complete(Unit)
                    failures % 2 == 0 -> engine.retry(id) {}
                    else -> engine.discard(id) { engine.mutate("a", edit, edit.json) {} }
                }
            }
            engine.mutate("a", edit)
            withTimeout(20.seconds) { isDone.await() }
            assertEquals(1, mostAtOnce)
            engine.close()
        }

    @Test
    fun pushingAllChangesEndsThePauseAfterAFailure() =
        runBlocking {
            val sentKeys = Channel<String>(capacity = 10)
            var answer: PushAnswer = PushAnswer.Failed(appFailure("offline"))
            val app =
                FakeApp(
                    onPush = {
                        sentKeys.send(it.key)
                        answer
                    },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = true)
            engine.mutate("a", Edit.Append("milk"))
            assertEquals("a", sentKeys.receive())
            app.activities.first { it == 0 }
            answer = PushAnswer.Saved("milk", etag = null, key = null)
            assertEquals(true, engine.pushPendingWrites())
            assertEquals("a", sentKeys.receive())
            engine.mutate("b", Edit.Append("milk"))
            assertEquals("b", withTimeout(20.seconds) { sentKeys.receive() })
            engine.close()
        }

    @Test
    fun aChangeThatWaitsForItsValueDoesNotStopTheOthers() =
        runBlocking {
            val sentKeys = Channel<String>(capacity = 10)
            val app = FakeApp()
            val engine = engineWithWaitingChanges(app, "a")
            app.onFetch = { _, _ -> offline }
            app.onPush = { sentKeys.send(it.key).let { _ -> saved(it) } }
            assertEquals(false, engine.pushPendingWrites())
            assertEquals("first", sentKeys.receive())
            // The pause after the failure of "first" has ended.
            engine.mutate("b", Edit.Append("tea"))
            assertEquals("b", withTimeout(20.seconds) { sentKeys.receive() })
            app.activities.first { it == 0 }

            app.onFetch = { _, _ -> milk }
            engine.get("a")
            assertEquals("a", withTimeout(20.seconds) { sentKeys.receive() })
            engine.close()
        }

    @Test
    fun fetchesAMissingValueOnceBeforeItWaits() =
        runBlocking {
            val sentKeys = Channel<String>(capacity = 10)
            val app = FakeApp()
            val engine = engineWithWaitingChanges(app, "a", "b")
            val fetches = MutableStateFlow(emptyList<String>())
            app.onFetch = { key, _ ->
                fetches.update { it + key }
                if (key == "a") offline else milk
            }
            val answersForB = ArrayDeque(listOf(PushAnswer.Conflict))
            app.onPush = {
                sentKeys.send(it.key)
                if (it.key == "b") answersForB.removeFirstOrNull() ?: saved(it) else saved(it)
            }
            engine.wake()
            assertEquals(listOf("first", "b", "b"), List(3) { withTimeout(20.seconds) { sentKeys.receive() } })
            // No change waits for this value, so its fetch is no reason to try "a" again.
            engine.get("c")
            delay(0.3.seconds)
            // The store fetches "b" again after the conflict.
            assertEquals(listOf("a", "b", "b", "c"), fetches.value)
            engine.close()
        }

    @Test
    fun sendsAChangeWhenAReaderFetchesItsValueWhileTheQueueIsBusy() =
        runBlocking {
            val sentKeys = Channel<String>(capacity = 10)
            val app = FakeApp()
            val engine = engineWithWaitingChanges(app, "a", "b")
            // The store can't fetch "a". Then it waits for "b".
            val waitsForB = CompletableDeferred<Unit>()
            val answerForB = CompletableDeferred<FetchAnswer>()
            app.onFetch = { key, _ -> if (key == "a") offline else waitsForB.complete(Unit).let { answerForB.await() } }
            app.onPush = { sentKeys.send(it.key).let { _ -> saved(it) } }
            engine.wake()
            withTimeout(20.seconds) { waitsForB.await() }
            assertEquals("first", sentKeys.receive())

            app.onFetch = { key, _ -> if (key == "a") milk else offline }
            engine.get("a", ReadPolicy.MustBeFresh)
            answerForB.complete(offline)
            // Without a signal, the store waits for 30 seconds.
            assertEquals("a", withTimeout(20.seconds) { sentKeys.receive() })
            engine.close()
        }

    @Test
    fun aPushCancelledDuringAFetchDoesNotDelayItsChange() =
        runBlocking {
            val app = FakeApp()
            val engine = engineWaitingForTheValueOfA(app)
            val isFetching = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<FetchAnswer>()
            app.onFetch = { _, _ -> isFetching.complete(Unit).let { answer.await() } }
            val sentKey = CompletableDeferred<String>()
            app.onPush = { sentKey.complete(it.key).let { _ -> saved(it) } }
            val push = async { engine.pushPendingWrites() }
            withTimeout(20.seconds) { isFetching.await() }
            push.cancelAndJoin()
            answer.complete(milk)
            // Without a signal, the store waits for 30 seconds.
            assertEquals("a", withTimeout(20.seconds) { sentKey.await() })
            engine.close()
        }

    @Test
    fun aPushCancelledWhileItSendsDoesNotDelayItsChange() =
        runBlocking {
            val app = FakeApp()
            val engine = engineWaitingForTheValueOfA(app)
            app.onFetch = { _, _ -> milk }
            val isSending = CompletableDeferred<Unit>()
            val sentKey = CompletableDeferred<String>()
            app.onPush = {
                if (isSending.complete(Unit)) awaitCancellation()
                sentKey.complete(it.key)
                saved(it)
            }
            val push = async { engine.pushPendingWrites() }
            withTimeout(20.seconds) { isSending.await() }
            push.cancelAndJoin()
            // Without a signal, the store waits for 30 seconds.
            assertEquals("a", withTimeout(20.seconds) { sentKey.await() })
            engine.close()
        }

    @Test
    fun sendsAChangeWhoseValueTheAppClearsDuringTheFetch() =
        runBlocking {
            val sentKeys = Channel<String>(capacity = 10)
            val app = FakeApp()
            val engine = engineWithWaitingChanges(app, "a")
            val isFetching = CompletableDeferred<Unit>()
            app.onFetch = { _, _ -> if (isFetching.complete(Unit)) awaitCancellation() else milk }
            app.onPush = { sentKeys.send(it.key).let { _ -> saved(it) } }
            engine.wake()
            withTimeout(20.seconds) { isFetching.await() }
            complete { engine.clear("a", it) }
            assertEquals(listOf("first", "a"), List(2) { withTimeout(20.seconds) { sentKeys.receive() } })
            engine.close()
        }

    @Test
    fun aPushGoesOnAfterAClearThatEndsItsFetch() =
        runBlocking {
            val app = FakeApp(onFetch = { _, _ -> milk }, onPush = { saved(it) })
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.addWaitingChange("a")
            val isFetching = CompletableDeferred<Unit>()
            app.onFetch = { _, _ -> if (isFetching.complete(Unit)) awaitCancellation() else milk }
            val push = async { engine.pushPendingWrites() }
            withTimeout(20.seconds) { isFetching.await() }
            complete { engine.clear("a", it) }
            assertEquals(true, withTimeout(20.seconds) { push.await() })
            engine.close()
        }

    @Test
    fun aPushGoesOnAfterAClearOfAValueThatItHasFetched() =
        runBlocking {
            val app = FakeApp(onFetch = { _, _ -> milk }, onPush = { saved(it) })
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.addWaitingChange("a")
            engine.addWaitingChange("b")
            // The push fetches both values before it sends the changes.
            val fetches = MutableStateFlow(emptyList<String>())
            app.onFetch = { key, _ ->
                fetches.update { it + key }
                if (key == "b") complete { engine.clear("a", it) }
                milk
            }
            assertEquals(true, withTimeout(20.seconds) { engine.pushPendingWrites() })
            assertEquals(listOf("a", "b", "a"), fetches.value)
            engine.close()
        }

    @Test
    fun aPushGoesOnWhileItSendsChanges() =
        runBlocking {
            val app = FakeApp(onFetch = { _, _ -> milk })
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            app.onPush = { request ->
                val number = request.key.toInt()
                if (number < 10) engine.addWaitingChange("${number + 1}")
                saved(request)
            }
            engine.addWaitingChange("1")
            assertEquals(true, withTimeout(20.seconds) { engine.pushPendingWrites() })
            engine.close()
        }

    @Test
    fun aPushEndsIfTheAppClearsTheValueInEachFetch() =
        runBlocking {
            val app = FakeApp(onFetch = { _, _ -> milk })
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.addWaitingChange("a")
            val fetches = MutableStateFlow(0)
            app.onFetch = { _, _ ->
                fetches.update { it + 1 }
                complete { engine.clear("a", it) }
                milk
            }
            assertEquals(false, withTimeout(20.seconds) { engine.pushPendingWrites() })
            assertEquals(5, fetches.value)
            engine.close()
        }

    private val milk = FetchAnswer.Value("milk", etag = null)
    private val offline = FetchAnswer.Failed(appFailure("offline"))

    private fun saved(request: EngineRequest) = PushAnswer.Saved(request.value!!, etag = null, key = null)

    /** Makes a change that needs the server's value, which isn't on the device anymore. */
    private suspend fun StoreEngine.addWaitingChange(key: String) {
        get(key)
        mutate(key, Edit.Append(", eggs"))
        complete { clear(key, it) }
    }

    /**
     * Sending a change of the key "first" has failed, so the store pauses. Behind it, each of [keys] has a
     * change that waits for the server's value.
     */
    private suspend fun engineWithWaitingChanges(
        app: FakeApp,
        vararg keys: String,
    ): StoreEngine {
        val hasFailed = CompletableDeferred<Unit>()
        app.onFetch = { _, _ -> milk }
        app.onPush = { hasFailed.complete(Unit).let { PushAnswer.Failed(appFailure("offline")) } }
        val engine = StoreEngine(app, directory = null, pushesAutomatically = true)
        engine.mutate("first", Edit.Append("tea"))
        hasFailed.await()
        app.activities.first { it == 0 }
        for (key in keys) engine.addWaitingChange(key)
        return engine
    }

    /** The store couldn't fetch the value that a change of the key "a" needs, so it pauses. */
    private suspend fun engineWaitingForTheValueOfA(app: FakeApp): StoreEngine {
        val engine = engineWithWaitingChanges(app, "a")
        val hasSentFirst = CompletableDeferred<Unit>()
        app.onFetch = { _, _ -> offline }
        app.onPush = { hasSentFirst.complete(Unit).let { _ -> saved(it) } }
        engine.wake()
        hasSentFirst.await()
        app.activities.first { it == 0 }
        return engine
    }

    @Test
    fun aNewChangeDoesNotEndThePauseAfterAConflictWhoseFetchFailed() =
        runBlocking {
            val fetches = Channel<Unit>(capacity = 10)
            val app =
                FakeApp(
                    onFetch = { _, _ ->
                        fetches.send(Unit)
                        FetchAnswer.Failed(appFailure("offline"))
                    },
                    onPush = { PushAnswer.Conflict },
                )
            val engine = StoreEngine(app, directory = null, pushesAutomatically = true)
            engine.mutate("a", Edit.Append("milk"))
            withTimeout(20.seconds) { fetches.receive() }
            app.activities.first { it == 0 }
            val writes = CompletableDeferred<List<EnginePendingWrite>?>()
            engine.pendingWrites { writes.complete(it) }
            assertEquals(listOf(0), writes.await()?.map { it.failedAttempts }, "A conflict isn't a failed attempt.")
            engine.mutate("b", Edit.Append("bread"))
            assertEquals(null, withTimeoutOrNull(0.3.seconds) { fetches.receive() })
            engine.close()
        }

    @Test
    fun closeWaitsUntilTheFunctionsOfTheAppHaveEnded() =
        runBlocking {
            val running = MutableStateFlow(0)
            suspend fun runUntilCancelled(): Nothing {
                running.update { it + 1 }
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { delay(50.milliseconds) }
                    running.update { it - 1 }
                }
            }
            val app = FakeApp(onFetch = { _, _ -> runUntilCancelled() }, onPush = { runUntilCancelled() })
            val engine = StoreEngine(app, directory = null, pushesAutomatically = false)
            engine.mutate("a", Edit.Append("milk"))
            engine.pushPendingWrites { _, _ -> }
            engine.get("b", ReadPolicy.MustBeFresh) { _, _ -> }
            withTimeout(20.seconds) { running.first { it == 2 } }
            engine.close()
            assertEquals(0, running.value)
        }

    @Test
    fun wakingDoesNotOpenAStoreThatNothingUses() =
        runBlocking {
            var isOpened = false
            val directory =
                object : StoreDirectory {
                    override fun create(): DirectoryAnswer {
                        isOpened = true
                        return DirectoryAnswer(null, "There is no folder.")
                    }

                    override fun clear(): String? = null
                }
            val engine = StoreEngine(FakeApp(), directory, pushesAutomatically = false)
            engine.wake()
            engine.close()
            assertEquals(false, isOpened)
        }

    @Test
    fun reportsAnErrorOfTheAppUnchanged() =
        runBlocking {
            val failure = appFailure("offline")
            val engine = StoreEngine(FakeApp(onFetch = { _, _ -> FetchAnswer.Failed(failure) }), null, false)
            val thrown = assertFailsWith<EngineException> { engine.get("a") }
            assertTrue(thrown.failure === failure)
            engine.close()
        }

    @Test
    fun aChangeWhoseValueCannotBeSavedFails() =
        runBlocking {
            val engine = StoreEngine(FakeApp(), directory = null, pushesAutomatically = false)
            val thrown = assertFailsWith<EngineException> { engine.mutate("a", Edit.Append("secret")) }
            assertEquals("STORAGE: The text is secret.", thrown.message)
            assertEquals(true, engine.pushPendingWrites())
            engine.close()
        }
}
