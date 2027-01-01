import XCTest

final class CrashTestUITests: XCTestCase {
    private let starts = 50

    @MainActor
    func testAppKilledWhileWritesWaitSendsEachWriteOnce() {
        continueAfterFailure = false
        let app = XCUIApplication()
        for start in 0..<starts {
            app.launchArguments = start == 0 ? ["reset"] : []
            launchAndWaitForStatus(app, orFailWith: "The app sent too few writes")
            Thread.sleep(forTimeInterval: .random(in: 0..<0.5))
            app.terminate()
        }

        app.launchArguments = ["finish", "\(starts)"]
        launchAndWaitForStatus(app, orFailWith: "The app did not finish")
        let result = app.staticTexts.matching(
            NSPredicate(format: "label BEGINSWITH 'Passed' OR label BEGINSWITH 'Failed'")
        ).firstMatch
        XCTAssertTrue(result.waitForExistence(timeout: 60), "The app shows no result")
        print(result.label)
        XCTAssertTrue(result.label.hasPrefix("Passed"), result.label)
    }

    /// Waits for the app's notification and not for its text. On a slow simulator, a query of the screen can
    /// time out, and XCTest then fails the test, also when the app works.
    @MainActor
    private func launchAndWaitForStatus(_ app: XCUIApplication, orFailWith message: String) {
        let status = XCTDarwinNotificationExpectation(
            notificationName: "org.mobilenativefoundation.store6.mutations.crashtest.status"
        )
        app.launch()
        XCTAssertEqual(XCTWaiter.wait(for: [status], timeout: 180), .completed, message)
    }
}
