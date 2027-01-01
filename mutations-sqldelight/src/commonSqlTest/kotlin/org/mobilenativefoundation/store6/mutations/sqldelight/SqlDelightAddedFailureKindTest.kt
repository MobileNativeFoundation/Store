@file:OptIn(org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class)

package org.mobilenativefoundation.store6.mutations.sqldelight

import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.mutations.MutationFailureKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

internal class SqlDelightAddedFailureKindTest {
    @Test
    fun kindSavedByALaterVersion_isReadWithItsName() = runTest(timeout = 25.seconds) {
        val harness = freshJournalHarness()
        try {
            val storage = harness.storage()
            listOf("ADDED_LATER", "REJECTED").forEach { kind ->
                harness.executeRaw(
                    """INSERT INTO store6_mutation_failure(
                       client_id, client_sequence, generation, kind, detail, message, occurred_at)
                       VALUES ('client', 1, 1, '$kind', 'detail', 'message', 1)""",
                )
            }

            val kinds = storage.transaction { it.failures("client") }.map { failure -> failure.kind }

            assertEquals(listOf("ADDED_LATER", "REJECTED"), kinds.map(MutationFailureKind::name))
            assertEquals(MutationFailureKind.REJECTED, kinds.last())
        } finally {
            harness.driver.close()
        }
    }
}
