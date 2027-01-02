import XCTest

/// Use an isolated, admitted install. Sample and seeded patient launches hold links themselves.
@MainActor
final class DoseDetailWidgetDraftUITests: XCTestCase {
    private let app = XCUIApplication()

    private func tap(_ target: XCUIElement, file: StaticString = #filePath, line: UInt = #line) {
        let ready = NSPredicate(format: "exists == true AND enabled == true AND hittable == true")
        let wait = XCTNSPredicateExpectation(predicate: ready, object: target)
        XCTAssertEqual(XCTWaiter.wait(for: [wait], timeout: 15), .completed, file: file, line: line)
        target.tap()
    }

    private func logAndPushDose() -> String {
        continueAfterFailure = false
        app.launchArguments = ["-GOOSE_UITEST_COLD_START", UUID().uuidString, "-GOOSE_UITEST_NOW_EPOCH", "1796126400"]
        app.launchEnvironment["TZ"] = "UTC"
        app.launch()
        XCTAssertTrue(app.descendants(matching: .any)["screen.setup"].waitForExistence(timeout: 30))
        app.acceptSetupAndSkip()
        tap(app.buttons["tab.journal"])
        openJournalCapture(in: app, mode: "dose")
        pickQuickLogCompound(in: app, named: "Caffeine")
        typeQuickLogFigure(in: app, amount: "100")
        tap(quickLogCommitButton(in: app))
        XCTAssertTrue(journalCaptureClosed(in: app, commit: "quickLog.commit", timeout: 30))
        let row = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'doses.taken.'")).firstMatch
        XCTAssertTrue(revealOnDosesPage(in: app, row))
        XCTAssertTrue(row.label.contains("Caffeine") && row.label.contains("100 mg"), row.label)
        let id = row.identifier
        push(row)
        return id
    }

    private func push(_ row: XCUIElement) {
        tap(row)
        XCTAssertTrue(app.descendants(matching: .any)["screen.doseDetail"].waitForExistence(timeout: 15))
    }

    private func openEditor(_ id: String) {
        let button = app.buttons[id]
        GooseTodayPage(app: app).reveal(button)
        tap(button)
        XCTAssertTrue(app.buttons["sheet.close"].waitForExistence(timeout: 10))
    }

    private var note: XCUIElement {
        // GooseField uses a vertical TextField, exposed as a text view on some systems.
        app.descendants(matching: .any).matching(NSPredicate(
            format: "label == 'Note' AND elementType IN %@",
            [XCUIElement.ElementType.textField.rawValue, XCUIElement.ElementType.textView.rawValue] as NSArray
        )).firstMatch
    }

    private func queueWidget(whileEditing text: String) throws {
        tap(note)
        note.typeText(text)
        XCTAssertEqual(note.value as? String, text)
        try app.openDosesWidgetWhileRunning()
        XCTAssertTrue(note.waitForExistence(timeout: 10))
        XCTAssertEqual(note.value as? String, text)
    }

    private func assertDelivered() {
        // The dock can become hittable as the sheet leaves, before the pending link pops the detail.
        XCTAssertTrue(app.buttons["sheet.close"].waitForNonExistence(timeout: 10))
        XCTAssertTrue(app.descendants(matching: .any)["screen.doseDetail"].waitForNonExistence(timeout: 15))
        let journal = app.buttons["tab.journal"]
        let ready = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == true AND hittable == true"), object: journal)
        XCTAssertEqual(XCTWaiter.wait(for: [ready], timeout: 15), .completed)
        XCTAssertTrue(journal.isSelected)
        XCTAssertTrue(app.descendants(matching: .any)["screen.doses"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.descendants(matching: .any)["screen.doseDetail"].exists)
        XCTAssertFalse(app.buttons["sheet.close"].exists)
        if !app.buttons["journal.segment.doses"].exists { scrollDosesPageToTop(in: app) }
        XCTAssertTrue(app.buttons["journal.segment.doses"].isSelected)
    }

    func testEditDraftSurvivesWidgetAndKeepEditingUntilExplicitDiscard() throws {
        let id = logAndPushDose()
        openEditor("doseDetail.edit")
        let more = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Note and more'")).firstMatch
        GooseTodayPage(app: app).reveal(more)
        tap(more)
        let draft = "Synthetic edit"
        try queueWidget(whileEditing: draft)
        tap(app.buttons["sheet.back"])
        tap(app.buttons["sheet.close"])
        tap(app.buttons["Keep editing"])
        GooseTodayPage(app: app).reveal(more)
        tap(more)
        XCTAssertTrue(note.waitForExistence(timeout: 5))
        XCTAssertEqual(note.value as? String, draft)

        // A validation failure must keep the editor and its pending destination until explicit discard.
        let halfLife = app.textFields["doseDetail.edit.override"]
        GooseTodayPage(app: app).reveal(halfLife)
        tap(halfLife)
        halfLife.typeText("0")
        tap(app.buttons["sheet.back"])
        let blocked = app.buttons["Enter the half-life"]
        XCTAssertTrue(blocked.waitForExistence(timeout: 5))
        XCTAssertFalse(blocked.isEnabled)
        GooseTodayPage(app: app).reveal(more)
        tap(more)
        XCTAssertTrue(note.waitForExistence(timeout: 5))
        XCTAssertEqual(note.value as? String, draft)
        XCTAssertEqual(halfLife.value as? String, "0")
        tap(app.buttons["sheet.back"])
        tap(app.buttons["sheet.close"])
        tap(app.buttons["Discard changes"])
        assertDelivered()

        let row = app.buttons[id]
        XCTAssertTrue(revealOnDosesPage(in: app, row))
        push(row)
        openEditor("doseDetail.edit")
        XCTAssertTrue(app.buttons["No changes yet"].waitForExistence(timeout: 5))
        GooseTodayPage(app: app).reveal(more)
        tap(more)
        XCTAssertTrue(note.waitForExistence(timeout: 5))
        XCTAssertNotEqual(note.value as? String, draft)
    }

    func testFeltDraftWaitsForSaveThenCleanSwipeAndOrdinaryWidgetTapWork() throws {
        let id = logAndPushDose()
        openEditor("doseDetail.felt")
        let draft = "Synthetic follow up"
        try queueWidget(whileEditing: draft)
        tap(app.buttons["Save note"])
        assertDelivered()

        let row = app.buttons[id]
        XCTAssertTrue(revealOnDosesPage(in: app, row))
        push(row)
        openEditor("doseDetail.felt")
        // The dated row also speaks its note. Count only the exact text inside the reopened sheet.
        let list = app.scrollViews["sheet.scroll"]
        XCTAssertTrue(list.descendants(matching: .any)["Notes, 1"].waitForExistence(timeout: 10))
        let saved = list.staticTexts.matching(NSPredicate(format: "label == %@", draft))
        XCTAssertTrue(saved.firstMatch.waitForExistence(timeout: 10))
        XCTAssertEqual(saved.count, 1)

        // The detail behind the sheet also says "How it felt". Only the sheet title
        // shares the Close button's line above the scrolling notes.
        let close = app.buttons["sheet.close"]
        let headerY = close.frame.midY
        let scroll = list.frame
        let titles = app.descendants(matching: .any).matching(NSPredicate(format: "label == 'How it felt'"))
        let heading = try XCTUnwrap(titles.allElementsBoundByIndex.first {
            let frame = $0.frame
            return frame.minY <= headerY && headerY <= frame.maxY && frame.maxY <= scroll.minY
        })
        let start = heading.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: scroll.height * 0.75)),
                    withVelocity: .fast, thenHoldForDuration: 0)
        XCTAssertTrue(close.waitForNonExistence(timeout: 10))
        XCTAssertTrue(list.waitForNonExistence(timeout: 10))
        let detail = app.buttons["doseDetail.felt"]
        let returned = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == true AND hittable == true"), object: detail)
        XCTAssertEqual(XCTWaiter.wait(for: [returned], timeout: 10), .completed)
        XCTAssertEqual(detail.label, "How it felt, 1 note")
        try app.openDosesWidgetWhileRunning()
        assertDelivered()

        // Neither the deferred link nor the clean tap may survive consumption.
        app.terminate()
        app.launch()
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 30))
        XCTAssertTrue(app.buttons["tab.today"].isSelected)
        XCTAssertFalse(app.descendants(matching: .any)["screen.doses"].waitForExistence(timeout: 2))
    }
}
