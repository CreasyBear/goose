import GooseFixtureSupport
import SQLite3
import XCTest

/// The selected-day journey against Android core-on (`SubstancesScreen` / `EnergyBalanceScreen` take Today's
/// `selectedDate` on entry and step a local day after it): select yesterday on Today, visit Doses and Food, return to
/// Today. Matched synthetic live rows, the same as the emulator fixture: yesterday caffeine 150 mg at 09:15 and a 410 kcal
/// porridge at 08:30, today L-theanine 200 mg at 05:10 and a 220 kcal toast at 05:20, and nothing the day before
/// yesterday. Doses and Food read their day; their log actions stay on today (no backdating). The local hour is set
/// with the app's `TZ` (a fixed-offset `Etc/GMT` zone), so the same journey runs at daytime or before 04:00 whatever the
/// host clock says, without touching the system clock or production code.
@MainActor
final class GooseSelectedDayTabsUITests: XCTestCase {
    private var app: XCUIApplication!
    private var scratchStoreDir: URL!
    /// The app's strap store accessed via GooseFixtureSupport, and the derived food-log totals before this test's fixtures.
    private var foodTotals: GooseFoodTotalsGuard!
    private static let doseIds = ["fx_yday_caffeine", "fx_today_theanine", "fx_detail_caffeine", "fx_d2_caffeine", "fx_d1_caffeine",
                                  "fx_d0_theanine", "fx_d0_caffeine_mid"]
    private static let mealIds = ["FX-YDAY-PORRIDGE", "FX-TODAY-TOAST", "FX-D2-PORRIDGE", "FX-D1-STEW", "FX-D0-TOAST"]

    override func setUp() async throws {
        continueAfterFailure = true // the journey records every divergence before stopping
        scratchStoreDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("goose-uitest-selectedday-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: scratchStoreDir, withIntermediateDirectories: true)
        app = XCUIApplication()
        app.launchArguments = ["-GOOSE_STORE_DIR", scratchStoreDir.path]
    }

    override func tearDown() async throws {
        if let scratchStoreDir {
            let key = scratchStoreDir.lastPathComponent.filter { $0.isLetter || $0.isNumber || $0 == "-" }
            if !key.isEmpty {
                UserDefaults().removePersistentDomain(forName: "goose.uitest.store.\(key)")
            }
            try? FileManager.default.removeItem(at: scratchStoreDir)
        }
        try await super.tearDown()
    }

    /// Days and words in a fixed-offset zone whose local hour now is `localHour`: the app runs in it (`TZ`), the fixture
    /// rows and every expected label are computed in it.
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
            // POSIX sign: Etc/GMT-8 is UTC+8.
            zoneId = offset == 0 ? "Etc/GMT" : "Etc/GMT\(offset > 0 ? "-" : "+")\(abs(offset))"
            zone = TimeZone(identifier: zoneId)!
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = zone
            self.calendar = calendar
            midnight = calendar.startOfDay(for: now)
        }

        /// A zone whose local time now is `hour:minute` (whole-minute offset, `GMT+hh:mm`), entered only once the UTC
        /// second is at most 3, so a test has the rest of that minute and the next before the local clock turns.
        init(alignedTo hour: Int, _ minute: Int) {
            var now = Date()
            var utc = Calendar(identifier: .gregorian)
            utc.timeZone = TimeZone(identifier: "UTC")!
            while utc.component(.second, from: now) > 3 {
                RunLoop.current.run(until: Date().addingTimeInterval(0.5))
                now = Date()
            }
            let minuteOfDay = utc.component(.hour, from: now) * 60 + utc.component(.minute, from: now)
            var offset = ((hour * 60 + minute - minuteOfDay) % 1_440 + 1_440) % 1_440
            if offset > 14 * 60 { offset -= 1_440 }
            zoneId = String(format: "GMT%@%02d:%02d", offset < 0 ? "-" : "+", abs(offset) / 60, abs(offset) % 60)
            zone = TimeZone(secondsFromGMT: offset * 60)!
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = zone
            self.calendar = calendar
            midnight = calendar.startOfDay(for: now)
        }

        /// Seconds until the local clock reads `hour:minute:second` on the civil day `offset` from the fixture's today.
        func seconds(until offset: Int, _ hour: Int, _ minute: Int, _ second: Int = 0) -> TimeInterval {
            calendar.date(byAdding: DateComponents(day: offset, hour: hour, minute: minute, second: second), to: midnight)!.timeIntervalSinceNow
        }

        func date(_ offset: Int) -> Date { calendar.date(byAdding: .day, value: offset, to: midnight)! }
        func at(_ offset: Int, _ hour: Int, _ minute: Int) -> Int64 {
            Int64(calendar.date(byAdding: DateComponents(day: offset, hour: hour, minute: minute), to: midnight)!.timeIntervalSince1970)
        }
        func iso(_ offset: Int) -> String { date(offset).formatted(Date.ISO8601FormatStyle(timeZone: zone).year().month().day()) }
        /// `GooseFormat.day`'s words for the civil day `offset` from today.
        func label(_ offset: Int) -> String { date(offset).formatted(Date.FormatStyle(date: .abbreviated, time: .omitted, timeZone: zone)) }
        func full(_ offset: Int) -> String {
            date(offset).formatted(Date.FormatStyle(date: .complete, time: .omitted, timeZone: zone))
        }
        /// `GooseFormat.editorialDate`'s words (`Fri, Dec 11`, `Sunday, Dec 13`).
        func editorial(_ offset: Int, _ format: Date.FormatString) -> String {
            date(offset).formatted(Date.VerbatimFormatStyle(format: format, locale: Locale(identifier: "en_US_POSIX"), timeZone: zone, calendar: calendar))
        }
        func older(_ offset: Int) -> String { editorial(offset, "\(weekday: .abbreviated) \(day: .defaultDigits) \(month: .abbreviated)") }
        func todayWords(_ offset: Int) -> String { older(offset) }
        func yesterdayWords(_ offset: Int) -> String { older(offset) }
    }

    /// Opens the app once in live mode to find its stores, then quits it so the fixture can be written.
    private func liveStores() throws -> (strap: String, biohack: String) {
        app.launch()
        tab("More")
        setDemo(false)
        tab("Today")
        let strap = try XCTUnwrap(waitForLiveDatabase(), "the live whoop.sqlite never appeared")
        let biohack = try XCTUnwrap(biohackDatabase(), "the live goose_biohack.sqlite never appeared")
        app.terminate()
        let food = GooseUITestFoodStore(path: strap)
        try food.delete(Set(Self.mealIds)) // a fixture left by an interrupted earlier run, through the store
        try execute(biohack, "DELETE FROM dose_logs WHERE id IN (\(Self.doseIds.map { "'\($0)'" }.joined(separator: ",")))")
        // Ownership before anything risky: every dose, capture and meal created after this point is the test's.
        foodTotals = try GooseFoodTotalsGuard(food)
        let dosesAtStart = try ids(biohack, "dose_logs"), capturesAtStart = try ids(biohack, "pk_dose_captures")
        // Last to run on any exit, after the test's own by-id cleanup: anything the test created that is still there
        // (a write it never got to record, a fixture a failed step left) goes too, and every removal runs before the
        // derived day totals are checked against the pre-test values.
        let totals = foodTotals!
        addTeardownBlock { [unowned self] in
            self.continueAfterFailure = true // every check below is recorded; none stops the block
            self.app.terminate()
            do {
                let list = { (ids: Set<String>) in ids.sorted().map { "'\($0)'" }.joined(separator: ",") }
                let doses = try self.ids(biohack, "dose_logs").subtracting(dosesAtStart)
                let captures = try self.ids(biohack, "pk_dose_captures").subtracting(capturesAtStart)
                if !doses.isEmpty { try self.execute(biohack, "DELETE FROM dose_logs WHERE id IN (\(list(doses)))") }
                if !captures.isEmpty { try self.execute(biohack, "DELETE FROM pk_dose_captures WHERE id IN (\(list(captures)))") }
            } catch { XCTFail("removing the test's doses failed: \(error)") }
            totals.restoreToBaseline()
            XCTAssertTrue(dosesAtStart.isSubset(of: try self.ids(biohack, "dose_logs")), "cleanup removed a dose that existed before the test")
            XCTAssertTrue(totals.mealIdsAtStart.isSubset(of: try totals.food.mealIds()), "cleanup removed a meal that existed before the test")
        }
        return (strap, biohack)
    }

    func testFinishedTrialsKeepTheirOwnResultsAndReasons() throws {
        let journal = try liveStores().biohack
        var savedEvidence: [String: String] = [:]
        func json(_ object: [String: Any]) throws -> String {
            let data = try JSONSerialization.data(withJSONObject: object)
            return String(decoding: data, as: UTF8.self).replacingOccurrences(of: "'", with: "''")
        }
        func save(_ number: Int, _ name: String, _ verdict: String, _ reason: String,
                  estimate: Double, lower: Double, upper: Double, ledgerOnly: Bool = false) throws {
            let id = "T-\(number)", evidenceID = "E-\(number + 1)"
            let stamp = 1_797_944_400 - (618 - number) * 86_400
            let identity: [String: Any] = ["trialId": id, "hypothesisId": "H-\(number)", "compound": name,
                                           "doseMg": 200, "primaryMetric": "HRV_MS", "expectedDirection": "INCREASE"]
            var plan = identity
            plan["hypothesisStatement"] = "Does \(name) increase HRV?"
            plan["baselineDaysRequired"] = 14
            plan["activeDaysRequired"] = 14
            plan["washoutDays"] = 7
            plan["minAdherencePct"] = 80
            plan["maxConfounderOverlapPct"] = 25
            plan["frozenAtEpochSec"] = stamp - 35 * 86_400
            var evidence = identity
            evidence["evidenceId"] = evidenceID
            evidence["verdict"] = verdict
            evidence["effect"] = [
                "metric": "HRV_MS", "pointEstimate": estimate, "ciLower95": lower, "ciUpper95": upper,
                "baselineMeanResidual": 0, "activeMeanResidual": estimate, "baselineCount": 14, "activeCount": 14,
                "blockLengthDays": 3, "bootstrapIterations": 2000, "practicalThreshold": 3
            ] as [String: Any]
            evidence["adherencePct"] = verdict == "CONFOUNDED" ? 0 : 100
            evidence["confounderOverlapPct"] = 0
            evidence["washoutCleanDays"] = 7
            evidence["auditedAtEpochSec"] = stamp
            evidence["rationale"] = reason
            var trial: [String: Any] = ["protocol": plan, "state": verdict]
            if !ledgerOnly { trial["evidence"] = evidence }
            let payload = try json(evidence)
            savedEvidence[evidenceID] = payload
            try execute(journal, """
                INSERT INTO trials (id, updatedAt, payload) VALUES ('\(id)', \(stamp), '\(try json(trial))');
                INSERT INTO evidence_ledger (id, auditedAt, payload) VALUES ('\(evidenceID)', \(stamp), '\(payload)');
                """)
        }
        try save(618, "Cedar", "CONFOUNDED", "Adherence 0.0% fell below 80% pre-registered floor.",
                 estimate: 59.35714285714286, lower: 56.46, upper: 62.72)
        try save(616, "Aspen", "CONFIRMED", "The change exceeded the planned threshold.",
                 estimate: 8.5, lower: 6, upper: 11, ledgerOnly: true)
        try save(614, "Elm", "NEGATIVE", "The expected increase was ruled out.",
                 estimate: 0, lower: -1, upper: 1)

        app.launch()
        tab("More")
        let link = app.buttons["more.trials"]
        GooseTodayPage(app: app).reveal(link)
        XCTAssertTrue(link.isHittable)
        link.tap()
        func row(_ name: String) -> XCUIElement {
            app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "\(name) trial")).firstMatch
        }
        let cedar = row("Cedar"), aspen = row("Aspen"), elm = row("Elm")
        guard cedar.waitForExistence(timeout: 10) else { return XCTFail("No saved Cedar result") }
        XCTAssertTrue(cedar.label.contains("No reliable conclusion"))
        XCTAssertTrue(cedar.label.contains("0.0% fell below 80%"))
        XCTAssertFalse(cedar.label.contains("59.4"))
        XCTAssertFalse(cedar.label.contains("95%"))
        XCTAssertTrue(aspen.label.contains("+8.5 ms"))
        XCTAssertTrue(aspen.label.contains("exceeded the planned threshold"))
        XCTAssertTrue(elm.label.contains("0.0 ms"))
        XCTAssertTrue(elm.label.contains("expected increase was ruled out"))
        XCTAssertFalse(elm.label.contains("+8.5"))

        // The first result already has focus on entry. Opening it again must still work.
        let cedarDetail = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "Does Cedar increase HRV?")).firstMatch
        let aspenDetail = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "Does Aspen increase HRV?")).firstMatch
        XCTAssertFalse(cedarDetail.exists)
        for _ in 0..<2 {
            cedar.tap()
            XCTAssertTrue(cedarDetail.waitForExistence(timeout: 3))
            XCTAssertFalse(aspenDetail.exists)
            XCTAssertFalse(cedarDetail.exists && cedarDetail.label.contains("59.4"))
            cedar.tap()
            XCTAssertTrue(cedarDetail.waitForNonExistence(timeout: 3))
        }
        GooseTodayPage(app: app).reveal(aspen)
        aspen.tap()
        XCTAssertTrue(aspenDetail.waitForExistence(timeout: 3))
        XCTAssertFalse(cedarDetail.exists)
        XCTAssertFalse(cedar.label.contains("+8.5"))
        app.terminate()
        XCTAssertEqual(try scalar(journal, "SELECT count(*) FROM evidence_ledger"), 3)
        for (id, payload) in savedEvidence {
            XCTAssertEqual(try scalar(journal, "SELECT count(*) FROM evidence_ledger WHERE id = '\(id)' AND payload = '\(payload)'"), 1)
        }
    }

    func testDosesAndFoodFollowTheSelectedDayAndTodayKeepsIt() throws {
        let f = Fixture(localHour: 13) // daytime, set through the app's zone (no clock or production change)
        let at = f.at, iso = f.iso
        app.launchEnvironment["TZ"] = f.zoneId

        let (strap, biohack) = try liveStores()
        let emptyDay = (at(-2, 0, 0), at(-1, 0, 0))
        XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs WHERE takenAt >= \(emptyDay.0) AND takenAt < \(emptyDay.1)"), 0,
                       "the empty day already holds a dose")
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE day = '\(iso(-2))'"), 0, "the empty day already holds a meal")
        try execute(biohack, "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit, route, formulation, fed_state, "
                    + "dose_unknown, note, source_kind, user_modified) VALUES "
                    + Self.dose("fx_yday_caffeine", "caffeine", "Caffeine", 150, 5.5, at(-1, 9, 15)) + ", "
                    + Self.dose("fx_today_theanine", "l_theanine", "L-Theanine", 200, 1, at(0, 5, 10)))
        try foodTotals.addFixtures([
            Self.meal("FX-YDAY-PORRIDGE", "Fixture yesterday porridge", at(-1, 8, 30), iso(-1), 410, 12, 60, 9),
            Self.meal("FX-TODAY-TOAST", "Fixture today toast", at(0, 5, 20), iso(0), 220, 8, 30, 6),
        ])
        let doseRows = try XCTUnwrap(scalar(biohack, "SELECT count(*) FROM dose_logs"))
        let mealRows = try XCTUnwrap(scalar(strap, "SELECT count(*) FROM foodLogEntry"))

        app.launch()
        tab("Today")
        let date = app.buttons["date.label"]
        XCTAssertTrue(date.waitForExistence(timeout: 30))
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-1)) }, "Today did not select yesterday: \(date.label)")
        attach("sd-01-today-yesterday")

        // Doses on yesterday: its date, its caffeine and not today's L-theanine; past-day capture target and way back to today.
        tab("Doses")
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 30), "Doses did not load yesterday")
        XCTAssertTrue(poll { date.exists && date.label.names(f.yesterdayWords(-1)) },
                      "Doses' stepper does not name yesterday: \(date.label)")
        XCTAssertTrue(contains("Caffeine").waitForExistence(timeout: 10), "yesterday's caffeine is missing")
        XCTAssertFalse(contains("L-Theanine").exists, "today's L-theanine shows on yesterday")
        XCTAssertTrue(waitForCaptureTarget(in: app, value: "On \(f.full(-1))"))
        XCTAssertFalse(app.buttons["doses.repeat"].exists, "Repeat is offered on a past day")
        XCTAssertEqual(app.buttons["1"].label, "Day", "the 1-day span choice is missing")
        XCTAssertTrue(app.buttons["date.today"].exists, "no way back to today to log")
        attach("sd-02-doses-yesterday")

        // Food on yesterday: its date, its 410 kcal porridge and not today's toast; past-day capture target and way back to today.
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 30), "Food did not load yesterday")
        XCTAssertTrue(poll { date.exists && date.label.names(f.yesterdayWords(-1)) },
                      "Food's stepper does not name yesterday: \(date.label)")
        XCTAssertTrue(contains("Fixture yesterday porridge").waitForExistence(timeout: 10), "yesterday's meal is missing")
        XCTAssertFalse(contains("Fixture today toast").exists, "today's meal shows on yesterday")
        assertFoodEnergy(410)
        XCTAssertTrue(waitForCaptureTarget(in: app, value: "On \(f.full(-1))"))
        XCTAssertFalse(app.buttons["food.repeat"].exists, "Repeat last is offered on a past day")
        XCTAssertTrue(app.buttons["date.today"].exists || app.buttons["food.toToday"].exists, "no way back to today to log")
        attach("sd-03-food-yesterday")

        // Today's door keeps yesterday selected.
        tab("Today")
        XCTAssertTrue(poll { date.exists && date.label.names(f.yesterdayWords(-1)) }, "returning to Today lost the selected day")
        attach("sd-04-back-today-yesterday")

        // The empty day: nothing on either page.
        app.buttons["date.prev"].tap()
        let olderDay = f.older(-2)
        XCTAssertTrue(poll { date.label.names(olderDay) }, "Today did not step to \(olderDay): \(date.label)")
        tab("Doses")
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 30))
        XCTAssertTrue(poll { date.exists && date.label.names(olderDay) }, "Doses does not name the empty day: \(date.label)")
        XCTAssertFalse(contains("Caffeine").exists || contains("L-Theanine").exists, "the empty day shows a dose")
        attach("sd-05-doses-empty")
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 30))
        XCTAssertTrue(poll { date.exists && date.label.names(olderDay) }, "Food does not name the empty day: \(date.label)")
        assertEmptyPastFoodDay(timeout: 10)
        attach("sd-06-food-empty")

        // Today again, by the date bar's Today pill: both pages are back on today, with their actions.
        tab("Today")
        XCTAssertTrue(date.waitForExistence(timeout: 10))
        app.buttons["date.today"].tap()
        let todayWords = f.todayWords(0)
        XCTAssertTrue(poll { date.label.names(todayWords) }, "Today did not return to \(todayWords): \(date.label)")
        tab("Doses")
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 30))
        XCTAssertTrue(poll { date.exists && date.label.names(todayWords) }, "Doses does not name today: \(date.label)")
        XCTAssertTrue(contains("L-Theanine").waitForExistence(timeout: 10), "today's L-theanine is missing")
        XCTAssertTrue(waitForCaptureTarget(in: app, value: "Today"), "Quick log is missing on today")
        XCTAssertEqual(app.buttons["1"].label, "Day")
        XCTAssertFalse(app.buttons["date.today"].exists)
        attach("sd-07-doses-today")
        tab("Food")
        XCTAssertTrue(contains("Fixture today toast").waitForExistence(timeout: 30), "today's meal is missing")
        XCTAssertFalse(contains("Fixture yesterday porridge").exists, "yesterday's meal shows on today")
        assertFoodEnergy(220)
        XCTAssertTrue(waitForCaptureTarget(in: app, value: "Today"), "Log meal is missing on today")
        attach("sd-08-food-today")

        // Reading never wrote: the stores hold exactly the fixture rows, at their original instants.
        XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs"), doseRows)
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry"), mealRows)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = 'fx_yday_caffeine'"), Int(at(-1, 9, 15)))
        XCTAssertEqual(try scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE id = 'FX-YDAY-PORRIDGE'"), Int(at(-1, 8, 30)))
        app.terminate()
        try clearFixture(strap, biohack)
    }


    func testAllDosesOpensTheTappedRecordAcrossFourAndBackRestoresJournal() throws {
        let f = Fixture(localHour: 13)
        app.launchEnvironment["TZ"] = f.zoneId
        let (_, journal) = try liveStores()
        let rows = [
            Self.dose("fx_history_first", "caffeine", "Caffeine", 30, 5.5, f.at(-1, 15, 0)),
            Self.dose("fx_history_0359", "caffeine", "Caffeine", 45, 5.5, f.at(0, 3, 59)),
            Self.dose("fx_history_0400", "caffeine", "Caffeine", 60, 5.5, f.at(0, 4, 0)),
            Self.dose("fx_history_latest", "caffeine", "Caffeine", 75, 5.5, f.at(0, 8, 0))
        ]
        try execute(journal, "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit, route, formulation, fed_state, "
                    + "dose_unknown, note, source_kind, user_modified) VALUES " + rows.joined(separator: ", "))
        app.launch()
        tab("Doses")
        let date = app.buttons["date.label"]
        XCTAssertTrue(date.waitForExistence(timeout: 20))
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-1)) })
        let original = app.buttons["doses.taken.fx_history_0359"]
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 20))
        XCTAssertTrue(revealOnDosesPage(in: app, original, timeout: 0))
        original.tap()
        let detail = element("screen.doseDetail")
        let history = detail.buttons["doseDetail.history"]
        XCTAssertTrue(detail.waitForExistence(timeout: 15))
        XCTAssertTrue(revealOnDosesPage(in: app, history, timeout: 0))
        XCTAssertEqual(history.label, "All doses, 4")
        history.tap()
        let list = element("screen.previousDoses")
        for (id, time, amount, day) in [("0400", "04:00", 60, 0), ("0359", "03:59", 45, -1)] {
            let row = list.buttons["doseDetail.dose.fx_history_\(id)"]
            XCTAssertTrue(row.waitForExistence(timeout: 15))
            XCTAssertTrue(row.label.contains(time))
            row.tap()
            XCTAssertTrue(detail.waitForExistence(timeout: 15))
            XCTAssertTrue(poll { date.exists && date.label.names(f.older(day)) })
            let level = detail.descendants(matching: .any).matching(
                NSPredicate(format: "identifier == 'doseDetail.currentLevel' AND label BEGINSWITH %@", day == 0 ? "Level now," : "Level at")
            ).firstMatch
            assertVisibleInDetailViewport(level, in: detail, context: "Dose history at \(time)")
            let reading = detail.descendants(matching: .any).matching(NSPredicate(format: "label == %@", "Amount, \(amount) mg")).firstMatch
            XCTAssertTrue(revealOnDosesPage(in: app, reading, timeout: 0))
            let edit = detail.buttons["doseDetail.edit"], delete = detail.buttons["doseDetail.delete"]
            XCTAssertTrue(revealOnDosesPage(in: app, edit, timeout: 0))
            XCTAssertTrue(edit.isEnabled)
            XCTAssertTrue(revealOnDosesPage(in: app, delete, timeout: 0))
            XCTAssertTrue(delete.label.contains(time))
            systemBack()
            XCTAssertTrue(list.waitForExistence(timeout: 15))
        }
        systemBack()
        XCTAssertTrue(detail.waitForExistence(timeout: 15))
        XCTAssertTrue(poll { date.exists && date.label.names(f.yesterdayWords(-1)) })
        systemBack()
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(date.label.names(f.yesterdayWords(-1)))
        tab("Today")
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) })
        XCTAssertEqual(try scalar(journal, "SELECT count(*) FROM dose_logs WHERE id LIKE 'fx_history_%'"), 4)
    }

    /// Journal's own day: entry inherits Today's day, a step there moves Journal alone (Today and Trends stay) and survives
    /// a dose page and back, a dismissed sheet and the Doses | Food switch, leaving Journal's door discards it, and the
    /// next visit is on Today's day again. The dose page opened from a past day holds no later dose (one detail-only row:
    /// 40 mg caffeine today at 05:00, kept apart from the baseline). Daytime; rows and instants never change.
    func testAJournalStepIsJournalsAloneAndLeavingTheDoorDiscardsIt() throws {
        let f = Fixture(localHour: 13)
        app.launchEnvironment["TZ"] = f.zoneId
        let (strap, biohack) = try liveStores()
        try execute(biohack, "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit, route, formulation, fed_state, "
                    + "dose_unknown, note, source_kind, user_modified) VALUES "
                    + Self.dose("fx_yday_caffeine", "caffeine", "Caffeine", 150, 5.5, f.at(-1, 9, 15)) + ", "
                    + Self.dose("fx_today_theanine", "l_theanine", "L-Theanine", 200, 1, f.at(0, 5, 10)) + ", "
                    + Self.dose("fx_detail_caffeine", "caffeine", "Caffeine", 40, 5.5, f.at(0, 5, 0)))
        try foodTotals.addFixtures([
            Self.meal("FX-YDAY-PORRIDGE", "Fixture yesterday porridge", f.at(-1, 8, 30), f.iso(-1), 410, 12, 60, 9),
            Self.meal("FX-TODAY-TOAST", "Fixture today toast", f.at(0, 5, 20), f.iso(0), 220, 8, 30, 6),
        ])
        let doseRows = try XCTUnwrap(scalar(biohack, "SELECT count(*) FROM dose_logs"))
        let mealRows = try XCTUnwrap(scalar(strap, "SELECT count(*) FROM foodLogEntry"))
        let yesterday = f.yesterdayWords(-1), older = f.older(-2), today = f.todayWords(0)

        app.launch()
        tab("Today")
        let date = app.buttons["date.label"]
        XCTAssertTrue(date.waitForExistence(timeout: 30))
        XCTAssertTrue(poll { date.label.names(today) }, "the app is not on \(today) in \(f.zoneId): \(date.label)")
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(yesterday) })

        // Entry inherits yesterday; its caffeine page is yesterday's (150 mg, never today's 40 mg).
        tab("Doses")
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 30))
        XCTAssertTrue(poll { date.exists && date.label.names(yesterday) }, "Doses did not start on Today's day: \(date.label)")
        let caffeine = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Caffeine'")).firstMatch
        XCTAssertTrue(revealOnDosesPage(in: app, caffeine, timeout: 10))
        scrollDosesPageToTop(in: app)
        let detail = element("screen.doseDetail")
        let inDetail = { (fragment: String) in detail.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch }

        // A local step: Journal goes to the empty day; Today and Trends stay on yesterday.
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(older) }, "Doses' step did not move Doses: \(date.label)")
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 30))
        XCTAssertFalse(caffeine.exists, "the empty day shows a dose")
        attach("sd-21-doses-local-step")
        // Back to yesterday locally, then into its caffeine page and back: the page keeps its own day.
        app.buttons["date.next"].tap()
        XCTAssertTrue(poll { date.label.names(yesterday) })
        app.buttons["date.prev"].tap()
        app.buttons["date.next"].tap()
        XCTAssertTrue(revealOnDosesPage(in: app, caffeine, timeout: 30))
        caffeine.tap()
        XCTAssertTrue(detail.waitForExistence(timeout: 20))
        XCTAssertTrue(poll { date.exists && date.label.names(yesterday) }, "Dose detail did not open on yesterday: \(date.label)")
        let yesterdayLevel = detail.descendants(matching: .any).matching(
            NSPredicate(format: "identifier == 'doseDetail.currentLevel' AND label BEGINSWITH 'Level at'")
        ).firstMatch
        assertVisibleInDetailViewport(yesterdayLevel, in: detail, context: "yesterday DoseDetail")
        XCTAssertFalse(inDetail("Level now,").exists,
                       "yesterday's DoseDetail erroneously showed present 'Level now,' qualifier")
        XCTAssertTrue(inDetail("Amount, 150 mg").waitForExistence(timeout: 15))
        XCTAssertFalse(inDetail("40 milligrams").exists || inDetail("40 mg").exists, "today's 40 mg shows on yesterday's page")
        XCTAssertFalse(detail.buttons["doseDetail.history"].exists, "yesterday's dose history is not exclusively yesterday's 150 mg")
        attach("sd-22-detail-yesterday")
        systemBack()
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(poll { date.exists && date.label.names(yesterday) }, "back lost Doses' day")

        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(older) })
        tab("Today")
        XCTAssertTrue(poll { date.exists && date.label.names(yesterday) }, "Doses' step moved Today: \(date.label)")
        attach("sd-23-today-unmoved")
        tab("Trends")
        XCTAssertTrue(poll { date.exists && date.label.names(yesterday) }, "Doses' step moved Trends")
        // M:323 retains Journal's local day across routine door switches until explicit reset or Today day selection.
        tab("Doses")
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(poll { date.exists && date.label.names(older) }, "re-entering Journal lost its retained M:323 day: \(date.label)")
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 30))
        attach("sd-24-doses-reentered")

        // Doses | Food is one journal on one day: a step on Food is the day Doses shows after the switch, and back.
        tab("Food")
        XCTAssertTrue(poll { date.exists && date.label.names(older) })
        assertEmptyPastFoodDay(timeout: 30)
        app.buttons["date.next"].tap()
        XCTAssertTrue(poll { date.label.names(yesterday) })
        XCTAssertTrue(contains("Fixture yesterday porridge").waitForExistence(timeout: 30))
        XCTAssertFalse(contains("Fixture today toast").exists)
        assertFoodEnergy(410)
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(older) })
        assertEmptyPastFoodDay(timeout: 30)
        attach("sd-25-food-local-empty")
        tab("Doses")
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(poll { date.exists && date.label.names(older) }, "the Doses | Food switch lost Journal's day: \(date.label)")
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 30))
        XCTAssertFalse(caffeine.exists, "the empty day shows a dose after the switch")
        tab("Food")
        XCTAssertTrue(poll { date.exists && date.label.names(older) }, "switching back lost Journal's day: \(date.label)")
        tab("Doses")
        scrollDosesPageToTop(in: app)

        // The explicit return to today is this page's alone; a dismissed sheet keeps it; Today stays on yesterday.
        app.buttons["date.today"].tap()
        XCTAssertTrue(poll { date.label.names(today) }, "Go to today did not bring Doses to today: \(date.label)")
        XCTAssertTrue(app.descendants(matching: .any)["doses.onBoard"].waitForExistence(timeout: 30))
        openJournalCapture(in: app, mode: "dose")
        let close = app.buttons["sheet.close"].firstMatch
        XCTAssertTrue(close.waitForExistence(timeout: 5))
        close.tap()
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "quickLog.commit", timeout: 10))
        XCTAssertTrue(date.label.names(today), "the sheet lost Doses' day: \(date.label)")
        XCTAssertTrue(revealOnDosesPage(in: app, caffeine, timeout: 15))
        caffeine.tap()
        XCTAssertTrue(detail.waitForExistence(timeout: 20))
        XCTAssertTrue(poll { date.exists && date.label.names(today) }, "Dose detail did not open on today: \(date.label)")
        // Today's page: 40 mg is open and yesterday's 150 mg is in Earlier doses (2 caffeine doses total).
        let todayLevel = detail.descendants(matching: .any).matching(
            NSPredicate(format: "identifier == 'doseDetail.currentLevel' AND label BEGINSWITH 'Level now,'")
        ).firstMatch
        assertVisibleInDetailViewport(todayLevel, in: detail, context: "today DoseDetail")
        XCTAssertTrue(inDetail("Level now,").exists,
                      "today's DoseDetail figure did not show present 'Level now,' qualifier")
        XCTAssertFalse(inDetail("as of").exists || inDetail("Level at").exists,
                       "today's DoseDetail carried a past-day 'as of' / 'Level at' qualifier")
        XCTAssertTrue(inDetail("Amount, 40 mg").waitForExistence(timeout: 20), "today's 40 mg is missing")
        for _ in 0..<4 where !detail.buttons["doseDetail.history"].exists { app.swipeUp() }
        XCTAssertTrue(inDetail("150 milligrams").waitForExistence(timeout: 15) || inDetail("150 mg").exists,
                      "yesterday's 150 mg is missing from Earlier doses")
        XCTAssertTrue(detail.buttons["doseDetail.history"].exists && detail.buttons["doseDetail.history"].label.contains("2"),
                      "today's dose history does not count exactly the fixture's 2 caffeine doses")
        attach("sd-26-detail-today")
        systemBack()
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(poll { date.exists && date.label.names(today) })
        tab("Today")
        XCTAssertTrue(poll { date.exists && date.label.names(yesterday) }, "Doses' return to today moved Today")
        attach("sd-27-today-still-yesterday")

        XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs"), doseRows)
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry"), mealRows)
        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = 'fx_detail_caffeine'"), Int(f.at(0, 5, 0)))
        app.terminate()
        try clearFixture(strap, biohack)
    }

    /// Before 04:00 (local 02:xx on civil day D): Today shows the logical today D-1; Doses and Food are civil journals,
    /// so they name, read and log D (stepper, subtitle, accessibility), one step back is D-1 read as history (no actions)
    /// with its own dose page, next is clamped at D, Today's door keeps Today on D-1, and a demo switch shows only demo.
    /// A dose and a meal logged there land at their own instants on civil D.
    func testBeforeFourTheJournalsAreTheCivilDay() throws {
        let f = Fixture(localHour: 2)
        app.launchEnvironment["TZ"] = f.zoneId
        let (strap, biohack) = try liveStores()
        try execute(biohack, "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit, route, formulation, fed_state, "
                    + "dose_unknown, note, source_kind, user_modified) VALUES "
                    + Self.dose("fx_d2_caffeine", "caffeine", "Caffeine", 150, 5.5, f.at(-2, 9, 15)) + ", "
                    + Self.dose("fx_d1_caffeine", "caffeine", "Caffeine", 40, 5.5, f.at(-1, 20, 0)) + ", "
                    + Self.dose("fx_d0_theanine", "l_theanine", "L-Theanine", 200, 1, f.at(0, 0, 10)))
        try foodTotals.addFixtures([
            Self.meal("FX-D2-PORRIDGE", "Fixture d2 porridge", f.at(-2, 8, 30), f.iso(-2), 410, 12, 60, 9),
            Self.meal("FX-D1-STEW", "Fixture d1 stew", f.at(-1, 19, 0), f.iso(-1), 500, 30, 40, 20),
            Self.meal("FX-D0-TOAST", "Fixture d0 toast", f.at(0, 0, 20), f.iso(0), 220, 8, 30, 6),
        ])
        let logical = f.todayWords(-1)
        let tag = "uitest-pre4-\(UUID().uuidString.prefix(6))", mg = String(format: "61.%03d", Int.random(in: 1...999))
        let before = Int64(Date().timeIntervalSince1970)
        // Unrelated sentinels sharing the test's dose amount and meal name: cleanup must leave them.
        let sentinelDose = "sentinel-dose-\(UUID().uuidString.prefix(8))", sentinelMeal = "SENTINEL-MEAL-\(UUID().uuidString.prefix(8))"
        try execute(biohack, "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit, route, formulation, fed_state, "
                    + "dose_unknown, note, source_kind, user_modified) VALUES "
                    + Self.dose(sentinelDose, "creatine_monohydrate", "Creatine Monohydrate", Double(mg)!, 24, f.at(-5, 12, 0)))
        try foodTotals.addFixtures([
            Self.meal(sentinelMeal, tag, f.at(-5, 12, 0), f.iso(-5), 100, 1, 1, 1),
        ])
        let owned = Owned(doses: [sentinelDose], meals: [sentinelMeal])
        removeOnExit(owned, strap, biohack)

        app.launch()
        tab("Today")
        let date = app.buttons["date.label"]
        XCTAssertTrue(date.waitForExistence(timeout: 30))
        XCTAssertTrue(poll { date.label.names(logical) }, "before 04:00 Today is not on the logical today \(logical): \(date.label)")
        attach("sd-31-pre4-today")

        // Doses: pre-M:323 alignment (`journalToday == today` logical 04:00 day); civil 00:10 dose is shown before 04:00.
        tab("Doses")
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 30))
        XCTAssertTrue(poll { date.exists && date.label.names(logical) }, "Doses does not name the logical day \(logical): \(date.label)")
        XCTAssertTrue(contains("L-Theanine").waitForExistence(timeout: 10), "the civil day's 00:10 dose should be shown before 04:00")
        XCTAssertFalse(app.buttons["date.next"].isEnabled, "next is not clamped at logical today")
        XCTAssertTrue(app.buttons["capture.bar"].value as? String == "Today")
        attach("sd-32-pre4-doses")
        let dosesBefore = try ids(biohack, "dose_logs")
        try quickLog(mg)
        // The test's own dose is the one new row (the sentinel shares its amount, so the amount alone names nothing).
        XCTAssertTrue(poll { try self.ids(biohack, "dose_logs").subtracting(dosesBefore).count == 1 }, "Quick log did not store one dose")
        let doseId = try XCTUnwrap(ids(biohack, "dose_logs").subtracting(dosesBefore).first)
        owned.doses.insert(doseId)
        XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs WHERE id = '\(doseId)' AND dose_amount = \(mg)"), 1)
        let takenAt = try XCTUnwrap(scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = '\(doseId)'"))
        XCTAssertTrue(takenAt >= Int(max(before, f.at(0, 0, 0))) && takenAt <= Int(Date().timeIntervalSince1970) + 1,
                      "the dose is not at its own instant on civil \(f.iso(0)): \(takenAt)")
        attach("sd-33-pre4-dose-logged")

        // One step back from logical today D-1: logical D-2, history only, with its own dose page; next returns, clamped.
        scrollDosesPageToTop(in: app)
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.older(-2)) }, "one step back is not D-2: \(date.label)")
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 30))
        XCTAssertTrue(waitForCaptureTarget(in: app, value: "On \(f.full(-2))"))
        XCTAssertFalse(contains("L-Theanine").exists, "logical today's 00:10 dose shows on D-2")
        let caffeine = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Caffeine'")).firstMatch
        XCTAssertTrue(revealOnDosesPage(in: app, caffeine, timeout: 10))
        caffeine.tap()
        let detail = element("screen.doseDetail")
        let inDetail = { (fragment: String) in detail.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch }
        XCTAssertTrue(detail.waitForExistence(timeout: 20))
        XCTAssertTrue(poll { date.exists && date.label.names(f.older(-2)) })
        XCTAssertTrue(inDetail("Amount, 150 mg").waitForExistence(timeout: 15))
        XCTAssertFalse(inDetail("40 milligrams").exists || inDetail("40 mg").exists, "D-1's 40 mg shows on D-2's page")
        XCTAssertFalse(inDetail(mg).exists, "the new present dose shows on D-2's page")
        XCTAssertFalse(detail.buttons["doseDetail.history"].exists, "D-2's dose history is not exclusively D-2's 150 mg")
        attach("sd-35-pre4-detail-d1")
        systemBack()
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(poll { date.exists && date.label.names(f.older(-2)) }, "back lost D-2")
        app.buttons["date.next"].tap()
        XCTAssertTrue(poll { date.label.names(logical) })
        XCTAssertFalse(app.buttons["date.next"].isEnabled)

        // Food: the 04:00 logical day D-1; a meal saved there before 04:00 is stored under logical day D-1 at its own instant.
        tab("Food")
        XCTAssertTrue(poll { date.exists && date.label.names(logical) }, "Food does not name the logical day: \(date.label)")
        XCTAssertTrue(contains("Fixture d1 stew").waitForExistence(timeout: 30), "Food does not read the logical day")
        XCTAssertFalse(contains("Fixture d2 porridge").exists, "Food on D-1 shows D-2's meal")
        assertFoodEnergy(500)
        let mealsBefore = try ids(strap, "foodLogEntry")
        try capture(name: tag, kcal: "123")
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15))
        XCTAssertTrue(poll { try self.ids(strap, "foodLogEntry").subtracting(mealsBefore).count == 1 }, "the capture did not store one meal")
        let mealId = try XCTUnwrap(ids(strap, "foodLogEntry").subtracting(mealsBefore).first)
        owned.meals.insert(mealId)
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE id = '\(mealId)' AND name = '\(tag)' AND day = '\(f.iso(-1))'"), 1,
                       "the meal is not stored on logical \(f.iso(-1))")
        let loggedAt = try XCTUnwrap(scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE id = '\(mealId)'"))
        XCTAssertTrue(loggedAt >= Int(before) && loggedAt <= Int(Date().timeIntervalSince1970) + 1, "the meal is not at its own instant")
        assertFoodEnergy(623) // Both the 500 kcal stew and the new 123 kcal meal.
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.older(-2)) })
        XCTAssertTrue(contains("Fixture d2 porridge").waitForExistence(timeout: 30), "D-2's meal is missing from D-2")
        assertFoodEnergy(410)
        XCTAssertTrue(waitForCaptureTarget(in: app, value: "On \(f.full(-2))"))
        attach("sd-34-pre4-food-d1")

        // Today's door keeps the logical day; M:323 retains Journal's browsed day across door switches until explicit reset.
        tab("Today")
        XCTAssertTrue(poll { date.exists && date.label.names(logical) }, "Journal's step moved Today: \(date.label)")
        tab("Doses")
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(poll { date.exists && date.label.names(f.older(-2)) })
        app.buttons["date.today"].tap()
        XCTAssertTrue(poll { date.exists && date.label.names(logical) })

        // A demo switch: the journal shows the same day with the sample's rows only; back on live, logical today again.
        tab("More")
        setDemo(true)
        tab("Doses")
        XCTAssertTrue(poll { date.exists && date.label.names(logical) }, "the sample is not on the phone's day: \(date.label)")
        attach("sd-36-pre4-demo")
        // The sample has its own L-theanine, so the live rows are told apart by the live-only fixture meals.
        tab("Food")
        XCTAssertTrue(poll { date.exists && date.label.names(logical) })
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 30))
        XCTAssertFalse(contains("Fixture").exists || contains(tag).exists, "a live meal shows in demo")
        attach("sd-36b-pre4-demo-food")
        tab("More")
        setDemo(false)
        tab("Doses")
        XCTAssertTrue(poll { date.exists && date.label.names(logical) })
        XCTAssertTrue(contains("L-Theanine").waitForExistence(timeout: 30))
        tab("Food")
        XCTAssertTrue(poll { date.exists && date.label.names(logical) })
        let savedMeal = app.buttons["food.meal.\(mealId)"]
        XCTAssertTrue(savedMeal.waitForExistence(timeout: 30), "The live meal is missing after leaving Sample")
        XCTAssertTrue(poll { savedMeal.exists && savedMeal.label.contains(tag) }, "The live meal lost its name after leaving Sample")
        assertFoodEnergy(623)

        XCTAssertEqual(try scalar(biohack, "SELECT takenAt FROM dose_logs WHERE id = 'fx_d1_caffeine'"), Int(f.at(-1, 20, 0)))
        XCTAssertEqual(try scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE id = 'FX-D1-STEW'"), Int(f.at(-1, 19, 0)))
        app.terminate()
        try removeOwned(Owned(doses: owned.doses.subtracting([sentinelDose]), meals: owned.meals.subtracting([sentinelMeal])), strap, biohack)
        // The captured meal's civil day still holds the unrelated fixture toast: its derived total is back to the
        // fixtures' own, not the stale sum with the deleted meal.
        XCTAssertEqual(try foodTotals.food.totals(), foodTotals.withFixtures, "removing the captured meal left stale day totals")
        try clearFixture(strap, biohack)
        try assertSentinelsSurvive(strap, biohack, dose: sentinelDose, meal: sentinelMeal, mg: mg, name: tag)
    }

    /// 23:59 -> 00:01 in the actual UI: Goose runs one 04:00 biological clock across Today and Journal (`journalToday == today`),
    /// so crossing midnight (< 04:00) keeps the present biological day D0 on both Today and Journal with D0's caffeine,
    /// one step back is D-1 without D0's caffeine, and a meal logged at 00:01 is stored under logical day D0 at its own post-midnight instant.
    func testMidnightAdvancesAPresentJournalOnResume() throws {
        let (strap, biohack) = try liveStores()
        let f = Fixture(alignedTo: 23, 58)
        app.launchEnvironment["TZ"] = f.zoneId
        try execute(biohack, "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit, route, formulation, fed_state, "
                    + "dose_unknown, note, source_kind, user_modified) VALUES "
                    + Self.dose("fx_d0_caffeine_mid", "caffeine", "Caffeine", 150, 5.5, f.at(0, 9, 15)))
        let tag = "uitest-midnight-\(UUID().uuidString.prefix(6))"
        let sentinelMeal = "SENTINEL-MEAL-\(UUID().uuidString.prefix(8))"
        try foodTotals.addFixtures([
            Self.meal(sentinelMeal, tag, f.at(-5, 12, 0), f.iso(-5), 100, 1, 1, 1),
        ])
        let owned = Owned(doses: ["fx_d0_caffeine_mid"], meals: [sentinelMeal])
        removeOnExit(owned, strap, biohack)

        app.launch()
        tab("Doses")
        let date = app.buttons["date.label"]
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) }, "before midnight Doses is not on \(f.todayWords(0)): \(date.label)")
        XCTAssertTrue(contains("Caffeine").waitForExistence(timeout: 30))
        attach("sd-41-2359-doses")
        RunLoop.current.run(until: Date().addingTimeInterval(max(0, f.seconds(until: 1, 0, 1))))
        XCUIDevice.shared.press(.home)
        RunLoop.current.run(until: Date().addingTimeInterval(2))
        app.activate()
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) },
                      "before 04:00 after midnight the present biological journal left \(f.todayWords(0)): \(date.label)")
        XCTAssertTrue(waitForCaptureTarget(in: app, value: "Today"))
        XCTAssertFalse(app.buttons["date.next"].isEnabled, "next is not clamped at biological today after midnight")
        XCTAssertTrue(contains("Caffeine").waitForExistence(timeout: 30), "biological today lost its 09:15 caffeine across midnight")
        attach("sd-42-0001-doses")
        scrollDosesPageToTop(in: app)
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.yesterdayWords(-1)) })
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 30))
        XCTAssertFalse(contains("Caffeine").exists, "D0's caffeine leaked onto D-1")
        app.buttons["date.next"].tap()
        XCTAssertTrue(poll { date.label.names(f.todayWords(0)) })
        tab("Today")
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) }, "Today left the logical day at midnight: \(date.label)")
        attach("sd-43-0001-today")
        tab("Food")
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) })
        let mealsBefore = try ids(strap, "foodLogEntry")
        let saved = Int64(Date().timeIntervalSince1970)
        try capture(name: tag, kcal: "88")
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15))
        XCTAssertTrue(poll { try self.ids(strap, "foodLogEntry").subtracting(mealsBefore).count == 1 }, "the capture did not store one meal")
        let mealId = try XCTUnwrap(ids(strap, "foodLogEntry").subtracting(mealsBefore).first)
        owned.meals.insert(mealId)
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE id = '\(mealId)' AND name = '\(tag)' AND day = '\(f.iso(0))'"), 1,
                       "the after-midnight meal before 04:00 is not stored under biological day \(f.iso(0))")
        // Its own instant: after the local midnight and the tap, never before (no backdating), never in the future.
        let loggedAt = try XCTUnwrap(scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE id = '\(mealId)'"))
        XCTAssertTrue(loggedAt >= Int(max(saved, f.at(1, 0, 0))) && loggedAt <= Int(Date().timeIntervalSince1970) + 1,
                      "the after-midnight meal is not at its own instant: \(loggedAt)")
        assertFoodEnergy(88)
        attach("sd-44-0001-food-logged")
        app.terminate()
        try removeOwned(Owned(doses: owned.doses, meals: owned.meals.subtracting([sentinelMeal])), strap, biohack)
        XCTAssertEqual(try foodTotals.food.totals(), foodTotals.withFixtures, "removing the after-midnight meal left stale day totals")
        try assertSentinelsSurvive(strap, biohack, dose: nil, meal: sentinelMeal, mg: nil, name: tag)
    }

    /// Rows a test wrote or saved, by id: only these (and the fixed fixture ids) are ever deleted.
    private final class Owned {
        var doses: Set<String>
        var meals: Set<String>
        init(doses: Set<String> = [], meals: Set<String> = []) { (self.doses, self.meals) = (doses, meals) }
    }

    /// Deletes exactly `owned`'s ids.
    private func removeOwned(_ owned: Owned, _ strap: String, _ biohack: String) throws {
        let list = { (ids: Set<String>) in ids.sorted().map { "'\($0)'" }.joined(separator: ",") }
        if !owned.doses.isEmpty {
            try execute(biohack, "DELETE FROM dose_logs WHERE id IN (\(list(owned.doses)))")
            try execute(biohack, "DELETE FROM pk_dose_captures WHERE id IN (\(list(owned.doses)))")
        }
        // Meals (the app's and the sentinels) through the store, so their days' derived totals are re-banked.
        try foodTotals.food.delete(owned.meals)
    }

    /// On any exit (a thrown unwrap, a failed assertion that stops the test), the owned ids known by then and the
    /// fixture ids are removed; on success they are already gone and this deletes nothing.
    private func removeOnExit(_ owned: Owned, _ strap: String, _ biohack: String) {
        addTeardownBlock { [unowned self] in
            try self.removeOwned(owned, strap, biohack)
            try self.clearFixture(strap, biohack)
        }
    }

    /// Every row id in `table`.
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

    /// The unrelated sentinels (same dose amount / meal name as the test's own rows) survive the test's cleanup, and the
    /// test's own rows are gone; then the sentinels themselves are removed by their ids.
    private func assertSentinelsSurvive(_ strap: String, _ biohack: String, dose: String?, meal: String, mg: String?, name: String) throws {
        if let dose, let mg {
            XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs WHERE id = '\(dose)'"), 1, "cleanup deleted the sentinel dose")
            XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs WHERE dose_amount = \(mg) AND id != '\(dose)'"), 0,
                           "the test's own dose outlived cleanup")
            try execute(biohack, "DELETE FROM dose_logs WHERE id = '\(dose)'")
            XCTAssertEqual(try scalar(biohack, "SELECT count(*) FROM dose_logs WHERE dose_amount = \(mg)"), 0)
        }
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE id = '\(meal)'"), 1, "cleanup deleted the sentinel meal")
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE name = '\(name)' AND id != '\(meal)'"), 0,
                       "the test's own meal outlived cleanup")
        try foodTotals.food.delete([meal])
        XCTAssertEqual(try scalar(strap, "SELECT count(*) FROM foodLogEntry WHERE name = '\(name)'"), 0)
    }

    /// 03:59 -> 04:00 in the actual UI: the 04:00 roll moves Today (D-1 -> D) but not a browsed Journal day: an explicitly
    /// browsed day (D-2) stays on D-2 across the roll on both segments (and across M:323 door retention), while resetting
    /// Journal to today lands on the new biological D.
    func testFourOClockMovesTodayButNoJournal() throws {
        let (strap, biohack) = try liveStores()
        let f = Fixture(alignedTo: 3, 58)
        app.launchEnvironment["TZ"] = f.zoneId
        try foodTotals.addFixtures([
            Self.meal("FX-D2-PORRIDGE", "Fixture d2 porridge", f.at(-2, 8, 30), f.iso(-2), 410, 12, 60, 9),
            Self.meal("FX-D1-STEW", "Fixture d1 stew", f.at(-1, 19, 0), f.iso(-1), 500, 30, 40, 20),
        ])

        app.launch()
        tab("Today")
        let date = app.buttons["date.label"]
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(-1)) }, "at 03:58 Today is not the logical D-1: \(date.label)")
        tab("Doses")
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(-1)) })
        tab("Food")
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(-1)) })
        XCTAssertTrue(contains("Fixture d1 stew").waitForExistence(timeout: 30))
        assertFoodEnergy(500)
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { date.label.names(f.older(-2)) })
        let porridge = app.buttons["food.meal.FX-D2-PORRIDGE"]
        XCTAssertTrue(porridge.waitForExistence(timeout: 30), "The browsed day lost its stored meal")
        XCTAssertTrue(poll { porridge.exists && porridge.label.contains("Fixture d2 porridge") },
                      "The stored meal never acquired its name before 04:00")
        assertFoodEnergy(410)
        XCTAssertFalse(contains("Fixture d1 stew").exists)
        attach("sd-51-0358-food-browsed")
        RunLoop.current.run(until: Date().addingTimeInterval(max(0, f.seconds(until: 0, 4, 0, 5))))
        XCUIDevice.shared.press(.home)
        RunLoop.current.run(until: Date().addingTimeInterval(2))
        app.activate()
        RunLoop.current.run(until: Date().addingTimeInterval(2))
        XCTAssertTrue(poll { date.exists && date.label.names(f.older(-2)) }, "04:00 moved a browsed journal: \(date.label)")
        XCTAssertTrue(porridge.exists && porridge.label.contains("Fixture d2 porridge"))
        assertFoodEnergy(410)
        XCTAssertFalse(contains("Fixture d1 stew").exists)
        attach("sd-52-0400-food-browsed")
        tab("Doses")
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(poll { date.exists && date.label.names(f.older(-2)) }, "the switch lost the browsed day after 04:00: \(date.label)")
        tab("Today")
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) }, "04:00 did not move Today to D: \(date.label)")
        attach("sd-53-0400-today")
        tab("Doses")
        scrollDosesPageToTop(in: app)
        XCTAssertTrue(poll { date.exists && date.label.names(f.older(-2)) }, "M:323 lost Journal's browsed day across door switch: \(date.label)")
        app.buttons["date.today"].tap()
        XCTAssertTrue(poll { date.exists && date.label.names(f.todayWords(0)) }, "after 04:00 resetting journal to today did not reach civil D: \(date.label)")
        XCTAssertFalse(app.buttons["date.next"].isEnabled)
        app.terminate()
        try clearFixture(strap, biohack)
    }

    private func assertFoodEnergy(_ kcal: Int, file: StaticString = #filePath, line: UInt = #line) {
        // The eaten figure speaks the whole value and unit. The nutrient list has its own food.totals container.
        let label = "\(kcal) kcal"
        let figure = app.scrollViews["screen.food"].descendants(matching: .any)
            .matching(NSPredicate(format: "label == %@", label)).firstMatch
        XCTAssertTrue(figure.waitForExistence(timeout: 10), "Expected Food's eaten figure to read \(label)", file: file, line: line)
    }

    private func assertEmptyPastFoodDay(timeout: TimeInterval, file: StaticString = #filePath, line: UInt = #line) {
        let food = app.scrollViews["screen.food"]
        let title = food.staticTexts.matching(NSPredicate(format: "label == %@", "No meals on this day")).firstMatch
        XCTAssertTrue(title.waitForExistence(timeout: timeout), "Missing the historical empty state", file: file, line: line)
        XCTAssertTrue(food.descendants(matching: .any).matching(identifier: "food.empty").firstMatch.exists, file: file, line: line)
        XCTAssertFalse(food.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'food.meal.'")).firstMatch.exists,
                       "The empty day shows a meal row", file: file, line: line)
        XCTAssertFalse(contains("Fixture").exists, "The empty day shows a fixture meal", file: file, line: line)
    }

    private func quickLog(_ amount: String) throws {
        openJournalCapture(in: app, mode: "dose")
        pickQuickLogCompound(in: app, named: "Caffeine")
        typeQuickLogFigure(in: app, amount: amount)
        let commit = quickLogCommitButton(in: app)
        XCTAssertTrue(poll { commit.exists && commit.isEnabled && commit.isHittable }, "Quick log commit button did not enable")
        commit.tap()
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "quickLog.commit", timeout: 10), "the Quick log sheet did not close")
    }

    private func capture(name: String, kcal: String) throws {
        openJournalCapture(in: app, mode: "meal")
        let form = app.scrollViews["sheet.scroll"]
        XCTAssertTrue(form.waitForExistence(timeout: 5))
        for (id, text) in [("capture.name", name), ("capture.kcal", kcal)] {
            let field = form.textFields[id]
            for _ in 0..<5 {
                if field.exists && field.isHittable && form.frame.contains(field.frame) { break }
                if field.exists && field.frame.midY < form.frame.midY { form.swipeDown(velocity: .slow) }
                else { form.swipeUp(velocity: .slow) }
            }
            XCTAssertTrue(field.exists && field.isHittable, "\(id) is out of reach")
            field.tap()
            field.typeText(text)
            let done = app.buttons["entry.keyboardDone"]
            if app.keyboards.firstMatch.exists || done.exists {
                XCTAssertTrue(poll { done.exists && done.isHittable })
                done.tap()
                XCTAssertTrue(poll { !self.app.keyboards.firstMatch.exists })
            }
            XCTAssertEqual(field.value as? String, text)
        }
        let log = app.buttons["capture.log"]
        XCTAssertTrue(poll { log.exists && log.isEnabled && log.isHittable })
        log.tap()
    }

    // MARK: Fixture

    private static func dose(_ id: String, _ compound: String, _ name: String, _ mg: Double, _ halfLife: Double, _ at: Int64) -> String {
        let payload = "{\"id\":\"\(id)\",\"compoundId\":\"\(compound)\",\"compoundName\":\"\(name)\",\"doseMg\":\(mg),"
            + "\"takenAtEpochSec\":\(at),\"halfLifeHours\":\(halfLife),\"doseAmount\":\(mg),\"doseUnit\":\"MG\",\"route\":\"ORAL\","
            + "\"formulation\":\"IMMEDIATE_RELEASE\",\"fedState\":\"AUTO\",\"doseUnknown\":false,\"sourceKind\":\"MANUAL\",\"userModified\":false}"
        return "('\(id)', \(at), '\(payload)', \(mg), 'MG', 'ORAL', 'IMMEDIATE_RELEASE', 'AUTO', 0, '', 'MANUAL', 0)"
    }

    private static func meal(_ id: String, _ name: String, _ at: Int64, _ day: String, _ kcal: Double, _ p: Double, _ c: Double, _ f: Double) -> SyntheticMealFixture {
        GooseUITestFoodStore.meal(id, name, at, day, kcal, p, c, f)
    }

    private func clearFixture(_ strap: String, _ biohack: String) throws {
        try execute(biohack, "DELETE FROM dose_logs WHERE id IN (\(Self.doseIds.map { "'\($0)'" }.joined(separator: ",")))")
        // Fixture meals go through the store, which re-banks their days' derived totals.
        try foodTotals.food.delete(Set(Self.mealIds))
    }

    // MARK: Helpers

    private func contains(_ fragment: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
    }

    private func element(_ id: String) -> XCUIElement { app.descendants(matching: .any)[id] }

    /// Verifies that `element` is mounted and contained inside `detail`'s unobstructed visible viewport before scrolling,
    /// excluding top header and date chrome, bottom bars or keyboards, and active modal or notice overlays.
    private func assertVisibleInDetailViewport(_ element: XCUIElement, in detail: XCUIElement, context: String,
                                               file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertTrue(element.waitForExistence(timeout: 15),
                      "\(context): expected current-level field did not appear on DoseDetail", file: file, line: line)
        var lastElementFrame = CGRect.zero
        var lastViewport = CGRect.zero
        var lastOverlay: String?
        let visible = poll {
            guard detail.exists, element.exists else { return false }
            let windowFrame = self.app.windows.firstMatch.frame
            let detailFrame = detail.frame
            let elementFrame = element.frame
            lastElementFrame = elementFrame
            guard !windowFrame.isEmpty, !detailFrame.isEmpty, !elementFrame.isEmpty,
                  elementFrame.width > 0, elementFrame.height > 0 else {
                lastViewport = .zero
                return false
            }
            var viewport = detailFrame.intersection(windowFrame)
            let scroll = detail.scrollViews.firstMatch
            if scroll.exists && !scroll.frame.isEmpty {
                viewport = viewport.intersection(scroll.frame)
            }
            guard !viewport.isEmpty else {
                lastViewport = .zero
                return false
            }
            var topLimit = viewport.minY
            let topChrome: [XCUIElement] = [
                self.app.navigationBars.firstMatch,
                detail.descendants(matching: .any).matching(identifier: "header.title").firstMatch,
                detail.buttons["header.back"].firstMatch,
                detail.descendants(matching: .any).matching(identifier: "header.day").firstMatch,
                detail.buttons["date.label"].firstMatch,
            ]
            for chrome in topChrome where chrome.exists {
                let frame = chrome.frame
                if !frame.isEmpty && frame.intersects(viewport) && frame.minY <= viewport.midY {
                    topLimit = max(topLimit, frame.maxY)
                }
            }
            var bottomLimit = viewport.maxY
            let bottomChrome: [XCUIElement] = [
                self.app.tabBars.firstMatch,
                self.app.buttons["tab.today"].firstMatch,
                self.app.buttons["capture.bar"].firstMatch,
                self.app.keyboards.firstMatch,
            ]
            for chrome in bottomChrome where chrome.exists {
                let frame = chrome.frame
                if !frame.isEmpty && frame.intersects(viewport) && frame.maxY >= viewport.midY {
                    bottomLimit = min(bottomLimit, frame.minY)
                }
            }
            let unobstructed = CGRect(
                x: viewport.minX,
                y: topLimit,
                width: viewport.width,
                height: max(0, bottomLimit - topLimit)
            )
            lastViewport = unobstructed
            guard !unobstructed.isEmpty, unobstructed.contains(elementFrame) else { return false }
            let overlays: [(String, XCUIElement)] = [
                ("alert", self.app.alerts.firstMatch),
                ("sheet", self.app.sheets.firstMatch),
                ("notice", self.app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Undo, '")).firstMatch),
                ("screen.quickLog", self.app.descendants(matching: .any).matching(identifier: "screen.quickLog").firstMatch),
                ("screen.foodCapture", self.app.descendants(matching: .any).matching(identifier: "screen.foodCapture").firstMatch),
                ("screen.calendar", self.app.descendants(matching: .any).matching(identifier: "screen.calendar").firstMatch),
            ]
            for (name, overlay) in overlays where overlay.exists {
                let frame = overlay.frame
                if !frame.isEmpty && frame.intersects(elementFrame) {
                    lastOverlay = "\(name) \(frame)"
                    return false
                }
            }
            lastOverlay = nil
            return true
        }
        let overlayNote = lastOverlay.map { ", obscured by \($0)" } ?? ""
        XCTAssertTrue(visible,
                      "\(context): current-level field frame \(lastElementFrame) was not inside unobstructed detail viewport \(lastViewport)\(overlayNote)",
                      file: file, line: line)
    }

    private func systemBack() {
        let custom = app.buttons["doseDetail.back"]
        if custom.waitForExistence(timeout: 2) && custom.isHittable { custom.tap(); return }
        let named = app.buttons["Back"]
        if named.waitForExistence(timeout: 2) && named.isHittable { named.tap(); return }
        let back = app.navigationBars.buttons.element(boundBy: 0)
        XCTAssertTrue(back.waitForExistence(timeout: 5))
        back.tap()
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

    private func poll(_ ok: () throws -> Bool) -> Bool {
        for _ in 0..<50 {
            if (try? ok()) == true { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        }
        return false
    }

    /// The test's isolated `goose_biohack.sqlite` under `-GOOSE_STORE_DIR`.
    private func biohackDatabase() -> String? {
        let path = scratchStoreDir.appendingPathComponent("goose_biohack.sqlite").path
        let deadline = Date().addingTimeInterval(20)
        repeat {
            if FileManager.default.fileExists(atPath: path) { return path }
            RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        } while Date() < deadline
        return nil
    }

    /// The test's isolated `whoop.sqlite` under `-GOOSE_STORE_DIR`.
    private func waitForLiveDatabase() -> String? {
        let path = scratchStoreDir.appendingPathComponent("whoop.sqlite").path
        let deadline = Date().addingTimeInterval(20)
        repeat {
            if FileManager.default.fileExists(atPath: path) { return path }
            RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        } while Date() < deadline
        return nil
    }

    /// A dock door by its title. `Doses` and `Food` are Journal's two segments: Journal's door (tapped only when another
    /// door is lit, so Journal's own day is not disturbed), then its switch.
    private func tab(_ title: String) {
        let segment = ["Doses", "Food"].contains(title)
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
