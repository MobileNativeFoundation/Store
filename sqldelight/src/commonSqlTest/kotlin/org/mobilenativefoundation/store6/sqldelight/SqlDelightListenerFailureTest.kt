@file:OptIn(
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.sqldelight

import app.cash.sqldelight.Query
import app.cash.turbine.test
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** SQLDelight runs query listeners after the commit, so a listener's failure undoes nothing. */
internal class SqlDelightListenerFailureTest {
    @Test
    fun throwingListener_afterWrite_readersStillReceiveTheCommittedRow() =
        readersReceiveTheRow { sourceOfTruth -> sourceOfTruth.write(KEY, "committed") }

    @Test
    fun throwingListener_afterWithTransaction_readersStillReceiveTheCommittedRow() =
        readersReceiveTheRow { sourceOfTruth ->
            sourceOfTruth.withTransaction { sourceOfTruth.write(KEY, "committed") }
        }

    private fun readersReceiveTheRow(
        write: suspend (SqlDelightSourceOfTruth<SqlTestKey, String>) -> Unit,
    ) = runTest {
        val harness = freshHarness()
        try {
            val sourceOfTruth = sqlDelightTestSot<SqlTestKey, String>(harness)
            var failing = true
            harness.selectRow(KEY.ns, KEY.id).addListener(
                Query.Listener { if (failing) error("listener failed") },
            )
            sourceOfTruth.reader(KEY).test {
                assertNull(awaitItem())

                assertFailsWith<IllegalStateException> { write(sourceOfTruth) }

                assertEquals("committed", awaitItem())
                failing = false
                sourceOfTruth.write(KEY, "next")
                assertEquals("next", awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            harness.driver.close()
        }
    }

    private companion object {
        val KEY = SqlTestKey(ns = "users", id = "a")
    }
}
