@file:OptIn(ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.swift

import kotlinx.coroutines.CancellationException
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.StoreError
import org.mobilenativefoundation.store6.core.StoreException
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.mutations.MutationCodec

/** A key of the app as JSON. */
internal data class SwiftKey(
    val json: String,
) : StoreKey {
    override val namespace: StoreNamespace
        get() = SwiftNamespace

    override fun canonicalId(): String = json
}

/** Each store has its own database, so all of its keys share one namespace. */
internal val SwiftNamespace = StoreNamespace("swift")

/** A value of the app. It starts as a Swift object or as JSON, and creates the other form on demand. */
internal class SwiftValue private constructor(
    private val delegate: StoreDelegate,
    lazySwift: Lazy<Any?>,
    private val lazyJson: Lazy<String>,
    /** Whether the value is the answer of a fetch. */
    val isFetched: Boolean = false,
) {
    /** The Swift object, or null if this version of the app can't decode the JSON. */
    val swift: Any? by lazySwift

    /** Throws [StoreFailure] if the app's type can't encode the value. */
    val json: String by lazyJson

    /** Swift decides what is equal. Equal JSON answers the question without decoding it. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SwiftValue) return false
        if (lazyJson.isInitialized() && other.lazyJson.isInitialized() && json == other.json) return true
        val mine = swift ?: return false
        val theirs = other.swift ?: return false
        return delegate.areEqual(mine, theirs)
    }

    override fun hashCode(): Int = 0

    companion object {
        fun ofSwift(
            value: Any,
            delegate: StoreDelegate,
            isFetched: Boolean = false,
        ): SwiftValue =
            SwiftValue(delegate, lazyOf(value), lazy { delegate.encodeValue(value).orThrow() }, isFetched)

        fun ofJson(
            json: String,
            delegate: StoreDelegate,
        ): SwiftValue = SwiftValue(delegate, lazy { delegate.decodeValue(json) }, lazyOf(json))

        /** A value that the store can't save, so that the Kotlin store refuses the server's answer. */
        fun unusable(
            answer: EncodingAnswer,
            delegate: StoreDelegate,
        ): SwiftValue = SwiftValue(delegate, lazyOf(null), lazy { answer.orThrow() })
    }
}

/** A change of the app, with what the store must know to apply it after a restart. */
internal class SwiftChange(
    private val delegate: StoreDelegate,
    /** Whether the key had a value when the app made the change. */
    val startedFromValue: Boolean,
    val key: String,
    swift: Any?,
    private val json: String,
) {
    /** The Swift object, or null if this version of the app can't decode the JSON. */
    val swift: Any? by lazy { swift ?: delegate.decodeChange(json) }

    /** The Swift object. Throws [StoreFailure] if this version of the app can't decode the JSON. */
    fun decoded(): Any = swift ?: throw StoreFailure(EngineFailureKind.STORAGE, UNREADABLE_CHANGE)

    /**
     * Returns the value after this change. Throws [StoreFailure] if the change doesn't fit [value] or
     * can't be decoded.
     */
    fun appliedTo(value: SwiftValue?): SwiftValue? {
        val answer = delegate.apply(decoded(), value?.swift)
        answer.failure?.let { throw StoreFailure(it) }
        return answer.value?.let { SwiftValue.ofSwift(it, delegate) }
    }

    /** The JSON of a key or a change contains no line break. */
    fun encoded(): String = "${if (startedFromValue) 1 else 0}\n$key\n$json"

    companion object {
        fun decode(
            text: String,
            delegate: StoreDelegate,
        ): SwiftChange {
            val (startedFromValue, key, json) = text.split('\n', limit = 3)
            return SwiftChange(delegate, startedFromValue == "1", key, null, json)
        }
    }
}

internal const val UNREADABLE_CHANGE: String = "This version of the app can't decode the change."

/** Carries an [EngineFailure] through Kotlin code. */
internal class StoreFailure(
    val failure: EngineFailure,
) : Exception(failure.message) {
    constructor(kind: EngineFailureKind, message: String) : this(EngineFailure(kind, message, null))
}

/** Finds out why the Kotlin store threw [throwable]. */
internal fun failureOf(throwable: Throwable): EngineFailure {
    var cause: Throwable? = throwable
    while (cause != null) {
        when {
            cause is StoreFailure -> return cause.failure
            cause is CancellationException ->
                return EngineFailure(EngineFailureKind.CANCELLED, "The call was cancelled.", null)
            cause.isDamagedFile() -> return EngineFailure(EngineFailureKind.DAMAGED, "The saved data is damaged.", null)
            cause is StoreException && cause.error is StoreError.Missing ->
                return EngineFailure(EngineFailureKind.MISSING, "The value does not exist.", null)
        }
        cause = cause.cause
    }
    return EngineFailure(EngineFailureKind.STORAGE, throwable.message ?: throwable.toString(), null)
}

internal fun EncodingAnswer.orThrow(): String =
    json ?: throw StoreFailure(EngineFailureKind.STORAGE, problem.orEmpty())

internal class SwiftValueCodec(
    private val delegate: StoreDelegate,
) : MutationCodec<SwiftValue> {
    override fun encode(value: SwiftValue): ByteArray = value.json.encodeToByteArray()

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ): SwiftValue = SwiftValue.ofJson(bytes.decodeToString(), delegate)
}

internal class SwiftChangeCodec(
    private val delegate: StoreDelegate,
) : MutationCodec<SwiftChange> {
    override fun encode(value: SwiftChange): ByteArray = value.encoded().encodeToByteArray()

    override fun decode(
        version: Int,
        bytes: ByteArray,
    ): SwiftChange = SwiftChange.decode(bytes.decodeToString(), delegate)
}
