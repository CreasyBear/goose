import XCTest

@MainActor
final class MeasurementIdentityUITests: XCTestCase {
    private func openHistory() -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        openHRV(in: app)
        return app
    }

    private func openHRV(in app: XCUIApplication) {
        let today = GooseTodayPage(app: app)
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 20))
        let hrv = today.row("hrv")
        today.reveal(hrv)
        XCTAssertTrue(hrv.isHittable)
        hrv.tap()
    }

    private func expect(_ app: XCUIApplication, _ id: String, _ text: String) {
        let match = NSPredicate(format: "identifier == %@ AND label CONTAINS %@", id, text)
        XCTAssertTrue(app.descendants(matching: .any).matching(match).firstMatch.waitForExistence(timeout: 30), text)
    }

    func testSelectedNightIsNotReplacedWithNewestEarlierReading() {
        let app = openHistory()
        expect(app, "metricHistory.value", "91 ms")
        expect(app, "metricHistory.count", "85 recorded")
        app.buttons["metricHistory.range.7"].tap()
        expect(app, "metricHistory.count", "7 recorded")
        app.buttons["metricHistory.previous"].tap()
        expect(app, "metricHistory.date", "21 Dec")
        expect(app, "metricHistory.value", "86 ms")
        app.buttons["metricHistory.back"].tap()
        XCTAssertTrue(app.buttons["date.label"].label.contains("21 Dec"))
    }

    func testDaytimeStressKeepsItsOwnSourceAndScale() {
        let app = openHistory()
        expect(app, "metricHistory.value", "91 ms")
        let picker = app.buttons["metricHistory.metric"]
        picker.tap()
        app.buttons["Day Stress · Whoop"].tap()
        expect(app, "metricHistory.value", "1.5 /3")
        expect(app, "metricHistory.note", "Sample data")
        picker.tap()
        app.buttons["Stress · Mi Band"].tap()
        expect(app, "metricHistory.value", "Missing value")
        expect(app, "metricHistory.count", "0 recorded")
        picker.tap()
        app.buttons["Day Stress · Whoop"].tap()
        expect(app, "metricHistory.value", "1.5 /3")
        expect(app, "metricHistory.note", "Sample data")
        app.buttons["metricHistory.back"].tap()
        let stress = app.buttons["today.row.stress"]
        GooseTodayPage(app: app).reveal(stress)
        expect(app, "today.row.stress", "1.5")
        stress.tap()
        expect(app, "stress.mean", "1.5 of 3")
        XCTAssertTrue(app.staticTexts["Sample · 2026-12-22 · Day-relative"].exists)
        XCTAssertFalse(app.buttons["Use personal baseline"].exists)
        XCTAssertFalse(app.buttons["Use day-relative scale"].exists)
    }

    func testLiveDayRelativeChoiceSurvivesReturningToTodayAndHistory() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "WHOOP_ONLY"]
        app.launchEnvironment["TZ"] = "UTC"
        app.launch()
        let today = GooseTodayPage(app: app)
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 20))
        let row = app.buttons["today.row.stress"]
        today.reveal(row)
        row.tap()
        let change = app.buttons["Use day-relative scale"]
        XCTAssertTrue(change.waitForExistence(timeout: 15))
        today.reveal(change)
        change.tap()
        let restore = app.buttons["Use personal baseline"]
        XCTAssertTrue(restore.waitForExistence(timeout: 15))
        let back = app.buttons["header.back"]
        for _ in 0..<4 where !back.isHittable { app.swipeDown() }
        back.tap()

        // A live day-relative preference must not make History report Sample.
        let hrv = today.row("hrv")
        for _ in 0..<8 where !hrv.isHittable { app.swipeDown() }
        today.reveal(hrv)
        hrv.tap()
        expect(app, "metricHistory.note", "Imported from WHOOP")
        app.buttons["metricHistory.metric"].tap()
        app.buttons["Day Stress · Whoop"].tap()
        // This live fixture has overnight readings only.
        expect(app, "metricHistory.value", "Missing value")
        app.buttons["metricHistory.back"].tap()
        today.reveal(row)
        row.tap()
        XCTAssertTrue(restore.waitForExistence(timeout: 15))
        XCTAssertFalse(change.exists)
    }

    func testHistoryFollowsTheShownStoreAcrossSampleSwitches() {
        continueAfterFailure = false
        // This synthetic patient has a private live store. Both it and the
        // sample opened from More publish .live bundles for the same day.
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "WHOOP_ONLY"]
        app.launchEnvironment["TZ"] = "UTC"
        app.launch()

        func checkHRV(_ value: String, source: String) {
            openHRV(in: app)
            expect(app, "metricHistory.value", value)
            expect(app, "metricHistory.note", source)
            app.buttons["metricHistory.back"].tap()
        }

        checkHRV("73 ms", source: "Imported from WHOOP")
        app.buttons["tab.more"].tap()
        app.setSample(true)
        checkHRV("91 ms", source: "Sample data")
        app.leaveSample()
        checkHRV("73 ms", source: "Imported from WHOOP")
    }
}
