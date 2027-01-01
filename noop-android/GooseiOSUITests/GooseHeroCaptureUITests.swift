import SQLite3
import XCTest

/// Today's hero and capture in the running app. On the sample seed (today pinned to Fri 20 Nov 2026, 21:35 on the phone's clock, when a dose is
/// due): Today's dial and rows, a due dose taken by a tap and undone, the three-zone capture sheet with its one Log button, What-If on the 36-hour axis
/// with the Bedtime Cutoff and its Reset, and all of it at the largest text size on whatever screen the run uses (a
/// 375 × 667 one for the compact check). On a cold install with sample data off: a schedule made, changed and removed
/// in the app's real SQLite journal, found again after a relaunch, and never written from sample data.
@MainActor
final class GooseHeroCaptureUITests: XCTestCase {
    private static let coldStartArgument = "-GOOSE_UITEST_COLD_START"
    private static let ax3 = ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"]

    private var app: XCUIApplication!
    private var today: GooseTodayPage { GooseTodayPage(app: app) }

    override func setUp() async throws {
        continueAfterFailure = false
        app = XCUIApplication()
    }

    /// Fri 20 Nov 2026, 21:35 on the phone's clock. The sample person's BPC-157 is due at 21:30, whatever zone the phone is in.
    private static var duePast2130: String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .current
        return String(Int(calendar.date(from: DateComponents(year: 2026, month: 11, day: 20, hour: 21, minute: 35))!.timeIntervalSince1970))
    }

    /// Launches on the sample seed and waits until Today has read the sample day.
    private func launchSample(_ extra: [String] = []) {
        app.launchArguments = ["-GOOSE_DEMO_SEED", "-GOOSE_UITEST_NOW_EPOCH", Self.duePast2130] + extra
        app.launch()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30), "the app never reached the foreground")
        XCTAssertTrue(wait(app.buttons["date.label"], "Fri 20 Nov"), "Today never settled on the sample day")
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 15), "Today's vitals never drew")
    }

    // MARK: 1. Today

    func testTodayShowsTheDialTheFourVitalsAndTheDueRowsOnlyOnToday() throws {
        launchSample()
        let screen = app.windows.firstMatch.frame

        // The dial in the middle of the page, the goose in the middle of the dial, a button in each lower corner.
        let dial = today.dial, twin = today.goose, pond = today.pond
        today.reveal(pond)
        XCTAssertTrue(dial.exists && twin.exists && pond.exists && today.timeline.exists)
        XCTAssertGreaterThanOrEqual(dial.frame.width, min(screen.width - 40, 320) - 1)
        XCTAssertEqual(dial.frame.midX, screen.midX, accuracy: 1)
        XCTAssertGreaterThanOrEqual(twin.frame.width, 90)
        XCTAssertEqual(twin.frame.midX, screen.midX, accuracy: 2)
        XCTAssertTrue(dial.frame.insetBy(dx: -1, dy: -1).contains(twin.frame), "the goose's target leaves the dial")
        // The Twin says what it is doing in words, never a raw state token.
        XCTAssertTrue(!twin.label.isEmpty && !twin.label.contains("_"), twin.label)
        for button in [pond, today.timeline] { XCTAssertGreaterThanOrEqual(button.frame.height, 43.99) }
        XCTAssertLessThan(today.timeline.frame.maxX, pond.frame.minX)
        snapshot("r301-01-today")

        // The Pond button opens the Pocket Pond; so does a long press on the Twin (a tap honks).
        let closePond = app.buttons["pond.close"]
        func pondTransitionState() -> String {
            "pond.close.exists=\(closePond.exists), twin.exists=\(twin.exists), twin.isHittable=\(twin.isHittable)"
        }
        func assertPondDismissedAndTwinReady(_ transition: String, file: StaticString = #filePath, line: UInt = #line) {
            let disappeared = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: closePond)
            let dismissResult = XCTWaiter.wait(for: [disappeared], timeout: 10)
            XCTAssertEqual(dismissResult, .completed,
                           "\(transition): pond.close did not disappear (waiter=\(dismissResult.rawValue), \(pondTransitionState()))",
                           file: file, line: line)
            XCTAssertTrue(poll { !closePond.exists && twin.exists && twin.isHittable },
                          "\(transition): Twin did not become hittable after pond.close disappeared (\(pondTransitionState()))",
                          file: file, line: line)
        }

        pond.tap()
        XCTAssertTrue(closePond.waitForExistence(timeout: 10),
                      "Pond button open -> pond.close appear failed (\(pondTransitionState()))")
        closePond.tap()
        assertPondDismissedAndTwinReady("first pond.close tap -> Pocket Pond dismiss")
        twin.press(forDuration: 1.2)
        XCTAssertTrue(closePond.waitForExistence(timeout: 10),
                      "Twin 1.2s long press -> pond.close reappear failed (\(pondTransitionState()))")
        closePond.tap()
        assertPondDismissedAndTwinReady("second pond.close tap -> Pocket Pond dismiss")

        // Under it the four rows, one under the other, each a full target that says its name first. Recovery is on the dial.
        today.reveal(today.row("caffeineAtBed"))
        let rows = GooseTodayPage.rows.map(today.row)
        for (row, name) in zip(rows, ["Sleep", "Strain", "HRV", "Caffeine at bed"]) {
            XCTAssertTrue(row.exists, name)
            XCTAssertTrue(row.label.hasPrefix(name), row.label)
            XCTAssertGreaterThanOrEqual(row.frame.height, 44, "\(name) \(row.frame)")
        }
        for (above, below) in zip(rows, rows.dropFirst()) {
            XCTAssertLessThanOrEqual(above.frame.maxY, below.frame.minY + 1, "\(above.label) runs into \(below.label)")
            XCTAssertEqual(above.frame.minX, below.frame.minX, accuracy: 1)
        }
        XCTAssertTrue(today.openRecovery.exists)

        // The locked words: nothing on Today names the strap by its codename or shouts a rail's title.
        let banned = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS 'DUE RIGHT NOW' OR label MATCHES %@",
                                                                          ".*\\bMG\\b.*"))
        XCTAssertEqual(banned.count, 0, "a banned word is on Today")
        // Negative control: the same query does find words that are on Today.
        XCTAssertGreaterThan(app.descendants(matching: .any).matching(NSPredicate(format: "label MATCHES %@", ".*\\bdue\\b.*")).count, 0)

        // One card holds what is due, and says how many. No What-If strip or Telemetry tiles on Today.
        XCTAssertTrue(today.dueCard.exists)
        XCTAssertGreaterThanOrEqual(today.dosesDue, 1, "the sample day has nothing due")
        XCTAssertTrue(today.take.exists)
        XCTAssertFalse(element("today.whatIf").exists, "What-If strip must be absent")
        XCTAssertFalse(element("today.telemetry.spo2").exists, "Telemetry tiles are off Today")

        // A past day: no due card, and the header offers the way back.
        for _ in 0..<6 where !app.buttons["date.prev"].exists || !app.buttons["date.prev"].isHittable { app.swipeDown() }
        app.buttons["date.prev"].tap()
        XCTAssertTrue(wait(app.buttons["date.label"], "Thu 19 Nov"))
        XCTAssertTrue(dial.waitForExistence(timeout: 10))
        XCTAssertTrue(poll { !self.today.dueCard.exists }, "the due card shows on a past day")
        XCTAssertTrue(app.buttons["date.today"].exists, "a past day has no way back to today")
        snapshot("r301-02-today-yesterday")
        app.buttons["date.today"].tap()
        XCTAssertTrue(today.dueCard.waitForExistence(timeout: 10), "the due card did not come back on today")
    }

    func testADueRowIsTakenByASwipeAndUndoneWhereItStood() throws {
        launchSample()
        let take = today.take, undo = today.undo
        XCTAssertTrue(take.waitForExistence(timeout: 10), "nothing to take on Today")
        XCTAssertTrue(take.isHittable, "the due card is not the first thing on the page")
        XCTAssertGreaterThanOrEqual(take.frame.height, 44)
        let label = take.label, due = today.dosesDue

        // One tap takes everything on the card. The notice says so and undoes it.
        take.tap()
        XCTAssertTrue(undo.waitForExistence(timeout: 6), "Take left no notice with an Undo")
        XCTAssertTrue(undo.label.hasPrefix("Undo, Took "), undo.label)
        XCTAssertTrue(poll { !self.today.dueCard.exists }, "a dose that was taken is still due")
        snapshot("r301-03-due-taken")
        undo.tap()
        XCTAssertTrue(today.take.waitForExistence(timeout: 10), "Undo did not bring the due dose back")
        XCTAssertEqual(today.take.label, label, "Undo did not bring all of it back")
        XCTAssertEqual(today.dosesDue, due)

        // Take, then leave it: the notice goes by itself and the tap can still be undone at the foot of the page.
        XCTAssertTrue(poll { self.today.take.exists && self.today.take.isEnabled })
        today.take.tap()
        XCTAssertTrue(undo.waitForExistence(timeout: 6), "the second Take left no notice")
        XCTAssertTrue(poll(within: 20) { !undo.exists }, "the notice never went")
        XCTAssertFalse(today.dueCard.exists, "the taken dose is due again")
        let later = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'undo.'")).firstMatch
        today.reveal(later)
        XCTAssertTrue(later.exists, "the taken dose is not in Can be undone")
    }

    // MARK: 2. Quick Capture

    func testQuickCaptureHasOneLogButtonThatNeverMoves() throws {
        launchSample()
        let bar = app.buttons["capture.bar"], log = captureSheet.buttons["quickLog.commit"]
        openCapture()
        XCTAssertTrue(log.waitForExistence(timeout: 10))
        XCTAssertEqual(app.buttons.matching(identifier: "quickLog.commit").count, 1)
        let home = log.frame, screen = app.windows.firstMatch.frame
        XCTAssertGreaterThanOrEqual(home.height, 49.5, "\(home)")
        XCTAssertGreaterThan(home.minY, screen.height * 0.8, "Commit CTA is not at the bottom: \(home)")

        func checkLog(_ checkpoint: String, keyboard: Bool = false) {
            let actions = captureSheet.buttons.matching(identifier: "quickLog.commit")
            XCTAssertEqual(actions.count, 1, checkpoint)
            XCTAssertGreaterThanOrEqual(log.frame.height, 49.5, checkpoint)
            if keyboard {
                XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 5), checkpoint)
                XCTAssertLessThanOrEqual(log.frame.maxY, app.keyboards.firstMatch.frame.minY + 1, checkpoint)
                XCTAssertTrue(log.isHittable, checkpoint)
            } else {
                XCTAssertTrue(poll { abs(log.frame.minY - home.minY) <= 2 }, checkpoint)
            }
        }
        checkLog("Empty mounted sheet")
        // Pick a compound + enter an amount to verify live PK preview, Baseline compare, and vernier ruler.
        pickCompound("Caffeine", unit: "MG")
        let field = app.textFields["quickLog.amount"]
        XCTAssertTrue(field.waitForExistence(timeout: 5), "Caffeine amount field")
        let scroll = captureSheet.scrollViews["sheet.scroll"]
        let previews = scroll.descendants(matching: .any).matching(identifier: "quickLog.preview")
        let preview = previews.firstMatch
        let projection = scroll.staticTexts["Range at bed 112 to 179 mg est. This dose adds 85 mg est."]
        let done = app.buttons["entry.keyboardDone"]
        func checkFoldedPreview() {
            XCTAssertTrue(done.waitForExistence(timeout: 3) && done.isHittable, "keyboard Done missing")
            XCTAssertTrue(poll(captureKeyboardSettled(in: app)), "Keyboard moved during the folded preview")
            XCTAssertTrue(poll { preview.exists && abs(preview.frame.height - 32) <= 2 },
                          "the keyboard did not fold the preview: \(preview.frame)")
            XCTAssertEqual(previews.count, 1)
            XCTAssertEqual(preview.label, "Dose preview")
            XCTAssertEqual(preview.value as? String, "Preview of this dose now, 100 mg")
            XCTAssertTrue(projection.exists, "The folded preview lost the bedtime forecast")
            // The footer and folded summary use the same sheet margins.
            XCTAssertGreaterThanOrEqual(preview.frame.width, log.frame.width, "The folded summary should span the panel")
            XCTAssertEqual(preview.frame.minX, captureSheet.buttons["Add to stack"].frame.minX, accuracy: 1)
            XCTAssertEqual(preview.frame.maxX, log.frame.maxX, accuracy: 1)
            let amount = scroll.buttons["100 mg"]
            XCTAssertTrue(amount.isHittable)
            let viewport = scroll.frame
            let clearBottom = viewport.maxY - 24 // GooseSheetScroll's bottom fade
            let figure = amount.frame, summary = preview.frame, forecast = projection.frame
            assertInside([figure, summary, forecast], viewport, "folded dose")
            assertVisible(figure, between: viewport.minY, and: clearBottom, "editable amount")
            assertVisible(summary, between: figure.maxY, and: clearBottom, "folded summary")
            assertVisible(forecast, between: summary.maxY, and: clearBottom, "bedtime forecast")
        }
        checkLog("Caffeine before amount")
        focusAmount()
        XCTAssertTrue(poll(captureKeyboardSettled(in: app)), "Keyboard moved before recording Log position")
        checkLog("Amount keyboard", keyboard: true)
        let typingY = log.frame.minY
        field.typeText("100")
        checkLog("100 mg with keyboard", keyboard: true)
        XCTAssertEqual(log.frame.minY, typingY, accuracy: 2, "Typing moved Log")
        checkFoldedPreview()
        done.tap()

        XCTAssertTrue(preview.waitForExistence(timeout: 5), "Live PK preview missing")
        XCTAssertEqual(preview.frame.height, 112, accuracy: 2, "Live PK preview did not expand: \(preview.frame)")
        XCTAssertEqual(preview.value as? String, "Preview of this dose now, 100 mg")
        XCTAssertTrue(projection.exists, "The expanded preview lost the bedtime forecast")
        checkLog("Expanded preview")
        let compare = app.buttons["quickLog.compare"]
        XCTAssertTrue(compare.waitForExistence(timeout: 5), "Baseline compare toggle missing")
        XCTAssertFalse(compare.isSelected, "Baseline compare starts on")
        compare.tap()
        XCTAssertTrue(poll { compare.isSelected }, "Baseline compare did not switch on")
        compare.tap()
        let ruler = element("quickLog.ruler")
        XCTAssertTrue(ruler.waitForExistence(timeout: 5), "Dose amount ruler missing")
        XCTAssertEqual(ruler.value as? String, "100 mg", "Dose amount ruler did not reflect 100 mg")
        checkLog("Baseline and ruler visible")
        let fine = app.buttons["Fine 0.25×"]
        XCTAssertTrue(fine.waitForExistence(timeout: 5), "Fine adjustment")
        fine.tap()
        checkLog("Fine ruler")
        snapshot("r301-04-capture")

        // The keyboard folds the preview to its 32 pt summary and Done restores it to 112 pt.
        focusAmount()
        checkFoldedPreview()
        checkLog("Collapsed preview", keyboard: true)
        XCTAssertEqual(log.frame.minY, typingY, accuracy: 2, "Reopening the keyboard moved Log")
        snapshot("r301-06-capture-keyboard")
        done.tap()
        XCTAssertTrue(poll { abs(preview.frame.height - 112) <= 2 && abs(log.frame.minY - home.minY) <= 2 },
                      "dismissing the keyboard did not restore the preview: \(preview.frame)")

        // Options button exists and opens options pane without moving the footer CTA.
        let options = app.buttons["quickLog.options"]
        XCTAssertTrue(options.waitForExistence(timeout: 5))
        options.tap()
        snapshot("r301-05-capture-options")
        app.buttons["sheet.back"].tap()
        XCTAssertTrue(log.waitForExistence(timeout: 5))
        XCTAssertEqual(log.frame.minY, home.minY, accuracy: 2, "Commit CTA moved when returning from Options")

        // Close dismisses cleanly.
        let close = app.buttons["quickLog.close"]
        if close.exists { close.tap() } else { app.buttons["Close"].tap() }
        discardDose()
        XCTAssertTrue(poll { !log.exists }, "Close did not close the sheet")

        // A usual dose chip populates the draft and commits cleanly.
        openCapture()
        let usual = captureSheet.buttons.matching(NSPredicate(
            format: "identifier BEGINSWITH 'quickLog.usual.' AND label == %@", "BPC-157, Subcutaneous, Vial C, 250 micrograms"
        )).firstMatch
        XCTAssertTrue(usual.waitForExistence(timeout: 10), "no usual dose is offered")
        XCTAssertGreaterThanOrEqual(usual.frame.height, 44)
        usual.tap()
        XCTAssertEqual(log.label, "Log 250 µg")
        XCTAssertTrue(log.isEnabled && log.isHittable)
        log.tap()
        XCTAssertTrue(poll { !log.exists }, "two touches did not log the usual dose")
        let receipt = app.buttons["Undo, Logged 250 µg BPC-157"]
        XCTAssertTrue(receipt.waitForExistence(timeout: 10) && receipt.isEnabled && receipt.isHittable,
                      "the usual dose left no actionable notice")

        // The meal side keeps the same single button in the same place, with recorded portions on hand.
        openCapture()
        app.buttons["capture.mode.meal"].tap()
        let meal = element("screen.foodCapture")
        let mealLog = meal.buttons["capture.log"]
        XCTAssertTrue(mealLog.waitForExistence(timeout: 10))
        XCTAssertEqual(mealLog.frame.minY, home.minY, accuracy: 2, "the meal sheet's Log is somewhere else")
        XCTAssertTrue(meal.staticTexts["Choose a recent food or enter energy"].waitForExistence(timeout: 5),
                      "Meal energy preview missing")
        let chicken = meal.buttons["capture.recent.sample-meal-2"]
        XCTAssertTrue(chicken.waitForExistence(timeout: 5), "the recorded lunch is not on the meal sheet")
        XCTAssertEqual(chicken.label, "Chicken rice bowl")
        let yoghurt = meal.buttons["capture.recent.sample-meal-3"]
        let rightEdge = app.windows.firstMatch.frame.maxX - 8
        for _ in 0..<5 {
            if chicken.exists && chicken.frame.maxX < rightEdge && chicken.isHittable { break }
            let y = yoghurt.exists ? yoghurt.frame.midY : chicken.frame.midY
            let start = app.windows.firstMatch.coordinate(withNormalizedOffset: CGVector(dx: 0.85, dy: 0)).withOffset(CGVector(dx: 0, dy: y))
            start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: -200, dy: 0)))
        }
        chicken.tap()
        XCTAssertEqual(meal.textFields["capture.kcal"].value as? String, "620")
        XCTAssertTrue(meal.staticTexts["This meal adds 620 kcal to 1,170"].exists)
        XCTAssertTrue(meal.staticTexts["1,790 kcal"].exists)
        XCTAssertTrue(mealLog.isEnabled)
        meal.buttons["capture.log.close"].tap()
        XCTAssertTrue(poll { !mealLog.exists })

        // A past day: the same button in the same place, off until a time is picked.
        app.buttons["date.prev"].tap()
        XCTAssertTrue(wait(app.buttons["date.label"], "Thu 19 Nov"))
        XCTAssertTrue(poll(within: 20) { bar.exists && bar.isEnabled && (bar.value as? String)?.hasPrefix("On ") == true })
        openCapture()
        XCTAssertTrue(captureSheet.staticTexts["entry.day"].waitForExistence(timeout: 10))
        XCTAssertEqual(log.frame.minY, home.minY, accuracy: 1, "the past-day sheet's Log is somewhere else")
        XCTAssertFalse(log.isEnabled, "Log is on before a time is picked")
        XCTAssertEqual(captureSheet.buttons["capture.takenRow"].label, "Taken, No time")
        snapshot("r301-07-capture-past")
    }

    func testInvalidDoseWithholdsTheForecastAndRulerUntilTheAmountIsValid() {
        checkDoseCorrection(combined: true)
    }

    func testInvalidDoseClearedBeforeTypingValidAmount() {
        checkDoseCorrection(combined: false)
    }

    private func checkDoseCorrection(combined: Bool) {
        launchSample()
        openCapture()
        let log = captureSheet.buttons["quickLog.commit"]
        let field = app.textFields["quickLog.amount"]
        let preview = element("quickLog.preview")
        let ruler = element("quickLog.ruler")
        let done = app.buttons["entry.keyboardDone"]
        XCTAssertTrue(log.waitForExistence(timeout: 10))
        // Loop 2 safety: fresh draft starts empty with disabled commit CTA.
        XCTAssertFalse(log.isEnabled)
        pickCompound("Caffeine", unit: "MG")
        XCTAssertTrue(field.waitForExistence(timeout: 5), "Caffeine amount field")
        for (previous, invalid) in [("", "0"), ("0", ".")] {
            focusAmount()
            if !previous.isEmpty {
                XCTAssertEqual(field.value as? String, previous)
                field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: previous.count))
            }
            field.typeText(invalid)
            if done.waitForExistence(timeout: 2) { done.tap() }
            XCTAssertEqual(field.value as? String, invalid)
            XCTAssertFalse(log.isEnabled, "Commit CTA must stay disabled on '\(invalid)'")
            XCTAssertTrue(preview.waitForExistence(timeout: 3), "Invalid amount feedback for \(invalid)")
            XCTAssertEqual(preview.label, "Enter a dose above 0")
            XCTAssertFalse((preview.value as? String ?? "").contains("Preview of this dose now"))
            XCTAssertFalse(app.staticTexts["Estimated at bed 59 mg"].exists)
            XCTAssertFalse(ruler.exists, "Ruler must be withheld on invalid dose '\(invalid)'")
        }
        snapshot("r301-invalid-dose")

        focusAmount()
        XCTAssertTrue(poll(captureKeyboardSettled(in: app)), "Amount keyboard moved before correction")
        XCTAssertEqual(field.value as? String, ".")
        if combined {
            // Keep the correction in one burst, without an observation between keys.
            field.typeText(XCUIKeyboardKey.delete.rawValue + "200")
        } else {
            field.typeText(XCUIKeyboardKey.delete.rawValue)
            XCTAssertTrue(field.exists && (field.value as? String ?? "").isEmpty, "Delete did not clear the decimal point")
            XCTAssertFalse(log.isEnabled)
            XCTAssertFalse(ruler.exists)
            field.typeText("200")
        }
        XCTAssertEqual(field.value as? String, "200", "Amount before Done")
        if done.waitForExistence(timeout: 2) { done.tap() }
        XCTAssertEqual(field.value as? String, "200")
        XCTAssertTrue(poll { log.isEnabled && log.label.contains("200") }, "Commit CTA did not enable for 200 mg: \(log.label)")
        XCTAssertTrue(preview.waitForExistence(timeout: 5))
        XCTAssertTrue((preview.value as? String)?.hasPrefix("Preview of this dose now") == true)
        XCTAssertEqual(preview.frame.height, 112, accuracy: 2)
        XCTAssertTrue(ruler.waitForExistence(timeout: 5), "Ruler did not reappear for valid 200 mg")
        XCTAssertEqual(ruler.value as? String, "200 mg", "Dose amount ruler did not reflect 200 mg")
    }

    // MARK: 3. Schedules (P0-8)

    func testManualCompoundSwitchUsesFiveGramsInPreviewRulerAndLiveJournal() throws {
        let token = UUID().uuidString
        app.launchArguments = [Self.coldStartArgument, token]
        app.launch()
        XCTAssertTrue(app.setupConsent.waitForExistence(timeout: 15))
        XCTAssertTrue(app.buttons["setup.skip"].waitForExistence(timeout: 15), "Live setup")
        app.acceptSetupAndSkip()
        openCapture()

        pickCompound("Caffeine", unit: "MG")

        let amount = app.textFields["quickLog.amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 10))
        focusAmount()
        amount.typeText("100")
        app.buttons["entry.keyboardDone"].tap()
        XCTAssertEqual(amount.value as? String, "100", "Caffeine amount before switching")
        pickCompound("Creatine Monohydrate", unit: "G")
        XCTAssertEqual(amount.value as? String ?? "", "", "The previous 100 mg survived the switch")
        XCTAssertFalse(element("quickLog.ruler").exists, "Ruler retained the Caffeine amount")
        let log = captureSheet.buttons["quickLog.commit"]
        XCTAssertFalse(log.isEnabled, "Switching compound must clear amount and disable commit")
        focusAmount()
        amount.typeText("5")
        app.buttons["entry.keyboardDone"].tap()
        let preview = element("quickLog.preview"), ruler = element("quickLog.ruler")
        XCTAssertTrue(preview.waitForExistence(timeout: 5), "Creatine preview")
        XCTAssertTrue((preview.value as? String)?.contains("5 g") == true, "Preview has the wrong quantity")
        XCTAssertTrue(ruler.waitForExistence(timeout: 5), "Creatine ruler")
        XCTAssertEqual(ruler.value as? String, "5 g")
        XCTAssertTrue(log.label.contains("5 g"), "Commit has the wrong quantity")
        XCTAssertTrue(poll { log.isEnabled && log.label.contains("5") }, "Commit CTA missing 5 g sentence: \(log.label)")
        log.tap()
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "quickLog.commit", timeout: 15))
        let exact = "SELECT count(*) FROM dose_logs WHERE ABS(dose_amount - 5) < 0.001 AND dose_unit = 'G' AND json_extract(payload, '$.compoundId') = 'creatine_monohydrate'"
        XCTAssertTrue(poll { try self.scalar(token, exact) == 1 })
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM dose_logs"), 1)
    }

    private static let traceTrends = "-GOOSE_UITEST_TRENDS_TOUCH"

    private func trendsEvidence() -> String {
        let chart = element("trends.chart"), readout = element("trends.readout")
        let hrv = element("trends.plot.1"), recovery = element("trends.plot.4")
        let aligned = app.buttons["trends.phaseLock.open"]
        return [
            "chart \(chart.exists ? String(describing: chart.frame) : "absent")",
            "stroke \(chart.exists ? String(describing: chart.value) : "unknown")",
            "readout \(readout.exists ? readout.label : "absent")",
            "HRV \(hrv.exists ? "\(hrv.frame) \(String(describing: hrv.value))" : "absent")",
            "Recovery \(recovery.exists ? "\(recovery.frame) \(String(describing: recovery.value))" : "absent")",
            "Aligned Nights \(aligned.exists ? String(describing: aligned.frame) : "absent")",
        ].joined(separator: "\n")
    }

    private func launchArea5Trends() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5", Self.traceTrends]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 30))
        app.buttons["tab.trends"].tap()
        XCTAssertTrue(element("trends.plot.1").waitForExistence(timeout: 10))
        XCTAssertTrue(wait(app.buttons["date.label"], "Tue 22 Dec"))
        XCTAssertTrue(app.buttons["trends.window.21"].isSelected)
    }

    func testCyclingSavedPeakWithoutAverageAtAX3() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE"] + Self.ax3
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 30))
        for day in ["Mon 21 Dec", "Sun 20 Dec", "Sat 19 Dec"] {
            app.buttons["date.prev"].tap()
            XCTAssertTrue(wait(app.buttons["date.label"], day))
        }
        let strain = today.row("strain")
        today.reveal(strain)
        strain.tap()
        XCTAssertTrue(element("screen.strainAndWorkouts").waitForExistence(timeout: 15))
        let earlier = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Cycling, Sun 13 Dec, 17:00, 1h'")).firstMatch
        XCTAssertTrue(revealOnDosesPage(in: app, earlier, timeout: 0))
        earlier.tap()
        XCTAssertTrue(element("screen.workout").waitForExistence(timeout: 15))
        XCTAssertTrue(app.staticTexts["Peak 164 bpm"].waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["Sunday 13 December 2026"].exists)
        snapshot("cycling-saved-peak-ax3")
        XCTAssertFalse(app.staticTexts["No heart rate was recorded in this session."].exists)
        XCTAssertTrue(app.staticTexts["No readings on this phone to calculate an average heart rate."].exists)
        let source = app.buttons["Where this came from, Imported from WHOOP"]
        today.reveal(source)
        source.tap()
        XCTAssertTrue(app.staticTexts["No heart rate readings on this phone for this session."].waitForExistence(timeout: 10))
    }

    func testLevelsHeadingClearsBackBothWindowsAndChartAtAX3() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5"] + Self.ax3
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 30))
        app.buttons["tab.journal"].tap()
        let response = app.buttons["doses.bodyResponse"]
        XCTAssertTrue(revealOnDosesPage(in: app, response))
        response.tap()
        let page = element("screen.dosesOverlay")
        XCTAssertTrue(page.waitForExistence(timeout: 15))
        let back = app.buttons["BackButton"]
        let heading = page.descendants(matching: .any).matching(
            NSPredicate(format: "label == 'Levels against measurements'")).firstMatch
        let level = page.descendants(matching: .any).matching(
            NSPredicate(format: "value ENDSWITH 'Estimated daily mean'")).firstMatch
        let measurement = page.descendants(matching: .any).matching(
            NSPredicate(format: "label == 'HRV' AND value ENDSWITH 'days measured'")).firstMatch
        let month = app.buttons["trends.window.30"], quarter = app.buttons["trends.window.90"]
        XCTAssertTrue(heading.waitForExistence(timeout: 10))
        XCTAssertTrue(month.waitForExistence(timeout: 20) && month.isSelected)
        for days in [30, 90, 30] {
            let selected = days == 30 ? month : quarter
            if !selected.isSelected { selected.tap() }
            XCTAssertTrue(poll(within: 20) { selected.isSelected && level.exists && measurement.exists })
            XCTAssertTrue(back.isHittable && month.isHittable && quarter.isHittable)
            XCTAssertFalse(heading.frame.isEmpty)
            XCTAssertTrue(app.windows.firstMatch.frame.contains(heading.frame))
            XCTAssertLessThanOrEqual(back.frame.maxY, heading.frame.minY)
            XCTAssertLessThanOrEqual(heading.frame.maxY, min(month.frame.minY, quarter.frame.minY))
            XCTAssertLessThanOrEqual(month.frame.maxX, quarter.frame.minX)
            XCTAssertLessThanOrEqual(max(month.frame.maxY, quarter.frame.maxY), level.frame.minY)
            XCTAssertLessThanOrEqual(level.frame.maxY, measurement.frame.minY)
            snapshot("levels-ax3-\(days)")
        }
        XCTAssertTrue(revealOnDosesPage(in: app, measurement, timeout: 0))
        back.tap()
        XCTAssertTrue(element("screen.doses").waitForExistence(timeout: 10))
    }

    func testArea5TrendsRetainsSlowAndFastDragDates() {
        launchArea5Trends()
        let plot = element("trends.plot.1"), readout = element("trends.readout")
        let clear = app.buttons["trends.readout.clear"]
        for days in [21, 90] {
            if days == 90 {
                app.buttons["trends.window.90"].tap()
                XCTAssertTrue(poll { self.app.buttons["trends.window.90"].isSelected && plot.exists })
            }
            let day = days == 21 ? "16 Dec" : "25 Nov"
            let expectedHRV = days == 21 ? "HRV 74 ms" : "HRV 70 ms"
            // The date formatter adds the year when today's clock is over 183 days away.
            func matches(_ label: String) -> Bool {
                label.hasPrefix("Wed \(day). \(expectedHRV),") || label.hasPrefix("Wed \(day) 2026. \(expectedHRV),")
            }
            for fast in [false, true] {
                let before = trendsEvidence()
                let top = readout.frame.minY
                let from = plot.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.55))
                let to = plot.coordinate(withNormalizedOffset: CGVector(dx: 0.7, dy: 0.55))
                from.press(forDuration: fast ? 0.01 : 0.05, thenDragTo: to,
                           withVelocity: fast ? .default : .slow, thenHoldForDuration: fast ? 0.05 : 0.1)
                XCTAssertTrue(poll { matches(readout.label) && clear.isHittable },
                              "Expected \(day), \(expectedHRV) after \(fast ? "fast" : "slow") drag\n\(before)\nAfter\n\(trendsEvidence())")
                XCTAssertTrue((plot.value as? String)?.hasPrefix(day) == true, trendsEvidence())
                XCTAssertEqual(readout.frame.minY, top, accuracy: 1, "Horizontal scrub moved the page")
                // Re-read after the chart and the top bar have both updated on release.
                XCTAssertTrue(matches(readout.label), trendsEvidence())
                clear.tap()
                XCTAssertTrue(poll { readout.label == "Trends" && (plot.value as? String)?.hasPrefix("22 Dec") == true })
            }
        }
    }

    func testArea5TrendsScrollsFromRecoveryWithoutPinning() {
        launchArea5Trends()
        let recovery = element("trends.plot.4")
        XCTAssertEqual(recovery.label, "Recovery")
        let window = app.windows.firstMatch
        let start: XCUICoordinate
        if abs(window.frame.width - 402) < 1 {
            let origin = window.coordinate(withNormalizedOffset: .zero)
            start = origin.withOffset(CGVector(dx: 109, dy: 673))
        } else {
            start = recovery.coordinate(withNormalizedOffset: CGVector(dx: 0.29, dy: 0.55))
        }
        XCTAssertTrue(recovery.frame.contains(start.screenPoint), trendsEvidence())
        assertTrendsScroll(from: start, travel: 446)
    }

    func testArea5TrendsScrollsFromHRVWithoutPinning() {
        launchArea5Trends()
        let hrv = element("trends.plot.1")
        XCTAssertEqual(hrv.label, "HRV")
        assertTrendsScroll(from: hrv.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.55)), travel: 200)
    }

    private func assertTrendsScroll(from start: XCUICoordinate, travel: CGFloat) {
        let before = trendsEvidence()
        let chart = element("trends.chart"), row = app.buttons["trends.phaseLock.open"]
        let top = chart.frame.minY, link = row.frame.minY
        let recovery = element("trends.plot.4"), value = recovery.value as? String
        XCTAssertFalse(value?.isEmpty ?? true)
        let end = start.withOffset(CGVector(dx: 0, dy: -travel))
        let path = "\(start.screenPoint) → \(end.screenPoint)"
        start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.2)
        XCTAssertTrue(poll { chart.frame.minY < top - travel / 2 && row.frame.minY < link - travel / 2 },
                      "Drag \(path)\n\(before)\nAfter\n\(trendsEvidence())")
        XCTAssertEqual(recovery.value as? String, value, trendsEvidence())
        XCTAssertEqual(element("trends.readout").label, "Trends", trendsEvidence())
    }

    func testTrendsPlotScrubsHorizontallyAndScrollsVertically() {
        launchSample([Self.traceTrends])
        app.buttons["tab.trends"].tap()
        let plot = element("trends.plot.1")
        XCTAssertTrue(plot.waitForExistence(timeout: 10))
        let initial = plot.value as? String
        XCTAssertFalse(initial?.isEmpty ?? true)
        let readout = element("trends.readout")
        XCTAssertTrue(wait(readout, "Trends"))
        let idle = readout.label
        let start = plot.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.55))
        let end = plot.coordinate(withNormalizedOffset: CGVector(dx: 0.7, dy: 0.55))
        start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.1)
        let clear = app.buttons["trends.readout.clear"]
        XCTAssertTrue(poll { readout.label != idle && clear.isHittable }, trendsEvidence())
        XCTAssertTrue(readout.label.hasPrefix("Sat 14 Nov"), trendsEvidence())
        XCTAssertNotEqual(plot.value as? String, initial)
        clear.tap()
        XCTAssertTrue(poll { readout.label == idle && (plot.value as? String) == initial })
        // A tap pins a day and tapping the same position releases it.
        for pinned in [true, false] {
            plot.coordinate(withNormalizedOffset: CGVector(dx: 0.45, dy: 0.55)).tap()
            XCTAssertTrue(poll { (readout.label != idle) == pinned })
        }

        // Start on a lower plot, not the gutter. Keep the 402 pt phone's 446 pt travel.
        let chart = element("trends.chart")
        let before = chart.frame.minY
        let lower = element("trends.plot.4")
        XCTAssertTrue(lower.waitForExistence(timeout: 5))
        let lowerValue = lower.value as? String
        XCTAssertFalse(lowerValue?.isEmpty ?? true)
        let drag = lower.coordinate(withNormalizedOffset: CGVector(dx: 0.29, dy: 0.55))
        let distance = min(446, lower.frame.midY - 120)
        drag.press(forDuration: 0.05, thenDragTo: drag.withOffset(CGVector(dx: 0, dy: -distance)),
                   withVelocity: .slow, thenHoldForDuration: 0.15)
        XCTAssertTrue(poll { chart.frame.minY < before - distance / 2 }, "Chart started at \(before)\n\(trendsEvidence())")
        XCTAssertEqual(lower.value as? String, lowerValue, "A vertical drag must not select a day")
    }

    func testInstrumentRoutesOpenFromTodayAndTrends() {
        launchSample([Self.traceTrends])
        func tapVisible(_ button: XCUIElement) {
            for _ in 0..<6 where !button.exists { app.swipeUp() }
            XCTAssertTrue(button.waitForExistence(timeout: 10))
            let screenMidY = app.windows.firstMatch.frame.midY
            for _ in 0..<6 where !button.isHittable {
                if button.frame.midY < screenMidY {
                    app.swipeDown()
                } else {
                    app.swipeUp()
                }
            }
            XCTAssertTrue(button.isHittable)
            button.tap()
        }

        tapVisible(app.buttons["today.vital.sleep"])
        XCTAssertTrue(element("screen.nightBreakdown").waitForExistence(timeout: 10))
        if app.buttons["nightBreakdown.back"].exists { app.buttons["nightBreakdown.back"].tap() } else { app.buttons["Back"].tap() }
        tapVisible(today.timeline)
        XCTAssertTrue(element("screen.timeline36h").waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["timeline.whatIf"].exists)
        app.buttons["timeline.scale.1h"].tap()
        XCTAssertTrue(element("screen.rrIntervals").waitForExistence(timeout: 10))
        app.buttons["micro.close"].tap()
        app.buttons["timeline.scale.21d"].tap()
        XCTAssertTrue(element("trends.chart").waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["trends.window.21"].isSelected)
        tapVisible(app.buttons["trends.window.90"])
        XCTAssertTrue(poll { self.app.buttons["trends.window.90"].isSelected })
        func tapTrendRow(_ identifier: String) {
            let row = app.buttons[identifier]
            let before = trendsEvidence()
            let window = app.windows.firstMatch.frame
            let tab = app.buttons["tab.trends"]
            let bottom = tab.exists ? tab.frame.minY : window.maxY - 96
            for _ in 0..<8 {
                if row.exists && row.isHittable && row.frame.minY > 96 && row.frame.maxY < bottom { break }
                if row.exists && row.frame.minY <= 96 { app.swipeDown(velocity: .slow) }
                else { app.swipeUp(velocity: .slow) }
            }
            XCTAssertTrue(row.isHittable, "\(identifier)\n\(before)\nAfter scrolling\n\(trendsEvidence())")
            XCTAssertGreaterThan(row.frame.width, window.width * 0.7)
            row.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        }
        tapTrendRow("trends.phaseLock.open")
        XCTAssertTrue(element("screen.alignedNights").waitForExistence(timeout: 10))
        XCTAssertTrue(poll { self.app.buttons["alignedNights.window.90"].isSelected })
        if app.buttons["alignedNights.close"].exists { app.buttons["alignedNights.close"].tap() }
        else if app.buttons["Back"].exists { app.buttons["Back"].tap() }
        else { app.navigationBars.buttons.firstMatch.tap() }
        XCTAssertTrue(poll { !self.element("screen.alignedNights").exists }, "Back from Aligned Nights did not pop")
        XCTAssertTrue(element("screen.trends").waitForExistence(timeout: 10), "Back from Aligned Nights did not return to Trends")
        XCTAssertTrue(poll { self.app.buttons["trends.window.90"].isSelected })
        tapTrendRow("trends.regime.open")
        XCTAssertTrue(element("screen.regimeShift").waitForExistence(timeout: 10))
    }

    func testAScheduleIsMadeChangedAndRemovedInTheRealStoreAndNeverFromSampleData() throws {
        let token = UUID().uuidString
        app.launchArguments = [Self.coldStartArgument, token, "-GOOSE_UITEST_NOW_EPOCH", Self.duePast2130]
        app.launch()
        XCTAssertTrue(element("screen.setup").waitForExistence(timeout: 30), "a cold launch did not land on Setup")

        // Sample data first: a schedule made there comes due there and writes no row to the live journal.
        let trySample = app.buttons["setup.trySample"]
        app.revealSetupTarget(trySample)
        trySample.tap()
        XCTAssertTrue(wait(app.buttons["date.label"], "Fri 20 Nov"), "sample data did not open on the sample day")
        XCTAssertTrue(today.dueCard.waitForExistence(timeout: 15))
        let sampleDue = today.dosesDue
        openJournalScheduleList()
        let scheduleRowsQuery = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'schedule.row.'"))
        let beforeSampleIds = Set(scheduleRowsQuery.allElementsBoundByIndex.map(\.identifier))
        let closeBefore = app.buttons["schedule.list.close"]
        XCTAssertTrue(closeBefore.waitForExistence(timeout: 5), "schedule.list.close missing")
        closeBefore.tap()
        app.buttons["tab.today"].tap()
        XCTAssertTrue(today.dueCard.waitForExistence(timeout: 15))
        let save = app.buttons["schedule.save"]
        newJournalSchedule()
        XCTAssertTrue(element("screen.schedule").exists)
        XCTAssertGreaterThanOrEqual(save.frame.height, 49.5)
        XCTAssertTrue(save.isEnabled, "a new schedule cannot be saved as it opens")
        snapshot("r301-08-schedule-new")
        let editor = element("screen.schedule")
        let error = element("schedule.error")
        let saving = app.buttons.matching(identifier: "schedule.save").matching(NSPredicate(
            format: "enabled == NO AND value IN {'Checking program', 'Saving program', 'Closing editor'}"
        )).firstMatch
        save.tap()
        // A Sample write can queue behind scoring. Give only that disabled, in-flight
        // submission time to finish. A refusal ends the observation immediately.
        let normalDeadline = Date().addingTimeInterval(10)
        let settled = poll(within: 30) {
            if error.exists || (!editor.exists && !save.exists) { return true }
            return Date() >= normalDeadline && !saving.exists
        }
        guard settled, !error.exists, !editor.exists, !save.exists else {
            snapshot("schedule-sample-save-failure")
            let state = save.exists ? "Save enabled \(save.isEnabled), progress \(save.value as? String ?? "none")" : "Save absent"
            XCTFail("The Sample editor did not close. \(error.exists ? error.label : state)")
            return
        }
        app.buttons["tab.today"].tap()
        XCTAssertTrue(today.dueCard.waitForExistence(timeout: 15))
        app.buttons["tab.journal"].tap()
        assertJournalSuppressesPresentScheduleOnPastDay()
        app.buttons["tab.today"].tap()
        let stillDue = today.dueCard.buttons["No, still due"]
        if stillDue.waitForExistence(timeout: 5) && stillDue.isHittable {
            stillDue.tap()
        }
        XCTAssertTrue(poll { self.today.dosesDue >= sampleDue + 1 }, "the sample schedule is not due on Today: \(today.dosesDue) after \(sampleDue)")
        openJournalScheduleList()
        XCTAssertTrue(scheduleRowsQuery.firstMatch.waitForExistence(timeout: 10))
        let afterSampleIds = Set(scheduleRowsQuery.allElementsBoundByIndex.map(\.identifier))
        let newSampleIds = afterSampleIds.subtracting(beforeSampleIds)
        XCTAssertEqual(newSampleIds.count, 1, "expected exactly 1 newly created schedule row; before=\(beforeSampleIds) after=\(afterSampleIds)")
        let sampleScheduleId = try XCTUnwrap(newSampleIds.first)
        let sampleSchedule = app.buttons[sampleScheduleId]
        XCTAssertTrue(sampleSchedule.waitForExistence(timeout: 10), "edited row \(sampleScheduleId) missing; rows=\(scheduleRowsQuery.allElementsBoundByIndex.map { "\($0.identifier):\($0.label)" })")
        sampleSchedule.tap()
        editScheduleAmount("230")
        XCTAssertTrue(poll { !save.exists })
        if !sampleSchedule.waitForExistence(timeout: 2) {
            openJournalScheduleList()
        }
        XCTAssertTrue(sampleSchedule.waitForExistence(timeout: 10), "edited row \(sampleScheduleId) missing after save; rows=\(scheduleRowsQuery.allElementsBoundByIndex.map { "\($0.identifier):\($0.label)" })")
        XCTAssertTrue(sampleSchedule.label.contains("230 mg"), sampleSchedule.label)
        let closeSample = app.buttons["schedule.list.close"]
        XCTAssertTrue(closeSample.waitForExistence(timeout: 5), "schedule.list.close missing")
        closeSample.tap()
        app.buttons["tab.today"].tap()
        XCTAssertEqual(try scheduleRows(token), 0, "sample data wrote a schedule to the live journal")
        app.leaveSample()
        XCTAssertTrue(element("screen.setup").waitForExistence(timeout: 15))

        // Sample data off: Skip opens an empty Today on the live stores.
        XCTAssertEqual(app.setupConsent.value as? String, "0", "Sample must not accept live terms")
        app.acceptSetupAndSkip()
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 30), "Today did not open on live data")
        XCTAssertTrue(wait(app.buttons["date.label"], "Fri 20 Nov"), "live Today opened on the wrong day")
        assertNothingIsDue("an empty journal")
        XCTAssertFalse(app.sampleMark.exists, "Skip landed in sample data")
        XCTAssertEqual(try scheduleRows(token), 0, "the sample schedule followed into live data")

        // Create through Journal, then read the same schedule on Today.
        newJournalSchedule()
        XCTAssertTrue(save.waitForExistence(timeout: 10))
        save.tap()
        XCTAssertTrue(poll { !save.exists }, "the schedule was not saved")
        XCTAssertEqual(try scheduleRows(token), 1, "the first live schedule did not persist")
        let id = try XCTUnwrap(stringScalar(token, "SELECT id FROM pk_dose_schedules WHERE active = 1 LIMIT 1"))
        app.buttons["tab.today"].tap()
        scrollTodayToTop()
        XCTAssertTrue(wait(app.buttons["date.label"], "Fri 20 Nov"), "saving the schedule changed the selected day")
        XCTAssertFalse(app.sampleMark.exists)
        XCTAssertTrue(today.dueCard.waitForExistence(timeout: 15), "the first live schedule is active but Today has no due card")
        app.buttons["tab.journal"].tap()
        assertJournalSuppressesPresentScheduleOnPastDay()
        app.buttons["tab.today"].tap()
        scrollTodayToTop()
        let take = today.take
        XCTAssertTrue(take.waitForExistence(timeout: 15), "the new schedule is not due on Today")
        XCTAssertEqual(try scheduleRows(token), 1)
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM pk_dose_schedules WHERE id = '\(id)' AND active = 1"), 1)
        snapshot("r301-09-schedule-due")

        // A relaunch on the same stores finds it, still due.
        app.terminate()
        app.launch()
        XCTAssertTrue(take.waitForExistence(timeout: 30), "the schedule did not survive a relaunch")

        // Edit the dose through Journal and inspect the same row on Today.
        openJournalScheduleList()
        let scheduled = app.buttons["schedule.row.\(id)"]
        XCTAssertTrue(scheduled.waitForExistence(timeout: 10))
        scheduled.tap()
        XCTAssertTrue(save.waitForExistence(timeout: 10))
        XCTAssertEqual(element("screen.schedule").exists, true)
        editScheduleAmount("250")
        XCTAssertTrue(poll { !save.exists }, "the edit was not saved")
        XCTAssertTrue(poll { try self.scalar(token, "SELECT CAST(dose_amount AS INTEGER) FROM pk_schedule_steps WHERE schedule_id = '\(id)'") == 250 })
        XCTAssertEqual(try scheduleRows(token), 1, "the edit made a second schedule")
        let closeAfterEdit = app.buttons["schedule.list.close"]
        if closeAfterEdit.waitForExistence(timeout: 1) { closeAfterEdit.tap() }
        app.buttons["tab.today"].tap()
        assertTodayLoaded(on: "Fri 20 Nov")
        XCTAssertTrue(today.dueCard.waitForExistence(timeout: 15) && take.waitForExistence(timeout: 15) && take.label.contains("250"),
                      "Today does not show the edited 250 mg due dose: \(take.exists ? take.label : "missing")")
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM dose_logs"), 0,
                       "unexpected logged dose before untaken delete check")

        let noticeUndo = app.buttons["Undo, Deleted the Caffeine program"]
        let listUndo = app.buttons.matching(
            NSPredicate(format: "identifier BEGINSWITH 'undo.' AND label == 'Undo Deleted the Caffeine · Daily stack program'")
        ).firstMatch
        func tapProgramUndo(_ context: String, file: StaticString = #filePath, line: UInt = #line) {
            if noticeUndo.waitForExistence(timeout: 2) && noticeUndo.isHittable {
                noticeUndo.tap()
                return
            }
            if noticeUndo.exists {
                _ = poll(within: 6) { !noticeUndo.exists }
            }
            XCTAssertTrue(revealOnDosesPage(in: app, listUndo, timeout: 15),
                          "\(context): program-specific Undo row missing on Doses", file: file, line: line)
            listUndo.tap()
        }

        // Untaken immediate delete: removes the due card on Today while zero doses were taken, and Undo restores it.
        openJournalScheduleList()
        XCTAssertTrue(scheduled.waitForExistence(timeout: 10))
        XCTAssertTrue(poll { scheduled.label.contains("250 mg") }, "Journal does not show the edited dose: \(scheduled.label)")
        scheduled.tap()
        XCTAssertTrue(app.buttons["schedule.delete"].waitForExistence(timeout: 10))
        app.buttons["schedule.delete"].tap()
        XCTAssertTrue(poll { !save.exists }, "the delete did not close the sheet")
        XCTAssertFalse(app.buttons["schedule.delete.keep"].exists || app.buttons["schedule.delete.confirm"].exists,
                       "immediate program deletion presented obsolete confirmation controls")
        XCTAssertTrue(poll { try self.scheduleRows(token) == 0 }, "the schedule is still in the store")
        XCTAssertTrue(poll { noticeUndo.exists || listUndo.exists },
                      "deleting the untaken program offered no program-specific Undo")
        let closeUntaken = app.buttons["schedule.list.close"]
        if closeUntaken.waitForExistence(timeout: 1) { closeUntaken.tap() }
        app.buttons["tab.today"].tap()
        assertTodayLoaded(on: "Fri 20 Nov")
        XCTAssertTrue(poll { !take.exists }, "untaken deleted schedule still offers Take on Today")
        assertNothingIsDue("the deleted untaken schedule", takenFragment: "0 taken")
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM dose_logs"), 0,
                       "untaken due-to-absent check must have zero logged doses")
        app.buttons["tab.journal"].tap()
        tapProgramUndo("restoring the untaken deleted schedule")
        XCTAssertTrue(poll { try self.scheduleRows(token) == 1 }, "Undo did not restore the untaken schedule")
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM pk_dose_schedules WHERE id = '\(id)' AND active = 1"), 1)
        XCTAssertEqual(try scalar(token, "SELECT CAST(dose_amount AS INTEGER) FROM pk_schedule_steps WHERE schedule_id = '\(id)'"), 250)
        app.buttons["tab.today"].tap()
        assertTodayLoaded(on: "Fri 20 Nov")
        let card = today.dueCard
        let restored = card.waitForExistence(timeout: 15) && take.waitForExistence(timeout: 15) && take.label == "Take 250 mg"
        if !restored {
            snapshot("schedule-undo-today-failure")
            let doses = today.doses, dial = today.dial
            XCTFail("""
                Undo did not restore the 250 mg due card on Today. \
                Row \(doses.exists ? doses.label : "absent"), dial \(dial.exists ? dial.frame : .zero), \
                card \(card.exists ? card.frame : .zero), Take \(take.exists ? take.label : "absent"), Sample \(app.sampleMark.exists).
                """)
            return
        }
        XCTAssertFalse(app.sampleMark.exists)
        XCTAssertEqual(today.dosesDue, 1)
        XCTAssertLessThanOrEqual(card.frame.maxY, today.dial.frame.minY, "The restored card must precede the dial")
        XCTAssertTrue(take.isEnabled && take.isHittable, "The restored dose must be actionable without scrolling")
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM dose_logs"), 0, "Undo itself logged a dose")

        // Log a dose from the restored schedule; its ID and payload survive immediate delete, Undo, second delete, and relaunch.
        take.tap()
        XCTAssertTrue(today.undo.waitForExistence(timeout: 6), "Take left no Undo notice")
        XCTAssertTrue(poll { !self.today.dueCard.exists }, "taken schedule dose remained due on Today")
        XCTAssertTrue(poll { try self.scalar(token, "SELECT count(*) FROM dose_logs") == 1 },
                      "Take did not persist a logged dose to dose_logs")
        let loggedDoseId = try XCTUnwrap(stringScalar(token, "SELECT id FROM dose_logs LIMIT 1"))
        let loggedDosePayload = try XCTUnwrap(stringScalar(token, "SELECT payload FROM dose_logs WHERE id = '\(loggedDoseId)'"))
        XCTAssertEqual(try scalar(token, "SELECT CAST(dose_amount AS INTEGER) FROM dose_logs WHERE id = '\(loggedDoseId)'"), 250,
                       "logged dose did not carry the edited 250 mg amount")
        XCTAssertTrue(loggedDosePayload.contains("\"compoundId\":\"caffeine\""),
                      "logged dose payload did not identify caffeine: \(loggedDosePayload)")

        openJournalScheduleList()
        XCTAssertTrue(scheduled.waitForExistence(timeout: 10))
        XCTAssertTrue(poll { scheduled.label.contains("250 mg") }, "Journal does not show the edited dose: \(scheduled.label)")
        scheduled.tap()
        XCTAssertTrue(app.buttons["schedule.delete"].waitForExistence(timeout: 10))
        app.buttons["schedule.delete"].tap()
        XCTAssertTrue(poll { !save.exists }, "the delete did not close the sheet")
        XCTAssertTrue(poll { try self.scheduleRows(token) == 0 }, "the schedule is still in the store")
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM dose_logs"), 1,
                       "deleting the program removed its logged dose")
        XCTAssertEqual(try stringScalar(token, "SELECT payload FROM dose_logs WHERE id = '\(loggedDoseId)'"), loggedDosePayload,
                       "deleting the program altered its logged dose payload")
        XCTAssertTrue(poll { noticeUndo.exists || listUndo.exists },
                      "deleting the program with a logged dose offered no program-specific Undo")

        tapProgramUndo("restoring the deleted program with a logged dose")
        XCTAssertTrue(poll { try self.scheduleRows(token) == 1 }, "Undo did not restore the deleted program")
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM pk_dose_schedules WHERE id = '\(id)' AND active = 1"), 1,
                       "Undo did not restore original active schedule id \(id)")
        XCTAssertEqual(try scalar(token, "SELECT CAST(dose_amount AS INTEGER) FROM pk_schedule_steps WHERE schedule_id = '\(id)'"), 250,
                       "Undo did not restore the edited 250 mg step")
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM dose_logs"), 1,
                       "Undo of program deletion duplicated or removed the logged dose")
        XCTAssertEqual(try stringScalar(token, "SELECT payload FROM dose_logs WHERE id = '\(loggedDoseId)'"), loggedDosePayload,
                       "Undo of program deletion altered the logged dose payload")

        openJournalScheduleList()
        XCTAssertTrue(scheduled.waitForExistence(timeout: 10), "Undo did not restore Journal schedule row \(id)")
        XCTAssertTrue(poll { scheduled.label.contains("250 mg") },
                      "restored Journal schedule row lost edited 250 mg: \(scheduled.label)")
        scheduled.tap()
        XCTAssertTrue(app.buttons["schedule.delete"].waitForExistence(timeout: 10))
        app.buttons["schedule.delete"].tap()
        XCTAssertTrue(poll { !save.exists }, "the second delete did not close the sheet")
        XCTAssertTrue(poll { try self.scheduleRows(token) == 0 }, "the schedule remained in the store after second delete")
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM dose_logs"), 1,
                       "second program delete removed the logged dose")
        XCTAssertEqual(try stringScalar(token, "SELECT payload FROM dose_logs WHERE id = '\(loggedDoseId)'"), loggedDosePayload,
                       "second program delete altered the logged dose payload")
        let closeLive = app.buttons["schedule.list.close"]
        if closeLive.waitForExistence(timeout: 1) {
            closeLive.tap()
        }
        app.buttons["tab.today"].tap()
        assertTodayLoaded(on: "Fri 20 Nov")
        XCTAssertTrue(poll { !take.exists })
        assertNothingIsDue("the deleted schedule", takenFragment: "1 taken")
        app.terminate()
        app.launch()
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 30))
        assertNothingIsDue("the deleted schedule after a relaunch", takenFragment: "1 taken")
        XCTAssertEqual(try scheduleRows(token), 0, "deleted schedule reappeared after relaunch")
        XCTAssertEqual(try scalar(token, "SELECT count(*) FROM dose_logs"), 1,
                       "logged dose did not survive relaunch after program deletion")
        XCTAssertEqual(try stringScalar(token, "SELECT payload FROM dose_logs WHERE id = '\(loggedDoseId)'"), loggedDosePayload,
                       "logged dose payload changed across relaunch")
    }

    // MARK: 4. 36h Timeline Screen Bottom Scale Bar

    func testTimelineBottomScaleBarIsPositionedAndHittable() throws {
        launchSample()
        let timeline = today.timeline
        XCTAssertTrue(timeline.waitForExistence(timeout: 10))
        for _ in 0..<5 where !timeline.isHittable { app.swipeUp() }
        XCTAssertTrue(timeline.isHittable)
        timeline.tap()
        XCTAssertTrue(element("screen.timeline36h").waitForExistence(timeout: 10))
        let bar = element("timeline.cutoffDrawer.open")
        XCTAssertTrue(bar.waitForExistence(timeout: 5))
        XCTAssertGreaterThan(bar.frame.minY, app.windows.firstMatch.frame.height * 0.8)
    }

    // MARK: 5. AX3 on a compact screen

    func testQuickLogFooterGrowsAndStaysReachableAtAX3OnACompactScreen() {
        // Patient B opens the same journal, clock and long compound name on both launches.
        func measure(_ category: [String]) -> (sentence: CGFloat, footer: CGFloat) {
            app.launchArguments = ["-GOOSE_PATIENT_SEED", "B"] + category
            app.launchEnvironment["TZ"] = "America/Denver"
            app.launch()
            defer { app.terminate() }
            let journal = app.buttons["tab.journal"]
            XCTAssertTrue(journal.waitForExistence(timeout: 30))
            journal.tap()
            XCTAssertTrue(element("screen.doses").waitForExistence(timeout: 10))
            openCapture()
            let footer = captureSheet.descendants(matching: .any).matching(identifier: "quickLog.footer").firstMatch
            let log = footer.buttons["quickLog.commit"]
            XCTAssertTrue(log.waitForExistence(timeout: 10))
            XCTAssertFalse(log.isEnabled)
            let usual = captureSheet.buttons["quickLog.usual.seed-b-mag-1"]
            XCTAssertTrue(usual.waitForExistence(timeout: 10))
            usual.tap()

            let screen = app.windows.firstMatch.frame
            XCTAssertEqual(screen.size, CGSize(width: 375, height: 667))
            let sentence = footer.descendants(matching: .any).matching(
                NSPredicate(format: "label CONTAINS %@", "2 g Magnesium L-Threonate")
            ).firstMatch
            XCTAssertTrue(sentence.waitForExistence(timeout: 5))
            let add = footer.buttons["Add to stack"]
            XCTAssertTrue(poll { log.exists && log.isEnabled && log.isHittable && add.exists && add.isHittable })
            XCTAssertEqual(log.label, "Log 2 g")
            let frames = [sentence.frame, log.frame, add.frame]
            assertInside(frames + [footer.frame], screen, "Quick Log footer")
            assertVisible(footer.frame, between: screen.minY, and: screen.maxY, "Quick Log footer")
            XCTAssertLessThanOrEqual(sentence.frame.maxY, min(log.frame.minY, add.frame.minY))
            assertApart(frames, "Quick Log footer")
            for frame in frames {
                assertVisible(frame, between: footer.frame.minY, and: footer.frame.maxY, "Quick Log footer")
            }
            for button in [log, add] {
                XCTAssertGreaterThanOrEqual(button.frame.height, 44)
                XCTAssertGreaterThanOrEqual(button.frame.width, 44)
            }
            return (sentence.frame.height, footer.frame.height)
        }

        let baseline = measure(["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryL"])
        let large = measure(Self.ax3)
        XCTAssertGreaterThan(large.sentence, baseline.sentence)
        XCTAssertGreaterThan(large.footer, baseline.footer)
    }

    func testTodayAndCaptureFitAtAX3OnACompactScreen() throws {
        launchSample(Self.ax3)
        let screen = app.windows.firstMatch.frame
        XCTAssertEqual(screen.size, CGSize(width: 375, height: 667))
        assertTodayAndCaptureFit(screen)
    }

    func testTodayAndCaptureFitAtAX3On402By874() throws {
        launchSample(Self.ax3)
        let screen = app.windows.firstMatch.frame
        XCTAssertEqual(screen.size, CGSize(width: 402, height: 874))
        assertTodayAndCaptureFit(screen)
    }

    private func assertTodayAndCaptureFit(_ screen: CGRect) {
        let note = XCTAttachment(string: "screen \(Int(screen.width)) x \(Int(screen.height))")
        note.name = "r301-fit-screen"
        note.lifetime = .keepAlways
        add(note)

        // Top to bottom: the card of what is due, the dial with the goose in it, then the four rows. Nothing runs into the next or leaves
        // the screen, at the largest text the app takes.
        let top = max(today.title.frame.maxY, today.strap.frame.maxY)
        let bottom = app.buttons["capture.bar"].frame.minY
        let card = today.dueCard, dial = today.dial, twin = today.goose
        XCTAssertTrue(card.exists)
        assertInside([card.frame, today.take.frame], screen, "the due card")
        XCTAssertGreaterThanOrEqual(today.take.frame.height, 44, "\(today.take.frame)")
        for _ in 0..<5 where !today.take.isHittable || today.take.frame.maxY > bottom { scrollToday(by: 160) }
        assertVisible(today.take.frame, between: top, and: bottom)
        snapshot("r301-12-today-largest-type")

        for _ in 0..<6 where !dial.exists || !twin.isHittable { scrollToday(by: 200) }
        if card.exists { XCTAssertLessThanOrEqual(card.frame.maxY, dial.frame.minY + 1, "the card runs into the dial") }
        assertInside([dial.frame, twin.frame], screen, "the dial")
        XCTAssertGreaterThanOrEqual(twin.frame.width, 90)
        snapshot("r301-12b-dial-ax3")

        let last = today.row("caffeineAtBed")
        for _ in 0..<8 where !last.exists || last.frame.maxY > bottom { scrollToday(by: 200) }
        let rows = GooseTodayPage.rows.map(today.row).filter(\.exists).map(\.frame)
        XCTAssertGreaterThanOrEqual(rows.count, 2)
        assertInside(rows, screen, "rows")
        assertApart(rows, "rows")
        for frame in rows { XCTAssertGreaterThanOrEqual(frame.height, 44, "\(frame)") }
        snapshot("r301-12a-vitals-ax3")

        // The capture sheet: the fixed zones, the scrolling one and Log stack without touching, all on screen.
        openCapture()
        let log = app.buttons["quickLog.commit"]
        XCTAssertTrue(log.waitForExistence(timeout: 10))
        pickCompound("Caffeine", unit: "MG")
        let amountField = app.textFields["quickLog.amount"]
        XCTAssertTrue(amountField.waitForExistence(timeout: 5))
        focusAmount()
        amountField.typeText("100")
        if app.buttons["entry.keyboardDone"].waitForExistence(timeout: 2) { app.buttons["entry.keyboardDone"].tap() }
        func zones() -> [CGRect] {
            let header = element("capture.header").exists ? element("capture.header").frame : captureSheet.buttons["sheet.close"].frame
            let scroll = app.scrollViews["sheet.scroll"]
            let body = scroll.exists ? scroll.frame : element("capture.zone2").frame
            return [header, body, log.frame]
        }
        func assertStacked(_ context: String) {
            let stack = zones()
            for (above, below) in zip(stack, stack.dropFirst()) {
                XCTAssertLessThanOrEqual(above.maxY, below.minY + 1, "\(context): \(above) runs into \(below)")
            }
            assertInside(stack, screen, context)
            let keyboard = app.keyboards.element
            let bottom = keyboard.exists ? keyboard.frame.minY : screen.maxY
            for frame in stack { assertVisible(frame, between: screen.minY, and: bottom, context) }
        }
        assertStacked("capture sheet")
        XCTAssertGreaterThanOrEqual(log.frame.height, 51.5)
        assertInside([app.textFields["quickLog.amount"].frame, element("quickLog.preview").frame, app.buttons["Close"].frame], screen, "zone 1")
        XCTAssertGreaterThan(app.scrollViews["sheet.scroll"].frame.height, 100, "the scrolling zone has no room")
        let compare = app.buttons["quickLog.compare"], fine = app.buttons["Fine 0.25×"]
        assertInside([compare.frame, fine.frame], screen, "ruler controls")
        XCTAssertGreaterThanOrEqual(fine.frame.minY, compare.frame.maxY - 1, "the large ruler controls need separate rows")
        snapshot("r301-13-capture-largest-type")
        focusAmount()
        XCTAssertTrue(app.keyboards.element.waitForExistence(timeout: 5))
        XCTAssertTrue(poll { log.frame.maxY <= self.app.keyboards.element.frame.minY + 1 }, "Log is under the keyboard")
        assertStacked("capture sheet with the keyboard")
        XCTAssertTrue(log.isHittable)
        snapshot("r301-14-capture-largest-type-keyboard")
        app.buttons["entry.keyboardDone"].tap()
        app.buttons["Close"].tap()
        discardDose()
        XCTAssertTrue(poll { !log.exists })
    }

    private var captureSheet: XCUIElement { element("screen.quickLog") }

    private func focusAmount() {
        let figure = element("quickLog.figure")
        XCTAssertTrue(figure.waitForExistence(timeout: 5), "Mounted amount figure")
        let edit = figure.buttons.matching(NSPredicate(format: "NOT (label BEGINSWITH 'Unit,')")).firstMatch
        XCTAssertTrue(edit.waitForExistence(timeout: 5), "Amount edit button")
        edit.tap()
        XCTAssertTrue(app.buttons["entry.keyboardDone"].waitForExistence(timeout: 5), "Amount input accessory")
    }

    private func pickCompound(_ name: String, unit: String) {
        XCTAssertTrue(captureSheet.waitForExistence(timeout: 10), "Log sheet before choosing \(name)")
        let all = captureSheet.buttons["quickLog.compound"]
        XCTAssertTrue(all.waitForExistence(timeout: 5), "Compound picker before \(name)")
        all.tap()
        let row = captureSheet.buttons.matching(NSPredicate(format: "label CONTAINS[c] %@", name)).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 5), "All compounds row for \(name)")
        row.tap()
        let units = captureSheet.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Unit,'")).firstMatch
        XCTAssertTrue(units.waitForExistence(timeout: 5), "Unit for \(name)")
        units.tap()
        let choice = app.buttons["goose.menu.\(unit)"]
        XCTAssertTrue(choice.waitForExistence(timeout: 5), "\(name) unit \(unit)")
        choice.tap()
        let route = captureSheet.buttons["quickLog.route"]
        XCTAssertTrue(route.waitForExistence(timeout: 5), "Route for \(name)")
        route.tap()
        let oral = captureSheet.buttons["quickLog.route.ORAL"]
        XCTAssertTrue(oral.waitForExistence(timeout: 5), "Oral route for \(name)")
        oral.tap()
        XCTAssertTrue(captureSheet.buttons["quickLog.commit"].waitForExistence(timeout: 5), "Back from \(name) route")
    }

    private func discardDose() {
        let discard = app.buttons["Discard dose"]
        XCTAssertTrue(discard.waitForExistence(timeout: 5), "Closing an edited dose must ask first")
        discard.tap()
    }

    // MARK: Helpers

    private func assertInside(_ frames: [CGRect], _ screen: CGRect, _ what: String, file: StaticString = #filePath, line: UInt = #line) {
        for frame in frames {
            XCTAssertFalse(frame.isEmpty, "\(what): an element has no frame", file: file, line: line)
            XCTAssertGreaterThanOrEqual(frame.minX, screen.minX - 0.5, "\(what): \(frame) leaves the screen", file: file, line: line)
            XCTAssertLessThanOrEqual(frame.maxX, screen.maxX + 0.5, "\(what): \(frame) leaves the screen", file: file, line: line)
        }
    }

    private func assertApart(_ frames: [CGRect], _ what: String, file: StaticString = #filePath, line: UInt = #line) {
        for (i, a) in frames.enumerated() {
            for b in frames.dropFirst(i + 1) {
                XCTAssertFalse(a.insetBy(dx: 0.5, dy: 0.5).intersects(b.insetBy(dx: 0.5, dy: 0.5)), "\(what): \(a) overlaps \(b)", file: file, line: line)
            }
        }
    }

    private func assertVisible(_ frame: CGRect, between top: CGFloat, and bottom: CGFloat, _ context: String = "Today",
                               file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertGreaterThanOrEqual(frame.minY, top - 1, "\(context): \(frame) starts above \(top)", file: file, line: line)
        XCTAssertLessThanOrEqual(frame.maxY, bottom + 1, "\(context): \(frame) ends below \(bottom)", file: file, line: line)
    }

    private func scrollToday(by points: CGFloat) {
        let window = app.windows.firstMatch
        let start = window.coordinate(withNormalizedOffset: CGVector(dx: 0.08, dy: points > 0 ? 0.72 : 0.24))
        let travel = min(max(points, -325), 325)
        start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: -travel)),
                    withVelocity: .slow, thenHoldForDuration: 0.15)
    }

    /// Scrolls `TodayScreen` (`GoosePage` `LazyVStack`) back to the top so `header.day` and `parts[0]` (`today.dueCard`) are materialized.
    private func scrollTodayToTop() {
        let date = app.buttons["date.label"].firstMatch
        let title = today.title
        for _ in 0..<8 {
            if date.exists {
                let belowTitle = !title.exists || date.frame.minY >= title.frame.maxY - 2
                if belowTitle && date.isHittable { return }
            }
            scrollToday(by: -320)
        }
    }

    /// Opens the capture sheet once the bar has its day's data.
    private func openCapture(file: StaticString = #filePath, line: UInt = #line) {
        let bar = app.buttons["capture.bar"]
        XCTAssertTrue(poll(within: 20) { bar.exists && bar.isEnabled && bar.isHittable }, "the capture bar is not ready", file: file, line: line)
        bar.tap()
    }

    /// Waits until Today is visible on `expectedDay` with its Recovery figure loaded, so absence checks never pass on an unloaded page.
    private func assertTodayLoaded(on expectedDay: String = "Fri 20 Nov",
                                   file: StaticString = #filePath, line: UInt = #line) {
        scrollTodayToTop()
        XCTAssertTrue(today.title.waitForExistence(timeout: 15),
                      "Today header did not appear", file: file, line: line)
        XCTAssertTrue(wait(app.buttons["date.label"], expectedDay),
                      "Today did not settle on \(expectedDay): \(app.buttons["date.label"].exists ? app.buttons["date.label"].label : "missing")",
                      file: file, line: line)
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 30),
                      "Today recovery figure did not finish loading on \(expectedDay)", file: file, line: line)
        scrollTodayToTop()
    }

    /// No due card, and the Doses row says that nothing is scheduled, once Today has loaded on `expectedDay`.
    private func assertNothingIsDue(_ what: String, on expectedDay: String = "Fri 20 Nov",
                                    takenFragment: String? = nil,
                                    file: StaticString = #filePath, line: UInt = #line) {
        assertTodayLoaded(on: expectedDay, file: file, line: line)
        XCTAssertFalse(today.dueCard.exists, "\(what): something is due", file: file, line: line)
        today.reveal(today.doses)
        XCTAssertTrue(today.doses.label.contains("no schedule"), "\(what): \(today.doses.label)", file: file, line: line)
        if let takenFragment {
            XCTAssertTrue(today.doses.label.contains(takenFragment), "\(what): \(today.doses.label)", file: file, line: line)
        }
        scrollTodayToTop()
    }

    private func editScheduleAmount(_ value: String) {
        let field = app.textFields["schedule.amount"]
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.coordinate(withNormalizedOffset: CGVector(dx: 0.98, dy: 0.5)).tap()
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 8) + value)
        app.buttons["entry.keyboardDone"].tap()
        XCTAssertEqual(field.value as? String, value)
        app.buttons["schedule.save"].tap()
    }

    private func assertJournalSuppressesPresentScheduleOnPastDay() {
        scrollDosesPageToTop(in: app)
        let dosesSeg = app.buttons["journal.segment.doses"]
        if dosesSeg.waitForExistence(timeout: 5) && !dosesSeg.isSelected { dosesSeg.tap() }
        scrollDosesPageToTop(in: app)
        app.buttons["date.prev"].tap()
        XCTAssertTrue(poll { (app.buttons["capture.bar"].value as? String)?.hasPrefix("On ") == true })
        XCTAssertTrue(poll(within: 15) {
            self.element("screen.doses").exists
                || self.element("doses.river").firstMatch.exists
                || self.element("doses.onBoard").exists
        })
        XCTAssertFalse(today.dueCard.exists)
        XCTAssertFalse(today.take.exists && today.take.isHittable)
        XCTAssertEqual(app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'doses.comingUp.'")).count, 0)
        let manage = app.buttons["doses.manageSchedules"]
        if revealOnDosesPage(in: app, manage, timeout: 10) {
            XCTAssertFalse(manage.label.localizedCaseInsensitiveContains("due"),
                           "past-day Schedule row still claims a present due dose: \(manage.label)")
        }
        scrollDosesPageToTop(in: app)
        app.buttons["date.today"].tap()
        XCTAssertTrue(waitForCaptureTarget(in: app, value: "Today"))
    }

    private func openJournalScheduleList(file: StaticString = #filePath, line: UInt = #line) {
        app.buttons["tab.journal"].tap()
        let segment = app.buttons["journal.segment.doses"]
        if !(segment.exists && segment.isHittable) { scrollDosesPageToTop(in: app) }
        if segment.waitForExistence(timeout: 5) && !segment.isSelected { segment.tap() }
        let bar = app.buttons["capture.bar"]
        XCTAssertTrue(bar.waitForExistence(timeout: 10), file: file, line: line)
        let manage = app.buttons["doses.manageSchedules"]
        let revealed = revealOnDosesPage(in: app, manage, timeout: 20)
        XCTAssertTrue(revealed,
                      "Schedules outside Journal's visible scroll area: \(manage.exists ? "\(manage.frame)" : "unmounted")",
                      file: file, line: line)
        let top = app.windows.firstMatch.frame.minY + 108
        let bottom = bar.frame.minY
        let manageVisible = manage.exists && manage.isHittable && manage.frame.minY >= top - 16 && manage.frame.maxY <= bottom
        XCTAssertTrue(manageVisible,
                      "Schedules outside Journal's visible scroll area: \(manage.exists ? "\(manage.frame)" : "unmounted")",
                      file: file, line: line)
        guard revealed && manageVisible else { return }
        manage.tap()
        let sheet = element("screen.schedule")
        if !sheet.waitForExistence(timeout: 10) {
            snapshot("journal-schedule-opener")
            XCTFail("The Schedules row did not present the editor", file: file, line: line)
        }
        let managePrograms = app.buttons["schedule.saveDraft"]
        if managePrograms.waitForExistence(timeout: 2) && managePrograms.label == "Manage programs" {
            managePrograms.tap()
        }
    }

    private func newJournalSchedule(file: StaticString = #filePath, line: UInt = #line) {
        openJournalScheduleList(file: file, line: line)
        let new = app.buttons["schedule.new"], next = app.buttons["schedule.next"], save = app.buttons["schedule.save"]
        let moreOptions = app.buttons["schedule.moreOptions"]
        if !new.exists && !next.exists && !save.exists, moreOptions.waitForExistence(timeout: 2) {
            let sheet = element("screen.schedule")
            let footer = app.buttons["schedule.saveDraft"]
            let window = app.windows.firstMatch
            for _ in 0..<8 where !(moreOptions.isHittable && (!footer.exists || moreOptions.frame.midY < footer.frame.minY)) {
                if footer.exists && sheet.exists {
                    let startY = max(sheet.frame.minY + 140, footer.frame.minY - 36)
                    let endY = max(sheet.frame.minY + 80, startY - 220)
                    let origin = window.coordinate(withNormalizedOffset: .zero)
                    origin.withOffset(CGVector(dx: 32, dy: startY))
                        .press(forDuration: 0.05,
                               thenDragTo: origin.withOffset(CGVector(dx: 32, dy: endY)),
                               withVelocity: .slow,
                               thenHoldForDuration: 0.12)
                } else {
                    sheet.swipeUp()
                }
            }
            XCTAssertTrue(moreOptions.isHittable, "schedule.moreOptions was not hittable", file: file, line: line)
            moreOptions.tap()
        }
        XCTAssertTrue(poll { new.exists || next.exists || save.exists }, "the schedule sheet did not open", file: file, line: line)
        if new.exists { new.tap() }
        XCTAssertTrue(poll { next.exists || save.exists }, "New program form", file: file, line: line)
        if next.exists { next.tap() }
        XCTAssertTrue(save.waitForExistence(timeout: 10), "the schedule editor did not open", file: file, line: line)
    }

    /// The cold install's journal: `tmp/goose-uitest-cold-<token>/goose_biohack.sqlite` in the app's own container.
    private func journal(_ token: String) -> String? {
        let containers = URL(fileURLWithPath: NSHomeDirectory()).deletingLastPathComponent()
        return (try? FileManager.default.contentsOfDirectory(at: containers, includingPropertiesForKeys: nil))?
            .map { $0.appendingPathComponent("tmp/goose-uitest-cold-\(token)/goose_biohack.sqlite").path }
            .first { FileManager.default.fileExists(atPath: $0) }
    }

    /// Rows in the live journal's schedule table. A journal that was never created holds none.
    private func scheduleRows(_ token: String) throws -> Int {
        try scalar(token, "SELECT count(*) FROM pk_dose_schedules") ?? 0
    }

    private func stringScalar(_ token: String, _ sql: String) throws -> String? {
        guard let path = journal(token) else { return nil }
        var db: OpaquePointer?
        guard sqlite3_open_v2(path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 1) }
        defer { sqlite3_close(db) }
        sqlite3_busy_timeout(db, 5_000)
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 2) }
        defer { sqlite3_finalize(statement) }
        guard sqlite3_step(statement) == SQLITE_ROW, let ptr = sqlite3_column_text(statement, 0) else { return nil }
        return String(cString: ptr)
    }

    private func scalar(_ token: String, _ sql: String) throws -> Int? {
        guard let path = journal(token) else { return nil }
        var db: OpaquePointer?
        guard sqlite3_open_v2(path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 1) }
        defer { sqlite3_close(db) }
        sqlite3_busy_timeout(db, 5_000)
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK else {
            throw NSError(domain: "sqlite", code: 2, userInfo: [NSLocalizedDescriptionKey: String(cString: sqlite3_errmsg(db))])
        }
        defer { sqlite3_finalize(statement) }
        return sqlite3_step(statement) == SQLITE_ROW ? Int(sqlite3_column_int64(statement, 0)) : nil
    }

    private func poll(within seconds: TimeInterval = 10, _ ok: () throws -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(seconds)
        repeat {
            if (try? ok()) == true { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        return false
    }

    private func wait(_ element: XCUIElement, _ text: String) -> Bool {
        poll(within: 20) { element.exists && element.label.names(text) }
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
