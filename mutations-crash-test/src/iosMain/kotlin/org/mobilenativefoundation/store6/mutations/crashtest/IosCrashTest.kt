package org.mobilenativefoundation.store6.mutations.crashtest

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import co.touchlab.sqliter.DatabaseFileContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Runs [CrashTestApp] for the iOS app, which shows each text that [onStatus] receives. */
class IosCrashTest(
    private val onStatus: (String) -> Unit,
) {
    private val scope = CoroutineScope(Dispatchers.Main)

    fun deleteDatabases() = DATABASES.forEach { DatabaseFileContext.deleteDatabase(it, basePath = null) }

    fun writeUntilKilled() {
        scope.launch {
            openApp().writeUntilKilled(onSending = { scope.launch { onStatus("Sending") } })
        }
    }

    fun finish(starts: Int) {
        scope.launch {
            onStatus(
                try {
                    openApp().finish(starts)
                } catch (failure: Throwable) {
                    "Failed: ${failure.message}"
                },
            )
        }
    }

    private fun openApp(): CrashTestApp {
        val (driver, serverDriver) = DATABASES.map { NativeSqliteDriver(EmptySchema, it) }
        return CrashTestApp(driver, serverDriver)
    }

    private companion object {
        val DATABASES = listOf("app.db", "server.db")
    }
}
