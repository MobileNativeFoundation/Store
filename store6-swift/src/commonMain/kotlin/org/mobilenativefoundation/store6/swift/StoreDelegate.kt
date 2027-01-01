package org.mobilenativefoundation.store6.swift

/**
 * The work of one store that only Swift can do, because only Swift knows the app's types and
 * functions.
 *
 * Keys, values and changes cross the boundary as JSON, or as Swift objects that Kotlin stores and
 * returns. Kotlin calls these functions from background threads, some of them at the same time.
 * They must not throw.
 */
public interface StoreDelegate {
    /**
     * Calls [completion] once, also after a cancellation. If the app's function invalidates values, pass
     * [fetchId] to the [StoreEngine].
     */
    public fun fetch(
        key: String,
        etag: String?,
        fetchId: Long,
        completion: (FetchAnswer) -> Unit,
    ): Cancellation

    /** Calls [completion] once, also after a cancellation. */
    public fun push(
        request: EngineRequest,
        completion: (PushAnswer) -> Unit,
    ): Cancellation

    public fun canDecodeKey(json: String): Boolean

    public fun encodeValue(value: Any): EncodingAnswer

    /** Returns null if this version of the app can't decode the value. */
    public fun decodeValue(json: String): Any?

    public fun areEqual(
        first: Any,
        second: Any,
    ): Boolean

    /** Returns null if this version of the app can't decode the change. */
    public fun decodeChange(json: String): Any?

    public fun apply(
        change: Any,
        value: Any?,
    ): ApplyAnswer

    /** Asks the system to let the app run in the background until the result is cancelled. */
    public fun beginActivity(): Cancellation
}

/** The folder of a store on disk. Swift creates it, because it sets attributes of the file system. */
public interface StoreDirectory {
    /** Creates the folder if it doesn't exist. */
    public fun create(): DirectoryAnswer

    /** Deletes everything in the folder. Returns why that failed, or null. */
    public fun clear(): String?
}

/** Stops the work behind a call. Has no effect after the work has ended. */
public fun interface Cancellation {
    public fun cancel()
}

/** Has [path], or [problem] if the folder couldn't be created. */
public class DirectoryAnswer(
    /** The same for every spelling of the folder's path. */
    public val path: String?,
    public val problem: String?,
)

/** Has [json], or [problem] if the value couldn't be encoded. */
public class EncodingAnswer(
    public val json: String?,
    public val problem: String?,
)

/** Has the [value] after the change, null if there is none, or the [failure] of the app's function. */
public class ApplyAnswer(
    public val value: Any?,
    public val failure: EngineFailure?,
)

public sealed class FetchAnswer {
    public class Value(
        public val value: Any,
        public val etag: String?,
    ) : FetchAnswer()

    public object NotModified : FetchAnswer()

    public object Missing : FetchAnswer()

    public class Failed(
        public val failure: EngineFailure,
    ) : FetchAnswer()
}

public sealed class PushAnswer {
    public class Saved(
        public val value: Any,
        public val etag: String?,
        /** The key that the server chose, or null if it kept the old one. */
        public val key: EncodingAnswer?,
    ) : PushAnswer()

    public object Deleted : PushAnswer()

    public object Conflict : PushAnswer()

    public class Rejected(
        public val reason: String,
    ) : PushAnswer()

    public class Failed(
        public val failure: EngineFailure,
    ) : PushAnswer()
}

/** One change for the app's `push` function. */
public class EngineRequest internal constructor(
    public val key: String,
    public val change: Any,
    public val base: Any?,
    public val value: Any?,
    public val etag: String?,
    public val idempotencyKey: String,
    public val attempt: Int,
)
