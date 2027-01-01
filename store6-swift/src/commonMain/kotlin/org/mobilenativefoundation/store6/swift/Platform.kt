package org.mobilenativefoundation.store6.swift

import app.cash.sqldelight.db.SqlDriver
import kotlin.time.Clock

/** Opens the database in [directory]. Without a folder, the database is new and lives in memory. */
internal expect fun openDriver(directory: String?): SqlDriver

/** Returns whether SQLite threw this because the file is damaged or isn't a database. */
internal expect fun Throwable.isDamagedFile(): Boolean

/** The current time in milliseconds since 1970. */
internal fun now(): Long = Clock.System.now().toEpochMilliseconds()
