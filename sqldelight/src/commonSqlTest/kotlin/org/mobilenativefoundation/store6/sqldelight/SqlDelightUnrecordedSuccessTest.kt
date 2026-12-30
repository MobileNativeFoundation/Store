@file:OptIn(ExperimentalCoroutinesApi::class, ExperimentalStoreApi::class, DelicateStoreApi::class)

package org.mobilenativefoundation.store6.sqldelight

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.mobilenativefoundation.store6.core.DelicateStoreApi
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.core.Freshness
import org.mobilenativefoundation.store6.core.StoreResult
import org.mobilenativefoundation.store6.core.seam.FetcherResult
import org.mobilenativefoundation.store6.core.store
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The database saves the value of a fetch, but not the statement that records its success. */
internal class SqlDelightUnrecordedSuccessTest {
    @Test
    fun successIsNotRecordedAfterInvalidate_streamFetchesOnce() = runTest {
        val policies =
            listOf(
                Freshness.CachedOrFetch,
                Freshness.StaleIfError,
                Freshness.MaxAge(1.hours),
                Freshness.MustBeFresh,
            )
        for (freshness in policies) {
            for (notModified in listOf(false, true)) {
                val rows = freshHarness()
                val driver = SuccessFaultDriver(rows.driver)
                val harness = SqlHarness(driver)
                var fetches = 0
                val store =
                    store<SqlTestKey, String> {
                        dispatcher(StandardTestDispatcher(testScheduler))
                        fetcherOfResult {
                            val fetch = ++fetches
                            check(fetch < 50) { "endless fetches" }
                            delay(10.milliseconds)
                            if (notModified && fetch > 1) {
                                FetcherResult.NotModified()
                            } else {
                                FetcherResult.Success("value-$fetch", etag = "etag")
                            }
                        }
                        persistence(sqlDelightTestSot(harness, readContext = StandardTestDispatcher(testScheduler)))
                        bookkeeper(SqlDelightBookkeeper(driver, harness.transacter))
                    }
                var last: StoreResult<String>? = null
                val stream = backgroundScope.launch { store.stream(KEY, freshness).collect { last = it } }
                advanceTimeBy(1.seconds)

                driver.fails = true
                store.invalidate(KEY)
                advanceTimeBy(10.seconds)

                val message = "$freshness, not modified: $notModified"
                assertEquals(2, fetches, message)
                if (!notModified) {
                    assertEquals("value-2", (last as? StoreResult.Data)?.value, message)
                }
                stream.cancel()
                store.close()
                rows.driver.close()
            }
        }
    }

    private class SuccessFaultDriver(
        private val delegate: SqlDriver,
    ) : SqlDriver by delegate {
        var fails = false

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> {
            check(!fails || "success_sequence = ?" !in sql) { "database is busy" }
            return delegate.execute(identifier, sql, parameters, binders)
        }
    }

    private companion object {
        val KEY = SqlTestKey(ns = "unrecorded", id = "key")
    }
}
