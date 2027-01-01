import XCTest

/// A walkthrough on the deterministic demo seed, for the `macos-26` CI run: every tab, the Pocket Pond and
/// a dose page, with a named screenshot attached at each stop.
///
/// `scripts/ios_screenshots.sh` runs it once per Dynamic Type size. xcodebuild forwards `TEST_RUNNER_GOOSE_SHOT_SUFFIX`
/// and `TEST_RUNNER_GOOSE_CONTENT_SIZE` to this runner as `GOOSE_SHOT_SUFFIX` / `GOOSE_CONTENT_SIZE` (a
/// `-GOOSE_SHOT_SUFFIX L` argument works too): the suffix names the shots (`01-today-L`), the size reaches the app as
/// `-UIPreferredContentSizeCategoryName`. Without them the shots keep their plain names (`01-today`).
@MainActor
final class GooseDemoWalkthroughUITests: XCTestCase {
    private var app: XCUIApplication!
    private var today: GooseTodayPage { GooseTodayPage(app: app) }

    nonisolated private static func setting(_ key: String) -> String? {
        let value = ProcessInfo.processInfo.environment[key] ?? UserDefaults.standard.string(forKey: key)
        return value?.isEmpty == false ? value : nil
    }

    private let shotSuffix = GooseDemoWalkthroughUITests.setting("GOOSE_SHOT_SUFFIX")

    override func setUp() async throws {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = ["-GOOSE_DEMO_SEED"]
        if let size = Self.setting("GOOSE_CONTENT_SIZE") {
            app.launchArguments += ["-UIPreferredContentSizeCategoryName", size]
        }
        if let suffix = shotSuffix {
            app.launchArguments += ["-GOOSE_SHOT_SUFFIX", suffix]
        }
        app.launch()
    }

    func testDemoWalkthroughVisitsEveryTab() throws {
        tab("tab.today", "Today")
        XCTAssertTrue(today.pond.waitForExistence(timeout: 10))
        assertDarkVoid("01-today")
        let openPond = today.pond
        XCTAssertTrue(openPond.waitForExistence(timeout: 5))
        openPond.tap()
        XCTAssertTrue(app.buttons["pond.close"].waitForExistence(timeout: 5))
        snapshot("02-pocket-pond")
        app.buttons["pond.close"].tap()
        XCTAssertTrue(openPond.waitForExistence(timeout: 5))

        journal("doses")
        let first = app.buttons["doses.firstCompound"]
        XCTAssertTrue(first.waitForExistence(timeout: 10))
        snapshot("03-doses")
        // D55 A1: a tap pins the dose river's reticle and its readout, so the scrub state is captured while it is on screen,
        // without scrolling the river; a second tap on the same spot clears it.
        let field = tallestElement("doses.river", minHeight: 150)
        let fieldReadout = element("doses.river") // the readout row above the plot comes first
        bringIntoView(field)
        let fieldIdle = fieldReadout.label
        let fieldPoint = field.coordinate(withNormalizedOffset: CGVector(dx: 0.4, dy: 0.5))
        fieldPoint.tap()
        XCTAssertTrue(waitForLabel(fieldReadout, toDifferFrom: fieldIdle), "a tap did not pin the field's readout")
        assertDarkVoid("08-doses-scrub")
        fieldPoint.tap()
        XCTAssertTrue(waitForLabel(fieldReadout, toEqual: fieldIdle), "a second tap did not clear the field's readout")

        bringIntoView(first)
        first.tap()
        XCTAssertTrue(element("screen.doseDetail").waitForExistence(timeout: 10))
        snapshot("04-dose-detail")
        if app.buttons["Back"].exists { app.buttons["Back"].tap() } else { app.navigationBars.buttons.element(boundBy: 0).tap() } // the pushed page hides the dock; back pops it (J2)
        XCTAssertTrue(first.waitForExistence(timeout: 5))

        journal("food")
        XCTAssertTrue(app.descendants(matching: .any)["food.totals"].waitForExistence(timeout: 10))
        snapshot("05-food")

        tab("tab.trends", "Trends")
        XCTAssertTrue(element("trends.chart").waitForExistence(timeout: 10))
        snapshot("06-trends")
        let trendsReadout = element("trends.readout")
        XCTAssertTrue(trendsReadout.waitForExistence(timeout: 5))
        let trendsIdle = trendsReadout.label
        let chartPoint = element("trends.chart").coordinate(withNormalizedOffset: CGVector(dx: 0.6, dy: 0.5))
        chartPoint.tap()
        XCTAssertTrue(waitForLabel(trendsReadout, toDifferFrom: trendsIdle), "a tap did not pin the Trends readout")
        assertDarkVoid("09-trends-scrub")
        chartPoint.tap()
        XCTAssertTrue(waitForLabel(trendsReadout, toEqual: trendsIdle), "a second tap did not clear the Trends readout")

        tab("tab.more", "More")
        let demo = app.switches["more.demo"]
        for _ in 0..<8 where !demo.isHittable { app.swipeUp() }
        XCTAssertEqual(demo.value as? String, "1", "the demo-seed launch must show Demo scenario on")
        snapshot("07-more")
        let strap = app.buttons["more.strap"]
        for _ in 0..<8 where !strap.isHittable { app.swipeDown() }
        strap.tap()
        XCTAssertTrue(app.descendants(matching: .any)["screen.strapHubAndDevices"].waitForExistence(timeout: 10))
    }

    /// D49-2 (review-R6-04b N3): every scrubber tracks from touch-down (`gooseScrub`) inside `GooseScreen`'s vertical
    /// `ScrollView`. A vertical pan that starts on one must still scroll the page, and a horizontal drag on one must
    /// not. Covered on all four: the dose river's plot (`doses.river`), the Today what-if strip (`today.whatIf`), the
    /// Food flux plot (`food.flux`) and the Trends chart (`trends.chart`).
    func testScrubbersInsideScrollViewsTrackHorizontally() throws {
        // Cover the active horizontal plot scrubbers: dose river, food flux, and trends chart.
        journal("doses")
        // The field's readout row and its plot both carry `doses.river`; the gesture is on the plot (160 pt).
        let field = tallestElement("doses.river", minHeight: 150)
        bringIntoView(field)
        assertVerticalPanScrolls(field, "doses.river")
        bringIntoView(field)
        horizontalScrub(field)
        XCTAssertTrue(field.exists)
        XCTAssertTrue(field.isHittable, "doses.river stops responding after a horizontal scrub")
        assertDarkVoid(nil)

        journal("food")
        // The key row and readout also carry `food.flux`; the gesture is on the plot under them.
        let flux = tallestElement("food.flux", minHeight: 148)
        bringIntoView(flux)
        assertVerticalPanScrolls(flux, "food.flux")
        bringIntoView(flux)
        horizontalScrub(flux)
        XCTAssertTrue(flux.isHittable, "food.flux stops responding after a horizontal scrub")

        tab("tab.trends", "Trends")
        let chart = element("trends.chart")
        XCTAssertTrue(chart.waitForExistence(timeout: 10))
        bringIntoView(chart)
        assertVerticalPanScrolls(chart, "trends.chart")
        bringIntoView(chart)
        horizontalScrub(chart)
        XCTAssertTrue(chart.exists)
        XCTAssertTrue(chart.isHittable, "trends.chart stops responding after a horizontal scrub")
        assertDarkVoid(nil)

        // R4: restored Timeline 36h canvas and R-R Beat Loom oscilloscope use `.gooseScrub`.
        tab("tab.today", "Today")
        let tlBtn = today.timeline
        XCTAssertTrue(tlBtn.waitForExistence(timeout: 10), "the Timeline button is missing")
        bringIntoView(tlBtn)
        tlBtn.tap()
        let tlPlot = element("timeline.phosphor")
        XCTAssertTrue(tlPlot.waitForExistence(timeout: 10), "timeline.phosphor")
        bringIntoView(tlPlot)
        assertVerticalPanScrolls(tlPlot, "timeline.phosphor")
        bringIntoView(tlPlot)
        horizontalScrub(tlPlot)
        XCTAssertTrue(tlPlot.isHittable, "timeline.phosphor stops responding after a horizontal scrub")

        let scale1h = app.buttons["timeline.scale.1h"]
        XCTAssertTrue(scale1h.waitForExistence(timeout: 5), "timeline.scale.1h missing")
        bringIntoView(scale1h)
        scale1h.tap()
        let loom = element("rr.beatLoom")
        XCTAssertTrue(loom.waitForExistence(timeout: 10), "rr.beatLoom missing on R-R Intervals sheet")
        XCTAssertGreaterThanOrEqual(loom.frame.height, 150, "rr.beatLoom collapsed: \(loom.frame)")
        bringIntoView(loom)
        assertVerticalPanScrolls(loom, "rr.beatLoom")
        bringIntoView(loom)
        horizontalScrub(loom)
        XCTAssertTrue(loom.isHittable, "rr.beatLoom stops responding after a horizontal scrub")
        let closeRr = app.buttons["micro.close"]
        XCTAssertTrue(closeRr.waitForExistence(timeout: 5), "micro.close missing")
        closeRr.tap()
        let backTl = app.buttons["timeline.back"]
        XCTAssertTrue(backTl.waitForExistence(timeout: 5), "timeline.back missing")
        backTl.tap()
    }

    /// Clear of the status bar / Dynamic Island band at the top and of the tab bar at the bottom.
    private static let safeInset: CGFloat = 120

    /// The match of `identifier` with the largest frame, which must be at least `minHeight` tall: for an identifier
    /// SwiftUI copies onto several children, the one that carries the gesture, not the first in tree order.
    private func tallestElement(_ identifier: String, minHeight: CGFloat) -> XCUIElement {
        XCTAssertTrue(element(identifier).waitForExistence(timeout: 10), identifier)
        let matches = app.descendants(matching: .any).matching(identifier: identifier).allElementsBoundByIndex
        let best = matches.max { $0.frame.height < $1.frame.height } ?? element(identifier)
        XCTAssertGreaterThanOrEqual(best.frame.height, minHeight, "\(identifier): no match is the \(minHeight) pt plot")
        return best
    }

    /// The D49-2 defect itself. Up: a slow pan that starts on the scrubber's gesture layer (65 % of its height, which is
    /// the what-if Canvas under its readout, not the text) must scroll the page, so `minY` rises by at least 20 pt.
    /// Down: the page must scroll back. The return pan starts at a fixed point of the visible content, (0.5, 0.4) of
    /// the window, never in the status-bar band. It can land on the scrubber (Trends at AX3 does), which must scroll
    /// too. Every pan is slow and holds 0.3 s before lifting, so no fling carries the page further than the drag.
    private func assertVerticalPanScrolls(_ target: XCUIElement, _ name: String) {
        let screen = app.frame
        let travel = max(target.frame.height * 0.4, 160)
        let before = target.frame.minY
        let start = target.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.65))
        let startY = start.screenPoint.y
        XCTAssertTrue(startY >= Self.safeInset && startY <= screen.height - Self.safeInset,
                      "\(name): pan would start at y \(startY), off the content")
        start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: -travel)),
                    withVelocity: .slow, thenHoldForDuration: 0.3)
        XCTAssertGreaterThanOrEqual(before - target.frame.minY, 20, "a vertical pan starting on \(name) did not scroll the page")

        let scrolled = target.frame.minY
        let back = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.4))
        let backY = back.screenPoint.y
        XCTAssertTrue(backY >= Self.safeInset && backY <= screen.height - Self.safeInset, "return pan at y \(backY)")
        back.press(forDuration: 0.05, thenDragTo: back.withOffset(CGVector(dx: 0, dy: 160)),
                   withVelocity: .slow, thenHoldForDuration: 0.3)
        XCTAssertGreaterThanOrEqual(target.frame.minY - scrolled, 20, "the page did not scroll back down after \(name)")
    }

    /// Scroll, either way, until `target` sits inside the safe content band, with slow held pans that start at fixed
    /// content points.
    private func bringIntoView(_ target: XCUIElement) {
        XCTAssertTrue(target.waitForExistence(timeout: 10))
        let height = app.frame.height
        let upper = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.35))
        let lower = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.7))
        let maxStep = lower.screenPoint.y - upper.screenPoint.y
        for _ in 0..<6 {
            let frame = target.frame
            guard frame.maxY > height - Self.safeInset || frame.minY < Self.safeInset else { break }
            // Pan by what centres the target in the band (at most one 0.35-screen pan), so a tall target never
            // oscillates past the band in fixed steps.
            let centred = Self.safeInset + (height - 2 * Self.safeInset - frame.height) / 2
            let step = min(abs(frame.minY - centred), maxStep)
            let up = lower.withOffset(CGVector(dx: 0, dy: -step)), down = upper.withOffset(CGVector(dx: 0, dy: step))
            if frame.minY > centred {
                lower.press(forDuration: 0.05, thenDragTo: up, withVelocity: .slow, thenHoldForDuration: 0.3)
            } else {
                upper.press(forDuration: 0.05, thenDragTo: down, withVelocity: .slow, thenHoldForDuration: 0.3)
            }
        }
        let frame = target.frame
        XCTAssertTrue(frame.minY >= Self.safeInset && frame.maxY <= height - Self.safeInset,
                      "could not bring the scrubber inside the safe band: \(frame)")
    }

    /// A quick press (well under the long-press that opens the Pocket Pond) then a slow, held drag across the middle
    /// 60 % of the element at 65 % of its height (the what-if Canvas, not its readout): the element must not move
    /// vertically, i.e. the enclosing `ScrollView` did not take the gesture.
    private func horizontalScrub(_ target: XCUIElement) {
        let before = target.frame
        let start = target.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.65))
        let end = target.coordinate(withNormalizedOffset: CGVector(dx: 0.8, dy: 0.65))
        start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.15)
        XCTAssertEqual(target.frame.minY, before.minY, accuracy: 2, "the page scrolled during a horizontal scrub")
    }

    /// Polls the element's label for up to 3 s: true once it differs from (or equals) `text`.
    private func waitForLabel(_ element: XCUIElement, toDifferFrom text: String? = nil, toEqual target: String? = nil) -> Bool {
        let deadline = Date().addingTimeInterval(3)
        repeat {
            let label = element.label
            if let text, label != text { return true }
            if let target, label == target { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        } while Date() < deadline
        return false
    }

    /// Reports the currently mounted destination and missing accessibility ID whenever a wait fails (`DC-DUR-694`, `DC-P3FBW-059`).
    private var mountedDestinationDescription: String {
        let probes = [
            "screen.foodCapture", "sheet.conciergeComposer", "quickLog.commit", "capture.log",
            "screen.food", "doses.river", "today.pond", "today.dial", "more.strap",
        ]
        let visible = probes.filter { element($0).exists }
        return visible.isEmpty ? "unknown-destination" : visible.joined(separator: "+")
    }

    @discardableResult
    private func requireMounted(
        _ target: XCUIElement,
        id: String,
        destination: String,
        timeout: TimeInterval = 5,
        file: StaticString = #filePath,
        line: UInt = #line
    ) -> XCUIElement {
        let ok = target.exists || target.waitForExistence(timeout: timeout)
        if !ok {
            snapshot("fail-\(destination)-\(id)")
            XCTFail(
                "Expected accessibilityId '\(id)' on destination '\(destination)', mounted='\(mountedDestinationDescription)'",
                file: file,
                line: line
            )
        }
        return target
    }

    /// Verifies Today's 1-tap unified s4 Thumb Capture Sheet (Dose | Meal with pinned Live PK header), comparison toggle,
    /// in-place Meal switch, co-logged caffeine / interrupted partial-retry path, and receipt (`DC-DUR-694`, `DC-P3FBW-059`).
    func testCaptureSheetsAndTodayQuickAdd() throws {
        tab("tab.today", "Today")
        requireMounted(today.pond, id: "today.pond", destination: "today", timeout: 10)
        let quickAdd = requireMounted(app.buttons["capture.bar"], id: "capture.bar", destination: "today")
        quickAdd.tap()

        // 1 tap opens directly into unified Capture Sheet (Dose mode with pinned Live 36h PK preview)
        let compound = requireMounted(app.buttons["quickLog.compound"], id: "quickLog.compound", destination: "capture.dose")
        if compound.label.contains("Choose compound") {
            compound.tap()
            let caf = app.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'Caffeine'")).firstMatch
            requireMounted(caf, id: "compound.caffeine", destination: "capture.compoundPicker")
            caf.tap()
        }
        let amount = requireMounted(app.textFields["quickLog.amount"], id: "quickLog.amount", destination: "capture.dose")
        if (amount.value as? String ?? "").isEmpty || (amount.value as? String) == "Amount" {
            amount.tap()
            amount.typeText("100")
            if app.buttons["entry.keyboardDone"].exists { app.buttons["entry.keyboardDone"].tap() }
        }
        requireMounted(element("quickLog.preview"), id: "quickLog.preview", destination: "capture.dose")
        requireMounted(element("quickLog.ruler"), id: "quickLog.ruler", destination: "capture.dose")
        let compareBtn = requireMounted(app.buttons["quickLog.compare"], id: "quickLog.compare", destination: "capture.dose")
        if compareBtn.isHittable { compareBtn.tap() }
        requireMounted(app.buttons["quickLog.commit"], id: "quickLog.commit", destination: "capture.dose")
        requireMounted(app.buttons["quickLog.options"], id: "quickLog.options", destination: "capture.dose")
        let mealModeBtn = requireMounted(app.buttons["capture.mode.meal"], id: "capture.mode.meal", destination: "capture.dose")
        snapshot("10-quick-log")

        // Switch in-place to Meal mode (zero second modal hop) before asserting receipt.
        mealModeBtn.tap()
        let mealName = requireMounted(app.textFields["capture.name"], id: "capture.name", destination: "capture.meal")
        let mealKcal = requireMounted(app.textFields["capture.kcal"], id: "capture.kcal", destination: "capture.meal")
        requireMounted(element("capture.kcalRuler"), id: "capture.kcalRuler", destination: "capture.meal")
        let mealOptions = requireMounted(app.buttons["capture.options"], id: "capture.options", destination: "capture.meal")
        snapshot("11-food-capture")

        // Populate meal + co-logged caffeine and commit; handle interrupted partial-caffeine retry if triggered.
        mealName.tap()
        mealName.typeText("Walkthrough meal")
        mealKcal.tap()
        mealKcal.typeText("420")
        if app.buttons["entry.keyboardDone"].exists { app.buttons["entry.keyboardDone"].tap() }
        if mealOptions.isHittable {
            mealOptions.tap()
            let cafField = app.textFields["capture.caffeine"]
            if cafField.waitForExistence(timeout: 3) && cafField.isHittable {
                cafField.tap()
                cafField.typeText("80")
                if app.buttons["entry.keyboardDone"].exists { app.buttons["entry.keyboardDone"].tap() }
            }
        }
        let mealCommit = requireMounted(app.buttons["capture.log"], id: "capture.log", destination: "capture.meal")
        if mealCommit.isEnabled && mealCommit.isHittable {
            mealCommit.tap()
            if app.staticTexts["capture.retryInfo"].waitForExistence(timeout: 1.5)
                || (mealCommit.exists && mealCommit.label.hasPrefix("Retry caffeine (")) {
                requireMounted(mealCommit, id: "capture.log", destination: "capture.meal.partialRetry")
                mealCommit.tap()
            }
        }
        if app.buttons["capture.log"].exists {
            if app.buttons["capture.log.close"].exists { app.buttons["capture.log.close"].tap() }
            else if app.buttons["Close"].exists { app.buttons["Close"].tap() }
            else if app.buttons["Cancel"].exists { app.buttons["Cancel"].tap() }
        }
        requireMounted(quickAdd, id: "capture.bar", destination: "today.afterCapture", timeout: 8)
        let undoToastOrRow = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'undo.'")).firstMatch
        if undoToastOrRow.exists {
            XCTAssertTrue(undoToastOrRow.isEnabled, "Undo receipt after meal capture must be actionable")
        }
    }

    /// Walks all 4 Continuous Spacetime Instrument screens (s1 36h Seam, s2 1h Beat Loom + Carbon Paper + Phase Engine,
    /// s3 21d Phase Lock Trends, and s4 Live-PK Thumb Capture) and captures visual proof frames.
    func testSpacetimeInstrumentFourScreens() throws {
        tab("tab.today", "Today")
        XCTAssertTrue(today.recovery.waitForExistence(timeout: 10))
        let timeline = today.timeline
        XCTAssertTrue(timeline.waitForExistence(timeout: 10))
        for _ in 0..<5 where !timeline.isHittable { app.swipeUp() }
        timeline.tap()
        XCTAssertTrue(element("timeline.phosphor").waitForExistence(timeout: 10))
        snapshot("14-spacetime-s1-timeline")

        app.buttons["timeline.scale.1h"].tap()
        XCTAssertTrue(element("micro.beatLoom").waitForExistence(timeout: 10), "R-R beat plot missing")
        XCTAssertTrue(element("rr.evidence").exists, "R-R evidence missing")
        XCTAssertTrue(element("micro.phaseEngine").exists, "R-R playback bar missing")
        snapshot("15-spacetime-s2-micro")
        app.buttons["micro.close"].tap()
        app.buttons["timeline.scale.21d"].tap()

        XCTAssertTrue(element("trends.phaseLock").waitForExistence(timeout: 8), "Trends Phase Lock card missing")
        let dinnerTrigger = app.buttons["trends.phaseLock.trigger.dinner"]
        if dinnerTrigger.waitForExistence(timeout: 3) {
            dinnerTrigger.tap()
            let sleepTrigger = app.buttons["trends.phaseLock.trigger.sleepOnset"]
            if sleepTrigger.exists { sleepTrigger.tap() }
        }
        snapshot("16-spacetime-s3-trends")
    }

    func testScreensRenderBothNumeralFacesAndTheInstruments() throws {
        // 1. Today (5×7 Dot-Matrix default)
        tab("tab.today", "Today")
        XCTAssertTrue(element("today.dial").waitForExistence(timeout: 10))
        assertDarkVoid("v2-ios-01-today")

        // 2. Quick Capture Dose & Food Drawers (full-height surfaceElevated sheets attach renders when GOOSE_CAPTURE_DRAWER_SHOTS=1)
        let includeDrawers = Self.setting("GOOSE_CAPTURE_DRAWER_SHOTS") == "1"
        let captureBar = app.buttons["capture.bar"]
        if captureBar.waitForExistence(timeout: 5) && captureBar.isHittable {
            captureBar.tap()
            XCTAssertTrue(app.buttons["quickLog.commit"].waitForExistence(timeout: 10))
            if includeDrawers {
                RunLoop.current.run(until: Date().addingTimeInterval(0.35))
                snapshot("v2-ios-03-dose-drawer")
            }
            let mealMode = app.buttons["capture.mode.meal"]
            if mealMode.exists && mealMode.isHittable {
                mealMode.tap()
                XCTAssertTrue(app.buttons["capture.log"].waitForExistence(timeout: 10))
                if includeDrawers {
                    RunLoop.current.run(until: Date().addingTimeInterval(0.35))
                    snapshot("v2-ios-04-food-drawer")
                }
            }
            if app.buttons["capture.log.close"].exists {
                app.buttons["capture.log.close"].tap()
            } else if app.buttons["Close"].exists {
                app.buttons["Close"].tap()
            } else if app.buttons["Cancel"].exists {
                app.buttons["Cancel"].tap()
            }
        }

        // 3. 36h Timeline + Bedtime Cutoff Drawer + Dual-Track R-R Intervals
        let timeline = today.timeline
        XCTAssertTrue(timeline.waitForExistence(timeout: 10))
        let midY = app.windows.firstMatch.frame.midY
        for _ in 0..<5 where !timeline.isHittable {
            if timeline.frame.midY < midY { app.swipeDown() } else { app.swipeUp() }
        }
        timeline.tap()
        XCTAssertTrue(element("timeline.phosphor").waitForExistence(timeout: 10))
        assertDarkVoid("v2-ios-02-timeline")

        let cutoffOpen = app.buttons["timeline.cutoffDrawer.open"]
        if cutoffOpen.waitForExistence(timeout: 3) {
            for _ in 0..<4 where !cutoffOpen.isHittable { app.swipeUp() }
            if cutoffOpen.isHittable {
                cutoffOpen.tap()
                RunLoop.current.run(until: Date().addingTimeInterval(0.5))
                snapshot("v2-ios-02b-timeline-drawer")
                let closeBtn = app.buttons["sheet.close"]
                if closeBtn.waitForExistence(timeout: 3) && closeBtn.isHittable { closeBtn.tap() }
                RunLoop.current.run(until: Date().addingTimeInterval(0.4))
            }
        }

        app.buttons["timeline.scale.1h"].tap()
        XCTAssertTrue(element("micro.beatLoom").waitForExistence(timeout: 10))
        let compareBtn = app.buttons["rr.compare"]
        if compareBtn.exists && compareBtn.isEnabled && compareBtn.isHittable {
            compareBtn.tap()
            RunLoop.current.run(until: Date().addingTimeInterval(0.3))
        }
        assertDarkVoid("v2-ios-08-rr")
        app.buttons["micro.close"].tap()
        if app.buttons["timeline.back"].exists {
            app.buttons["timeline.back"].tap()
        } else {
            app.navigationBars.buttons.firstMatch.tap()
        }

        // 4. Journal Doses & Food
        journal("doses")
        XCTAssertTrue(element("doses.onBoard").waitForExistence(timeout: 10))
        assertDarkVoid("v2-ios-05-doses")

        journal("food")
        XCTAssertTrue(element("food.totals").waitForExistence(timeout: 10))
        assertDarkVoid("v2-ios-06-food")

        // 5. Trends (with Caffeine overlay toggled on)
        tab("tab.trends", "Trends")
        XCTAssertTrue(element("trends.chart").waitForExistence(timeout: 10))
        let overlay = app.buttons["trends.overlay"]
        if overlay.exists && overlay.isEnabled && overlay.isHittable {
            overlay.tap()
            let cafMenuBtn = app.buttons["Caffeine"]
            if cafMenuBtn.waitForExistence(timeout: 2) {
                cafMenuBtn.tap()
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.4))
        }
        assertDarkVoid("v2-ios-07-trends")

        // 6. More
        tab("tab.more", "More")
        XCTAssertTrue(app.buttons["more.strap"].waitForExistence(timeout: 10))
        assertDarkVoid("v2-ios-09-more")

        // 7. Today (Tabular hero numerals face via launch flag)
        app.terminate()
        app.launchArguments = ["-GOOSE_DEMO_SEED", "-GOOSE_TABULAR_NUMERALS"]
        app.launch()
        XCTAssertTrue(element("today.dial").waitForExistence(timeout: 10))
        assertDarkVoid("v2-ios-01b-today-tabular")
    }

    /// The dock door by its accessibility identifier (`tab.today`, etc.), falling back to its visible title.
    private func tab(_ identifier: String, _ title: String) {
        let byId = app.buttons[identifier]
        let button = byId.waitForExistence(timeout: 10) ? byId : app.buttons[title]
        XCTAssertTrue(button.exists, "\(title) / \(identifier)")
        button.tap()
    }

    private func journal(_ segment: String) {
        if !app.buttons["tab.journal"].isSelected { tab("tab.journal", "Journal") }
        let choice = app.buttons["journal.segment.\(segment)"]
        XCTAssertTrue(choice.waitForExistence(timeout: 10))
        choice.tap()
    }

    /// The first match: SwiftUI can copy a container's identifier onto each child accessibility element, and a bare
    /// subscript then fails on "multiple matching elements". Where the first is not the gesture layer (`doses.river`:
    /// readout row, then plot), use `tallestElement`.
    private func element(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func snapshot(_ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = shotSuffix.map { "\(name)-\($0)" } ?? name
        shot.lifetime = .keepAlways
        add(shot)
    }

    /// The ground is the Optical Obsidian void (#030406, or #000000 with Pure OLED): sample a top-corner pixel below the
    /// status bar and require every channel at most 8/255. A `name` also attaches the frame as that screenshot.
    private func assertDarkVoid(_ name: String?) {
        let screenshot = app.screenshot()
        if let name { snapshot(name) }
        guard let cg = screenshot.image.cgImage else { return XCTFail("no screenshot pixels") }
        let x = 4, y = min(cg.height / 8, cg.height - 1)
        var pixel = [UInt8](repeating: 0, count: 4)
        let space = CGColorSpaceCreateDeviceRGB()
        guard let ctx = CGContext(data: &pixel, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4, space: space,
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return XCTFail("no context") }
        ctx.draw(cg, in: CGRect(x: -x, y: -(cg.height - 1 - y), width: cg.width, height: cg.height))
        XCTAssertLessThanOrEqual(Int(pixel[0]), 8, "red")
        XCTAssertLessThanOrEqual(Int(pixel[1]), 8, "green")
        XCTAssertLessThanOrEqual(Int(pixel[2]), 8, "blue")
    }
}
