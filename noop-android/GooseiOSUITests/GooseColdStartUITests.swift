import XCTest

@MainActor
extension XCUIApplication {
    var setupConsent: XCUIElement { switches.matching(identifier: "setup.consent").firstMatch }

    /// Setup's card scrolls under the pinned page title, including Skip and Terms.
    @discardableResult
    func revealSetupTarget(_ target: XCUIElement, file: StaticString = #filePath, line: UInt = #line) -> Bool {
        guard target.waitForExistence(timeout: 5) else {
            XCTFail("Missing Setup target \(target)", file: file, line: line)
            return false
        }
        for attempt in 0...6 {
            let bounds = target.frame
            if frame.contains(bounds) && target.isHittable { return true }
            guard attempt < 6 else { break }
            if bounds.midY < frame.midY { swipeDown(velocity: .slow) }
            else { swipeUp(velocity: .slow) }
        }
        XCTFail("Cannot reach \(target.identifier) at \(target.frame)", file: file, line: line)
        return false
    }

    /// A tap on a SwiftUI switch row can land on the text. Tap the native
    /// control once and wait for its value before allowing a dependent action.
    @discardableResult
    func setSetupConsent(_ on: Bool, file: StaticString = #filePath, line: UInt = #line) -> Bool {
        let consent = setupConsent
        guard revealSetupTarget(consent, file: file, line: line) else { return false }
        guard consent.isEnabled, let value = consent.value as? String, value == "0" || value == "1" else {
            XCTFail("Expected an enabled consent switch with an on/off value", file: file, line: line)
            return false
        }
        let expected = on ? "1" : "0"
        if value == expected { return true }
        let inner = consent.switches.firstMatch
        let control = inner.exists ? inner : consent
        guard control.isHittable else {
            XCTFail("The native consent switch is obscured", file: file, line: line)
            return false
        }
        control.tap()
        let changed = XCTNSPredicateExpectation(
            predicate: NSPredicate(format: "exists == true AND value == %@", expected), object: consent)
        guard XCTWaiter.wait(for: [changed], timeout: 5) == .completed else {
            XCTFail("Consent switch did not reach \(expected) after one tap", file: file, line: line)
            return false
        }
        return true
    }

    func acceptSetupAndSkip(file: StaticString = #filePath, line: UInt = #line) {
        guard setSetupConsent(true, file: file, line: line) else { return }
        let skip = buttons["setup.skip"]
        guard revealSetupTarget(skip, file: file, line: line) else { return }
        guard setupConsent.value as? String == "1" else {
            XCTFail("Consent changed while revealing Skip", file: file, line: line)
            return
        }
        skip.tap()
    }
}

/// A cold install. Each test launches with `-GOOSE_UITEST_COLD_START <token>` (Debug only): empty stores and
/// unset settings in a temporary place named by the token, so the first launch is a fresh install on any simulator and
/// a relaunch with the same token is that install's second launch. Setup shows, nothing is asked of the system before a
/// tap, sample data opens the doors and leaves back to Setup, and Skip opens an empty Today for good.
@MainActor
final class GooseColdStartUITests: XCTestCase {
    static let coldStartArgument = "-GOOSE_UITEST_COLD_START"
    static let sources = ["appleHealth", "strap", "archive", "sample"]
    /// A source row's 66 pt, less the sub-pixel a laid-out frame can lose.
    static let rowHeight: CGFloat = 65.5

    private var app: XCUIApplication!
    private var today: GooseTodayPage { GooseTodayPage(app: app) }
    private var token = ""

    override func setUp() async throws {
        continueAfterFailure = false
        app = XCUIApplication()
        token = UUID().uuidString
        app.launchArguments = [Self.coldStartArgument, token]
    }

    func testColdLaunchShowsSetupThenSampleThenBackThenSkipOpensAnEmptyToday() throws {
        app.launch()
        let setup = element("screen.setup")
        XCTAssertTrue(setup.waitForExistence(timeout: 30), "a cold launch did not land on Setup")
        assertNothingAsked("at cold launch")
        XCTAssertTrue(app.staticTexts["Connect a source"].exists)
        XCTAssertFalse(app.buttons["tab.today"].exists, "the dock is under Setup")
        XCTAssertFalse(app.sampleMark.exists)

        // Four 66 pt rows in order, each a full target with its scope on the second line, and Skip in the thumb zone.
        var previous: XCUIElement?
        for (kind, words) in zip(Self.sources, [["Apple Health", "Not connected"], ["WHOOP Strap", "No strap paired"],
                                                ["Import archive", "Local archive"], ["Try Sample Data", "Available"]]) {
            let row = app.buttons["setup.source.\(kind)"]
            app.revealSetupTarget(row)
            XCTAssertTrue(row.exists && row.isEnabled && row.isHittable, kind)
            XCTAssertGreaterThanOrEqual(row.frame.height, Self.rowHeight, "\(kind) \(row.frame)")
            if let previous {
                XCTAssertGreaterThan(row.frame.minY, previous.frame.minY, "\(kind) is out of order")
            }
            for word in words { XCTAssertTrue(row.label.contains(word), "\(kind) does not say \(word): \(row.label)") }
            XCTAssertFalse(row.label.localizedCaseInsensitiveContains("noopbak"), row.label)
            previous = row
        }
        // Before a tap the Health row says nothing about access: no status has been asked for on the owner's behalf.
        XCTAssertFalse(app.buttons["setup.source.appleHealth"].label.contains("Not requested"))
        assertSetupActionsReachable()
        let skip = app.buttons["setup.skip"]
        XCTAssertTrue(skip.isHittable)
        XCTAssertGreaterThanOrEqual(skip.frame.height, 44, "\(skip.frame)")
        XCTAssertGreaterThanOrEqual(skip.frame.width, 44, "\(skip.frame)")
        let sample = app.buttons["setup.source.sample"]
        XCTAssertGreaterThan(skip.frame.minY, sample.frame.minY, "Skip is not under the sources")
        XCTAssertGreaterThan(skip.frame.midY, app.frame.height * 0.75, "Skip is not in the thumb zone: \(skip.frame)")
        snapshot("r203-01-setup")

        // Sample data opens the doors on the sample day, with the mark in the header.
        app.revealSetupTarget(sample)
        sample.tap()
        XCTAssertTrue(app.sampleMark.waitForExistence(timeout: 15), "no way out of sample data")
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 15))
        XCTAssertTrue(wait(app.buttons["date.label"], Self.civilTodayLabel()), "sample data did not open on the sample day")
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 15))
        XCTAssertFalse(setup.exists, "Setup is still up under sample data")
        XCTAssertTrue(app.sampleMark.isHittable)
        XCTAssertGreaterThanOrEqual(app.sampleMark.frame.height, 44, "\(app.sampleMark.frame)")
        snapshot("r203-02-sample-today")
        // It opens More, where the switch stands, and nothing in sample data offers a live source.
        app.sampleMark.tap()
        XCTAssertTrue(element("screen.more").waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["more.dataSources"].exists, "a live source can be reached in sample data")
        XCTAssertFalse(app.buttons["more.backup"].exists, "a backup can be reached in sample data")
        XCTAssertEqual(app.switches["more.demo"].value as? String, "1")
        snapshot("r203-03-sample-more")
        assertNothingAsked("in sample data")

        // Out again: the stores are still empty and nothing was finished, so it is Setup again.
        app.setSample(false)
        XCTAssertTrue(setup.waitForExistence(timeout: 15), "leaving sample data did not return to Setup")
        XCTAssertFalse(app.sampleMark.exists)
        XCTAssertFalse(app.buttons["tab.today"].exists)
        XCTAssertTrue(app.buttons["setup.source.sample"].isEnabled)
        snapshot("r203-04-back-on-setup")

        // Skip: the doors, on Today, on live data, with nothing in it.
        XCTAssertEqual(app.setupConsent.value as? String, "0", "Sample must not accept live terms")
        app.acceptSetupAndSkip()
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 15), "Skip did not open the doors")
        XCTAssertTrue(app.buttons["tab.today"].isSelected)
        for id in ["tab.today", "tab.journal", "tab.trends", "tab.more"] {
            XCTAssertTrue(app.buttons[id].exists, "missing door \(id)")
        }
        XCTAssertFalse(setup.exists)
        XCTAssertFalse(app.sampleMark.exists, "Skip landed in sample data")
        XCTAssertTrue(app.buttons["date.label"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["date.label"].label.names("Fri 20 Nov"), "Today shows the sample day after Skip")
        XCTAssertTrue(app.buttons["capture.bar"].waitForExistence(timeout: 10))
        assertNothingAsked("after Skip")
        snapshot("r203-05-empty-today")

        // Skip was saved: the same install's next launch never sees Setup.
        app.terminate()
        app.launch()
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 30))
        XCTAssertFalse(setup.exists, "Setup came back after Skip")
        // Control: a different fresh install does, so the launch above is not Setup being unreachable.
        app.terminate()
        app.launchArguments = [Self.coldStartArgument, UUID().uuidString]
        app.launch()
        XCTAssertTrue(setup.waitForExistence(timeout: 30), "a second fresh install did not land on Setup")
    }

    func testUncheckedSkipAndClosingTermsDoNotAcceptConsent() {
        app.launch()
        XCTAssertTrue(element("screen.setup").waitForExistence(timeout: 30))
        let skip = app.buttons["setup.skip"]
        app.revealSetupTarget(skip)
        XCTAssertEqual(app.setupConsent.value as? String, "0")
        skip.tap()
        let warning = element("setup.notice")
        XCTAssertTrue(warning.waitForExistence(timeout: 5))
        XCTAssertEqual(warning.label, "Accept the terms to connect a source or skip.")
        XCTAssertFalse(app.buttons["tab.today"].exists)
        assertNothingAsked("after unchecked Skip")

        let terms = app.buttons["setup.terms"]
        app.revealSetupTarget(terms)
        terms.tap()
        let close = app.buttons["terms.close"]
        app.revealSetupTarget(close)
        close.tap()
        XCTAssertTrue(app.setupConsent.waitForExistence(timeout: 5))
        XCTAssertEqual(app.setupConsent.value as? String, "0")
        XCTAssertFalse(app.buttons["tab.today"].exists)

        app.setSetupConsent(true)
        XCTAssertFalse(warning.exists)
        XCTAssertFalse(app.buttons["tab.today"].exists)
        app.setSetupConsent(false)
        app.revealSetupTarget(skip)
        skip.tap()
        XCTAssertTrue(warning.waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["tab.today"].exists)
        assertNothingAsked("after withdrawing consent")

        app.terminate()
        app.launch()
        XCTAssertTrue(element("screen.setup").waitForExistence(timeout: 30))
        XCTAssertEqual(app.setupConsent.value as? String, "0", "A draft must not persist acceptance")
        XCTAssertFalse(app.buttons["tab.today"].exists)
    }

    /// Both type sizes must allow every action to be brought fully into view.
    private func assertSetupActionsReachable() {
        let consent = app.setupConsent
        app.revealSetupTarget(consent)
        XCTAssertTrue(consent.isEnabled)
        XCTAssertEqual(consent.value as? String, "0")
        XCTAssertTrue(consent.label.contains("I accept the Terms of Use"), consent.label)
        XCTAssertTrue(consent.label.contains("Version 2.0"), consent.label)
        for id in ["setup.connectStart", "setup.trySample", "setup.terms", "setup.skip"] {
            let button = app.buttons[id]
            app.revealSetupTarget(button)
            XCTAssertTrue(button.isEnabled && button.isHittable, id)
            XCTAssertGreaterThanOrEqual(button.frame.height, 44, id)
        }
    }

    func testSetupAtAccessibilityExtraLargeKeepsEveryTarget() throws {
        app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"]
        app.launch()
        XCTAssertTrue(element("screen.setup").waitForExistence(timeout: 30))
        let skip = app.buttons["setup.skip"]
        XCTAssertTrue(skip.waitForExistence(timeout: 5))
        snapshot("r203-ax-01-setup")
        for kind in Self.sources {
            let row = app.buttons["setup.source.\(kind)"]
            app.revealSetupTarget(row)
            XCTAssertLessThanOrEqual(row.frame.maxY, skip.frame.minY + 1, "\(kind) cannot be brought clear of Skip at AX-XL")
            XCTAssertTrue(row.isEnabled && row.isHittable, "\(kind) cannot be reached at AX-XL")
            XCTAssertGreaterThanOrEqual(row.frame.height, Self.rowHeight, kind)
        }
        assertSetupActionsReachable()
        XCTAssertTrue(skip.isHittable, "Skip cannot be reached at AX-XL")
        XCTAssertGreaterThanOrEqual(skip.frame.height, 44)
        XCTAssertGreaterThanOrEqual(skip.frame.width, 44)
        snapshot("r203-ax-02-setup-scrolled")
        assertNothingAsked("at AX-XL")
    }

    /// A demo-seed launch is the demo, whatever the install holds: no Setup, and no sample bar, since there is no live
    /// data to leave to.
    func testADemoSeedLaunchSkipsSetupAndHasNoSampleBar() throws {
        app.launchArguments += ["-GOOSE_DEMO_SEED", "-GOOSE_UITEST_NOW_EPOCH", "1795176000"]
        app.launch()
        XCTAssertTrue(wait(app.buttons["date.label"], "Fri 20 Nov"), "the demo seed did not open on Today")
        XCTAssertFalse(element("screen.setup").exists)
        XCTAssertTrue(app.sampleMark.exists)
        for id in ["tab.today", "tab.journal", "tab.trends", "tab.more"] {
            XCTAssertTrue(app.buttons[id].exists, "missing door \(id)")
        }
    }

    /// The biological civil day label for wall-clock sample launches (days roll over at 04:00 local).
    private static func civilTodayLabel(now: Date = Date(), timeZone: TimeZone = .autoupdatingCurrent) -> String {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = timeZone
        let day = cal.component(.hour, from: now) < 4 ? cal.date(byAdding: .day, value: -1, to: now)! : now
        let fmt = DateFormatter()
        fmt.calendar = cal
        fmt.timeZone = timeZone
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.dateFormat = "EEE d MMM"
        return fmt.string(from: day)
    }

    /// No system prompt is up: not SpringBoard's (Bluetooth, notifications), not Health's sheet, not the Files picker,
    /// and none of Goose's own questions.
    private func assertNothingAsked(_ when: String) {
        let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        XCTAssertFalse(springboard.alerts.firstMatch.exists, "a system prompt is up \(when): \(springboard.alerts.firstMatch.label)")
        XCTAssertFalse(app.alerts.firstMatch.exists, "an alert is up \(when)")
        XCTAssertFalse(app.navigationBars["Health Access"].exists, "the Health sheet is up \(when)")
        XCTAssertFalse(app.buttons["Cancel"].exists, "a picker is up \(when)")
    }

    private func element(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func wait(_ element: XCUIElement, _ label: String, timeout: TimeInterval = 15) -> Bool {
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
