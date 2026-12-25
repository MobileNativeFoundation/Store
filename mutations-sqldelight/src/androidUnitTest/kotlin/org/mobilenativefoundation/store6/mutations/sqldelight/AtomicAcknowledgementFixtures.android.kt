package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.util.Properties

private val databaseDirectory = File(System.getProperty("java.io.tmpdir"))

internal actual fun openFileDriver(
    name: String,
    writeAheadLog: Boolean,
): SqlDriver =
    JdbcSqliteDriver(
        url = "jdbc:sqlite:${databaseDirectory.resolve(name).absolutePath}",
        properties =
            Properties().apply {
                setProperty("journal_mode", if (writeAheadLog) "WAL" else "DELETE")
            },
    )

internal actual fun deleteDatabaseFile(name: String) {
    listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
        databaseDirectory.resolve(name + suffix).delete()
    }
}
