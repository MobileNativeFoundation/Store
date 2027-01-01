package org.mobilenativefoundation.store6.testing

import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import kotlin.test.Test
import kotlin.test.assertEquals

/** A test handles an interaction that a later version of Store adds. */
class FakeStoreAddedInteractionTest {
    @Test
    fun addedInteraction_reachesTheElseBranch() {
        val interactions =
            listOf(FakeStoreInteraction.Clear(ItemKey), FakeStoreInteraction.ClearAll, AddedInteraction())

        assertEquals(listOf("clear", "clear all", "other"), interactions.map(::describe))
    }

    private fun describe(interaction: FakeStoreInteraction): String =
        when (interaction) {
            is FakeStoreInteraction.Clear -> "clear"
            FakeStoreInteraction.ClearAll -> "clear all"
            else -> "other"
        }

    private class AddedInteraction : FakeStoreInteraction()

    private object ItemKey : StoreKey {
        override val namespace: StoreNamespace = StoreNamespace("items")

        override fun canonicalId(): String = "1"
    }
}
