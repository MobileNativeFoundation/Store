package org.mobilenativefoundation.store6.mutations.crashtest

import app.cash.sqldelight.Query
import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema

/** The drivers need a schema. The classes in this module create their tables themselves. */
internal object EmptySchema : SqlSchema<QueryResult.Value<Unit>> {
    override val version: Long = 1

    override fun create(driver: SqlDriver): QueryResult.Value<Unit> = QueryResult.Unit

    override fun migrate(
        driver: SqlDriver,
        oldVersion: Long,
        newVersion: Long,
        vararg callbacks: app.cash.sqldelight.db.AfterVersion,
    ): QueryResult.Value<Unit> = QueryResult.Unit
}

/** The app's items. */
internal class AppDatabase(
    private val sql: SqlDriver,
) : TransacterImpl(sql) {
    init {
        sql.run("CREATE TABLE IF NOT EXISTS item(id TEXT NOT NULL PRIMARY KEY, value INTEGER NOT NULL)")
    }

    fun item(id: String): Query<Int> =
        object : Query<Int>({ cursor -> cursor.getLong(0)!!.toInt() }) {
            override fun <R> execute(mapper: (SqlCursor) -> QueryResult<R>): QueryResult<R> =
                sql.executeQuery(null, "SELECT value FROM item WHERE id = ?", mapper, 1) { bindString(0, id) }

            override fun addListener(listener: Listener) = sql.addListener("item", listener = listener)

            override fun removeListener(listener: Listener) = sql.removeListener("item", listener = listener)
        }

    fun saveItem(
        id: String,
        value: Int,
    ) {
        sql.run("INSERT OR REPLACE INTO item(id, value) VALUES (?, ?)", id, value.toLong())
        notifyQueries(1) { emit -> emit("item") }
    }

    fun deleteItem(id: String) {
        sql.run("DELETE FROM item WHERE id = ?", id)
        notifyQueries(2) { emit -> emit("item") }
    }

    fun deleteItems() {
        sql.run("DELETE FROM item")
        notifyQueries(3) { emit -> emit("item") }
    }

    fun items(): Map<String, String> = sql.rows("SELECT id, value FROM item ORDER BY id").associate { it[0] to it[1] }

    fun journalPhases(): List<String> =
        sql.rows("SELECT phase FROM store6_mutation_execution ORDER BY client_sequence").map { it[0] }
}

internal fun SqlDriver.run(
    statement: String,
    vararg arguments: Any?,
) {
    execute(null, statement, arguments.size) {
        arguments.forEachIndexed { index, argument ->
            if (argument is Long) bindLong(index, argument) else bindString(index, argument as String?)
        }
    }.value
}

internal fun SqlDriver.rows(
    query: String,
    vararg arguments: String,
): List<List<String>> {
    val columns = query.substringAfter("SELECT ").substringBefore(" FROM").split(", ").size
    return executeQuery(
        null,
        query,
        { cursor ->
            val rows = mutableListOf<List<String>>()
            while (cursor.next().value) rows += List(columns) { cursor.getString(it).orEmpty() }
            QueryResult.Value(rows.toList())
        },
        arguments.size,
    ) { arguments.forEachIndexed { index, argument -> bindString(index, argument) } }.value
}
