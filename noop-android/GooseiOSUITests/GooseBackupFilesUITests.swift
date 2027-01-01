import XCTest

/// On a cold install (`-GOOSE_UITEST_COLD_START <token>`, see `GooseColdStartUITests`), past Setup: More's source
/// rows are live, the import row opens the system's Files picker, the backup export stages a file and opens the
/// system's save sheet, and cancelling either changes nothing. Nothing is picked or saved here; the stores this install
/// reads are its own temporary ones.
@MainActor
final class GooseBackupFilesUITests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() async throws {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = [GooseColdStartUITests.coldStartArgument, UUID().uuidString]
    }

    /// Launches cold, skips Setup and opens More.
    private func openMore() {
        app.launch()
        let skip = app.buttons["setup.skip"]
        XCTAssertTrue(skip.waitForExistence(timeout: 30), "a cold launch did not land on Setup")
        app.acceptSetupAndSkip()
        let more = app.buttons["tab.more"]
        XCTAssertTrue(more.waitForExistence(timeout: 15))
        more.tap()
        XCTAssertTrue(element("screen.more").waitForExistence(timeout: 10))
    }

    func testMoreSourceRowsAreLiveAndTheImportRowOpensFiles() throws {
        openMore()
        app.openDataSources()
        // All four sources are offered on live data, each with its scope, and none says it is missing from the build.
        for id in ["more.healthStatus", "more.source.strap", "more.source.archive", "more.source.sample"] {
            let row = app.buttons[id]
            XCTAssertTrue(row.exists && row.isEnabled, id)
            XCTAssertGreaterThanOrEqual(row.frame.height, GooseColdStartUITests.rowHeight, "\(id) \(row.frame)")
            XCTAssertFalse(row.label.contains("Not in this build"), row.label)
            XCTAssertFalse(row.label.localizedCaseInsensitiveContains("noopbak"), row.label)
        }
        // Only the picker hosted by this app can receive this tap. A background document
        // service may have a Cancel button even when UIKit rejected the presentation.
        let cancel = app.buttons["Cancel"].firstMatch
        let archive = app.buttons["more.source.archive"]
        let close = app.buttons["more.sources.close"]
        let originalLabel = archive.label
        let ready = NSPredicate(format: "exists == true AND enabled == true AND hittable == true")
        let gone = NSPredicate(format: "exists == false")
        XCTAssertFalse(cancel.exists, "Files is open before a tap")
        snapshot("r203-files-01-more-sources")

        for attempt in 1...2 {
            archive.tap()
            let presented = XCTNSPredicateExpectation(predicate: ready, object: cancel)
            XCTAssertEqual(XCTWaiter.wait(for: [presented], timeout: 15), .completed, "Files did not open on attempt \(attempt)")
            XCTAssertFalse(app.alerts.firstMatch.exists)
            XCTAssertFalse(archive.exists && archive.isHittable, "The picker did not cover Data sources")
            if attempt == 1 { snapshot("r203-files-02-import-picker") }
            cancel.tap()
            let dismissed = XCTNSPredicateExpectation(predicate: gone, object: cancel)
            let returned = XCTNSPredicateExpectation(predicate: ready, object: archive)
            XCTAssertEqual(XCTWaiter.wait(for: [dismissed, returned], timeout: 10), .completed, "Files did not return to Data sources")
            XCTAssertTrue(close.exists && close.isHittable)
            XCTAssertEqual(archive.label, originalLabel)
            XCTAssertFalse(archive.label.contains("imported") || archive.label.contains("Importing"), archive.label)
            XCTAssertFalse(element("source.notice").exists)
            XCTAssertFalse(app.alerts.firstMatch.exists)
        }

        close.tap()
        let closed = XCTNSPredicateExpectation(predicate: gone, object: archive)
        XCTAssertEqual(XCTWaiter.wait(for: [closed], timeout: 10), .completed)
        app.openDataSources()
        XCTAssertTrue(archive.isEnabled && archive.label == originalLabel)
        XCTAssertFalse(cancel.exists)
        XCTAssertFalse(element("source.notice").exists)
        XCTAssertFalse(app.alerts.firstMatch.exists)
    }

    func testCancellingRestoreTwiceLeavesBothBackupActionsUsable() {
        openMore()
        let backup = app.buttons["more.backup"]
        for _ in 0..<8 where !backup.isHittable { app.swipeUp() }
        backup.tap()
        let restore = app.buttons["backup.import"]
        XCTAssertTrue(restore.waitForExistence(timeout: 10))
        for _ in 0..<2 {
            for _ in 0..<4 where !restore.isHittable { app.swipeUp() }
            restore.tap()
            XCTAssertTrue(poll(timeout: 15) { self.pickerCancel.exists })
            pickerCancel.tap()
            XCTAssertTrue(waitGone(pickerCancel))
            XCTAssertFalse(app.alerts.firstMatch.exists)
            XCTAssertFalse(element("backup.status").exists)
            XCTAssertFalse(element("source.notice").exists)
            XCTAssertTrue(restore.isEnabled)
            XCTAssertTrue(app.buttons["backup.export"].isEnabled)
        }
    }

    func testBackupExportStagesAFileOpensTheSaveSheetAndCancelLeavesNothingBehind() throws {
        openMore()
        let backup = app.buttons["more.backup"]
        for _ in 0..<8 where !backup.isHittable { app.swipeUp() }
        backup.tap()
        XCTAssertTrue(element("screen.backupRestore").waitForExistence(timeout: 10), "Backup opened another page")
        let export = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Export local backup'")).firstMatch
        for _ in 0..<6 where !(export.exists && export.isHittable) { app.swipeUp() }
        XCTAssertTrue(export.isHittable, "no backup export on Backup")
        XCTAssertEqual(status, "(no status)")
        snapshot("r203-files-03-more-data")

        export.tap()
        let foundFirst = poll(timeout: 30) { self.saveButton.exists }
        if let dir = ProcessInfo.processInfo.environment["TEST_RUNNER_GOOSE_CAPTURE_DIR"]
            ?? ProcessInfo.processInfo.environment["GOOSE_CAPTURE_DIR"], !dir.isEmpty {
            let shot = app.windows.firstMatch.screenshot().pngRepresentation
            try? shot.write(to: URL(fileURLWithPath: dir).appendingPathComponent("r4-export-backup-ios272.png"), options: .atomic)
        }
        XCTAssertTrue(foundFirst, "the export did not open the save sheet: \(status)")
        snapshot("r203-files-04-export-sheet")
        cancelExport()
        // The staged file is handed back before the row says so, and the row can be used again.
        XCTAssertTrue(waitStatus("Backup not saved"), "after a cancel the row says: \(status)")
        XCTAssertTrue(export.isEnabled)
        XCTAssertFalse(status.localizedCaseInsensitiveContains("noopbak"), status)
        snapshot("r203-files-05-export-cancelled")

        // A second export stages again (the first left nothing in its way), and cancels as cleanly.
        export.tap()
        XCTAssertTrue(poll(timeout: 30) { self.saveButton.exists }, "a second export did not open the save sheet: \(status)")
        cancelExport()
        XCTAssertTrue(waitStatus("Backup not saved"), status)
    }

    /// Sample data from More: the mark appears, live sources and the export go quiet, and the switch opens Today on live
    /// data (this install has finished Setup, so it is never Setup again).
    func testSampleFromMoreTurnsLiveSourcesOffAndExitReturnsToLiveData() throws {
        openMore()
        let mark = app.sampleMark
        XCTAssertFalse(mark.exists)
        app.setSample(true)
        XCTAssertTrue(mark.waitForExistence(timeout: 15), "no way out of sample data")
        mark.tap() // the pages stand up new at Today, and the mark opens More
        XCTAssertTrue(element("screen.more").waitForExistence(timeout: 10))
        // No live source and no backup can be reached from here. The rows say why, and take no tap.
        XCTAssertFalse(app.buttons["more.dataSources"].exists, "Data sources can be tapped in sample data")
        XCTAssertFalse(app.buttons["more.backup"].exists, "Backup can be tapped in sample data")
        XCTAssertTrue(app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS 'Not in sample data'")).firstMatch.exists)
        XCTAssertFalse(pickerCancel.exists || saveButton.exists, "sample data opened a save sheet")
        XCTAssertFalse(app.buttons["backup.export"].exists)
        XCTAssertFalse(app.buttons["backup.import"].exists)
        XCTAssertFalse(app.buttons["backup.kept.save"].exists)
        snapshot("r203-files-06-sample-more")

        app.setSample(false)
        XCTAssertTrue(waitGone(mark), "the mark stayed after sample data was turned off")
        XCTAssertTrue(app.buttons["tab.more"].waitForExistence(timeout: 15), "no pages after leaving sample data")
        XCTAssertFalse(element("screen.setup").exists, "leaving sample data showed Setup on a finished install")
        app.buttons["tab.more"].tap()
        XCTAssertTrue(element("screen.more").waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["more.backup"].waitForExistence(timeout: 10), "Backup stayed off after sample data")
        app.openDataSources()
        XCTAssertTrue(app.buttons["more.source.archive"].isEnabled)
        XCTAssertTrue(app.buttons["more.healthStatus"].isEnabled, "Apple Health stayed off after sample data")
    }

    /// The save sheet belongs to the system's document service on iOS 26/27; search both app and service.
    private var saveButton: XCUIElement {
        let own = app.buttons["Save"].firstMatch
        if own.exists { return own }
        let ownMove = app.buttons["Move"].firstMatch
        if ownMove.exists { return ownMove }
        let service = XCUIApplication(bundleIdentifier: "com.apple.DocumentManagerUICore.Service")
        let svcSave = service.buttons["Save"].firstMatch
        if svcSave.exists { return svcSave }
        let svcMove = service.buttons["Move"].firstMatch
        return svcMove.exists ? svcMove : own
    }

    private func cancelExport() {
        // On iOS 26, a folder opens with Browse and Save. Return to Browse before looking for Cancel.
        let window = app.windows.firstMatch
        let sheetTop = saveButton.frame.minY - window.frame.minY - 12
        let browse = app.buttons["BackButton"].firstMatch
        if !pickerCancel.exists && browse.exists && browse.isHittable {
            browse.tap()
        }
        if pickerCancel.exists && pickerCancel.isHittable {
            pickerCancel.tap()
        } else {
            let top = window.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0))
            let grab = top.withOffset(CGVector(dx: 0, dy: sheetTop))
            grab.press(forDuration: 0.05, thenDragTo: grab.withOffset(CGVector(dx: 0, dy: window.frame.height * 0.7)))
        }
        XCTAssertTrue(waitGone(saveButton), "the save sheet did not close")
    }

    /// The Files picker's and the save sheet's Cancel. The sheet belongs to the system's document service, drawn inside
    /// the app; the query looks in both.
    private var pickerCancel: XCUIElement {
        let own = app.buttons["Cancel"]
        if own.exists { return own }
        let service = XCUIApplication(bundleIdentifier: "com.apple.DocumentManagerUICore.Service").buttons["Cancel"]
        return service.exists ? service : own
    }

    private var status: String {
        let line = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'Backup saved' OR label BEGINSWITH 'Backup not saved' OR label BEGINSWITH 'Preparing'")).firstMatch
        return line.exists ? line.label : "(no status)"
    }

    private func waitStatus(_ words: String) -> Bool { poll { self.status == words } }
    private func waitGone(_ element: XCUIElement) -> Bool { poll { !element.exists } }

    private func poll(timeout: TimeInterval = 10, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            if condition() { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        return condition()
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
