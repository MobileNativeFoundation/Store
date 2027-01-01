@file:OptIn(ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.swift

import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.mutations.MutationFailureKind

/** How current a value must be for one read. */
public sealed class ReadPolicy {
    public object CachedOrFetch : ReadPolicy()

    public class MaxAge(
        seconds: Double,
    ) : ReadPolicy() {
        /** Not a number counts as 0, because no comparison with it is true. */
        public val seconds: Double = if (seconds.isNaN()) 0.0 else seconds
    }

    public object MustBeFresh : ReadPolicy()

    public object StaleIfError : ReadPolicy()

    public object LocalOnly : ReadPolicy()
}

public enum class EngineFailureKind {
    /** A function of the app threw [EngineFailure.error]. */
    APP,
    MISSING,
    DAMAGED,
    STORAGE,
    CLOSED,
    CANCELLED,
}

/** Why a call failed. Kotlin returns every failure, because an exception would end the app. */
public class EngineFailure(
    public val kind: EngineFailureKind,
    /** For logs, except for [EngineFailureKind.APP], where it describes the app's error. */
    public val message: String,
    public val error: Any?,
)

/** The state of one key for one stream. */
public class EngineSnapshot internal constructor(
    public val value: Any?,
    public val isMissing: Boolean,
    public val isFetching: Boolean,
    public val hasPendingWrites: Boolean,
    /** In milliseconds since 1970. */
    public val fetchedAt: Long?,
    public val failure: EngineFailure?,
)

public class EnginePendingWrite internal constructor(
    public val id: String,
    public val key: String,
    public val change: Any,
    /** In milliseconds since 1970. */
    public val createdAt: Long,
    public val failedAttempts: Int,
)

public class EngineFailedWrite internal constructor(
    public val id: String,
    public val key: String,
    /** Null if this version of the app can't decode it. */
    public val change: Any?,
    /** In milliseconds since 1970. */
    public val createdAt: Long,
    /** In milliseconds since 1970. */
    public val failedAt: Long,
    public val reason: EngineFailureReason,
    public val message: String,
)

public enum class EngineFailureReason {
    REJECTED,
    CONFLICT,
    NOT_APPLICABLE,
    UNREADABLE,
}

/** Returns null if this version of the app can't decode the change. */
internal fun SavedWrite.toPendingWrite(): EnginePendingWrite? =
    change.swift?.let { EnginePendingWrite(id, key, it, createdAt, failedAttempts) }

internal fun SavedWrite.toFailedWrite(): EngineFailedWrite {
    val failure = checkNotNull(failure)
    return EngineFailedWrite(
        id = id,
        key = key,
        change = change.swift,
        createdAt = createdAt,
        failedAt = failure.occurredAt,
        reason =
            when (failure.kind) {
                MutationFailureKind.REJECTED -> EngineFailureReason.REJECTED
                MutationFailureKind.CONFLICT ->
                    if (failure.detail == "conflict-unchanged-bound") {
                        EngineFailureReason.CONFLICT
                    } else {
                        EngineFailureReason.NOT_APPLICABLE
                    }
                MutationFailureKind.PROJECTION -> EngineFailureReason.NOT_APPLICABLE
                else -> EngineFailureReason.UNREADABLE
            },
        message = failure.message,
    )
}
