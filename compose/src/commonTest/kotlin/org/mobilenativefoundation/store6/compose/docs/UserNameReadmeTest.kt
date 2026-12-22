package org.mobilenativefoundation.store6.compose.docs

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestResult
import org.mobilenativefoundation.store6.compose.ComposeHost
import org.mobilenativefoundation.store6.compose.collectAsStoreState
import org.mobilenativefoundation.store6.compose.runComposeTest
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Store
import org.mobilenativefoundation.store6.core.StoreKey
import org.mobilenativefoundation.store6.core.StoreNamespace
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.testing.FakeStore
import org.mobilenativefoundation.store6.testing.TestStoreResults
import kotlin.test.Test
import kotlin.test.assertEquals

/** Runs the `UserName` example from `compose/README.md`. Keep the two copies equal. */
@OptIn(ExperimentalStoreApi::class)
class UserNameReadmeTest {
    private val store = FakeStore<UserKey, User>()
    private val key = UserKey("1")
    private val screen = mutableListOf<String>()

    @Test
    fun valueStaysOnScreenAfterFailedRefreshAndRevalidation(): TestResult =
        runUserNameTest { host ->
            assertEquals(listOf("Loading…"), screen)

            store.setValue(key, User("Alice"))
            host.awaitUntil { screen == listOf("Alice") }

            store.enqueueFetchError(key, TestStoreResults.fetchError("offline"), servedStale = true)
            store.invalidate(key)
            host.awaitUntil { screen == listOf("Alice", "Could not load the user") }

            store.enqueueFetchRevalidated(key)
            store.invalidate(key)
            host.awaitUntil { screen == listOf("Alice") }
            repeat(5) { host.advanceFrame() }
            assertEquals(listOf("Alice"), screen)
        }

    @Test
    fun failureWithoutValueShowsOnlyTheError(): TestResult {
        store.enqueueFetchError(key, TestStoreResults.fetchError("offline"))
        return runUserNameTest { host ->
            host.awaitUntil { screen == listOf("Could not load the user") }
        }
    }

    @Test
    fun staleValueShowsWhenRefreshFailsBeforeTheFirstRecomposition(): TestResult {
        store.setValue(key, User("Alice"), isStale = true)
        store.enqueueFetchError(key, TestStoreResults.fetchError("offline"), servedStale = true)
        return runUserNameTest { host ->
            host.awaitUntil { screen == listOf("Alice", "Could not load the user") }
        }
    }

    @Test
    fun staleValueShowsWhenRevalidatedBeforeTheFirstRecomposition(): TestResult {
        store.setValue(key, User("Alice"), isStale = true)
        store.enqueueFetchRevalidated(key)
        return runUserNameTest { host ->
            host.awaitUntil { screen == listOf("Alice") }
            repeat(5) { host.advanceFrame() }
            assertEquals(listOf("Alice"), screen)
        }
    }

    private fun runUserNameTest(block: suspend (ComposeHost) -> Unit): TestResult =
        runComposeTest(
            content = {
                CompositionLocalProvider(LocalScreen provides screen) { UserName(store, key.id) }
            },
        ) { host -> block(host) }
}

private class UserKey(val id: String) : StoreKey {
    override val namespace: StoreNamespace = StoreNamespace("users")

    override fun canonicalId(): String = id
}

private class User(val name: String)

private val LocalScreen = staticCompositionLocalOf<MutableList<String>> { error("No screen") }

/** Stands in for a UI library's `Text` and records what is on screen. */
@Composable
private fun Text(text: String) {
    val screen = LocalScreen.current
    DisposableEffect(text) {
        screen += text
        onDispose { screen -= text }
    }
}

/** Stands in for a UI library's `Column`. */
@Composable
private fun Column(content: @Composable () -> Unit) = content()

@OptIn(ExperimentalStoreApi::class)
@Composable
private fun UserName(users: Store<UserKey, User>, id: String) {
    var lastUser by remember(users, id) { mutableStateOf<User?>(null) }
    val results = remember(users, id) {
        users.stream(UserKey(id)).onEach { if (it is StoreResult.Data) lastUser = it.value }
    }
    val result by results.collectAsStoreState()

    Column {
        when (val current = result) {
            is StoreResult.Loading -> Text("Loading…")
            is StoreResult.Data -> Text(current.value.name)
            is StoreResult.Revalidated -> lastUser?.let { Text(it.name) }
            is StoreResult.Error -> {
                if (current.servedStale) lastUser?.let { Text(it.name) }
                Text("Could not load the user")
            }
        }
    }
}
