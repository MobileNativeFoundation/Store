package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver

internal actual fun freshJournalHarness(): JournalHarness =
    JournalHarness(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))

@Suppress("DEPRECATION")
internal actual fun currentTestThreadId(): Long = Thread.currentThread().id

internal actual fun environmentVariable(name: String): String? = System.getenv(name)
