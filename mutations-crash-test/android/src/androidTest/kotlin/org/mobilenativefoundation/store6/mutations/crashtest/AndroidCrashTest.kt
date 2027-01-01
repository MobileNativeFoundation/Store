package org.mobilenativefoundation.store6.mutations.crashtest

import android.os.Bundle
import android.os.DeadObjectException
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.random.Random
import kotlin.test.BeforeTest
import kotlin.test.Test

private const val STARTS = 100

class AndroidCrashTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @BeforeTest
    fun deleteDatabases() {
        context.databaseList().forEach { context.deleteDatabase(it) }
    }

    @Test
    fun appKilledWhileWritesWait_sendsEachWriteOnce() {
        repeat(STARTS) {
            val process = call(CrashTestProvider.WRITE).getInt(CrashTestProvider.RESULT)
            Thread.sleep(Random.nextLong(500))
            Process.killProcess(process)
            while (File("/proc/$process").exists()) Thread.sleep(5)
        }
        Log.i("CrashTest", call(CrashTestProvider.FINISH, "$STARTS").getString(CrashTestProvider.RESULT)!!)
    }

    /**
     * Calls the app, and starts its process if it doesn't run. An unstable client is needed, because
     * Android kills the users of a stable one together with the provider's process. For a moment after
     * that process was killed, Android can return the dead provider or none.
     */
    private fun call(
        method: String,
        argument: String? = null,
    ): Bundle {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var lastFailure: DeadObjectException? = null
        while (true) {
            try {
                context.contentResolver.acquireUnstableContentProviderClient(context.packageName)?.use {
                    return it.call(method, argument, null)!!
                }
            } catch (failure: DeadObjectException) {
                lastFailure = failure
            }
            if (SystemClock.elapsedRealtime() > deadline) {
                throw IllegalStateException("The app's process did not start, or it ended by itself", lastFailure)
            }
            Thread.sleep(5)
        }
    }
}
