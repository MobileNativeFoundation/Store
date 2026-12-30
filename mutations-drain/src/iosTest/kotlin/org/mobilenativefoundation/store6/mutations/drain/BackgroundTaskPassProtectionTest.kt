package org.mobilenativefoundation.store6.mutations.drain

import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.mutations.drain.internal.BackgroundTaskHost
import org.mobilenativefoundation.store6.mutations.drain.internal.DrainPassLease
import platform.UIKit.UIBackgroundTaskIdentifier
import platform.UIKit.UIBackgroundTaskInvalid
import kotlin.test.Test
import kotlin.test.assertEquals

class BackgroundTaskPassProtectionTest {
    @Test
    fun foregroundPass_beginsANamedTaskAndEndsTheSameTask() = runTest {
        val host = FakeBackgroundTaskHost()
        val releases = mutableListOf<() -> Unit>()

        BackgroundTaskPassProtection(host).acquire("users", onExpiration = {}, hold = releases::add)
        assertEquals(listOf("begin(store6-drain-users)"), host.log)

        releases.single()()
        assertEquals(listOf("begin(store6-drain-users)", "end(7)"), host.log)
    }

    @Test
    fun expiration_reachesTheCaller() = runTest {
        val host = FakeBackgroundTaskHost()
        var expirations = 0

        BackgroundTaskPassProtection(host)
            .acquire("users", onExpiration = { expirations += 1 }, hold = {})
        assertEquals(0, expirations)
        host.expire()

        assertEquals(1, expirations)
    }

    @Test
    fun expirationRightAfterTheTaskBegins_endsTheTaskBeforeTheHandlerReturns() = runTest {
        val host = FakeBackgroundTaskHost(expiresRightAfterBegin = true)
        val lease = DrainPassLease()

        BackgroundTaskPassProtection(host).acquire(
            passName = "users",
            onExpiration = {
                lease.release()
                host.log += "handler returns"
            },
            hold = lease::hold,
        )

        assertEquals(listOf("begin(store6-drain-users)", "end(7)", "handler returns"), host.log)
    }

    @Test
    fun backgroundPass_beginsNoTask() = runTest {
        val host = FakeBackgroundTaskHost(inBackground = true)
        val releases = mutableListOf<() -> Unit>()

        BackgroundTaskPassProtection(host).acquire("users", onExpiration = {}, hold = releases::add)

        assertEquals(0, releases.size)
        assertEquals(emptyList(), host.log)
    }

    @Test
    fun invalidIdentifier_holdsNothing() = runTest {
        val host = FakeBackgroundTaskHost(identifier = UIBackgroundTaskInvalid)
        val releases = mutableListOf<() -> Unit>()

        BackgroundTaskPassProtection(host).acquire("users", onExpiration = {}, hold = releases::add)

        assertEquals(0, releases.size)
        assertEquals(listOf("begin(store6-drain-users)"), host.log)
    }
}

/** Like UIKit, runs the expiration handler on the main thread, so never during [onMainThread]. */
private class FakeBackgroundTaskHost(
    private val inBackground: Boolean = false,
    private val identifier: UIBackgroundTaskIdentifier = 7u,
    private val expiresRightAfterBegin: Boolean = false,
) : BackgroundTaskHost {
    val log = mutableListOf<String>()
    private var onExpiration: () -> Unit = {}
    private var mainThreadIsBusy = false
    private var expirationIsQueued = false

    fun expire() {
        expirationIsQueued = true
        runQueuedExpiration()
    }

    override suspend fun onMainThread(block: () -> Unit) {
        mainThreadIsBusy = true
        try {
            block()
        } finally {
            mainThreadIsBusy = false
        }
        runQueuedExpiration()
    }

    override fun isInBackground(): Boolean {
        check(mainThreadIsBusy) { "UIKit allows applicationState only on the main thread." }
        return inBackground
    }

    override fun begin(
        name: String,
        onExpiration: () -> Unit,
    ): UIBackgroundTaskIdentifier {
        log += "begin($name)"
        this.onExpiration = onExpiration
        if (expiresRightAfterBegin) expire()
        return identifier
    }

    override fun end(identifier: UIBackgroundTaskIdentifier) {
        log += "end($identifier)"
    }

    private fun runQueuedExpiration() {
        if (mainThreadIsBusy || !expirationIsQueued) return
        expirationIsQueued = false
        onExpiration()
    }
}
