import GooseFixtureSupport
import SQLite3
import XCTest

/// Historical logging in the actual UI: on a past journal day the capture bar opens a sheet that names the day in
/// full and saves nothing until the hour and minute are picked; the entry lands at exactly
/// that local civil time on that day (midnight included, before 04:00 included), a skipped DST time is refused and a
/// repeated one asks which, a failed save keeps the day and retries without duplicates, and today's flow is unchanged.
/// The app's zone is set with its `TZ` launch environment (no clock or production change). Every row the app saves is
/// found by id (ids before and after) and removed by id, with the fixture's own ids, on every exit.
@MainActor
final class GoosePastDayLogUITests: XCTestCase {
    private var app: XCUIApplication!
    private var scratchStoreDir: URL!
    private static let doseIds = ["fx_hl_yday_theanine"]

    override func setUp() async throws {
        continueAfterFailure = false
        scratchStoreDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("goose-uitest-pastday-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: scratchStoreDir, withIntermediateDirectories: true)
        app = XCUIApplication()
        app.launchArguments = ["-GOOSE_STORE_DIR", scratchStoreDir.path]
        app.launchEnvironment["GOOSE_STORE_DIR"] = scratchStoreDir.path
    }

    override func tearDown() async throws {
        app?.terminate()
        if let scratchStoreDir {
            let key = scratchStoreDir.lastPathComponent.filter { $0.isLetter || $0.isNumber || $0 == "-" }
            if !key.isEmpty {
                UserDefaults().removePersistentDomain(forName: "goose.uitest.store.\(key)")
            }
            try? FileManager.default.removeItem(at: scratchStoreDir)
        }
        try await super.tearDown()
    }

    // MARK: Fixture days

    /// Days and words in one zone: a fixed-offset `Etc/GMT` zone whose local hour now is `localHour`, or a named zone.
    private struct Fixture {
        let zone: TimeZone
        let zoneId: String
        let calendar: Calendar
        let midnight: Date

        init(localHour: Int, now: Date = Date()) {
            var utc = Calendar(identifier: .gregorian)
            utc.timeZone = TimeZone(identifier: "UTC")!
            var offset = (localHour - utc.component(.hour, from: now) + 48) % 24
            if offset > 14 { offset -= 24 }
            self.init(id: offset == 0 ? "Etc/GMT" : "Etc/GMT\(offset > 0 ? "-" : "+")\(abs(offset))", now: now)
        }

        init(id: String, now: Date = Date()) {
            zoneId = id
            zone = TimeZone(identifier: id)!
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = zone
            self.calendar = calendar
            midnight = calendar.startOfDay(for: now)
        }

        func date(_ offset: Int) -> Date { calendar.date(byAdding: .day, value: offset, to: midnight)! }
        /// The instant of local `hour:minute` on the civil day `offset` from today (not on a DST transition day).
        func at(_ offset: Int, _ hour: Int, _ minute: Int) -> Int64 {
            Int64(calendar.date(byAdding: DateComponents(day: offset, hour: hour, minute: minute), to: midnight)!.timeIntervalSince1970)
        }
        func iso(_ offset: Int) -> String { date(offset).formatted(Date.ISO8601FormatStyle(timeZone: zone).year().month().day()) }
        /// The civil day `offset` from today as days since 1970-01-01.
        func epochDay(_ offset: Int) -> Int64 {
            let c = calendar.dateComponents([.year, .month, .day], from: date(offset))
            var utc = Calendar(identifier: .gregorian)
            utc.timeZone = TimeZone(identifier: "UTC")!
            return Int64(utc.date(from: c)!.timeIntervalSince1970) / 86_400
        }
        /// `GooseFormat.fullDay`'s words (`Saturday, December 12, 2026`).
        func full(_ offset: Int) -> String {
            Date(timeIntervalSince1970: TimeInterval(epochDay(offset) * 86_400))
                .formatted(Date.FormatStyle(date: .complete, time: .omitted, timeZone: TimeZone(identifier: "UTC")!))
        }
        func editorial(_ offset: Int, _ format: Date.FormatString) -> String {
            date(offset).formatted(Date.VerbatimFormatStyle(format: format, locale: Locale(identifier: "en_US_POSIX"), timeZone: zone, calendar: calendar))
        }
        func older(_ offset: Int) -> String { editorial(offset, "\(weekday: .abbreviated) \(day: .defaultDigits) \(month: .abbreviated)") }
        func todayWords(_ offset: Int) -> String { older(offset) }
        func yesterdayWords(_ offset: Int) -> String { older(offset) }
        /// `GooseFormatter.shortDate`'s words (`Tue 22 Dec`, or `Tue 22 Dec 2025` when `> 183` days from `todayOffset`).
        func shortDate(_ offset: Int, todayOffset: Int = 0) -> String {
            let months = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]
            let weekdays = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"]
            let ed = epochDay(offset)
            let wd = weekdays[Int(((ed + 3) % 7 + 7) % 7)]
            let c = calendar.dateComponents([.year, .month, .day], from: date(offset))
            let base = "\(wd) \(c.day!) \(months[c.month! - 1])"
            return abs(ed - epochDay(todayOffset)) > 183 ? "\(base) \(c.year!)" : base
        }
        func offsetLabel(_ offset: Int) -> String {
            let seconds = zone.secondsFromGMT(for: date(offset).addingTimeInterval(12 * 3_600))
            guard seconds != 0 else { return "UTC" }
            let total = abs(seconds) / 60, sign = seconds > 0 ? "+" : "−"
            return total % 60 == 0 ? "UTC\(sign)\(total / 60)" : String(format: "UTC%@%d:%02d", sign, total / 60, total % 60)
        }

        /// The most recent civil day before today on which the zone's offset `increases` (a skipped hour) or drops
        /// (a repeated hour), as an offset from today.
        func lastTransition(increases: Bool) -> Int? {
            for back in 1...400 {
                let start = date(-back), end = date(-back + 1)
                let before = zone.secondsFromGMT(for: start), after = zone.secondsFromGMT(for: end.addingTimeInterval(-1))
                if before != after && (after > before) == increases { return -back }
            }
            return nil
        }
    }

    /// Rows a test wrote or saved, by id: only these and the fixed fixture ids are ever deleted.
    private final class Owned {
        var doses: Set<String> = []
        var meals: Set<String> = []
    }

    /// Opens the app once in live mode to find its stores and quits it. Ownership is registered before anything
    /// risky: the dose and capture ids, and (in `GooseFoodTotalsGuard`) the meal ids and derived totals, are taken now,
    /// before the fixtures and before the app writes. On any exit (success, a failed check, a write the test never got
    /// to record) every row created after that point is removed, doses by id and meals through the store, every removal
    /// running before any check; rows that existed before are never touched.
    private func liveStores(_ owned: Owned, meals: [SyntheticMealFixture] = []) throws -> (strap: String, biohack: String) {
        if app.state != .notRunning { app.terminate() }
        bootLiveStoresSession()
        if waitForLiveDatabase(timeout: 6) == nil {
            // If RunningBoard prewarmed a background process before `-GOOSE_STORE_DIR` took effect, relaunch cold once
            // against this test's owned `scratchStoreDir` (never falling back to any other store).
            app.terminate()
            bootLiveStoresSession()
        }
        let strap = try XCTUnwrap(waitForLiveDatabase(), "the live whoop.sqlite never appeared")
        let biohack = try XCTUnwrap(biohackDatabase(), "the live goose_biohack.sqlite never appeared")
        app.terminate()
        // This suite's fixed fixture id, if an interrupted earlier run left it (its own row, by id).
        try execute(biohack, "DELETE FROM dose_logs WHERE id IN (\(Self.doseIds.map { "'\($0)'" }.joined(separator: ",")))")
        let dosesAtStart = try ids(biohack, "dose_logs"), capturesAtStart = try ids(biohack, "pk_dose_captures")
        let totals = try GooseFoodTotalsGuard(GooseUITestFoodStore(path: strap))
        addTeardownBlock { [unowned self] in
            // Every check below is recorded and none stops the block (a failure with continueAfterFailure off would
            // interrupt it); every removal already ran before the first check anyway.
            self.continueAfterFailure = true
            self.app.terminate()
            var problems: [String] = []
            do {
                let list = { (ids: Set<String>) in ids.sorted().map { "'\($0)'" }.joined(separator: ",") }
                let doses = try self.ids(biohack, "dose_logs").subtracting(dosesAtStart)
                let captures = try self.ids(biohack, "pk_dose_captures").subtracting(capturesAtStart)
                if !doses.isEmpty { try self.execute(biohack, "DELETE FROM dose_logs WHERE id IN (\(list(doses)))") }
                if !captures.isEmpty { try self.execute(biohack, "DELETE FROM pk_dose_captures WHERE id IN (\(list(captures)))") }
            } catch { problems.append("removing the test's doses failed: \(error)") }
            totals.restore() // meals through the store, then its own checks
            for problem in problems { XCTFail(problem) }
            XCTAssertEqual(try self.ids(biohack, "dose_logs").subtracting(dosesAtStart), [], "a dose created by the test outlived cleanup")
            XCTAssertEqual(try self.ids(biohack, "pk_dose_captures").subtracting(capturesAtStart), [], "a capture created by the test outlived cleanup")
            XCTAssertTrue(dosesAtStart.isSubset(of: try self.ids(biohack, "dose_logs")), "cleanup removed a dose that existed before the test")
            XCTAssertTrue(totals.mealIdsAtStart.isSubset(of: try totals.food.mealIds()), "cleanup removed a meal that existed before the test")
        }
        try totals.addFixtures(meals)
        return (strap, biohack)
    }

    /// The one row id the app added to `table` since `before`, recorded as owned.
    private func newId(_ path: String, _ table: String, since before: Set<String>, into owned: inout Set<String>) throws -> String {
        XCTAssertTrue(poll { try self.ids(path, table).subtracting(before).count == 1 }, "\(table) did not gain exactly one row")
        let added = try ids(path, table).subtracting(before)
        owned.formUnion(added)
        XCTAssertEqual(added.count, 1, "\(table) gained \(added.count) rows")
        return try XCTUnwrap(added.first)
    }

    // MARK: 1. Explicit time, both pages, midnight, an empty day, cancel, today unchanged

    func testPastDayDoseAndMealNeedAnExplicitTimeAndLandOnThatDay() throws {
        let f = Fixture(localHour: 13)
        app.launchEnvironment["TZ"] = f.zoneId
        let owned = Owned()
        let (strap, biohack) = try liveStores(owned, meals: [
            GooseUITestFoodStore.meal("FX-HL-YDAY-PORRIDGE-\(UUID().uuidString.prefix(6))", "Fixture hl porridge", f.at(-1, 8, 30), f.iso(-1), 410, 12, 60, 9),
        ])
        XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs WHERE takenAt >= \(f.at(-2, 0, 0)) AND takenAt < \(f.at(-1, 0, 0))"), 0,
                       "the empty day already holds a dose")
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE day = '\(f.iso(-2))'"), 0, "the empty day already holds a meal")
        try execute(biohack, "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit, route, formulation, fed_state, "
                    + "dose_unknown, note, source_kind, user_modified) VALUES "
                    + Self.dose("fx_hl_yday_theanine", "l_theanine", "L-Theanine", 150, 1, f.at(-1, 9, 15)))
        let tag = "uitest-hl-\(UUID().uuidString.prefix(6))"
        func mg(_ whole: Int) -> String {
            String(format: "%d.%02d%d", whole, Int.random(in: 1...99), Int.random(in: 1...9))
        }

        app.launch()
        tab("Today")
        let date = app.buttons["date.label"]
        XCTAssertTrue(date.waitForExistence(timeout: 30))
        XCTAssertTrue(poll { date.label.names(f.todayWords(0)) }, "the app is not on \(f.todayWords(0)) in \(f.zoneId): \(date.label)")

        // Doses on yesterday: the capture bar names that day in full, and no due rows show on a past day.
        tab("Doses")
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-1)) })
        let logPast = captureBar
        XCTAssertTrue(poll(within: 30) { logPast.exists && logPast.isEnabled }, "no capture bar on a past day")
        XCTAssertEqual(logPast.value as? String, "On \(f.full(-1))")
        XCTAssertFalse(app.descendants(matching: .any)["today.due"].exists, "due rows show on a past day")
        attach("hl-01-doses-yesterday")

        // The sheet: no time chosen yet, Log off even with an amount; no row is ever written before a time.
        let dosesBefore = try ids(biohack, "dose_logs")
        let log = quickLogCommitButton(in: app)
        openCapture()
        XCTAssertTrue(app.descendants(matching: .any)["screen.quickLog"].waitForExistence(timeout: 5))
        // Fresh draft starts empty (no compound, no amount, no time) so Log stays off until all three are set.
        XCTAssertFalse(log.isEnabled, "Log is on before a time is picked")
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5))
        XCTAssertTrue(quickLogTakenRow.label == "Taken, No time",
                      "the Taken row does not say a time is missing: \(quickLogTakenRow.label)")
        let amount0 = mg(41)
        typeQuickLogFigure(in: app, amount: amount0)
        XCTAssertFalse(log.isEnabled, "Log is on with an amount before a past-day time is chosen")
        attach("hl-02-dose-sheet-no-time")
        openQuickLogTakenPane()
        XCTAssertTrue(inQuickLog(f.shortDate(-1)).waitForExistence(timeout: 5) && !inQuickLog(f.shortDate(-2)).exists
                      && !inQuickLog(f.shortDate(0)).exists,
                      "past-day Taken pane did not name selected date \(f.shortDate(-1)) before choosing a time")
        XCTAssertFalse(app.buttons["time.now"].exists, "Past-day Taken pane offered Now")
        XCTAssertTrue(app.buttons["Choose a time"].exists && !app.buttons["Choose a time"].isEnabled,
                      "Past-day Taken pane allowed Use before turning the wheels")
        XCTAssertTrue(inQuickLog(f.shortDate(-1)).exists && !inQuickLog("Will be saved as").exists
                      && app.buttons["Choose a time"].exists && !app.buttons["Choose a time"].isEnabled,
                      "past-day time gate did not pair \(f.shortDate(-1)) with unset Choose a time requirement")
        setQuickLogTimeWheels(hour: "21", minute: "45")
        XCTAssertTrue(contains("Will be saved as").waitForExistence(timeout: 5) && contains("21:45").exists)
        XCTAssertTrue(inQuickLog("\(f.shortDate(-1)), 21:45").exists && !inQuickLog("\(f.shortDate(0)), 21:45").exists,
                      "21:45 confirmation did not identify past date \(f.shortDate(-1))")
        confirmQuickLogTimeChoice(expecting: "21:45")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        XCTAssertTrue(quickLogFooterContains("Caffeine") && quickLogFooterContains("21:45"),
                      "unexpected commit summary on past-day QuickLogSheet")
        XCTAssertTrue(quickLogTakenRow.label.contains("\(f.shortDate(-1)), 21:45")
                      && quickLogFooterContains(f.shortDate(-1))
                      && !quickLogTakenRow.label.contains(f.shortDate(-2))
                      && !quickLogFooterContains(f.shortDate(-2)),
                      "Taken row / commit summary omitted \(f.shortDate(-1)), 21:45: \(quickLogTakenRow.label)")
        attach("hl-03-dose-sheet-2145")
        // Cancel writes nothing; reopening starts from no time again.
        closeQuickLogSheet()
        XCTAssertTrue(poll { !self.app.descendants(matching: .any)["quickLog.commit"].exists }, "Cancel did not close the sheet")
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(dosesBefore), [], "Cancel wrote a dose")
        openCapture()
        XCTAssertFalse(log.isEnabled)
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5) && quickLogTakenRow.label == "Taken, No time",
                      "the reopened sheet kept or defaulted a time")
        let amount1 = mg(42)
        typeQuickLogFigure(in: app, amount: amount1)
        XCTAssertFalse(log.isEnabled, "Log is on with an amount but no time")
        pickQuickLogPastTime(in: app, hour: "21", minute: "45")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        log.tap()
        assertSheetClosed("quickLog", "the sheet did not close after the save")
        let dose1 = try newId(biohack, "dose_logs", since: dosesBefore, into: &owned.doses)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose1)' AND dose_amount = \(amount1)"), Int(f.at(-1, 21, 45)),
                       "the dose is not at 21:45 on \(f.iso(-1))")
        let expectedUndo1 = "Undo Logged \(amount1) mg Caffeine at 21:45 on \(f.shortDate(-1))"
        let undo1 = undoButton(labeled: expectedUndo1)
        XCTAssertTrue(revealOnDosesPage(in: app, undo1, timeout: 10), "no Undo for the dose logged on the past day: expected '\(expectedUndo1)'")
        XCTAssertEqual(undo1.label, expectedUndo1)
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-1)) }, "the save moved Doses' day")
        XCTAssertTrue(revealOnDosesPage(in: app, stackRow("Caffeine"), timeout: 15), "the past day does not show the new dose")
        scrollDosesPageToTop(in: app)
        attach("hl-04-doses-yesterday-logged")

        // The empty day: intentional midnight on civil D-2.
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.older(-2)) })
        XCTAssertTrue(poll(within: 30) { logPast.exists && logPast.value as? String == "On \(f.full(-2))" })
        XCTAssertFalse(stackRow("Caffeine").exists, "the empty day already shows caffeine")
        let before2 = try ids(biohack, "dose_logs")
        openCapture()
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5) && quickLogTakenRow.label == "Taken, No time")
        let amount2 = mg(43)
        typeQuickLogFigure(in: app, amount: amount2)
        openQuickLogTakenPane()
        XCTAssertTrue(inQuickLog(f.shortDate(-2)).waitForExistence(timeout: 5) && !inQuickLog(f.shortDate(-1)).exists,
                      "empty prior day \(f.shortDate(-2)) was not named on Taken pane before saving")
        setQuickLogTimeWheels(hour: "00", minute: "00")
        // On a 04:00 biological day D-2, 00:00 defaults to civil D-1 00:00; one step back pins civil D-2 00:00 (`f.at(-2, 0, 0)`).
        stepQuickLogTakenDate(by: -1)
        XCTAssertTrue(contains("Will be saved as").waitForExistence(timeout: 5) && contains("00:00").exists)
        XCTAssertTrue(inQuickLog("\(f.shortDate(-2)), 00:00").exists && !inQuickLog("\(f.shortDate(-1)), 00:00").exists,
                      "deliberate midnight confirmation did not identify \(f.shortDate(-2)), 00:00")
        confirmQuickLogTimeChoice(expecting: "00:00")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        attach("hl-05-dose-sheet-midnight")
        log.tap()
        assertSheetClosed("quickLog")
        let dose2 = try newId(biohack, "dose_logs", since: before2, into: &owned.doses)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose2)' AND dose_amount = \(amount2)"), Int(f.at(-2, 0, 0)),
                       "the midnight dose is not at 00:00 on \(f.iso(-2))")
        XCTAssertTrue(revealOnDosesPage(in: app, stackRow("Caffeine"), timeout: 15), "the empty day does not show its new dose")
        scrollDosesPageToTop(in: app)
        attach("hl-06-doses-empty-day-logged")

        // Today and Trends never moved.
        tab("Today")
        let todayDate = app.buttons["date.label"]
        XCTAssertTrue(poll { todayDate.exists && todayDate.label.names(f.todayWords(0)) }, "a past-day log moved Today: \(todayDate.label)")
        XCTAssertFalse(app.buttons["date.today"].exists, "Today offers a way back to the day it is on")

        // Food on yesterday: a meal with caffeine at midnight; the caffeine shares the meal's instant.
        // M:323 retains Journal's browsed day (D-2) across Today -> Food until explicit reset via `date.today`.
        tab("Food")
        let foodDate = app.buttons["date.label"].firstMatch
        XCTAssertTrue(poll { foodDate.exists && foodDate.label.names(f.older(-2)) },
                      "Food did not retain Journal's M:323 day \(f.older(-2)): \(foodDate.label)")
        let foodToday = app.buttons["date.today"].firstMatch
        XCTAssertTrue(foodToday.waitForExistence(timeout: 5) && foodToday.isHittable, "Food past day missing Go to today")
        foodToday.tap()
        XCTAssertTrue(poll { foodDate.exists && foodDate.label.names(f.todayWords(0)) },
                      "Go to today did not reset Food to \(f.todayWords(0)): \(foodDate.label)")
        app.buttons["date.prev"].firstMatch.tap()
        XCTAssertTrue(poll { foodDate.label.names(f.yesterdayWords(-1)) })
        XCTAssertTrue(poll(within: 30) { self.captureBar.exists && self.captureBar.value as? String == "On \(f.full(-1))" })
        attach("hl-07-food-yesterday")
        let mealsBefore = try ids(strap, "foodLogEntry"), dosesBeforeMeal = try ids(biohack, "dose_logs")
        let caffeineMg = mg(64)
        let day = app.staticTexts["entry.day"], confirm = app.staticTexts["entry.confirm"]
        openCapture()
        XCTAssertTrue(day.waitForExistence(timeout: 5))
        XCTAssertEqual(sheetTitle, "Log missed meal")
        fillMeal(name: tag, kcal: "321", caffeine: caffeineMg)
        let capture = app.buttons["capture.log"]
        XCTAssertFalse(capture.isEnabled, "meal Log is on before a time is picked")
        XCTAssertEqual(try ids(strap, "foodLogEntry").subtracting(mealsBefore), [])
        revealWheels()
        wheel(0).adjust(toPickerWheelValue: "00")
        wheel(1).adjust(toPickerWheelValue: "00")
        XCTAssertTrue(poll { capture.isEnabled })
        XCTAssertEqual(confirm.label, "Will log at 00:00 on \(f.full(-1)) (\(f.offsetLabel(-1))).")
        attach("hl-08-meal-sheet-midnight")
        let tapped = Int(Date().timeIntervalSince1970)
        capture.tap()
        assertSheetClosed("capture", "the meal sheet did not close")
        let meal1 = try newId(strap, "foodLogEntry", since: mealsBefore, into: &owned.meals)
        let caffeine1 = try newId(biohack, "dose_logs", since: dosesBeforeMeal, into: &owned.doses)
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE id = '\(meal1)' AND name = '\(tag)' AND day = '\(f.iso(-1))'"), 1)
        XCTAssertEqual(try scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE id = '\(meal1)'"), Int(f.at(-1, 0, 0)))
        let created = try XCTUnwrap(scalar(strap, "SELECT createdAt FROM foodLogEntry WHERE id = '\(meal1)'"))
        XCTAssertTrue(created >= tapped - 1 && created <= Int(Date().timeIntervalSince1970) + 1, "createdAt is not the real save time: \(created)")
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(caffeine1)' AND dose_amount = \(caffeineMg)"), Int(f.at(-1, 0, 0)),
                       "the meal's caffeine is not at the meal's instant")
        XCTAssertTrue(contains(tag).waitForExistence(timeout: 15), "yesterday does not show the new meal")
        attach("hl-09-food-yesterday-logged")

        // The empty day's meal at 13:05.
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.older(-2)) })
        XCTAssertTrue(poll(within: 30) { self.captureBar.exists && self.captureBar.value as? String == "On \(f.full(-2))" })
        let mealsBefore2 = try ids(strap, "foodLogEntry")
        openCapture()
        XCTAssertTrue(day.waitForExistence(timeout: 5))
        fillMeal(name: tag + "-b", kcal: "222", caffeine: "")
        revealWheels()
        wheel(0).adjust(toPickerWheelValue: "13")
        wheel(1).adjust(toPickerWheelValue: "05")
        XCTAssertTrue(poll { capture.isEnabled })
        capture.tap()
        assertSheetClosed("capture")
        let meal2 = try newId(strap, "foodLogEntry", since: mealsBefore2, into: &owned.meals)
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE id = '\(meal2)' AND day = '\(f.iso(-2))' AND loggedAt = \(f.at(-2, 13, 5))"), 1)
        XCTAssertTrue(contains(tag + "-b").waitForExistence(timeout: 15))
        attach("hl-10-food-empty-day-logged")

        // Today's flow is unchanged: Quick log and capture stamp the present.
        tab("Doses")
        scrollDosesPageToTop(in: app)
        app.buttons["date.today"].tap()
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) })
        XCTAssertTrue(poll(within: 30) { self.captureBar.exists && self.captureBar.value as? String == "Today" },
                      "the capture bar still names a past day on today")
        let presentBefore = try ids(biohack, "dose_logs"), start = Int(Date().timeIntervalSince1970)
        openCapture()
        XCTAssertTrue(app.descendants(matching: .any)["screen.quickLog"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["capture.mode.dose"].isSelected)
        XCTAssertFalse(app.staticTexts["entry.day"].exists, "today's Quick log asks for a past-day time")
        let amount3 = mg(44)
        pickQuickLogCompound(in: app, named: "Caffeine")
        typeQuickLogFigure(in: app, amount: amount3)
        XCTAssertTrue(quickLogTakenRow.exists && quickLogTakenRow.label.contains("Now"),
                      "present QuickLogSheet does not default Taken to Now: \(quickLogTakenRow.label)")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        attach("hl-11-present-quick-log")
        log.tap()
        assertSheetClosed("quickLog")
        let dose3 = try newId(biohack, "dose_logs", since: presentBefore, into: &owned.doses)
        let taken3 = try XCTUnwrap(scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose3)'"))
        XCTAssertTrue(taken3 >= start - 120 && taken3 <= Int(Date().timeIntervalSince1970) + 1, "today's Quick log is not at the present: \(taken3)")
        tab("Food")
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) })
        let presentMeals = try ids(strap, "foodLogEntry"), mealStart = Int(Date().timeIntervalSince1970)
        openCapture()
        XCTAssertTrue(app.buttons["capture.mode.meal"].isSelected)
        fillMeal(name: tag + "-now", kcal: "111", caffeine: "")
        XCTAssertTrue(app.buttons["capture.log"].isEnabled, "today's capture waits for a time")
        app.buttons["capture.log"].tap()
        assertSheetClosed("capture")
        let meal3 = try newId(strap, "foodLogEntry", since: presentMeals, into: &owned.meals)
        let logged3 = try XCTUnwrap(scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE id = '\(meal3)'"))
        XCTAssertTrue(logged3 >= mealStart && logged3 <= Int(Date().timeIntervalSince1970) + 1)
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE id = '\(meal3)' AND day = '\(f.iso(0))'"), 1)
        attach("hl-12-present-logged")
        tab("Today")
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) })

        // The fixture rows were never touched.
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = 'fx_hl_yday_theanine'"), Int(f.at(-1, 9, 15)))
        XCTAssertEqual(try scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE name = 'Fixture hl porridge'"), Int(f.at(-1, 8, 30)))
    }

    // MARK: 2. Failure, retry and partial keep the day and never duplicate

    func testPastDayFailuresRetryOnTheSameDayWithoutDuplicates() throws {
        let f = Fixture(localHour: 13)
        app.launchEnvironment["TZ"] = f.zoneId
        let owned = Owned()
        let (strap, biohack) = try liveStores(owned, meals: [
            GooseUITestFoodStore.meal("SENTINEL-HL-\(UUID().uuidString.prefix(8))", "Sentinel same-day meal", f.at(-1, 7, 40), f.iso(-1), 99, 3, 4, 5),
        ])
        let tag = "uitest-hlf-\(UUID().uuidString.prefix(6))"
        let amount = String(format: "51.%03d", Int.random(in: 1...999)), caffeineMg = String(format: "92.%03d", Int.random(in: 1...999))

        app.launch()
        tab("Doses")
        let date = app.buttons["date.label"]
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) })
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-1)) })
        let log = quickLogCommitButton(in: app)

        // A dose under a held writer lock fails, says so, keeps the day and time, and writes nothing.
        let before = try ids(biohack, "dose_logs")
        openCapture()
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5) && quickLogTakenRow.label == "Taken, No time")
        typeQuickLogFigure(in: app, amount: amount)
        pickQuickLogPastTime(in: app, hour: "08", minute: "20")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        let lock = try heldLock(biohack)
        log.tap()
        XCTAssertTrue(quickLogProblemElement.waitForExistence(timeout: 30), "the failed dose said nothing")
        XCTAssertTrue(quickLogTakenRow.exists && quickLogTakenRow.label.contains("08:20"), "the failure lost the day or time")
        XCTAssertTrue(quickLogTakenRow.label.contains("\(f.shortDate(-1)), 08:20")
                      && !quickLogTakenRow.label.contains(f.shortDate(-2))
                      && !quickLogTakenRow.label.contains(f.shortDate(0)),
                      "failed past-day dose Taken row lost selected date \(f.shortDate(-1)): \(quickLogTakenRow.label)")
        XCTAssertTrue(quickLogFooterContains("08:20"), "the failure lost the 08:20 commit summary")
        XCTAssertTrue(quickLogFooterContains(f.shortDate(-1)) && quickLogFooterContains("08:20")
                      && !quickLogFooterContains(f.shortDate(-2))
                      && !quickLogFooterContains(f.shortDate(0)),
                      "failure footer did not restate selected date \(f.shortDate(-1)) with 08:20")
        lock.release()
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(before), [], "a failed dose wrote a row")
        attach("hl-21-dose-failed")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        log.tap()
        assertSheetClosed("quickLog", "the retry did not close the sheet")
        let dose = try newId(biohack, "dose_logs", since: before, into: &owned.doses)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose)'"), Int(f.at(-1, 8, 20)))
        XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs WHERE dose_amount = \(amount)"), 1, "the retry stored the dose twice")

        // A meal under a held strap lock fails whole; its retry stores one meal on the same day and time.
        tab("Food")
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-1)) })
        let capture = app.buttons["capture.log"]
        let mealsBefore = try ids(strap, "foodLogEntry")
        openCapture()
        fillMeal(name: tag, kcal: "450", caffeine: "")
        revealWheels()
        wheel(0).adjust(toPickerWheelValue: "12")
        wheel(1).adjust(toPickerWheelValue: "10")
        XCTAssertTrue(poll { capture.isEnabled })
        let strapLock = try heldLock(strap)
        capture.tap()
        XCTAssertTrue(app.staticTexts["capture.error"].waitForExistence(timeout: 30), "the failed meal said nothing")
        strapLock.release()
        XCTAssertEqual(try ids(strap, "foodLogEntry").subtracting(mealsBefore), [])
        XCTAssertEqual(app.staticTexts["entry.confirm"].label, "Will log at 12:10 on \(f.full(-1)) (\(f.offsetLabel(-1))).")
        attach("hl-22-meal-failed")
        XCTAssertTrue(poll { capture.isEnabled })
        capture.tap()
        assertSheetClosed("capture")
        let meal = try newId(strap, "foodLogEntry", since: mealsBefore, into: &owned.meals)
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE id = '\(meal)' AND day = '\(f.iso(-1))' AND loggedAt = \(f.at(-1, 12, 10))"), 1)

        // Partial: the meal stores, its caffeine cannot; the caffeine-only retry names the date and lands at the meal's
        // instant, with no second meal.
        let mealsBefore2 = try ids(strap, "foodLogEntry"), dosesBefore2 = try ids(biohack, "dose_logs")
        openCapture()
        fillMeal(name: tag + "-p", kcal: "380", caffeine: caffeineMg)
        revealWheels()
        wheel(0).adjust(toPickerWheelValue: "18")
        wheel(1).adjust(toPickerWheelValue: "30")
        XCTAssertTrue(poll { capture.isEnabled })
        let doseLock = try heldLock(biohack)
        capture.tap()
        XCTAssertTrue(app.staticTexts["capture.error"].waitForExistence(timeout: 30), "the partial said nothing")
        doseLock.release()
        let partialMeal = try newId(strap, "foodLogEntry", since: mealsBefore2, into: &owned.meals)
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(dosesBefore2), [])
        XCTAssertTrue(capture.label.hasPrefix("Retry caffeine ("), "no caffeine-only retry: \(capture.label)")
        let info = app.staticTexts["capture.retryInfo"]
        XCTAssertTrue(info.waitForExistence(timeout: 5))
        XCTAssertTrue(info.label.hasSuffix("caffeine at 18:30 on \(f.full(-1))."), "the retry does not name the day: \(info.label)")
        attach("hl-23-partial")
        capture.tap()
        assertSheetClosed("capture", "the caffeine retry did not close the sheet")
        let caffeine = try newId(biohack, "dose_logs", since: dosesBefore2, into: &owned.doses)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(caffeine)' AND dose_amount = \(caffeineMg)"), Int(f.at(-1, 18, 30)))
        XCTAssertEqual(try scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE id = '\(partialMeal)'"), Int(f.at(-1, 18, 30)))
        XCTAssertEqual(try ids(strap, "foodLogEntry").subtracting(mealsBefore2), [partialMeal], "the caffeine retry wrote the meal again")
        attach("hl-24-partial-retried")
    }

    // MARK: 2b. The time wheels in the accessibility hierarchy

    /// Both past-day sheets, at the default size and at accessibility extra large: the two adjustable wheels are
    /// labelled Hour and Minute (not empty) and say "Not set" until picked, then the picked digits; a partial pick
    /// leaves the other wheel "Not set"; a deliberate 00:00 reads "00" and "00". After a partial save the submitted
    /// time stays on screen and both wheels are read-only.
    func testTimeWheelsSpeakHourAndMinuteOnBothSheets() throws {
        try wheelsJourney(largeText: false)
    }

    func testTimeWheelsSpeakHourAndMinuteAtLargeText() throws {
        try wheelsJourney(largeText: true)
    }

    private func wheelsJourney(largeText: Bool) throws {
        let f = Fixture(localHour: 13)
        app.launchEnvironment["TZ"] = f.zoneId
        if largeText { app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"] }
        let owned = Owned()
        let (strap, biohack) = try liveStores(owned, meals: [
            GooseUITestFoodStore.meal("SENTINEL-HL-\(UUID().uuidString.prefix(8))", "Sentinel same-day meal", f.at(-1, 7, 40), f.iso(-1), 99, 3, 4, 5),
        ])
        let suffix = largeText ? "ax" : "l"
        let tag = "uitest-hlw-\(UUID().uuidString.prefix(6))", caffeineMg = String(format: "94.%03d", Int.random(in: 1...999))

        app.launch()
        tab("Doses")
        let date = app.buttons["date.label"]
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) })
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-1)) })
        // Dose sheet: unset before turning the 24h wheels, deliberate midnight 00:00; then Cancel (nothing saved).
        let dosesBefore = try ids(biohack, "dose_logs")
        let doseLog = quickLogCommitButton(in: app)
        openCapture()
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5) && quickLogTakenRow.label == "Taken, No time")
        typeQuickLogFigure(in: app, amount: "100")
        XCTAssertFalse(doseLog.isEnabled, "dose sheet enabled Log before picking a past-day time")
        openQuickLogTakenPane()
        let doseHourWheel = app.pickerWheels.element(boundBy: 0)
        let doseMinWheel = app.pickerWheels.element(boundBy: 1)
        XCTAssertTrue(doseHourWheel.waitForExistence(timeout: 5) && doseMinWheel.exists)
        XCTAssertFalse(((doseHourWheel.value as? String) ?? "").isEmpty, "dose hour wheel spoke nothing")
        XCTAssertFalse(((doseMinWheel.value as? String) ?? "").isEmpty, "dose minute wheel spoke nothing")
        XCTAssertTrue(app.buttons["Choose a time"].exists && !app.buttons["Choose a time"].isEnabled,
                      "dose Taken pane enabled Use before turning the wheels")
        attachHierarchy("hlw-\(suffix)-dose-unset")
        setQuickLogTimeWheels(hour: "00", minute: "00")
        stepQuickLogTakenDate(by: -1)
        XCTAssertTrue(((doseHourWheel.value as? String) ?? "").hasPrefix("00") || ((doseHourWheel.value as? String) ?? "").hasPrefix("0"))
        XCTAssertTrue(((doseMinWheel.value as? String) ?? "").hasPrefix("00") || ((doseMinWheel.value as? String) ?? "").hasPrefix("0"))
        confirmQuickLogTimeChoice(expecting: "00:00")
        XCTAssertTrue(poll { doseLog.exists && doseLog.isEnabled })
        XCTAssertTrue(quickLogFooterContains("00:00"))
        XCTAssertTrue(quickLogTakenRow.label.contains("\(f.shortDate(-1)), 00:00")
                      && quickLogTakenRow.label.contains("Listed under \(f.shortDate(-2))")
                      && !quickLogTakenRow.label.contains("\(f.shortDate(-2)), 00:00")
                      && !quickLogTakenRow.label.contains(f.shortDate(0)),
                      "00:00 Taken row did not pair civil \(f.shortDate(-1)), 00:00 with pre-04:00 Listed under \(f.shortDate(-2)): \(quickLogTakenRow.label)")
        XCTAssertTrue(quickLogFooterContains("\(f.shortDate(-1)), 00:00")
                      && quickLogFooterContains("listed under \(f.shortDate(-2))")
                      && !quickLogFooterContains("\(f.shortDate(-2)), 00:00")
                      && !quickLogFooterContains(f.shortDate(0)),
                      "00:00 commit footer did not distinguish civil \(f.shortDate(-1)), 00:00 from listed under \(f.shortDate(-2))")
        attachHierarchy("hlw-\(suffix)-dose-0000")
        closeQuickLogSheet()
        XCTAssertTrue(poll { !self.app.descendants(matching: .any)["quickLog.commit"].exists }, "Cancel did not close the sheet")
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(dosesBefore), [])

        // Meal sheet: unset, partial (minute only), deliberate midnight; a partial save then freezes the submitted time.
        tab("Food")
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-1)) })
        let capture = app.buttons["capture.log"]
        openCapture()
        XCTAssertTrue(app.staticTexts["entry.day"].waitForExistence(timeout: 5))
        revealWheels()
        assertWheels(hour: "Not set", minute: "Not set", "meal sheet before a pick")
        attachHierarchy("hlw-\(suffix)-meal-unset")
        wheel(1).adjust(toPickerWheelValue: "00")
        assertWheels(hour: "Not set", minute: "00", "meal sheet after the minute only")
        wheel(0).adjust(toPickerWheelValue: "00")
        assertWheels(hour: "00", minute: "00", "meal sheet at a deliberate 00:00")
        fillMeal(name: tag, kcal: "305", caffeine: caffeineMg)
        revealWheels()
        assertWheels(hour: "00", minute: "00", "meal sheet after typing")
        XCTAssertTrue(poll { capture.isEnabled })
        let mealsBefore = try ids(strap, "foodLogEntry"), dosesBeforeMeal = try ids(biohack, "dose_logs")
        let lock = try heldLock(biohack)
        capture.tap()
        // The one Log button becomes the caffeine-only retry, in the same place at any text size.
        let retry = app.buttons.matching(NSPredicate(format: "identifier == 'capture.log' AND label BEGINSWITH 'Retry caffeine ('"))
        XCTAssertTrue(poll(within: 30) { retry.count == 1 }, "the partial did not offer the caffeine retry")
        lock.release()
        let partialMeal = try newId(strap, "foodLogEntry", since: mealsBefore, into: &owned.meals)
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(dosesBeforeMeal), [],
                       "the partial save stored a dose while the writer lock was held")
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE id = '\(partialMeal)' AND name = '\(tag)' AND day = '\(f.iso(-1))' AND loggedAt = \(f.at(-1, 0, 0))"), 1,
                       "the partial meal was not stored once at 00:00 on \(f.iso(-1))")
        XCTAssertEqual(try scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE name = 'Sentinel same-day meal'"), Int(f.at(-1, 7, 40)),
                       "the partial save altered the same-day sentinel meal")
        revealWheels()
        let captureError = app.staticTexts["capture.error"]
        XCTAssertTrue(captureError.exists && captureError.isHittable, "the partial said nothing")
        revealWheels()
        assertWheels(hour: "00", minute: "00", "after the partial save")
        // Read-only: swipes on either wheel change nothing (the wheels take no touches or adjustments once submitted).
        // A swipe a frozen wheel does not take may scroll the form instead, so the wheels are brought back each time.
        wheel(0).swipeUp()
        revealWheels()
        wheel(1).swipeUp()
        revealWheels()
        assertWheels(hour: "00", minute: "00", "swipes on the frozen wheels")
        XCTAssertEqual(app.staticTexts["entry.confirm"].label,
                       "Submitted for 00:00 on \(f.full(-1)) (\(f.offsetLabel(-1))). The time can no longer be changed.")
        attachHierarchy("hlw-\(suffix)-meal-partial-frozen")
        retry.firstMatch.tap()
        assertSheetClosed("capture", "the caffeine retry did not close the sheet")
        let caffeine = try newId(biohack, "dose_logs", since: dosesBeforeMeal, into: &owned.doses)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(caffeine)'"), Int(f.at(-1, 0, 0)))
        XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs WHERE id = '\(caffeine)' AND dose_amount = \(caffeineMg) AND takenAt = \(Int(f.at(-1, 0, 0)))"), 1,
                       "the retried caffeine dose did not match \(caffeineMg) mg at 00:00 on \(f.iso(-1))")
        XCTAssertEqual(try ids(strap, "foodLogEntry").subtracting(mealsBefore), [partialMeal],
                       "the caffeine retry duplicated or replaced the meal")
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(dosesBeforeMeal), [caffeine],
                       "the caffeine retry stored more than one dose")
        XCTAssertTrue(partialMeal.hasPrefix("meal-meal-commit-food-draft-")
                      && caffeine == "meal-caff-" + String(partialMeal.dropFirst("meal-".count)),
                      "retried caffeine dose did not keep the meal submission identity: \(partialMeal) vs \(caffeine)")
        XCTAssertEqual(try scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE name = 'Sentinel same-day meal'"), Int(f.at(-1, 7, 40)),
                       "the caffeine retry altered the same-day sentinel meal")
    }

    /// The hour and minute wheels as the accessibility hierarchy has them: labels and values.
    private func assertWheels(hour: String, minute: String, _ context: String, file: StaticString = #filePath, line: UInt = #line) {
        let h = wheel(0), m = wheel(1)
        func norm(_ v: String?) -> String {
            let trimmed = (v ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty || trimmed == "Hour" || trimmed == "Minute" { return "Not set" }
            if let n = Int(trimmed) { return String(format: "%02d", n) }
            return trimmed
        }
        XCTAssertEqual(norm(h.value as? String), hour, "\(context): hour field value", file: file, line: line)
        XCTAssertEqual(norm(m.value as? String), minute, "\(context): minute field value", file: file, line: line)
    }

    /// A screenshot and the sheet's accessibility hierarchy as text.
    private func attachHierarchy(_ name: String) {
        attach(name)
        let tree = XCTAttachment(string: app.debugDescription)
        tree.name = name + "-hierarchy"
        tree.lifetime = .keepAlways
        add(tree)
    }

    // MARK: 3. Before 04:00, and the sample

    /// At 02:xx on civil D: one step back on Doses is civil D-1, and 02:15 there is D-1's own 02:15; a meal at 23:30 on
    /// D-1 is stored on D-1. A past-day dose in the sample stays there and never reaches the live store.
    func testBeforeFourAPastTimeIsTheCivilDaysOwnAndSampleStaysSample() throws {
        let f = Fixture(localHour: 2)
        app.launchEnvironment["TZ"] = f.zoneId
        let owned = Owned()
        let (strap, biohack) = try liveStores(owned, meals: [
            GooseUITestFoodStore.meal("SENTINEL-HL-\(UUID().uuidString.prefix(8))", "Sentinel same-day meal", f.at(-1, 7, 40), f.iso(-1), 99, 3, 4, 5),
        ])
        let tag = "uitest-hl4-\(UUID().uuidString.prefix(6))"
        let amount = String(format: "52.%03d", Int.random(in: 1...999))

        app.launch()
        tab("Doses")
        let date = app.buttons["date.label"]
        // Pre-M:323 alignment: `journalToday` matches the logical 04:00 day (`-1` before 04:00).
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(-1)) }, "Doses is not on the logical day: \(date.label)")
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-2)) })
        let log = quickLogCommitButton(in: app)
        let before = try ids(biohack, "dose_logs")
        openCapture()
        pickQuickLogCompound(in: app, named: "Caffeine")
        typeQuickLogFigure(in: app, amount: amount)
        XCTAssertFalse(log.isEnabled, "Log is on before a past-day time is chosen")
        openQuickLogTakenPane()
        XCTAssertTrue(inQuickLog(f.shortDate(-2, todayOffset: -1)).waitForExistence(timeout: 5)
                      && !inQuickLog(f.shortDate(0, todayOffset: -1)).exists
                      && !inQuickLog(f.shortDate(-1, todayOffset: -1)).exists,
                      "pre-04:00 form Taken pane did not name older biological day \(f.shortDate(-2, todayOffset: -1)) before save")
        app.buttons["sheet.back"].tap()
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5))
        pickQuickLogPastTime(in: app, hour: "02", minute: "15")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        attach("hl-31-pre4-dose-sheet")
        log.tap()
        assertSheetClosed("quickLog")
        let dose = try newId(biohack, "dose_logs", since: before, into: &owned.doses)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose)'"), Int(f.at(-1, 2, 15)),
                       "02:15 on \(f.iso(-1)) did not resolve to that day's own 02:15")
        let liveUndoAny = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'undo.'")).firstMatch
        XCTAssertTrue(revealOnDosesPage(in: app, liveUndoAny, timeout: 10), "no Undo for the live past-day dose")
        let liveUndoId = liveUndoAny.identifier
        scrollDosesPageToTop(in: app)

        tab("Food")
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-2)) })
        let mealsBefore = try ids(strap, "foodLogEntry")
        openCapture()
        fillMeal(name: tag, kcal: "260", caffeine: "")
        revealWheels()
        wheel(0).adjust(toPickerWheelValue: "23")
        wheel(1).adjust(toPickerWheelValue: "30")
        XCTAssertTrue(poll { self.app.buttons["capture.log"].isEnabled })
        app.buttons["capture.log"].tap()
        assertSheetClosed("capture")
        let meal = try newId(strap, "foodLogEntry", since: mealsBefore, into: &owned.meals)
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE id = '\(meal)' AND day = '\(f.iso(-2))' AND loggedAt = \(f.at(-2, 23, 30))"), 1)
        attach("hl-32-pre4-meal-logged")
        if app.buttons["date.today"].exists { app.buttons["date.today"].tap() }

        // The sample is on the phone's day and clock: a dose on its day before stays in the sample's stores.
        tab("More")
        setDemo(true)
        tab("Doses")
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(-1)) }, "the sample is not on the phone's day: \(date.label)")
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-2)) })
        let liveBefore = try ids(biohack, "dose_logs")
        openCapture()
        pickQuickLogCompound(in: app, named: "Caffeine")
        typeQuickLogFigure(in: app, amount: "53.5")
        XCTAssertFalse(log.isEnabled, "Log is on before a past-day time is chosen")
        openQuickLogTakenPane()
        XCTAssertTrue(inQuickLog(f.shortDate(-2, todayOffset: -1)).waitForExistence(timeout: 5)
                      && !inQuickLog(f.shortDate(-1, todayOffset: -1)).exists
                      && !inQuickLog(f.shortDate(0, todayOffset: -1)).exists,
                      "sample past-day Taken pane did not name synthetic day \(f.shortDate(-2, todayOffset: -1)) before save")
        app.buttons["sheet.back"].tap()
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5))
        pickQuickLogPastTime(in: app, hour: "10", minute: "00")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        XCTAssertTrue(quickLogTakenRow.label.contains("\(f.shortDate(-2, todayOffset: -1)), 10:00")
                      && !quickLogTakenRow.label.contains(f.shortDate(-1, todayOffset: -1))
                      && quickLogFooterContains(f.shortDate(-2, todayOffset: -1))
                      && quickLogFooterContains("10:00")
                      && !quickLogFooterContains(f.shortDate(-1, todayOffset: -1)),
                      "sample 10:00 confirmation omitted \(f.shortDate(-2, todayOffset: -1)): \(quickLogTakenRow.label)")
        log.tap()
        assertSheetClosed("quickLog")
        // The demo receipt is the one Undo here that is not the live dose's.
        let demoUndoAny = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'undo.' AND identifier != %@", liveUndoId)).firstMatch
        XCTAssertTrue(revealOnDosesPage(in: app, demoUndoAny, timeout: 10), "no Undo for the demo past-day dose")
        XCTAssertFalse(app.buttons[liveUndoId].exists, "the live receipt shows in demo")
        let demoUndo = app.buttons[demoUndoAny.identifier]
        attach("hl-33-demo-past-logged")
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(liveBefore), [], "a demo past-day dose reached the live store")
        scrollDosesPageToTop(in: app)
        if app.buttons["date.today"].exists { app.buttons["date.today"].tap() }
        tab("More")
        setDemo(false)
        tab("Doses")
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(-1)) })
        XCTAssertTrue(revealOnDosesPage(in: app, app.buttons[liveUndoId], timeout: 10), "the live receipt was lost")
        XCTAssertFalse(demoUndo.exists, "the sample's receipt shows in live")
    }

    // MARK: 4. Daylight saving time

    /// America/New_York's most recent fall-back day: 01:30 happened twice. The sheet says so, saves nothing until one is
    /// chosen, and stores the chosen one (the second, standard time).
    func testARepeatedTimeAsksWhichOneAndStoresTheChosenInstant() throws {
        let f = Fixture(id: "America/New_York")
        let back = try XCTUnwrap(f.lastTransition(increases: false), "no fall-back day in the last 400 days")
        try runDst(f, back: back) { log in
            self.openQuickLogTakenPane()
            self.setQuickLogTimeWheels(hour: "01", minute: "30")
            // 01:30 is before 04:00, so GooseTimePicker advances an unpinned date to `back + 1`; step back once to pin civil `back`.
            self.stepQuickLogTakenDate(by: -1)
            let warning = self.app.descendants(matching: .any).matching(
                NSPredicate(format: "label BEGINSWITH %@ AND label ENDSWITH '. Choose which one'",
                            "01:30 happened twice on \(f.older(back))")
            ).firstMatch
            XCTAssertTrue(warning.waitForExistence(timeout: 5), "missing repeated-time notice on \(f.older(back))")
            XCTAssertTrue(self.app.buttons["Choose which one"].exists && !self.app.buttons["Choose which one"].isEnabled,
                          "Use was enabled before choosing which 01:30")
            self.attach("hl-41-dst-repeated-ask")
            let second = try self.chooseQuickLogOccurrence("second")
            self.confirmQuickLogTimeChoice(expecting: "01:30 (the second time)", selected: second)
            XCTAssertTrue(self.poll { log.exists && log.isEnabled })
            self.attach("hl-42-dst-repeated-chosen")
            // 01:30 local standard time = 06:30 UTC.
            return f.epochDay(back) * 86_400 + 6 * 3_600 + 30 * 60
        }
    }

    /// Australia/Sydney's most recent spring-forward day: 02:30 did not happen. It is refused (never moved to 03:30);
    /// 03:00 is then stored at exactly 03:00 daylight time.
    func testASkippedTimeIsRefusedAndNeverShifted() throws {
        let f = Fixture(id: "Australia/Sydney")
        let back = try XCTUnwrap(f.lastTransition(increases: true), "no spring-forward day in the last 400 days")
        try runDst(f, back: back) { log in
            self.openQuickLogTakenPane()
            self.setQuickLogTimeWheels(hour: "02", minute: "30")
            // 02:30 is before 04:00, so step back once to pin civil `back` (the spring-forward Sunday).
            self.stepQuickLogTakenDate(by: -1)
            let warning = self.app.descendants(matching: .any).matching(
                NSPredicate(format: "label BEGINSWITH %@ AND label ENDSWITH '. The clocks went forward'",
                            "02:30 did not happen on \(f.older(back))")
            ).firstMatch
            XCTAssertTrue(warning.waitForExistence(timeout: 5), "missing skipped-time refusal on \(f.older(back))")
            XCTAssertTrue(self.app.buttons["Choose another time"].exists && !self.app.buttons["Choose another time"].isEnabled,
                          "Use was enabled for a skipped time")
            XCTAssertTrue(((self.app.pickerWheels.element(boundBy: 0).value as? String) ?? "").hasPrefix("02"),
                          "the skipped hour was shifted")
            self.attach("hl-43-dst-gap-refused")
            self.setQuickLogTimeWheels(hour: "03", minute: "00")
            self.confirmQuickLogTimeChoice(expecting: "03:00")
            XCTAssertTrue(self.poll { log.exists && log.isEnabled })
            self.attach("hl-44-dst-gap-0300")
            // 03:00 local daylight time = 16:00 UTC the day before.
            return f.epochDay(back) * 86_400 + 3 * 3_600 - 11 * 3_600
        }
    }

    /// Steps Doses back to civil `back` in `f`'s zone, opens the missed-dose sheet, lets `pick` choose a time and return the
    /// instant it must store, saves, and checks the stored instant and that nothing else was written.
    private func runDst(_ f: Fixture, back: Int, pick: (XCUIElement) throws -> Int64) throws {
        app.launchEnvironment["TZ"] = f.zoneId
        let owned = Owned()
        let (_, biohack) = try liveStores(owned)
        let amount = String(format: "54.%03d", Int.random(in: 1...999))
        app.launch()
        tab("Doses")
        let date = app.buttons["date.label"]
        let localHour = f.calendar.component(.hour, from: Date())
        let journalTodayOffset = localHour < 4 ? -1 : 0
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(journalTodayOffset)) },
                      "Doses is not on journal today in \(f.zoneId): \(date.label)")
        let prev = app.buttons["date.prev"]
        let steps = journalTodayOffset - back
        for _ in 0..<steps { prev.tap() }
        XCTAssertTrue(poll { date.label.names(f.older(back)) }, "Doses did not reach \(f.older(back)): \(date.label)")
        let log = quickLogCommitButton(in: app)
        let before = try ids(biohack, "dose_logs")
        openCapture()
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5) && quickLogTakenRow.label == "Taken, No time")
        typeQuickLogFigure(in: app, amount: amount)
        XCTAssertFalse(log.isEnabled)
        openQuickLogTakenPane()
        XCTAssertTrue(inQuickLog(f.shortDate(back, todayOffset: journalTodayOffset)).waitForExistence(timeout: 5)
                      && !inQuickLog(f.shortDate(journalTodayOffset, todayOffset: journalTodayOffset)).exists,
                      "DST Taken pane did not show selected transition day \(f.shortDate(back, todayOffset: journalTodayOffset)) before resolving clock ambiguity")
        app.buttons["sheet.back"].tap()
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5))
        let expected = try pick(log)
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(before), [], "a row was written before Log")
        log.tap()
        assertSheetClosed("quickLog")
        let dose = try newId(biohack, "dose_logs", since: before, into: &owned.doses)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose)' AND dose_amount = \(amount)"), Int(expected))
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(poll { date.label.names(f.older(back)) }, "the save moved Doses' day")
    }

    // MARK: 5. Quick log's Taken date and time on the present sheet (Today's tray and Doses)

    /// Today → + → Log dose, and Doses → Log dose: opening means now; a date-only change saves nothing until the wheels
    /// are turned, and the stored row is that exact instant with the typed amount; a failed save keeps the pick and its
    /// retry stores one row; choosing Now again stamps the moment of Log; a same-day time is asked for explicitly, refused
    /// while still in the future, and 00:00 is today's own midnight; Cancel writes nothing; Undo removes only its own row.
    func testTakenDateNeedsAnExplicitTimeAndShowsTheDate() throws {
        let f = Fixture(localHour: 13)
        app.launchEnvironment["TZ"] = f.zoneId
        let owned = Owned()
        let (_, biohack) = try liveStores(owned)
        func mg(_ whole: Int) -> String {
            String(format: "%d.%02d%d", whole, Int.random(in: 1...99), Int.random(in: 1...9))
        }
        let log = quickLogCommitButton(in: app)
        app.launch()

        // Cancel: nothing written.
        let start = try ids(biohack, "dose_logs")
        openPresentQuickLog(fromToday: true)
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5) && quickLogTakenRow.label.contains("Now"),
                      "present Taken row did not default to Now: \(quickLogTakenRow.label)")
        typeQuickLogFigure(in: app, amount: mg(40))
        XCTAssertTrue(quickLogPreviewExists(), "no forecast preview on present QuickLogSheet")
        attach("tt-01-open-now")
        closeQuickLogSheet()
        assertSheetClosed("quickLog", "Cancel did not close the sheet")
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(start), [], "Cancel wrote a dose")

        // Date only: Use stays off until the wheels are turned, then stores exact 21:45 on D-2.
        // Fixed fractional input in this isolated scratch store for checking the D-2 21:45 to 23:00 forecast against
        // independently derived synthetic reference constants rather than mirroring production solver code.
        openPresentQuickLog(fromToday: true)
        let amount1 = "81.587"
        let expectedAmount1Value = 81.587
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5), "no Taken row on the present QuickLogSheet")
        typeQuickLogFigure(in: app, amount: amount1)
        let figureButton1 = app.descendants(matching: .any).matching(identifier: "quickLog.figure").firstMatch
            .buttons.matching(NSPredicate(format: "NOT (label BEGINSWITH 'Unit')")).firstMatch
        XCTAssertTrue(figureButton1.waitForExistence(timeout: 5), "quickLog.figure readout button missing before switching panes")
        let capturedFieldAmount1 = try XCTUnwrap(app.textFields["quickLog.amount"].value as? String,
                                                 "backing quickLog.amount field value missing before switching panes")
        let capturedFigureLabel1 = figureButton1.label
        XCTAssertEqual(capturedFieldAmount1, amount1,
                       "backing amount field does not match typed \(amount1) before switching panes")
        XCTAssertEqual(try XCTUnwrap(Double(capturedFieldAmount1)), expectedAmount1Value, accuracy: 1e-9,
                       "backing amount numeric value does not match typed \(expectedAmount1Value) before switching panes")
        XCTAssertEqual(capturedFigureLabel1, "\(amount1) mg",
                       "visible quickLog.figure label \(capturedFigureLabel1) does not match '\(amount1) mg' before switching panes")
        let capturedFigureNumber1 = try XCTUnwrap(Double(capturedFigureLabel1.replacingOccurrences(of: " mg", with: "")))
        XCTAssertEqual(capturedFigureNumber1, expectedAmount1Value, accuracy: 1e-9,
                       "visible quickLog.figure numeric value \(capturedFigureNumber1) does not match \(expectedAmount1Value)")
        openQuickLogTakenPane()
        selectQuickLogSetTimeTab()
        XCTAssertTrue(app.buttons["Choose a time"].exists && !app.buttons["Choose a time"].isEnabled,
                      "Set a time allowed Use before turning the wheels")
        stepQuickLogTakenDate(by: -2)
        XCTAssertTrue(contains(f.older(-2)).exists, "date line did not step to \(f.older(-2))")
        XCTAssertTrue(app.buttons["Choose a time"].exists && !app.buttons["Choose a time"].isEnabled,
                      "a date-only change enabled Use without turning the wheels")
        XCTAssertTrue(inQuickLog(f.shortDate(-2)).exists && !inQuickLog(f.shortDate(0)).exists
                      && !inQuickLog("Will be saved as").exists
                      && !quickLogRoot.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Use '")).firstMatch.exists,
                      "date-only state exposed a confirmed clock or lost \(f.shortDate(-2))")
        attach("tt-02-date-only")
        setQuickLogTimeWheels(hour: "21", minute: "45")
        XCTAssertTrue(contains("Will be saved as").waitForExistence(timeout: 5) && contains("21:45").exists)
        confirmQuickLogTimeChoice(expecting: "21:45")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        XCTAssertTrue(quickLogTakenRow.label.contains(f.older(-2)) && quickLogTakenRow.label.contains("21:45"),
                      "Taken row did not show chosen date and time: \(quickLogTakenRow.label)")
        XCTAssertEqual(app.textFields["quickLog.amount"].value as? String, amount1,
                       "changing Taken date to D-2 altered typed draft amount \(amount1) before commit")
        XCTAssertEqual(figureButton1.label, "\(amount1) mg",
                       "changing Taken date to D-2 altered visible figure readout \(figureButton1.label)")
        XCTAssertTrue(quickLogFooterContains("\(amount1) mg Caffeine") && log.label == "Log \(amount1) mg",
                      "commit summary or CTA lost typed amount \(amount1) after date change: \(log.label)")
        XCTAssertTrue(quickLogPreviewExists(), "no forecast preview for picked past time")
        // Synthetic reference values derived offline by direct decimal bisection on ln(ka / ke) / (ka - ke) = 0.75
        // for ka in 1 to 12 with 81.587 mg fasted oral caffeine, F = 0.99, and half-lives 2.5, 5.5, and 10.0 hours.
        // Central masses 75 minutes later at 23:00 bed are 60.8704, 70.6151, and 74.8859 mg, and the 70-minute and
        // 80-minute sample midpoints are 60.8474, 70.6054, and 74.8815 mg. Both round to 61, 71, and 75 mg.
        let expectedAddedMg = 71.0
        let expectedForecastLine = "Range at bed 61 to 75 mg est. This dose adds 71 mg est."
        XCTAssertEqual(quickLogPreview.value as? String, "\(f.shortDate(-2)), 21:45, \(amount1) mg")
        let previewLineD2 = quickLogForecastLine
        XCTAssertTrue(previewLineD2.waitForExistence(timeout: 5),
                      "quickLog.preview did not expose concrete projected mg est. readout for \(amount1) at D-2 21:45")
        let projectedD2Text = previewLineD2.label
        let projectedD2Mg = try XCTUnwrap(Self.parsedDoseAddsMg(from: projectedD2Text),
                                          "could not parse numeric mg est. addition from '\(projectedD2Text)'")
        XCTAssertGreaterThan(projectedD2Mg, 0,
                             "D-2 21:45 \(amount1) mg preview projected non-positive addition: \(projectedD2Text)")
        XCTAssertEqual(projectedD2Mg, expectedAddedMg, accuracy: 1e-9,
                       "D-2 21:45 preview numeric addition \(projectedD2Mg) did not match expected \(expectedAddedMg) mg")
        XCTAssertEqual(projectedD2Text, expectedForecastLine,
                       "D-2 21:45 preview label did not match expected forecast readout")
        attach("tt-04-full-collapsed")
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(start), [], "a row was written before Log")

        // A failed save says so and keeps the pick; the retry stores exactly one row.
        let lock = try heldLock(biohack)
        log.tap()
        XCTAssertTrue(quickLogProblemElement.waitForExistence(timeout: 30), "the failed save said nothing")
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(start), [], "the failed save wrote a row")
        XCTAssertTrue(quickLogTakenRow.label.contains("21:45"), "the failure lost the pick: \(quickLogTakenRow.label)")
        XCTAssertTrue(quickLogTakenRow.label.contains("\(f.shortDate(-2)), 21:45")
                      && quickLogFooterContains(f.shortDate(-2))
                      && !quickLogTakenRow.label.contains(f.shortDate(-1))
                      && !quickLogFooterContains(f.shortDate(-1)),
                      "failed save lost selected date \(f.shortDate(-2)) alongside 21:45: \(quickLogTakenRow.label)")
        attach("tt-05-failed")
        lock.release()
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        log.tap()
        assertSheetClosed("quickLog")
        let dose1 = try newId(biohack, "dose_logs", since: start, into: &owned.doses)
        try assertAmount(biohack, dose1, amount1)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose1)'"), Int(f.at(-2, 21, 45)),
                       "the dose is not the typed amount at 21:45 on \(f.iso(-2))")
        try evidence(biohack, "tt-date-only-explicit")

        // Back to the present: picking a past date/time and switching back to Now stamps the moment of Log.
        let before2 = try ids(biohack, "dose_logs")
        openPresentQuickLog(fromToday: true)
        let amount2 = mg(62)
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5), "no Taken row on the present QuickLogSheet")
        typeQuickLogFigure(in: app, amount: amount2)
        openQuickLogTakenPane()
        selectQuickLogSetTimeTab()
        stepQuickLogTakenDate(by: -1)
        XCTAssertTrue(inQuickLog(f.shortDate(-1)).exists && !inQuickLog(f.shortDate(-2)).exists
                      && !inQuickLog(f.shortDate(0)).exists
                      && !inQuickLog("Will be saved as").exists && !inQuickLog("21:45").exists
                      && app.buttons["Choose a time"].exists && !app.buttons["Choose a time"].isEnabled,
                      "stepping to second date \(f.shortDate(-1)) carried over a previous clock or lost the new date")
        setQuickLogTimeWheels(hour: "08", minute: "10")
        app.buttons["time.now"].tap()
        XCTAssertTrue(app.buttons["Use now"].waitForExistence(timeout: 5) && app.buttons["Use now"].isEnabled)
        app.buttons["Use now"].tap()
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5) && quickLogTakenRow.label.contains("Now"),
                      "choosing Now again did not restore Now: \(quickLogTakenRow.label)")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        XCTAssertTrue(quickLogPreviewExists(), "no preview back on Now")
        XCTAssertEqual(quickLogPreview.value as? String, "Preview of this dose now, \(amount2) mg")
        let previewLineNow = quickLogForecastLine
        XCTAssertTrue(previewLineNow.waitForExistence(timeout: 5),
                      "quickLog.preview did not expose concrete projected mg est. readout back on Now")
        let projectedNowMg = try XCTUnwrap(Self.parsedDoseAddsMg(from: previewLineNow.label),
                                           "could not parse Now numeric mg est. addition from '\(previewLineNow.label)'")
        XCTAssertTrue(projectedNowMg > 0 && projectedNowMg < projectedD2Mg,
                      "Now (\(amount2) mg at ~13:00) projection \(projectedNowMg) mg was not positive and strictly below D-2 21:45 \(projectedD2Mg) mg")
        XCTAssertEqual(try ids(biohack, "dose_logs"), before2, "Changing the forecast wrote a dose before Log")
        attach("tt-06-back-to-now")
        let tap2 = Int(Date().timeIntervalSince1970)
        log.tap()
        assertSheetClosed("quickLog")
        let dose2 = try newId(biohack, "dose_logs", since: before2, into: &owned.doses)
        try assertAmount(biohack, dose2, amount2)
        let taken2 = try XCTUnwrap(scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose2)'"))
        XCTAssertTrue(taken2 >= tap2 - 1 && taken2 <= Int(Date().timeIntervalSince1970) + 1, "now is not the time of Log: \(taken2) vs \(tap2)")

        // A same-day edit on Doses: asked for, unset before turning, a future time refused, 00:00 is today's own midnight.
        // Uses the exact same amount as `dose1` (logged on D-2 at 21:45) so both Undo rows share amount + compound and are
        // distinguished strictly by their full dated spoken labels and distinct operation IDs.
        let before3 = try ids(biohack, "dose_logs")
        openPresentQuickLog(fromToday: false)
        let amount3 = amount1
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5), "no Taken row on the present QuickLogSheet")
        typeQuickLogFigure(in: app, amount: amount3)
        openQuickLogTakenPane()
        XCTAssertTrue(app.buttons["time.now"].exists && app.buttons["time.set"].exists, "no choice of Now or Set a time on today")
        selectQuickLogSetTimeTab()
        XCTAssertTrue(app.buttons["Choose a time"].exists && !app.buttons["Choose a time"].isEnabled,
                      "same-day Set a time enabled Use before turning")
        // Pin civil today explicitly (`Previous day` -> `Next day` sets `dateIsSet = true` on civil today), then verify 23:59 is refused as ahead.
        stepQuickLogTakenDate(by: -1)
        stepQuickLogTakenDate(by: 1)
        setQuickLogTimeWheels(hour: "23", minute: "59")
        XCTAssertTrue(contains("23:59 has not happened yet").waitForExistence(timeout: 5), "future same-day time was not refused")
        XCTAssertTrue(app.buttons["Choose another time"].exists && !app.buttons["Choose another time"].isEnabled,
                      "Use was enabled for a future time")
        attach("tt-07-future-refused")
        setQuickLogTimeWheels(hour: "00", minute: "00")
        XCTAssertTrue(contains("Will be saved as").waitForExistence(timeout: 5) && contains("00:00").exists)
        confirmQuickLogTimeChoice(expecting: "00:00")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        XCTAssertTrue(quickLogPreviewExists(), "no preview for today's midnight")
        attach("tt-08-midnight")
        log.tap()
        assertSheetClosed("quickLog")
        let dose3 = try newId(biohack, "dose_logs", since: before3, into: &owned.doses)
        try assertAmount(biohack, dose3, amount3)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose3)'"), Int(f.at(0, 0, 0)))
        try evidence(biohack, "tt-same-day-midnight")

        // Equal-amount doses on different days (`dose3` at 00:00 on D0 vs `dose1` at 21:45 on D-2) expose distinct full
        // spoken Undo labels and distinct operation IDs, while `dose2` ("Now") keeps the plain undated spoken Undo label.
        let expectedUndo3 = "Undo Logged \(amount3) mg Caffeine at 00:00 on \(f.shortDate(0))"
        let expectedUndo2 = "Undo Logged \(amount2) mg Caffeine"
        let expectedUndo1 = "Undo Logged \(amount1) mg Caffeine at 21:45 on \(f.shortDate(-2))"
        let undo3 = undoButton(labeled: expectedUndo3)
        let undo2 = undoButton(labeled: expectedUndo2)
        let undo1 = undoButton(labeled: expectedUndo1)
        XCTAssertTrue(revealOnDosesPage(in: app, undo3, timeout: 10), "no Undo labeled '\(expectedUndo3)'")
        let undo3Id = undo3.identifier
        XCTAssertEqual(undo3.label, expectedUndo3)
        XCTAssertTrue(revealOnDosesPage(in: app, undo2, timeout: 10), "no Now Undo labeled '\(expectedUndo2)'")
        XCTAssertEqual(undo2.label, expectedUndo2)
        XCTAssertTrue(revealOnDosesPage(in: app, undo1, timeout: 10), "no sibling Undo labeled '\(expectedUndo1)'")
        let undo1Id = undo1.identifier
        XCTAssertEqual(undo1.label, expectedUndo1)
        XCTAssertTrue(undo3Id.hasPrefix("undo.") && undo1Id.hasPrefix("undo.") && undo3Id != undo1Id,
                      "equal-amount dated Undo controls did not carry distinct operation IDs: \(undo3Id) vs \(undo1Id)")
        XCTAssertTrue(revealOnDosesPage(in: app, undo3, timeout: 10))
        attach("tt-09-undo")
        undo3.tap()
        XCTAssertTrue(poll { try self.scalar(biohack, "SELECT count(*) FROM dose_logs WHERE id = '\(dose3)'") == 0 },
                      "Undo did not remove the tapped 00:00 dose \(dose3)")
        XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs WHERE id = '\(dose1)' AND dose_amount = \(amount1) AND takenAt = \(Int(f.at(-2, 21, 45)))"), 1,
                       "Undo removed or altered the equal-amount sibling dose \(dose1) on D-2")
        XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs WHERE id = '\(dose2)'"), 1,
                       "Undo removed the Now sibling dose \(dose2)")
        XCTAssertTrue(poll { !self.app.buttons[undo3Id].exists }, "tapped Undo row \(undo3Id) did not clear")
        XCTAssertTrue(revealOnDosesPage(in: app, app.buttons[undo1Id], timeout: 5),
                      "equal-amount sibling Undo row \(undo1Id) disappeared")
        try evidence(biohack, "tt-after-undo")
    }

    /// New York's fall-back day from Today's Quick log: 01:30 asks First or Second and stores the chosen
    /// one; Sydney's spring-forward 02:30 is refused (never shifted to 03:30) and 03:00 is stored exactly.
    func testTakenRepeatedTimeAsksWhichOne() throws {
        let f = Fixture(id: "America/New_York")
        let back = try XCTUnwrap(f.lastTransition(increases: false))
        try runTakenDst(f, back: back) { log in
            self.setQuickLogTimeWheels(hour: "01", minute: "30")
            let warning = self.app.descendants(matching: .any).matching(
                NSPredicate(format: "label BEGINSWITH %@ AND label ENDSWITH '. Choose which one'",
                            "01:30 happened twice on \(f.older(back))")
            ).firstMatch
            XCTAssertTrue(warning.waitForExistence(timeout: 5), "missing repeated-time warning on \(f.older(back))")
            let chooseWhich = self.app.buttons["Choose which one"]
            let visibleButtons = self.app.buttons.allElementsBoundByIndex
                .map { "\($0.label)[enabled=\($0.isEnabled)]" }
                .joined(separator: ", ")
            XCTAssertTrue(chooseWhich.waitForExistence(timeout: 2),
                          "Taken footer did not switch to 'Choose which one' on \(f.older(back)): \(visibleButtons)")
            XCTAssertFalse(chooseWhich.isEnabled,
                           "Use was enabled before choosing which 01:30 on \(f.older(back)): \(visibleButtons)")
            XCTAssertTrue(self.app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'The first time'")).firstMatch.exists)
            self.attach("tt-11-fold-ask")
            _ = try self.chooseQuickLogOccurrence("first")
            let second = try self.chooseQuickLogOccurrence("second")
            self.confirmQuickLogTimeChoice(expecting: "01:30 (the second time)", selected: second)
            XCTAssertTrue(self.poll { log.exists && log.isEnabled })
            XCTAssertTrue(self.quickLogPreviewExists(), "no preview after choosing the second 01:30")
            XCTAssertTrue(log.label.hasSuffix("01:30 (the second time)"))
            let preview = self.quickLogPreview.value as? String
            XCTAssertTrue(preview?.contains("01:30 (the second time)") == true, "Dose preview read \(preview ?? "nothing")")
            self.attach("tt-12-fold-second")
            return f.epochDay(back) * 86_400 + 6 * 3_600 + 30 * 60
        }
    }

    func testTakenSkippedTimeIsRefusedAndNeverShifted() throws {
        let f = Fixture(id: "Australia/Sydney")
        let back = try XCTUnwrap(f.lastTransition(increases: true))
        try runTakenDst(f, back: back) { log in
            self.setQuickLogTimeWheels(hour: "02", minute: "30")
            let warning = self.app.descendants(matching: .any).matching(
                NSPredicate(format: "label BEGINSWITH %@ AND label ENDSWITH '. The clocks went forward'",
                            "02:30 did not happen on \(f.older(back))")
            ).firstMatch
            XCTAssertTrue(warning.waitForExistence(timeout: 5), "missing skipped-time refusal on \(f.older(back))")
            XCTAssertTrue(self.app.buttons["Choose another time"].exists && !self.app.buttons["Choose another time"].isEnabled,
                          "Use was enabled for a skipped time")
            XCTAssertTrue(((self.app.pickerWheels.element(boundBy: 0).value as? String) ?? "").hasPrefix("02"),
                          "the skipped hour was moved")
            self.attach("tt-13-gap-refused")
            self.setQuickLogTimeWheels(hour: "03", minute: "00")
            self.confirmQuickLogTimeChoice(expecting: "03:00")
            XCTAssertTrue(self.poll { log.exists && log.isEnabled })
            XCTAssertTrue(self.quickLogPreviewExists(), "no preview for 03:00 after the gap")
            return f.epochDay(back) * 86_400 + 3 * 3_600 - 11 * 3_600
        }
    }

    /// Before 04:00 the present sheet's Taken date picker starts on civil today (`PkLocalDate(epochSec: now, zone: zone)`)
    /// so stepping back 1 day reaches civil D-1, and 23:30 there is D-1's own 23:30.
    func testTakenBeforeFourUsesTheCivilDate() throws {
        let f = Fixture(localHour: 2)
        app.launchEnvironment["TZ"] = f.zoneId
        let owned = Owned()
        let (_, biohack) = try liveStores(owned)
        let amount = String(format: "57.%03d", Int.random(in: 1...999))
        let log = quickLogCommitButton(in: app)
        app.launch()
        let before = try ids(biohack, "dose_logs")
        openPresentQuickLog(fromToday: true)
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5) && quickLogTakenRow.label.contains("Now"))
        typeQuickLogFigure(in: app, amount: amount)
        openQuickLogTakenPane()
        selectQuickLogSetTimeTab()
        XCTAssertTrue(contains(f.older(0)).exists, "Taken date before 04:00 did not start on civil today \(f.older(0))")
        stepQuickLogTakenDate(by: -1)
        XCTAssertTrue(contains(f.older(-1)).exists, "one step back before 04:00 did not reach civil D-1 \(f.older(-1))")
        setQuickLogTimeWheels(hour: "23", minute: "30")
        confirmQuickLogTimeChoice(expecting: "23:30")
        XCTAssertTrue(poll { log.exists && log.isEnabled })
        XCTAssertTrue(quickLogPreviewExists(), "no preview for D-1 23:30 before 04:00")
        attach("tt-14-before-four")
        log.tap()
        assertSheetClosed("quickLog")
        let dose = try newId(biohack, "dose_logs", since: before, into: &owned.doses)
        try assertAmount(biohack, dose, amount)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose)'"), Int(f.at(-1, 23, 30)))
        try evidence(biohack, "tt-before-four")
    }

    private func runTakenDst(_ f: Fixture, back: Int, pick: (XCUIElement) throws -> Int64) throws {
        app.launchEnvironment["TZ"] = f.zoneId
        let owned = Owned()
        let (_, biohack) = try liveStores(owned)
        let amount = String(format: "82.%03d", Int.random(in: 1...999))
        let log = quickLogCommitButton(in: app)
        app.launch()
        let before = try ids(biohack, "dose_logs")
        openPresentQuickLog(fromToday: true)
        pickQuickLogCompound(in: app, named: "Caffeine")
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5), "no Taken row on the present QuickLogSheet")
        typeQuickLogFigure(in: app, amount: amount)
        openQuickLogTakenPane()
        selectQuickLogSetTimeTab()
        stepQuickLogTakenDate(by: back)
        XCTAssertTrue(app.buttons["Choose a time"].exists && !app.buttons["Choose a time"].isEnabled,
                      "stepping to \(f.older(back)) enabled Use without turning the wheels")
        let expected = try pick(log)
        XCTAssertEqual(try ids(biohack, "dose_logs").subtracting(before), [], "a row was written before Log")
        log.tap()
        assertSheetClosed("quickLog")
        let dose = try newId(biohack, "dose_logs", since: before, into: &owned.doses)
        try assertAmount(biohack, dose, amount)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(dose)'"), Int(expected))
        try evidence(biohack, "tt-dst-\(f.iso(back))")
    }

    // MARK: Present sheet helpers

    /// The stored row carries exactly the typed amount (a stray tap on the ruler or a multiplier would change it).
    private func assertAmount(_ path: String, _ id: String, _ amount: String, file: StaticString = #filePath, line: UInt = #line) throws {
        let stored = "takenAt=\(try scalar(path, "SELECT takenAt FROM dose_logs WHERE id = '\(id)'").map(String.init) ?? "-") "
            + "amount×1000=\(try scalar(path, "SELECT CAST(round(dose_amount * 1000) AS INTEGER) FROM dose_logs WHERE id = '\(id)'").map(String.init) ?? "-")"
        XCTAssertEqual(try scalar(path, "SELECT count(*) FROM dose_logs WHERE id = '\(id)' AND dose_amount = \(amount)"), 1,
                       "dose \(id) does not carry the typed amount \(amount): \(stored)", file: file, line: line)
    }


    /// Opens the present Quick log from the capture bar, over Today or over Journal's Doses.
    private func openPresentQuickLog(fromToday: Bool) {
        tab(fromToday ? "Today" : "Doses")
        openCapture()
        XCTAssertTrue(app.descendants(matching: .any)["screen.quickLog"].waitForExistence(timeout: 10))
        if let mode = app.buttons["capture.mode.dose"].exists ? app.buttons["capture.mode.dose"] : nil, !mode.isSelected {
            mode.tap()
        }
    }

    private var quickLogRoot: XCUIElement {
        app.descendants(matching: .any).matching(identifier: "screen.quickLog").firstMatch
    }

    private func inQuickLog(_ fragment: String) -> XCUIElement {
        quickLogRoot.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
    }

    /// Parses the numeric `<X>` value from `"…This dose adds <X> mg est."` without substring matching on `"0 mg est."`.
    private static func parsedDoseAddsMg(from line: String) -> Double? {
        guard let prefixRange = line.range(of: "This dose adds "),
              let suffixRange = line.range(of: " mg est.", range: prefixRange.upperBound..<line.endIndex) else {
            return nil
        }
        let raw = line[prefixRange.upperBound..<suffixRange.lowerBound]
            .replacingOccurrences(of: ",", with: "")
            .trimmingCharacters(in: .whitespaces)
        return Double(raw)
    }

    private var quickLogTakenRow: XCUIElement {
        app.buttons["capture.takenRow"]
    }

    private var quickLogProblemElement: XCUIElement {
        let container = quickLogRoot.descendants(matching: .any).matching(identifier: "quickLog.footer").firstMatch
        return container.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH 'Not saved'")).firstMatch
    }

    private func quickLogFooterContains(_ text: String) -> Bool {
        let container = quickLogRoot.descendants(matching: .any).matching(identifier: "quickLog.footer").firstMatch
        return container.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch.exists
    }

    private var quickLogPreview: XCUIElement {
        quickLogRoot.scrollViews["sheet.scroll"].descendants(matching: .any).matching(identifier: "quickLog.preview").firstMatch
    }

    // QuickLogSheet presents the forecast sentence beside the chart in the same scrolling form.
    private var quickLogForecastLine: XCUIElement {
        quickLogRoot.scrollViews["sheet.scroll"].staticTexts.matching(
            NSPredicate(format: "label BEGINSWITH 'Range at bed ' AND label CONTAINS 'This dose adds ' AND label ENDSWITH ' mg est.'")
        ).firstMatch
    }

    private func quickLogPreviewExists() -> Bool {
        let preview = quickLogPreview
        if preview.waitForExistence(timeout: 5) { return true }
        for _ in 0..<4 where !preview.exists { app.swipeDown() }
        return preview.waitForExistence(timeout: 3)
    }

    private func openQuickLogTakenPane(file: StaticString = #filePath, line: UInt = #line) {
        revealQuickLogTakenRow(in: app, file: file, line: line).tap()
    }

    private func selectQuickLogSetTimeTab(file: StaticString = #filePath, line: UInt = #line) {
        let setTab = app.buttons["time.set"]
        XCTAssertTrue(setTab.waitForExistence(timeout: 5) && setTab.isHittable,
                      "Set a time tab missing on Taken pane", file: file, line: line)
        if !setTab.isSelected { setTab.tap() }
    }

    private func setQuickLogTimeWheels(hour: String, minute: String,
                                       file: StaticString = #filePath, line: UInt = #line) {
        let hourWheel = app.pickerWheels.element(boundBy: 0)
        let minuteWheel = app.pickerWheels.element(boundBy: 1)
        XCTAssertTrue(hourWheel.waitForExistence(timeout: 5) && minuteWheel.exists,
                      "GooseTimePicker wheels missing", file: file, line: line)
        adjustQuickLogTimeWheel(minuteWheel, to: minute, forceTurn: true, file: file, line: line)
        adjustQuickLogTimeWheel(hourWheel, to: hour, forceTurn: true, file: file, line: line)
        adjustQuickLogTimeWheel(minuteWheel, to: minute, file: file, line: line)
        if !quickLogTimeWheelMatches(hourWheel, digits: hour) {
            adjustQuickLogTimeWheel(hourWheel, to: hour, file: file, line: line)
        }
        assertQuickLogTimeWheel(hourWheel, matches: hour, name: "hour", file: file, line: line)
        assertQuickLogTimeWheel(minuteWheel, matches: minute, name: "minute", file: file, line: line)
    }

    private func stepQuickLogTakenDate(by delta: Int, file: StaticString = #filePath, line: UInt = #line) {
        guard delta != 0 else { return }
        let id = delta < 0 ? "time.prevDay" : "time.nextDay"
        let label = delta < 0 ? "Previous day" : "Next day"
        let button = app.buttons[id]
        XCTAssertTrue(button.waitForExistence(timeout: 5), "\(label) button (\(id)) missing on Taken pane", file: file, line: line)
        XCTAssertEqual(button.label, label, "Taken step button \(id) lost spoken label", file: file, line: line)
        for _ in 0..<4 where !button.isHittable {
            let vp = viewport
            let up = button.frame.maxY > vp.maxY
            let distance: CGFloat = up
                ? min(220, max(48, button.frame.maxY - vp.maxY + 36))
                : min(220, max(48, vp.minY - button.frame.minY + 36))
            dragForm(up: up, distance: distance)
        }
        XCTAssertTrue(button.isHittable, "\(label) button not hittable on Taken pane", file: file, line: line)
        for _ in 0..<abs(delta) { button.tap() }
    }

    /// A drag over the wheels can leave Use enabled for a different minute. Stop before accepting it.
    private func chooseQuickLogOccurrence(_ which: String, file: StaticString = #filePath, line: UInt = #line) throws -> XCUIElement {
        let clock = "01:30 (the \(which) time)"
        let choice = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "The \(which) time")).firstMatch
        scrollSheetTo(choice)
        let row = try XCTUnwrap(choice.exists && choice.isHittable ? choice : nil, "No choice of \(clock)", file: file, line: line)
        row.tap()
        let use = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Use ' AND label ENDSWITH %@", clock)).firstMatch
        return try XCTUnwrap(use.waitForExistence(timeout: 5) && use.isEnabled ? use : nil,
                             "Use did not confirm \(clock)", file: file, line: line)
    }

    private func confirmQuickLogTimeChoice(expecting clock: String, selected: XCUIElement? = nil,
                                           file: StaticString = #filePath, line: UInt = #line) {
        let useButton = selected ?? app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Use ' AND label != 'Use now'")).firstMatch
        XCTAssertTrue(useButton.waitForExistence(timeout: 5) && useButton.isEnabled,
                      "Use time button did not activate for \(clock)", file: file, line: line)
        useButton.tap()
        XCTAssertTrue(quickLogTakenRow.waitForExistence(timeout: 5) && quickLogTakenRow.label.contains(clock),
                      "Taken row did not reflect \(clock): \(quickLogTakenRow.label)", file: file, line: line)
    }

    private func closeQuickLogSheet() {
        let close = app.buttons["sheet.close"].firstMatch
        if close.exists && close.isHittable {
            close.tap()
        } else {
            closeSheet()
        }
        let discard = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Discard'")).firstMatch
        if discard.waitForExistence(timeout: 1.5) && discard.isHittable {
            discard.tap()
        }
    }

    private func undoButton(labeled fullLabel: String) -> XCUIElement {
        app.buttons.matching(
            NSPredicate(format: "identifier BEGINSWITH 'undo.' AND label == %@", fullLabel)
        ).firstMatch
    }

    private var captureBar: XCUIElement { app.buttons["capture.bar"] }
    /// What the open capture sheet calls itself.
    private var sheetTitle: String {
        let header = app.descendants(matching: .any)["capture.header"]
        if header.exists && !header.label.isEmpty { return header.label }
        for title in ["Past dose", "Log dose", "Log missed meal", "Capture a meal"] {
            if app.staticTexts[title].exists { return title }
        }
        return ""
    }

    /// Opens the capture sheet for the day and page now showing, once the bar has that day's data.
    private func openCapture(file: StaticString = #filePath, line: UInt = #line) {
        let bar = captureBar
        XCTAssertTrue(poll(within: 30) { bar.exists && bar.isEnabled && bar.isHittable }, "the capture bar is not ready", file: file, line: line)
        bar.tap()
    }

    private var viewport: CGRect {
        let scroll = app.scrollViews["sheet.scroll"].firstMatch
        if scroll.exists && !scroll.frame.isEmpty { return scroll.frame }
        return app.windows.firstMatch.frame.insetBy(dx: 0, dy: 140)
    }

    /// With `GOOSE_UITEST_EVIDENCE` set (a host directory, outside the repository), a consistent copy of the store.
    private func evidence(_ path: String, _ name: String) throws {
        guard let dir = ProcessInfo.processInfo.environment["GOOSE_UITEST_EVIDENCE"], !dir.isEmpty else { return }
        let out = "\(dir)/\(name)-\(Int(Date().timeIntervalSince1970)).sqlite"
        try execute(path, "VACUUM INTO '\(out.replacingOccurrences(of: "'", with: "''"))'")
    }

    // MARK: Sheet helpers

    /// The `kind` sheet ("quickLog" or "capture") actually closed after a save: its own Log button is gone from the
    /// hierarchy (the page's buttons stay in the hierarchy under a modal sheet, so their existence proves nothing).
    /// An error the sheet shows instead fails the test with its text.
    private func assertSheetClosed(_ kind: String, _ message: String = "the sheet did not close after the save",
                                   file: StaticString = #filePath, line: UInt = #line) {
        let log = kind == "quickLog"
            ? app.descendants(matching: .any).matching(identifier: "quickLog.commit").firstMatch
            : app.buttons["\(kind).log"]
        let error = kind == "quickLog" ? quickLogProblemElement : app.staticTexts["\(kind).error"]
        let closed = poll(within: 15) { !log.exists && self.captureBar.exists }
        if error.exists { XCTFail("\(message): the sheet says \"\(error.label)\"", file: file, line: line); return }
        if kind == "quickLog", !closed {
            attach("quick-log-dismissal-failure")
            let state = log.exists ? "Log enabled \(log.isEnabled)" : "Log absent"
            XCTFail("\(message). \(state), capture bar present \(captureBar.exists)", file: file, line: line)
            return
        }
        XCTAssertTrue(closed && !log.exists, message, file: file, line: line)
    }

    private func closeSheet() {
        for id in ["quickLog.close", "capture.log.close", "Close", "Cancel"] {
            let btn = app.buttons[id].firstMatch
            if btn.exists && btn.isHittable { btn.tap(); return }
        }
        app.buttons["Cancel"].firstMatch.tap()
    }

    /// Core-14 numeric time field adapter (`entry.hour` / `entry.minute`) replacing legacy `UIPickerView` wheels.
    @MainActor
    private struct TimeFieldControl {
        let element: XCUIElement
        let test: GoosePastDayLogUITests
        var label: String { element.label }
        var value: Any? { element.value }
        var exists: Bool { element.exists }
        var isHittable: Bool { element.isHittable }
        func adjust(toPickerWheelValue next: String) {
            test.scrollSheetTo(element, maxSteps: 8)
            XCTAssertTrue(element.waitForExistence(timeout: 5), "time field missing")
            element.tap()
            let cur = (element.value as? String ?? "")
            if !cur.isEmpty && cur != "Hour" && cur != "Minute" {
                element.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: max(cur.count, 3)))
            }
            element.typeText(next)
            test.dismissKeyboard()
        }
        func swipeUp() { element.swipeUp() }
    }

    /// The hour (0) or minute (1) numeric field of the open sheet (`entry.hour` / `entry.minute`).
    private func wheel(_ index: Int) -> TimeFieldControl {
        let id = index == 0 ? "entry.hour" : "entry.minute"
        let field = app.textFields[id]
        if !field.exists {
            let picker = app.pickerWheels.element(boundBy: index)
            if picker.exists { return TimeFieldControl(element: picker, test: self) }
        }
        XCTAssertTrue(field.waitForExistence(timeout: 5), "no time field \(id)")
        return TimeFieldControl(element: field, test: self)
    }

    /// Puts the keyboard away with the sheet's pinned Done control, which is there while a field has the keyboard.
    private func dismissKeyboard() {
        let done = app.buttons["entry.keyboardDone"]
        if !done.exists && app.keyboards.element.exists {
            _ = poll(within: 0.6, { done.exists || !self.app.keyboards.element.exists })
        }
        if done.exists {
            XCTAssertTrue(poll(within: 1.5, { done.isHittable }),
                          "entry.keyboardDone was not hittable: \(done.exists ? "\(done.frame)" : "missing")")
            if done.isHittable { done.tap() }
        }
        XCTAssertTrue(poll { !done.exists && !self.app.keyboards.element.exists }, "the keyboard stayed up")
    }

    /// Brings the Core-14 time fields (`entry.hour` / `entry.minute`) into view.
    private func revealWheels() {
        dismissKeyboard()
        let field = app.textFields["entry.hour"]
        scrollSheetTo(field, maxSteps: 10)
        if !field.isHittable { attach("wheels-out-of-reach") }
        XCTAssertTrue(field.isHittable, "the time fields are out of reach")
    }

    /// Taps `field` and waits until it holds the keyboard focus: a tap that lands while the form is still settling from
    /// the previous field's keyboard can be swallowed, so it is tapped again (at most three taps, then the test fails).
    private func focus(_ id: String) {
        let field = app.textFields[id]
        // The keyboard is put away first (the header's Done), so a keyboard that comes up belongs to this tap: the field
        // took the focus.
        dismissKeyboard()
        // Putting the keyboard away can move the scrolling zone; bring the field back (drags on plain text only).
        reach(id)
        let keyboardWasUp = app.keyboards.element.exists
        for _ in 0..<3 {
            field.tap()
            if poll(within: 2, { (field.value(forKey: "hasKeyboardFocus") as? Bool) == true
                || (!keyboardWasUp && self.app.keyboards.element.exists) }) { return }
        }
        XCTFail("\(id) never took the keyboard focus")
    }

    private func fillMeal(name: String, kcal: String, caffeine: String) {
        // Caffeine expands inline below the meal's time fields.
        XCTAssertTrue(app.textFields["capture.name"].waitForExistence(timeout: 10), "the meal sheet did not open")
        focus("capture.name")
        app.textFields["capture.name"].typeText(name)
        focus("capture.kcal")
        app.textFields["capture.kcal"].typeText(kcal)
        if !caffeine.isEmpty {
            dismissKeyboard()
            let options = app.buttons["capture.options"]
            scrollSheetTo(options, maxSteps: 8)
            XCTAssertTrue(options.isHittable, "Macros tab (capture.options) is out of reach")
            options.tap()
            focus("capture.caffeine")
            app.textFields["capture.caffeine"].typeText(caffeine)
            dismissKeyboard()
            reach("capture.caffeine")
            XCTAssertEqual(app.textFields["capture.caffeine"].value as? String, caffeine, "the caffeine is not what was typed")
            scrollSheetTo(options)
            options.tap()
            XCTAssertTrue(poll { !self.app.textFields["capture.caffeine"].exists }, "Macros did not collapse")
        } else {
            dismissKeyboard()
        }
        // The form holds exactly what was typed (a stray preset tap or key would show here, before any save).
        reach("capture.name")
        XCTAssertEqual(app.textFields["capture.name"].value as? String, name, "the meal name is not what was typed")
        reach("capture.kcal")
        XCTAssertEqual(app.textFields["capture.kcal"].value as? String, kcal, "the kcal is not what was typed")
    }

    /// Scrolls `sheet.scroll` toward `element` without dragging downward past `contentOffset.y == 0` (which would interactively dismiss `.sheet`).
    private func scrollSheetTo(_ element: XCUIElement, maxSteps: Int = 10) {
        for _ in 0..<maxSteps {
            let vp = viewport
            let keyboard = app.keyboards.element
            let bottom = keyboard.exists ? min(vp.maxY, keyboard.frame.minY - 8) : vp.maxY
            let top = vp.minY + 8
            if element.exists && element.isHittable && element.frame.minY >= vp.minY && element.frame.maxY <= bottom + 4 {
                return
            }
            if !element.exists {
                dragForm(up: true, distance: 240)
            } else if element.frame.maxY > bottom {
                let needed = min(280, max(72, element.frame.maxY - bottom + 48))
                dragForm(up: true, distance: needed)
            } else if element.frame.minY < top {
                let needed = min(220, max(36, top - element.frame.minY + 24))
                dragForm(up: false, distance: needed)
            } else {
                dragForm(up: true, distance: 80)
            }
        }
    }

    /// Drags from the scrolling zone's outer margin, clear of the native wheels' touch area and the chips.
    private func dragForm(up: Bool, distance: CGFloat = 300) {
        let window = app.windows.firstMatch.frame
        let keyboard = app.keyboards.element
        let vp = viewport
        let bottom = min(keyboard.exists ? keyboard.frame.minY : window.maxY, vp.isEmpty ? window.maxY : vp.maxY)
        let top = vp.isEmpty ? window.minY + 140 : vp.minY
        let inset = 12.0
        let from = up ? bottom - inset : top + inset
        let travel = min(distance, max(0, bottom - top - 2 * inset))
        XCTAssertGreaterThan(travel, 20, "the scrolling zone has no room for a drag")
        let origin = app.windows.firstMatch.coordinate(withNormalizedOffset: CGVector(dx: 0, dy: 0))
        let start = origin.withOffset(CGVector(dx: 6, dy: from - window.minY))
        start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: up ? -travel : travel)),
                    withVelocity: .slow, thenHoldForDuration: 0.1)
    }


    /// Brings the text field `id` on screen: down the form while it is not yet built (it sits below), else toward it.
    private func reach(_ id: String) {
        let field = app.textFields[id]
        scrollSheetTo(field, maxSteps: 12)
        XCTAssertTrue(field.exists && field.isHittable, "\(id) is out of reach")
    }

    // MARK: Fixture rows

    private static func dose(_ id: String, _ compound: String, _ name: String, _ mg: Double, _ halfLife: Double, _ at: Int64) -> String {
        let payload = "{\"id\":\"\(id)\",\"compoundId\":\"\(compound)\",\"compoundName\":\"\(name)\",\"doseMg\":\(mg),"
            + "\"takenAtEpochSec\":\(at),\"halfLifeHours\":\(halfLife),\"doseAmount\":\(mg),\"doseUnit\":\"MG\",\"route\":\"ORAL\","
            + "\"formulation\":\"IMMEDIATE_RELEASE\",\"fedState\":\"AUTO\",\"doseUnknown\":false,\"sourceKind\":\"MANUAL\",\"userModified\":false}"
        return "('\(id)', \(at), '\(payload)', \(mg), 'MG', 'ORAL', 'IMMEDIATE_RELEASE', 'AUTO', 0, '', 'MANUAL', 0)"
    }


    // MARK: Store helpers

    /// A writer lock another connection holds (`BEGIN IMMEDIATE`), as a contending writer would; reads still go through.
    private final class Lock {
        private var db: OpaquePointer?
        init(_ path: String) throws {
            guard sqlite3_open(path, &db) == SQLITE_OK, sqlite3_exec(db, "BEGIN IMMEDIATE", nil, nil, nil) == SQLITE_OK else {
                throw NSError(domain: "sqlite", code: 3)
            }
        }
        func release() {
            guard db != nil else { return }
            sqlite3_exec(db, "COMMIT", nil, nil, nil)
            sqlite3_close(db)
            db = nil
        }
        deinit { if db != nil { release() } }
    }

    /// A writer lock that is released on any exit too (a stopped test unwinds without running Swift deinitializers).
    private func heldLock(_ path: String) throws -> Lock {
        let lock = try Lock(path)
        addTeardownBlock { lock.release() }
        return lock
    }

    private func execute(_ path: String, _ sql: String) throws {
        var db: OpaquePointer?
        guard sqlite3_open(path, &db) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 1) }
        defer { sqlite3_close(db) }
        sqlite3_busy_timeout(db, 5_000)
        guard sqlite3_exec(db, sql, nil, nil, nil) == SQLITE_OK else {
            throw NSError(domain: "sqlite", code: 4, userInfo: [NSLocalizedDescriptionKey: String(cString: sqlite3_errmsg(db))])
        }
    }

    private func scalar(_ path: String, _ sql: String) throws -> Int? {
        var db: OpaquePointer?
        guard sqlite3_open(path, &db) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 1) }
        defer { sqlite3_close(db) }
        sqlite3_busy_timeout(db, 5_000)
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 2) }
        defer { sqlite3_finalize(statement) }
        return sqlite3_step(statement) == SQLITE_ROW ? Int(sqlite3_column_int64(statement, 0)) : nil
    }

    private func ids(_ path: String, _ table: String) throws -> Set<String> {
        var db: OpaquePointer?
        guard sqlite3_open(path, &db) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 1) }
        defer { sqlite3_close(db) }
        sqlite3_busy_timeout(db, 5_000)
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, "SELECT id FROM \(table)", -1, &statement, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 2) }
        defer { sqlite3_finalize(statement) }
        var out = Set<String>()
        while sqlite3_step(statement) == SQLITE_ROW { out.insert(String(cString: sqlite3_column_text(statement, 0))) }
        return out
    }

    private func poll(within seconds: TimeInterval, _ ok: () throws -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(seconds)
        repeat {
            if (try? ok()) == true { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        return false
    }

    private func poll(_ ok: () throws -> Bool) -> Bool {
        for _ in 0..<50 {
            if (try? ok()) == true { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        }
        return false
    }

    private func bootLiveStoresSession() {
        app.launch()
        tab("More")
        setDemo(false)
        tab("Today")
    }

    private func biohackDatabase(timeout: TimeInterval = 10) -> String? {
        let path = scratchStoreDir.appendingPathComponent("goose_biohack.sqlite").path
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            if FileManager.default.fileExists(atPath: path) { return path }
            RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        } while Date() < deadline
        return nil
    }

    private func waitForLiveDatabase(timeout: TimeInterval = 20) -> String? {
        let path = scratchStoreDir.appendingPathComponent("whoop.sqlite").path
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            if FileManager.default.fileExists(atPath: path) { return path }
            RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        } while Date() < deadline
        return nil
    }

    // MARK: UI helpers

    /// A Doses stack row (its button label starts with the compound's name; an Undo row's starts with "Undo").
    private func stackRow(_ name: String) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", name)).firstMatch
    }

    private func contains(_ fragment: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
    }

    private func tab(_ title: String) {
        let segment = title == "Doses" || title == "Food"
        let doorId = segment ? "tab.journal" : "tab.\(title.lowercased())"
        let button = app.buttons[doorId]
        if !button.waitForExistence(timeout: 2) && app.setupConsent.waitForExistence(timeout: 5) {
            app.acceptSetupAndSkip()
        }
        XCTAssertTrue(button.waitForExistence(timeout: 10), title)
        if !(segment && button.isSelected) { button.tap() }
        guard segment else { return }
        let choice = app.buttons["journal.segment.\(title.lowercased())"]
        if !(choice.exists && choice.isHittable) { scrollDosesPageToTop(in: app) }
        XCTAssertTrue(choice.waitForExistence(timeout: 10), title)
        choice.tap()
    }

    private func setDemo(_ on: Bool) {
        app.setSample(on)
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 20), "no pages after the switch")
    }

    private func attach(_ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }
}
