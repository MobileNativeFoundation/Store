package org.mobilenativefoundation.store6.mutations.drain

import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.mutations.drain.internal.BackgroundTaskHost
import platform.UIKit.UIBackgroundTaskIdentifier
import platform.UIKit.UIBackgroundTaskInvalid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class BackgroundTaskPassProtectionTest {
    @Test
    fun foregroundPass_beginsANamedTaskAndEndsTheSameTask() = runTest {
        val host = FakeBackgroundTaskHost()

        val release =
            assertNotNull(BackgroundTaskPassProtection(host).acquire("users", onExpiration = {}))
        assertEquals(listOf("begin(store6-drain-users)"), host.log)

        release()
        assertEquals(listOf("begin(store6-drain-users)", "end(7)"), host.log)
    }

    @Test
    fun expiration_reachesTheCaller() = runTest {
        val host = FakeBackgroundTaskHost()
        var expirations = 0

        BackgroundTaskPassProtection(host).acquire("users") { expirations += 1 }
        host.expire()

        assertEquals(1, expirations)
    }

    @Test
    fun backgroundPass_beginsNoTask() = runTest {
        val host = FakeBackgroundTaskHost(inBackground = true)

        assertNull(BackgroundTaskPassProtection(host).acquire("users", onExpiration = {}))
        assertEquals(emptyList(), host.log)
    }

    @Test
    fun invalidIdentifier_returnsNoRelease() = runTest {
        val host = FakeBackgroundTaskHost(identifier = UIBackgroundTaskInvalid)

        assertNull(BackgroundTaskPassProtection(host).acquire("users", onExpiration = {}))
        assertEquals(listOf("begin(store6-drain-users)"), host.log)
    }
}

private class FakeBackgroundTaskHost(
    private val inBackground: Boolean = false,
    private val identifier: UIBackgroundTaskIdentifier = 7u,
) : BackgroundTaskHost {
    val log = mutableListOf<String>()
    private var onExpiration: () -> Unit = {}

    fun expire() = onExpiration()

    override suspend fun isInBackground(): Boolean = inBackground

    override fun begin(
        name: String,
        onExpiration: () -> Unit,
    ): UIBackgroundTaskIdentifier {
        log += "begin($name)"
        this.onExpiration = onExpiration
        return identifier
    }

    override fun end(identifier: UIBackgroundTaskIdentifier) {
        log += "end($identifier)"
    }
}
