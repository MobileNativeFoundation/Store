@file:OptIn(
    org.mobilenativefoundation.store6.core.DelicateStoreApi::class,
    org.mobilenativefoundation.store6.core.ExperimentalStoreApi::class,
)

package org.mobilenativefoundation.store6.sqldelight

import app.cash.turbine.test
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.testing.TestStoreMeta
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A call returns normally only when its transaction committed. */
internal class SqlDelightSilentRollbackTest {
    @Test
    fun withTransaction_caughtNestedFailure_throwsAndDoesNotNotifyReader() = runTest {
        withHarness { harness ->
            val sourceOfTruth = sqlDelightTestSot<SqlTestKey, String>(harness)

            sourceOfTruth.reader(KEY).test {
                assertNull(awaitItem())
                assertFailsWith<IllegalStateException> {
                    sourceOfTruth.withTransaction {
                        sourceOfTruth.write(KEY, "value")
                        harness.upsertScratch(SCRATCH_ID, "advanced")
                        harness.failNestedTransactionAndCatch()
                        "returned"
                    }
                }

                assertNull(harness.selectRow(KEY.ns, KEY.id).executeAsOneOrNull())
                assertNull(harness.metaRow(KEY.ns, KEY.id))
                assertNull(harness.selectScratch(SCRATCH_ID))
                expectNoEvents()

                sourceOfTruth.write(KEY, "recovered")
                assertEquals("recovered", awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
        }
    }

    @Test
    fun withTransaction_nestedExplicitRollback_throws() = runTest {
        withHarness { harness ->
            val sourceOfTruth = sqlDelightTestSot<SqlTestKey, String>(harness)

            assertFailsWith<IllegalStateException> {
                sourceOfTruth.withTransaction {
                    sourceOfTruth.write(KEY, "value")
                    harness.transacter.transaction { rollback() }
                }
            }

            assertNull(harness.selectRow(KEY.ns, KEY.id).executeAsOneOrNull())
        }
    }

    @Test
    fun mutations_callbackCatchesNestedFailure_throwAndKeepRow() = runTest {
        val mutations =
            mapOf<String, suspend (SqlDelightSourceOfTruth<SqlTestKey, String>) -> Unit>(
                "write" to { it.write(KEY, "after") },
                "delete" to { it.delete(KEY) },
                "deleteNamespace" to { it.deleteNamespace(KEY.namespace) },
                "deleteAll" to { it.deleteAll() },
            )
        mutations.forEach { (name, mutate) ->
            withHarness { harness ->
                var failNested = false
                val sourceOfTruth = sourceOfTruth(harness) {
                    if (failNested) harness.failNestedTransactionAndCatch()
                }
                sourceOfTruth.write(KEY, "before")
                failNested = true

                assertFailsWith<IllegalStateException>(name) { mutate(sourceOfTruth) }

                assertEquals("before", harness.selectRow(KEY.ns, KEY.id).executeAsOneOrNull(), name)
                assertNotNull(harness.metaRow(KEY.ns, KEY.id), name)
            }
        }
    }

    @Test
    fun bookkeeperFailure_insideWithTransaction_propagatesAndRollsBack() = runTest {
        val operations =
            mapOf<String, suspend (SqlDelightBookkeeper) -> Unit>(
                "recordSuccess" to { it.recordSuccess(KEY, TestStoreMeta(2L, "after")) },
                "recordFailure" to { it.recordFailure(KEY, 2L) },
                "forget" to { it.forget(KEY) },
            )
        operations.forEach { (name, operate) ->
            withHarness { harness ->
                val sourceOfTruth = sqlDelightTestSot<SqlTestKey, String>(harness)
                val bookkeeper = SqlDelightBookkeeper(harness.driver, harness.transacter)
                bookkeeper.recordSuccess(KEY, TestStoreMeta(1L, "before"))
                harness.executeRaw(failMetaTrigger("UPDATE OF success_sequence, failure_at_epoch_millis"))
                harness.executeRaw(failMetaTrigger("DELETE"))

                val failure =
                    assertFails(name) {
                        sourceOfTruth.withTransaction {
                            operate(bookkeeper)
                            // A later nested success makes SQLDelight forget an absorbed failure.
                            sourceOfTruth.write(OTHER_KEY, "value")
                        }
                    }

                assertTrue(failure.toString().contains("injected"), "$name: $failure")
                assertNull(harness.selectRow(OTHER_KEY.ns, OTHER_KEY.id).executeAsOneOrNull(), name)
                assertEquals("before", bookkeeper.status(KEY)?.meta?.etag, name)

                // Outside a transaction, the same storage failure is still absorbed.
                operate(bookkeeper)
                assertEquals("before", bookkeeper.status(KEY)?.meta?.etag, name)
            }
        }
    }

    private fun sourceOfTruth(
        harness: SqlHarness,
        onRowMutation: () -> Unit,
    ): SqlDelightSourceOfTruth<SqlTestKey, String> =
        SqlDelightSourceOfTruth(
            driver = harness.driver,
            transacter = harness.transacter,
            readQuery = { key -> harness.selectRow(key.ns, key.id) },
            writeRow = { key, value ->
                harness.upsertRow(key.ns, key.id, value)
                onRowMutation()
            },
            deleteRow = { key ->
                harness.deleteRow(key.ns, key.id)
                onRowMutation()
            },
            deleteNamespaceRows = { namespace ->
                harness.deleteNamespace(namespace.value)
                onRowMutation()
            },
            deleteAllRows = {
                harness.deleteAll()
                onRowMutation()
            },
        )

    private fun SqlHarness.failNestedTransactionAndCatch() {
        runCatching { transacter.transaction { error("nested failure") } }
    }

    private suspend fun withHarness(block: suspend (SqlHarness) -> Unit) {
        val harness = freshHarness()
        try {
            block(harness)
        } finally {
            harness.driver.close()
        }
    }

    private companion object {
        val KEY = SqlTestKey(ns = "users", id = "a")
        val OTHER_KEY = SqlTestKey(ns = "users", id = "b")
        const val SCRATCH_ID = "journal-a"

        fun failMetaTrigger(event: String): String =
            """CREATE TRIGGER store6_test_fail_${event.substringBefore(' ').lowercase()}
               BEFORE $event ON store6_meta
               BEGIN
                 SELECT RAISE(ABORT, 'injected');
               END"""
    }
}
