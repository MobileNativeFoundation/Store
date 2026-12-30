package org.mobilenativefoundation.store6.mutations.sqldelight

import org.mobilenativefoundation.store6.mutations.storage.MutationJournalStorage
import kotlin.test.Test
import kotlin.test.assertSame

/**
 * This file must not opt in to anything. It fails to compile if creating, holding or passing the
 * storage needs an opt in.
 */
internal class PassSqlDelightJournalStorageTest {
    @Test
    fun storage_isCreatedAndPassedWithoutOptIn() {
        val harness = freshJournalHarness()
        try {
            val storage = SqlDelightMutationJournalStorage(harness.driver, harness.transacter)

            assertSame<MutationJournalStorage>(storage, AppDatabase(storage).journal)
        } finally {
            harness.driver.close()
        }
    }

    private class AppDatabase(val journal: MutationJournalStorage)
}
