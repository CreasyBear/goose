import Foundation
import XCTest

/// The shell is usable before Apple Health answers (the PR #308 UI run hung in `GooseAppModel.init` on a synchronous
/// HealthKit status call). Patient A uses the ordinary shell with isolated stores. The Debug gate holds its
/// synthetic status until the runner releases it. Nothing here asks for or reads Health data.
@MainActor
final class GooseHealthStartupUITests: XCTestCase {
    private var app: XCUIApplication!
    private var today: GooseTodayPage { GooseTodayPage(app: app) }

    override func setUp() async throws {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "A", "-GOOSE_UITEST_HOLD_HEALTH_STATUS"]
        app.launchEnvironment["TZ"] = "UTC"
    }

    func testFirstScreenIsUsableBeforeHealthAnswersAndTheAnswerLandsAfter() throws {
        let launchStart = Date()
        app.launch() // returns once the app's event loop is idle; the PR #308 hang never got here
        let vitals = today.recovery
        XCTAssertTrue(vitals.waitForExistence(timeout: 15))
        let firstScreen = Date().timeIntervalSince(launchStart)
        XCTAssertFalse(app.sampleMark.exists)

        let label = app.buttons["date.label"]
        // Patient A's clock is 02:30 UTC on 20 Dec, before the 04:00 rollover.
        XCTAssertTrue(wait(label, label: "Sat 19 Dec", timeout: 5))
        let stepStart = Date()
        app.buttons["date.prev"].tap()
        XCTAssertTrue(wait(label, label: "Fri 18 Dec", timeout: 5), "the first screen did not answer a tap")
        let stepAnswered = Date().timeIntervalSince(stepStart)
        app.buttons["date.today"].tap()
        XCTAssertTrue(wait(label, label: "Sat 19 Dec", timeout: 5))

        app.buttons["tab.more"].tap()
        app.openDataSources()
        let health = element("more.healthStatus")
        XCTAssertTrue(health.waitForExistence(timeout: 10))
        XCTAssertTrue(health.label.contains("Checking"), "before Health answers: \(health.label)")
        XCTAssertFalse(app.alerts.firstMatch.exists)
        snapshot("health-01-checking")

        CFNotificationCenterPostNotification(CFNotificationCenterGetDarwinNotifyCenter(),
                                             CFNotificationName("io.github.creasybear.goose.uitest.health-status.release" as CFString),
                                             nil, nil, true)
        let answered = NSPredicate(format: "exists == true AND label CONTAINS %@ AND NOT (label CONTAINS %@)", "Not requested", "Checking")
        XCTAssertEqual(XCTWaiter().wait(for: [expectation(for: answered, evaluatedWith: health)], timeout: 30), .completed,
                       "Health never answered after release: \(health.label)")
        XCTAssertTrue(health.label.contains("Not requested"), "after Health answers: \(health.label)")
        snapshot("health-02-answered")

        // A sharing answer cannot establish read permission for any individual category.
        let privacy = app.buttons["sources.openPrivacy"]
        XCTAssertTrue(privacy.waitForExistence(timeout: 10))
        for _ in 0..<5 where !privacy.isHittable { app.swipeUp() }
        privacy.tap()
        let disclosure = element("privacyHealth.readAccess")
        XCTAssertTrue(disclosure.waitForExistence(timeout: 10))
        XCTAssertTrue(disclosure.label.contains("read permissions private"))
        XCTAssertFalse(app.staticTexts["Allowed"].exists)
        let sharing = element("privacyHealth.sharing")
        XCTAssertTrue(sharing.waitForExistence(timeout: 10))
        XCTAssertEqual(XCTWaiter().wait(for: [expectation(for: answered, evaluatedWith: sharing)], timeout: 10), .completed)
        let settings = app.buttons["privacyHealth.openSettings"]
        today.reveal(settings)
        XCTAssertTrue(settings.exists && settings.isEnabled)
        XCTAssertFalse(app.alerts.firstMatch.exists)

        let metrics = XCTAttachment(string: String(format: "first screen %.2fs after launch(); date step answered in %.2fs",
                                                   firstScreen, stepAnswered))
        metrics.name = "health-startup-timing"
        metrics.lifetime = .keepAlways
        add(metrics)
    }

    private func element(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func wait(_ element: XCUIElement, label: String, timeout: TimeInterval) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            if element.exists, element.label.names(label) { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        return false
    }

    private func snapshot(_ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }
}
