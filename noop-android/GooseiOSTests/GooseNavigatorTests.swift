import CryptoKit
import Foundation
import GooseBiohack
import SwiftUI
import Testing
import UniformTypeIdentifiers
@testable import GooseiOS

/// The four-door shell's one history (KS-04, KS-05), the capture bar's visibility, and More's top level (KS-12).
/// Each rule is checked by a function that is also run on a bad input, so a check that could not fail would show.
@MainActor
struct GooseNavigatorTests {
    private struct Page: Hashable { let id: Int }

    // MARK: NAV-01 · four ordered doors, reselect pops to root

    /// What is wrong with a dock, in words; empty for the locked one.
    private static func dockViolations(_ titles: [String]) -> [String] {
        let locked = ["Today", "Journal", "Trends", "More"]
        var found: [String] = []
        if titles.count != locked.count { found.append("\(titles.count) doors, not \(locked.count)") }
        if titles != locked { found.append("order \(titles) is not \(locked)") }
        return found
    }

    @Test func theDockIsFourDoorsInTheLockedOrder() {
        let tabs = RootTabView.Tab.allCases
        #expect(Self.dockViolations(tabs.map(\.rawValue)).isEmpty)
        #expect(tabs.map(\.accessibilityId) == ["tab.today", "tab.journal", "tab.trends", "tab.more"])
        #expect(GooseNavigator().tab == .today)
        // Negative controls: the five-door dock this replaced, a capture trigger counted as a door, and a reordering.
        #expect(Self.dockViolations(["Today", "Doses", "Food", "Trends", "More"]).count == 2)
        #expect(!Self.dockViolations(["Today", "Journal", "Log", "Trends", "More"]).isEmpty)
        #expect(!Self.dockViolations(["Today", "Trends", "Journal", "More"]).isEmpty)
    }

    @Test func reselectingTheLitDoorPopsToItsRootAndANewDoorOpensOnItsRoot() {
        let nav = GooseNavigator()
        nav.select(.more)
        nav.open(.aboutLicences)
        nav.open(.licence(name: "LICENSE")) // a nested push
        #expect(nav.path.count == 2 && !nav.chrome.showsDock)
        nav.select(.more)
        #expect(nav.tab == .more && nav.path.isEmpty && nav.chrome.showsDock)
        nav.select(.more) // again at the root: still one root, nothing duplicated
        #expect(nav.tab == .more && nav.path.isEmpty)
        nav.path.append(Page(id: 2))
        nav.select(.journal)
        #expect(nav.tab == .journal && nav.path.isEmpty)
    }

    @Test func onlyTheLitDoorsStackSeesAndWritesTheHistory() {
        let nav = GooseNavigator()
        nav.select(.journal)
        nav.path(for: .journal).wrappedValue.append(Page(id: 1))
        #expect(nav.path.count == 1)
        #expect(nav.path(for: .more).wrappedValue.isEmpty)
        nav.path(for: .more).wrappedValue = NavigationPath([Page(id: 9)]) // an unlit stack cannot write
        #expect(nav.path.count == 1)
        // The system back chevron / edge swipe writes the shortened path back through the binding.
        nav.path(for: .journal).wrappedValue = NavigationPath()
        #expect(nav.path.isEmpty && nav.tab == .journal && nav.chrome.showsDock)
    }

    @Test func aRootHasNoBackAndJournalOpensOnTheSegmentAskedFor() {
        let nav = GooseNavigator()
        for tab in RootTabView.Tab.allCases {
            nav.select(tab)
            #expect(nav.path.isEmpty && nav.tab == tab) // a root is left by the dock, never by a page's own chrome
        }
        nav.select(.more)
        nav.path.append(Page(id: 1))
        nav.openJournal(.food) // a link that names a page: Journal's root, that segment, nothing left pushed
        #expect(nav.tab == .journal && nav.journalSegment == .food && nav.path.isEmpty)
    }

    // MARK: KS-04 · the capture bar is on Today's and Journal's roots only

    @Test func theCaptureBarShowsOnlyOverTodaysAndJournalsRoots() {
        let nav = GooseNavigator()
        var shown: [RootTabView.Tab] = []
        for tab in RootTabView.Tab.allCases {
            nav.select(tab)
            if nav.chrome.showsCaptureBar { shown.append(tab) }
            #expect(nav.chrome.showsDock)
        }
        #expect(shown == RootTabView.Tab.allCases)

        // A pushed child hides the bar and the dock; popping brings both back.
        nav.select(.journal)
        nav.open(.instrument(.timeline36h))
        #expect(nav.chrome == GooseShellChrome(showsDock: false, showsCaptureBar: false))
        nav.path.removeLast()
        #expect(nav.chrome == GooseShellChrome(showsDock: true, showsCaptureBar: true))

        // The shell's own sheet hides the bar under it (no second trigger behind a modal) and keeps the door and the dock.
        nav.modal = .capture(GooseCaptureRequest(target: .present(.demo), mode: .dose))
        #expect(nav.chrome == GooseShellChrome(showsDock: true, showsCaptureBar: false) && nav.tab == .journal)
        nav.modal = nil
        #expect(nav.chrome.showsCaptureBar)

        // The rule itself, door by door and depth by depth, with the cases that must stay off spelled out.
        for tab in RootTabView.Tab.allCases {
            for depth in 0...2 {
                for modal in [false, true] {
                    let expected = depth == 0 && !modal
                    #expect(GooseShellChrome.resolve(tab: tab, depth: depth, modal: modal).showsCaptureBar == expected,
                            "\(tab) depth \(depth) modal \(modal)")
                }
            }
        }
        #expect(GooseShellChrome.resolve(tab: .trends, depth: 0, modal: false).showsCaptureBar)
        #expect(GooseShellChrome.resolve(tab: .more, depth: 0, modal: false).showsCaptureBar)
        #expect(!GooseShellChrome.resolve(tab: .today, depth: 1, modal: false).showsCaptureBar)
    }

    /// Mega-closeout #17: the date bar's calendar is the shell's modal too. While it is up, on either capture door, the
    /// bar is off (the accessory host is disabled and the inset host draws nothing, both from this one flag); clearing
    /// the modal, which is all a button, a pick or a swipe dismissal does, brings exactly the one bar back.
    @Test func theCalendarSheetTakesTheCaptureBarDownLikeAnyShellSheet() {
        let nav = GooseNavigator()
        let capture = GooseShellModal.capture(GooseCaptureRequest(target: .present(.demo), mode: .dose))
        for (door, scope) in [(RootTabView.Tab.today, GooseDateStepper.Scope.shared), (.journal, .page)] {
            nav.select(door)
            #expect(nav.chrome.showsCaptureBar, "\(door)")
            nav.modal = .calendar(scope) // the tap on the date
            #expect(nav.chrome == GooseShellChrome(showsDock: true, showsCaptureBar: false), "\(door)")
            #expect(nav.tab == door && nav.path.isEmpty) // a sheet changes neither the door nor the history
            nav.modal = nil // dismissed, by any means
            #expect(nav.chrome == GooseShellChrome(showsDock: true, showsCaptureBar: true), "\(door)")
            // One modal at a time: the calendar replacing the capture sheet, or the reverse, never leaves the bar on.
            nav.modal = capture
            nav.modal = .calendar(scope)
            #expect(!nav.chrome.showsCaptureBar)
            nav.modal = capture
            #expect(!nav.chrome.showsCaptureBar)
            nav.modal = nil
            #expect(nav.chrome.showsCaptureBar)
        }
        // Trends hosts the root `+` FAB like all four root doors; the calendar modal hides it while up.
        nav.select(.trends)
        nav.modal = .calendar(.shared)
        #expect(!nav.chrome.showsCaptureBar)
        nav.modal = nil
        #expect(nav.chrome.showsCaptureBar)
        // Each sheet is its own item, so one replacing another is presented afresh.
        #expect(Set([capture.id, GooseShellModal.calendar(.shared).id, GooseShellModal.calendar(.page).id]).count == 3)
        // Negative control: the defect was a calendar the chrome rule could not see. With the modal flag left false,
        // the same rule keeps the bar on under the sheet, which is exactly what the assertions above would catch.
        #expect(GooseShellChrome.resolve(tab: .today, depth: 0, modal: false).showsCaptureBar)
        #expect(!GooseShellChrome.resolve(tab: .today, depth: 0, modal: true).showsCaptureBar)
    }

    @Test func dockCaptureIsExposedOnEligibleRootsOnly() {
        for tab in RootTabView.Tab.allCases {
            #expect(GooseShellChrome.resolve(tab: tab, depth: 0, modal: false).showsCaptureBar)
            #expect(!GooseShellChrome.resolve(tab: tab, depth: 1, modal: false).showsCaptureBar)
            #expect(!GooseShellChrome.resolve(tab: tab, depth: 0, modal: true).showsCaptureBar)
        }
    }

    // MARK: Journal's sticky segment, and the routes

    @Test func theJournalSegmentIsStickyAndASegmentSwitchLeavesNothingElse() {
        let nav = GooseNavigator()
        var left = 0
        nav.onJournalLeft = { left += 1 }
        nav.select(.journal)
        nav.selectJournal(.food)
        #expect(nav.journalSegment == .food && nav.tab == .journal && nav.path.isEmpty && left == 0)
        nav.open(.instrument(.timeline36h))
        nav.selectJournal(.doses) // a switch never pops a page or leaves the door
        #expect(nav.path.count == 1 && left == 0)
        nav.select(.journal) // reselect: pops to the root, the door is not left
        #expect(nav.path.isEmpty && nav.journalSegment == .doses && left == 0)
        nav.selectJournal(.food)
        nav.select(.trends) // leaving for another door: the one moment Journal's day is discarded
        #expect(left == 1 && nav.journalSegment == .food)
        nav.select(.more)
        nav.select(.today) // moving between other doors is not leaving Journal
        #expect(left == 1)
        nav.select(.journal)
        #expect(nav.journalSegment == .food && left == 1) // the segment outlives the visit
    }

    @Test func everyInstrumentRoutePushesOntoTheActiveStack() {
        let nav = GooseNavigator()
        nav.select(.trends)
        for route in GooseInstrumentRoute.allCases {
            nav.open(.instrument(route))
        }
        #expect(nav.path.count == GooseInstrumentRoute.allCases.count && nav.tab == .trends)
    }

    @Test func the90dAnd21dScaleControlsAskForDifferentWindows() {
        let nav = GooseNavigator()
        nav.path.append(Page(id: 1))
        nav.openTrends(window: .days90)
        #expect(nav.tab == .trends && nav.path.isEmpty && nav.trendsWindow == .days90 && nav.trendsWindow?.rawValue == 90)
        nav.select(.today)
        nav.openTrends(window: .days21)
        #expect(nav.tab == .trends && nav.trendsWindow == .days21 && nav.trendsWindow?.rawValue == 21)
        #expect(GooseTrendWindow.days21 != GooseTrendWindow.days90)
    }

    // MARK: More's sources

    /// Mega-closeout #19: the backup's file suffix is for file handling only. No source row shows it.
    @Test func noRowShowsTheBackupFileSuffix() {
        #expect(GooseSourceKind.archive.scope == "WHOOP export or Goose backup · from Files")
        let shown = GooseSourceKind.allCases.flatMap { [$0.title, $0.scope] } + [GooseSourceRows.unavailableStatus]
        #expect(shown.filter { $0.localizedCaseInsensitiveContains("noopbak") } == [])
        // The suffix still drives the Files picker.
        #expect(GooseArchiveTypes.backupExtension == "noopbak")
    }

    /// Mega-closeout #14: while sample data is showing, More offers no way to reach the real strap, even with a paired
    /// link still held from before the switch: no Disconnect row, no Bluetooth connect, no change to a write opt-in.
    @Test func sampleDataOffersNoLiveStrapControlEvenWithAPairedLink() async throws {
        typealias Layout = GooseMoreLayout
        #expect(Layout.liveStrapControls(linked: true, sample: true) == [])
        #expect(Layout.liveStrapControls(linked: false, sample: true) == [])

        // Negative controls: live data with the same paired link offers every control, Disconnect included; live data
        // without a link offers everything but Disconnect.
        #expect(Layout.liveStrapControls(linked: true, sample: false) == Set(GooseStrapControl.allCases))
        #expect(Layout.liveStrapControls(linked: false, sample: false) == [.connect, .historyAckGate, .persistentWritesGate])

        // The model's own answer, the one each control reads when drawn and again when tapped: none in sample data.
        let sample = GooseAppModel(arguments: [GooseAppModel.demoLaunchArgument],
                                   defaults: try #require(UserDefaults(suiteName: "goose.tests.more.\(UUID().uuidString)")))
        #expect(sample.mode == .demo && !sample.liveStrapControlsAllowed && sample.strapControls == [])
        let live = GooseAppModel(arguments: ["Goose"],
                                 defaults: try #require(UserDefaults(suiteName: "goose.tests.more.\(UUID().uuidString)")))
        #expect(live.mode == .live && live.strap == nil && live.strapControls == [.connect, .historyAckGate, .persistentWritesGate])
        // The flip. The controls go on this line, before anything settles and whatever the mode still says: the model
        // may keep `mode == .live` while an in-flight live write drains (mega-closeout round 2, #14).
        live.prefs.demoMode = true
        #expect(live.strapControls.isEmpty && !live.liveStrapControlsAllowed, "mode \(live.mode) during the switch")
        await live.settle() // the switch's own demo read
        #expect(live.strapControls.isEmpty && !live.liveStrapControlsAllowed, "mode \(live.mode) after settling in sample")
        // A source row the host has switched off cannot be tapped and says why.
        let off = GooseSourceRowState(unavailable: GooseInSample.note)
        #expect(off.unavailable == "Not in sample data" && GooseSourceRowState().unavailable == nil)
    }

    /// Mega-closeout round 2, #14: the four states of a live/sample switch. The mode can lag the request in either
    /// direction while a write drains, so the rule reads both; controls exist in settled live alone.
    @Test func liveStrapControlsExistOnlyInSettledLive() {
        typealias Layout = GooseMoreLayout
        let states: [(mode: GooseDataMode, requested: Bool, name: String, allowed: Bool)] = [
            (.live, false, "settled live", true),
            (.live, true, "live to sample, draining", false),
            (.demo, true, "settled sample", false),
            (.demo, false, "sample to live, draining", false),
        ]
        for state in states {
            let allowed = !GooseInSample.isSample(shows: state.mode, isRequested: state.requested, isSwitching: false)
            #expect(allowed == state.allowed, "\(state.name)")
            for linked in [false, true] {
                let controls = Layout.liveStrapControls(linked: linked, sample: !allowed)
                #expect(controls.isEmpty == !state.allowed, "\(state.name), linked \(linked)")
                #expect(controls.contains(.disconnect) == (state.allowed && linked), "\(state.name), linked \(linked)")
            }
        }
        #expect(states.filter(\.allowed).count == 1)
        // Negative control: the rule this replaced read the mode alone. In the draining state it calls live data
        // settled and offers a paired strap's Disconnect, which is the defect.
        let byModeAlone = { (mode: GooseDataMode) in mode == .live }
        #expect(byModeAlone(.live) && GooseInSample.isSample(shows: .live, isRequested: true, isSwitching: false))
        #expect(Layout.liveStrapControls(linked: true, sample: !byModeAlone(.live)).contains(.disconnect))
    }

    /// The pages about nothing but what is outside the app. Their rows ask this before they take a tap (`isOffInSample` in Kotlin).
    @Test func noWayInTheSampleLeadsToDiagnosticsABackupOrAppleHealth() {
        for route in [GooseRoute.hardwareTelemetry, .hardwareTelemetryTab(.diagnostics), .backupRestore, .privacyHealthData] {
            #expect(route.isOffInSample, "\(route)")
        }
        for route in [GooseRoute.profile, .dayReviewAndSettings, .strapHubAndDevices, .biohackLab] {
            #expect(!route.isOffInSample, "\(route)")
        }
    }

    @Test func theSourceRowsOfferNothingTheBuildCannotDo() throws {
        #expect(GooseSourceKind.allCases == [.appleHealth, .strap, .archive, .sample])
        var actions = GooseSourceActions()
        #expect(GooseSourceKind.allCases.allSatisfy { actions[$0] == nil }) // nothing injected, nothing tappable
        var taps: [GooseSourceKind] = []
        actions.appleHealth = { taps.append(.appleHealth) }
        actions.archive = { taps.append(.archive) }
        #expect(taps.isEmpty) // injecting an action runs nothing: no prompt before a tap
        actions[.appleHealth]?()
        actions[.archive]?()
        actions[.strap]?()
        actions[.sample]?()
        #expect(taps == [.appleHealth, .archive] && actions[.strap] == nil && actions[.sample] == nil)
        // This build has no archive or sample service injected in default services, so those rows say so instead of opening a dead end.
        let services = GooseSourceServices()
        #expect(services.importArchive == nil && services.exportBackup == nil && services.startSample == nil)

        // Exact ordered 5 picker types and their corresponding import handlers (`DC-DUR-690`).
        let expectedTypes: [UTType] = [.zip, .commaSeparatedText, .xml, .json, GooseArchiveTypes.backup]
        #expect(GooseArchiveTypes.importable == expectedTypes)

        let scratch = FileManager.default.temporaryDirectory.appendingPathComponent("goose-nav-types-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: scratch, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: scratch) }

        let noopbakFile = scratch.appendingPathComponent("sample.\(GooseArchiveTypes.backupExtension)")
        try Data("SQLite format 3\0".utf8).write(to: noopbakFile)
        guard case .backup = try GooseImportService.preflight(noopbakFile, in: scratch.appendingPathComponent("s-bak")) else {
            Issue.record("Expected .noopbak picker type to route to .backup handler")
            return
        }

        let payload = #"{"doseCaptures":[]}"#
        let payloadHash = SHA256.hash(data: Data(payload.utf8)).map { String(format: "%02x", $0) }.joined()
        let vaultJson = """
        {"format":"goose-biohack-vault-v6","schemaVersion":6,"exportedAtMs":1,"sha256":"\(payloadHash)","payload":\(payload)}
        """
        let jsonFile = scratch.appendingPathComponent("vault.json")
        try Data(vaultJson.utf8).write(to: jsonFile)
        let jsonSub = scratch.appendingPathComponent("s-json", isDirectory: true)
        try FileManager.default.createDirectory(at: jsonSub, withIntermediateDirectories: true)
        guard case .vault = try GooseImportService.preflight(jsonFile, in: jsonSub) else {
            Issue.record("Expected .json picker type to route to .vault handler")
            return
        }

        let csvFile = scratch.appendingPathComponent("physiological_cycles.csv")
        try GooseImportServiceTests.cycleData(1).write(to: csvFile)
        let csvSub = scratch.appendingPathComponent("s-csv", isDirectory: true)
        try FileManager.default.createDirectory(at: csvSub, withIntermediateDirectories: true)
        guard case .whoop = try GooseImportService.preflight(csvFile, in: csvSub) else {
            Issue.record("Expected .commaSeparatedText picker type to route to .whoop handler")
            return
        }

        let xmlFile = scratch.appendingPathComponent("export.xml")
        let minimalHealthXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <HealthData locale="en_US">
          <Record type="HKQuantityTypeIdentifierStepCount" sourceName="Watch" unit="count" creationDate="2026-11-01 08:00:00 +0000" startDate="2026-11-01 08:00:00 +0000" endDate="2026-11-01 08:10:00 +0000" value="120"/>
        </HealthData>
        """
        try Data(minimalHealthXml.utf8).write(to: xmlFile)
        let xmlSub = scratch.appendingPathComponent("s-xml", isDirectory: true)
        try FileManager.default.createDirectory(at: xmlSub, withIntermediateDirectories: true)
        guard case .apple = try GooseImportService.preflight(xmlFile, in: xmlSub) else {
            Issue.record("Expected .xml picker type to route to .apple handler")
            return
        }

        let zipScratch = try GooseBackupExportTests.Scratch()
        let zipFile = try GooseImportServiceTests.zip("cycles.zip", in: zipScratch, entries: [("physiological_cycles.csv", GooseImportServiceTests.cycleData(1))])
        let zipSub = scratch.appendingPathComponent("s-zip", isDirectory: true)
        try FileManager.default.createDirectory(at: zipSub, withIntermediateDirectories: true)
        guard case .whoop = try GooseImportService.preflight(zipFile, in: zipSub) else {
            Issue.record("Expected .zip picker type to route to archive handler")
            return
        }
    }
}
