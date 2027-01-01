import XCTest

/// Follow the same dated route as Journal, including real stack pops from Week's links.
@MainActor
final class GooseFoodWeekUITests: XCTestCase {
    func testAccessibleWeekKeepsDatesAlignedAndSaturdaySelectedAcrossRelatedPages() throws {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5",
                               "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        XCTAssertTrue(GooseTodayPage(app: app).recovery.waitForExistence(timeout: 15))

        func tap(_ button: XCUIElement) {
            if !button.exists || !button.isHittable {
                XCTAssertTrue(revealOnDosesPage(in: app, button, timeout: 0))
            }
            XCTAssertTrue(button.isHittable)
            button.tap()
        }
        func expectText(_ id: String, _ label: String) {
            let match = NSPredicate(format: "identifier == %@ AND label == %@", id, label)
            XCTAssertTrue(app.staticTexts.matching(match).firstMatch.waitForExistence(timeout: 10), label)
        }

        tap(app.buttons["tab.journal"])
        tap(app.buttons["journal.segment.food"])
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 20))
        tap(app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Food week,'")).firstMatch)
        expectText("food.week.range", "Wed 16 Dec – Tue 22 Dec")
        let calendar = app.buttons["food.week.mode.calendar"]
        let previous = app.buttons["Previous week"]
        let next = app.buttons["Next week"]
        tap(calendar)
        expectText("food.week.range", "Mon 21 Dec – Sun 27 Dec")
        XCTAssertFalse(next.isEnabled)
        tap(previous)
        let prior = "Mon 14 Dec – Sun 20 Dec"
        expectText("food.week.range", prior)
        let saturday = app.buttons["food.week.column.2026-12-19"]
        let label = "Sat 19 Dec, Not logged, Estimated burn of 1,693 kcal"
        let loaded = NSPredicate(format: "identifier == %@ AND label == %@", "food.week.column.2026-12-19", label)
        XCTAssertTrue(app.buttons.matching(loaded).firstMatch.waitForExistence(timeout: 15))
        continueAfterFailure = true
        // The title can draw beyond a compressed button even when the hit areas do not intersect.
        XCTAssertGreaterThan(calendar.frame.width, app.buttons["food.week.mode.rolling"].frame.width)
        for arrow in [previous, next] {
            XCTAssertTrue(arrow.isHittable)
            XCTAssertFalse(calendar.frame.intersects(arrow.frame))
            XCTAssertGreaterThanOrEqual(arrow.frame.minY, calendar.frame.maxY)
        }

        let axisHeight = app.staticTexts["kcal"].firstMatch.frame.height
        let plot = app.scrollViews["food.week.plot"].firstMatch
        if plot.exists { XCTAssertTrue(revealOnDosesPage(in: app, plot, timeout: 0)) }
        let first = app.buttons["food.week.column.2026-12-14"]
        let baseline = first.frame.minY
        var lastEdge: CGFloat?
        for (index, weekday) in ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"].enumerated() {
            let date = String(14 + index)
            let column = app.buttons["food.week.column.2026-12-\(date)"]
            let snapshot = try column.snapshot()
            XCTAssertTrue(column.isEnabled)
            XCTAssertTrue(column.label.hasPrefix("\(weekday) \(date) Dec, "))
            XCTAssertEqual(snapshot.frame.minY, baseline, accuracy: 1, weekday)
            if let lastEdge { XCTAssertGreaterThanOrEqual(snapshot.frame.minX, lastEdge - 1) }
            lastEdge = snapshot.frame.maxX
            for text in [weekday, date] {
                let frame = try XCTUnwrap(snapshot.children.first { $0.label == text }?.frame, text)
                XCTAssertEqual(frame.height, axisHeight, accuracy: 1, text)
                XCTAssertEqual(frame.midX, snapshot.frame.midX, accuracy: 1, text)
                XCTAssertTrue(snapshot.frame.insetBy(dx: -1, dy: -1).contains(frame), text)
            }
        }
        let legend = ["Eaten", "Burned, est.", "0 of 7 days logged"].map { app.staticTexts[$0].firstMatch.frame }
        for (index, frame) in legend.enumerated() {
            XCTAssertEqual(frame.height, axisHeight, accuracy: 2)
            XCTAssertFalse(legend.prefix(index).contains { $0.intersects(frame) })
        }
        continueAfterFailure = false
        if plot.exists && !plot.frame.contains(saturday.frame) { plot.swipeLeft() }
        XCTAssertTrue(saturday.isHittable)
        saturday.tap()
        XCTAssertTrue(saturday.isSelected)
        for (id, title) in [("diet_quality", "Diet quality"), ("food_energy", "Energy"), ("diet_plan", "Diet plan")] {
            let link = app.buttons["food.week.\(id)"]
            if id == "food_energy" { XCTAssertEqual(link.label, "Energy, 1,693 kcal est. burned") }
            tap(link)
            expectText("header.title", title)
            tap(app.buttons["header.back"])
            expectText("food.week.range", prior)
            XCTAssertTrue(saturday.isSelected)
            XCTAssertEqual(saturday.label, label)
        }
    }

    func testPagingRelatedPagesAndOpeningADay() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        XCTAssertTrue(GooseTodayPage(app: app).recovery.waitForExistence(timeout: 15))

        func tap(_ button: XCUIElement) {
            XCTAssertTrue(button.waitForExistence(timeout: 10))
            for _ in 0..<6 where !button.isHittable {
                if button.frame.midY < app.frame.midY { app.swipeDown() } else { app.swipeUp() }
            }
            XCTAssertTrue(button.isHittable, button.label)
            button.tap()
        }
        func expectText(_ id: String, _ label: String) {
            let match = NSPredicate(format: "identifier == %@ AND label == %@", id, label)
            XCTAssertTrue(app.staticTexts.matching(match).firstMatch.waitForExistence(timeout: 10), label)
        }
        func expectBurnOnly(_ day: String, _ kcal: String) {
            let match = NSPredicate(format: "identifier == %@ AND label CONTAINS %@",
                                    "food.week.column.\(day)", "Not logged, Estimated burn of \(kcal) kcal")
            XCTAssertTrue(app.buttons.matching(match).firstMatch.waitForExistence(timeout: 10), day)
        }
        func expectEnergyLink(_ value: String) {
            let match = NSPredicate(format: "identifier == %@ AND label == %@",
                                    "food.week.food_energy", "Energy, \(value)")
            let link = app.buttons.matching(match).firstMatch
            XCTAssertTrue(link.waitForExistence(timeout: 10), value)
            XCTAssertTrue(link.staticTexts[value].exists, value)
        }
        func openWeek() {
            let foodWeek = NSPredicate(format: "label BEGINSWITH %@", "Food week,")
            tap(app.buttons.matching(foodWeek).firstMatch)
            expectText("header.title", "Food week")
        }

        tap(app.buttons["tab.journal"])
        tap(app.buttons["journal.segment.food"])
        openWeek()
        expectText("food.week.range", "Wed 16 Dec – Tue 22 Dec")
        XCTAssertTrue(app.staticTexts["+191"].waitForExistence(timeout: 10))
        tap(app.buttons["Previous week"])
        expectText("food.week.range", "Wed 9 Dec – Tue 15 Dec")
        expectBurnOnly("2026-12-13", "1,795")
        expectBurnOnly("2026-12-15", "1,754")
        XCTAssertFalse(app.staticTexts["+191"].exists)
        tap(app.buttons["Next week"])
        expectText("food.week.range", "Wed 16 Dec – Tue 22 Dec")
        XCTAssertTrue(app.staticTexts["+191"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["Next week"].isEnabled)

        // The weekly pair stays on Tuesday as the link follows the highlighted date.
        expectEnergyLink("979 kcal est. burned")
        tap(app.buttons["food.week.column.2026-12-20"])
        expectEnergyLink("Open")
        tap(app.buttons["food.week.column.2026-12-21"])
        expectEnergyLink("1,383 kcal est. burned")
        XCTAssertTrue(app.staticTexts["979"].exists)
        XCTAssertTrue(app.staticTexts["+191"].exists)
        tap(app.buttons["food.week.food_energy"])
        expectText("header.title", "Energy")
        XCTAssertTrue(app.staticTexts["1,383"].waitForExistence(timeout: 10))
        tap(app.buttons["header.back"])
        expectText("header.title", "Food week")
        expectText("food.week.range", "Wed 16 Dec – Tue 22 Dec")
        XCTAssertTrue(app.buttons["food.week.column.2026-12-21"].isSelected)
        expectEnergyLink("1,383 kcal est. burned")

        tap(app.buttons["food.week.mode.calendar"])
        expectText("food.week.range", "Mon 21 Dec – Sun 27 Dec")
        XCTAssertFalse(app.buttons["food.week.column.2026-12-23"].isEnabled)
        tap(app.buttons["Previous week"])
        let prior = "Mon 14 Dec – Sun 20 Dec"
        expectText("food.week.range", prior)
        expectBurnOnly("2026-12-19", "1,693")
        tap(app.buttons["food.week.column.2026-12-19"])
        for (id, title) in [("diet_quality", "Diet quality"), ("food_energy", "Energy"), ("diet_plan", "Diet plan")] {
            if id == "food_energy" { expectEnergyLink("1,693 kcal est. burned") }
            tap(app.buttons["food.week.\(id)"])
            expectText("header.title", title)
            if id == "food_energy" {
                // Energy inherits the highlighted date. Its Week has a separate rolling window.
                openWeek()
                expectText("food.week.range", "Sun 13 Dec – Sat 19 Dec")
                expectBurnOnly("2026-12-19", "1,693")
                tap(app.buttons["header.back"])
                expectText("header.title", "Energy")
            }
            tap(app.buttons["header.back"])
            expectText("header.title", "Food week")
            expectText("food.week.range", prior)
            XCTAssertTrue(app.buttons["food.week.column.2026-12-19"].isSelected)
        }

        tap(app.buttons["Next week"])
        expectText("food.week.range", "Mon 21 Dec – Sun 27 Dec")
        tap(app.buttons["food.week.day.2026-12-21"])
        expectText("header.title", "Journal")
        let day = NSPredicate(format: "identifier == 'date.label' AND label CONTAINS '21 December 2026'")
        XCTAssertTrue(app.buttons.matching(day).firstMatch.waitForExistence(timeout: 10))
        openWeek()
        expectText("food.week.range", "Tue 15 Dec – Mon 21 Dec")
        expectBurnOnly("2026-12-21", "1,383")
        XCTAssertTrue(app.staticTexts["No matching days"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts["+191"].exists)
    }
}
