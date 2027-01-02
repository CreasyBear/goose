import XCTest

/// Frozen launches have no stores. Seeded launches use isolated stores and cannot connect a strap.
@MainActor
final class MarkerAndECGUITests: XCTestCase {
    private func openMore(arguments: [String]) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = arguments
        app.launch()
        let more = app.buttons["tab.more"]
        XCTAssertTrue(more.waitForExistence(timeout: 15))
        more.tap()
        XCTAssertTrue(app.descendants(matching: .any)["screen.more"].firstMatch.waitForExistence(timeout: 8))
        return app
    }

    private func tapRow(_ tile: String, in app: XCUIApplication) {
        let target = app.descendants(matching: .any)[tile].firstMatch
        for _ in 0..<7 where !target.isHittable { app.swipeUp() }
        XCTAssertTrue(target.isHittable, tile)
        XCTAssertTrue(target.isEnabled, tile)
        target.tap()
    }

    private func open(_ tile: String, fixture: String) -> XCUIApplication {
        let app = openMore(arguments: ["-GOOSE_GOLDEN_FIXTURE", "v4/\(fixture)"])
        tapRow(tile, in: app)
        return app
    }

    func testDenseFixtureKeepsSourceDatesUnitsAndSignedChanges() {
        let app = open("more.bloodMarkers", fixture: "07_dense_mixed_models")
        XCTAssertTrue(app.staticTexts["2026-12-17"].firstMatch.waitForExistence(timeout: 8))
        for date in ["2026-09-10", "2026-10-15", "2026-11-19", "2026-12-17"] {
            XCTAssertTrue(app.staticTexts[date].firstMatch.exists, date)
        }
        for result in ["96 mg/dL", "84 mg/dL", "75 mg/dL", "68 mg/dL",
                       "-12 mg/dL vs 2026-09-10", "-9 mg/dL vs 2026-10-15", "-7 mg/dL vs 2026-11-19"] {
            XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label == %@", result)).firstMatch.exists, result)
        }
        XCTAssertFalse(app.buttons["Import CSV"].exists)
    }

    func testSampleFerritinDatesAtLarge() throws {
        try checkFerritinDates(category: "UICTContentSizeCategoryL")
    }

    func testSampleFerritinDatesAtAX3() throws {
        try checkFerritinDates(category: "UICTContentSizeCategoryAccessibilityXL")
    }

    private func checkFerritinDates(category: String) throws {
        let app = openMore(arguments: ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5",
                                       "-UIPreferredContentSizeCategoryName", category])
        let button = app.buttons["more.bloodMarkers"]
        let window = app.windows.firstMatch
        let dockTop = app.buttons["tab.more"].frame.minY
        // On the SE a full swipe can pass the row. Bring its centre away from the
        // floating dock in either direction before tapping the actual More button.
        for _ in 0..<8 {
            let frame = button.exists ? button.frame : .zero
            if !frame.isEmpty, frame.maxY < dockTop, button.isHittable { break }
            let step = window.frame.height * 0.35
            let distance = frame.isEmpty ? step : frame.midY - window.frame.midY
            let start = window.coordinate(withNormalizedOffset: CGVector(dx: 0.15, dy: distance > 0 ? 0.7 : 0.3))
            let end = start.withOffset(CGVector(dx: 0, dy: -min(step, max(-step, distance))))
            start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.15)
        }
        XCTAssertTrue(button.isHittable)
        XCTAssertLessThan(button.frame.maxY, dockTop)
        button.tap()
        let latest = app.staticTexts["2026-12-18"].firstMatch
        XCTAssertTrue(latest.waitForExistence(timeout: 10))
        let delta = app.staticTexts["marker.delta.ferritin.2026-12-18"]
        XCTAssertTrue(delta.exists)
        XCTAssertEqual(delta.label, "+20 ng/mL vs 2026-11-20")
        if delta.frame.maxY > window.frame.maxY {
            let start = window.coordinate(withNormalizedOffset: CGVector(dx: 0.15, dy: 0.75))
            let end = start.withOffset(CGVector(dx: 0, dy: window.frame.midY - latest.frame.midY))
            start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.15)
        }
        let unitLine = app.staticTexts["80 ng/mL"].firstMatch
        XCTAssertTrue(unitLine.exists)
        let lineHeight = unitLine.frame.height
        if category == "UICTContentSizeCategoryAccessibilityXL" {
            XCTAssertGreaterThan(lineHeight, 25)
        }
        for day in ["2026-12-18", "2026-11-20", "2026-10-23", "2026-09-25"] {
            let date = app.staticTexts[day].firstMatch
            XCTAssertTrue(date.exists, day)
            XCTAssertEqual(date.frame.height, lineHeight, accuracy: 2, day)
            XCTAssertGreaterThanOrEqual(date.frame.minX, app.frame.minX, day)
            XCTAssertLessThanOrEqual(date.frame.maxX, app.frame.maxX, day)
        }
        // The expanded header has the same value. Resolve frames from one snapshot
        // so XCTest cannot rebind a duplicate label back to the summary button.
        func results(_ node: any XCUIElementSnapshot) -> [CGRect] {
            if node.elementType == .button { return [] }
            if node.elementType == .staticText && node.label == "100 ng/mL" { return [node.frame] }
            return node.children.flatMap { results($0) }
        }
        let dateFrame = latest.frame
        let deltaTop = delta.frame.minY
        let matches = results(try app.snapshot()).filter { $0.minY >= dateFrame.minY - 2 && $0.maxY <= deltaTop }
        XCTAssertEqual(matches.count, 1)
        let result = try XCTUnwrap(matches.first)
        XCTAssertTrue(window.frame.contains(result))
        XCTAssertFalse(result.intersects(dateFrame))
        XCTAssertEqual(result.height, lineHeight, accuracy: 2)
        XCTAssertFalse(app.buttons["Import CSV"].exists)
    }

    func testNoResultsAreInventedForAnEmptyFixture() {
        let app = open("more.bloodMarkers", fixture: "00_zero_compounds")
        XCTAssertTrue(app.staticTexts["No results yet"].waitForExistence(timeout: 8))
        XCTAssertFalse(app.buttons["marker.apob"].exists)
    }

    func testSampleDoesNotOfferHardwareOrExport() {
        assertECGUnavailableInMore(openMore(arguments: ["-GOOSE_PATIENT_SEED", "SAMPLE"]))
    }

    func testFrozenZeroFixtureRefusesECGInMore() {
        assertECGUnavailableInMore(openMore(arguments: ["-GOOSE_GOLDEN_FIXTURE", "v4/00_zero_compounds"]))
    }

    private func assertECGUnavailableInMore(_ app: XCUIApplication) {
        let row = app.buttons.matching(NSPredicate(format: "label == %@", "ECG recordings, Not in sample data")).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 5))
        XCTAssertFalse(row.isEnabled)
        XCTAssertFalse(app.buttons["more.ecg"].exists)
        XCTAssertFalse(app.buttons["ecg.record"].exists)
        XCTAssertFalse(app.buttons["ecg.start"].exists)
        XCTAssertFalse(app.buttons["Export CSV"].exists)
    }

    func testArchiveDoesNotMountTelemetryOrEnableUnownedCapture() {
        // EMPTY has a readable, empty strap store but no device or recording owner.
        let app = openMore(arguments: ["-GOOSE_PATIENT_SEED", "EMPTY"])
        tapRow("more.ecg", in: app)
        XCTAssertTrue(app.staticTexts["No recordings yet"].waitForExistence(timeout: 8))
        let record = app.buttons["ecg.record"]
        XCTAssertTrue(record.exists)
        XCTAssertFalse(record.isEnabled)
        XCTAssertTrue(app.staticTexts["Recording requires a supported MG clasp and capture service."].exists)
        XCTAssertFalse(app.descendants(matching: .any)["ecg.consent"].firstMatch.exists)
        XCTAssertFalse(app.buttons["ecg.start"].exists)
        XCTAssertFalse(app.descendants(matching: .any)["telemetry.tabPicker"].firstMatch.exists)
        let telemetry = app.descendants(matching: .any)["screen.hardwareTelemetry"].firstMatch
        XCTAssertFalse(telemetry.exists)
        let motion = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Motion recording")).firstMatch
        XCTAssertFalse(motion.exists)
        XCTAssertFalse(app.buttons["Export CSV"].exists)

        app.buttons.matching(NSPredicate(format: "label == %@", "Back")).firstMatch.tap()
        XCTAssertTrue(app.buttons["more.ecg"].waitForExistence(timeout: 8))
        tapRow("more.diagnostics", in: app)
        XCTAssertTrue(telemetry.waitForExistence(timeout: 8))
        XCTAssertFalse(record.exists)
        // "Motion samples, last hour" is a reading. The action is under For testing.
        for _ in 0..<7 where !(motion.exists && motion.isHittable) { app.swipeUp(velocity: .slow) }
        XCTAssertTrue(motion.isHittable && motion.isEnabled)
        motion.tap()
        XCTAssertTrue(app.staticTexts["Three directions, in g · Last hour"].waitForExistence(timeout: 8))
        XCTAssertTrue(app.staticTexts["Not available"].exists)
        XCTAssertFalse(app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", " · XYZ ")).firstMatch.exists)
        XCTAssertFalse(app.descendants(matching: .any)["telemetry.imu.acf"].firstMatch.exists)
        XCTAssertTrue(app.staticTexts["High-rate motion recording and turning data are unavailable on this phone."].exists)
        XCTAssertFalse(record.exists)
        XCTAssertFalse(app.descendants(matching: .any)["ecg.consent"].firstMatch.exists)
        XCTAssertFalse(app.buttons["ecg.start"].exists)
    }
}
