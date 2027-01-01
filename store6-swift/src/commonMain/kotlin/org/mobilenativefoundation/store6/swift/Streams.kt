package org.mobilenativefoundation.store6.swift

import kotlinx.coroutines.Job

/** The open streams of a store. They stay open when a reset replaces its [OpenStore]. */
internal class Streams {
    val values = mutableSetOf<ValueStream>()
    val pendingWrites = mutableSetOf<WriteStream>()
    val failedWrites = mutableSetOf<WriteStream>()
}

/** What a stream shows. */
internal data class Shown(
    val value: SwiftValue? = null,
    val isMissing: Boolean = false,
    val isFetching: Boolean = false,
    val hasPendingWrites: Boolean = false,
    val fetchedAt: Long? = null,
    val failure: EngineFailure? = null,
) {
    /** Whether there is no value, and nothing tells the app why. */
    val isUnexplained: Boolean
        get() = value == null && !isMissing && !isFetching && failure == null
}

internal class ValueStream(
    /** The newest key of the value. */
    var key: String,
    val policy: ReadPolicy,
    private val receive: (EngineSnapshot?) -> Unit,
) {
    /** Whether the stream does nothing until the app uses its key. That is so at the start and after a reset. */
    var isIdle: Boolean = true

    /** Whether the stream hides the saved value until a fetch has succeeded. */
    var waitsForFetch: Boolean = false

    /** Runs until the value reaches its [ReadPolicy.MaxAge]. */
    var expiry: Job? = null
    private var last: Shown? = null

    /** Returns whether the stream showed something else before. */
    fun show(next: Shown): Boolean {
        if (next == last) return false
        last = next
        receive(
            EngineSnapshot(
                value = next.value?.swift,
                isMissing = next.isMissing,
                isFetching = next.isFetching,
                hasPendingWrites = next.hasPendingWrites,
                fetchedAt = next.fetchedAt,
                failure = next.failure,
            ),
        )
        return true
    }

    fun end() {
        expiry?.cancel()
        receive(null)
    }
}

internal class WriteStream(
    private val receive: (List<SavedWrite>?) -> Unit,
) {
    private var last: List<Any>? = null

    fun show(writes: List<SavedWrite>) {
        val next = writes.map { Triple(it.id, it.key, it.failedAttempts) }
        if (next == last) return
        last = next
        receive(writes)
    }

    fun end() {
        receive(null)
    }
}
