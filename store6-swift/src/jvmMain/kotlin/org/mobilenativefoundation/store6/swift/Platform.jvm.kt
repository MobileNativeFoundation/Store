package org.mobilenativefoundation.store6.swift

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.sql.SQLException

internal actual fun openDriver(directory: String?): SqlDriver {
    // SQLDelight's driver for databases in memory shares one transaction between all threads.
    val file =
        directory?.let { File(it, "store.sqlite") }
            ?: File.createTempFile("store6", null).apply { deleteOnExit() }
    // Only tests use this driver, so nothing must survive a power loss.
    return JdbcSqliteDriver("jdbc:sqlite:${file.path}?journal_mode=WAL&synchronous=OFF")
}

/** SQLite's result codes are 11 for a damaged file and 26 for a file that isn't a database. */
internal actual fun Throwable.isDamagedFile(): Boolean = this is SQLException && errorCode in setOf(11, 26)
