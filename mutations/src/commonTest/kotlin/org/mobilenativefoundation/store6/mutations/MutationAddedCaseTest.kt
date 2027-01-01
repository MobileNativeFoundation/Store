@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/** An app handles an event, a failure kind or a state that a later version of Store adds. */
class MutationAddedCaseTest {
    @Test
    fun addedClientEvent_reachesTheElseBranch() {
        assertEquals("other", describe(AddedClientEvent()))
    }

    @Test
    fun addedIntentEvent_reachesTheElseBranch() {
        assertEquals("other", describe(AddedIntentEvent()))
    }

    @Test
    fun addedFailureKind_reachesTheElseBranchAndKeepsItsName() {
        val added = MutationFailureKind.named("ADDED_LATER")
        val description =
            when (added) {
                MutationFailureKind.REJECTED -> "rejected"
                MutationFailureKind.CODEC -> "codec"
                else -> "other: ${added.name}"
            }

        assertEquals("other: ADDED_LATER", description)
    }

    @Test
    fun addedState_reachesTheElseBranch() {
        val description =
            when (MutationPendingState("ADDED_LATER")) {
                MutationPendingState.PENDING -> "pending"
                else -> "other"
            }

        assertEquals("other", description)
    }

    @Test
    fun namedKind_isTheConstantWithThatName() {
        val constants =
            listOf(
                MutationFailureKind.IDENTITY,
                MutationFailureKind.CODEC,
                MutationFailureKind.PROJECTION,
                MutationFailureKind.PROTOCOL,
                MutationFailureKind.CONFLICT,
                MutationFailureKind.TRANSPORT,
                MutationFailureKind.ADOPTION,
                MutationFailureKind.EFFECT,
                MutationFailureKind.PERSISTENCE,
                MutationFailureKind.REJECTED,
            )

        constants.forEach { constant ->
            assertSame(constant, MutationFailureKind.named(constant.name))
        }
    }

    @Test
    fun addedKindsWithTheSameName_areEqual() {
        val first = MutationFailureKind.named("ADDED_LATER")
        val second = MutationFailureKind.named("ADDED_LATER")

        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertEquals("ADDED_LATER", first.toString())
        assertNotEquals(MutationFailureKind.CODEC, first)
    }

    @Test
    fun stateAndKindWithTheSameName_areNotEqual() {
        val state: Any = MutationPendingState.PENDING

        assertNotEquals(MutationFailureKind.named("PENDING"), state)
        assertNotEquals(state, MutationFailureKind.named("PENDING"))
    }

    private fun describe(event: MutationEvent): String =
        when (event) {
            is MutationParked -> "parked"
            is MutationRetired -> "retired"
            else -> "other"
        }

    private class AddedClientEvent : MutationEvent() {
        override val occurredAtEpochMillis: Long = 1L
    }

    private class AddedIntentEvent : MutationIntentEvent() {
        override val mutationId: String = "mutation-1"
        override val identity: MutationKeyIdentity = MutationKeyIdentity("items", "one")
        override val occurredAtEpochMillis: Long = 1L
    }
}
