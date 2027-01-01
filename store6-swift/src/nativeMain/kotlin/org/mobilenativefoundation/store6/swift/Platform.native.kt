package org.mobilenativefoundation.store6.swift

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import co.touchlab.sqliter.DatabaseConfiguration
import co.touchlab.sqliter.DatabaseConnection
import co.touchlab.sqliter.interop.SQLiteExceptionErrorCode
import co.touchlab.sqliter.interop.SqliteErrorType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal actual fun openDriver(directory: String?): SqlDriver {
    val connections = MutableStateFlow(emptyList<DatabaseConnection>())
    val driver =
        NativeSqliteDriver(
            DatabaseConfiguration(
                name = directory?.let { "store.sqlite" },
                version = 1,
                create = {},
                inMemory = directory == null,
                extendedConfig = DatabaseConfiguration.Extended(basePath = directory),
                lifecycleConfig =
                    DatabaseConfiguration.Lifecycle(
                        onCreateConnection = { connection -> connections.update { it + connection } },
                    ),
            ),
        )
    return object : SqlDriver by driver {
        override fun close() {
            driver.close()
            // SQLiter leaves a connection open if it can't set it up.
            connections.value.filterNot { it.closed }.forEach { it.close() }
        }
    }
}

internal actual fun Throwable.isDamagedFile(): Boolean =
    this is SQLiteExceptionErrorCode &&
        errorType in setOf(SqliteErrorType.SQLITE_NOTADB, SqliteErrorType.SQLITE_CORRUPT)
