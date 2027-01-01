import XCTest

extension XCUIApplication {
    /// A widget tap comes from Home. XCUIApplication.open launches a new process and loses the open editor.
    @MainActor
    func openDosesWidgetWhileRunning(file: StaticString = #filePath, line: UInt = #line) throws {
        let url = try XCTUnwrap(URL(string: "goose://journal/doses"), file: file, line: line)
        guard state == .runningForeground else {
            return XCTFail("Goose must be in front before leaving for Home", file: file, line: line)
        }
        XCUIDevice.shared.press(.home)
        guard wait(for: .runningBackground, timeout: 5) || state == .runningBackgroundSuspended else {
            return XCTFail("Goose must still be running behind Home", file: file, line: line)
        }
        XCUIDevice.shared.system.open(url)
        XCTAssertTrue(wait(for: .runningForeground, timeout: 15), "The widget URL did not bring Goose back", file: file, line: line)
    }
}

@MainActor
final class GooseDoseWidgetRouteUITests: XCTestCase {
    private func freshInstall() -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-GOOSE_UITEST_COLD_START", UUID().uuidString]
        app.launch()
        XCTAssertTrue(app.descendants(matching: .any)["screen.setup"].waitForExistence(timeout: 30))
        return app
    }

    private func assertDoses(_ app: XCUIApplication) {
        XCTAssertTrue(app.descendants(matching: .any)["screen.doses"].waitForExistence(timeout: 30))
        XCTAssertTrue(app.buttons["tab.journal"].isSelected)
        XCTAssertTrue(app.buttons["journal.segment.doses"].isSelected)
        XCTAssertFalse(app.descendants(matching: .any)["screen.quickLog"].exists)
    }

    func testSetupAndSampleHoldTheLinkUntilAnAdmittedRestart() throws {
        let app = freshInstall()
        let url = try XCTUnwrap(URL(string: "goose://journal/doses"))
        // The first delivery is a cold launch. Redeliver to the running Sample before the explicit restart.
        app.terminate()
        app.open(url)
        let setup = app.descendants(matching: .any)["screen.setup"]
        XCTAssertTrue(setup.waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["tab.journal"].exists)
        let sample = app.buttons["setup.source.sample"]
        guard app.revealSetupTarget(sample) else { return }
        sample.tap()
        XCTAssertTrue(app.sampleMark.waitForExistence(timeout: 30))
        try app.openDosesWidgetWhileRunning()
        XCTAssertTrue(app.sampleMark.waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["tab.today"].isSelected)
        XCTAssertFalse(app.descendants(matching: .any)["screen.doses"].exists)
        app.leaveSample()
        XCTAssertTrue(setup.waitForExistence(timeout: 15))
        app.terminate()
        app.launch()
        XCTAssertTrue(setup.waitForExistence(timeout: 30))
        XCTAssertTrue(app.setupConsent.waitForExistence(timeout: 10))
        XCTAssertEqual(app.setupConsent.value as? String, "0")
        app.acceptSetupAndSkip()
        assertDoses(app)
        app.terminate()
        app.launch()
        XCTAssertTrue(app.buttons["tab.today"].waitForExistence(timeout: 30))
        XCTAssertTrue(app.buttons["tab.today"].isSelected)
        XCTAssertFalse(app.descendants(matching: .any)["screen.doses"].waitForExistence(timeout: 2))
    }

    func testWarmTapFromMoreResetsHistoricalFoodToCurrentDoses() throws {
        let app = freshInstall()
        app.acceptSetupAndSkip()
        let journal = app.buttons["tab.journal"]
        XCTAssertTrue(journal.waitForExistence(timeout: 30))
        journal.tap()
        assertDoses(app)
        let date = app.buttons["date.label"]
        let current = date.label
        XCTAssertFalse(current.isEmpty)
        app.buttons["date.prev"].tap()
        let earlier = expectation(for: NSPredicate(format: "label != %@", current), evaluatedWith: date)
        wait(for: [earlier], timeout: 10)
        app.buttons["journal.segment.food"].tap()
        XCTAssertTrue(app.scrollViews["screen.food"].waitForExistence(timeout: 10))
        XCTAssertNotEqual(date.label, current)
        app.buttons["tab.more"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["screen.more"].waitForExistence(timeout: 10))
        try app.openDosesWidgetWhileRunning()
        assertDoses(app)
        XCTAssertEqual(date.label, current)
        XCTAssertFalse(app.buttons["date.next"].isEnabled)
    }

    func testTapWaitsForExplicitDiscardOfEditedDose() throws {
        let app = freshInstall()
        app.acceptSetupAndSkip()
        openJournalCapture(in: app, mode: "dose")
        pickQuickLogCompound(in: app)
        typeQuickLogFigure(in: app, amount: "100")
        let amount = app.textFields["quickLog.amount"]
        XCTAssertEqual(amount.value as? String, "100")
        try app.openDosesWidgetWhileRunning()
        XCTAssertTrue(app.descendants(matching: .any)["screen.quickLog"].waitForExistence(timeout: 10))
        XCTAssertEqual(amount.value as? String, "100")
        app.buttons["sheet.close"].tap()
        let discard = app.buttons["Discard dose"]
        XCTAssertTrue(discard.waitForExistence(timeout: 5))
        discard.tap()
        assertDoses(app)
    }

    func testDayNoteAndRecurringAnswersEachDeferTheWidgetUntilDismissal() throws {
        let app = freshInstall()
        app.acceptSetupAndSkip()
        let journal = app.buttons["tab.journal"]
        XCTAssertTrue(journal.waitForExistence(timeout: 30))
        journal.tap()
        let behaviours = app.buttons["journal.segment.behaviours"]
        XCTAssertTrue(behaviours.waitForExistence(timeout: 10))
        behaviours.tap()
        let note = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Day note'")).firstMatch
        GooseTodayPage(app: app).reveal(note)
        XCTAssertTrue(note.isHittable)
        note.tap()
        let alert = app.alerts["Day note"]
        let field = alert.textFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        field.tap()
        field.typeText("Synthetic draft")
        XCTAssertEqual(field.value as? String, "Synthetic draft")
        try app.openDosesWidgetWhileRunning()
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        XCTAssertEqual(field.value as? String, "Synthetic draft")
        alert.buttons["Cancel"].tap()
        assertDoses(app)

        behaviours.tap()
        let defaults = app.buttons["behaviours.defaults"]
        GooseTodayPage(app: app).reveal(defaults)
        XCTAssertTrue(defaults.isHittable)
        defaults.tap()
        let done = app.buttons["header.back"]
        XCTAssertTrue(done.waitForExistence(timeout: 10))
        XCTAssertEqual(done.label, "Done")
        try app.openDosesWidgetWhileRunning()
        XCTAssertTrue(done.waitForExistence(timeout: 10))
        XCTAssertEqual(done.label, "Done")
        XCTAssertTrue(done.isHittable)
        done.tap()
        assertDoses(app)
    }
}
