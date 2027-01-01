package org.mobilenativefoundation.store6.swift

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Duration.Companion.microseconds

/**
 * A server that loses requests and answers until it [isReliable]. Until something deletes a text, it
 * only grows by words that are used once, so a lost or repeated change is visible. The server drops the
 * start of a key like "new-a".
 */
internal class RandomServer(
    seed: Int,
) {
    @Volatile
    var isReliable = false
    private val random = Random(seed)
    private val lock = Mutex()
    private val texts = mutableMapOf<String, String>()
    private val accepted = mutableSetOf<String>()

    /** How many functions of the app run. */
    val running = MutableStateFlow(0)

    val app =
        FakeApp(
            onFetch = { key, _ ->
                answer {
                    val text = texts[key]
                    if (text == null) FetchAnswer.Missing else FetchAnswer.Value(text, etag = text)
                } ?: FetchAnswer.Failed(appFailure("offline"))
            },
            onPush = { request ->
                answer {
                    val key = request.key.removePrefix("new-")
                    val isRepeated = request.idempotencyKey in accepted
                    if (!isRepeated && texts[key] != request.base) return@answer PushAnswer.Conflict
                    if (!isRepeated) {
                        accepted += request.idempotencyKey
                        val value = request.value as String?
                        if (value == null) texts -= key else texts[key] = value
                    }
                    // Also a repeated request gets the newest text.
                    val text = texts[key] ?: return@answer PushAnswer.Deleted
                    PushAnswer.Saved(text, text, if (key == request.key) null else EncodingAnswer(key, null))
                } ?: PushAnswer.Failed(appFailure("offline"))
            },
        )

    /** Another client adds a word. A new key belongs to this client until the server has a value for it. */
    suspend fun add(
        key: String,
        word: String,
    ) = lock.withLock {
        val text = texts[key.removePrefix("new-")]
        if (text != null || !key.startsWith("new-")) texts[key.removePrefix("new-")] = text.orEmpty() + " $word;"
    }

    /** Another client deletes a text. */
    suspend fun remove(key: String) = lock.withLock { texts -= key }

    suspend fun words(key: String): List<String> = lock.withLock { wordsOf(texts[key.removePrefix("new-")]) }

    suspend fun acceptedCount(): Int = lock.withLock { accepted.size }

    /** Returns null if the request or its answer is lost. */
    private suspend fun <Answer> answer(operation: () -> Answer): Answer? {
        running.update { it + 1 }
        try {
            val (before, after, luck) = lock.withLock { List(3) { random.nextInt(300) } }
            pause(before)
            if (luck < 30 && !isReliable) return null
            val answer = lock.withLock { operation() }
            pause(after)
            return answer.takeUnless { luck in 30..<60 && !isReliable }
        } finally {
            running.update { it - 1 }
        }
    }

    private suspend fun pause(microseconds: Int) {
        if (microseconds < 100) yield() else delay(microseconds.microseconds)
    }
}

/** Runs a test once for each seed. A failure names its seed. */
internal fun forEachSeed(
    count: Int,
    test: suspend (seed: Int) -> Unit,
) = repeat(count) { seed ->
    try {
        runBlocking { test(seed) }
    } catch (failure: Throwable) {
        throw AssertionError("seed $seed", failure)
    }
}

/** Adds one word to a text. */
internal fun addWord(word: String): Edit = Edit.Append(" $word;")

internal fun wordsOf(text: Any?): List<String> = (text as String?).orEmpty().split(' ', ';').filter { it.isNotEmpty() }

/**
 * Reports each failure of the store itself. If [onlyGrows], also reports each word of this client that
 * goes away. A word of another client can go away for a moment. If a fetch returns before the answer of
 * a push that the server accepted earlier, that answer replaces the newer text until the store has
 * fetched again.
 */
internal class WordStream(
    engine: StoreEngine,
    key: String,
    policy: ReadPolicy,
    onlyGrows: Boolean,
    private val report: (String) -> Unit,
) {
    private val newest = MutableStateFlow<EngineSnapshot?>(null)

    init {
        engine.stream(key, policy) { snapshot ->
            val before = wordsOf(newest.value?.value).filterNot { it.startsWith("server.") }
            val after = wordsOf(snapshot?.value)
            val hasLostWords = snapshot != null && !after.containsAll(before)
            if (onlyGrows && hasLostWords) report("$key: $before is followed by $after")
            snapshot?.failure?.let { if (it.kind != EngineFailureKind.APP) report("$key: ${it.kind}, ${it.message}") }
            newest.value = snapshot
        }
    }

    /** Waits until nothing is going on and the stream shows a value, or a reason why there is none. */
    suspend fun awaitRest() {
        newest.first { it != null && it.isAtRest() && (it.value != null || it.isMissing || it.failure != null) }
    }

    /** Waits until nothing is going on and the stream shows the server's value. */
    suspend fun awaitFinal(words: List<String>) {
        newest.first { it != null && it.isAtRest() && wordsOf(it.value) == words }
    }

    private fun EngineSnapshot.isAtRest(): Boolean = !isFetching && !hasPendingWrites
}
