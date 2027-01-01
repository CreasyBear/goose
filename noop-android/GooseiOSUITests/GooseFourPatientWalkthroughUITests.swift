import XCTest

/// Strict, complete real-root 4-patient walkthrough across all Doop & WHOOP flows via `-GOOSE_PATIENT_SEED`.
/// NEVER silently skips a missing screen: every route asserts its unique `screen.*` identifier before capture.
/// Enforces zero cross-patient / mockup leakage on Patients B, C, and WHOOP_ONLY.
@MainActor
final class GooseFourPatientWalkthroughUITests: XCTestCase {
    private static let bannedOnNonA = [
        "Dec 14", "Dec 19", "Dec 20", "Dec 21", "02:30", "AWST",
        "86%", "PR 156", "BPC-157", "Semaglutide", "ApoB 68",
        "2110", "140 / 160", "9475%", "Post-caffeine", "Morning stack unconfirmed",
        "PK fed · −3.5h bed", "SUN MAY", "68 nights", "8 / 14", "2,200"
    ]

    private var captureRoot: URL {
        if let dir = ProcessInfo.processInfo.environment["TEST_RUNNER_GOOSE_CAPTURE_DIR"]
            ?? ProcessInfo.processInfo.environment["GOOSE_CAPTURE_DIR"], !dir.isEmpty {
            return URL(fileURLWithPath: dir, isDirectory: true)
        }
        return FileManager.default.temporaryDirectory.appendingPathComponent("goose-4p-captures", isDirectory: true)
    }

    func testStressAndHeartClocksAtStandardSize() {
        checkStressClocks(category: "UICTContentSizeCategoryL")
    }

    func testStressAndHeartClocksAtAX3() {
        checkStressClocks(category: "UICTContentSizeCategoryAccessibilityXL")
    }

    private func checkStressClocks(category: String) {
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5",
                               "-UIPreferredContentSizeCategoryName", category]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        XCTAssertTrue(GooseTodayPage(app: app).recovery.waitForExistence(timeout: 20))
        let row = app.buttons["today.row.stress"]
        revealUp(row, in: app)
        XCTAssertTrue(row.isHittable)
        row.tap()
        let measured = app.descendants(matching: .any)
            .matching(NSPredicate(format: "identifier == 'stress.mean' AND label == '1.5 of 3'")).firstMatch
        XCTAssertTrue(measured.waitForExistence(timeout: 15))
        let clocks = ["04:00", "12:30", "21:00"]
        for id in ["stress.plot", "heart.plot"] {
            let plot = app.descendants(matching: .any).matching(identifier: id).firstMatch
            guard plot.waitForExistence(timeout: 15) else { return XCTFail("Missing \(id)") }
            XCTAssertEqual(plot.value as? String, clocks.joined(separator: ", "))
            XCTAssertTrue(revealOnDosesPage(in: app, plot, timeout: 0))
            let times = plot.staticTexts.matching(NSPredicate(format: "label IN %@", clocks)).allElementsBoundByIndex
                .sorted { $0.frame.minX < $1.frame.minX }
            XCTAssertEqual(times.map(\.label), clocks, id)
            guard times.count == clocks.count else { continue }
            let frames = times.map(\.frame)
            let bounds = plot.frame.insetBy(dx: -1, dy: -1)
            for (index, frame) in frames.enumerated() {
                XCTAssertTrue(bounds.contains(frame), "\(id) \(clocks[index]) outside plot")
                XCTAssertGreaterThan(frame.width, 2 * frame.height, "\(id) wraps \(clocks[index])")
                XCTAssertFalse(frames.prefix(index).contains { $0.insetBy(dx: -4, dy: 0).intersects(frame) },
                               "\(id) crowds \(clocks[index])")
            }
            XCTAssertEqual(frames[0].minX, plot.frame.minX, accuracy: 1)
            XCTAssertEqual(frames[1].midX, (frames[0].minX + frames[2].maxX) / 2, accuracy: 1)
            XCTAssertEqual(frames[0].minY, frames[2].minY, accuracy: 1)
            if category == "UICTContentSizeCategoryL" {
                XCTAssertEqual(frames[0].minY, frames[1].minY, accuracy: 1)
            }
        }
    }

    func testPinnedSampleStressAndPacerDoNotUseLiveHeartRate() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        XCTAssertTrue(GooseTodayPage(app: app).recovery.waitForExistence(timeout: 20))
        let row = app.buttons["today.row.stress"]
        revealUp(row, in: app)
        XCTAssertTrue(row.isHittable)
        let shown = NSPredicate(format: "label CONTAINS '1.5' OR value CONTAINS '1.5'")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: shown, object: row)], timeout: 15), .completed)
        row.tap()
        let all = app.descendants(matching: .any)
        let measured = all.matching(NSPredicate(format: "identifier == 'stress.mean' AND label == '1.5 of 3'")).firstMatch
        XCTAssertTrue(measured.waitForExistence(timeout: 15))
        XCTAssertTrue(app.staticTexts["Sample · 2026-12-22 · Day-relative"].exists)
        XCTAssertTrue(app.staticTexts["540 min measured · 0 min high"].exists)
        XCTAssertTrue(app.staticTexts["Stress · 0–3"].exists)
        XCTAssertTrue(app.staticTexts["Heart rate · bpm"].exists)
        let stressPlot = all["stress.plot"].firstMatch
        let heartPlot = all["heart.plot"].firstMatch
        XCTAssertEqual(stressPlot.label, "Stress, scale 0 to 3")
        XCTAssertEqual(heartPlot.label, "Heart rate, scale 55 to 95 bpm")
        XCTAssertEqual(stressPlot.value as? String, "04:00, 12:30, 21:00")
        XCTAssertEqual(heartPlot.value as? String, "04:00, 12:30, 21:00")
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'Gaps show missing readings or scores.'")).firstMatch.exists)
        XCTAssertFalse(all["stress.liveHr.live"].exists)
        app.buttons["date.prev"].tap()
        XCTAssertTrue(app.staticTexts["Sample · 2026-12-21 · Day-relative"].waitForExistence(timeout: 15))
        XCTAssertFalse(measured.exists)
        // The prior day can have a few heart readings even without enough hours for a mean.
        XCTAssertFalse(all.matching(NSPredicate(format: "identifier IN {'stress.plot', 'heart.plot'} AND value == '04:00, 12:30, 21:00'")).firstMatch.exists)
        app.buttons["date.next"].tap()
        XCTAssertTrue(measured.waitForExistence(timeout: 15))
        XCTAssertEqual(heartPlot.value as? String, "04:00, 12:30, 21:00")
        let toggle = app.buttons["stress.breathe.toggle"]
        revealUp(toggle, in: app)
        XCTAssertTrue(toggle.isHittable)
        for _ in 0..<2 {
            XCTAssertEqual(toggle.label, "Start breathing")
            toggle.tap()
            XCTAssertEqual(toggle.label, "Stop breathing")
            toggle.tap()
            XCTAssertEqual(toggle.label, "Start breathing")
        }
        toggle.tap()
        popBack(in: app, preferred: "")
        revealUp(row, in: app)
        row.tap()
        revealUp(toggle, in: app)
        XCTAssertEqual(toggle.label, "Start breathing")
        XCTAssertFalse(all["stress.liveHr.live"].exists)
    }

    func testPinnedSampleHealthspanNamesExampleAndRefusesExport() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "SAMPLE", "-GOOSE_SAMPLE_VARIANT", "area5"]
        app.launchEnvironment["TZ"] = "Australia/Perth"
        app.launch()
        XCTAssertTrue(app.buttons["tab.more"].waitForExistence(timeout: 20))
        app.buttons["tab.more"].tap()
        let all = app.descendants(matching: .any)
        let age = all["more.healthspan"].firstMatch
        revealUp(age, in: app)
        age.tap()
        XCTAssertTrue(all["healthspan.source"].firstMatch.waitForExistence(timeout: 15))
        XCTAssertEqual(all["healthspan.source"].firstMatch.label, "Sample · Example measurements · 2026-12-22")
        let example = app.staticTexts["Example body age"]
        let years = all.matching(NSPredicate(format: "label == '30.0 years'")).firstMatch
        XCTAssertTrue(example.exists)
        XCTAssertTrue(years.exists)
        XCTAssertLessThan(example.frame.maxY, years.frame.minY)
        let estimate = app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'Sample estimate from 9' AND label CONTAINS '1.00 years per year'")).firstMatch
        XCTAssertTrue(estimate.exists)
        app.buttons["date.prev"].tap()
        XCTAssertTrue(app.staticTexts["Sample · Profile and recorded history · 2026-12-21"].waitForExistence(timeout: 15))
        XCTAssertFalse(estimate.exists)
        XCTAssertFalse(example.exists)
        XCTAssertFalse(years.exists)
        XCTAssertTrue(app.staticTexts["Body age"].exists)
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'No estimate.'")).firstMatch.exists)
        app.buttons["date.next"].tap()
        XCTAssertTrue(estimate.waitForExistence(timeout: 15))
        XCTAssertTrue(example.exists)
        popBack(in: app, preferred: "")
        let monitor = all["more.healthMonitor"].firstMatch
        revealUp(monitor, in: app)
        monitor.tap()
        let refusal = app.staticTexts["Live capture and export are unavailable in Sample."]
        XCTAssertTrue(refusal.waitForExistence(timeout: 15))
        XCTAssertTrue(app.staticTexts["In range or better"].exists)
        XCTAssertTrue(all.matching(NSPredicate(format: "label == '5 of 5 assessed'")).firstMatch.exists)
        XCTAssertTrue(app.staticTexts["Better than usual · HRV"].exists)
        XCTAssertTrue(app.buttons["healthMonitor.row.hrv"].label.contains("91 ms, Better than usual · Usual 66 to 86 ms"))
        revealUp(refusal, in: app)
        XCTAssertFalse(app.buttons["Backup"].exists)
        XCTAssertFalse(app.buttons["Start capture"].exists)

        let archive = app.buttons["ECG recordings"]
        if !archive.isHittable { scrollToTop(in: app) }
        revealUp(archive, in: app)
        XCTAssertTrue(archive.isHittable)
        archive.tap()
        let record = app.buttons["ecg.record"]
        XCTAssertTrue(record.waitForExistence(timeout: 10))
        XCTAssertFalse(record.isEnabled)
        XCTAssertTrue(app.staticTexts["Recording and export are unavailable in Sample."].exists)
        XCTAssertFalse(all["telemetry.tabPicker"].firstMatch.exists)
        XCTAssertFalse(app.buttons["Export CSV"].exists)
    }

    func testQuickLogDiscardReturnsToSameJournalDay() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_PATIENT_SEED", "A"]
        app.launchEnvironment["TZ"] = "UTC"
        app.launch()
        defer { app.terminate() }
        let journal = app.buttons["tab.journal"]
        XCTAssertTrue(journal.waitForExistence(timeout: 20))
        journal.tap()
        assertUnique("screen.doses", in: app, timeout: 10)
        let day = app.buttons["date.label"].label
        assertDoses(in: app, day: day)
        app.buttons["capture.bar"].tap()
        let usual = app.buttons["quickLog.usual.seed-a-bpc-1"]
        XCTAssertTrue(usual.waitForExistence(timeout: 10))
        XCTAssertTrue(usual.label.contains("BPC-157"))
        usual.tap()
        let taken = app.buttons["capture.takenRow"]
        revealJournal(taken, in: app)
        XCTAssertTrue(taken.waitForExistence(timeout: 5))
        XCTAssertEqual(taken.label, "Taken, Now")
        app.buttons["sheet.close"].tap()
        let discard = app.buttons["Discard dose"]
        XCTAssertTrue(discard.waitForExistence(timeout: 5))
        discard.tap()
        assertClosed("screen.quickLog", in: app)
        assertDoses(in: app, day: day)
    }

    func testWalkAllFourPatients() throws {
        let configs: [(patient: String, tz: String)] = [
            ("A", "UTC"),
            ("B", "America/Denver"),
            ("C", "Pacific/Auckland"),
            ("WHOOP_ONLY", "UTC"),
        ]
        var leaks: [String] = []
        for cfg in configs {
            leaks.append(contentsOf: try walk(patient: cfg.patient, timeZone: cfg.tz))
        }
        XCTAssertTrue(leaks.isEmpty, "Cross-patient / mockup leaks detected: \(leaks)")
    }

    private func walk(patient: String, timeZone: String) throws -> [String] {
        let app = XCUIApplication(), today = GooseTodayPage(app: app)
        app.launchArguments = ["-GOOSE_PATIENT_SEED", patient]
        app.launchEnvironment["TZ"] = timeZone
        app.launch()
        defer { app.terminate() }
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30), "\(patient): app foreground")

        let dir = captureRoot.appendingPathComponent(patient, isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var leaks: [String] = []

        func requireScreen(_ id: String, _ name: String) throws {
            assertUnique(id, in: app, timeout: 10)
            settle(0.6)
            let data = app.windows.firstMatch.screenshot().pngRepresentation
            try data.write(to: dir.appendingPathComponent("\(name).png"), options: .atomic)
            let text = app.debugDescription
            if text.contains("9475%") { leaks.append("\(patient)/\(name): found '9475%'") }
            if patient != "A" {
                for banned in Self.bannedOnNonA where text.contains(banned) {
                    leaks.append("\(patient)/\(name): found '\(banned)'")
                }
            }
            if patient == "C" && text.contains("1,200") {
                leaks.append("\(patient)/\(name): found invented '1,200' kcal target")
            }
        }

        // 1. Today hero + scrolled (Sleep and Strain rows) + Pocket Pond
        try requireScreen("screen.today", "01-today")
        if patient == "A" || patient == "B" {
            let todayText = app.debugDescription
            XCTAssertTrue(todayText.contains("Recovery") && todayText.contains("HRV") && todayText.contains("Sleep"),
                          "\(patient): expected seeded Today vitals")
        }
        app.swipeUp()
        try requireScreen("screen.today", "01b-today-scrolled")
        if patient == "A" || patient == "B" {
            let recVal = today.recovery.label
            XCTAssertTrue(recVal.range(of: #"\d+"#, options: .regularExpression) != nil,
                          "\(patient): expected numeric seeded recovery value on Today, got '\(recVal)'")
        }
        app.swipeDown()
        settle(0.4)

        let pond = today.pond
        XCTAssertTrue(pond.waitForExistence(timeout: 5), "\(patient): the Pond button is missing")
        pond.tap()
        try requireScreen("pond.scene", "01c-pocket-pond")
        let closePond = app.buttons["pond.close"]
        XCTAssertTrue(closePond.waitForExistence(timeout: 5), "\(patient): pond.close missing")
        closePond.tap()
        assertUnique("screen.today", in: app)

        // 2. Recovery + Live HR / Breathe & Stress
        app.swipeUp()
        let recoveryTile = today.openRecovery
        XCTAssertTrue(recoveryTile.waitForExistence(timeout: 5), "\(patient): today.vital.recovery missing")
        recoveryTile.tap()
        try requireScreen("screen.recoveryDetail", "02-recovery")
        app.swipeUp()
        try requireScreen("screen.recoveryDetail", "02b-recovery-scrolled")
        let breatheBtn = app.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'Breathe & stress'")).element
        revealUp(breatheBtn, in: app)
        XCTAssertTrue(breatheBtn.waitForExistence(timeout: 5), "\(patient): Breathe & stress button missing")
        breatheBtn.tap()
        try requireScreen("screen.stressAndBreathe", "02c-live-hr")
        popBack(in: app, preferred: "stress.back")
        scrollToTop(in: app)
        popBack(in: app, preferred: "recovery.back")
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 5), "\(patient): did not return to Today from Recovery")

        // 3. Sleep / Night Breakdown
        app.swipeUp()
        let sleepTile = today.row("sleep")
        XCTAssertTrue(sleepTile.waitForExistence(timeout: 5), "\(patient): today.vital.sleep missing")
        sleepTile.tap()
        try requireScreen("screen.nightBreakdown", "03-sleep")
        app.swipeUp()
        try requireScreen("screen.nightBreakdown", "03b-sleep-scrolled")
        scrollToTop(in: app)
        popBack(in: app, preferred: "nightBreakdown.back")
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 5), "\(patient): did not return to Today from Sleep")

        // 4. Strain & Workouts
        let strainTile = today.row("strain")
        XCTAssertTrue(strainTile.waitForExistence(timeout: 5), "\(patient): today.vital.strain missing")
        strainTile.tap()
        try requireScreen("screen.strainAndWorkouts", "04-strain")
        popBack(in: app, preferred: "strain.back")
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 5), "\(patient): did not return to Today from Strain")

        // 4b. Live R-R (via Today 36h -> 1h Beat Loom)
        scrollToTop(in: app)
        let tlBtn = today.timeline
        XCTAssertTrue(tlBtn.waitForExistence(timeout: 5), "\(patient): the Timeline button is missing")
        tlBtn.tap()
        try requireScreen("screen.timeline36h", "04b-timeline36h")
        let scale1h = app.buttons["timeline.scale.1h"]
        XCTAssertTrue(scale1h.waitForExistence(timeout: 5), "\(patient): timeline.scale.1h missing")
        scale1h.tap()
        try requireScreen("screen.rrIntervals", "04c-live-rr")
        let closeRr = app.buttons["micro.close"]
        if closeRr.waitForExistence(timeout: 3) { closeRr.tap() } else { popBack(in: app, preferred: "rr.back") }
        popBack(in: app, preferred: "timeline.back")
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 5), "\(patient): did not return to Today from Timeline")

        // 5. Journal -> Doses, QuickLog, Programs, Vials
        let journalTab = app.buttons["tab.journal"]
        XCTAssertTrue(journalTab.waitForExistence(timeout: 5), "\(patient): tab.journal missing")
        journalTab.tap()
        let dosesSeg = app.buttons["journal.segment.doses"]
        XCTAssertTrue(dosesSeg.waitForExistence(timeout: 5), "\(patient): journal.segment.doses missing")
        dosesSeg.tap()
        try requireScreen("screen.doses", "05-journal-doses")
        let journalDay = app.buttons["date.label"].label
        assertDoses(in: app, day: journalDay)

        let captureBar = app.buttons["capture.bar"]
        XCTAssertTrue(captureBar.waitForExistence(timeout: 5), "\(patient): capture.bar missing")
        captureBar.tap()
        try requireScreen("screen.quickLog", "05b-quicklog")
        XCTAssertTrue(app.buttons["capture.mode.dose"].isSelected)
        let commit = app.buttons["quickLog.commit"]
        XCTAssertTrue(commit.waitForExistence(timeout: 5))
        XCTAssertFalse(commit.isEnabled, "\(patient): Quick Log opened with a filled draft")
        let takenLine = app.buttons["capture.takenRow"]
        if takenLine.exists {
            XCTAssertFalse(takenLine.label.contains("Not saved"), "\(patient): Quick Log opened with 'Not saved': \(takenLine.label)")
            XCTAssertFalse(takenLine.label.contains("No time"), "\(patient): Quick Log opened with 'No time': \(takenLine.label)")
        }
        let closeQL = app.buttons["sheet.close"]
        XCTAssertTrue(closeQL.waitForExistence(timeout: 5), "\(patient): Quick Log close missing")
        closeQL.tap()
        assertClosed("screen.quickLog", in: app)
        assertDoses(in: app, day: journalDay)

        func closeSites() {
            assertUnique("sheet.close", in: app)
            let closeSite = app.buttons["sheet.close"]
            XCTAssertTrue(closeSite.waitForExistence(timeout: 5), "\(patient): Sites close missing")
            XCTAssertEqual(closeSite.label, "Close")
            XCTAssertTrue(closeSite.isHittable)
            closeSite.tap()
            assertClosed("screen.siteRotation", in: app)
        }

        // Capture Dose Detail + Site Rotation when a compound exists on Doses.
        let firstCompound = app.buttons["doses.firstCompound"]
        if patient == "A" || patient == "B" {
            revealJournal(firstCompound, in: app)
            assertUnique("doses.firstCompound", in: app)
            XCTAssertTrue(firstCompound.isHittable, "\(patient): doses.firstCompound missing")
            firstCompound.tap()
            try requireScreen("screen.doseDetail", "05e-dose-detail")
            guard returnToDoses(from: "screen.doseDetail", in: app, day: journalDay, patient: patient) else { return leaks }

            // An oral dose can lead the chart. Only a recorded injection offers Sites.
            let oral = app.buttons[patient == "A" ? "doses.taken.seed-a-caf-1" : "doses.taken.seed-b-mag-1"]
            let injection = app.buttons[patient == "A" ? "doses.taken.seed-a-bpc-1" : "doses.taken.seed-b-lira-1"]
            revealJournal(oral, in: app)
            XCTAssertTrue(oral.waitForExistence(timeout: 5))
            XCTAssertTrue(oral.label.contains(patient == "A" ? "Caffeine" : "Magnesium"))
            revealJournal(injection, in: app)
            XCTAssertTrue(injection.waitForExistence(timeout: 5))
            XCTAssertTrue(injection.label.contains(patient == "A" ? "BPC-157" : "Liraglutide"))
            injection.tap()
            assertUnique("screen.doseDetail", in: app)
            let title = app.descendants(matching: .any).matching(identifier: "header.title").element
            let compound = title.label
            XCTAssertTrue(compound.contains(patient == "A" ? "BPC-157" : "Liraglutide"))
            // Scroll to the dose's last detail row. Only read the amount and
            // timestamp from the action below it, never target it with a gesture.
            let doseRow = app.buttons["doseDetail.felt"]
            let doseSummary = app.buttons["doseDetail.delete"]
            revealJournal(doseRow, in: app)
            XCTAssertTrue(doseSummary.waitForExistence(timeout: 5))
            let selectedDose = doseSummary.label
            XCTAssertFalse(selectedDose.isEmpty)
            let siteBtn = app.buttons["doseDetail.sites"]
            revealJournal(siteBtn, in: app)
            XCTAssertTrue(siteBtn.isHittable, "\(patient): Site rotation button missing")
            siteBtn.tap()
            try requireScreen("screen.siteRotation", "05f-site-rotation")
            XCTAssertFalse(app.staticTexts["No sites yet"].exists)
            XCTAssertEqual(app.descendants(matching: .any).matching(identifier: "siteRotation.empty").count, 0)
            let siteID = patient == "A" ? "siteRotation.site.LEFT_QUAD" : "siteRotation.site.ABDOMEN_UL"
            assertUnique(siteID, in: app)
            let used = app.descendants(matching: .any).matching(identifier: siteID).element
            XCTAssertTrue(used.label.contains(patient == "A" ? "Left thigh" : "Abdomen, upper left"))
            XCTAssertTrue(used.label.contains("Last used"))
            closeSites()
            assertClosed(siteID, in: app)
            assertUnique("screen.doseDetail", in: app)
            settle(0.4)
            scrollToTop(in: app)
            XCTAssertEqual(title.label, compound)
            XCTAssertEqual(app.buttons["date.label"].label, journalDay)
            revealJournal(doseRow, in: app)
            XCTAssertTrue(doseSummary.waitForExistence(timeout: 5))
            XCTAssertEqual(doseSummary.label, selectedDose)
            guard returnToDoses(from: "screen.doseDetail", in: app, day: journalDay, patient: patient) else { return leaks }
        }

        let programsMode = app.buttons["doses.programs.open"]
        revealJournal(programsMode, in: app)
        XCTAssertTrue(programsMode.isHittable, "\(patient): Programs missing")
        programsMode.tap()
        try requireScreen("screen.programs", "05c-doses-programs")

        if patient == "A" {
            let inspectProgram = app.buttons["programs.program.seed-a-prog-1"]
            XCTAssertTrue(inspectProgram.waitForExistence(timeout: 5), "A: Inspect program button missing")
            revealJournal(inspectProgram, in: app)
            inspectProgram.tap()
            try requireScreen("screen.stackDetail", "05h-program-detail")
            assertUnique("program.dose", in: app)
            XCTAssertTrue(app.debugDescription.contains("Morning BPC Stack"), "A: expected seeded program title 'Morning BPC Stack'")
            popBack(in: app, preferred: "")
            assertUnique("screen.programs", in: app)
        }

        let calPill = app.buttons["programs.calendar"]
        revealJournal(calPill, in: app)
        XCTAssertTrue(calPill.isHittable, "\(patient): Programs calendar missing")
        calPill.tap()
        try requireScreen("screen.dosesCalendar", "05g-calendar")
        popBack(in: app, preferred: "dosesCalendar.back")
        assertUnique("screen.programs", in: app)
        popBack(in: app, preferred: "")
        assertUnique("screen.doses", in: app)

        let vialBtn = app.buttons["doses.vialBench"]
        revealJournal(vialBtn, in: app)
        XCTAssertTrue(vialBtn.waitForExistence(timeout: 5), "\(patient): doses.vialBench missing")
        vialBtn.tap()
        try requireScreen("screen.vialBench", "05d-vial-bench")
        if patient == "C" || patient == "WHOOP_ONLY" {
            // Neither fixture has an injection. Vials still exposes the empty Sites sheet.
            let sites = app.buttons["vialBench.sites"]
            revealJournal(sites, in: app)
            sites.tap()
            try requireScreen("screen.siteRotation", "05f-site-rotation")
            assertUnique("siteRotation.empty", in: app)
            let elements = app.descendants(matching: .any)
            XCTAssertTrue(elements.matching(identifier: "siteRotation.empty").element.label.contains("No sites yet"))
            XCTAssertEqual(elements.matching(NSPredicate(format: "identifier BEGINSWITH 'siteRotation.site.'")).count, 0)
            closeSites()
            assertClosed("siteRotation.empty", in: app)
            assertUnique("screen.vialBench", in: app)
        }
        guard returnToDoses(from: "screen.vialBench", in: app, day: journalDay, patient: patient) else { return leaks }
        scrollToTop(in: app)
        assertDoses(in: app, day: journalDay)

        // 6. Food, Week, Diet plan, Energy and plan, Behaviours and Behaviour impact
        let foodSeg = app.buttons["journal.segment.food"]
        XCTAssertTrue(foodSeg.waitForExistence(timeout: 5), "\(patient): journal.segment.food missing")
        foodSeg.tap()
        try requireScreen("screen.food", "06-journal-food")
        assertJournal(in: app, segment: "food", day: journalDay)
        if patient == "A" || patient == "B" {
            assertUnique("food.totals", in: app)
            // The no-plan headline is separate from the estimated burn. B has no meals.
            let headline = patient == "A" ? "No target set" : "Not logged"
            assertUnique("food.targetHeadline", in: app)
            XCTAssertEqual(app.staticTexts["food.targetHeadline"].label, headline)
            XCTAssertEqual(app.staticTexts.matching(NSPredicate(format: "label MATCHES 'Target .+ kcal'")).count, 0)
            XCTAssertEqual(app.buttons["food.setTargets"].label, "Set targets")
        }
        if patient == "A" {
            let mealRow = app.buttons["food.meal.seed-a-meal-1"]
            revealJournal(mealRow, in: app)
            XCTAssertTrue(mealRow.label.contains("Seeded Greek Yogurt Bowl"))
        }

        let foodWeekBtn = app.buttons["journal.food.week"]
        revealJournal(foodWeekBtn, in: app)
        assertUnique("journal.food.week", in: app)
        XCTAssertEqual(foodWeekBtn.label, "Week")
        XCTAssertTrue(foodWeekBtn.isHittable, "\(patient): journal.food.week missing")
        foodWeekBtn.tap()
        try requireScreen("screen.foodWeek", "06c-food-week")
        popBack(in: app, preferred: "")
        assertUnique("screen.food", in: app)

        let plan = app.buttons["journal.food.plan"]
        revealJournal(plan, in: app)
        XCTAssertTrue(plan.isHittable, "\(patient): Diet plan missing")
        plan.tap()
        try requireScreen("screen.dietPlan", "06f-diet-plan")
        popBack(in: app, preferred: "")
        assertUnique("screen.food", in: app)
        let energyBtn = app.buttons["food.energyAndPlan"]
        revealJournal(energyBtn, in: app)
        XCTAssertTrue(energyBtn.waitForExistence(timeout: 5), "\(patient): food.energyAndPlan missing")
        energyBtn.tap()
        try requireScreen("screen.foodEnergyAndPlan", "06e-energy-plan")
        popBack(in: app, preferred: "")
        scrollToTop(in: app)
        settle(0.4)

        let behSeg = app.buttons["journal.segment.behaviours"]
        XCTAssertTrue(behSeg.waitForExistence(timeout: 5), "\(patient): journal.segment.behaviours missing")
        behSeg.tap()
        try requireScreen("screen.behaviours", "06b-journal-behaviours")
        assertJournal(in: app, segment: "behaviours", day: journalDay)

        // Preview actions choose a subject or outcome. Walk the separate Analysis link.
        if patient == "A" {
            let change = app.buttons["behaviours.preview.change"]
            revealJournal(change, in: app)
            XCTAssertEqual(change.label, "Change")
            for key in ["HRV", "Resting HR", "Recovery", "Sleep"] {
                XCTAssertTrue(app.buttons["behaviours.preview.\(key)"].exists, "Missing \(key) preview")
            }
        }
        let impactBtn = app.buttons["behaviours.impact"]
        revealJournal(impactBtn, in: app)
        assertUnique("behaviours.impact", in: app)
        XCTAssertEqual(impactBtn.label, "Behaviour impact")
        impactBtn.tap()
        try requireScreen("sheet.journalImpactDetail", "06d-behaviour-impact")
        popBack(in: app, preferred: "")
        assertClosed("sheet.journalImpactDetail", in: app)
        scrollToTop(in: app)
        assertJournal(in: app, segment: "behaviours", day: journalDay)

        // 7. Trends
        let trendsTab = app.buttons["tab.trends"]
        XCTAssertTrue(trendsTab.waitForExistence(timeout: 5), "\(patient): tab.trends missing")
        trendsTab.tap()
        try requireScreen("screen.trends", "07-trends")
        app.swipeUp()
        try requireScreen("screen.trends", "07b-trends-scrolled")

        // 8. More + Strap Hub + Sleep Planner + Healthspan + Biohack Lab
        let moreTab = app.buttons["tab.more"]
        XCTAssertTrue(moreTab.waitForExistence(timeout: 5), "\(patient): tab.more missing")
        moreTab.tap()
        try requireScreen("screen.more", "08-more")

        try openMoreTile(app, id: "more.strap", expect: "screen.strapHubAndDevices", snap: "09-strap-hub", require: requireScreen)
        try openMoreTile(app, id: "more.sleepPlanner", expect: "screen.sleepHistoryAndPlanner", snap: "10-sleep-planner", require: requireScreen)
        try openMoreTile(app, id: "more.healthspan", expect: "screen.healthspan", snap: "11-healthspan", require: requireScreen)
        try openMoreTile(app, id: "more.trials", expect: "screen.biohackLab", snap: "12-biohack-lab", require: requireScreen)
        try openMoreTile(app, id: "more.bloodMarkers", expect: "screen.bloodworkVault", snap: "13-bloodwork", require: requireScreen)

        return leaks
    }

    private func assertUnique(_ id: String, in app: XCUIApplication, timeout: TimeInterval = 5,
                              file: StaticString = #filePath, line: UInt = #line) {
        let matches = app.descendants(matching: .any).matching(identifier: id)
        XCTAssertTrue(matches.element.waitForExistence(timeout: timeout), "Missing \(id)", file: file, line: line)
        XCTAssertEqual(matches.count, 1, "Expected one owner of \(id)", file: file, line: line)
    }

    private func assertClosed(_ id: String, in app: XCUIApplication) {
        let gone = XCTNSPredicateExpectation(
            predicate: NSPredicate(format: "exists == false"),
            object: app.descendants(matching: .any).matching(identifier: id).element
        )
        XCTAssertEqual(XCTWaiter.wait(for: [gone], timeout: 5), .completed, "\(id) did not close")
    }

    private func assertDoses(in app: XCUIApplication, day: String) {
        assertJournal(in: app, segment: "doses", day: day)
        XCTAssertTrue(app.buttons["capture.bar"].isHittable)
    }

    private func assertJournal(in app: XCUIApplication, segment: String, day: String) {
        assertUnique("screen.journal", in: app)
        assertUnique("screen.\(segment)", in: app)
        let tab = app.buttons["journal.segment.\(segment)"]
        XCTAssertTrue(tab.waitForExistence(timeout: 5) && tab.isSelected)
        XCTAssertFalse(day.isEmpty)
        XCTAssertEqual(app.buttons["date.label"].label, day)
    }

    private func openMoreTile(
        _ app: XCUIApplication,
        id: String,
        expect screenId: String,
        snap: String,
        require: (String, String) throws -> Void
    ) throws {
        scrollToTop(in: app)
        let tile = app.buttons[id]
        revealUp(tile, in: app)
        XCTAssertTrue(tile.waitForExistence(timeout: 5), "More tile '\(id)' missing")
        tile.tap()
        try require(screenId, snap)
        scrollToTop(in: app)
        popBack(in: app, preferred: "")
        assertUnique("screen.more", in: app)
    }

    // A pushed detail keeps the scroll position of its parent. The next row
    // may be above it, as with Energy and plan after returning from Diet plan.
    private func revealJournal(_ element: XCUIElement, in app: XCUIApplication) {
        let window = app.windows.firstMatch
        let step = window.frame.height * 0.45
        for _ in 0..<10 {
            if element.exists && element.isHittable { return }
            let offset = element.exists && !element.frame.isEmpty ? element.frame.midY - window.frame.midY : step
            let start = window.coordinate(withNormalizedOffset: CGVector(dx: 0.08, dy: offset > 0 ? 0.75 : 0.25))
            start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: -min(step, max(-step, offset)))),
                        withVelocity: .slow, thenHoldForDuration: 0.15)
        }
        XCTAssertTrue(element.isHittable, "Could not reveal \(element)")
    }

    private func revealUp(_ element: XCUIElement, in app: XCUIApplication) {
        for _ in 0..<5 where !(element.exists && element.isHittable) {
            app.swipeUp()
            settle(0.3)
        }
    }

    private func scrollToTop(in app: XCUIApplication) {
        for _ in 0..<3 { app.swipeDown() }
        settle(0.3)
    }

    // GoosePage pins the header above the scrolling detail. XCTest may report the
    // visible arrow as unhittable when a scroll row lies behind it.
    private func returnToDoses(from source: String, in app: XCUIApplication, day: String, patient: String) -> Bool {
        let all = app.descendants(matching: .any)
        let page = all.matching(identifier: source)
        let before = app.debugDescription
        func fail(_ reason: String) -> Bool {
            let tree = XCTAttachment(string: "Before Back\n\(before)\n\nAt failure\n\(app.debugDescription)")
            tree.name = "\(patient) \(source) Back accessibility"
            add(tree)
            add(XCTAttachment(screenshot: app.screenshot()))
            XCTFail("\(patient) \(source) Back failed. \(reason)")
            return false
        }

        guard page.count == 1, all.matching(identifier: "screen.siteRotation").count == 0 else {
            return fail("Expected one source and no Sites sheet")
        }
        let buttons = page.element.buttons.matching(identifier: "header.back")
        let titles = page.element.staticTexts.matching(identifier: "header.title")
        guard buttons.count == 1, titles.count == 1, buttons.element.isEnabled, buttons.element.label == "Back" else {
            return fail("Expected a single enabled header Back beside the page title")
        }
        let frame = buttons.element.frame
        let bounds = app.frame
        let title = titles.element.frame
        let centre = CGPoint(x: frame.midX, y: frame.midY)
        let deleteButtons = app.buttons.matching(identifier: "doseDetail.delete").allElementsBoundByIndex
        guard bounds.contains(frame), frame.width >= 44, frame.height >= 44,
              frame.maxY > title.minY, frame.minY < title.maxY,
              !deleteButtons.contains(where: { $0.frame.contains(centre) }) else {
            return fail("Unsafe header frame \(frame), title \(title), app \(bounds)")
        }
        // Address the centre through the app so XCTest cannot scroll a different
        // row into place while trying to resolve an activation point.
        app.coordinate(withNormalizedOffset: .zero)
            .withOffset(CGVector(dx: centre.x - bounds.minX, dy: centre.y - bounds.minY)).tap()

        let doses = all.matching(identifier: "screen.doses")
        guard doses.element.waitForExistence(timeout: 5), page.count == 0, doses.count == 1,
              all.matching(identifier: "screen.journal").count == 1 else {
            return fail("Expected dismissal to Journal Doses after tapping \(frame)")
        }
        // A pushed page can restore Journal below its lazy segment selector.
        let segment = app.buttons["journal.segment.doses"]
        for _ in 0..<4 where !segment.exists { app.swipeDown() }
        let date = app.buttons["date.label"]
        guard segment.exists, segment.isSelected, date.exists, date.label == day else {
            return fail("Expected selected Doses on \(day)")
        }
        return true
    }

    private func popBack(in app: XCUIApplication, preferred: String) {
        if !preferred.isEmpty {
            let p = app.buttons[preferred]
            if p.exists && p.isHittable { p.tap(); settle(0.5); return }
        }
        let back = app.buttons["Back"]
        if back.exists && back.isHittable { back.tap(); settle(0.5); return }
        let navBack = app.navigationBars.buttons.element(boundBy: 0)
        if navBack.exists && navBack.isHittable { navBack.tap(); settle(0.5); return }
        add(XCTAttachment(string: app.debugDescription))
        XCTFail("No reachable Back control for \(preferred)")
    }

    private func settle(_ seconds: TimeInterval) {
        RunLoop.current.run(until: Date().addingTimeInterval(seconds))
    }
}
