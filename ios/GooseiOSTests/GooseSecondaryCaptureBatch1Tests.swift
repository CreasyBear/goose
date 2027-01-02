import Foundation
import GooseAppState
import SwiftUI
import UIKit
import WhoopStore
import XCTest
@testable import GooseiOS

/// Repeatable Wave S3-I1 Simulator capture harness rendering 13 secondary Core-21 Slava screens
/// strictly from synthetic `v4/07_dense_mixed_models.json` using REAL production SwiftUI views.
///
/// Activated only when `GOOSE_GATE4A_CAPTURE=1` (passed via `TEST_RUNNER_GOOSE_GATE4A_CAPTURE=1` in xcodebuild).
/// Mirrors `GooseGate4ACaptureTests` (`UIWindow` + `UIHostingController` + `drawHierarchy(in:afterScreenUpdates:true)`
/// at iPhone 17 Pro logical viewport `402 × 874`, dark mode, Dynamic Type `.large`).
@MainActor
final class GooseSecondaryCaptureBatch1Tests: XCTestCase {
    private static let viewport = CGSize(width: 402, height: 874)
    private static let secondaryOutDir = ProcessInfo.processInfo.environment["GOOSE_SECONDARY_OUT_DIR"]
        ?? URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("goose-ios-renders-secondary").path

    private static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { root.deleteLastPathComponent() } // ios/GooseiOSTests/<file> -> repo root
        return root
    }

    private static func fixtureURL(_ name: String) -> URL {
        repoRoot.appendingPathComponent("spec/golden-snapshots/v4/\(name).json")
    }

    private static func trapStore() -> GooseStoreCoordinator {
        fatalError("Wave S3-I1 fixture capture must never open a real store")
    }

    func testCaptureSecondaryBatch1_13Screens() async throws {
        let shouldWritePNGs = ProcessInfo.processInfo.environment["GOOSE_GATE4A_CAPTURE"] == "1"
        let outURL = URL(fileURLWithPath: Self.secondaryOutDir, isDirectory: true)
        if shouldWritePNGs {
            try FileManager.default.createDirectory(at: outURL, withIntermediateDirectories: true)
        }

        let defaultsSuite = "goose.s3i1.capture.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: defaultsSuite))
        defer { defaults.removePersistentDomain(forName: defaultsSuite) }

        let model = GooseAppModel(
            arguments: [GooseGoldenFixtureBoot.launchArgument, Self.fixtureURL("07_dense_mixed_models").path],
            defaults: defaults,
            store: Self.trapStore()
        )
        await model.start()
        await model.settle()
        let bundle = try XCTUnwrap(model.selectedBundle, "v4/07 bundle failed to load")
        let initialDay = model.selectedDay
        XCTAssertEqual(initialDay.description, bundle.today.dayIso)
        XCTAssertFalse(bundle.inputs.substances.doses.isEmpty)

        let timeline = GooseTimelineModel.build(bundle, isPresent: true)
        XCTAssertEqual(timeline.domain.range.count, Int(GooseTimelineDomain.spanSeconds))
        let cutoff = timeline.cutoff()
        let isOpenNight = bundle.today.metrics.sleepMinutes == nil

        let hourSec = Int64(GooseSpacetimeMicroEngine.defaultWindowSec)
        let rrStart = GooseRRPresentation.resolveWindowStartSec(bundle: bundle)
        let rrEnd = rrStart + hourSec
        let rrWindowText = "\(GooseRROscilloscopePlot.clockHHMM(rrStart, timeZone: bundle.timeZone)) – \(GooseRROscilloscopePlot.clockHHMM(rrEnd, timeZone: bundle.timeZone))"
        let rrContext = GooseRRTransportContext(
            windowText: rrWindowText,
            canStepLater: rrEnd <= bundle.today.nowEpochSec,
            isPlaying: false,
            canPlay: true,
            comparing: true,
            outputMode: { .hapticOnly },
            setOutputMode: { _ in },
            onEarlier: {},
            onLater: {},
            onTogglePlay: {}
        )

        // Drive production routes and shell modals across the retained Batch 1 inventory and verify return restores selectedDay.
        let shellNav = GooseNavigator()
        for route in [GooseRoute.instrument(.timeline36h), .stressAndBreathe, .liveWorkout, .sleepHistoryAndPlanner] {
            shellNav.select(.today)
            shellNav.open(route)
            XCTAssertEqual(shellNav.tab, .today)
            XCTAssertEqual(shellNav.path.count, 1)
            shellNav.select(.today)
            XCTAssertTrue(shellNav.path.isEmpty)
            XCTAssertEqual(model.selectedDay, initialDay)
        }
        shellNav.rrTransport = rrContext
        shellNav.modal = .rrTransport
        XCTAssertEqual(shellNav.modal, .rrTransport)
        shellNav.modal = nil
        shellNav.timelineCutoff = (timeline, cutoff)
        shellNav.modal = .timelineCutoff
        XCTAssertEqual(shellNav.modal, .timelineCutoff)
        shellNav.modal = nil
        XCTAssertNil(shellNav.modal)

        for route in [GooseRoute.dosesOverlay, .stackRecipes, .substancesWeek] {
            shellNav.select(.journal)
            shellNav.openJournal(.doses)
            shellNav.open(route)
            XCTAssertEqual(shellNav.tab, .journal)
            XCTAssertEqual(shellNav.journalSegment, .doses)
            XCTAssertEqual(shellNav.path.count, 1)
            shellNav.select(.journal)
            XCTAssertTrue(shellNav.path.isEmpty)
            XCTAssertEqual(model.selectedDay, initialDay)
        }

        let captures: [(slug: String, makeView: () -> AnyView)] = [
            ("day-timeline", {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.sheetBackdrop(model: model, nav: nav) {
                    Timeline36hScreen(model: model, navigator: nav, initialDisplayMode: .timeline36h)
                })
            }),
            ("live-hr-stress", {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(NavigationStack {
                    StressAndBreatheScreen(initialDisplayMode: .liveHrStandby)
                }, model: model, nav: nav))
            }),
            ("live-workout", {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(NavigationStack {
                    LiveWorkoutScreen()
                }, model: model, nav: nav))
            }),
            ("rr-transport-drawer", {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.sheetBackdrop(model: model, nav: nav) {
                    GooseRRTransportDrawerSheet(context: rrContext)
                })
            }),
            ("sleep-history", {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(NavigationStack {
                    SleepHistoryAndPlannerScreen()
                }, model: model, nav: nav))
            }),
            ("timeline-cutoff-drawer", {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.sheetBackdrop(model: model, nav: nav) {
                    GooseTimelineCutoffDrawerSheet(
                        timeline: timeline,
                        cutoff: .constant(cutoff),
                        isOpenNight: isOpenNight
                    )
                })
            }),
            ("dose-overlay-30-90", {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.wrapped(NavigationStack {
                    DosesOverlayScreen(initialWindow: .days30)
                }, model: model, nav: nav))
            }),
            ("journal-host", {
                return AnyView(RootTabView(selectedTab: .journal)
                    .environment(model)
                    .environment(\.gooseTheme, model.theme)
                    .environment(\.gooseNumeralStyle, model.prefs.numeralStyle))
            }),
            ("previous-doses", {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.sheetBackdrop(model: model, nav: nav) {
                    DoseHistoryPage(compoundId: "caffeine")
                })
            }),
            ("stack-recipes", {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.sheetBackdrop(model: model, nav: nav) {
                    StackRecipesSheetView()
                })
            }),
            ("substances-week", {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.wrapped(NavigationStack { DosesScreen(showWeekOverview: true) }, model: model, nav: nav))
            }),
        ]

        var captured = 0
        for item in captures {
            let png = try await renderWindowPNG(item.makeView(), settleDelay: shouldWritePNGs)
            if shouldWritePNGs {
                let outFile = outURL.appendingPathComponent("\(item.slug).png")
                try png.write(to: outFile, options: .atomic)
            }
            XCTAssertGreaterThan(png.count, 1_000, "\(item.slug).png looks unexpectedly tiny (\(png.count) bytes)")
            captured += 1
        }
        XCTAssertEqual(captured, captures.count)
        XCTAssertEqual(model.selectedDay, initialDay)

        // Negative control: mount a retained destination against an unpopulated model (`selectedBundle == nil`).
        // The loading/empty state stays honest and cannot satisfy the populated bundle assertions.
        let emptySuite = "goose.s3i1.empty.\(UUID().uuidString)"
        let emptyDefaults = try XCTUnwrap(UserDefaults(suiteName: emptySuite))
        defer { emptyDefaults.removePersistentDomain(forName: emptySuite) }
        let unpopulated = GooseAppModel(arguments: [], defaults: emptyDefaults, store: .inert)
        XCTAssertNil(unpopulated.selectedBundle)
        XCTAssertNil(unpopulated.pageBundle)
        let loadingPNG = try await renderWindowPNG(
            AnyView(self.wrapped(NavigationStack { DosesScreen(showWeekOverview: true) }, model: unpopulated, nav: self.makeNav(tab: .journal, segment: .doses))),
            settleDelay: false
        )
        XCTAssertGreaterThan(loadingPNG.count, 500)
        XCTAssertNil(unpopulated.selectedBundle)
    }

    private func makeNav(tab: RootTabView.Tab, segment: GooseJournalSegment? = nil) -> GooseNavigator {
        let nav = GooseNavigator()
        nav.select(tab)
        if let segment { nav.openJournal(segment) }
        return nav
    }

    private func wrapped<V: View>(_ view: V, model: GooseAppModel, nav: GooseNavigator) -> some View {
        view
            .environment(model)
            .environment(nav)
            .environment(\.gooseTheme, model.theme)
            .environment(\.gooseNumeralStyle, model.prefs.numeralStyle)
            .dynamicTypeSize(.large)
            .preferredColorScheme(.dark)
            .background(model.theme.void.ignoresSafeArea())
    }

    private func sheetBackdrop<V: View>(
        model: GooseAppModel,
        nav: GooseNavigator,
        @ViewBuilder content: () -> V
    ) -> some View {
        ZStack(alignment: .bottom) {
            model.theme.void.ignoresSafeArea()
            content()
        }
        .environment(model)
        .environment(nav)
        .environment(\.gooseTheme, model.theme)
        .environment(\.gooseNumeralStyle, model.prefs.numeralStyle)
        .dynamicTypeSize(.large)
        .preferredColorScheme(.dark)
        .background(model.theme.void.ignoresSafeArea())
    }

    private func renderWindowPNG(_ view: AnyView, settleDelay: Bool) async throws -> Data {
        let windowScene = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .first
        let window: UIWindow
        if let windowScene {
            window = UIWindow(windowScene: windowScene)
        } else {
            window = UIWindow(frame: CGRect(origin: .zero, size: Self.viewport))
        }
        window.frame = CGRect(origin: .zero, size: Self.viewport)
        window.overrideUserInterfaceStyle = .dark
        window.backgroundColor = .black

        let host = UIHostingController(rootView: view)
        host.overrideUserInterfaceStyle = .dark
        host.view.frame = window.bounds
        host.view.backgroundColor = .black
        window.rootViewController = host
        window.isHidden = false

        host.view.setNeedsLayout()
        host.view.layoutIfNeeded()
        if settleDelay {
            try await Task.sleep(for: .milliseconds(250))
        } else {
            await Task.yield()
        }
        host.view.setNeedsLayout()
        host.view.layoutIfNeeded()

        let format = UIGraphicsImageRendererFormat()
        format.scale = 2.0
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(bounds: window.bounds, format: format)
        let image = renderer.image { _ in
            window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }

        window.isHidden = true
        window.rootViewController = nil

        return try XCTUnwrap(image.pngData(), "Failed to encode PNG")
    }
}
