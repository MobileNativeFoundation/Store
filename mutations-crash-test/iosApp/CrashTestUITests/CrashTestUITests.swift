import XCTest

final class CrashTestUITests: XCTestCase {
    private let starts = 50

    @MainActor
    func testAppKilledWhileWritesWaitSendsEachWriteOnce() {
        continueAfterFailure = false
        let app = XCUIApplication()
        for start in 0..<starts {
            app.launchArguments = start == 0 ? ["reset"] : []
            app.launch()
            XCTAssertTrue(app.staticTexts["Sending"].waitForExistence(timeout: 60), "The app sent too few writes")
            Thread.sleep(forTimeInterval: .random(in: 0..<0.5))
            app.terminate()
        }

        app.launchArguments = ["finish", "\(starts)"]
        app.launch()
        let result = app.staticTexts.matching(
            NSPredicate(format: "label BEGINSWITH 'Passed' OR label BEGINSWITH 'Failed'")
        ).firstMatch
        XCTAssertTrue(result.waitForExistence(timeout: 180), "The app did not finish")
        print(result.label)
        XCTAssertTrue(result.label.hasPrefix("Passed"), result.label)
    }
}
