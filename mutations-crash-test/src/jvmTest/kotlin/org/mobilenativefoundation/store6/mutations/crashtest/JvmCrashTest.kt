package org.mobilenativefoundation.store6.mutations.crashtest

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

private const val STARTS = 10

/** Checks [CrashTestApp] without a device. It does not cover the database drivers for Android and iOS. */
class JvmCrashTest {
    @Test
    fun appKilledWhileWritesWait_sendsEachWriteOnce() {
        val directory = Files.createTempDirectory("store6-crash-test").toFile()
        try {
            repeat(STARTS) {
                val process =
                    ProcessBuilder(
                        File(System.getProperty("java.home"), "bin/java").path,
                        "-cp",
                        System.getProperty("java.class.path"),
                        AppProcess::class.java.name,
                        directory.path,
                    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
                assertEquals("sending", process.inputStream.bufferedReader().readLine())
                Thread.sleep(Random.nextLong(500))
                process.destroyForcibly().waitFor()
            }
            println(runBlocking { openApp(directory).finish(STARTS) })
        } finally {
            directory.deleteRecursively()
        }
    }
}

internal object AppProcess {
    @JvmStatic
    fun main(args: Array<String>) =
        runBlocking {
            openApp(File(args.single())).writeUntilKilled(onSending = { println("sending") })
        }
}

private fun openApp(directory: File): CrashTestApp {
    fun open(name: String) = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve(name)}")
    return CrashTestApp(open("app.db"), open("server.db"))
}
