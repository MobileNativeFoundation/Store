@file:OptIn(ObsoleteWorkersApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import app.cash.sqldelight.driver.native.wrapConnection
import co.touchlab.sqliter.DatabaseConfiguration
import co.touchlab.sqliter.interop.Logger
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker
import kotlinx.cinterop.toKString
import platform.posix.getenv

// Same configuration as SQLDelight's inMemoryDriver(schema), except that SQLiter's default
// logger is replaced. The default prints every failed statement with its native stack trace,
// and the schema tests deliberately trigger constraint failures. Gradle's test output writer
// has thrown IndexOutOfBoundsException (TestOutputStore) on linuxX64 while storing that output,
// failing the task without any test reporting a failure.
internal actual fun freshJournalHarness(): JournalHarness =
    JournalHarness(
        NativeSqliteDriver(
            DatabaseConfiguration(
                name = null,
                inMemory = true,
                version = JournalTestSchema.version.toInt(),
                create = { connection ->
                    wrapConnection(connection) { JournalTestSchema.create(it) }
                },
                upgrade = { connection, oldVersion, newVersion ->
                    wrapConnection(connection) {
                        JournalTestSchema.migrate(it, oldVersion.toLong(), newVersion.toLong())
                    }
                },
                loggingConfig = DatabaseConfiguration.Logging(logger = SilentSqliterLogger),
            ),
        ),
    )

/** Drops SQLiter diagnostics; statement failures still reach the caller as exceptions. */
internal object SilentSqliterLogger : Logger {
    override val vActive: Boolean = false
    override val eActive: Boolean = false

    override fun trace(message: String) = Unit

    override fun vWrite(message: String) = Unit

    override fun eWrite(message: String, exception: Throwable?) = Unit
}

internal actual fun currentTestThreadId(): Long = Worker.current.id.toLong()

internal actual fun environmentVariable(name: String): String? = getenv(name)?.toKString()
