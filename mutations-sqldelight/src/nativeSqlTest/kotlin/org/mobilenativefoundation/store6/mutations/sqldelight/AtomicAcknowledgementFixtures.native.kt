@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import co.touchlab.sqliter.DatabaseConfiguration
import co.touchlab.sqliter.DatabaseFileContext
import co.touchlab.sqliter.JournalMode
import kotlinx.cinterop.toKString
import platform.posix.getenv

private val databaseDirectory: String
    get() = (getenv("TMPDIR") ?: getenv("TEMP"))?.toKString() ?: "/tmp"

internal actual fun openFileDriver(
    name: String,
    writeAheadLog: Boolean,
): SqlDriver =
    NativeSqliteDriver(
        DatabaseConfiguration(
            name = name,
            version = JournalTestSchema.version.toInt(),
            create = {},
            journalMode = if (writeAheadLog) JournalMode.WAL else JournalMode.DELETE,
            extendedConfig = DatabaseConfiguration.Extended(basePath = databaseDirectory),
            loggingConfig = DatabaseConfiguration.Logging(logger = SilentSqliterLogger),
        ),
    )

internal actual fun deleteDatabaseFile(name: String) =
    DatabaseFileContext.deleteDatabase(name, databaseDirectory)
