import XCTest

@MainActor
final class GooseDoseCalendarUITests: XCTestCase {
    private let app = XCUIApplication()

    private func openJournal() {
        continueAfterFailure = false
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        XCTAssertTrue(GooseTodayPage(app: app).recovery.waitForExistence(timeout: 20))
        app.buttons["tab.journal"].tap()
        XCTAssertTrue(app.buttons["date.prev"].waitForExistence(timeout: 15))
        app.buttons["date.prev"].tap()
        expectDate("Monday 21 December 2026")
        XCTAssertTrue(app.descendants(matching: .any)["doses.onBoard"].waitForExistence(timeout: 20))
    }

    private func expectDate(_ date: String) {
        let exact = NSPredicate(format: "identifier == 'date.label' AND label == %@", date)
        XCTAssertTrue(app.buttons.matching(exact).firstMatch.waitForExistence(timeout: 15), date)
    }

    private func openCalendar() {
        openJournal()
        let link = app.buttons["doses.calendar"]
        XCTAssertTrue(revealOnDosesPage(in: app, link, timeout: 0))
        link.tap()
        XCTAssertTrue(app.buttons["Program, All programs"].waitForExistence(timeout: 15))
    }

    func testTakenSlotBorrowsItsDayAndReturnsToFilteredCalendar() {
        openCalendar()
        let filter = app.buttons["Program, All programs"]
        XCTAssertTrue(app.buttons["Sat 19 Dec, 4 taken"].waitForExistence(timeout: 15))
        XCTAssertTrue(filter.isEnabled)
        filter.tap()
        let program = app.buttons["BPC-157"]
        XCTAssertTrue(program.waitForExistence(timeout: 10))
        program.tap()
        checkDetail(day: "Sat 19 Dec, 1 taken", filter: "BPC-157",
                    row: "dosesCalendar.slot.sched:bpc_157:2026-12-19", time: "21:30", amount: "250 micrograms")
    }

    func testUnplannedDoseBorrowsItsDayAndReturnsToCalendar() {
        openCalendar()
        checkDetail(day: "Sat 19 Dec, 4 taken", filter: "All programs",
                    row: "dosesCalendar.dose.dose:sample-16", time: "19:30", amount: "100 mg")
    }

    func testProgramCalendarStartsFilteredAndChangingScopeKeepsThePickedDay() {
        openJournal()
        func follow(_ id: String) {
            let link = app.buttons[id]
            XCTAssertTrue(revealOnDosesPage(in: app, link, timeout: 0), id)
            link.tap()
        }
        follow("doses.programs.open")
        follow("programs.program.bpc_157")
        follow("program.calendar")
        let filter = app.buttons["Program, BPC-157"]
        XCTAssertTrue(filter.waitForExistence(timeout: 15))
        let saturday = app.buttons["Sat 12 Dec, 1 missed"]
        XCTAssertTrue(saturday.waitForExistence(timeout: 15))
        saturday.tap()
        let missed = app.buttons["dosesCalendar.logMissed.sched:bpc_157:2026-12-12"]
        XCTAssertTrue(revealOnDosesPage(in: app, missed, timeout: 0))
        XCTAssertTrue(missed.label.contains("BPC-157, for Sat 12 Dec"))
        scrollDosesPageToTop(in: app)
        filter.tap()
        let all = app.buttons["All programs"]
        XCTAssertTrue(all.waitForExistence(timeout: 10))
        all.tap()
        let expanded = app.buttons["Sat 12 Dec, 4 taken, 1 missed"]
        XCTAssertTrue(expanded.waitForExistence(timeout: 15))
        XCTAssertTrue(expanded.isSelected)
        XCTAssertTrue(app.buttons["Program, All programs"].exists)
        app.buttons["header.back"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["screen.stackDetail"].waitForExistence(timeout: 15))
        XCTAssertTrue(app.buttons["program.calendar"].waitForExistence(timeout: 15))
        app.buttons["header.back"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["screen.programs"].waitForExistence(timeout: 15))
        app.buttons["header.back"].tap()
        scrollDosesPageToTop(in: app)
        expectDate("Monday 21 December 2026")
    }

    private func checkDetail(day: String, filter: String, row: String, time: String, amount: String) {
        let chosen = app.buttons[day]
        XCTAssertTrue(chosen.waitForExistence(timeout: 20))
        chosen.tap()
        let entry = app.buttons[row]
        XCTAssertTrue(revealOnDosesPage(in: app, entry, timeout: 0))
        XCTAssertTrue(entry.label.contains(time) && entry.label.contains(amount), entry.label)
        entry.tap()
        let detail = app.descendants(matching: .any)["screen.doseDetail"]
        XCTAssertTrue(detail.waitForExistence(timeout: 15))
        expectDate("Saturday 19 December 2026")
        let historical = NSPredicate(format: "identifier == 'doseDetail.currentLevel' AND label BEGINSWITH 'Level at '")
        XCTAssertTrue(detail.descendants(matching: .any).matching(historical).firstMatch.waitForExistence(timeout: 20))
        let delete = detail.buttons["doseDetail.delete"]
        XCTAssertTrue(revealOnDosesPage(in: app, delete, timeout: 0))
        XCTAssertTrue(delete.label.hasSuffix("Sat 19 Dec, \(time)"), delete.label)
        app.buttons["header.back"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["screen.dosesCalendar"].waitForExistence(timeout: 15))
        XCTAssertTrue(revealOnDosesPage(in: app, entry, timeout: 0))
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(chosen.isSelected)
        XCTAssertTrue(app.buttons["Program, \(filter)"].exists)
        app.buttons["header.back"].tap()
        scrollDosesPageToTop(in: app)
        expectDate("Monday 21 December 2026")
    }
}
