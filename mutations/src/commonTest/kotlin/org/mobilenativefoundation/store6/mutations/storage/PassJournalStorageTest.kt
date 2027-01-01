package org.mobilenativefoundation.store6.mutations.storage

import kotlin.test.Test
import kotlin.test.assertSame

/**
 * This file must not opt in to anything. It fails to compile if creating, holding or passing a journal
 * storage needs an opt in.
 */
class PassJournalStorageTest {
    @Test
    fun inMemoryStorage_isCreatedAndPassedWithoutOptIn() {
        val storage = InMemoryMutationJournalStorage()

        assertSame<MutationJournalStorage>(storage, AppDatabase(storage).journal)
    }

    private class AppDatabase(val journal: MutationJournalStorage)
}
