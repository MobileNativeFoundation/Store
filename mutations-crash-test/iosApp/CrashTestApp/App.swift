import CrashTest
import SwiftUI

/// Writes until it is killed. With the argument `finish` and the number of starts, it checks the result.
/// It shows each new status, and posts a Darwin notification that tells the test about it.
@main
struct App: SwiftUI.App {
    @State private var status = "Starting"
    @State private var crashTest: IosCrashTest?

    var body: some Scene {
        WindowGroup {
            Text(status).onAppear(perform: run)
        }
    }

    private func run() {
        let crashTest = IosCrashTest {
            status = $0
            CFNotificationCenterPostNotification(
                CFNotificationCenterGetDarwinNotifyCenter(),
                CFNotificationName("org.mobilenativefoundation.store6.mutations.crashtest.status" as CFString),
                nil,
                nil,
                true
            )
        }
        self.crashTest = crashTest
        let arguments = ProcessInfo.processInfo.arguments
        if let finish = arguments.firstIndex(of: "finish") {
            crashTest.finish(starts: Int32(arguments[finish + 1])!)
        } else {
            if arguments.contains("reset") { crashTest.deleteDatabases() }
            crashTest.writeUntilKilled()
        }
    }
}
