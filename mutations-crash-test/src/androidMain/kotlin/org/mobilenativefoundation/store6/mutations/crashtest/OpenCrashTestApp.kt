package org.mobilenativefoundation.store6.mutations.crashtest

import android.content.Context
import app.cash.sqldelight.driver.android.AndroidSqliteDriver

fun openCrashTestApp(context: Context): CrashTestApp =
    CrashTestApp(
        driver = AndroidSqliteDriver(EmptySchema, context, "app.db"),
        serverDriver = AndroidSqliteDriver(EmptySchema, context, "server.db"),
    )
