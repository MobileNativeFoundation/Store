package org.mobilenativefoundation.store6.swift

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A change to a text. */
internal sealed interface Edit {
    val json: String

    data class Append(
        val text: String,
    ) : Edit {
        override val json: String get() = "append $text"
    }

    data object Delete : Edit {
        override val json: String get() = "delete"
    }
}

/** An error of the app. */
internal class AppError(
    val text: String,
)

internal fun appFailure(text: String): EngineFailure = EngineFailure(EngineFailureKind.APP, text, AppError(text))

/**
 * An app whose values are texts. Its JSON is the text itself. It can't encode a text that contains
 * "secret" and can't decode a text or a change that contains [unreadable].
 */
internal class FakeApp(
    var onFetch: suspend (key: String, etag: String?) -> FetchAnswer = { _, _ -> FetchAnswer.Missing },
    var onPush: suspend (EngineRequest) -> PushAnswer = { PushAnswer.Failed(appFailure("offline")) },
) : StoreDelegate {
    var unreadable: String = "unreadable"

    /** The id of the last fetch. */
    @Volatile
    var fetchId = 0L
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun fetch(
        key: String,
        etag: String?,
        fetchId: Long,
        completion: (FetchAnswer) -> Unit,
    ): Cancellation {
        this.fetchId = fetchId
        return answer(completion, FetchAnswer::Failed) { onFetch(key, etag) }
    }

    override fun push(
        request: EngineRequest,
        completion: (PushAnswer) -> Unit,
    ): Cancellation = answer(completion, PushAnswer::Failed) { onPush(request) }

    private fun <Answer> answer(
        completion: (Answer) -> Unit,
        failed: (EngineFailure) -> Answer,
        function: suspend () -> Answer,
    ): Cancellation {
        val call = scope.async { function() }
        call.invokeOnCompletion { failure ->
            completion(if (failure == null) runBlocking { call.await() } else failed(appFailure(failure.toString())))
        }
        return Cancellation { call.cancel() }
    }

    override fun canDecodeKey(json: String): Boolean = unreadable !in json

    override fun encodeValue(value: Any): EncodingAnswer =
        if ("secret" in value as String) EncodingAnswer(null, "The text is secret.") else EncodingAnswer(value, null)

    override fun decodeValue(json: String): Any? = json.takeUnless { unreadable in it }

    override fun areEqual(
        first: Any,
        second: Any,
    ): Boolean = first == second

    override fun decodeChange(json: String): Any? =
        when {
            unreadable in json -> null
            json == "delete" -> Edit.Delete
            else -> Edit.Append(json.removePrefix("append "))
        }

    /**
     * Appending has no effect if the value already contains the text. Nothing can be appended to a text
     * that ends with a full stop.
     */
    override fun apply(
        change: Any,
        value: Any?,
    ): ApplyAnswer {
        val text = value as String?
        return when (val edit = change as Edit) {
            is Edit.Append ->
                when {
                    text == null -> ApplyAnswer(edit.text, null)
                    edit.text in text -> ApplyAnswer(text, null)
                    text.endsWith(".") -> ApplyAnswer(null, appFailure("The text is finished."))
                    else -> ApplyAnswer(text + edit.text, null)
                }
            Edit.Delete -> ApplyAnswer(null, null)
        }
    }

    /** How many activities run. */
    val activities = MutableStateFlow(0)

    override fun beginActivity(): Cancellation {
        activities.update { it + 1 }
        return Cancellation { activities.update { it - 1 } }
    }
}

/**
 * Answers each push only after a fetch has returned [fetchedDuringPush], which is newer than the answer.
 * Null means that the server has no value.
 */
internal class OvertakingServer(
    private val fetchedDuringPush: String?,
) {
    val fetches = MutableStateFlow(0)
    private var value: String? = "milk"
    private val hasAccepted = CompletableDeferred<Unit>()
    private val mayAnswer = CompletableDeferred<Unit>()
    val app =
        FakeApp(
            onFetch = { _, _ ->
                fetches.update { it + 1 }
                value?.let { FetchAnswer.Value(it, etag = null) } ?: FetchAnswer.Missing
            },
            onPush = { request ->
                value = fetchedDuringPush
                hasAccepted.complete(Unit)
                mayAnswer.await()
                request.value?.let { PushAnswer.Saved(it, etag = null, key = null) } ?: PushAnswer.Deleted
            },
        )

    /** Runs [beforeAnswer] after the fetch and before the answer of the push. */
    suspend fun pushWhileFetching(
        engine: StoreEngine,
        beforeAnswer: suspend () -> Unit = {},
    ) = coroutineScope {
        val push = async(start = CoroutineStart.UNDISPATCHED) { engine.pushPendingWrites() }
        hasAccepted.await()
        // This fails if the server has no value or if the pending write is a deletion.
        runCatching { engine.get("a", ReadPolicy.MustBeFresh) }
        assertEquals(2, fetches.value)
        beforeAnswer()
        mayAnswer.complete(Unit)
        assertEquals(true, push.await())
    }
}

/** Accepts each push at once. Answers a fetch only when the test does that. */
internal class SlowServer {
    private val fetches = Channel<CompletableDeferred<FetchAnswer>>(Channel.UNLIMITED)
    val app =
        FakeApp(
            onFetch = { _, _ -> CompletableDeferred<FetchAnswer>().also { fetches.send(it) }.await() },
            onPush = { request ->
                request.value?.let { PushAnswer.Saved(it, etag = null, key = null) } ?: PushAnswer.Deleted
            },
        )

    suspend fun nextFetch(): CompletableDeferred<FetchAnswer> = withTimeout(20.seconds) { fetches.receive() }

    /** Lets the server accept [change] after the next fetch has begun, and then answers the fetch. */
    suspend fun answerFetchAfterPush(
        engine: StoreEngine,
        change: Edit,
        answer: FetchAnswer,
    ) {
        val fetch = nextFetch()
        engine.mutate("a", change)
        assertEquals(true, engine.pushPendingWrites())
        fetch.complete(answer)
    }
}

internal class EngineException(
    val failure: EngineFailure,
) : Exception("${failure.kind}: ${failure.message}")

private fun Continuation<*>.fail(failure: EngineFailure) = resumeWithException(EngineException(failure))

internal suspend fun StoreEngine.get(
    key: String,
    policy: ReadPolicy = ReadPolicy.CachedOrFetch,
): Any? =
    suspendCancellableCoroutine { continuation ->
        val call =
            get(key, policy) { value, failure ->
                if (failure == null) continuation.resume(value) else continuation.fail(failure)
            }
        continuation.invokeOnCancellation { call.cancel() }
    }

internal suspend fun StoreEngine.pushPendingWrites(): Boolean =
    suspendCancellableCoroutine { continuation ->
        val call =
            pushPendingWrites { isDone, failure ->
                if (failure == null) continuation.resume(isDone) else continuation.fail(failure)
            }
        continuation.invokeOnCancellation { call.cancel() }
    }

internal suspend fun StoreEngine.mutate(
    key: String,
    edit: Edit,
) = complete { mutate(key, edit, edit.json, it) }

/** Waits for one of the functions that only report a failure. */
internal suspend fun complete(call: ((EngineFailure?) -> Unit) -> Unit) {
    val failure = suspendCancellableCoroutine { continuation -> call { continuation.resume(it) } }
    if (failure != null) throw EngineException(failure)
}

internal suspend fun StoreEngine.close() =
    suspendCancellableCoroutine { continuation -> close { continuation.resume(Unit) } }

/** The snapshots of a stream, newest last. */
internal class Snapshots(
    engine: StoreEngine,
    key: String,
    policy: ReadPolicy = ReadPolicy.CachedOrFetch,
) {
    private val channel = Channel<EngineSnapshot?>(Channel.UNLIMITED)
    private val call = engine.stream(key, policy) { channel.trySend(it) }

    suspend fun next(): EngineSnapshot? = withTimeout(20.seconds) { channel.receive() }

    /** Skips the snapshots until one fits. */
    suspend fun first(predicate: (EngineSnapshot) -> Boolean): EngineSnapshot {
        while (true) next()?.let { if (predicate(it)) return it }
    }

    fun cancel() = call.cancel()
}

internal fun EngineSnapshot.describe(): String =
    buildString {
        append(value)
        if (isMissing) append(", missing")
        if (isFetching) append(", fetching")
        if (hasPendingWrites) append(", pending")
        failure?.let { append(", ${it.kind}: ${it.message}") }
    }
