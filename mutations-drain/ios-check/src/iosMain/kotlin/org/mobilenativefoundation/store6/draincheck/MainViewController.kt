@file:OptIn(ExperimentalStoreApi::class, ExperimentalForeignApi::class)

package org.mobilenativefoundation.store6.draincheck

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeUIViewController
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.mobilenativefoundation.store6.core.ExperimentalStoreApi
import org.mobilenativefoundation.store6.mutations.drain.backgroundTaskPassProtection
import org.mobilenativefoundation.store6.mutations.drain.watchForegroundReconnects
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.dataTaskWithURL
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIPasteboard
import platform.UIKit.UIViewController
import platform.darwin.CTL_KERN
import platform.darwin.KERN_PROC
import platform.darwin.KERN_PROC_PID
import platform.darwin.P_TRACED
import platform.darwin.kinfo_proc
import platform.darwin.sysctl
import platform.posix.getpid
import platform.posix.size_tVar

private val timeFormatter = NSDateFormatter().apply { dateFormat = "HH:mm:ss" }

private val session =
    NSURLSession.sessionWithConfiguration(NSURLSessionConfiguration.ephemeralSessionConfiguration)

// Set these to start a check from the command line. On a phone, both are absent.
private val autoStart = environment("DRAIN_CHECK_START")
private val protectionOff = environment("DRAIN_CHECK_PROTECTION") == "off"

private val check: DrainCheck by lazy {
    val scope = MainScope()
    DrainCheck(
        scope = scope,
        now = { (NSDate().timeIntervalSince1970 * 1_000).toLong() },
        formatTime = { millis ->
            timeFormatter.stringFromDate(NSDate.dateWithTimeIntervalSince1970(millis / 1_000.0))
        },
        sendRequest = ::sendRequest,
        protection = if (protectionOff) null else backgroundTaskPassProtection(),
        describeBackground = {
            val remaining = UIApplication.sharedApplication.backgroundTimeRemaining
            "background, ${if (remaining > 1_000) "no limit" else "${remaining.toInt()} s left"}"
        },
    ).also { check ->
        observe(UIApplicationDidEnterBackgroundNotification) { check.onEnterBackground() }
        observe(UIApplicationWillEnterForegroundNotification) { check.onEnterForeground() }
        scope.launch { check.coordinator.watchForegroundReconnects() }
        autoStart?.let { kind ->
            scope.launch {
                delay(2_000) // Lets the launch passes finish.
                check.start(CheckKind.valueOf(kind))
            }
        }
    }
}

fun MainViewController(): UIViewController = ComposeUIViewController { CheckScreen(check) }

private fun environment(name: String): String? =
    NSProcessInfo.processInfo.environment[name] as? String

/** iOS never suspends an app while a debugger is attached, so no background check can fail. */
private fun debuggerAttached(): Boolean =
    memScoped {
        val info = alloc<kinfo_proc>()
        val size = alloc<size_tVar>().apply { value = sizeOf<kinfo_proc>().convert() }
        val name = allocArray<IntVar>(4)
        listOf(CTL_KERN, KERN_PROC, KERN_PROC_PID, getpid()).forEachIndexed { index, part ->
            name[index] = part
        }
        sysctl(name, 4u, info.ptr, size.ptr, null, 0u) == 0 &&
            (info.kp_proc.p_flag and P_TRACED) != 0
    }

private fun observe(name: String?, action: () -> Unit) {
    NSNotificationCenter.defaultCenter.addObserverForName(
        name = name,
        `object` = null,
        queue = NSOperationQueue.mainQueue,
    ) { action() }
}

private suspend fun sendRequest(): Unit =
    suspendCancellableCoroutine { continuation ->
        val url = NSURL(string = "https://captive.apple.com/hotspot-detect.html")
        val task =
            session.dataTaskWithURL(url) { _, _, error ->
                if (error == null) {
                    continuation.resume(Unit)
                } else {
                    continuation.resumeWithException(
                        IllegalStateException(error.localizedDescription),
                    )
                }
            }
        continuation.invokeOnCancellation { task.cancel() }
        task.resume()
    }

@Composable
private fun CheckScreen(check: DrainCheck) {
    val state by check.state.collectAsState(Dispatchers.Main)
    var debugged by remember { mutableStateOf(debuggerAttached()) }
    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier.safeDrawingPadding().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item {
                    Text(
                        "Install with Xcode, press Stop in Xcode, then open this app from the " +
                            "Home Screen.",
                    )
                    if (debugged) {
                        Text(
                            "Xcode is still attached, so the checks can't start.",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                items(CheckKind.entries) { kind ->
                    CheckRow(
                        kind = kind,
                        result = state.results[kind],
                        enabled = !state.isRunning,
                        onStart = {
                            debugged = debuggerAttached()
                            if (!debugged) check.start(kind)
                        },
                    )
                }
                item {
                    TextButton(
                        onClick = {
                            UIPasteboard.generalPasteboard.string = state.log.joinToString("\n")
                        },
                    ) { Text("Copy log") }
                }
                items(state.log.asReversed()) { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
}

@Composable
private fun CheckRow(
    kind: CheckKind,
    result: CheckResult?,
    enabled: Boolean,
    onStart: () -> Unit,
) {
    Column(Modifier.padding(vertical = 8.dp)) {
        Text(kind.title, style = MaterialTheme.typography.titleMedium)
        Text(kind.steps, style = MaterialTheme.typography.bodyMedium)
        when (result) {
            null -> Unit
            CheckResult.Running -> Text("Running")
            CheckResult.Passed -> Text("PASSED", color = MaterialTheme.colorScheme.primary)
            is CheckResult.Failed ->
                Text("NOT PASSED. ${result.reason}", color = MaterialTheme.colorScheme.error)
        }
        Button(onClick = onStart, enabled = enabled) { Text("Start") }
    }
}
