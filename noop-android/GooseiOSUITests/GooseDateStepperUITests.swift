import XCTest

private struct TodayVitalSpec: Sendable {
    let id: String
    let name: String

    static let all: [TodayVitalSpec] = [
        TodayVitalSpec(id: "sleep", name: "Sleep"),
        TodayVitalSpec(id: "strain", name: "Strain"),
        TodayVitalSpec(id: "hrv", name: "HRV"),
        TodayVitalSpec(id: "caffeineAtBed", name: "Caffeine at bed"),
    ]
}

private struct TodayVitalEntry: Equatable, Sendable {
    let name: String
    let label: String
}

private struct TodayVitalSample: Equatable, CustomStringConvertible, Sendable {
    let entries: [TodayVitalEntry]

    var labels: [String] { entries.map(\.label) }

    var isPresentAndNamed: Bool {
        entries.count == TodayVitalSpec.all.count
            && zip(entries, TodayVitalSpec.all).allSatisfy { entry, spec in
                !entry.label.isEmpty && entry.label.hasPrefix("\(spec.name), ")
            }
    }

    /// Rejects pre-scoring and mid-refresh placeholders (`Loading`, `Being worked out`, `Not loaded`) while allowing
    /// legitimate missing states such as `Not logged`.
    var isSettledComplete: Bool {
        isPresentAndNamed && entries.allSatisfy { entry in
            !entry.label.localizedCaseInsensitiveContains("loading")
                && !entry.label.localizedCaseInsensitiveContains("being worked out")
                && !entry.label.localizedCaseInsensitiveContains("not loaded")
        }
    }

    var description: String {
        "[" + entries.map { "\($0.name): \"\($0.label)\"" }.joined(separator: ", ") + "]"
    }
}

/// The date stepper on the demo seed (today pinned to Fri 20 Nov 2026): step back a day on Today, see that day's numbers,
/// carry the day to Trends and Journal, and come back to today by the header's Today or its calendar. Screenshots
/// are attached at each stop for review.
@MainActor
final class GooseDateStepperUITests: XCTestCase {
    private var app: XCUIApplication!
    private var today: GooseTodayPage { GooseTodayPage(app: app) }

    override func setUp() async throws {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = ["-GOOSE_DEMO_SEED", "-GOOSE_UITEST_NOW_EPOCH", "1795176000"]
        app.launch()
    }

    func testStepBackADayCarryItToTrendsAndReturnToToday() throws {
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30), "the app never reached the foreground")
        let label = app.buttons["date.label"], prev = app.buttons["date.prev"], next = app.buttons["date.next"]
        let todayPill = app.buttons["date.today"]
        let vitals = today.recovery
        XCTAssertTrue(vitals.waitForExistence(timeout: 15))
        XCTAssertTrue(wait(label, "Fri 20 Nov"), "Today never settled on Fri 20 Nov (actual: \(selectedDayText(label)))")
        XCTAssertTrue(label.label.names("Fri 20 Nov"))
        XCTAssertFalse(next.isEnabled)
        // The title says which day it is, and the line under it the date.
        XCTAssertEqual(today.title.label, "Today")
        let bar = app.buttons["capture.bar"]
        XCTAssertTrue(bar.waitForExistence(timeout: 5))
        XCTAssertEqual(bar.value as? String, "Today", "the capture bar does not say it logs on today")
        XCTAssertFalse(todayPill.exists, "the Today pill shows while today is selected")
        XCTAssertTrue(today.strap.exists, "the strap chip is missing from the header")
        let todayVitals = waitForSettledTodayBaseline(dayLabel: label)
        XCTAssertEqual(todayVitals.labels.filter { !$0.isEmpty }.count, 4)
        snapshot("j1-01-today")

        prev.tap()
        XCTAssertTrue(wait(label, "Thu 19 Nov"))
        XCTAssertEqual(today.title.label, "Yesterday")
        XCTAssertTrue(next.isEnabled)
        XCTAssertTrue(vitals.waitForExistence(timeout: 10))
        assertVitalsSettle(
            timeout: 10,
            dayLabel: label,
            expectedDescription: "complete 4-vital Yesterday sample distinct from Today baseline \(todayVitals)"
        ) { sample in
            sample.isSettledComplete && sample != todayVitals
        }
        snapshot("j1-02-yesterday")

        // A past day shows the Today pill in the date bar; it returns this bar to today.
        XCTAssertTrue(todayPill.waitForExistence(timeout: 5))
        XCTAssertGreaterThanOrEqual(todayPill.frame.height, 44)
        todayPill.tap()
        XCTAssertTrue(wait(label, "Fri 20 Nov"))
        XCTAssertFalse(next.isEnabled)
        XCTAssertFalse(todayPill.exists)
        assertVitalsSettle(
            timeout: 10,
            dayLabel: label,
            expectedDescription: "exact Today 4-vital equality with settled baseline \(todayVitals)"
        ) { sample in
            sample == todayVitals
        }

        prev.tap()
        XCTAssertTrue(wait(label, "Thu 19 Nov"))
        // A tap on the date opens the calendar; "Go to today" jumps back and closes it.
        label.tap()
        XCTAssertTrue(element("screen.calendar").waitForExistence(timeout: 5), "a tap on the date did not open the calendar")
        XCTAssertTrue(label.label.names("Thu 19 Nov"), "opening the calendar changed the day")
        snapshot("j1-02b-calendar")
        element("screen.calendar").buttons["Go to today"].tap()
        XCTAssertTrue(wait(label, "Fri 20 Nov"))
        let closed = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: element("screen.calendar"))
        XCTAssertEqual(XCTWaiter.wait(for: [closed], timeout: 5), .completed, "the calendar stayed open after a pick")
        XCTAssertTrue(waitUntil { prev.exists && prev.isHittable })
        XCTAssertFalse(next.isEnabled, "there is no day after today")

        // Fast taps: the last day chosen is the one that lands.
        prev.tap()
        prev.tap()
        prev.tap()
        XCTAssertTrue(wait(label, "Tue 17 Nov"), "after 3 prev taps got: \(label.label)")
        XCTAssertTrue(vitals.waitForExistence(timeout: 10))
        snapshot("j1-03-three-back")

        tab("Trends")
        XCTAssertTrue(element("trends.chart").waitForExistence(timeout: 10))
        XCTAssertTrue(activeDateLabel()?.label.names("Tue 17 Nov") == true)
        snapshot("j1-04-trends-same-day")

        // Journal's Doses and Food show the selected day under the same date bar and the capture bar names that day in full.
        let calendar = Calendar(identifier: .gregorian)
        let sampleDate = try XCTUnwrap(calendar.date(from: DateComponents(timeZone: .gmt, year: 2026, month: 11, day: 17)))
        let pastTarget = "On \(sampleDate.formatted(Date.FormatStyle(date: .complete, time: .omitted, timeZone: .gmt)))"
        tab("Doses")
        XCTAssertTrue(app.buttons["doses.firstCompound"].waitForExistence(timeout: 10))
        XCTAssertTrue(activeDateLabel()?.label.names("Tue 17 Nov") == true)
        XCTAssertTrue(waitForCaptureTarget(in: app, value: pastTarget), "Capture target: \(bar.value ?? "-")")
        tab("Food")
        XCTAssertTrue(element("food.totals").waitForExistence(timeout: 10))
        XCTAssertTrue(waitForCaptureTarget(in: app, value: pastTarget), "Capture target: \(bar.value ?? "-")")
        XCTAssertTrue(activeDateLabel()?.label.names("Tue 17 Nov") == true)

        tab("Today")
        XCTAssertTrue(wait(label, "Tue 17 Nov"))
        todayPill.tap()
        XCTAssertTrue(wait(label, "Fri 20 Nov"))
        assertVitalsSettle(
            timeout: 10,
            dayLabel: label,
            expectedDescription: "exact Today 4-vital equality with settled baseline \(todayVitals)"
        ) { sample in
            sample == todayVitals
        }
        snapshot("j1-05-back-to-today")

        // Sat 14 Nov has no HRV in the demo journal: the hero says so instead of borrowing a number.
        for _ in 0..<6 { prev.tap() }
        XCTAssertTrue(wait(label, "Sat 14 Nov"))
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 10))
        snapshot("j1-06-day-without-hrv")
    }

    func testTrendsPinDoesNotConsumeTheFirstTapAfterChangingDay() {
        tab("Trends")
        let chart = element("trends.chart"), readout = element("trends.readout")
        let idle = "Trends"
        XCTAssertTrue(chart.waitForExistence(timeout: 10))
        XCTAssertTrue(wait(readout, idle))

        func tapLane() {
            chart.coordinate(withNormalizedOffset: CGVector(dx: 0.45, dy: 0.40)).tap()
        }
        func waitForPin() {
            let pinned = NSPredicate(format: "label != %@", idle)
            let appeared = XCTNSPredicateExpectation(predicate: pinned, object: readout)
            XCTAssertEqual(XCTWaiter.wait(for: [appeared], timeout: 5), .completed)
        }

        tapLane()
        waitForPin()
        tab("Today")
        app.buttons["date.prev"].tap()
        XCTAssertTrue(wait(app.buttons["date.label"], "Thu 19 Nov"))
        tab("Trends")
        XCTAssertTrue(wait(readout, idle))
        tapLane()
        waitForPin()
        tapLane()
        XCTAssertTrue(wait(readout, idle))
    }

    /// Reads all four Today vital rows in one ordered snapshot per poll.
    private func sampleVitals() -> TodayVitalSample {
        TodayVitalSample(entries: TodayVitalSpec.all.map { spec in
            let row = today.row(spec.id)
            return TodayVitalEntry(name: spec.name, label: row.exists ? row.label : "")
        })
    }

    private func isTodayRebuildBannerVisible() -> Bool {
        app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH[c] 'Being worked out'")).firstMatch.exists
    }

    private func selectedDayText(_ dayLabel: XCUIElement) -> String {
        dayLabel.exists ? dayLabel.label : "<missing>"
    }

    /// Waits for `GooseSampleSession`'s deferred initial scoring pass (`GooseSourcesController.requestDirtyScores`) to commit
    /// Today's scored bundle (`Fri 20 Nov`) and hold an identical 4-row sample across consecutive coherent reads.
    private func waitForSettledTodayBaseline(
        dayLabel: XCUIElement,
        timeout: TimeInterval = 15,
        requiredStableReads: Int = 5,
        file: StaticString = #filePath,
        line: UInt = #line
    ) -> TodayVitalSample {
        let started = Date()
        let deadline = started.addingTimeInterval(timeout)
        var candidate: TodayVitalSample?
        var stableReads = 0
        var lastSample = TodayVitalSample(entries: [])
        var lastRebuildVisible = false

        repeat {
            let sample = sampleVitals()
            let rebuildVisible = isTodayRebuildBannerVisible()
            let onToday = dayLabel.exists && dayLabel.label.names("Fri 20 Nov") && today.recovery.exists
            lastSample = sample
            lastRebuildVisible = rebuildVisible

            if onToday && !rebuildVisible && sample.isSettledComplete {
                if sample == candidate {
                    stableReads += 1
                } else {
                    candidate = sample
                    stableReads = 1
                }
                if stableReads >= requiredStableReads {
                    return sample
                }
            } else {
                candidate = nil
                stableReads = 0
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.15))
        } while Date() < deadline

        let elapsed = Date().timeIntervalSince(started)
        XCTFail(
            "Today baseline vitals did not settle within \(String(format: "%.2fs", elapsed)) on selected day \"\(selectedDayText(dayLabel))\"; expected settled complete 4-vital sample on Fri 20 Nov (\(requiredStableReads) consecutive identical reads, rebuildBanner=false), last actual=\(lastSample) (stableReads=\(stableReads)/\(requiredStableReads), rebuildBanner=\(lastRebuildVisible))",
            file: file,
            line: line
        )
        return lastSample
    }

    private func assertVitalsSettle(
        timeout: TimeInterval = 10,
        dayLabel: XCUIElement,
        expectedDescription: String,
        file: StaticString = #filePath,
        line: UInt = #line,
        matching predicate: (TodayVitalSample) -> Bool
    ) {
        let started = Date()
        let deadline = started.addingTimeInterval(timeout)
        var lastSample = TodayVitalSample(entries: [])
        repeat {
            let sample = sampleVitals()
            lastSample = sample
            if predicate(sample) { return }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        let elapsed = Date().timeIntervalSince(started)
        XCTFail(
            "Vitals did not satisfy expectation within \(String(format: "%.2fs", elapsed)) on selected day \"\(selectedDayText(dayLabel))\"; expected \(expectedDescription), last actual=\(lastSample)",
            file: file,
            line: line
        )
    }

    private func activeDateLabel() -> XCUIElement? {
        app.buttons.matching(identifier: "date.label").allElementsBoundByIndex.first { $0.isHittable }
            ?? app.staticTexts.matching(identifier: "date.label").allElementsBoundByIndex.first { $0.isHittable }
    }

    private func wait(_ element: XCUIElement, _ text: String) -> Bool {
        waitUntil { element.exists && element.label.names(text) }
    }

    private func waitUntil(_ predicate: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(10)
        repeat {
            if predicate() { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        return false
    }

    /// A horizontal drag from the label's centre, well past the 56 pt step threshold.
    /// A dock door by its title. `Doses` and `Food` are Journal's two segments: Journal's door, then its switch.
    private func tab(_ title: String) {
        let segment = ["Doses", "Food"].contains(title)
        let doorId = segment ? "tab.journal" : "tab.\(title.lowercased())"
        let button = app.buttons[doorId]
        XCTAssertTrue(button.waitForExistence(timeout: 10), title)
        if !(segment && button.isSelected) { button.tap() }
        guard segment else { return }
        let choice = app.buttons["journal.segment.\(title.lowercased())"]
        XCTAssertTrue(choice.waitForExistence(timeout: 10), title)
        choice.tap()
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
