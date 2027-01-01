@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations

import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import kotlin.jvm.JvmField

/** The stable public presence names used by acknowledgement and adoption reporting. */
@ExperimentalStoreApi
public enum class MutationPresenceState {
    PRESENT,
    ABSENT,
}

/**
 * The total public mapping of every nonterminal active execution phase.
 *
 * `UNPREPARED`/`READY` map to [PENDING], `INFLIGHT` to [INFLIGHT], `REFRESH_REQUIRED` to
 * [REFRESHING], `ACKED` to [ADOPTING], and `EFFECTS_PENDING` to [APPLYING_EFFECTS]. Parked
 * executions appear only in dead letters; retired executions appear in neither inspection API.
 *
 * Only the library creates states. A minor release can add one, so a `when` over a state needs an
 * `else` branch.
 */
@ExperimentalStoreApi
public class MutationPendingState internal constructor(
    /** The name of the constant, such as `PENDING`. */
    @ExperimentalStoreApi
    public val name: String,
) {
    /** Returns true if [other] is a [MutationPendingState] with the same [name]. */
    override fun equals(other: Any?): Boolean = other is MutationPendingState && other.name == name

    override fun hashCode(): Int = name.hashCode()

    /** Returns [name]. */
    override fun toString(): String = name

    @ExperimentalStoreApi
    public companion object {
        @ExperimentalStoreApi
        @JvmField
        public val PENDING: MutationPendingState = MutationPendingState("PENDING")

        @ExperimentalStoreApi
        @JvmField
        public val INFLIGHT: MutationPendingState = MutationPendingState("INFLIGHT")

        @ExperimentalStoreApi
        @JvmField
        public val REFRESHING: MutationPendingState = MutationPendingState("REFRESHING")

        @ExperimentalStoreApi
        @JvmField
        public val ADOPTING: MutationPendingState = MutationPendingState("ADOPTING")

        @ExperimentalStoreApi
        @JvmField
        public val APPLYING_EFFECTS: MutationPendingState = MutationPendingState("APPLYING_EFFECTS")
    }
}

/**
 * The broad, append-only classification of a normalized mutation failure.
 *
 * A minor release can add a kind, so a `when` over a kind needs an `else` branch.
 */
@ExperimentalStoreApi
public class MutationFailureKind internal constructor(
    /** The name of the constant, such as `CODEC`. */
    @ExperimentalStoreApi
    public val name: String,
) {
    /** Returns true if [other] is a [MutationFailureKind] with the same [name]. */
    override fun equals(other: Any?): Boolean = other is MutationFailureKind && other.name == name

    override fun hashCode(): Int = name.hashCode()

    /** Returns [name]. */
    override fun toString(): String = name

    @ExperimentalStoreApi
    public companion object {
        /**
         * The registered [MutationKeyResolver] returned null, threw, or returned a mismatched pair.
         * If [MutationFailure.detail] is `attempt-key-redirected`, the server redirected the key after
         * the store prepared the write. This happens only in a journal that an earlier version of the
         * library wrote, or that stores with different client IDs share.
         */
        @ExperimentalStoreApi
        @JvmField
        public val IDENTITY: MutationFailureKind = MutationFailureKind("IDENTITY")

        /**
         * The codec could not encode a value or decode encoded bytes, or the mutator is not registered.
         * If [MutationFailure.detail] is `ack-value-encode`, the server accepted the write and the
         * codec could not encode the value that the server returned.
         */
        @ExperimentalStoreApi
        @JvmField
        public val CODEC: MutationFailureKind = MutationFailureKind("CODEC")

        /** A registered projection function threw before transport. */
        @ExperimentalStoreApi
        @JvmField
        public val PROJECTION: MutationFailureKind = MutationFailureKind("PROJECTION")

        /** The backend broke the acknowledgement, alias, or retirement-checkpoint protocol. */
        @ExperimentalStoreApi
        @JvmField
        public val PROTOCOL: MutationFailureKind = MutationFailureKind("PROTOCOL")

        /** A precondition conflict ended the intent: the policy threw, or the repeat bound was hit. */
        @ExperimentalStoreApi
        @JvmField
        public val CONFLICT: MutationFailureKind = MutationFailureKind("CONFLICT")

        /**
         * [MutationServer.push] or [MutationServer.retire] threw a non-cancellation failure, or the
         * refresh that a conflicted intent needs before it can resume failed. A failed refresh leaves
         * the intent in [MutationPendingState.REFRESHING] for a later pass. A push that throws a
         * [MutationRejectedException] has the kind [REJECTED] instead.
         */
        @ExperimentalStoreApi
        @JvmField
        public val TRANSPORT: MutationFailureKind = MutationFailureKind("TRANSPORT")

        /** Writing a durable acknowledgement into the Store failed. */
        @ExperimentalStoreApi
        @JvmField
        public val ADOPTION: MutationFailureKind = MutationFailureKind("ADOPTION")

        /** Applying a durable invalidation effect to its target failed. */
        @ExperimentalStoreApi
        @JvmField
        public val EFFECT: MutationFailureKind = MutationFailureKind("EFFECT")

        /**
         * A journal-storage operation failed, or the read of the confirmed value that an intent needs
         * before its first push failed. A failed read leaves the intent in
         * [MutationPendingState.PENDING] for a later pass.
         */
        @ExperimentalStoreApi
        @JvmField
        public val PERSISTENCE: MutationFailureKind = MutationFailureKind("PERSISTENCE")

        /** The server refused the write: [MutationServer.push] threw a [MutationRejectedException]. */
        @ExperimentalStoreApi
        @JvmField
        public val REJECTED: MutationFailureKind = MutationFailureKind("REJECTED")

        /**
         * Returns the constant that has [name], or a new kind if this version has no such constant.
         *
         * A journal storage calls this to read a kind that it saved by its [name]. A later version of
         * Store can have saved a kind that this version does not know, so every name is legal.
         */
        @ExperimentalStoreApi
        public fun named(name: String): MutationFailureKind =
            constants.firstOrNull { constant -> constant.name == name } ?: MutationFailureKind(name)

        private val constants: List<MutationFailureKind> =
            listOf(
                IDENTITY,
                CODEC,
                PROJECTION,
                PROTOCOL,
                CONFLICT,
                TRANSPORT,
                ADOPTION,
                EFFECT,
                PERSISTENCE,
                REJECTED,
            )
    }
}

/**
 * A normalized, restart-safe failure record.
 *
 * A raw `StoreError` or `Throwable` is never persisted and never carried here. Sanitization
 * contract: `detail` is at most 128 UTF-8 bytes and `message` at most 1,024 UTF-8 bytes, each
 * truncated at a code-point boundary after control-character and stack-trace sanitization. The
 * library alone constructs failures.
 */
@ExperimentalStoreApi
public class MutationFailure internal constructor(
    /** The broad append-only failure classification. */
    @ExperimentalStoreApi
    public val kind: MutationFailureKind,

    /** Sanitized machine-readable detail; at most 128 UTF-8 bytes. */
    @ExperimentalStoreApi
    public val detail: String,

    /** Sanitized human-readable diagnostic; at most 1,024 UTF-8 bytes. */
    @ExperimentalStoreApi
    public val message: String,

    /** The failure occurrence time in Unix epoch milliseconds. */
    @ExperimentalStoreApi
    public val occurredAtEpochMillis: Long,
)

internal const val MUTATION_FAILURE_DETAIL_MAX_UTF8_BYTES: Int = 128
internal const val MUTATION_FAILURE_MESSAGE_MAX_UTF8_BYTES: Int = 1024

/**
 * The library-side [MutationFailure] factory enforcing the sanitization contract: stack-trace
 * lines are dropped (first line only), remaining ISO control characters are removed, and the
 * result is truncated to the UTF-8 byte budget at a code-point boundary.
 */
internal fun sanitizedMutationFailure(
    kind: MutationFailureKind,
    detail: String,
    message: String,
    occurredAtEpochMillis: Long,
): MutationFailure =
    MutationFailure(
        kind = kind,
        detail = sanitizeForFailure(detail, MUTATION_FAILURE_DETAIL_MAX_UTF8_BYTES),
        message = sanitizeForFailure(message, MUTATION_FAILURE_MESSAGE_MAX_UTF8_BYTES),
        occurredAtEpochMillis = occurredAtEpochMillis,
    )

private fun sanitizeForFailure(
    raw: String,
    maxUtf8Bytes: Int,
): String {
    val firstLine = raw.substringBefore('\n').substringBefore('\r')
    val withoutControls = firstLine.filterNot(Char::isISOControl)
    return truncateUtf8AtCodePointBoundary(withoutControls, maxUtf8Bytes)
}

private fun truncateUtf8AtCodePointBoundary(
    value: String,
    maxUtf8Bytes: Int,
): String {
    var usedBytes = 0
    var index = 0
    while (index < value.length) {
        val character = value[index]
        val isSurrogatePair =
            character.isHighSurrogate() &&
                index + 1 < value.length &&
                value[index + 1].isLowSurrogate()
        val codePointBytes =
            when {
                isSurrogatePair -> 4
                character.code < 0x80 -> 1
                character.code < 0x800 -> 2
                else -> 3
            }
        if (usedBytes + codePointBytes > maxUtf8Bytes) break
        usedBytes += codePointBytes
        index += if (isSurrogatePair) 2 else 1
    }
    return value.substring(0, index)
}

/**
 * A truthful snapshot of one nonterminal active intent.
 *
 * Snapshots are durable-identity carriers: they expose the identity pair rather than a
 * reconstructed `K`, so inspection needs no resolver.
 */
@ExperimentalStoreApi
public class PendingIntent internal constructor(
    /** Verbatim effective namespace of the intent. */
    @ExperimentalStoreApi
    public val namespace: String,

    /** Verbatim effective canonical id of the intent. */
    @ExperimentalStoreApi
    public val canonicalId: String,

    /** The opaque public id assigned at enqueue. */
    @ExperimentalStoreApi
    public val mutationId: String,

    /** The registered mutator storage identity. */
    @ExperimentalStoreApi
    public val mutatorId: String,

    /** The public mapping of the current active execution phase. */
    @ExperimentalStoreApi
    public val state: MutationPendingState,

    /** Completed network attempts for the current generation. */
    @ExperimentalStoreApi
    public val attempt: Int,

    /** The durable enqueue time in Unix epoch milliseconds. */
    @ExperimentalStoreApi
    public val createdAtEpochMillis: Long,
)

/** What a [DeadLetter] shows about whether the server accepted the intent. */
@ExperimentalStoreApi
public enum class MutationAcceptance {
    /**
     * The intent was never sent, or the server answered its last generation with a conflict or
     * refused it.
     */
    NOT_ACCEPTED,

    /**
     * The intent's last generation was prepared for sending, and the journal has no
     * acknowledgement, conflict, or refusal for it. The server can have accepted it.
     */
    UNKNOWN,

    /** The server acknowledged the intent, and the store could not use the acknowledgement. */
    ACCEPTED,
}

/**
 * A durably parked intent. Dead letters contain only parked entries; parking is legal only
 * before a successful acknowledgement is durably recorded, and a parked sequence never re-enters
 * the executable FIFO. [MutationStore.discardDeadLetter] removes a dead letter, and
 * [MutationStore.requeueDeadLetter] replaces it with a new intent.
 */
@ExperimentalStoreApi
public class DeadLetter internal constructor(
    /** Verbatim effective namespace of the parked intent. */
    @ExperimentalStoreApi
    public val namespace: String,

    /** Verbatim effective canonical id of the parked intent. */
    @ExperimentalStoreApi
    public val canonicalId: String,

    /** The opaque public id assigned at enqueue. */
    @ExperimentalStoreApi
    public val mutationId: String,

    /** The registered mutator storage identity. */
    @ExperimentalStoreApi
    public val mutatorId: String,

    /** The generation current when the intent parked; 0 before first preparation. */
    @ExperimentalStoreApi
    public val generation: Int,

    /** Completed network attempts when the intent parked. */
    @ExperimentalStoreApi
    public val attempts: Int,

    /** The normalized terminal parked reason. */
    @ExperimentalStoreApi
    public val failure: MutationFailure,

    /** The park commit time in Unix epoch milliseconds. */
    @ExperimentalStoreApi
    public val parkedAtEpochMillis: Long,

    /** Whether the server accepted the parked intent, as far as the journal shows. */
    @ExperimentalStoreApi
    public val acceptance: MutationAcceptance,
)

/**
 * An ephemeral projection-failure report carrying the exact local `Throwable`.
 *
 * The same throw parks the row with a normalized durable `PROJECTION` failure; the throwable
 * itself never crosses restart.
 */
@ExperimentalStoreApi
public class PoisonedIntent internal constructor(
    /** The opaque public id assigned at enqueue. */
    @ExperimentalStoreApi
    public val mutationId: String,

    /** The identifier of the registered projection that threw. */
    @ExperimentalStoreApi
    public val mutatorId: String,

    /** The exact failure thrown by the projection; in-process only, never durable. */
    @ExperimentalStoreApi
    public val failure: Throwable,
)
