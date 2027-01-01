package org.mobilenativefoundation.store6.mutations.sqldelight

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement

/** Records the thread of every statement and transaction start that reaches [delegate]. */
internal class ThreadRecordingDriver(
    private val delegate: SqlDriver,
) : SqlDriver by delegate {
    private val recorded: MutableList<Long> = mutableListOf()

    /** Returns the threads recorded since the previous call and clears the record. */
    fun takeThreadIds(): Set<Long> = recorded.toSet().also { recorded.clear() }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        recorded += currentTestThreadId()
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        recorded += currentTestThreadId()
        return delegate.execute(identifier, sql, parameters, binders)
    }

    override fun newTransaction(): QueryResult<Transacter.Transaction> {
        recorded += currentTestThreadId()
        return delegate.newTransaction()
    }
}
