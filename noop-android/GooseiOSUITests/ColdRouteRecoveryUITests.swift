import XCTest

@MainActor
final class ColdRouteRecoveryUITests: XCTestCase {
    func testLoggerWaitsForConsentAndIsNotReplayedOnRelaunch() throws {
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_UITEST_COLD_START", UUID().uuidString]
        app.launch()
        let setup = app.descendants(matching: .any)["screen.setup"]
        XCTAssertTrue(setup.waitForExistence(timeout: 30))
        let link = try XCTUnwrap(URL(string: "goose://shortcut/dose"))
        app.open(link)
        app.open(link)
        XCTAssertTrue(setup.waitForExistence(timeout: 10))
        let logger = app.descendants(matching: .any)["screen.quickLog"]
        XCTAssertFalse(logger.exists)
        app.terminate()
        app.launch()
        XCTAssertTrue(setup.waitForExistence(timeout: 30))
        XCTAssertFalse(logger.exists)
        XCTAssertTrue(app.setupConsent.waitForExistence(timeout: 10))
        XCTAssertEqual(app.setupConsent.value as? String, "0")
        app.acceptSetupAndSkip()
        XCTAssertTrue(logger.waitForExistence(timeout: 30))
        XCTAssertTrue(app.buttons["capture.mode.dose"].isSelected)
        XCTAssertTrue(app.buttons["quickLog.commit"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["quickLog.commit"].isEnabled)
        app.buttons["sheet.close"].tap()
        let closed = expectation(for: NSPredicate(format: "exists == false"), evaluatedWith: logger)
        wait(for: [closed], timeout: 10)
        app.terminate()
        app.launch()
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 30))
        XCTAssertFalse(logger.waitForExistence(timeout: 2))
        app.buttons["tab.more"].tap()
        app.open(try XCTUnwrap(URL(string: "goose://today")))
        let today = app.buttons["tab.today"]
        let returned = expectation(for: NSPredicate(format: "isSelected == true"), evaluatedWith: today)
        wait(for: [returned], timeout: 10)
        XCTAssertFalse(logger.exists)
    }
}
