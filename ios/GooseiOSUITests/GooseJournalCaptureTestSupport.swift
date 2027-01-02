import XCTest

@MainActor
extension XCTestCase {
    /// Done can already be hittable at the bottom of the sheet before the pad slides in.
    /// Start a fresh pair of observations for each keyboard presentation.
    func captureKeyboardSettled(in app: XCUIApplication) -> () -> Bool {
        let keyboard = app.keyboards.firstMatch
        let done = app.buttons["entry.keyboardDone"]
        var previous: [CGRect] = []
        return {
            guard keyboard.exists, done.exists, done.isHittable else { previous = []; return false }
            let pad = keyboard.frame
            let button = done.frame
            let window = app.windows.firstMatch.frame
            guard !pad.isEmpty, window.contains(CGPoint(x: pad.midX, y: pad.midY)),
                  !button.isEmpty, window.contains(button), button.maxY < pad.midY else {
                previous = []
                return false
            }
            defer { previous = [pad, button] }
            return previous == [pad, button]
        }
    }

    func openJournalCapture(in app: XCUIApplication, mode: String,
                            file: StaticString = #filePath, line: UInt = #line) {
        let bar = app.buttons["capture.bar"]
        let ready = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == true AND enabled == true AND hittable == true"),
                                              object: bar)
        guard XCTWaiter.wait(for: [ready], timeout: 30) == .completed else {
            XCTFail("The capture bar never became actionable", file: file, line: line)
            return
        }
        bar.tap()
        let button = app.buttons["capture.mode.\(mode)"]
        XCTAssertTrue(button.waitForExistence(timeout: 5) && button.isSelected, "Incorrect capture mode", file: file, line: line)
    }

    func quickLogCommitButton(in app: XCUIApplication) -> XCUIElement {
        app.buttons["quickLog.commit"].firstMatch
    }

    func journalCaptureClosed(in app: XCUIApplication, commit: String, timeout: TimeInterval) -> Bool {
        let target = commit == "quickLog.commit"
            ? app.descendants(matching: .any).matching(identifier: commit).firstMatch
            : app.buttons[commit]
        let dismissed = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: target)
        return XCTWaiter.wait(for: [dismissed], timeout: timeout) == .completed
            && app.buttons["capture.bar"].waitForExistence(timeout: timeout)
    }

    func waitForCaptureTarget(in app: XCUIApplication, value: String) -> Bool {
        let target = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == true AND value == %@", value),
                                               object: app.buttons["capture.bar"])
        return XCTWaiter.wait(for: [target], timeout: 15) == .completed
    }

    /// Picks `compoundName` in Design B `QuickLogSheet` via `All compounds` (when empty) or `quickLog.compound` (`All`).
    func pickQuickLogCompound(in app: XCUIApplication, named compoundName: String = "Caffeine",
                              file: StaticString = #filePath, line: UInt = #line) {
        let allButton = app.buttons["quickLog.compound"]
        if allButton.exists && allButton.isHittable {
            allButton.tap()
        } else {
            let allCompounds = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'All compounds'")).firstMatch
            for _ in 0..<4 where !(allCompounds.exists && allCompounds.isHittable) {
                app.swipeUp()
            }
            XCTAssertTrue(allCompounds.waitForExistence(timeout: 5), "All compounds row missing in QuickLogSheet", file: file, line: line)
            allCompounds.tap()
        }
        let target = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", compoundName)).firstMatch
        for _ in 0..<5 where !(target.exists && target.isHittable) {
            if target.waitForExistence(timeout: 1.5) && target.isHittable { break }
            app.swipeUp()
        }
        XCTAssertTrue(target.waitForExistence(timeout: 5) && target.isHittable,
                      "\(compoundName) option missing in compound picker", file: file, line: line)
        target.tap()
    }

    /// Enters `amount` into Design B `QuickLogSheet` via `GooseFigure` (`quickLog.figure`) + `GooseFigureKeyboard`,
    /// selecting `defaultUnit` (`"mg"`) and `defaultRoute` (`"Oral"`) when an empty store asks for them.
    func typeQuickLogFigure(in app: XCUIApplication, amount: String, defaultUnit: String = "mg", defaultRoute: String = "Oral",
                            file: StaticString = #filePath, line: UInt = #line) {
        let figureContainer = app.descendants(matching: .any).matching(identifier: "quickLog.figure").firstMatch
        XCTAssertTrue(figureContainer.waitForExistence(timeout: 5),
                      "quickLog.figure container missing", file: file, line: line)
        let editButton = figureContainer.buttons.matching(
            NSPredicate(format: "NOT (label BEGINSWITH 'Unit')")
        ).firstMatch
        XCTAssertTrue(editButton.waitForExistence(timeout: 5) && editButton.isHittable,
                      "quickLog.figure edit button missing", file: file, line: line)
        let done = app.buttons["entry.keyboardDone"]
        for _ in 0..<3 {
            editButton.tap()
            if done.waitForExistence(timeout: 1.5) || app.keyboards.element.waitForExistence(timeout: 1.0) { break }
        }
        XCTAssertTrue(done.exists || app.keyboards.element.exists,
                      "GooseFigureKeyboard did not become first responder", file: file, line: line)
        app.typeText(amount)
        if done.exists && done.isHittable {
            done.tap()
        }
        let unitPrompt = figureContainer.buttons.matching(
            NSPredicate(format: "label CONTAINS[c] 'not chosen' OR value == 'Choose a unit'")
        ).firstMatch
        if unitPrompt.exists {
            for _ in 0..<3 where !unitPrompt.isHittable { app.swipeDown() }
            XCTAssertTrue(unitPrompt.isHittable, "Unit menu button not hittable in QuickLogSheet", file: file, line: line)
            unitPrompt.tap()
            let menu = app.descendants(matching: .any).matching(identifier: "goose.menu").firstMatch
            XCTAssertTrue(menu.waitForExistence(timeout: 5),
                          "Unit menu did not open in QuickLogSheet", file: file, line: line)
            let rowId = "goose.menu.\(defaultUnit.uppercased())"
            let choice = menu.buttons.matching(
                NSPredicate(format: "identifier == %@ OR label == %@ OR label BEGINSWITH %@",
                            rowId, defaultUnit, "\(defaultUnit), ")
            ).firstMatch
            XCTAssertTrue(choice.waitForExistence(timeout: 5),
                          "Unit \(defaultUnit) missing in QuickLogSheet unit menu", file: file, line: line)
            let settleDeadline = Date().addingTimeInterval(1.0)
            while !choice.isHittable && Date() < settleDeadline {
                RunLoop.current.run(until: Date().addingTimeInterval(0.05))
            }
            for _ in 0..<3 where !choice.isHittable { menu.swipeUp() }
            XCTAssertTrue(choice.isHittable,
                          "Unit \(defaultUnit) not hittable in QuickLogSheet unit menu", file: file, line: line)
            choice.tap()
            let closeDeadline = Date().addingTimeInterval(2.0)
            while menu.exists && Date() < closeDeadline {
                RunLoop.current.run(until: Date().addingTimeInterval(0.05))
            }
        }
        let routePrompt = app.buttons.matching(
            NSPredicate(format: "label BEGINSWITH 'Route' AND label CONTAINS 'Choose'")
        ).firstMatch
        if routePrompt.exists {
            for _ in 0..<4 where !routePrompt.isHittable { app.swipeUp() }
            XCTAssertTrue(routePrompt.isHittable, "Route row not hittable in QuickLogSheet", file: file, line: line)
            routePrompt.tap()
            let routeChoice = app.buttons.matching(
                NSPredicate(format: "label == %@ OR label BEGINSWITH %@", defaultRoute, "\(defaultRoute), ")
            ).firstMatch
            XCTAssertTrue(routeChoice.waitForExistence(timeout: 5) && routeChoice.isHittable,
                          "Route \(defaultRoute) missing in QuickLogSheet route pane", file: file, line: line)
            routeChoice.tap()
        }
    }

    func quickLogTimeWheelMatches(_ wheel: XCUIElement, digits: String) -> Bool {
        let raw = ((wheel.value as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if raw.hasPrefix(digits) { return true }
        if let expected = Int(digits), let leading = raw.split(whereSeparator: { !$0.isNumber }).first, let actual = Int(leading) {
            return actual == expected
        }
        return false
    }

    func assertQuickLogTimeWheel(_ wheel: XCUIElement, matches digits: String, name: String,
                                 file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertTrue(quickLogTimeWheelMatches(wheel, digits: digits),
                      "GooseTimePicker \(name) wheel did not stay on \(digits): \(wheel.value ?? "-")",
                      file: file, line: line)
    }

    /// Scrolls a 24-hour `GooseTimePicker` wheel to `digits` (`"02"`, `"15"`, etc.), repeating across long spans
    /// (such as `:59 -> :15`) and nudging if the wheel already rests on `digits` so `GooseTimePicker.isSet` turns on.
    func adjustQuickLogTimeWheel(_ wheel: XCUIElement, to digits: String, forceTurn: Bool = false,
                                 file: StaticString = #filePath, line: UInt = #line) {
        if forceTurn && quickLogTimeWheelMatches(wheel, digits: digits) {
            wheel.adjust(toPickerWheelValue: digits == "00" ? "05" : "00")
        }
        for _ in 0..<6 where !quickLogTimeWheelMatches(wheel, digits: digits) {
            wheel.adjust(toPickerWheelValue: digits)
        }
        XCTAssertTrue(quickLogTimeWheelMatches(wheel, digits: digits),
                      "Time wheel did not reach \(digits): \(wheel.value ?? "-")", file: file, line: line)
    }

    /// The preview expands after typing and can move Taken behind the pinned actions.
    func revealQuickLogTakenRow(in app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let row = app.buttons["capture.takenRow"]
        let scroll = app.scrollViews["sheet.scroll"].firstMatch
        XCTAssertTrue(scroll.waitForExistence(timeout: 5), file: file, line: line)
        for _ in 0..<8 {
            let viewport = scroll.frame
            if row.exists && row.isHittable && viewport.contains(row.frame) { return row }
            let up = !row.exists || row.frame.midY > viewport.midY
            let start = scroll.coordinate(withNormalizedOffset: CGVector(dx: 0.04, dy: up ? 0.76 : 0.24))
            let end = scroll.coordinate(withNormalizedOffset: CGVector(dx: 0.04, dy: up ? 0.24 : 0.76))
            start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0)
        }
        XCTAssertTrue(row.exists && row.isHittable, "Taken row missing on QuickLogSheet", file: file, line: line)
        return row
    }

    /// Opens Design B `QuickLogSheet`'s `Taken` row (`.taken` pane), turns the 24h `GooseTimePicker` wheels to `hour:minute`,
    /// and confirms `"Use ..."`.
    func pickQuickLogPastTime(in app: XCUIApplication, hour: String, minute: String,
                              file: StaticString = #filePath, line: UInt = #line) {
        let takenRow = revealQuickLogTakenRow(in: app, file: file, line: line)
        XCTAssertTrue(takenRow.label == "Taken, No time",
                      "Past-day Taken row did not start unset: \(takenRow.label)", file: file, line: line)
        takenRow.tap()
        XCTAssertFalse(app.buttons["time.now"].exists, "Past-day Taken pane offered Now", file: file, line: line)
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
        let useButton = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Use ' AND label != 'Use now'")).firstMatch
        XCTAssertTrue(useButton.waitForExistence(timeout: 5) && useButton.isEnabled,
                      "Use time button did not activate for \(hour):\(minute)", file: file, line: line)
        useButton.tap()
        XCTAssertTrue(takenRow.waitForExistence(timeout: 5) && takenRow.label.contains("\(hour):\(minute)"),
                      "Taken row did not reflect \(hour):\(minute): \(takenRow.label)", file: file, line: line)
    }

    /// Scrolls `DosesScreen` (`GoosePage` `LazyVStack`) along the left margin until `target` is materialized and in view above the dock.
    @discardableResult
    func revealOnDosesPage(in app: XCUIApplication, _ target: XCUIElement, timeout: TimeInterval = 20) -> Bool {
        let onBoard = app.descendants(matching: .any).matching(identifier: "doses.onBoard").firstMatch
        if !target.exists { _ = onBoard.waitForExistence(timeout: timeout) }
        let window = app.windows.firstMatch
        let bar = app.buttons["capture.bar"]
        let winFrame = window.exists ? window.frame : CGRect(x: 0, y: 0, width: 402, height: 874)
        let top = winFrame.minY + 108
        func currentBottom() -> CGFloat {
            bar.exists ? (bar.frame.minY - 6) : (winFrame.maxY - 92)
        }
        func targetState() -> (frame: CGRect, ready: Bool)? {
            guard target.exists, let snap = try? target.snapshot() else { return nil }
            let bottom = currentBottom()
            let frame = snap.frame
            let inBand = !frame.isEmpty && frame.maxY <= bottom && frame.minY >= top - 16
            let interactive = snap.elementType == .staticText || snap.elementType == .other || target.isHittable
            return (frame, inBand && interactive)
        }
        func drag(up: Bool, points: CGFloat = 260) {
            let start = window.coordinate(withNormalizedOffset: CGVector(dx: 0.08, dy: up ? 0.72 : 0.26))
            start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: up ? -points : points)),
                        withVelocity: .slow, thenHoldForDuration: 0.12)
        }
        if targetState()?.ready == true { return true }
        var sawTarget = false
        for _ in 0..<18 {
            if let state = targetState() {
                sawTarget = true
                if state.ready { return true }
                let bottom = currentBottom()
                if state.frame.minY < top - 16 {
                    drag(up: false, points: min(260, max(72, top + 36 - state.frame.minY)))
                } else if state.frame.maxY > bottom {
                    drag(up: true, points: min(260, max(72, state.frame.maxY - bottom + 36)))
                } else {
                    drag(up: true, points: 96)
                }
            } else {
                drag(up: true, points: 260)
            }
        }
        if !sawTarget {
            for _ in 0..<14 {
                if let state = targetState() {
                    if state.ready { return true }
                    let bottom = currentBottom()
                    if state.frame.minY < top - 16 {
                        drag(up: false, points: min(260, max(72, top + 36 - state.frame.minY)))
                    } else if state.frame.maxY > bottom {
                        drag(up: true, points: min(260, max(72, state.frame.maxY - bottom + 36)))
                    } else {
                        break
                    }
                } else {
                    drag(up: false, points: 260)
                }
            }
        }
        return targetState()?.ready == true
    }

    /// Scrolls `DosesScreen` back to the top so `GooseHeader` (`strap.chip`, `date.prev`, `date.next`, `date.today`) and `JournalTabs` sit cleanly below the pinned title bar.
    func scrollDosesPageToTop(in app: XCUIApplication) {
        let prev = app.buttons["date.prev"].firstMatch
        let strap = app.buttons["strap.chip"].firstMatch
        let title = app.descendants(matching: .any).matching(identifier: "header.title").firstMatch
        let segment = app.buttons["journal.segment.doses"].firstMatch
        let window = app.windows.firstMatch
        for _ in 0..<12 {
            if strap.exists && prev.exists {
                let belowPinnedTitle = !title.exists || prev.frame.minY >= title.frame.maxY - 2
                let segReady = !segment.exists || segment.isHittable
                if belowPinnedTitle && prev.isHittable && strap.isHittable && segReady { return }
            }
            let start = window.coordinate(withNormalizedOffset: CGVector(dx: 0.08, dy: 0.26))
            start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: 320)),
                        withVelocity: .slow, thenHoldForDuration: 0.12)
        }
    }
}
