package org.mobilenativefoundation.store6.room

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Migration SQL for the adapter-owned sidecar.
 *
 * When adding these tables to an existing Room database, bump its version by 1 and call
 * [createTables] from the migration.
 *
 * No minor release changes these two tables, because each change needs a migration in the app.
 */
public object Store6RoomSchema {
    public const val CREATE_BOOKKEEPING_TABLE: String =
        "CREATE TABLE IF NOT EXISTS `store6_bookkeeping` (" +
            "`namespace` TEXT NOT NULL, " +
            "`canonical_id` TEXT NOT NULL, " +
            "`written_at_epoch_millis` INTEGER, " +
            "`etag` TEXT, " +
            "`last_success_sequence` INTEGER, " +
            "`last_failure_at_epoch_millis` INTEGER, " +
            "`consecutive_failures` INTEGER NOT NULL, " +
            "`stale_sequence` INTEGER, " +
            "PRIMARY KEY(`namespace`, `canonical_id`))"

    public const val CREATE_WATERMARKS_TABLE: String =
        "CREATE TABLE IF NOT EXISTS `store6_watermarks` (" +
            "`scope` TEXT NOT NULL, " +
            "`sequence` INTEGER NOT NULL, " +
            "PRIMARY KEY(`scope`))"

    /**
     * Creates both tables if they do not exist.
     *
     * This function suspends because SQL runs only in suspend functions on the web targets of
     * `androidx.sqlite`. On the current targets, it completes without suspending.
     */
    @Suppress("RedundantSuspendModifier")
    public suspend fun createTables(connection: SQLiteConnection) {
        connection.execSQL(CREATE_BOOKKEEPING_TABLE)
        connection.execSQL(CREATE_WATERMARKS_TABLE)
    }
}
