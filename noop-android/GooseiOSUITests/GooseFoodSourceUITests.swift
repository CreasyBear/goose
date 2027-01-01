import SQLite3
import XCTest

/// A repro: with the strap store's SQLite held by an exclusive lock (so the live store's open is delayed),
/// switching Demo off must not leave the demo Food page actionable: no demo meal may reach the live database. Then a
/// legitimate Quick Capture on live still lands there. Synthetic simulator data only: the app's own `whoop.sqlite`.
@MainActor
final class GooseFoodSourceUITests: XCTestCase {
    private var app: XCUIApplication!
    private let token = UUID().uuidString
    private var install: [String] { [GooseColdStartUITests.coldStartArgument, token] }
    /// The sample person's meals of the day (`sample-person.json`): none of these may ever appear in the live store.
    private static let demoMeals = ["Oat porridge", "Chicken rice bowl", "Greek yoghurt"]

    /// The app's clock at 21:00 today. The sample person has nothing to repeat before breakfast, at whatever hour this runs.
    private static var thisEvening: [String] {
        let nine = Calendar.current.date(bySettingHour: 21, minute: 0, second: 0, of: Date()) ?? Date()
        return ["-GOOSE_UITEST_NOW_EPOCH", String(Int(nine.timeIntervalSince1970))]
    }

    override func setUp() async throws {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = install + Self.thisEvening
    }

    func testDemoFoodNeverReachesTheLiveStoreWhileItOpens() throws {
        // A live launch creates the store. Lock it while the app is stopped, then enter Sample in the new session.
        app.launch()
        tab("More")
        setDemo(false)
        tab("Today")
        let db = try XCTUnwrap(waitForLiveDatabase(), "the live whoop.sqlite never appeared")
        app.terminate()
        let demoRowsBefore = try count(db, "name IN (\(Self.demoMeals.map { "'\($0)'" }.joined(separator: ",")))")
        try recoverLockedLaunchAndEnterSample(db)
        tab("Food")
        XCTAssertTrue(app.buttons["food.repeat"].waitForExistence(timeout: 20), "demo Food did not load")
        try leaveSampleWhileLocked(db, segment: "Food")

        // 3. Live loads; nothing from the demo menu reached the live store.
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 30), "live Food did not load")
        XCTAssertEqual(try count(db, "name IN (\(Self.demoMeals.map { "'\($0)'" }.joined(separator: ",")))"), demoRowsBefore,
                       "a demo meal reached the live store")

        // 4. A legitimate live Quick Capture still lands in the live store, on today's civil date.
        let tag = "uitest-\(UUID().uuidString.prefix(8))"
        try capture(name: tag, kcal: "321", caffeine: "")
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 10), "the sheet did not close")
        let today = Date().formatted(Date.ISO8601FormatStyle(timeZone: .current).year().month().day())
        var stored = 0
        for _ in 0..<50 where stored == 0 {
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
            stored = try count(db, "name = '\(tag)' AND day = '\(today)'")
        }
        XCTAssertEqual(stored, 1, "the live capture was not stored on \(today)")
        attach("food-live-after-capture")
        _ = try count(db, "name = '\(tag)'", delete: true)
    }

    func testLogFoodPreviewsTheRecordedPortionAndDay() {
        checkRecordedPortion(atLargeType: false)
    }

    func testLogFoodPreviewsTheRecordedPortionAndDayAtAX3() {
        checkRecordedPortion(atLargeType: true)
    }

    private func checkRecordedPortion(atLargeType: Bool) {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE"]
        if atLargeType {
            app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"]
        }
        app.launch()
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 20))
        openJournalCapture(in: app, mode: "meal")
        let sheet = app.descendants(matching: .any)["screen.foodCapture"].firstMatch
        let bowl = sheet.buttons["capture.recent.sample-meal-2"]
        XCTAssertTrue(bowl.waitForExistence(timeout: 10))
        XCTAssertEqual(bowl.label, "Chicken rice bowl")
        if !bowl.isHittable { sheet.buttons["capture.recent.sample-meal-3"].swipeLeft() }
        XCTAssertTrue(bowl.isHittable)
        bowl.tap()

        continueAfterFailure = true
        let log = sheet.buttons["capture.log"]
        XCTAssertEqual(log.label, "Log 620 kcal")
        XCTAssertTrue(log.isEnabled)
        // The parent speaks the full amount even when the visible unit wraps letter by letter.
        let figure = sheet.descendants(matching: .any).containing(.staticText, identifier: "kcal")
            .matching(NSPredicate(format: "label == '620 kcal'")).firstMatch
        let unit = figure.staticTexts["kcal"].firstMatch
        if unit.waitForExistence(timeout: 5) {
            let bounds = unit.frame
            XCTAssertGreaterThan(bounds.height, 0)
            XCTAssertGreaterThan(bounds.width, bounds.height)
            XCTAssertTrue(app.windows.firstMatch.frame.contains(bounds))
        } else {
            XCTFail("The 620 kcal figure has no visible kcal unit")
        }
        XCTAssertTrue(sheet.staticTexts["Today with this"].exists)
        XCTAssertTrue(sheet.staticTexts["1,790 kcal"].exists)
        XCTAssertTrue(sheet.staticTexts["This meal adds 620 kcal to 1,170"].exists)
        XCTAssertTrue(sheet.staticTexts["Filled from your meal on Tue 22 Dec, 13:00"].exists)
        func confirmation(_ portion: String) -> XCUIElement {
            let text = "620 kcal Chicken rice bowl, \(portion), protein 52 g, carbs 58 g, fat 20 g, caffeine and alcohol not recorded, now"
            return sheet.staticTexts.matching(NSPredicate(format: "label == %@", text)).firstMatch
        }
        XCTAssertTrue(confirmation("1 portion, weight not recorded").exists)
        if !atLargeType {
            continueAfterFailure = false
            let grams = sheet.textFields["capture.grams"]
            reveal(grams)
            grams.tap()
            if let value = grams.value as? String, Double(value) != nil {
                grams.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: value.count))
            }
            grams.typeText("325")
            dismissCaptureKeyboard()
            continueAfterFailure = true
            XCTAssertTrue(confirmation("325 g").exists)
            XCTAssertEqual(log.label, "Log 620 kcal")
            XCTAssertTrue(sheet.staticTexts["1,790 kcal"].exists)
        }
    }

    func testTypedMealSurvivesActivityButNotClosingCapture() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE"]
        app.launch()
        tab("Food")
        openJournalCapture(in: app, mode: "meal")
        let name = app.textFields["capture.name"]
        let energy = app.textFields["capture.kcal"]
        reveal(name)
        name.tap()
        name.typeText("Oat porridge")
        dismissCaptureKeyboard()
        reveal(energy)
        energy.tap()
        energy.typeText("380")
        dismissCaptureKeyboard()
        XCTAssertEqual(app.buttons["capture.log"].label, "Log 380 kcal")
        returnToFoodFromActivity()
        XCTAssertTrue(app.staticTexts["1,550 kcal"].waitForExistence(timeout: 10))
        XCTAssertEqual(name.value as? String, "Oat porridge")
        XCTAssertEqual(energy.value as? String, "380")
        XCTAssertEqual(app.buttons["capture.log"].label, "Log 380 kcal")
        // A typed name matching a recent meal must not import that meal's macros.
        let summary = "380 kcal Oat porridge, 1 portion, weight not recorded, caffeine and alcohol not recorded, now"
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label == %@", summary)).firstMatch.exists)
        app.buttons["capture.log.close"].tap()
        assertNewMealIsBlank()
    }

    func testRecentMealAndEditsSurviveActivityAtAX3ButNotSavingCapture() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE",
                               "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"]
        app.launch()
        tab("Food")
        openJournalCapture(in: app, mode: "meal")
        let bowl = app.buttons["capture.recent.sample-meal-2"]
        XCTAssertTrue(bowl.waitForExistence(timeout: 10))
        if !bowl.isHittable { app.buttons["capture.recent.sample-meal-3"].swipeLeft() }
        XCTAssertTrue(bowl.isHittable)
        bowl.tap()
        returnToFoodFromActivity()
        XCTAssertTrue(app.staticTexts["1,790 kcal"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Filled from your meal on Tue 22 Dec, 13:00"].exists)
        let summary = "620 kcal Chicken rice bowl, 1 portion, weight not recorded, protein 52 g, carbs 58 g, fat 20 g, caffeine and alcohol not recorded, now"
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label == %@", summary)).firstMatch.exists)
        let grams = app.textFields["capture.grams"]
        reveal(grams)
        grams.tap()
        grams.typeText("325")
        dismissCaptureKeyboard()
        returnToFoodFromActivity()
        XCTAssertTrue(app.staticTexts["1,790 kcal"].waitForExistence(timeout: 10))
        XCTAssertEqual(grams.value as? String, "325")
        let measured = summary.replacingOccurrences(of: "1 portion, weight not recorded", with: "325 g")
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label == %@", measured)).firstMatch.exists)
        let log = app.buttons["capture.log"]
        XCTAssertEqual(log.label, "Log 620 kcal")
        XCTAssertTrue(log.isEnabled && log.isHittable)
        log.tap()
        assertNewMealIsBlank()
    }

    private func returnToFoodFromActivity() {
        let activity = app.buttons["capture.mode.activity"]
        XCTAssertTrue(activity.isEnabled && activity.isHittable)
        activity.tap()
        XCTAssertTrue(poll { activity.isSelected && !self.app.buttons["capture.log"].exists })
        let meal = app.buttons["capture.mode.meal"]
        XCTAssertTrue(meal.isEnabled && meal.isHittable)
        meal.tap()
        XCTAssertTrue(app.buttons["capture.log"].waitForExistence(timeout: 5) && meal.isSelected)
    }

    private func assertNewMealIsBlank() {
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15))
        openJournalCapture(in: app, mode: "meal")
        XCTAssertTrue(app.staticTexts["Choose a recent food or enter energy"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["capture.log"].isEnabled)
        XCTAssertFalse(app.staticTexts["Filled from your meal on Tue 22 Dec, 13:00"].exists)
    }

    func testMealDetailAndEditFitTheRecordedAmounts() {
        checkMealDetailAndEdit(atLargeType: false)
    }

    func testMealDetailAndEditFitTheRecordedAmountsAtAX3() {
        checkMealDetailAndEdit(atLargeType: true)
    }

    private func checkMealDetailAndEdit(atLargeType: Bool) {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE"]
        if atLargeType {
            app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"]
        }
        app.launch()
        tab("Food")
        let yoghurt = app.buttons["food.meal.sample-meal-3"]
        XCTAssertTrue(yoghurt.waitForExistence(timeout: 20))
        XCTAssertTrue(revealOnDosesPage(in: app, yoghurt))
        yoghurt.tap()
        let detail = app.scrollViews["screen.mealDetail"].firstMatch
        XCTAssertTrue(detail.staticTexts["Nutrients"].waitForExistence(timeout: 10))
        // AX still reports "14" for a visible ellipsis. The nutrients row uses
        // the same tabular digits as the headline and already fits both digits.
        let numbers = detail.staticTexts.matching(NSPredicate(format: "label == '14'")).allElementsBoundByIndex
        XCTAssertEqual(numbers.count, 2)
        let headline = numbers[0].frame
        let row = numbers[1].frame
        let unit = detail.staticTexts["kcal"].firstMatch
        let protein = detail.staticTexts["Protein"].firstMatch
        let grams = detail.staticTexts["g"].firstMatch
        let date = detail.staticTexts["Tue 22 Dec"].firstMatch
        continueAfterFailure = true
        XCTAssertGreaterThanOrEqual(headline.width, row.width - 1)
        XCTAssertEqual(headline.height, row.height, accuracy: 1)
        XCTAssertGreaterThan(grams.frame.width, 0)
        XCTAssertGreaterThan(grams.frame.minX, headline.maxX)
        XCTAssertTrue((headline.minY...headline.maxY).contains(grams.frame.midY))
        XCTAssertGreaterThan(protein.frame.width, protein.frame.height)
        XCTAssertGreaterThan(date.frame.width, date.frame.height)
        if unit.exists {
            XCTAssertGreaterThan(unit.frame.height, 0)
            XCTAssertGreaterThan(unit.frame.width, unit.frame.height)
            XCTAssertTrue(app.windows.firstMatch.frame.contains(unit.frame))
        } else {
            XCTFail("The energy figure has no kcal unit")
        }
        attach(atLargeType ? "meal-detail-ax3" : "meal-detail")
        continueAfterFailure = false
        openMealEditor()
        let energy = app.textFields["food.edit.kcal"]
        XCTAssertEqual(energy.value as? String, "170")
        continueAfterFailure = true
        for key in ["protein", "carbs", "fat"] {
            let field = app.textFields["food.edit.\(key)"]
            XCTAssertEqual(field.placeholderValue, "Unchanged")
            // The placeholder and an editable decimal need more than the
            // roughly two characters available in the old three-column row.
            XCTAssertGreaterThan(field.frame.width, field.frame.height * 4.5, key)
        }
        attach(atLargeType ? "meal-edit-ax3" : "meal-edit")
    }

    private func openMealEditor() {
        let edit = app.buttons["Edit meal, Change"].firstMatch
        XCTAssertTrue(edit.waitForExistence(timeout: 10))
        XCTAssertTrue(revealOnDosesPage(in: app, edit))
        edit.tap()
        XCTAssertTrue(app.textFields["food.edit.kcal"].waitForExistence(timeout: 10))
    }

    private func tapFoodLink(_ button: XCUIElement) {
        XCTAssertTrue(button.waitForExistence(timeout: 15))
        if !button.isHittable { XCTAssertTrue(revealOnDosesPage(in: app, button)) }
        XCTAssertTrue(button.isHittable)
        button.tap()
    }

    private func openFoodEnergy() {
        app.launch()
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 20))
        // Explore is lazy. Move Journal until the link mounts and clears the capture bar.
        let energy = app.buttons["food.energyAndPlan"]
        XCTAssertTrue(revealOnDosesPage(in: app, energy, timeout: 0))
        tapFoodLink(energy)
    }

    func testDietQualityDayAndWeekKeepSeparateCoverage() {
        checkDietQuality(large: false)
    }

    func testDietQualityDayAndWeekKeepSeparateCoverageAtAX3() {
        checkDietQuality(large: true)
    }

    private func checkDietQuality(large: Bool) {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        if large { app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"] }
        app.launch()
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 20))
        let link = app.buttons["food.ahei"]
        XCTAssertTrue(revealOnDosesPage(in: app, link, timeout: 0))
        link.tap()
        XCTAssertTrue(app.staticTexts["1 of 7"].waitForExistence(timeout: 15))
        continueAfterFailure = true
        XCTAssertTrue(app.staticTexts["Harvard AHEI-2010, without trans fat"].exists)
        XCTAssertTrue(app.staticTexts["Tue 22 Dec is unfinished. Through 21:00."].exists)
        let elements = app.descendants(matching: .any)
        let parts = elements.matching(NSPredicate(format: "identifier BEGINSWITH 'food.quality.part.'"))
        XCTAssertEqual(parts.count, 10)
        let day = app.buttons["Day"]
        XCTAssertTrue(revealOnDosesPage(in: app, day, timeout: 0))
        XCTAssertTrue(app.staticTexts["1 of 7 days logged. A daily average needs 4."].exists)
        day.tap()
        let carbs = elements["food.quality.nutrient.carbs_g"]
        XCTAssertTrue(app.staticTexts["Totals for Tue 22 Dec"].waitForExistence(timeout: 10))
        for (id, label) in [("carbs_g", "Carbs, 126 g"), ("fat_g", "Fat, 38 g"),
                            ("protein_g", "Protein, 80 g, Reference 49.8 g"), ("sugar_g", "Sugar, Not known"),
                            ("fiber_g", "Fibre, Not known, Reference 30 g")] {
            let row = elements["food.quality.nutrient.\(id)"]
            if row.exists { XCTAssertEqual(row.label, label) } else { XCTFail("Missing \(label)") }
        }
        XCTAssertTrue(app.staticTexts["1 of 7"].exists)
        XCTAssertEqual(parts.count, 10)
        let week = app.buttons["7 days"]
        XCTAssertTrue(revealOnDosesPage(in: app, week, timeout: 0))
        week.tap()
        XCTAssertTrue(app.staticTexts["1 of 7 days logged. A daily average needs 4."].waitForExistence(timeout: 10))
        if carbs.exists { XCTAssertEqual(carbs.label, "Carbs, Too few logged days") }
    }

    func testEnergyRangesShowDatedGapsAndOnlyCompareMatchingDays() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        openFoodEnergy()
        let day = app.staticTexts["04:00 to 21:00"]
        XCTAssertTrue(day.waitForExistence(timeout: 15))
        let rows = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'food.energy.date.'"))
        tapFoodLink(app.buttons["7 days"])
        XCTAssertTrue(app.staticTexts["Wed 16 Dec – Tue 22 Dec"].waitForExistence(timeout: 15))
        XCTAssertEqual(rows.count, 7)
        XCTAssertFalse(day.exists)
        XCTAssertTrue(app.staticTexts["1 of 7 days logged"].exists)
        XCTAssertTrue(app.staticTexts["4 of 7 days with burn estimates"].exists)
        XCTAssertTrue(app.staticTexts["Tue 22 Dec through 21:00"].exists)
        XCTAssertTrue(app.staticTexts["+191"].exists)
        XCTAssertEqual(rows["food.energy.date.2026-12-20"].label, "Sun 20 Dec, Not logged, No burn estimate")
        XCTAssertEqual(rows["food.energy.date.2026-12-21"].label, "Mon 21 Dec, Not logged, Estimated burn of 1,383 kcal")
        XCTAssertEqual(rows["food.energy.date.2026-12-22"].label, "Tue 22 Dec, 1,170 kcal eaten, Estimated burn of 979 kcal")
        tapFoodLink(app.buttons["30 days"])
        XCTAssertTrue(app.staticTexts["Mon 23 Nov – Tue 22 Dec"].waitForExistence(timeout: 20))
        XCTAssertEqual(rows.count, 30)
        XCTAssertTrue(app.staticTexts["1 of 30 days logged"].exists)
        XCTAssertTrue(app.staticTexts["+191"].exists)
        tapFoodLink(app.buttons["Day"])
        XCTAssertTrue(day.waitForExistence(timeout: 15))
        XCTAssertEqual(rows.count, 0)
        XCTAssertTrue(app.staticTexts["1,170"].exists)
        XCTAssertTrue(app.staticTexts["979"].exists)
    }

    private func saveHigherProteinPlan() {
        openFoodEnergy()
        tapFoodLink(app.buttons["Set up a plan"])
        XCTAssertTrue(app.descendants(matching: .any)["screen.dietPlan"].waitForExistence(timeout: 15))
        tapFoodLink(app.buttons["Set up a plan"])
        tapFoodLink(app.buttons["Lose gradually"])
        tapFoodLink(app.buttons["Higher protein"])
        tapFoodLink(app.buttons["food.plan.save"])
        XCTAssertTrue(app.buttons["Edit plan"].waitForExistence(timeout: 15))
    }

    func testDietPlanTargetAndActionsFitAtAX3() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE",
                               "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        saveHigherProteinPlan()
        let weekly = app.staticTexts["Weekly change"].firstMatch
        XCTAssertTrue(weekly.waitForExistence(timeout: 15))
        let unit = app.staticTexts["kcal"].firstMatch
        XCTAssertTrue(unit.waitForExistence(timeout: 10))
        continueAfterFailure = true
        // The combined figure can still speak its unit when the unit has zero width.
        XCTAssertGreaterThan(unit.frame.width, unit.frame.height)
        XCTAssertGreaterThan(weekly.frame.width, weekly.frame.height)
        let few = app.staticTexts["Too few weigh-ins"].firstMatch
        XCTAssertGreaterThan(few.frame.width, few.frame.height)
        XCTAssertFalse(weekly.frame.intersects(unit.frame))
        XCTAssertTrue(revealOnDosesPage(in: app, unit))
        XCTAssertTrue(app.windows.firstMatch.frame.contains(unit.frame))
        let edit = app.buttons["Edit plan"]
        let buttonHeight = edit.frame.height
        for label in ["Keep target", "Update target"] {
            let action = app.buttons[label]
            XCTAssertTrue(revealOnDosesPage(in: app, action))
            XCTAssertTrue(action.isHittable)
            XCTAssertEqual(action.frame.height, buttonHeight, accuracy: 1, label)
        }
    }

    func testEnergyDayClocksAndLegendFitAtAX3() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5",
                               "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        openFoodEnergy()
        let chart = app.scrollViews["screen.foodEnergy"].firstMatch
        XCTAssertTrue(chart.staticTexts["04:00 to 21:00"].firstMatch.waitForExistence(timeout: 15))
        let times = chart.staticTexts.matching(NSPredicate(format: "label MATCHES '[0-9]{2}:[0-9]{2}'"))
            .allElementsBoundByIndex.sorted { $0.frame.minX < $1.frame.minX }
        XCTAssertEqual(times.map(\.label), ["04:00", "10:00", "16:00", "22:00", "04:00"])
        continueAfterFailure = true
        let frames = times.map(\.frame)
        for (index, frame) in frames.enumerated() {
            XCTAssertTrue(chart.frame.contains(frame), "Tick \(index) leaves the chart")
            XCTAssertGreaterThan(frame.width, frame.height)
            XCTAssertFalse(frames.prefix(index).contains { $0.intersects(frame) })
        }
        let now = chart.staticTexts["Now 21:00"].firstMatch.frame
        let bed = chart.staticTexts["Bed 23:00"].firstMatch.frame
        XCTAssertEqual(now.height, bed.height, accuracy: 1)
        XCTAssertFalse(now.intersects(bed))
        let eaten = chart.staticTexts["Eaten"].firstMatch.frame
        let burn = chart.staticTexts["Burned, est."].firstMatch.frame
        XCTAssertEqual(eaten.height, burn.height, accuracy: 1)
        XCTAssertFalse(eaten.intersects(burn))
    }

    func testSavedDietPlanChoicesAndAdviceSurviveNavigationAndCancel() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        saveHigherProteinPlan()
        continueAfterFailure = true
        XCTAssertTrue(app.staticTexts["Weigh in at least 3 times this week."].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Log meals on at least 5 days this week."].exists)
        XCTAssertFalse(app.staticTexts["weighMore:openWeight"].exists)
        XCTAssertFalse(app.staticTexts["logMore:openLog"].exists)
        tapFoodLink(app.buttons["Edit plan"])
        tapFoodLink(app.buttons["Balanced"])
        tapFoodLink(app.buttons["Close"])
        tapFoodLink(app.buttons["Edit plan"])
        XCTAssertTrue(app.buttons["Higher protein"].isSelected)
        tapFoodLink(app.buttons["Close"])
        tapFoodLink(app.buttons["header.back"])
        let link = app.buttons["View plan"]
        XCTAssertTrue(link.waitForExistence(timeout: 15))
        XCTAssertFalse(app.buttons["Set up a plan"].exists)
        guard link.exists else { return }
        tapFoodLink(link)
        tapFoodLink(app.buttons["Edit plan"])
        XCTAssertTrue(app.buttons["Lose gradually"].isSelected)
        XCTAssertTrue(app.buttons["Higher protein"].isSelected)
        XCTAssertFalse(app.buttons["Balanced"].isSelected)
    }

    func testBusyWeightRetainsDraftUntilOneConfirmedRetry() throws {
        saveHigherProteinPlan()
        let path = try XCTUnwrap(waitForLiveDatabase())
        let weight = app.textFields.firstMatch
        let log = app.buttons["Log weight"]
        let keyboard = app.keyboards.firstMatch
        func assertVisibleAbovePad(_ reason: XCUIElement? = nil, line: UInt = #line) {
            // A tap can still hit Log while the number pad is on its way up.
            // Observe the settled row without scrolling it into view for the app.
            var previous: [CGRect] = []
            XCTAssertTrue(poll {
                guard keyboard.exists, weight.exists, log.exists else { previous = []; return false }
                let pad = keyboard.frame
                let frames = [pad, weight.frame, log.frame] + (reason.map { [$0.frame] } ?? [])
                defer { previous = frames }
                return !pad.isEmpty && self.app.windows.firstMatch.frame.contains(CGPoint(x: pad.midX, y: pad.midY))
                    && previous == frames
            }, "The weight row and keypad did not settle", line: line)
            XCTAssertTrue(weight.isHittable, line: line)
            XCTAssertLessThanOrEqual(weight.frame.maxY, keyboard.frame.minY, line: line)
            XCTAssertLessThanOrEqual(log.frame.maxY, keyboard.frame.minY, line: line)
        }
        XCTAssertTrue(weight.waitForExistence(timeout: 10))
        XCTAssertTrue(revealOnDosesPage(in: app, weight))
        weight.tap()
        weight.typeText("6")
        XCTAssertFalse(log.isEnabled)
        weight.typeText("0")
        assertVisibleAbovePad()
        XCTAssertEqual(weight.value as? String, "60")
        XCTAssertTrue(log.isEnabled && log.isHittable)
        let lock = try Lock(path, writerOnly: true)
        defer { lock.release() }
        log.tap()
        let reason = app.staticTexts["The store was busy with another save."].firstMatch
        XCTAssertTrue(reason.waitForExistence(timeout: 20))
        assertVisibleAbovePad(reason)
        XCTAssertEqual(weight.value as? String, "60")
        XCTAssertTrue(reason.isHittable)
        XCTAssertLessThanOrEqual(reason.frame.maxY, app.keyboards.firstMatch.frame.minY)
        XCTAssertEqual(try count(path, "id LIKE 'weigh-%'", table: "bodyWeightEntry"), 0)
        lock.release()
        XCTAssertTrue(log.isEnabled && log.isHittable)
        log.tap()
        XCTAssertTrue(poll { !reason.exists && !log.isEnabled && weight.value as? String != "60" })
        XCTAssertTrue(app.staticTexts["Latest weight"].waitForExistence(timeout: 15))
        XCTAssertEqual(try count(path, "id LIKE 'weigh-%' AND weightKg = 60", table: "bodyWeightEntry"), 1)
    }

    func testBusyMealEditKeepsValidDraftForOneExplicitRetry() throws {
        app.launch()
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 20))
        let path = try XCTUnwrap(waitForLiveDatabase())
        try capture(name: "Chicken rice bowl", kcal: "620", caffeine: "")
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15))
        let meal = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'food.meal.' AND label CONTAINS 'Chicken rice bowl'")).firstMatch
        XCTAssertTrue(meal.waitForExistence(timeout: 15))
        XCTAssertTrue(revealOnDosesPage(in: app, meal))
        let id = String(meal.identifier.dropFirst("food.meal.".count))
        let query = "SELECT json_extract(totals, '$.energy_kcal') FROM foodLogEntry WHERE id = '\(id)'"
        XCTAssertEqual(try scalar(path, query), 620)
        meal.tap()
        openMealEditor()
        let energy = app.textFields["food.edit.kcal"]
        let save = app.buttons.matching(NSPredicate(format: "label == 'Save meal'")).firstMatch
        XCTAssertTrue(revealOnDosesPage(in: app, energy))
        energy.tap()
        let delete = XCUIKeyboardKey.delete.rawValue
        energy.typeText(String(repeating: delete, count: 3) + "0")
        XCTAssertEqual(energy.value as? String, "0")
        XCTAssertTrue(save.exists && !save.isEnabled)
        energy.typeText(delete + "380")
        XCTAssertEqual(energy.value as? String, "380")
        // The footer is outside the nested fields scroller. Move the enclosing page
        // from its trailing margin, entirely above the pad and away from text selection.
        let page = app.scrollViews.containing(NSPredicate(format: "label == 'Save meal'")).firstMatch
        func revealSave() {
            XCTAssertTrue(page.exists)
            for _ in 0..<5 {
                let frame = page.frame
                let pad = app.keyboards.firstMatch
                let bottom = pad.exists ? min(frame.maxY, pad.frame.minY) : frame.maxY
                if save.frame.maxY <= bottom && save.isHittable { break }
                let visible = bottom - frame.minY
                XCTAssertGreaterThan(visible, 0)
                let edge = page.coordinate(withNormalizedOffset: CGVector(dx: 0.975, dy: 0))
                let start = edge.withOffset(CGVector(dx: 0, dy: visible * 0.85))
                start.press(forDuration: 0.05, thenDragTo: edge.withOffset(CGVector(dx: 0, dy: visible * 0.15)),
                            withVelocity: .slow, thenHoldForDuration: 0.1)
            }
            XCTAssertTrue(save.isEnabled && save.isHittable)
            XCTAssertTrue(page.frame.contains(save.frame))
            if app.keyboards.firstMatch.exists { XCTAssertLessThanOrEqual(save.frame.maxY, app.keyboards.firstMatch.frame.minY) }
        }
        revealSave()
        let lock = try Lock(path, writerOnly: true)
        defer { lock.release() }
        save.tap()
        let reason = app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'The store was busy with another save.'")).firstMatch
        XCTAssertTrue(reason.waitForExistence(timeout: 20))
        XCTAssertEqual(energy.value as? String, "380")
        XCTAssertEqual(try scalar(path, query), 620)
        XCTAssertFalse(app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'highlighted value' OR label CONTAINS 'Check your meal changes'")).firstMatch.exists)
        lock.release()
        revealSave()
        XCTAssertTrue(save.isEnabled && save.isHittable)
        XCTAssertEqual(reason.label, "The store was busy with another save. Try saving again.")
        XCTAssertTrue(app.windows.firstMatch.frame.contains(reason.frame))
        XCTAssertLessThanOrEqual(reason.frame.maxY, save.frame.minY)
        XCTAssertEqual(try scalar(path, query), 620)
        save.tap()
        XCTAssertTrue(energy.waitForNonExistence(timeout: 15))
        XCTAssertEqual(try scalar(path, query), 380)
        XCTAssertEqual(try count(path, "name = 'Chicken rice bowl'"), 1)
    }

    func testFoodAmountsKeepThreeDigitsOnOneLineAtAX3() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE",
                               "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"]
        app.launch()
        tab("Food")
        let food = app.scrollViews["screen.food"]
        let protein = food.staticTexts["80"]
        XCTAssertTrue(protein.waitForExistence(timeout: 20))
        XCTAssertTrue(revealOnDosesPage(in: app, protein))
        let twoDigits = protein.frame
        // VoiceOver already read the whole number when its last digit wrapped.
        // All four readings use the same tabular value face as Protein.
        for number in ["126", "170", "620", "380"] {
            let reading = food.staticTexts[number]
            XCTAssertTrue(reading.waitForExistence(timeout: 10), number)
            XCTAssertTrue(revealOnDosesPage(in: app, reading), number)
            XCTAssertEqual(reading.frame.height, twoDigits.height, accuracy: 1, number)
            XCTAssertGreaterThan(reading.frame.width, twoDigits.width, number)
            if number == "126" || number == "170" { attach("food-ax3-" + number) }
        }
    }

    func testFoodReturnsAcrossThePinnedDateAtAX3() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE",
                               "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXL"]
        app.launch()
        tab("Food")
        let journal = app.descendants(matching: .any)["screen.journal"].firstMatch
        let date = journal.buttons["date.label"]
        XCTAssertTrue(date.waitForExistence(timeout: 15))
        let day = date.label
        let carbs = app.scrollViews["screen.food"].staticTexts["126"]
        XCTAssertTrue(carbs.waitForExistence(timeout: 15))
        XCTAssertTrue(revealOnDosesPage(in: app, carbs))
        tab("Today")
        tab("Journal")

        // The retained scroll position shows the same day in place of the Sample chip.
        let pinned = journal.buttons.matching(NSPredicate(format: "label == %@ AND identifier != 'date.label'", day)).firstMatch
        XCTAssertTrue(pinned.waitForExistence(timeout: 10) && pinned.isHittable)
        // Use the system scroll-to-top animation, which targets the original top inset.
        // The status bar is outside the app's AX tree. Tap above the leading title.
        let window = app.windows.firstMatch
        let title = journal.descendants(matching: .any)["header.title"].firstMatch.frame
        let bounds = window.frame
        XCTAssertGreaterThan(title.minY, bounds.minY)
        window.coordinate(withNormalizedOffset: .zero)
            .withOffset(CGVector(dx: title.midX - bounds.minX, dy: (title.minY - bounds.minY) / 2)).tap()
        let chip = journal.buttons["strap.chip"]
        XCTAssertTrue(chip.waitForExistence(timeout: 5) && chip.isHittable)
        XCTAssertTrue(date.isHittable)
        XCTAssertEqual(date.label, day)
        XCTAssertFalse(pinned.exists)
        XCTAssertTrue(app.buttons["journal.segment.food"].isSelected)
        XCTAssertTrue(revealOnDosesPage(in: app, carbs))
        XCTAssertTrue(pinned.isHittable)
    }

    func testFoodRepeatShowsRefusalAtTheTapAndRefreshDoesNotWrite() throws {
        app.launch()
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 20))
        let db = try XCTUnwrap(waitForLiveDatabase())
        try capture(name: "Greek yoghurt", kcal: "170", caffeine: "")
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15))
        let again = app.buttons["food.repeat"]
        XCTAssertTrue(again.waitForExistence(timeout: 15))
        XCTAssertTrue(revealOnDosesPage(in: app, again))
        XCTAssertEqual(again.label, "Log 170 kcal Greek yoghurt again")
        let notice = GooseTodayPage(app: app).undo
        XCTAssertTrue(!notice.exists || notice.waitForNonExistence(timeout: 8))
        let row = "name = 'Greek yoghurt'"
        XCTAssertEqual(try count(db, row), 1)

        let lock = try Lock(db, writerOnly: true)
        defer { lock.release() }
        again.tap()
        // No reveal here. A reason above the chart is off screen from Repeat.
        let reason = app.staticTexts["The store was busy with another save."].firstMatch
        let retry = app.buttons["Try again"]
        XCTAssertTrue(reason.waitForExistence(timeout: 20))
        XCTAssertTrue(poll { reason.isHittable && retry.exists && retry.isHittable })
        XCTAssertLessThanOrEqual(max(reason.frame.maxY, retry.frame.maxY), app.buttons["tab.journal"].frame.minY)
        XCTAssertFalse(again.exists)
        XCTAssertEqual(try count(db, row), 1)
        attach("food-repeat-refusal")

        lock.release()
        retry.tap()
        XCTAssertTrue(again.waitForExistence(timeout: 15))
        XCTAssertFalse(reason.exists || retry.exists)
        XCTAssertEqual(try count(db, row), 1)
        XCTAssertTrue(revealOnDosesPage(in: app, again))
        again.tap()
        XCTAssertTrue(poll { try self.count(db, row) == 2 })
    }

    /// Doses: the same delayed-open switch, attacking Repeat, Take and Quick log on the stale page; then a legitimate live
    /// Quick log and its Undo, a live -> demo switch where the live receipt is not offered and demo Repeat stays in demo,
    /// and rapid switches back to live where that receipt's Undo still reaches the live store. Persisted state is read
    /// from the app's own `goose_biohack.sqlite`.
    func testDemoDosesNeverReachTheLiveStoreAndUndoKeepsItsSource() throws {
        app.launch()
        tab("More")
        setDemo(false)
        tab("Today")
        let strap = try XCTUnwrap(waitForLiveDatabase(), "the live whoop.sqlite never appeared")
        let biohack = try XCTUnwrap(biohackDatabase(), "the live goose_biohack.sqlite never appeared")
        app.terminate()
        // Every dose that this test does not log itself, so none of the sample's can come over unseen.
        let demoDay = "NOT (ABS(COALESCE(dose_amount, 0) - 123.4) < 0.001 OR ABS(COALESCE(dose_amount, 0) - 234.5) < 0.001)"
        let demoRowsBefore = try count(biohack, demoDay, table: "dose_logs")
        try recoverLockedLaunchAndEnterSample(strap)
        tab("Doses")
        XCTAssertTrue(revealOnDosesPage(in: app, app.buttons["doses.repeat"], timeout: 20), "demo Doses did not load")
        scrollDosesPageToTop(in: app)
        try leaveSampleWhileLocked(strap, segment: "Doses")
        XCTAssertTrue(app.descendants(matching: .any)["doses.onBoard"].waitForExistence(timeout: 30), "live Doses did not load")
        XCTAssertEqual(try count(biohack, demoDay, table: "dose_logs"), demoRowsBefore, "a demo dose reached the live store")

        let first = "ABS(dose_amount - 123.4) < 0.001"
        let second = "ABS(dose_amount - 234.5) < 0.001"
        // Clean any leftover test rows from an earlier interrupted run so counts are exact.
        _ = try count(biohack, "\(first) OR \(second)", table: "dose_logs", delete: true)
        addTeardownBlock { [weak self] in
            _ = try? self?.count(biohack, "\(first) OR \(second)", table: "dose_logs", delete: true)
        }
        try quickLog("123.4")
        XCTAssertTrue(poll { try self.count(biohack, first, table: "dose_logs") == 1 }, "the live dose was not stored")
        let undo = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'undo.'")).firstMatch
        XCTAssertTrue(revealOnDosesPage(in: app, undo, timeout: 10))
        let firstReceipt = undo.identifier
        undo.tap()
        XCTAssertTrue(poll { try self.count(biohack, first, table: "dose_logs") == 0 }, "Undo did not reach the live store")
        XCTAssertTrue(poll { !self.app.buttons[firstReceipt].exists })
        attach("doses-live-undone")

        // Live -> demo: the live receipt is not offered on demo, and demo Repeat stays in demo.
        try quickLog("234.5")
        XCTAssertTrue(poll { try self.count(biohack, second, table: "dose_logs") == 1 })
        XCTAssertTrue(revealOnDosesPage(in: app, undo, timeout: 10))
        let liveReceipt = undo.identifier
        XCTAssertNotEqual(liveReceipt, firstReceipt)
        tab("More")
        setDemo(true)
        tab("Doses")
        XCTAssertTrue(revealOnDosesPage(in: app, app.buttons["doses.repeat"], timeout: 15))
        XCTAssertFalse(app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'undo.'")).firstMatch.exists,
                       "a live receipt was offered on demo")
        app.buttons["doses.repeat"].tap()
        attach("doses-demo-after-switch")

        // Rapid switches ending live: still no demo dose in the live store, and the live receipt's Undo works there.
        tab("More")
        setDemo(false)
        tab("More")
        setDemo(true)
        tab("More")
        setDemo(false)
        tab("Doses")
        XCTAssertTrue(app.descendants(matching: .any)["doses.onBoard"].waitForExistence(timeout: 30))
        XCTAssertEqual(try count(biohack, demoDay, table: "dose_logs"), demoRowsBefore, "a demo dose reached the live store")
        XCTAssertEqual(try count(biohack, second, table: "dose_logs"), 1, "switching sources changed the live dose")
        let liveUndo = app.buttons[liveReceipt]
        XCTAssertTrue(revealOnDosesPage(in: app, liveUndo, timeout: 10), "the live receipt was not offered back on live")
        liveUndo.tap()
        XCTAssertTrue(poll { try self.count(biohack, second, table: "dose_logs") == 0 }, "the live Undo did not reach the live store")
        attach("doses-live-after-rapid")
    }

    /// Keep the same Doses page and the same second throughout. The original req- id
    /// sorts after repeat-, so the button continues to name the same dose after Undo.
    func testRepeatAfterUndoOnTheSamePageMakesOneNewDoseAndUndo() throws {
        let second = 1_796_126_400
        app.launchArguments = install + ["-GOOSE_UITEST_NOW_EPOCH", String(second)]
        app.launch()
        tab("Doses")
        try quickLog("100")
        let db = try XCTUnwrap(biohackDatabase())
        let exact = "compound_id = 'caffeine' AND dose_amount = 100 AND dose_unit = 'MG' AND takenAt = \(second)"
        func doses(_ whereClause: String = "1") throws -> Int {
            try count(db, whereClause, table: "dose_logs")
        }
        XCTAssertEqual(try doses(), 1)
        XCTAssertEqual(try doses("\(exact) AND id LIKE 'dose:req-%'"), 1)

        let again = app.buttons["doses.repeat"]
        let undo = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'undo.commit:commit:repeat-'")).firstMatch
        var previous: String?
        for tap in 1...2 {
            XCTAssertTrue(revealOnDosesPage(in: app, again))
            XCTAssertEqual(again.label, "Log 100 mg Caffeine again")
            XCTAssertTrue(poll { again.isEnabled && again.isHittable })
            again.tap()
            XCTAssertTrue(poll { try doses() == 2 }, "Repeat \(tap) did not store one new dose")
            XCTAssertEqual(try doses("\(exact) AND id LIKE 'dose:repeat-%'"), 1)
            XCTAssertEqual(try count(db, "id LIKE 'dose:repeat-%'", table: "pk_dose_captures"), tap)
            XCTAssertTrue(revealOnDosesPage(in: app, undo))
            XCTAssertEqual(undo.label, "Undo Logged 100 mg Caffeine")
            let receipt = undo.identifier
            XCTAssertNotEqual(previous, receipt)
            previous = receipt
            undo.tap()
            XCTAssertTrue(poll { try doses() == 1 })
            XCTAssertTrue(poll { !self.app.buttons[receipt].exists })
            XCTAssertEqual(try doses("\(exact) AND id LIKE 'dose:req-%'"), 1)
            XCTAssertEqual(try count(db, "id LIKE 'dose:repeat-%'", table: "pk_dose_captures"), tap)
        }
    }

    func testUndoCapturedMealTakesOnlyItsTypedCaffeine() throws {
        try checkMealUndo(caffeine: "80", retry: false)
    }

    func testUndoPlainUnweighedMealAfterRefusal() throws {
        try checkMealUndo(caffeine: "", retry: true)
    }

    func testUndoAfterRetryingOnlyTheCapturedCaffeine() throws {
        try checkMealUndo(caffeine: "80", retry: true)
    }

    private func checkMealUndo(caffeine: String, retry: Bool) throws {
        app.launch()
        tab("More")
        setDemo(false)
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 30))
        let food = try XCTUnwrap(waitForLiveDatabase())
        let journal = try XCTUnwrap(biohackDatabase())
        let name = "uitest-meal-\(UUID().uuidString.prefix(6))"
        let undo = app.buttons["Undo, Logged \(name)"]
        func meals() throws -> Set<String> { try savedIDs(food, table: "foodLogEntry") }
        func doses() throws -> Set<String> { try savedIDs(journal, table: "dose_logs") }

        // The fixed clock makes this earlier capture indistinguishable by name, time or amount.
        if !retry {
            try capture(name: name, kcal: "460", caffeine: caffeine)
            XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15))
            XCTAssertTrue(poll { !undo.exists })
            XCTAssertEqual(try count(food, "name = '\(name)'"), 1)
            XCTAssertEqual(try count(journal, "dose_amount = 80", table: "dose_logs"), 1)
        }
        let originalMeals = try meals()
        let originalDoses = try doses()
        let lock = retry ? try Lock(caffeine.isEmpty ? food : journal, writerOnly: true) : nil
        defer { lock?.release() }
        try capture(name: name, kcal: "460", caffeine: caffeine)
        var partial: Set<String>?
        if let lock {
            XCTAssertTrue(app.staticTexts["capture.error"].waitForExistence(timeout: 20))
            XCTAssertFalse(undo.exists)
            XCTAssertEqual(try doses(), originalDoses)
            let saved = try meals().subtracting(originalMeals)
            XCTAssertEqual(saved.count, caffeine.isEmpty ? 0 : 1)
            if !caffeine.isEmpty { partial = saved }
            lock.release()
            let retryButton = app.buttons["capture.log"]
            XCTAssertEqual(retryButton.label, caffeine.isEmpty ? "Log 460 kcal" : "Retry caffeine (80 mg)")
            retryButton.tap()
        }
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15))
        let added = try meals().subtracting(originalMeals)
        XCTAssertEqual(added.count, 1)
        if let partial { XCTAssertEqual(added, partial) }
        let mealID = try XCTUnwrap(added.first)
        XCTAssertEqual(try count(food, "id = '\(mealID)' AND name = '\(name)' AND grams IS NULL"), 1)
        let logged = try XCTUnwrap(scalar(food, "SELECT loggedAt FROM foodLogEntry WHERE id = '\(mealID)'"))
        let addedDoses = try doses().subtracting(originalDoses)
        XCTAssertEqual(addedDoses.count, caffeine.isEmpty ? 0 : 1)
        if !caffeine.isEmpty {
            let doseID = try XCTUnwrap(addedDoses.first)
            XCTAssertEqual(doseID, "meal-caff-" + mealID.dropFirst("meal-".count))
            XCTAssertEqual(try count(journal, "id = '\(doseID)' AND dose_amount = 80 AND takenAt = \(logged)", table: "dose_logs"), 1)
        }
        XCTAssertTrue(poll { undo.exists && undo.isHittable }, "No actionable receipt for the saved meal")
        undo.tap()
        XCTAssertTrue(poll { try meals() == originalMeals && doses() == originalDoses })
        XCTAssertTrue(poll { !undo.exists })
    }

    private func savedIDs(_ path: String, table: String) throws -> Set<String> {
        var db: OpaquePointer?
        guard sqlite3_open_v2(path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK else {
            throw NSError(domain: "sqlite", code: 1)
        }
        defer { sqlite3_close(db) }
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, "SELECT id FROM \(table)", -1, &statement, nil) == SQLITE_OK else {
            throw NSError(domain: "sqlite", code: 2)
        }
        defer { sqlite3_finalize(statement) }
        var ids = Set<String>()
        while true {
            switch sqlite3_step(statement) {
            case SQLITE_ROW: ids.insert(String(cString: sqlite3_column_text(statement, 0)))
            case SQLITE_DONE: return ids
            default: throw NSError(domain: "sqlite", code: 3)
            }
        }
    }

    /// The persistence contract on the real UI, synthetic stores only: (1) Undo while the dose store's writer is held
    /// fails visibly and keeps its receipt across a switch away and back, then the retry removes the row; (2) a preset meal
    /// while the strap store's writer is held keeps the sheet open with an error and writes nothing, then the retry stores
    /// one row; (3) 50,000 kcal with caffeine is refused with no caffeine; and a meal whose caffeine fails says so, then
    /// "Retry caffeine" stores the caffeine without a second meal.
    func testFailedWritesStayVisibleAndRetryable() throws {
        continueAfterFailure = false
        app.launch()
        tab("More")
        setDemo(false)
        tab("Today")
        let strap = try XCTUnwrap(waitForLiveDatabase(), "the live whoop.sqlite never appeared")
        let biohack = try XCTUnwrap(biohackDatabase(), "the live goose_biohack.sqlite never appeared")
        let errorLine = app.descendants(matching: .any).matching(identifier: "write.error").firstMatch
        func undoButton() -> XCUIElement { app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'undo.'")).firstMatch }

        // (1) Undo under a held writer lock on goose_biohack.sqlite.
        tab("Doses")
        XCTAssertTrue(app.descendants(matching: .any)["doses.onBoard"].waitForExistence(timeout: 30))
        let mg = String(format: "273.%03d", Int.random(in: 1...999))
        let row = "dose_amount = \(mg)"
        try quickLog(mg)
        XCTAssertTrue(poll { try self.count(biohack, row, table: "dose_logs") == 1 }, "the 273 mg dose was not stored")
        XCTAssertTrue(revealOnDosesPage(in: app, undoButton(), timeout: 10))
        let failedReceipt = undoButton().identifier
        let doseLock = try Lock(biohack, writerOnly: true)
        addTeardownBlock { doseLock.release() }
        undoButton().tap()
        XCTAssertTrue(revealOnDosesPage(in: app, errorLine, timeout: 20), "the failed Undo said nothing")
        doseLock.release()
        XCTAssertTrue(undoButton().exists, "the receipt was consumed by a failed Undo")
        XCTAssertEqual(undoButton().identifier, failedReceipt)
        XCTAssertEqual(try count(biohack, row, table: "dose_logs"), 1)
        attach("persist-undo-failed")
        tab("More")
        setDemo(true)
        tab("Doses")
        XCTAssertTrue(revealOnDosesPage(in: app, app.buttons["doses.repeat"], timeout: 15))
        XCTAssertFalse(errorLine.exists, "a live error showed on demo")
        tab("More")
        setDemo(false)
        tab("Doses")
        XCTAssertTrue(app.descendants(matching: .any)["doses.onBoard"].waitForExistence(timeout: 30))
        XCTAssertTrue(revealOnDosesPage(in: app, undoButton(), timeout: 10), "the receipt was lost across the switch")
        XCTAssertEqual(undoButton().identifier, failedReceipt)
        XCTAssertTrue(revealOnDosesPage(in: app, errorLine, timeout: 5), "the live error was lost across the switch")
        _ = revealOnDosesPage(in: app, undoButton(), timeout: 5)
        undoButton().tap()
        XCTAssertTrue(poll { try self.count(biohack, row, table: "dose_logs") == 0 }, "the retried Undo did not remove the row")
        XCTAssertTrue(poll { !errorLine.exists && !undoButton().exists }, "the receipt or error outlived a confirmed Undo")
        attach("persist-undo-retried")

        // (2) A preset meal under a held writer lock on whoop.sqlite.
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 15))
        let bowls = try count(strap, "name = 'Chicken rice bowl'")
        openJournalCapture(in: app, mode: "meal")
        let oat = app.buttons["Oat porridge"]
        XCTAssertTrue(oat.waitForExistence(timeout: 5))
        let chicken = app.buttons["Chicken rice bowl"]
        let rightEdge = app.windows.firstMatch.frame.maxX - 8
        for _ in 0..<5 {
            if chicken.exists && chicken.frame.maxX < rightEdge && chicken.isHittable { break }
            let start = app.windows.firstMatch.coordinate(withNormalizedOffset: CGVector(dx: 0.85, dy: 0)).withOffset(CGVector(dx: 0, dy: oat.frame.midY))
            start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: -200, dy: 0)))
        }
        XCTAssertTrue(chicken.waitForExistence(timeout: 5))
        chicken.tap()
        let mealLock = try Lock(strap, writerOnly: true)
        app.buttons["capture.log"].tap()
        XCTAssertTrue(app.staticTexts["capture.error"].waitForExistence(timeout: 20), "the failed meal said nothing")
        mealLock.release()
        XCTAssertTrue(app.buttons["capture.log"].exists, "the sheet closed on a failed save")
        XCTAssertEqual(try count(strap, "name = 'Chicken rice bowl'"), bowls)
        attach("persist-meal-failed")
        app.buttons["capture.log"].tap()
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15))
        XCTAssertEqual(try count(strap, "name = 'Chicken rice bowl'"), bowls + 1)

        // (3) 50,000 kcal with 137 mg caffeine: refused, and no caffeine.
        let huge = "uitest-huge-\(UUID().uuidString.prefix(6))"
        let hugeMg = String(format: "137.%03d", Int.random(in: 1...999))
        try capture(name: huge, kcal: "50000", caffeine: hugeMg, expectRefusal: true)
        XCTAssertTrue(app.staticTexts["capture.error"].waitForExistence(timeout: 10), "the refused meal said nothing")
        XCTAssertEqual(try count(strap, "name = '\(huge)'"), 0)
        XCTAssertEqual(try count(biohack, "dose_amount = \(hugeMg)", table: "dose_logs"), 0)
        attach("persist-meal-refused")
        if app.buttons["capture.log.close"].firstMatch.exists { app.buttons["capture.log.close"].firstMatch.tap() }
        else if app.buttons["sheet.close"].firstMatch.exists { app.buttons["sheet.close"].firstMatch.tap() }
        else if app.buttons["Close"].firstMatch.exists { app.buttons["Close"].firstMatch.tap() }
        else { app.buttons["Cancel"].firstMatch.tap() }
        let discardRefused = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Discard'")).firstMatch
        if discardRefused.waitForExistence(timeout: 1.5) && discardRefused.isHittable { discardRefused.tap() }

        // Partial: the meal stores, its caffeine cannot; Retry caffeine stores only the caffeine.
        let part = "uitest-partial-\(UUID().uuidString.prefix(6))"
        let partMg = String(format: "91.%03d", Int.random(in: 1...999))
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 10))
        let caffeineLock = try Lock(biohack, writerOnly: true)
        try capture(name: part, kcal: "400", caffeine: partMg)
        XCTAssertTrue(app.staticTexts["capture.error"].waitForExistence(timeout: 20), "the partial save said nothing")
        caffeineLock.release()
        XCTAssertTrue(app.buttons["capture.log"].label.hasPrefix("Retry caffeine ("), "the retry does not name its amount")
        XCTAssertEqual(try count(strap, "name = '\(part)'"), 1)
        XCTAssertEqual(try count(biohack, "dose_amount = \(partMg)", table: "dose_logs"), 0)
        attach("persist-partial")
        app.buttons["capture.log"].tap()
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15))
        XCTAssertTrue(poll { try self.count(biohack, "dose_amount = \(partMg)", table: "dose_logs") == 1 })
        XCTAssertEqual(try count(strap, "name = '\(part)'"), 1, "the caffeine retry wrote the meal again")

        _ = try count(strap, "name IN ('\(part)', 'Chicken rice bowl')", delete: true)
        _ = try count(biohack, "dose_amount = \(partMg)", table: "dose_logs", delete: true)
    }

    /// The capture draft is frozen into one submission on Log: (1) clearing the caffeine while the save is pending and
    /// (2) changing it after a partial save both leave the field as submitted, the retry names the submitted amount, a
    /// second failure keeps the caffeine-only retry, and the retry stores exactly one meal and one dose of that amount at
    /// the meal's own timestamp. After a full rejection the draft is editable again and the corrected meal saves once.
    func testCaptureDraftIsFrozenThroughPartialRetry() throws {
        continueAfterFailure = false
        app.launch()
        tab("More")
        setDemo(false)
        tab("Today")
        let strap = try XCTUnwrap(waitForLiveDatabase(), "the live whoop.sqlite never appeared")
        let biohack = try XCTUnwrap(biohackDatabase(), "the live goose_biohack.sqlite never appeared")
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 30))

        let name = "uitest-frozen-\(UUID().uuidString.prefix(6))"
        let mg = String(format: "79.%02d", Int.random(in: 11...99))
        let log = app.buttons["capture.log"]
        let caffeineField = app.textFields["capture.caffeine"]
        func revealCaffeine() { reveal(caffeineField) }
        /// Tries to change the field the way a person would; a frozen field takes no focus, so nothing is typed.
        func attemptEdit(_ text: String) {
            revealCaffeine()
            caffeineField.tap()
            if app.keyboards.element.exists {
                caffeineField.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 8) + text)
            }
        }

        let lock = try Lock(biohack, writerOnly: true)
        try capture(name: name, kcal: "460", caffeine: mg)
        // (1) While the save is pending: Log is off and clearing the caffeine does nothing.
        XCTAssertFalse(log.isEnabled, "Log was enabled during a pending save")
        attemptEdit("")
        XCTAssertFalse(caffeineField.isEnabled, "the caffeine field was editable during a pending save")
        XCTAssertEqual(caffeineField.value as? String, mg)
        attach("frozen-pending-edit")
        XCTAssertTrue(app.staticTexts["capture.error"].waitForExistence(timeout: 20), "the partial save said nothing")
        XCTAssertTrue(poll { log.label == "Retry caffeine (\(mg) mg)" && log.isEnabled }, "retry does not name \(mg) mg: \(log.label)")
        XCTAssertTrue(app.staticTexts["capture.retryInfo"].exists)
        XCTAssertEqual(try count(strap, "name = '\(name)'"), 1)
        // (2) After the partial save: editing the caffeine to 82 does nothing.
        attemptEdit("82")
        XCTAssertFalse(caffeineField.isEnabled)
        XCTAssertEqual(caffeineField.value as? String, mg)
        XCTAssertEqual(log.label, "Retry caffeine (\(mg) mg)")
        attach("frozen-partial-edit")
        // A second failure (lock still held) keeps the caffeine-only retry.
        log.tap()
        XCTAssertTrue(poll { !log.isEnabled }, "the retry did not start")
        XCTAssertTrue(poll { log.isEnabled }, "the retry never finished")
        XCTAssertTrue(app.staticTexts["capture.error"].exists)
        XCTAssertEqual(log.label, "Retry caffeine (\(mg) mg)")
        XCTAssertEqual(try count(strap, "name = '\(name)'"), 1)
        XCTAssertEqual(try count(biohack, "dose_amount = \(mg)", table: "dose_logs"), 0)
        lock.release()
        log.tap()
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15), "the retry did not close the sheet")
        let loggedAt = try XCTUnwrap(scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE name = '\(name)'"))
        XCTAssertTrue(poll { try self.count(biohack, "dose_amount = \(mg)", table: "dose_logs") == 1 })
        XCTAssertEqual(try count(biohack, "dose_amount = \(mg) AND takenAt = \(loggedAt)", table: "dose_logs"), 1,
                       "the retried dose is not at the meal's own timestamp")
        XCTAssertEqual(try count(biohack, "dose_amount IN (82, 0)", table: "dose_logs"), 0)
        XCTAssertEqual(try count(strap, "name = '\(name)'"), 1, "the meal was written twice")

        // A full rejection hands the draft back: correct 50,000 to 500 and it saves once.
        let fixed = "uitest-fixed-\(UUID().uuidString.prefix(6))"
        try capture(name: fixed, kcal: "50000", caffeine: "", expectRefusal: true)
        XCTAssertTrue(app.staticTexts["capture.error"].waitForExistence(timeout: 10))
        XCTAssertEqual(log.label, "Log")
        XCTAssertEqual(try count(strap, "name = '\(fixed)'"), 0)
        let kcalField = app.textFields["capture.kcal"]
        reveal(kcalField)
        XCTAssertTrue(kcalField.isEnabled, "the draft stayed frozen after a full rejection")
        kcalField.tap()
        kcalField.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 2))
        dismissCaptureKeyboard()
        XCTAssertEqual(kcalField.value as? String, "500")
        XCTAssertTrue(poll { log.isEnabled && !self.app.staticTexts["capture.error"].exists })
        attach("frozen-rejected-corrected")
        log.tap()
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "capture.log", timeout: 15))
        XCTAssertEqual(try count(strap, "name = '\(fixed)' AND totals LIKE '%\"energy_kcal\":500%'"), 1)

        // DC-P3FBW-537: Kill after the first meal write while caffeine is blocked, reopen, and verify the original meal
        // quantities remain stored once and settling the single caffeine dose produces exactly one meal and one dose.
        let killName = "uitest-kill-\(UUID().uuidString.prefix(6))"
        let killMg = String(format: "84.%02d", Int.random(in: 11...99))
        // Abort the dose transaction at its receipt. A whole-journal lock would also block the durable
        // recovery record that the next process needs to finish this submission.
        try execute(biohack, """
            CREATE TRIGGER fail_meal_caffeine BEFORE INSERT ON pk_intake_recovery
            WHEN NEW.id LIKE 'stackReceipt:log:meal-caff-%' BEGIN SELECT RAISE(ABORT, 'fixture dose unavailable'); END
            """)
        try capture(name: killName, kcal: "480", caffeine: killMg)
        XCTAssertTrue(app.staticTexts["capture.error"].waitForExistence(timeout: 20), "partial save before kill did not report")
        XCTAssertEqual(try count(strap, "name = '\(killName)' AND totals LIKE '%\"energy_kcal\":480%'"), 1)
        XCTAssertEqual(try count(biohack, "dose_amount = \(killMg)", table: "dose_logs"), 0)
        XCTAssertEqual(log.label, "Retry caffeine (\(killMg) mg)")
        XCTAssertEqual(try count(biohack, "id GLOB 'food_sync_*'", table: "pk_intake_recovery"), 1)
        let original = try XCTUnwrap(scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE name = '\(killName)'"))
        attach("frozen-before-kill")
        app.terminate()
        try execute(biohack, "DROP TRIGGER fail_meal_caffeine")

        app.launch()
        tab("Food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 30))
        // Original meal quantities survive relaunch stored once with zero duplicate rows.
        let persistedLoggedAt = try XCTUnwrap(scalar(strap, "SELECT loggedAt FROM foodLogEntry WHERE name = '\(killName)'"))
        XCTAssertEqual(try count(strap, "name = '\(killName)' AND totals LIKE '%\"energy_kcal\":480%'"), 1)
        XCTAssertEqual(persistedLoggedAt, original)
        XCTAssertTrue(poll { try self.count(biohack, "dose_amount = \(killMg)", table: "dose_logs") == 1 })
        XCTAssertEqual(try count(biohack, "dose_amount = \(killMg) AND takenAt = \(original) AND id LIKE 'meal-caff-%'", table: "dose_logs"), 1)
        XCTAssertTrue(poll { try self.count(biohack, "id GLOB 'food_sync_*'", table: "pk_intake_recovery") == 0 })
        XCTAssertGreaterThan(persistedLoggedAt, 0)
        XCTAssertEqual(try count(strap, "name = '\(killName)'"), 1)
        attach("frozen-after-reopen")

        _ = try count(strap, "name IN ('\(name)', '\(fixed)', '\(killName)')", delete: true)
        _ = try count(biohack, "dose_amount IN (\(mg), \(killMg))", table: "dose_logs", delete: true)
    }

    /// The first read may still show the import. Leave Today in front until the Sample rebuild
    /// publishes both the calculated Dec 22 score and its recalculated Dec 15–21 comparison.
    func testSampleStrainRefreshesInPlaceAfterLaunchRebuild() {
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        let tile = app.buttons["today.vital.strain"]
        XCTAssertTrue(tile.waitForExistence(timeout: 20))
        let date = app.buttons["date.label"].label
        let calculated = "Strain, 2.6, minus 7.6 against 7 days"
        let updated = XCTNSPredicateExpectation(predicate: NSPredicate(format: "label == %@", calculated), object: tile)
        XCTAssertEqual(XCTWaiter.wait(for: [updated], timeout: 45), .completed, tile.label)
        XCTAssertFalse(app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'Being worked out again'")).firstMatch.exists)
        XCTAssertEqual(app.buttons["date.label"].label, date)

        tab("Trends")
        let chart = app.descendants(matching: .any)["trends.chart"].firstMatch
        XCTAssertTrue(chart.staticTexts["2.6/21 · so far · From your strap"].waitForExistence(timeout: 15))
        XCTAssertTrue(date.names(app.buttons["date.label"].label))
        tab("Today")
        XCTAssertTrue(tile.waitForExistence(timeout: 15))
        XCTAssertEqual(tile.label, calculated)
    }

    /// Strain units against the reviewer's matched fixture (synthetic dailyMetric rows written straight into the live
    /// `whoop.sqlite`): stored effort 7 (yesterday) and 12 (today) show as Android's Day Strain 1.5 and 2.5
    /// in Today Telemetry, for today and for the selected day. Trends carries that same selected day.
    func testLiveStrainShowsAndroidDayStrainOnTodayAndPreservesTheDayInTrends() throws {
        continueAfterFailure = false
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .current
        let now = try XCTUnwrap(calendar.date(from: DateComponents(year: 2026, month: 12, day: 17, hour: 12, minute: 0, second: 0)))
        app.launchArguments = install + ["-GOOSE_UITEST_NOW_EPOCH", "\(Int(now.timeIntervalSince1970))"]
        let iso = { (d: Date) in d.formatted(Date.ISO8601FormatStyle(timeZone: .current).year().month().day()) }
        let today = iso(now), yesterday = iso(calendar.date(byAdding: .day, value: -1, to: now)!)

        app.launch()
        tab("More")
        setDemo(false)
        tab("Today")
        let db = try XCTUnwrap(waitForLiveDatabase(), "the live whoop.sqlite never appeared")
        app.terminate()
        let columns = "deviceId, day, totalSleepMin, restingHr, avgHrv, recovery, strain"
        try execute(db, "INSERT OR REPLACE INTO dailyMetric (\(columns)) VALUES "
                    + "('my-whoop', '\(yesterday)', 380, 62, 41, 42, 7), ('my-whoop', '\(today)', 485, 51, 83, 84, 12)")

        app.launch()
        tab("Today")
        assertTelemetryStrain("2.5", raw: "12.0")
        attach("strain-today")
        app.buttons["date.prev"].tap()
        assertTelemetryStrain("1.5", raw: "7.0")
        let date = app.buttons["date.label"].label
        attach("strain-today-yesterday")

        tab("Trends")
        let chart = app.descendants(matching: .any).matching(identifier: "trends.chart").firstMatch
        XCTAssertTrue(chart.waitForExistence(timeout: 15))
        XCTAssertTrue(date.names(app.buttons["date.label"].label), "Trends is not on Today's day: \(app.buttons["date.label"].label)")
        let window = app.buttons["trends.window.21"]
        XCTAssertTrue(window.waitForExistence(timeout: 5) && window.isSelected)
        XCTAssertEqual(window.label, "21 days")
        let hrv = chart.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'trends.plot.' AND label == 'HRV'")).firstMatch
        XCTAssertTrue(hrv.waitForExistence(timeout: 5), "HRV lane missing on Trends")
        XCTAssertTrue(poll { (hrv.value as? String)?.contains("41 ms") == true }, "HRV on \(date): \(String(describing: hrv.value))")
        attach("strain-selected-day-in-trends")

        try execute(db, "DELETE FROM dailyMetric WHERE deviceId = 'my-whoop' AND day IN ('\(yesterday)', '\(today)')")
    }

    /// A Day Strain tie (effort 25 becomes 5.25) is rounded to 5.3 in Telemetry.
    /// The seven-day aggregate keeps the matching rounding proof in GooseStrainUnitsTests.
    func testStrainHalfTieRoundsLikeAndroidInTodayTelemetry() throws {
        continueAfterFailure = false
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .current
        let now = try XCTUnwrap(calendar.date(from: DateComponents(year: 2026, month: 12, day: 17, hour: 12, minute: 0, second: 0)))
        app.launchArguments = install + ["-GOOSE_UITEST_NOW_EPOCH", "\(Int(now.timeIntervalSince1970))"]
        let day = calendar.date(byAdding: .day, value: -3, to: now)!
            .formatted(Date.ISO8601FormatStyle(timeZone: .current).year().month().day())

        app.launch()
        tab("More")
        setDemo(false)
        tab("Today")
        let db = try XCTUnwrap(waitForLiveDatabase(), "the live whoop.sqlite never appeared")
        app.terminate()
        try execute(db, "DELETE FROM dailyMetric WHERE deviceId = 'my-whoop'")
        try execute(db, "INSERT INTO dailyMetric (deviceId, day, strain) VALUES ('my-whoop', '\(day)', 25)")

        app.launch()
        tab("Today")
        XCTAssertTrue(app.buttons["date.prev"].waitForExistence(timeout: 15))
        for _ in 0..<3 { app.buttons["date.prev"].tap() }
        assertTelemetryStrain("5.3", raw: "5.2")
        attach("strain-half-tie")

        try execute(db, "DELETE FROM dailyMetric WHERE deviceId = 'my-whoop' AND day = '\(day)'")
    }

    private func assertTelemetryStrain(_ value: String, raw: String) {
        let tile = app.buttons["today.vital.strain"]
        XCTAssertTrue(tile.waitForExistence(timeout: 15), "Today Strain tile missing")
        let expected = NSPredicate(format: "label CONTAINS %@", value)
        XCTAssertTrue(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: expected, object: tile)], timeout: 15) == .completed,
                      "Today Strain tile does not show Day Strain \(value): \(tile.label)")
        XCTAssertFalse(tile.label.contains(raw), "Today Strain tile rounded wrong: \(tile.label)")
    }

    // MARK: Helpers

    /// One test-owned statement against a synthetic store.
    private func execute(_ path: String, _ sql: String) throws {
        var db: OpaquePointer?
        guard sqlite3_open(path, &db) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 1) }
        defer { sqlite3_close(db) }
        sqlite3_busy_timeout(db, 5_000)
        guard sqlite3_exec(db, sql, nil, nil, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 4) }
    }

    /// One integer from a test-owned query.
    private func scalar(_ path: String, _ sql: String) throws -> Int? {
        var db: OpaquePointer?
        guard sqlite3_open(path, &db) == SQLITE_OK else { return nil }
        defer { sqlite3_close(db) }
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK else { return nil }
        defer { sqlite3_finalize(statement) }
        return sqlite3_step(statement) == SQLITE_ROW ? Int(sqlite3_column_int64(statement, 0)) : nil
    }

    private func capture(name: String, kcal: String, caffeine: String, expectRefusal: Bool = false) throws {
        openJournalCapture(in: app, mode: "meal")
        let nameField = app.textFields["capture.name"]
        XCTAssertEqual(app.buttons.matching(identifier: "capture.log").count, 1)
        reveal(nameField)
        nameField.tap()
        nameField.typeText(name)
        dismissCaptureKeyboard()
        XCTAssertEqual(nameField.value as? String, name)
        let kcalField = app.textFields["capture.kcal"]
        reveal(kcalField)
        kcalField.tap()
        kcalField.typeText(kcal)
        dismissCaptureKeyboard()
        XCTAssertEqual(kcalField.value as? String, kcal)
        if !caffeine.isEmpty {
            let options = app.buttons["capture.options"]
            reveal(options)
            options.tap()
            let field = app.textFields["capture.caffeine"]
            reveal(field)
            field.tap()
            field.typeText(caffeine)
            dismissCaptureKeyboard()
            XCTAssertEqual(field.value as? String, caffeine)
        }
        XCTAssertFalse(app.staticTexts["capture.stale"].exists)
        let log = app.buttons["capture.log"]
        if expectRefusal {
            XCTAssertFalse(log.isEnabled)
            XCTAssertTrue(app.staticTexts["capture.error"].label.contains("20,000"))
            return
        }
        XCTAssertTrue(poll { log.isEnabled && log.isHittable })
        log.tap()
    }

    private var captureViewport: CGRect {
        let scroll = app.scrollViews["sheet.scroll"].firstMatch
        if scroll.exists && !scroll.frame.isEmpty { return scroll.frame }
        let zone = app.descendants(matching: .any)["capture.zone2"].firstMatch
        if zone.exists && !zone.frame.isEmpty { return zone.frame }
        return app.windows.firstMatch.frame.insetBy(dx: 0, dy: 140)
    }

    private func reveal(_ control: XCUIElement) {
        XCTAssertTrue(app.scrollViews["sheet.scroll"].firstMatch.waitForExistence(timeout: 5))
        for _ in 0..<10 {
            let vp = captureViewport
            if control.exists && control.isHittable && vp.contains(control.frame) { break }
            scrollCaptureControls(up: !control.exists || control.frame.midY >= vp.midY)
        }
        XCTAssertTrue(control.exists && control.isHittable, "Unreachable capture control: \(control)")
    }

    private func scrollCaptureControls(up: Bool) {
        let frame = captureViewport
        let origin = app.windows.firstMatch.coordinate(withNormalizedOffset: CGVector(dx: 0, dy: 0))
        let travel = min(frame.height - 24, 220)
        guard travel > 0 else { return }
        let start = origin.withOffset(CGVector(dx: 6, dy: up ? frame.maxY - 12 : frame.minY + 12))
        start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: up ? -travel : travel)),
                    withVelocity: .slow, thenHoldForDuration: 0.1)
    }

    private func dismissCaptureKeyboard() {
        let done = app.buttons["entry.keyboardDone"]
        let keyboard = app.keyboards.firstMatch
        guard poll(captureKeyboardSettled(in: app)) else { return XCTFail("The keyboard and Done did not settle") }
        done.tap()
        XCTAssertTrue(poll { !keyboard.exists && !done.exists })
    }

    private func quickLog(_ amount: String) throws {
        openJournalCapture(in: app, mode: "dose")
        pickQuickLogCompound(in: app, named: "Caffeine")
        typeQuickLogFigure(in: app, amount: amount)
        XCTAssertFalse(app.staticTexts["quickLog.stale"].exists)
        let commit = quickLogCommitButton(in: app)
        XCTAssertTrue(poll { commit.exists && commit.isEnabled && commit.isHittable }, "Quick log commit button did not enable")
        commit.tap()
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "quickLog.commit", timeout: 10), "the Quick log sheet did not close")
    }

    private func poll(_ ok: () throws -> Bool) -> Bool {
        for _ in 0..<50 {
            if (try? ok()) == true { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        }
        return false
    }

    /// Probe only this test's temporary installation, including on relaunch.
    private func database(_ name: String) -> String? {
        let apps = URL(fileURLWithPath: NSHomeDirectory()).deletingLastPathComponent()
        return (try? FileManager.default.contentsOfDirectory(at: apps, includingPropertiesForKeys: nil))?
            .map { $0.appendingPathComponent("tmp/goose-uitest-cold-\(token)/\(name)").path }
            .first { FileManager.default.fileExists(atPath: $0) }
    }

    private func biohackDatabase() -> String? { database("goose_biohack.sqlite") }
    private func waitForLiveDatabase() -> String? { database("whoop.sqlite") }

    private func recoverLockedLaunchAndEnterSample(_ path: String) throws {
        let lock = try Lock(path)
        app.launch()
        let retry = app.buttons["arrival.retry"]
        XCTAssertTrue(retry.waitForExistence(timeout: 30))
        XCTAssertFalse(app.buttons["tab.more"].exists || app.setupConsent.exists)
        lock.release()
        retry.tap()
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 30))
        tab("More")
        setDemo(true)
    }

    private func leaveSampleWhileLocked(_ path: String, segment: String) throws {
        let barrier = try LiveReadBarrier(path)
        app.leaveSample()
        let retry = app.buttons["arrival.retry"]
        let journal = app.buttons["tab.journal"]
        let choice = app.buttons["journal.segment.\(segment.lowercased())"]
        let actions = [app.buttons["food.repeat"], app.buttons["doses.repeat"], app.buttons["capture.bar"], GooseTodayPage(app: app).take]
        var stale: [String] = []
        let until = Date().addingTimeInterval(3)
        repeat {
            // If the shell comes back early, exercise the exposed segment during the lock.
            if journal.exists && journal.isHittable && !journal.isSelected { journal.tap() }
            if choice.exists && choice.isHittable && !choice.isSelected { choice.tap() }
            for action in actions where action.exists && action.isEnabled {
                stale.append(action.identifier)
                if action.isHittable { action.tap() }
            }
            if quickLogCommitButton(in: app).exists, app.buttons["sheet.close"].exists { app.buttons["sheet.close"].tap() }
        } while Date() < until
        XCTAssertTrue(retry.waitForExistence(timeout: 20), "live presence did not encounter the held read lock")
        XCTAssertFalse(journal.exists || app.setupConsent.exists)
        attach("\(segment.lowercased())-switching-locked")
        barrier.release()
        XCTAssertTrue(stale.isEmpty, "stale actions available during Sample exit: \(stale)")
        retry.tap()
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 30))
        XCTAssertFalse(app.sampleMark.exists)
        tab(segment)
    }

    /// A dock door by its title. `Doses` and `Food` are Journal's two segments: Journal's door, then its switch.
    private func tab(_ title: String) {
        let segment = ["Doses", "Food"].contains(title)
        let doorId = segment ? "tab.journal" : "tab.\(title.lowercased())"
        let button = app.buttons[doorId]
        if !button.exists && !button.waitForExistence(timeout: 2) && app.setupConsent.waitForExistence(timeout: 5) {
            app.acceptSetupAndSkip()
        }
        XCTAssertTrue(button.exists || button.waitForExistence(timeout: 10), title)
        if !(segment && button.isSelected) { button.tap() }
        guard segment else { return }
        let choice = app.buttons["journal.segment.\(title.lowercased())"]
        if !(choice.exists && choice.isHittable) { scrollDosesPageToTop(in: app) }
        XCTAssertTrue(choice.exists || choice.waitForExistence(timeout: 10), title)
        if !choice.isSelected { choice.tap() }
    }

    private func setDemo(_ on: Bool) {
        app.setSample(on)
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 20), "no pages after the switch")
        XCTAssertEqual(app.sampleMark.exists, on, "The reopened pages show the wrong source")
    }

    /// The live WAL pool remains open behind Sample. BEGIN EXCLUSIVE would still allow
    /// a snapshot read, so take SQLite's shared-memory locks via its own VFS from the
    /// runner process. No database bytes, journal mode or app settings are changed.
    private final class LiveReadBarrier {
        private var db: OpaquePointer?
        private let file: UnsafeMutablePointer<sqlite3_file>

        init(_ path: String) throws {
            var opened: OpaquePointer?
            var main: UnsafeMutablePointer<sqlite3_file>?
            guard sqlite3_open_v2(path, &opened, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK,
                  sqlite3_exec(opened, "SELECT count(*) FROM foodLogEntry", nil, nil, nil) == SQLITE_OK,
                  sqlite3_file_control(opened, "main", SQLITE_FCNTL_FILE_POINTER, &main) == SQLITE_OK,
                  let main, let lock = main.pointee.pMethods?.pointee.xShmLock else {
                sqlite3_close(opened)
                throw NSError(domain: "WAL snapshot lock unavailable", code: 1)
            }
            let result = lock(main, 0, SQLITE_SHM_NLOCK, SQLITE_SHM_LOCK | SQLITE_SHM_EXCLUSIVE)
            guard result == SQLITE_OK else {
                sqlite3_close(opened)
                throw NSError(domain: "WAL snapshot lock", code: Int(result))
            }
            file = main
            db = opened
        }

        func release() {
            guard let db else { return }
            _ = file.pointee.pMethods?.pointee.xShmLock?(file, 0, SQLITE_SHM_NLOCK, SQLITE_SHM_UNLOCK | SQLITE_SHM_EXCLUSIVE)
            sqlite3_close(db)
            self.db = nil
        }

        deinit { release() }
    }

    /// Rows in `foodLogEntry` matching `condition` (or deletes them). Fixed, test-owned literals only.
    private func count(_ path: String, _ condition: String, table: String = "foodLogEntry", delete: Bool = false) throws -> Int {
        var db: OpaquePointer?
        guard sqlite3_open(path, &db) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 1) }
        defer { sqlite3_close(db) }
        sqlite3_busy_timeout(db, 5_000)
        let sql = delete ? "DELETE FROM \(table) WHERE \(condition)" : "SELECT count(*) FROM \(table) WHERE \(condition)"
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK else { throw NSError(domain: "sqlite", code: 2) }
        defer { sqlite3_finalize(statement) }
        let step = sqlite3_step(statement)
        guard step == (delete ? SQLITE_DONE : SQLITE_ROW) else { throw NSError(domain: "sqlite", code: Int(step)) }
        return step == SQLITE_ROW ? Int(sqlite3_column_int(statement, 0)) : 0
    }

    /// An exclusive lock on the live store in exclusive locking mode, so even the app's reads wait on it (in WAL mode a
    /// plain `BEGIN EXCLUSIVE` still lets readers through, and the live page would load at once).
    private final class Lock {
        private var db: OpaquePointer?
        /// `writerOnly`: a plain `BEGIN IMMEDIATE`, as a contending writer would hold it; reads still go through.
        init(_ path: String, writerOnly: Bool = false) throws {
            let sql = writerOnly ? "BEGIN IMMEDIATE"
                : "PRAGMA locking_mode = EXCLUSIVE; BEGIN EXCLUSIVE; SELECT count(*) FROM foodLogEntry;"
            var opening: OpaquePointer?
            let opened = sqlite3_open_v2(path, &opening, SQLITE_OPEN_READWRITE, nil)
            if opened == SQLITE_OK { sqlite3_busy_timeout(opening, 5_000) }
            let locked = opened == SQLITE_OK ? sqlite3_exec(opening, sql, nil, nil, nil) : opened
            guard locked == SQLITE_OK else {
                let message = String(cString: sqlite3_errmsg(opening))
                sqlite3_close(opening)
                throw NSError(domain: "sqlite", code: Int(locked), userInfo: [NSLocalizedDescriptionKey: message])
            }
            db = opening
        }
        func release() {
            guard db != nil else { return }
            sqlite3_exec(db, "COMMIT", nil, nil, nil)
            sqlite3_close(db)
            db = nil
        }
        deinit { if db != nil { release() } }
    }

    private func attach(_ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }
}
