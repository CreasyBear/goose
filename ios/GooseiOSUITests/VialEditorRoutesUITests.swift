import SQLite3
import XCTest

/// End-to-end UI proof for the shared vial editor across Supply (`VialsPage` -> `VialForm`) and
/// Quick Log (`QuickLogSheet` -> `Vial` -> `Add vial` / `VialBenchEditor`) against an isolated scratch store.
/// Covers actual user entry, unit conversion, invalid-input refusal, unsaved-changes prompts, large-dose and
/// far-strength confirmations, deleted-compound exclusion, Sample isolation, return navigation, and cold reopen.
@MainActor
final class VialEditorRoutesUITests: XCTestCase {
    private var app: XCUIApplication!
    private var scratchStoreDir: URL!
    private let semaglutide = "Semaglutide (SC Weekly)"
    private let injectionRoute = "Subcutaneous"

    private struct StoredLot: Equatable {
        let id: String
        let compoundId: String
        let label: String
        let initialAmount: Double
        let remainingAmount: Double
        let unitLabel: String
        let diluentMl: Double?
        let lastDayIso: String?
    }

    override func setUp() async throws {
        continueAfterFailure = false
        scratchStoreDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("goose-uitest-vials-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: scratchStoreDir, withIntermediateDirectories: true)
        app = XCUIApplication()
        app.launchArguments = ["-GOOSE_STORE_DIR", scratchStoreDir.path]
        app.launchEnvironment["GOOSE_STORE_DIR"] = scratchStoreDir.path
        app.launchEnvironment["TZ"] = "Australia/Perth"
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

    // MARK: - 1. Supply route (`VialsPage` -> `VialForm`)

    func testSupplyVialFormUserEntryRefusalConfirmationsEditAndColdReopen() throws {
        let biohack = try bootIsolatedLiveStore()

        openSupplyVialsPage()
        XCTAssertTrue(app.descendants(matching: .any)["vialBench.empty"].firstMatch.waitForExistence(timeout: 8))

        // Open Add vial on VialsPage.
        tapButton(labeled: "Add vial")
        XCTAssertTrue(app.descendants(matching: .any)["sheet.vial"].firstMatch.waitForExistence(timeout: 8))

        // Pick Semaglutide.
        pickSupplySemaglutide()

        // Refusal: 10 mg with explicit 0 mL water shows an inline error, disables Save, and stores zero rows.
        replaceFieldText(id: "vialForm.amount", label: "In the full vial", with: "10")
        replaceFieldText(id: "vialForm.water", label: "Water added", with: "0")
        XCTAssertTrue(containsText("Enter water above 0").waitForExistence(timeout: 5))
        let saveButton = app.buttons["vialForm.save"]
        XCTAssertTrue(saveButton.waitForExistence(timeout: 5))
        XCTAssertFalse(saveButton.isEnabled, "Zero diluent left Save enabled")
        XCTAssertFalse(supplySummary.exists, "Invalid water must not produce a spoken save summary")
        XCTAssertTrue(try readActiveLots(from: biohack).isEmpty)

        // Unsaved changes guard on Close keeps the draft on "Keep editing".
        app.buttons["sheet.close"].firstMatch.tap()
        XCTAssertTrue(containsText("Close without saving?").waitForExistence(timeout: 5))
        tapButton(labeled: "Keep editing")

        // Unit conversion: switching mg -> µg converts 10 -> 10000, and back to mg -> 10.
        openVialRow(id: "vialForm.unit", title: "Unit")
        tapRowStartingWith("µg")
        XCTAssertEqual(vialField(id: "vialForm.amount", label: "In the full vial").value as? String, "10000")
        openVialRow(id: "vialForm.unit", title: "Unit")
        tapRowStartingWith("mg")
        XCTAssertEqual(vialField(id: "vialForm.amount", label: "In the full vial").value as? String, "10")

        // The empty store uses the SC weekly catalogue dose of 0.5 mg. A 5 mg entry is ten times that.
        replaceFieldText(id: "vialForm.water", label: "Water added", with: "2")
        setVialOneDose(amount: "5", unitSymbol: "mg")
        XCTAssertTrue(poll {
            self.supplySummary.exists && self.supplySummary.label.contains("5 mg is 100 units, 1 mL on U-100, at 5 mg/mL")
        }, "The spoken summary should include the draw for the typed dose")
        saveSupplyVial()

        // Large-amount question compares Usual and Typed now; "Change amount" stores nothing and reopens One dose.
        XCTAssertTrue(containsText("10 times your usual dose").waitForExistence(timeout: 5))
        XCTAssertTrue(try readActiveLots(from: biohack).isEmpty)
        tapButton(labeled: "Change amount")
        replaceFieldText(id: "vialForm.dose.amount", label: "One dose", with: "0.25")
        tapButton(labeled: "Use this dose")

        // Save Vial A (10 mg / 2 mL = 5 mg/mL, 0.25 mg dose -> 5 units, 0.05 mL).
        saveSupplyVial()
        XCTAssertTrue(poll { !self.app.descendants(matching: .any)["sheet.vial"].firstMatch.exists })

        let afterFirst = try readActiveLots(from: biohack)
        XCTAssertEqual(afterFirst.count, 1)
        let vialA = try XCTUnwrap(afterFirst.first)
        XCTAssertEqual(vialA.compoundId, "semaglutide_sc")
        XCTAssertEqual(vialA.label, "Vial A")
        XCTAssertEqual(vialA.initialAmount, 10, accuracy: 1e-9)
        XCTAssertEqual(vialA.remainingAmount, 10, accuracy: 1e-9)
        XCTAssertEqual(vialA.unitLabel, "mg")
        XCTAssertEqual(vialA.diluentMl ?? 0, 2, accuracy: 1e-9)
        XCTAssertNotNil(vialA.lastDayIso)
        XCTAssertTrue(app.buttons["vialBench.vial.\(vialA.id)"].waitForExistence(timeout: 8))

        // Far-strength confirmation: 10 mg in 10 mL (1 mg/mL, 5x weaker than Vial A's 5 mg/mL) asks before saving Vial B.
        tapButton(labeled: "Add vial")
        XCTAssertTrue(app.descendants(matching: .any)["sheet.vial"].firstMatch.waitForExistence(timeout: 8))
        pickSupplySemaglutide()
        replaceFieldText(id: "vialForm.amount", label: "In the full vial", with: "10")
        replaceFieldText(id: "vialForm.water", label: "Water added", with: "10")
        saveSupplyVial()
        XCTAssertTrue(containsText("5 times weaker than Vial A").waitForExistence(timeout: 5))
        XCTAssertEqual(try readActiveLots(from: biohack), afterFirst)
        tapButton(labeled: "Save 1 mg/mL")
        XCTAssertTrue(poll { !self.app.descendants(matching: .any)["sheet.vial"].firstMatch.exists })
        let bothLots = try readActiveLots(from: biohack)
        XCTAssertEqual(bothLots.map(\.compoundId), ["semaglutide_sc", "semaglutide_sc"])

        // Edit saved Vial A (`VialsPage.swift:271`): set Left now to 6 mg (4 mg drawn), save, reopen, and verify full amount < 4 mg is refused.
        tapSupplyVialRow(id: vialA.id)
        XCTAssertTrue(app.descendants(matching: .any)["sheet.vial"].firstMatch.waitForExistence(timeout: 8))
        openVialRow(id: "vialForm.left", title: "Left now")
        replaceFieldText(id: "vialForm.left.amount", label: "Left now", with: "6")
        tapButton(labeled: "Use this amount")
        saveSupplyVial()
        XCTAssertTrue(poll { !self.app.descendants(matching: .any)["sheet.vial"].firstMatch.exists })

        tapSupplyVialRow(id: vialA.id)
        XCTAssertTrue(app.descendants(matching: .any)["sheet.vial"].firstMatch.waitForExistence(timeout: 8))
        replaceFieldText(id: "vialForm.amount", label: "In the full vial", with: "3")
        XCTAssertTrue(containsText("already drawn").waitForExistence(timeout: 5))
        XCTAssertTrue(saveButton.waitForExistence(timeout: 5))
        XCTAssertFalse(saveButton.isEnabled)
        app.buttons["sheet.close"].firstMatch.tap()
        tapButton(labeled: "Discard changes")
        XCTAssertTrue(poll { !self.app.descendants(matching: .any)["sheet.vial"].firstMatch.exists })

        // Cold relaunch & reopen verification on VialsPage.
        app.terminate()
        app.launch()
        openSupplyVialsPage()
        let reopenedLots = try readActiveLots(from: biohack)
        XCTAssertEqual(reopenedLots.count, 2)
        let reopenedA = try XCTUnwrap(reopenedLots.first { $0.id == vialA.id })
        XCTAssertEqual(reopenedA.remainingAmount, 6, accuracy: 1e-9)
        XCTAssertTrue(app.buttons["vialBench.vial.\(vialA.id)"].waitForExistence(timeout: 8))
    }

    // MARK: - 2. Quick Log route (`QuickLogSheet` -> `Vial` -> `Add vial` / `VialBenchEditor`)

    func testQuickLogVialEditorEntryUnsavedGuardRefusalSaveReturnSampleIsolationAndColdReopen() throws {
        let biohack = try bootIsolatedLiveStore()

        // Create and delete a custom injected compound in Supply so Quick Log's vial picker must exclude it.
        let deletedName = "RetiredPeptide\(Int.random(in: 100...999))"
        createAndDeleteCustomInjectableCompound(named: deletedName)

        // Open Quick Log, pick Tirzepatide 2.5 mg SC, and navigate to Vial -> Add vial.
        openJournalCapture(in: app, mode: "dose")
        XCTAssertTrue(app.descendants(matching: .any)["screen.quickLog"].firstMatch.waitForExistence(timeout: 8))
        pickQuickLogCompound(in: app, named: "Tirzepatide (SC Weekly)")
        typeQuickLogFigure(in: app, amount: "2.5", defaultUnit: "mg", defaultRoute: injectionRoute)

        openQuickLogVialPane()
        tapButton(labeled: "Add vial")
        XCTAssertTrue(app.descendants(matching: .any)["vialBench.editor"].firstMatch.waitForExistence(timeout: 8))

        // Deleted custom compound must not appear in Quick Log's shared vial compound picker.
        openVialRow(id: "vialForm.compound", title: "Compound")
        replaceFieldText(id: "vialForm.search", label: "Search", with: deletedName, submit: "Search")
        let empty = sheetScroll.descendants(matching: .any).matching(
            NSPredicate(format: "label CONTAINS 'No injected compound by that name'")
        ).firstMatch
        XCTAssertTrue(empty.waitForExistence(timeout: 5))
        XCTAssertFalse(sheetScroll.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", deletedName)).firstMatch.exists)
        tapSheetRow(sheetScroll.buttons["vialForm.paneBack"], named: "Back to vial")
        XCTAssertTrue(poll {
            let selected = self.sheetScroll.buttons["vialForm.compound"]
            return !self.sheetScroll.textFields["vialForm.search"].exists && selected.exists && selected.label.contains("Tirzepatide (SC Weekly)")
        }, "Returning from the empty search changed the vial compound")

        // Refusal: 10 mg + 0 mL water disables Save and writes nothing.
        replaceFieldText(id: "vialForm.amount", label: "In the full vial", with: "10")
        replaceFieldText(id: "vialForm.water", label: "Water added", with: "0")
        XCTAssertTrue(containsText("Enter water above 0").waitForExistence(timeout: 5))
        let embeddedSave = sheetScroll.buttons["vialBench.save"]
        XCTAssertTrue(embeddedSave.waitForExistence(timeout: 5))
        XCTAssertFalse(embeddedSave.isEnabled)
        XCTAssertTrue(try readActiveLots(from: biohack).isEmpty)

        // Unsaved changes guard on Quick Log Back (`leaveVial`) protects the typed draft.
        app.buttons["sheet.back"].firstMatch.tap()
        XCTAssertTrue(containsText("Keep editing").waitForExistence(timeout: 5))
        tapButton(labeled: "Keep editing")
        XCTAssertEqual(vialField(id: "vialForm.amount", label: "In the full vial").value as? String, "10")

        // Complete valid 10 mg / 2 mL (5 mg/mL) + 2.5 mg dose (50 units, 0.5 mL), save, and return to Vial pane.
        replaceFieldText(id: "vialForm.water", label: "Water added", with: "2")
        setVialOneDose(amount: "2.5", unitSymbol: "mg")
        saveEmbeddedVial()

        // Saving returns directly to Quick Log's Vial pane with the new Vial A persisted and ready.
        XCTAssertTrue(poll { !self.app.descendants(matching: .any)["vialBench.editor"].firstMatch.exists })
        let savedLots = try readActiveLots(from: biohack)
        XCTAssertEqual(savedLots.count, 1)
        let quickVial = try XCTUnwrap(savedLots.first)
        XCTAssertEqual(quickVial.compoundId, "tirzepatide_sc")
        XCTAssertEqual(quickVial.label, "Vial A")

        let vialChoice = sheetScroll.buttons["quickLog.vial.\(quickVial.id)"]
        tapSheetRow(vialChoice, named: quickVial.label)

        // Log the 2.5 mg Tirzepatide dose against Vial A and confirm debit to 7.5 mg.
        let commit = quickLogCommitButton(in: app)
        XCTAssertTrue(poll { commit.exists && commit.isEnabled })
        commit.tap()
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "quickLog.commit", timeout: 10))
        XCTAssertTrue(poll {
            (try? self.readActiveLots(from: biohack).first?.remainingAmount).map { abs($0 - 7.5) < 1e-6 } == true
        })

        // Sample isolation: adding a vial in Sample mode leaves the live scratch SQLite inventory untouched.
        let liveSnapshotBeforeSample = try readActiveLots(from: biohack)
        selectTab("More")
        app.setSample(true)
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 20))
        openJournalCapture(in: app, mode: "dose")
        pickQuickLogCompound(in: app, named: semaglutide)
        typeQuickLogFigure(in: app, amount: "0.25", defaultUnit: "mg", defaultRoute: injectionRoute)
        openQuickLogVialPane()
        tapButton(labeled: "Add vial")
        XCTAssertTrue(app.descendants(matching: .any)["vialBench.editor"].firstMatch.waitForExistence(timeout: 8))
        replaceFieldText(id: "vialForm.amount", label: "In the full vial", with: "5")
        replaceFieldText(id: "vialForm.water", label: "Water added", with: "2")
        saveEmbeddedVial()
        XCTAssertTrue(poll { !self.app.descendants(matching: .any)["vialBench.editor"].firstMatch.exists })
        XCTAssertEqual(try readActiveLots(from: biohack), liveSnapshotBeforeSample, "Sample vial write mutated live store")
        app.buttons["sheet.back"].firstMatch.tap()
        app.buttons["sheet.close"].firstMatch.tap()
        if containsText("Discard").waitForExistence(timeout: 2) {
            app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Discard'")).firstMatch.tap()
        }
        selectTab("More")
        app.setSample(false)
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 20))

        // Cold relaunch & reopen verification on Supply VialsPage.
        app.terminate()
        app.launch()
        openSupplyVialsPage()
        XCTAssertTrue(app.buttons["vialBench.vial.\(quickVial.id)"].waitForExistence(timeout: 8))
        let reopened = try readActiveLots(from: biohack)
        XCTAssertEqual(reopened, liveSnapshotBeforeSample)
    }

    // MARK: - Store & Navigation Helpers

    private func bootIsolatedLiveStore() throws -> String {
        app.launch()
        selectTab("More")
        app.setSample(false)
        selectTab("Today")
        let path = scratchStoreDir.appendingPathComponent("goose_biohack.sqlite").path
        let deadline = Date().addingTimeInterval(15)
        while !FileManager.default.fileExists(atPath: path) && Date() < deadline {
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: path), "Scratch goose_biohack.sqlite did not appear")
        return path
    }

    private func selectTab(_ title: String) {
        let isJournal = title == "Doses" || title == "Food"
        let tabId = isJournal ? "tab.journal" : "tab.\(title.lowercased())"
        let button = app.buttons[tabId]
        if !button.waitForExistence(timeout: 2) && app.setupConsent.waitForExistence(timeout: 5) {
            app.acceptSetupAndSkip()
        }
        XCTAssertTrue(button.waitForExistence(timeout: 12), "Missing tab \(title)")
        if !(isJournal && button.isSelected) { button.tap() }
        guard isJournal else { return }
        let segment = app.buttons["journal.segment.\(title.lowercased())"]
        if !(segment.exists && segment.isHittable) { scrollDosesPageToTop(in: app) }
        XCTAssertTrue(segment.waitForExistence(timeout: 10), "Missing journal segment \(title)")
        segment.tap()
    }

    private func openSupplyVialsPage() {
        selectTab("Doses")
        let vialButton = app.buttons["doses.vialBench"]
        XCTAssertTrue(revealOnDosesPage(in: app, vialButton), "Could not reveal doses.vialBench")
        vialButton.tap()
        XCTAssertTrue(app.descendants(matching: .any)["screen.vialBench"].firstMatch.waitForExistence(timeout: 8))
    }

    private func createAndDeleteCustomInjectableCompound(named name: String) {
        openSupplyVialsPage()
        let compoundsRow = app.buttons["vialBench.compounds"]
        for _ in 0..<6 where !(compoundsRow.exists && compoundsRow.isHittable) { app.swipeUp(velocity: .slow) }
        XCTAssertTrue(compoundsRow.waitForExistence(timeout: 5) && compoundsRow.isHittable)
        compoundsRow.tap()
        XCTAssertTrue(app.descendants(matching: .any)["screen.compounds"].firstMatch.waitForExistence(timeout: 8))

        tapButton(labeled: "Add compound")
        let form = app.descendants(matching: .any)["sheet.newCompound"].firstMatch
        XCTAssertTrue(form.waitForExistence(timeout: 8))
        replaceFieldText(id: "compound.new.name", label: "Name", with: name, submit: "Done")
        // These links and options expose their visible labels, without individual identifiers.
        let back = app.buttons["sheet.back"]
        for (setting, choice) in [("Unit", "mg"), ("Route", injectionRoute)] {
            let link = "\(setting), Choose"
            tapSheetRow(sheetScroll.buttons[link], named: link)
            XCTAssertTrue(back.waitForExistence(timeout: 5), "Missing \(setting) picker")
            tapRowStartingWith(choice)
            XCTAssertTrue(poll { !back.exists && self.sheetScroll.buttons["\(setting), \(choice)"].exists },
                          "The form did not retain \(setting) \(choice)")
        }
        tapButton(labeled: "Add compound")
        XCTAssertTrue(poll { !form.exists })

        // A newly added custom compound heads the Yours section after the catalogue reloads.
        let createdRow = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", name)).firstMatch
        XCTAssertTrue(poll { createdRow.exists && createdRow.isHittable })
        XCTAssertTrue(createdRow.label.contains(injectionRoute))
        createdRow.tap()
        XCTAssertTrue(app.descendants(matching: .any)["sheet.compound"].firstMatch.waitForExistence(timeout: 8))
        tapSheetRow(sheetScroll.buttons["compound.delete"], named: "Delete compound")
        XCTAssertTrue(poll { !self.app.descendants(matching: .any)["sheet.compound"].firstMatch.exists })

        tapButton(labeled: "Back")
        XCTAssertTrue(app.descendants(matching: .any)["screen.vialBench"].firstMatch.waitForExistence(timeout: 8))
        tapButton(labeled: "Back")
    }

    private func openQuickLogVialPane() {
        tapRowStartingWith("Vial")
    }

    private func pickSupplySemaglutide() {
        openVialRow(id: "vialForm.compound", title: "Compound")
        XCTAssertTrue(app.buttons["sheet.back"].waitForExistence(timeout: 5))
        replaceFieldText(id: "vialForm.search", label: "Search", with: "Semaglutide", submit: "Search")
        tapRowStartingWith(semaglutide)
        let selected = sheetScroll.buttons["vialForm.compound"]
        XCTAssertTrue(poll {
            !self.sheetScroll.textFields["vialForm.search"].exists && selected.exists && selected.label.contains(self.semaglutide)
        }, "The vial form did not retain \(semaglutide)")
    }

    private func setVialOneDose(amount: String, unitSymbol: String) {
        openVialRow(id: "vialForm.dose", title: "One dose")
        tapRowStartingWith(unitSymbol)
        replaceFieldText(id: "vialForm.dose.amount", label: "One dose", with: amount)
        if sheetScroll.buttons["vialForm.paneBack"].exists {
            // In Quick Log this action scrolls with the dose field above the decimal pad.
            tapSheetRow(sheetScroll.buttons["Use this dose"], named: "Use this dose")
        } else {
            tapButton(labeled: "Use this dose")
        }
    }

    private func openVialRow(id: String, title: String) {
        tapSheetRow(sheetScroll.buttons[id], named: title)
    }

    private func tapSupplyVialRow(id: String) {
        let row = app.buttons["vialBench.vial.\(id)"]
        for _ in 0..<6 where !(row.exists && row.isHittable) { app.swipeUp(velocity: .slow) }
        XCTAssertTrue(row.waitForExistence(timeout: 5) && row.isHittable)
        row.tap()
    }

    // SwiftUI exposes two sibling groups with the sheet identifier, the first empty.
    // Each pane has one sheet.scroll. The pinned header, footer and questions sit outside it.
    private var sheetScroll: XCUIElement { app.scrollViews["sheet.scroll"] }

    private func tapRowStartingWith(_ prefix: String) {
        let row = sheetScroll.buttons.matching(NSPredicate(format: "label == %@ OR label BEGINSWITH %@", prefix, "\(prefix), ")).firstMatch
        tapSheetRow(row, named: prefix)
    }

    private func tapSheetRow(_ row: XCUIElement, named name: String) {
        let scroll = sheetScroll
        guard poll({ scroll.exists && !scroll.frame.isEmpty }) else { return XCTFail("Missing scroll view for \(name)") }
        scrollSheetToElement(row, in: scroll)
        guard row.exists else { return XCTFail("Missing \(name) in the foreground sheet") }
        XCTAssertTrue(poll { row.exists && row.isEnabled && row.isHittable }, "\(name) is present but not tappable")
        row.tap()
    }

    private var supplyFooter: XCUIElement { app.descendants(matching: .any)["vialForm.footer"] }

    private var supplySummary: XCUIElement {
        // The compound and balance are on separate lines but spoken together.
        supplyFooter.descendants(matching: .any).matching(
            NSPredicate(format: "label CONTAINS %@ AND label ENDSWITH ' mg left'", semaglutide)
        ).firstMatch
    }

    private func saveSupplyVial() {
        let save = supplyFooter.buttons["vialForm.save"]
        XCTAssertTrue(poll { save.exists && save.isEnabled && save.isHittable }, "Supply vial save did not enable")
        let summary = supplySummary
        XCTAssertTrue(summary.exists && !summary.frame.isEmpty, "Missing spoken vial summary")
        XCTAssertEqual(save.label, "Save vial")
        XCTAssertGreaterThanOrEqual(save.frame.height, 44)
        XCTAssertLessThanOrEqual(summary.frame.maxY, save.frame.minY, "Save overlaps the spoken summary")
        // Exercise the button's native hit point once, including when its label grows with Dynamic Type.
        save.tap()
    }

    private func saveEmbeddedVial() {
        let save = sheetScroll.buttons["vialBench.save"]
        XCTAssertTrue(poll { save.exists && save.isEnabled }, "Embedded vial save did not enable")
        tapSheetRow(save, named: "Save vial")
    }

    private func tapButton(labeled label: String) {
        // The underlying page can still expose its own Add compound or Add vial button.
        let matches = app.buttons.matching(NSPredicate(format: "label == %@", label))
        var target: XCUIElement?
        let found = poll {
            target = matches.allElementsBoundByIndex.first { $0.isHittable && $0.isEnabled }
            return target != nil
        }
        guard found, let button = target else { return XCTFail("Button '\(label)' not hittable") }
        button.tap()
    }

    private func vialField(id: String, label: String) -> XCUIElement {
        sheetScroll.textFields.matching(NSPredicate(format: "identifier == %@ OR label == %@", id, label)).firstMatch
    }

    private func replaceFieldText(id: String, label: String, with text: String, submit: String? = nil) {
        let field = vialField(id: id, label: label)
        tapSheetRow(field, named: label)
        let current = (field.value as? String) ?? ""
        if !current.isEmpty, current != label, current != "Search compounds" {
            let deletes = String(repeating: XCUIKeyboardKey.delete.rawValue, count: current.count + 2)
            field.typeText(deletes)
        }
        if !text.isEmpty {
            field.typeText(text)
        }
        guard let submit else { return }
        XCTAssertTrue(poll { field.value as? String == text }, "Unexpected text in \(label)")
        // GooseField uses the system Done or Search key. Wait for the sheet to regain the keyboard's space.
        let keyboard = app.keyboards.firstMatch
        guard keyboard.exists else { return }
        let key = keyboard.descendants(matching: .any).matching(
            NSPredicate(format: "label ==[c] %@ OR identifier ==[c] %@", submit, submit)
        ).firstMatch
        XCTAssertTrue(poll { key.exists && key.isHittable }, "Missing \(submit) key for \(label)")
        key.tap()
        XCTAssertTrue(poll { !keyboard.exists }, "\(label) keyboard still visible after \(submit)")
    }

    private func scrollSheetToElement(_ element: XCUIElement, in scroll: XCUIElement) {
        guard scroll.exists else { return }
        for _ in 0..<8 {
            var viewport = scroll.frame.intersection(app.frame)
            let keyboard = app.keyboards.firstMatch
            if keyboard.exists { viewport.size.height = min(viewport.maxY, keyboard.frame.minY) - viewport.minY }
            guard viewport.height > 0 else { return }
            if element.exists && element.isHittable && viewport.contains(element.frame) { return }
            let up = !element.exists || element.frame.midY > viewport.midY
            // Drag in the sheet's side padding, clear of fields, pinned actions and the decimal pad.
            let origin = scroll.coordinate(withNormalizedOffset: .zero)
            let top = origin.withOffset(CGVector(dx: 8, dy: viewport.minY - scroll.frame.minY + viewport.height * 0.25))
            let bottom = top.withOffset(CGVector(dx: 0, dy: viewport.height * 0.5))
            let start = up ? bottom : top
            let end = up ? top : bottom
            start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.05)
        }
    }

    private func containsText(_ fragment: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
    }

    private func poll(timeout: TimeInterval = 8, _ check: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            if check() { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        return false
    }

    private func readActiveLots(from dbPath: String) throws -> [StoredLot] {
        var db: OpaquePointer?
        guard sqlite3_open_v2(dbPath, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK else {
            throw NSError(domain: "VialEditorRoutesUITests.sqlite", code: 1)
        }
        defer { sqlite3_close(db) }
        sqlite3_busy_timeout(db, 5_000)
        let sql = """
            SELECT id, compound_id, label, initial_amount, remaining_amount, unit_label, diluent_ml, last_day_iso
            FROM pk_inventory_lots
            WHERE deleted_at_sec IS NULL
            ORDER BY updated_at ASC, id ASC
            """
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
            throw NSError(domain: "VialEditorRoutesUITests.sqlite", code: 2)
        }
        defer { sqlite3_finalize(stmt) }
        var lots: [StoredLot] = []
        while sqlite3_step(stmt) == SQLITE_ROW {
            let id = String(cString: sqlite3_column_text(stmt, 0))
            let compoundId = String(cString: sqlite3_column_text(stmt, 1))
            let label = String(cString: sqlite3_column_text(stmt, 2))
            let initial = sqlite3_column_double(stmt, 3)
            let remaining = sqlite3_column_double(stmt, 4)
            let unit = String(cString: sqlite3_column_text(stmt, 5))
            let diluent = sqlite3_column_type(stmt, 6) == SQLITE_NULL ? nil : sqlite3_column_double(stmt, 6)
            let lastDay = sqlite3_column_type(stmt, 7) == SQLITE_NULL ? nil : String(cString: sqlite3_column_text(stmt, 7))
            lots.append(StoredLot(id: id, compoundId: compoundId, label: label, initialAmount: initial,
                                  remainingAmount: remaining, unitLabel: unit, diluentMl: diluent, lastDayIso: lastDay))
        }
        return lots
    }
}
