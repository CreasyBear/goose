import XCTest

/// On the demo seed (today pinned to Fri 20 Nov 2026): the four-door shell's one history. Pushed pages hide the
/// dock and the capture bar, back pops to the page it came from, a root has no back-to-Today chrome (the dock is the way
/// out), the capture bar sits on all four root doors (Today, Journal, Trends, More) and disappears under pushed pages
/// and modals, and the selected day rides along. Screenshots are attached at each stop.
@MainActor
final class GooseBackHistoryUITests: XCTestCase {
    private var app: XCUIApplication!
    private var today: GooseTodayPage { GooseTodayPage(app: app) }

    override func setUp() async throws {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = ["-GOOSE_DEMO_SEED", "-GOOSE_UITEST_NOW_EPOCH", "1795176000"]
    }

    /// Launches and waits until Today has read the demo day: the stepper names the pinned day and the vitals are drawn.
    private func launchSettled(_ extra: [String] = []) {
        app.launchArguments += extra
        app.launch()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30), "the app never reached the foreground")
        XCTAssertTrue(wait(app.buttons["date.label"], "Fri 20 Nov"), "Today never settled on the demo day")
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 10), "Today's vitals never drew")
    }

    func testJournalCompoundBackReturnsToJournalAndTheDayRidesAlong() throws {
        launchSettled()
        let label = app.buttons["date.label"]
        let doorIds = ["tab.today", "tab.journal", "tab.trends", "tab.more"]
        let doorLabels = ["Today", "Journal", "Trends", "More"]
        for (index, pair) in zip(doorIds, doorLabels).enumerated() {
            let btn = app.buttons[pair.0]
            XCTAssertTrue(btn.exists, "door \(index) (\(pair.0)) missing")
            XCTAssertEqual(btn.label, pair.1, "door \(index)")
        }
        XCTAssertFalse(backToToday.exists, "a root has no back-to-Today chrome")
        XCTAssertFalse(todayPill.exists, "the Today pill shows on today")
        assertCaptureBar(shown: true, "Today's root")
        app.buttons["date.prev"].tap()
        XCTAssertTrue(wait(label, "Thu 19 Nov"))
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 10))
        XCTAssertTrue(dockShown)
        XCTAssertTrue(todayPill.waitForExistence(timeout: 5), "a past day shows the Today pill")
        let loggingOn = try XCTUnwrap(captureBar.value as? String)
        XCTAssertTrue(loggingOn.hasPrefix("On ") && loggingOn.contains("19") && loggingOn.contains("2026"), "the bar does not name its day: \(loggingOn)")
        let todayStepperY = label.frame.minY
        snapshot("j2-01-today-yesterday")

        // Trends has its date at the top too, with the capture FAB and no back chrome.
        tab("Trends")
        XCTAssertTrue(element("trends.chart").waitForExistence(timeout: 10))
        XCTAssertTrue(wait(app.buttons["date.label"], "Thu 19 Nov"))
        // Trends gets Today's header when it is rebuilt. Until then its date bar stands higher.
        XCTAssertLessThanOrEqual(app.buttons["date.label"].frame.minY, todayStepperY + 1, "Trends' date stands lower than Today's")
        XCTAssertFalse(backToToday.exists)
        assertCaptureBar(shown: true, "Trends")
        snapshot("j2-01b-trends-root")

        // Journal opens on Doses, on Today's day, under the same date bar, with the capture bar.
        tab("Journal")
        let first = app.buttons["doses.firstCompound"]
        XCTAssertTrue(first.waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["journal.segment.doses"].isSelected)
        XCTAssertTrue(wait(app.buttons["date.label"], "Thu 19 Nov"), "Journal did not start on Today's day")
        XCTAssertLessThanOrEqual(app.buttons["date.label"].frame.minY, todayStepperY + 1, "Journal's date stands lower than Today's")
        XCTAssertFalse(backToToday.exists)
        XCTAssertTrue(dockShown)
        assertCaptureBar(shown: true, "Journal's root")
        snapshot("j2-02-journal-doses-root")

        for _ in 0..<5 where !first.isHittable { app.swipeUp() }
        XCTAssertTrue(first.isHittable)
        first.tap()
        XCTAssertTrue(element("screen.doseDetail").waitForExistence(timeout: 10))
        snapshot("j2-03-dose-detail-no-dock")
        XCTAssertTrue(waitDock(shown: false), "the dock is over a pushed page")
        assertCaptureBar(shown: false, "a pushed page")

        systemBack()
        XCTAssertTrue(first.waitForExistence(timeout: 5))
        XCTAssertTrue(waitDock(shown: true))
        assertCaptureBar(shown: true, "Journal's root after a pop")
        tab("Today")
        XCTAssertTrue(wait(label, "Thu 19 Nov"), "the day changed on the way back: \(label.label)")
        XCTAssertTrue(today.recovery.exists)
        XCTAssertTrue(app.buttons["tab.today"].isSelected)
        // The Today pill returns this bar to today; it never changes the door.
        todayPill.tap()
        XCTAssertTrue(wait(label, "Fri 20 Nov"))
        XCTAssertTrue(app.buttons["tab.today"].isSelected)
        XCTAssertFalse(todayPill.exists)
        snapshot("j2-04-back-on-today")
    }

    func testEdgeSwipePopsTheSwitchIsStickyAndMoresChildrenPushAndPop() throws {
        launchSettled()

        tab("Journal")
        let first = app.buttons["doses.firstCompound"]
        XCTAssertTrue(first.waitForExistence(timeout: 10))
        for _ in 0..<5 where !first.isHittable { app.swipeUp() }
        first.tap()
        let detail = element("screen.doseDetail")
        XCTAssertTrue(detail.waitForExistence(timeout: 10))
        XCTAssertTrue(waitDock(shown: false))
        // A slow partial edge drag that is let go short of half way is cancelled: the dose page stays, still dockless.
        edgeDrag(to: 0.3, velocity: .slow, hold: 0.3)
        XCTAssertTrue(detail.waitForExistence(timeout: 5), "a cancelled edge drag popped the dose page")
        XCTAssertFalse(first.isHittable)
        XCTAssertTrue(waitDock(shown: false), "a cancelled edge drag brought the dock back")
        assertCaptureBar(shown: false, "a cancelled edge drag")
        // The system edge swipe, from the screen edge to the far side, pops it.
        edgeDrag(to: 0.9, velocity: .default, hold: 0)
        XCTAssertTrue(first.waitForExistence(timeout: 5), "the edge swipe did not pop the dose page")
        XCTAssertTrue(waitDock(shown: true))
        XCTAssertTrue(app.buttons["tab.journal"].isSelected)
        assertCaptureBar(shown: true, "Journal after a completed drag")

        // The capture bar opens one sheet, on the dose side over Doses; Cancel dismisses only the sheet.
        captureBar.tap()
        let cancel = app.buttons["Cancel"]
        XCTAssertTrue(cancel.waitForExistence(timeout: 5))
        XCTAssertFalse(captureBar.isHittable, "the bar is reachable behind its own sheet")
        cancel.tap()
        XCTAssertTrue(first.waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["tab.journal"].isSelected)
        assertCaptureBar(shown: true, "after the sheet")

        // Doses | Food: the switch changes the page under one header; the door, the dock and the bar stay.
        let stepperY = app.buttons["date.label"].frame.minY
        app.buttons["date.prev"].tap()
        XCTAssertTrue(wait(app.buttons["date.label"], "Thu 19 Nov"))
        app.buttons["journal.segment.food"].tap()
        XCTAssertTrue(element("food.totals").waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["journal.segment.food"].isSelected)
        XCTAssertTrue(app.buttons["date.label"].label.names("Thu 19 Nov"), "the switch lost Journal's day")
        XCTAssertEqual(app.buttons["date.label"].frame.minY, stepperY, accuracy: 1, "the header moved with the switch")
        XCTAssertTrue(app.buttons["tab.journal"].isSelected)
        assertCaptureBar(shown: true, "Journal on Food")
        snapshot("j2-05-journal-food-yesterday")
        // Leaving and returning: the segment is still Food, and v0.3 keeps the shared selected day across tabs.
        tab("Trends")
        XCTAssertTrue(element("trends.chart").waitForExistence(timeout: 10))
        tab("Journal")
        XCTAssertTrue(element("food.totals").waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["journal.segment.food"].isSelected, "the segment did not survive leaving Journal")
        XCTAssertTrue(wait(app.buttons["date.label"], "Thu 19 Nov"), "Journal lost the shared day across tabs")

        // More: capture FAB present on root; the safety page and the licences are one push down, dockless, and pop back to More.
        tab("More")
        XCTAssertTrue(element("screen.more").waitForExistence(timeout: 10))
        XCTAssertFalse(backToToday.exists)
        assertCaptureBar(shown: true, "More")
        XCTAssertFalse(app.switches["more.gate.historyAck"].exists, "a strap write opt-in is on More's top level")
        XCTAssertFalse(app.buttons["LICENSE"].exists, "a licence file is on More's top level")
        // This launch shows sample data, so nothing on More may reach the real strap.
        XCTAssertFalse(app.buttons["more.dataSources"].exists, "a live source can be reached in sample data")
        snapshot("j2-06a-more-root")
        app.buttons["more.strap"].tap()
        XCTAssertTrue(element("screen.strapHubAndDevices").waitForExistence(timeout: 5))
        // The page shows the sample person's strap. Nothing on it reaches the real one.
        for id in ["strap.disconnect", "strap.connect", "strap.forget"] {
            XCTAssertFalse(app.buttons[id].exists && app.buttons[id].isEnabled, "\(id) can be tapped in sample data")
        }
        XCTAssertTrue(waitDock(shown: false), "the dock is over the Strap page")
        snapshot("j2-06-strap")
        systemBack()
        XCTAssertTrue(waitDock(shown: true))

        for (row, screen) in [("more.settings", "screen.dayReviewAndSettings"), ("more.profile", "screen.profile")] {
            let entry = app.buttons[row]
            for _ in 0..<12 where !entry.isHittable { app.swipeUp() }
            XCTAssertTrue(entry.isHittable, row)
            entry.tap()
            XCTAssertTrue(element(screen).waitForExistence(timeout: 5), screen)
            XCTAssertTrue(waitDock(shown: false))
            assertCaptureBar(shown: false, screen)
            systemBack()
            XCTAssertTrue(element("screen.more").waitForExistence(timeout: 5))
            XCTAssertTrue(waitDock(shown: true))
            XCTAssertTrue(app.buttons["tab.more"].isSelected)
            assertCaptureBar(shown: true, "More after " + screen)
        }

        let about = app.buttons["more.about"]
        for _ in 0..<12 where !about.isHittable { app.swipeUp() }
        snapshot("j2-06c-more-bottom")
        about.tap()
        let licence = app.buttons["LICENSE"]
        XCTAssertTrue(licence.waitForExistence(timeout: 5))
        XCTAssertTrue(waitDock(shown: false))
        snapshot("j2-06d-about-licences")
        licence.tap()
        XCTAssertTrue(element("screen.licence").waitForExistence(timeout: 5))
        XCTAssertTrue(waitDock(shown: false), "the dock is over the licence page")
        snapshot("j2-07-licence-no-dock")
        app.buttons["header.back"].tap()
        XCTAssertTrue(licence.waitForExistence(timeout: 5), "back from a licence did not return to About")
        app.buttons["header.back"].tap()
        XCTAssertTrue(about.waitForExistence(timeout: 5))
        XCTAssertTrue(waitDock(shown: true))
        XCTAssertTrue(app.buttons["tab.more"].isSelected)
        tab("Journal")
        XCTAssertTrue(element("food.totals").waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["journal.segment.food"].isSelected)
        XCTAssertTrue(wait(app.buttons["date.label"], "Thu 19 Nov"))
    }

    /// At the largest type Goose allows (AX-XL) every root still has its dock and no back chrome, and the date bar's
    /// controls stay full targets that do not overlap, with the Today pill reachable on a past day.
    func testRootsAtAccessibilityExtraLarge() throws {
        launchSettled(["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"])
        snapshot("j2-ax-01-today")
        app.buttons["date.prev"].tap()
        XCTAssertTrue(wait(app.buttons["date.label"], "Thu 19 Nov"))
        for (door, root) in [("Today", "today.dial"), ("Journal", "doses.firstCompound"), ("Trends", "trends.chart"),
                             ("More", "screen.more")] {
            tab(door)
            XCTAssertTrue(element(root).waitForExistence(timeout: 10), door)
            XCTAssertFalse(backToToday.exists, door)
            XCTAssertTrue(dockShown, door)
            if door != "More" {
                let stepper = app.buttons["date.label"].frame, pill = todayPill
                XCTAssertTrue(pill.waitForExistence(timeout: 5), door)
                XCTAssertTrue(pill.isHittable, door)
                XCTAssertGreaterThanOrEqual(pill.frame.height, 44, "\(door) \(pill.frame)")
                XCTAssertGreaterThanOrEqual(pill.frame.width, 44, "\(door) \(pill.frame)")
                XCTAssertFalse(stepper.intersects(pill.frame), "\(door): the date overlaps the Today pill: \(stepper)")
                XCTAssertFalse(stepper.intersects(today.strap.frame), "\(door): the date overlaps the strap pill")
                for id in ["date.prev", "date.next"] {
                    XCTAssertGreaterThanOrEqual(app.buttons[id].frame.height, 44, "\(door) \(id)")
                }
            }
            snapshot("j2-ax-\(door.lowercased())-root")
        }
    }

    /// The iOS 17-to-25 host (a bottom safe-area inset on the capture root), forced on by launch argument so it runs on
    /// this simulator too: the same rules as the native accessory, the bar sits just above the dock, and the dock never
    /// moves when the bar comes and goes.
    func testTheSafeAreaInsetHostFollowsTheSameRules() throws {
        launchSettled(["-GOOSE_CAPTURE_INSET"])
        let dock = dockFrame
        assertCaptureBar(shown: true, "Today's root (inset host)")
        XCTAssertLessThanOrEqual(dock.minY - captureBar.frame.maxY, 16, "the bar floats away from the dock: \(captureBar.frame) \(dock)")
        snapshot("j2-inset-01-today")
        tab("Trends")
        XCTAssertTrue(element("trends.chart").waitForExistence(timeout: 10))
        assertCaptureBar(shown: true, "Trends (inset host)")
        let trendsDock = dockFrame
        XCTAssertEqual(trendsDock.minY, dock.minY, accuracy: 0.5, "the dock moved vertically when switching tabs")
        XCTAssertEqual(trendsDock.height, dock.height, accuracy: 0.5, "the dock height changed when switching tabs")
        snapshot("j2-inset-02-trends")
        tab("Journal")
        let first = app.buttons["doses.firstCompound"]
        XCTAssertTrue(first.waitForExistence(timeout: 10))
        assertCaptureBar(shown: true, "Journal's root (inset host)")
        XCTAssertEqual(dockFrame, dock, "the dock moved on Journal")
        snapshot("j2-inset-03-journal")
        for _ in 0..<5 where !first.isHittable { app.swipeUp() }
        first.tap()
        XCTAssertTrue(element("screen.doseDetail").waitForExistence(timeout: 10))
        assertCaptureBar(shown: false, "a pushed page (inset host)")
        systemBack()
        XCTAssertTrue(first.waitForExistence(timeout: 5))
        captureBar.tap()
        XCTAssertTrue(app.buttons["Cancel"].waitForExistence(timeout: 5))
        app.buttons["Cancel"].tap()
        assertCaptureBar(shown: true, "after the sheet (inset host)")
        tab("More")
        XCTAssertTrue(element("screen.more").waitForExistence(timeout: 10))
        assertCaptureBar(shown: true, "More (inset host)")
    }

    /// Mega-closeout #17, on the host this system uses (the native accessory on iOS 26.1 and later).
    func testTheCalendarSheetTakesTheCaptureBarDownOnThisSystemsHost() throws {
        launchSettled()
        try assertTheCalendarTakesTheCaptureBarDown()
    }

    /// The same on the safe-area inset host, forced on by launch argument.
    func testTheCalendarSheetTakesTheCaptureBarDownOnTheInsetHost() throws {
        launchSettled(["-GOOSE_CAPTURE_INSET"])
        try assertTheCalendarTakesTheCaptureBarDown()
    }

    /// The date bar's calendar is a shell sheet like the capture sheet: while it is up the capture bar is gone from the
    /// tree (no trigger to reach, no height held), and every way out (Done, a swipe down, Today, a pick) brings back
    /// exactly one bar with the dock where it was.
    private func assertTheCalendarTakesTheCaptureBarDown() throws {
        let label = app.buttons["date.label"], picker = element("screen.calendar")
        let dock = dockFrame
        func open(_ place: String) {
            label.tap()
            XCTAssertTrue(picker.waitForExistence(timeout: 5), "\(place): a tap on the date did not open the calendar")
            assertCaptureBar(shown: false, "\(place) under the calendar")
        }
        func closed(_ place: String, bar: Bool) {
            let gone = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: picker)
            XCTAssertEqual(XCTWaiter.wait(for: [gone], timeout: 5), .completed, "\(place): the calendar stayed open")
            assertCaptureBar(shown: bar, "\(place) after the calendar")
            let currentDock = dockFrame
            if bar {
                XCTAssertEqual(currentDock, dock, "\(place): the dock moved")
            } else {
                XCTAssertEqual(currentDock.minY, dock.minY, accuracy: 0.5, "\(place): the dock moved vertically")
                XCTAssertEqual(currentDock.height, dock.height, accuracy: 0.5, "\(place): the dock height changed")
            }
        }

        assertCaptureBar(shown: true, "Today's root")
        open("Today, Done")
        snapshot("j2-cal-01-today-open")
        picker.buttons["sheet.close"].tap()
        closed("Today, Done", bar: true)

        open("Today, swipe")
        let grabber = app.buttons["Sheet Grabber"]
        let from = grabber.exists ? grabber.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            : picker.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: -0.12))
        from.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.99)),
                   withVelocity: .fast, thenHoldForDuration: 0)
        closed("Today, swipe", bar: true)
        XCTAssertTrue(label.label.names("Fri 20 Nov"), "a swipe away changed the day")

        app.buttons["date.prev"].tap()
        XCTAssertTrue(wait(label, "Thu 19 Nov"))
        open("Today, Today action")
        picker.buttons["Go to today"].tap()
        closed("Today, Today action", bar: true)
        XCTAssertTrue(wait(label, "Fri 20 Nov"))

        // Journal's calendar steps Journal's own day; a pick closes it and the bar names the picked day.
        tab("Journal")
        XCTAssertTrue(app.buttons["doses.firstCompound"].waitForExistence(timeout: 10))
        open("Journal, pick")
        let seventeenth = picker.buttons.matching(NSPredicate(format: "label CONTAINS '17' AND label CONTAINS 'November'")).firstMatch
        XCTAssertTrue(seventeenth.waitForExistence(timeout: 5), "the calendar does not show 17 November")
        seventeenth.tap()
        closed("Journal, pick", bar: true)
        XCTAssertTrue(wait(label, "Tue 17 Nov"), "the pick did not land: \(label.label)")
        let loggingOn = try XCTUnwrap(captureBar.value as? String)
        XCTAssertTrue(loggingOn.contains("17"), "the bar does not log on the picked day: \(loggingOn)")
        snapshot("j2-cal-02-journal-picked")

        // Trends has the same calendar and capture FAB before and after (hidden while the modal is up).
        tab("Trends")
        XCTAssertTrue(element("trends.chart").waitForExistence(timeout: 10))
        assertCaptureBar(shown: true, "Trends")
        open("Trends, Done")
        picker.buttons["sheet.close"].tap()
        closed("Trends, Done", bar: true)
    }

    /// The deleted back-to-Today button's identifier: nothing may carry it.
    private var backToToday: XCUIElement { app.buttons["nav.backToToday"] }
    private var todayPill: XCUIElement { app.buttons["date.today"] }
    private var captureBar: XCUIElement { app.buttons["capture.bar"] }

    /// The bar is a real, reachable target of at least 44 pt where it belongs, and absent everywhere else.
    private func assertCaptureBar(shown: Bool, _ place: String) {
        guard shown else {
            // Gone from the tree, not merely covered: nothing is left to focus and no height is held for it.
            let deadline = Date().addingTimeInterval(3)
            while captureBar.exists, Date() < deadline { RunLoop.current.run(until: Date().addingTimeInterval(0.1)) }
            XCTAssertFalse(captureBar.exists, "the capture bar is on \(place)")
            return
        }
        XCTAssertTrue(captureBar.waitForExistence(timeout: 5), "no capture bar on \(place)")
        XCTAssertTrue(captureBar.isHittable, place)
        let action: String
        if app.buttons["tab.journal"].isSelected {
            action = app.buttons["journal.segment.food"].isSelected ? "Log meal" : "Log dose"
        } else {
            action = "Log dose, meal or activity"
        }
        let day = captureBar.value as? String
        XCTAssertNotNil(day, place)
        if let day, day.hasPrefix("On ") {
            XCTAssertEqual(captureBar.label, action + ", " + String(day.dropFirst(3)), place)
        } else {
            XCTAssertEqual(day, "Today", place)
            XCTAssertEqual(captureBar.label, action, place)
        }
        XCTAssertGreaterThanOrEqual(captureBar.frame.height, 44, "\(place) \(captureBar.frame)")
        let df = dockFrame
        XCTAssertGreaterThanOrEqual(captureBar.frame.minX, df.maxX - 2, "\(place): the capture orb overlaps the dock capsule")
        XCTAssertLessThanOrEqual(abs(captureBar.frame.midY - df.midY), 8, "\(place): the capture orb is not inline with the dock")
        XCTAssertEqual(app.buttons.matching(identifier: "capture.bar").count, 1, "\(place): the bar is drawn twice")
    }

    private var dockFrame: CGRect {
        let frames = ["tab.today", "tab.journal", "tab.trends", "tab.more"]
            .map { app.buttons[$0].frame }
            .filter { !$0.isEmpty }
        guard let first = frames.first else { return .zero }
        return frames.dropFirst().reduce(first) { $0.union($1) }
    }

    private var dockShown: Bool {
        let today = app.buttons["tab.today"]
        return today.exists && today.isHittable
    }

    private func waitDock(shown: Bool) -> Bool {
        let deadline = Date().addingTimeInterval(5)
        repeat {
            if dockShown == shown { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        return false
    }

    /// A drag that starts on the screen's leading edge (the system pop gesture's zone) and ends at `far` of the width.
    private func edgeDrag(to far: CGFloat, velocity: XCUIGestureVelocity, hold: TimeInterval) {
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.005, dy: 0.5))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: far, dy: 0.5))
        start.press(forDuration: 0.05, thenDragTo: end, withVelocity: velocity, thenHoldForDuration: hold)
    }

    /// Pushed Design B pages supply their own back action. Native pages use the system chevron.
    private func systemBack() {
        let header = app.buttons["header.back"]
        let back = header.exists ? header : app.navigationBars.buttons.element(boundBy: 0)
        XCTAssertTrue(back.waitForExistence(timeout: 5))
        XCTAssertTrue(back.isHittable)
        back.tap()
    }

    private func wait(_ element: XCUIElement, _ text: String) -> Bool {
        let deadline = Date().addingTimeInterval(10)
        repeat {
            if element.exists, element.label.names(text) { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        return false
    }

    private func tab(_ title: String) {
        let button = app.buttons["tab.\(title.lowercased())"]
        XCTAssertTrue(button.waitForExistence(timeout: 10), title)
        button.tap()
    }

    private func element(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func snapshot(_ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }
}
