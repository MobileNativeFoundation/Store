package org.mobilenativefoundation.store6.mutations.crashtest

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** Runs [CrashTestApp] in a process of its own, so that the test can kill it and go on. */
class CrashTestProvider : ContentProvider() {
    private val app by lazy { openCrashTestApp(context!!) }

    override fun onCreate(): Boolean = true

    /** [WRITE] starts the writes, and returns the ID of this process after it sent a few. [FINISH] returns the summary. */
    override fun call(
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle =
        Bundle().apply {
            when (method) {
                WRITE -> {
                    startWriting()
                    putInt(RESULT, Process.myPid())
                }
                FINISH -> putString(RESULT, runBlocking { app.finish(starts = arg!!.toInt()) })
                else -> error("Unknown method: $method")
            }
        }

    @OptIn(DelicateCoroutinesApi::class)
    private fun startWriting() {
        // Opened here, so that a failure to open the databases reaches the test.
        val app = app
        val sending = CountDownLatch(1)
        GlobalScope.launch { app.writeUntilKilled(onSending = sending::countDown) }
        check(sending.await(1, TimeUnit.MINUTES)) { "The app sent too few writes" }
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int = 0

    companion object {
        const val WRITE = "write"
        const val FINISH = "finish"
        const val RESULT = "result"
    }
}
