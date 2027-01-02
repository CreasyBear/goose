import Foundation
import GooseAppState
import GooseBiohack
import GooseScreenInterfaces
import GooseScreens
import SwiftUI
import UIKit
import XCTest
@testable import GooseiOS

/// Wave S3-I2 Simulator capture harness rendering all 12 secondary screens assigned to Batch 2
/// strictly from synthetic `v4/07_dense_mixed_models.json` using the real production SwiftUI views.
///
/// Activated only when `GOOSE_GATE4A_CAPTURE=1` (passed via `TEST_RUNNER_GOOSE_GATE4A_CAPTURE=1` in xcodebuild).
/// Mirrors `GooseGate4ACaptureTests` (`402 × 874`, dark mode, Dynamic Type `.large`, `UIWindow` + `drawHierarchy`).
@MainActor
final class GooseSecondaryCaptureBatch2Tests: XCTestCase {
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
        fatalError("Secondary Batch 2 fixture capture must never open a real store")
    }

    func testCaptureBatch2SecondaryScreens() async throws {
        let shouldWritePNGs = ProcessInfo.processInfo.environment["GOOSE_GATE4A_CAPTURE"] == "1"
        let secondaryURL = URL(fileURLWithPath: Self.secondaryOutDir, isDirectory: true)
        if shouldWritePNGs {
            try FileManager.default.createDirectory(at: secondaryURL, withIntermediateDirectories: true)
        }

        let defaultsSuite = "goose.s3i2.capture.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: defaultsSuite))
        defer { defaults.removePersistentDomain(forName: defaultsSuite) }

        let model = GooseAppModel(
            arguments: [GooseGoldenFixtureBoot.launchArgument, Self.fixtureURL("07_dense_mixed_models").path],
            defaults: defaults,
            store: Self.trapStore()
        )
        await model.start()
        await model.settle()
        XCTAssertNotNil(model.selectedBundle, "v4/07 bundle failed to load")

        // The fixture pins the calendar to its biological day.
        let dec20 = try XCTUnwrap(PkLocalDate(iso: "2026-12-20"))
        XCTAssertEqual(model.selectedDay, dec20)

        let logicalDec20 = try XCTUnwrap(GooseScreenInterfaces.LogicalDay.parse(isoDate: dec20.description))
        let routeNav = GooseNavigator()
        for (door, route) in [
            (RootTabView.Tab.journal, GooseRoute.foodSettings(day: logicalDec20)),
            (.journal, .foodWeek),
            (.journal, .behaviourImpact(questionId: "Did you read before bed?", day: logicalDec20)),
            (.more, .biohackLab),
            (.more, .healthMonitor),
            (.more, .healthspan),
            (.trends, .metricHistory(metricKey: "hrv")),
            (.trends, .instrument(.regimeShift)),
        ] {
            routeNav.select(door)
            routeNav.open(route)
            XCTAssertEqual(routeNav.tab, door)
            XCTAssertEqual(routeNav.path.count, 1)
            routeNav.select(door)
            XCTAssertTrue(routeNav.path.isEmpty)
            XCTAssertEqual(model.selectedDay, dec20)
        }
        routeNav.modal = .calendar(.shared)
        XCTAssertEqual(routeNav.modal, .calendar(.shared))
        routeNav.modal = nil

        let captureTarget: GooseEntryTarget = model.presentBundle.map {
            GooseEntryTarget(source: $0.mode, pastDay: nil, zone: $0.timeZone)
        } ?? .present(model.mode)

        let captures: [(slug: String, makeView: () -> AnyView)] = [
            // 1. food-settings
            ("food-settings", {
                let nav = self.makeNav(tab: .journal, segment: .food)
                let state = FoodSettingsState(
                    generation: 1,
                    sourceRevision: 1,
                    dayISO: model.selectedDay.description,
                    zoneID: TimeZone.current.identifier,
                    source: "live",
                    missingReasons: [],
                    consent: false,
                    metric: true,
                    revision: 1,
                    packCounts: [12_000, 6_500, 482],
                    countries: ["AU", "US"],
                    pinnedNutrients: ["fiber_g", "sodium_mg"],
                    online: false,
                    estimates: false,
                    writeBack: false
                )
                return AnyView(self.wrapped(NavigationStack { foodSettingsPage(state, send: { _ in }) }, model: model, nav: nav))
            }),
            // 2. food-week
            ("food-week", {
                let nav = self.makeNav(tab: .journal, segment: .food)
                let state = FoodWeekState(
                    generation: 1,
                    sourceRevision: 1,
                    dayISO: "2026-12-22",
                    zoneID: TimeZone.current.identifier,
                    source: "rolling",
                    missingReasons: [],
                    days: ["2026-12-16", "2026-12-17", "2026-12-18", "2026-12-19", "2026-12-20", "2026-12-21", "2026-12-22"],
                    kcal: [nil, nil, nil, nil, nil, nil, 1_170],
                    measuredDays: 1,
                    meanKcal: 1_170,
                    burnKcal: [nil, nil, nil, nil, nil, nil, 982],
                    targetsKcal: [nil, nil, nil, nil, nil, nil, nil],
                    complete: [false, false, false, false, false, false, false]
                )
                return AnyView(self.wrapped(NavigationStack { foodWeekPage(state, send: { _ in }) }, model: model, nav: nav))
            }),
            // 3. journal-impact-detail
            ("journal-impact-detail", {
                let nav = self.makeNav(tab: .journal, segment: .behaviours)
                let bgState = BehavioursState(
                    generation: 1,
                    sourceRevision: 1,
                    dayISO: model.selectedDay.description,
                    zoneID: TimeZone.current.identifier,
                    source: "demo",
                    missingReasons: [],
                    orderedIds: ["ate_breakfast", "daylight_before_noon", "late_meal_after_20_00"],
                    labels: ["Ate breakfast", "Daylight before noon", "Late meal, after 20:00"],
                    hiddenIds: [],
                    answers: [1.0, 1.0, 0.0],
                    answered: 3,
                    total: 14,
                    derivedIds: [],
                    defaultIds: ["ate_breakfast", "daylight_before_noon", "late_meal_after_20_00"],
                    nextId: nil
                )
                let impactState = BehaviourImpactState(
                    generation: 1,
                    sourceRevision: 1,
                    dayISO: model.selectedDay.description,
                    zoneID: TimeZone.current.identifier,
                    source: "demo",
                    missingReasons: [],
                    questionId: "Did you read before bed?",
                    exposed: 18,
                    comparison: 24,
                    effect: 6.2,
                    confidence: 0.92,
                    excluded: 2,
                    adjustedP: 0.03,
                    lower: 1.8,
                    upper: 10.6,
                    disclosure: nil,
                    trialEligible: true
                )
                return AnyView(self.wrapped(
                    ZStack(alignment: .bottom) {
                        behavioursPage(bgState, send: { _ in })
                            .opacity(0.32)
                        behaviourImpactPage(impactState, send: { _ in })
                    },
                    model: model,
                    nav: nav
                ))
            }),
            // 4. biohack-lab
            ("biohack-lab", {
                let nav = self.makeNav(tab: .more)
                let trialsState = TrialsState(
                    generation: 1,
                    sourceRevision: 1,
                    dayISO: model.selectedDay.description,
                    zoneID: TimeZone.current.identifier,
                    source: "demo",
                    missingReasons: [],
                    trialIds: ["trial-melatonin"],
                    eligibleDays: 14,
                    delta: 5.4,
                    phases: ["baseline", "active"],
                    protocolIds: ["melatonin_ir"],
                    dayKeys: ["2026-12-19", "2026-12-20"],
                    confounders: [],
                    observations: [74.0, 80.0],
                    lower: 1.2,
                    upper: 9.6
                )
                return AnyView(self.wrapped(NavigationStack { trialsPage(trialsState, send: { _ in }) }, model: model, nav: nav))
            }),
            // 5. health-monitor
            ("health-monitor", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { HealthMonitorScreen() }, model: model, nav: nav))
            }),
            // 6. healthspan
            ("healthspan", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { HealthspanScreen() }, model: model, nav: nav))
            }),
            // 7. metric-history
            ("metric-history", {
                let nav = self.makeNav(tab: .trends)
                return AnyView(self.wrapped(NavigationStack { MetricHistoryScreen(initialMetricKey: "hrv") }, model: model, nav: nav))
            }),
            // 8. regime-shift-detail
            ("regime-shift-detail", {
                let nav = self.makeNav(tab: .trends)
                return AnyView(self.wrapped(NavigationStack { RegimeShiftDetailScreen() }, model: model, nav: nav))
            }),
            // 9. capture-food-barcode-ocr
            ("capture-food-barcode-ocr", {
                let nav = self.makeNav(tab: .journal, segment: .food)
                let barcodeState = FoodCaptureState(
                    generation: 1,
                    sourceRevision: 1,
                    dayISO: captureTarget.pastDay?.description ?? model.selectedDay.description,
                    zoneID: captureTarget.zone.identifier,
                    source: "demo",
                    missingReasons: [],
                    draftId: "barcode-ocr",
                    barcode: "9300633910198",
                    requiresConsent: true,
                    canSubmit: false,
                    rankedIds: [],
                    portionsG: [],
                    sources: [],
                    warnings: []
                )
                return AnyView(self.wrapped(foodCapturePage(barcodeState, send: { _ in }), model: model, nav: nav))
            }),
            // 10. date-picker
            ("date-picker", {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(
                    ZStack(alignment: .bottom) {
                        TodayScreen()
                            .opacity(0.32)
                        GooseCalendarSheet(scope: .shared)
                    },
                    model: model,
                    nav: nav
                ))
            }),
            // 11. undo-toast
            ("undo-toast", {
                let receipt = GooseUndoReceipt(
                    doseId: "bpc_157_undo_preview",
                    label: "BPC-157 · 0.25 mg SC",
                    at: Date(),
                    source: .demo
                )
                return AnyView(
                    ZStack(alignment: .bottom) {
                        RootTabView(selectedTab: .today)
                        GooseUndoList.floatingDockScrim(theme: model.theme)
                            .padding(.bottom, GooseUndoList.floatingDockTopClearance)
                        GooseUndoList(previewReceipts: [receipt])
                            .padding(.horizontal, GooseSpacing.pageEdge)
                            .padding(.bottom, GooseUndoList.floatingDockOffset)
                    }
                    .environment(model)
                    .environment(\.gooseTheme, model.theme)
                    .environment(\.gooseNumeralStyle, model.prefs.numeralStyle)
                    .environment(\.gooseDoorIsActive, true)
                    .dynamicTypeSize(.large)
                    .preferredColorScheme(.dark)
                    .background(model.theme.void.ignoresSafeArea())
                )
            }),
            // 12. workout-sheets
            ("workout-sheets", {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(ActivityQuickCaptureSheet(target: captureTarget), model: model, nav: nav))
            }),
        ]

        var captured = 0
        for item in captures {
            let png = try await renderWindowPNG(item.makeView(), settleDelay: shouldWritePNGs)
            if shouldWritePNGs {
                let outFile = secondaryURL.appendingPathComponent("\(item.slug).png")
                try png.write(to: outFile, options: .atomic)
            }
            XCTAssertGreaterThan(png.count, 1_000, "\(item.slug).png looks unexpectedly tiny (\(png.count) bytes)")
            captured += 1
        }
        XCTAssertEqual(captured, 12)
        XCTAssertEqual(model.selectedDay, dec20)

        // Positive vs negative camera/barcode permission & independent neighboring date selection:
        // Camera-ready barcode state permits scanning without changing `selectedDay`; denied camera/consent exposes
        // usable recovery (`canSubmit == false`) without altering `selectedDay`. Only an unpinned calendar can move.
        var barcodeIntents: [FoodCaptureIntent] = []
        let cameraAllowed = FoodCaptureState(
            generation: 2,
            sourceRevision: 1,
            dayISO: dec20.description,
            zoneID: captureTarget.zone.identifier,
            source: "demo",
            missingReasons: [],
            draftId: "barcode-camera-ready",
            barcode: "9300633910198",
            requiresConsent: false,
            canSubmit: true,
            rankedIds: ["Greek yoghurt"],
            portionsG: [170],
            sources: ["Barcode"],
            warnings: []
        )
        let cameraDenied = FoodCaptureState(
            generation: 3,
            sourceRevision: 1,
            dayISO: dec20.description,
            zoneID: captureTarget.zone.identifier,
            source: "demo",
            missingReasons: ["camera_permission_denied"],
            draftId: "barcode-camera-denied",
            barcode: "9300633910198",
            requiresConsent: true,
            canSubmit: false,
            rankedIds: [],
            portionsG: [],
            sources: [],
            warnings: ["camera_permission_denied"]
        )
        let allowedPNG = try await renderWindowPNG(
            AnyView(self.wrapped(foodCapturePage(cameraAllowed, send: { barcodeIntents.append($0) }), model: model, nav: self.makeNav(tab: .journal, segment: .food))),
            settleDelay: false
        )
        let deniedPNG = try await renderWindowPNG(
            AnyView(self.wrapped(foodCapturePage(cameraDenied, send: { barcodeIntents.append($0) }), model: model, nav: self.makeNav(tab: .journal, segment: .food))),
            settleDelay: false
        )
        XCTAssertNotEqual(allowedPNG, deniedPNG)
        XCTAssertFalse(cameraDenied.canSubmit)
        XCTAssertTrue(barcodeIntents.isEmpty)
        XCTAssertEqual(model.selectedDay, dec20, "Camera/consent denial must not mutate the selected day")

        let dec19 = dec20.plusDays(-1)
        let serial = model.bundleSerial
        GooseDateStepper.Scope.shared.select(dec19, model)
        await model.settle()
        XCTAssertEqual(model.selectedDay, dec20)
        XCTAssertEqual(model.bundleSerial, serial)
        XCTAssertEqual(model.selectedBundle?.today.dayIso, dec20.description)

        // Use the same calendar action over an independent, selectable pair of synthetic stores.
        let suite = "goose.s3i2.calendar.\(UUID().uuidString)"
        let settings = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { settings.removePersistentDomain(forName: suite) }
        let stores = try await SamplePerson.stores()
        let selectable = GooseAppModel(
            arguments: [], defaults: settings, store: stores.coordinator,
            liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
            now: { SamplePerson.now }, readHealth: { .notRequested }, requestHealth: { .notRequested },
            analysis: GooseAnalysisRunner(store: .inert), ownPages: settings
        )
        selectable.acceptConsent()
        selectable.completeOnboarding()
        GooseDateStepper.Scope.shared.select(dec20, selectable)
        await selectable.settle()
        XCTAssertEqual(selectable.selectedDay, dec20)
        XCTAssertEqual(selectable.selectedBundle?.trends.endDayIso, dec20.description)
        GooseDateStepper.Scope.shared.select(dec19, selectable)
        await selectable.settle()
        XCTAssertEqual(selectable.selectedDay, dec19)
        XCTAssertEqual(selectable.selectedBundle?.trends.endDayIso, dec19.description)
        XCTAssertEqual(selectable.selectedBundle?.storesId, stores.coordinator.id)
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
