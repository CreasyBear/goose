import Foundation
import XCTest

@MainActor
final class TimelineNavigationUITests: XCTestCase {
    private func launch(_ variant: String, category: String? = nil) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", variant]
        if let category { app.launchArguments += ["-UIPreferredContentSizeCategoryName", category] }
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        XCTAssertTrue(GooseTodayPage(app: app).recovery.waitForExistence(timeout: 30))
        return app
    }

    private func tap(_ button: XCUIElement, in app: XCUIApplication) {
        for _ in 0..<14 where !button.exists || !button.isHittable {
            if button.exists && button.frame.midY < app.windows.firstMatch.frame.midY {
                app.swipeDown()
            } else {
                app.swipeUp()
            }
        }
        XCTAssertTrue(button.isHittable)
        button.tap()
    }

    private func expectWindow(_ text: String, in app: XCUIApplication) {
        let label = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
        XCTAssertTrue(label.waitForExistence(timeout: 15), text)
        XCTAssertTrue(app.buttons["rr.previousHour"].exists)
    }

    private func expectLandscape(_ wide: Bool, in app: XCUIApplication,
                                 file: StaticString = #filePath, line: UInt = #line) {
        // A device orientation request can succeed while the scene stays portrait.
        let deadline = Date().addingTimeInterval(10)
        repeat {
            let frame = app.windows.firstMatch.frame
            if !frame.isEmpty && (wide ? frame.width > frame.height : frame.height > frame.width) { return }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        XCTFail("Expected landscape = \(wide), window \(app.windows.firstMatch.frame)", file: file, line: line)
    }

    // The window can rotate before the pinned controls move out of their portrait
    // frames. Asking XCTest for a hit point during that interval can fail outright.
    private func openLandscapeTransport(in app: XCUIApplication) {
        let play = app.buttons["micro.phaseEngine"]
        let transport = app.buttons["rr.transport.open"]
        let deadline = Date().addingTimeInterval(5)
        var previousPlay: CGRect?
        var previousTransport: CGRect?
        repeat {
            let window = app.windows.firstMatch.frame
            if window.width > window.height, play.exists, transport.exists {
                let playFrame = play.frame, transportFrame = transport.frame
                if playFrame == previousPlay, transportFrame == previousTransport,
                   window.contains(playFrame), window.contains(transportFrame),
                   playFrame.height >= 44, playFrame.maxY <= transportFrame.minY,
                   transportFrame.width >= 44, transportFrame.height >= 44,
                   transport.isHittable {
                    transport.tap()
                    return
                }
                previousPlay = playFrame
                previousTransport = transportFrame
            } else {
                previousPlay = nil
                previousTransport = nil
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        add(XCTAttachment(string: app.debugDescription))
        XCTFail("R-R transport did not become reachable in landscape. Play \(String(describing: previousPlay)), transport \(String(describing: previousTransport))")
    }

    private func expectBehavioursDay(_ clock: XCUIElement, in app: XCUIApplication) {
        XCTAssertTrue(clock.waitForExistence(timeout: 10), "Day clock, 2026-12-21")
        XCTAssertTrue(app.buttons["tab.journal"].isSelected)
        XCTAssertFalse(app.buttons["timeline.back"].exists)
        expectLandscape(false, in: app)
        // The restored Day clock can be several screens below the lazy segment selector.
        let segment = app.buttons["journal.segment.behaviours"]
        for _ in 0..<10 where !segment.exists || !segment.isHittable { app.swipeDown() }
        XCTAssertTrue(segment.isHittable)
        XCTAssertTrue(segment.isSelected)
        XCTAssertTrue(app.buttons["date.label"].label.contains("21 Dec"))
    }

    func testTimelineScrubRotationAndLatestCaffeineRowCentre() {
        XCUIDevice.shared.orientation = .portrait
        defer { XCUIDevice.shared.orientation = .portrait }
        let app = launch("area5")
        tap(GooseTodayPage(app: app).timeline, in: app)
        let plot = app.otherElements["timeline.phosphor"]
        let clock = app.otherElements["timeline.heroClock"]
        XCTAssertTrue(plot.waitForExistence(timeout: 15))
        let initial = clock.label
        plot.coordinate(withNormalizedOffset: CGVector(dx: 0.25, dy: 0.5))
            .press(forDuration: 0.25, thenDragTo: plot.coordinate(withNormalizedOffset: CGVector(dx: 0.48, dy: 0.5)))
        let scrubbed = clock.label
        XCTAssertNotEqual(scrubbed, initial)
        XCUIDevice.shared.orientation = .landscapeRight
        expectLandscape(true, in: app)
        XCTAssertEqual(clock.label, scrubbed)
        XCUIDevice.shared.orientation = .portrait
        expectLandscape(false, in: app)
        XCTAssertEqual(clock.label, scrubbed)
        let row = app.buttons["timeline.latestCaffeine"]
        let before = row.frame.minY
        let start = plot.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.7))
        start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: -220)),
                    withVelocity: .slow, thenHoldForDuration: 0.3)
        XCTAssertGreaterThan(before - row.frame.minY, 20)
        XCTAssertTrue(row.isHittable)
        XCTAssertGreaterThanOrEqual(row.frame.height, 44)
        XCTAssertGreaterThan(row.frame.width, app.windows.firstMatch.frame.width * 0.8)
        row.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        XCTAssertTrue(app.staticTexts["Latest time"].waitForExistence(timeout: 5))
    }

    func testTodayBaseHourSurvivesLandscapeAndReentry() {
        XCUIDevice.shared.orientation = .portrait
        defer { XCUIDevice.shared.orientation = .portrait }
        let app = launch("base")
        tap(GooseTodayPage(app: app).timeline, in: app)
        tap(app.buttons["timeline.scale.1h"], in: app)
        expectWindow("02:00 – 03:00", in: app)
        app.buttons["rr.previousHour"].tap()
        expectWindow("01:00 – 02:00", in: app)
        XCUIDevice.shared.orientation = .landscapeLeft
        expectLandscape(true, in: app)
        expectWindow("01:00 – 02:00", in: app)
        app.buttons["micro.close"].tap()
        XCTAssertTrue(app.buttons["timeline.back"].waitForExistence(timeout: 10))
        expectLandscape(true, in: app)
        tap(app.buttons["timeline.scale.1h"], in: app)
        expectWindow("01:00 – 02:00", in: app)
        app.buttons["micro.close"].tap()
        tap(app.buttons["timeline.back"], in: app)
        XCTAssertTrue(GooseTodayPage(app: app).dial.waitForExistence(timeout: 10))
        expectLandscape(false, in: app)
    }

    func testMeasuredRRLegendAtLarge() {
        checkRRLegend(category: "UICTContentSizeCategoryL")
    }

    func testMeasuredRRLegendAtAX3() {
        checkRRLegend(category: "UICTContentSizeCategoryAccessibilityXL")
    }

    private func checkRRLegend(category: String) {
        let app = launch("area5", category: category)
        tap(GooseTodayPage(app: app).timeline, in: app)
        tap(app.buttons["timeline.scale.1h"], in: app)
        expectWindow("22 Dec · 08:00 – 09:00", in: app)
        let loom = app.descendants(matching: .any)["micro.beatLoom"].firstMatch
        XCTAssertTrue(loom.waitForExistence(timeout: 10))
        let plot = app.descendants(matching: .any)["rr.beatLoom"].firstMatch
        let names = ["30s stages", "Deep", "REM", "Light"]
        let labels = names.map { loom.staticTexts[$0].firstMatch }
        for label in labels { XCTAssertTrue(label.waitForExistence(timeout: 5)) }
        let frames = labels.map(\.frame)
        for (index, frame) in frames.enumerated() {
            XCTAssertGreaterThan(frame.width, frame.height, names[index])
            XCTAssertGreaterThanOrEqual(frame.minY, plot.frame.maxY)
            XCTAssertTrue(loom.frame.insetBy(dx: -1, dy: -1).contains(frame), names[index])
            XCTAssertFalse(frames.prefix(index).contains { $0.intersects(frame) }, names[index])
        }
        for frame in frames {
            XCTAssertEqual(frame.height, frames[2].height, accuracy: 2)
        }
        if category == "UICTContentSizeCategoryAccessibilityXL" {
            XCTAssertGreaterThan(frames[2].height, 25)
        } else {
            XCTAssertEqual(frames.first!.midY, frames.last!.midY, accuracy: 1)
        }
    }

    func testMeasuredArea5PlaybackSurvivesRotation() {
        XCUIDevice.shared.orientation = .portrait
        defer { XCUIDevice.shared.orientation = .portrait }
        let app = launch("area5")
        tap(GooseTodayPage(app: app).timeline, in: app)
        tap(app.buttons["timeline.scale.1h"], in: app)
        expectWindow("22 Dec · 08:00 – 09:00", in: app)
        let play = app.buttons["micro.phaseEngine"]
        XCTAssertGreaterThanOrEqual(app.buttons["rr.sleepNight"].frame.height, 44)
        XCTAssertTrue(play.isEnabled)
        play.tap()
        XCTAssertEqual(play.label, "Stop")
        XCUIDevice.shared.orientation = .landscapeRight
        expectLandscape(true, in: app)
        XCTAssertEqual(play.label, "Stop")
        XCTAssertTrue(play.isHittable)
        expectWindow("22 Dec · 08:00 – 09:00", in: app)
        play.tap()
        XCTAssertEqual(play.label, "Play R-R Rhythm")
    }

    func testMeasuredFactsAndLandscapeTransportClearPlayback() {
        XCUIDevice.shared.orientation = .portrait
        defer { XCUIDevice.shared.orientation = .portrait }
        let app = launch("area5")
        tap(GooseTodayPage(app: app).timeline, in: app)
        tap(app.buttons["timeline.scale.1h"], in: app)
        expectWindow("22 Dec · 08:00 – 09:00", in: app)
        let facts = app.descendants(matching: .any)["rr.facts"]
        let play = app.buttons["micro.phaseEngine"]
        XCTAssertTrue(facts.waitForExistence(timeout: 10))
        XCTAssertTrue(facts.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS 'Gaps'")).firstMatch.exists)
        XCTAssertTrue(facts.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS 'Coverage' AND label CONTAINS '100'")).firstMatch.exists)
        // On a short phone the trace retains a minimum height. The facts must still
        // scroll fully into the space above the pinned transport.
        if app.windows.firstMatch.frame.height < 800 && facts.frame.maxY > play.frame.minY {
            let origin = play.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0)).withOffset(CGVector(dx: 0, dy: -32))
            let rise = facts.frame.maxY - play.frame.minY + 32
            origin.press(forDuration: 0.05, thenDragTo: origin.withOffset(CGVector(dx: 0, dy: -rise)),
                         withVelocity: .slow, thenHoldForDuration: 0.3)
        }
        XCTAssertGreaterThan(facts.frame.height, 0)
        XCTAssertGreaterThanOrEqual(facts.frame.minY, 0)
        XCTAssertLessThanOrEqual(facts.frame.maxY, play.frame.minY)
        XCTAssertTrue(play.isHittable)

        XCUIDevice.shared.orientation = .landscapeLeft
        expectLandscape(true, in: app)
        openLandscapeTransport(in: app)
        let earlier = app.buttons["rr.earlier"]
        let later = app.buttons["rr.later"]
        XCTAssertTrue(earlier.waitForExistence(timeout: 5))
        let drawer = app.descendants(matching: .any)["sheet.rrTransport"]
        let action = drawer.buttons["micro.phaseEngine"]
        XCTAssertTrue(action.waitForExistence(timeout: 5))
        for hour in [earlier, later] {
            XCTAssertTrue(hour.isHittable)
            XCTAssertGreaterThanOrEqual(hour.frame.height, 44)
            XCTAssertFalse(hour.frame.intersects(action.frame))
        }
        XCTAssertTrue(action.isHittable)
        later.tap()
        let empty = drawer.buttons.matching(NSPredicate(format: "label == %@", "No beats in this hour")).firstMatch
        XCTAssertTrue(empty.waitForExistence(timeout: 10))
        XCTAssertFalse(empty.isEnabled)
        XCTAssertTrue(earlier.isHittable)
        earlier.tap()
        let restored = drawer.buttons.matching(NSPredicate(format: "label == %@", "Play R-R Rhythm")).firstMatch
        XCTAssertTrue(restored.waitForExistence(timeout: 10))
        XCTAssertTrue(action.isEnabled)
    }

    func testBehaviourSummarySeparatesThreeAnswersFromOneDay() {
        let app = launch("area5")
        app.buttons["tab.journal"].tap()
        tap(app.buttons["journal.segment.behaviours"], in: app)
        let elements = app.descendants(matching: .any)
        XCTAssertTrue(elements.matching(NSPredicate(format: "label == 'Answered today, 3 of 14'"))
            .firstMatch.waitForExistence(timeout: 10))
        XCTAssertTrue(elements.matching(NSPredicate(format: "label == '1 day with answers in the last 365 days'"))
            .firstMatch.waitForExistence(timeout: 10))
    }

    func testImpactDescribesTheRequestedDayWithoutEnoughNights() {
        checkImpactExclusionRule()
    }

    func testImpactExclusionRuleRemainsReadableAtAX3() {
        checkImpactExclusionRule(category: "UICTContentSizeCategoryAccessibilityXL")
    }

    private func checkImpactExclusionRule(category: String? = nil) {
        let app = launch("area5", category: category)
        app.buttons["tab.journal"].tap()
        tap(app.buttons["journal.segment.behaviours"], in: app)
        tap(app.buttons["behaviours.preview.HRV"], in: app)
        XCTAssertTrue(app.staticTexts["No nights yet"].waitForExistence(timeout: 10))
        let label = "The day after the answer (through 2026-12-22)"
        let interval = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", label)).firstMatch
        XCTAssertTrue(interval.waitForExistence(timeout: 10))
        XCTAssertTrue(interval.label.contains("Which day counts"))
        XCTAssertTrue(app.staticTexts[label].exists)
        let rule = "Nights without a reading and days marked for rest or illness are left out. "
            + "Imported answers without a known behaviour date stay in Journal and do not count in this comparison."
        let explanation = app.staticTexts.matching(NSPredicate(format: "label == %@", rule)).firstMatch
        XCTAssertTrue(explanation.waitForExistence(timeout: 10))
        let window = app.windows.firstMatch
        for _ in 0..<10 where !explanation.isHittable {
            if explanation.frame.midY < window.frame.midY {
                app.swipeDown()
            } else {
                app.swipeUp()
            }
        }
        XCTAssertTrue(explanation.isHittable)
        XCTAssertEqual(explanation.label, rule)
        XCTAssertGreaterThan(explanation.frame.height, 0)
        XCTAssertGreaterThanOrEqual(explanation.frame.minX, -1)
        XCTAssertLessThanOrEqual(explanation.frame.maxX, window.frame.maxX + 1)
    }

    func testBehavioursDayClockReturnsOnceToTheSteppedDay() {
        XCUIDevice.shared.orientation = .portrait
        defer { XCUIDevice.shared.orientation = .portrait }
        let app = launch("area5")
        app.buttons["tab.journal"].tap()
        tap(app.buttons["journal.segment.behaviours"], in: app)
        app.buttons["date.prev"].tap()
        let clock = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Day clock' AND label CONTAINS '2026-12-21'")).firstMatch
        tap(clock, in: app)
        tap(app.buttons["timeline.scale.1h"], in: app)
        expectWindow("21 Dec · 08:00 – 09:00", in: app)
        XCTAssertFalse(app.buttons["micro.phaseEngine"].isEnabled)
        app.buttons["rr.previousHour"].tap()
        expectWindow("21 Dec · 07:00 – 08:00", in: app)
        XCUIDevice.shared.orientation = .landscapeLeft
        expectLandscape(true, in: app)
        app.buttons["micro.close"].tap()
        tap(app.buttons["timeline.scale.1h"], in: app)
        expectWindow("21 Dec · 07:00 – 08:00", in: app)
        app.buttons["micro.close"].tap()
        tap(app.buttons["Behaviours"], in: app)
        expectBehavioursDay(clock, in: app)
        tap(clock, in: app)
        tap(app.buttons["timeline.back"], in: app)
        expectBehavioursDay(clock, in: app)
    }
}
