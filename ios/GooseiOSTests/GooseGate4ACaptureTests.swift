import Foundation
import GooseAppState
import GooseBiohack
import GooseScreenInterfaces
import GooseScreens
import SwiftUI
import UIKit
import WhoopStore
import XCTest
@testable import GooseiOS

private struct HostedQuickLogRefusalView: View {
    let target: GooseEntryTarget
    let initialLot: InventoryLotStatus
    @State private var draft: QuickLogDraft
    private let opened: QuickLogDraft

    init(target: GooseEntryTarget, initialLot: InventoryLotStatus, draft: QuickLogDraft) {
        self.target = target
        self.initialLot = initialLot
        _draft = State(initialValue: draft)
        self.opened = draft
    }

    var body: some View {
        QuickLogSheet(
            target: target,
            entry: $draft,
            opened: opened,
            initialPane: "Supply & Vial",
            initialLot: initialLot
        )
    }
}

/// Repeatable Gate 4A Simulator capture harness rendering all 29 Doop `goose-v03-playable` parity screens
/// and all 8 Stage 2 secondary route proofs strictly from synthetic `v4/07_dense_mixed_models.json`.
///
/// Activated only when `GOOSE_GATE4A_CAPTURE=1` (passed via `TEST_RUNNER_GOOSE_GATE4A_CAPTURE=1` in xcodebuild).
/// Uses a real `UIWindow` + `UIHostingController` + `drawHierarchy(in:afterScreenUpdates:true)` at iPhone 17 Pro
/// logical viewport (`402 × 874`, dark mode, Dynamic Type `.large`) so Metal/Canvas/phosphor glows match device output.
@MainActor
final class GooseGate4ACaptureTests: XCTestCase {
    private static let viewport = CGSize(width: 402, height: 874)
    private static let parityOutDir = ProcessInfo.processInfo.environment["GOOSE_PARITY_OUT_DIR"]
        ?? URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("goose-ios-renders-29").path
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
        fatalError("Gate 4A fixture capture must never open a real store")
    }

    func testCaptureAll29ParityAnd8SecondaryScreens() async throws {
        guard ProcessInfo.processInfo.environment["GOOSE_GATE4A_CAPTURE"] == "1" else {
            throw XCTSkip("Set TEST_RUNNER_GOOSE_GATE4A_CAPTURE=1 to run Simulator PNG captures.")
        }

        let parityURL = URL(fileURLWithPath: Self.parityOutDir, isDirectory: true)
        let secondaryURL = URL(fileURLWithPath: Self.secondaryOutDir, isDirectory: true)
        try FileManager.default.createDirectory(at: parityURL, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: secondaryURL, withIntermediateDirectories: true)

        let defaultsSuite = "goose.gate4a.capture.\(UUID().uuidString)"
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

        // Separate read-only overflow model (`v4/08_channel_overflow_18c.json`) for 15 on board / 2 ringed / 3 omitted parity.
        let overflowSuite = "goose.gate5a.overflow.\(UUID().uuidString)"
        let overflowDefaults = try XCTUnwrap(UserDefaults(suiteName: overflowSuite))
        defer { overflowDefaults.removePersistentDomain(forName: overflowSuite) }
        let overflowModel = GooseAppModel(
            arguments: [GooseGoldenFixtureBoot.launchArgument, Self.fixtureURL("08_channel_overflow_18c").path],
            defaults: overflowDefaults,
            store: Self.trapStore()
        )
        await overflowModel.start()
        await overflowModel.settle()
        XCTAssertNotNil(overflowModel.selectedBundle, "v4/08 overflow bundle failed to load")

        // Separate More Hub model with Privacy mask OFF to match Doop `24-more-home`.
        let moreSuite = "goose.gate5a.more.\(UUID().uuidString)"
        let moreDefaults = try XCTUnwrap(UserDefaults(suiteName: moreSuite))
        defer { moreDefaults.removePersistentDomain(forName: moreSuite) }
        let moreModel = GooseAppModel(
            arguments: [GooseGoldenFixtureBoot.launchArgument, Self.fixtureURL("07_dense_mixed_models").path],
            defaults: moreDefaults,
            store: Self.trapStore()
        )
        await moreModel.start()
        await moreModel.settle()
        moreModel.prefs.hideDoseNames = false

        let captureTarget: GooseEntryTarget = model.presentBundle.map {
            GooseEntryTarget(source: $0.mode, pastDay: nil, zone: $0.timeZone)
        } ?? .present(model.mode)

        enum CaptureSource {
            case view(() -> AnyView)
            case rendered(() async throws -> Data)
        }

        let captures: [(dir: URL, slug: String, source: CaptureSource)] = [
            // --- 29 Doop parity screens ---
            (parityURL, "today-dense", .view {
                AnyView(RootTabView(selectedTab: .today)
                    .environment(overflowModel)
                    .environment(\.gooseTheme, overflowModel.theme)
                    .environment(\.gooseNumeralStyle, overflowModel.prefs.numeralStyle))
            }),
            (parityURL, "timeline-36h", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(NavigationStack { Timeline36hScreen(model: model, navigator: nav) }, model: model, nav: nav))
            }),
            (parityURL, "rr-oscilloscope", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(NavigationStack { RRIntervalsSheet() }, model: model, nav: nav))
            }),
            (parityURL, "recovery-detail", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(NavigationStack { RecoveryDetailScreen() }, model: model, nav: nav))
            }),
            (parityURL, "sleep-night", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(NavigationStack { NightBreakdownScreen() }, model: model, nav: nav))
            }),
            (parityURL, "sleep-planner", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(NavigationStack { SleepPlannerView() }, model: model, nav: nav))
            }),
            (parityURL, "pocket-pond", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(PocketPondSheet(), model: model, nav: nav))
            }),
            (parityURL, "doses-now", .view {
                return AnyView(RootTabView(selectedTab: .journal)
                    .environment(overflowModel)
                    .environment(\.gooseTheme, overflowModel.theme)
                    .environment(\.gooseNumeralStyle, overflowModel.prefs.numeralStyle))
            }),
            (parityURL, "doses-programs", .view {
                return AnyView(RootTabView(selectedTab: .journal)
                    .environment(model)
                    .environment(\.gooseTheme, model.theme)
                    .environment(\.gooseNumeralStyle, model.prefs.numeralStyle))
            }),
            (parityURL, "dose-detail-cal", .view {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.wrapped(NavigationStack { DoseDetailScreen(compoundId: "caffeine") }, model: model, nav: nav))
            }),
            (parityURL, "dose-detail-8of14", .view {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.wrapped(NavigationStack { DoseDetailScreen(compoundId: "melatonin_er") }, model: model, nav: nav))
            }),
            (parityURL, "vial-bench-low", .view {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.wrapped(GooseVialBenchSheet(), model: model, nav: nav))
            }),
            (parityURL, "vial-bench-expired", .rendered {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                let nowSec = model.presentBundle?.today.nowEpochSec ?? 1_797_733_800
                let tz = model.presentBundle?.timeZone ?? .gmt
                let expiredStatus = InventoryLotStatus(
                    id: "capture-expired-lot",
                    compoundId: "bpc157_sc",
                    label: "Expired Vial",
                    mode: .vialReconstitution,
                    remainingAmount: 2.0,
                    initialAmount: 5.0,
                    unitLabel: "mg",
                    expiresAtEpochSec: nowSec - 72 * 3_600,
                    isExpired: true
                )
                let expiredLot = try InventoryLot(
                    id: "capture-expired-lot",
                    compoundId: "bpc157_sc",
                    label: "Expired Vial",
                    mode: .vialReconstitution,
                    initialAmount: 5.0,
                    remainingAmount: 2.0,
                    unitLabel: "mg",
                    vialMg: 5.0,
                    diluentMl: 2.0,
                    reconstitutedAtEpochSec: nowSec - 30 * 86_400,
                    expiresAtEpochSec: nowSec - 72 * 3_600,
                    isActiveDraw: true
                )
                return try await self.renderExpiredQuickLogRefusalPNG(
                    expiredStatus: expiredStatus,
                    expiredLot: expiredLot,
                    nowSec: nowSec,
                    timeZone: tz,
                    nav: nav
                )
            }),
            (parityURL, "injection-site-map", .view {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.wrapped(SiteRotationSheet(), model: model, nav: nav))
            }),
            (parityURL, "program-studio", .view {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.wrapped(ProgramEditorHost(start: .new), model: model, nav: nav))
            }),
            (parityURL, "trends-dec14", .view {
                return AnyView(RootTabView(selectedTab: .trends)
                    .environment(model)
                    .environment(\.gooseTheme, model.theme)
                    .environment(\.gooseNumeralStyle, model.prefs.numeralStyle))
            }),
            (parityURL, "trends-restored-dec14", .view {
                return AnyView(RootTabView(selectedTab: .trends)
                    .environment(model)
                    .environment(\.gooseTheme, model.theme)
                    .environment(\.gooseNumeralStyle, model.prefs.numeralStyle))
            }),
            (parityURL, "aligned-nights", .view {
                let nav = self.makeNav(tab: .trends)
                return AnyView(self.wrapped(AlignedNightsDetailScreen(), model: model, nav: nav))
            }),
            (parityURL, "bloodwork-vault", .view {
                let nav = self.makeNav(tab: .trends)
                return AnyView(self.wrapped(NavigationStack { BloodworkVaultScreen() }, model: model, nav: nav))
            }),
            (parityURL, "food-home", .view {
                return AnyView(RootTabView(selectedTab: .journal)
                    .environment(model)
                    .environment(\.gooseTheme, model.theme)
                    .environment(\.gooseNumeralStyle, model.prefs.numeralStyle))
            }),
            (parityURL, "behaviours-checkin", .view {
                return AnyView(RootTabView(selectedTab: .journal)
                    .environment(model)
                    .environment(\.gooseTheme, model.theme)
                    .environment(\.gooseNumeralStyle, model.prefs.numeralStyle))
            }),
            (parityURL, "progB-pending", .view {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.wrapped(NavigationStack { StackDetailScreen(programId: "prog_semaglutide_titration") }, model: model, nav: nav))
            }),
            (parityURL, "calB14-missed", .view {
                let nav = self.makeNav(tab: .journal, segment: .doses)
                return AnyView(self.wrapped(NavigationStack { DosesCalendarScreen() }, model: model, nav: nav))
            }),
            (parityURL, "more-home", .view {
                AnyView(RootTabView(selectedTab: .more)
                    .environment(moreModel)
                    .environment(\.gooseTheme, moreModel.theme)
                    .environment(\.gooseNumeralStyle, moreModel.prefs.numeralStyle))
            }),
            (parityURL, "onboarding-setup", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(SetupScreen(), model: model, nav: nav))
            }),
            (parityURL, "store-locked", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(GooseStoreLockedView(), model: model, nav: nav))
            }),
            (parityURL, "capture-deck", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(QuickLogSheet(target: captureTarget), model: model, nav: nav))
            }),
            (parityURL, "capture-expired-refusal", .rendered {
                let nav = self.makeNav(tab: .today)
                let nowSec: Int64 = 1_798_290_000
                let expiredStatus = InventoryLotStatus(
                    id: "test-expired",
                    compoundId: "bpc157_sc",
                    label: "Vial B",
                    mode: .vialReconstitution,
                    remainingAmount: 0.75,
                    initialAmount: 2,
                    unitLabel: "mg",
                    lastDayIso: "2026-12-14",
                    isExpired: true
                )
                let expiredLot = try InventoryLot(
                    id: "test-expired",
                    compoundId: "bpc157_sc",
                    label: "Vial B",
                    mode: .vialReconstitution,
                    initialAmount: 2.0,
                    remainingAmount: 0.75,
                    unitLabel: "mg",
                    vialMg: 2.0,
                    diluentMl: 2.0,
                    isActiveDraw: true,
                    lastDayIso: "2026-12-14"
                )
                return try await self.renderExpiredQuickLogRefusalPNG(
                    expiredStatus: expiredStatus,
                    expiredLot: expiredLot,
                    nowSec: nowSec,
                    timeZone: .gmt,
                    nav: nav
                )
            }),
            (parityURL, "strap-hub-offline", .view {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { StrapHubAndDevicesScreen() }, model: model, nav: nav))
            }),

            // --- 8 Stage 2 secondary route proofs ---
            (secondaryURL, "strain-detail", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(NavigationStack { StrainAndWorkoutsScreen() }, model: model, nav: nav))
            }),
            (secondaryURL, "stress-and-breathe", .view {
                let nav = self.makeNav(tab: .today)
                return AnyView(self.wrapped(NavigationStack { StressAndBreatheScreen() }, model: model, nav: nav))
            }),
            (secondaryURL, "deltas-detail", .view {
                let nav = self.makeNav(tab: .trends)
                return AnyView(self.wrapped(NavigationStack { TrendsDeltasDetailView(bundle: model.selectedBundle) }, model: model, nav: nav))
            }),
            (secondaryURL, "ecg-archive", .view {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { HardwareTelemetryScreen(initialTab: .ecgArchive) }, model: model, nav: nav))
            }),
            (secondaryURL, "crash-safe-mode", .view {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { CrashSafeModeView() }, model: model, nav: nav))
            }),
            (secondaryURL, "data-update", .view {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { DataUpdateView() }, model: model, nav: nav))
            }),
            (secondaryURL, "concierge-composer", .view {
                let nav = self.makeNav(tab: .journal, segment: .food)
                let state = QuickNoteState(
                    generation: 1,
                    sourceRevision: 1,
                    dayISO: model.selectedDay.description,
                    zoneID: TimeZone.current.identifier,
                    source: "demo",
                    missingReasons: ["unused:after dinner"],
                    draftId: "gate4a-note",
                    note: "120 mg caffeine and 250 µg BPC-157 left thigh, after dinner",
                    canSubmit: true,
                    itemIds: ["item-1", "item-2"],
                    itemKinds: ["dose", "dose"],
                    evidenceLabels: ["120 mg Caffeine, oral", "250 µg BPC-157, subcutaneous, left thigh"]
                )
                return AnyView(self.wrapped(quickNotePage(state, send: { _ in }), model: model, nav: nav))
            }),
            (secondaryURL, "food-energy-plan", .view {
                let nav = self.makeNav(tab: .journal, segment: .food)
                let state = FoodEnergyState(
                    generation: 1,
                    sourceRevision: 1,
                    dayISO: model.selectedDay.description,
                    zoneID: TimeZone.current.identifier,
                    source: "demo",
                    missingReasons: [],
                    consumedKcal: 1_170,
                    expendedKcal: 982,
                    balanceKcal: 188,
                    rate: 58,
                    measuredKcal: 982,
                    predictedKcal: 433,
                    coverage: 0.85,
                    assumptions: [],
                    bands: []
                )
                return AnyView(self.wrapped(NavigationStack { foodEnergyPage(state, send: { _ in }) }, model: model, nav: nav))
            }),
        ]

        var captured = 0
        for item in captures {
            let png: Data
            switch item.source {
            case .view(let makeView):
                let rootView: AnyView
                if item.slug == "today-dense" || item.slug == "more-home" {
                    rootView = AnyView(
                        makeView()
                            .dynamicTypeSize(.large)
                            .preferredColorScheme(.dark)
                            .background(model.theme.void.ignoresSafeArea())
                    )
                } else {
                    rootView = makeView()
                }
                png = try await renderWindowPNG(rootView)
            case .rendered(let render):
                png = try await render()
            }
            let outFile = item.dir.appendingPathComponent("\(item.slug).png")
            try png.write(to: outFile, options: .atomic)
            XCTAssertGreaterThan(png.count, 5_000, "\(item.slug).png looks unexpectedly tiny (\(png.count) bytes)")
            captured += 1
        }
        XCTAssertEqual(captured, 37)
    }

    private func renderExpiredQuickLogRefusalPNG(
        expiredStatus: InventoryLotStatus,
        expiredLot: InventoryLot,
        nowSec: Int64,
        timeZone: TimeZone,
        nav: GooseNavigator
    ) async throws -> Data {
        let previousDefault = NSTimeZone.default
        let previousEnv = getenv("TZ").map { String(cString: $0) }
        setenv("TZ", timeZone.identifier, 1)
        NSTimeZone.resetSystemTimeZone()
        NSTimeZone.default = timeZone
        defer {
            if let previousEnv {
                setenv("TZ", previousEnv, 1)
            } else {
                unsetenv("TZ")
            }
            NSTimeZone.resetSystemTimeZone()
            NSTimeZone.default = previousDefault
        }

        let scratchDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("goose-gate4a-refusal-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: scratchDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: scratchDir) }

        let suite = "goose.gate4a.refusal.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let nowDate = Date(timeIntervalSince1970: TimeInterval(nowSec))
        let journal = try SqliteBiohackStore(
            path: scratchDir.appendingPathComponent("biohack.sqlite").path,
            zone: .timeZone(timeZone),
            clock: { nowSec }
        )
        let strap = try await WhoopStore(path: scratchDir.appendingPathComponent("whoop.sqlite").path)
        var bpcSpec = try NewCompound(
            requestId: "gate4a-bpc157",
            name: "BPC-157",
            unit: .mcg,
            route: .subcutaneous,
            halfLifeHours: 4.0,
            usualAmount: 250
        ).spec()
        bpcSpec.id = expiredLot.compoundId
        try await journal.upsertCustomCompound(bpcSpec)
        try await journal.saveInventoryLot(expiredLot)

        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { strap },
            openBiohack: { journal },
            clock: { nowDate }
        )
        let refusalModel = GooseAppModel(
            arguments: [],
            defaults: defaults,
            store: coordinator,
            now: { nowDate },
            ownPages: defaults
        )
        refusalModel.acceptConsent()
        refusalModel.completeOnboarding()
        await refusalModel.start()
        await refusalModel.settle()
        XCTAssertEqual(refusalModel.presentBundle?.vials.map(\.id), [expiredLot.id])

        let target = GooseEntryTarget(source: .live, pastDay: nil, zone: timeZone)
        var draft = QuickLogDraft(target: target, now: nowDate)
        draft.dose.pickCompound(bpcSpec.id, own: bpcSpec)
        draft.dose.takeAmount(DoseQuantity(250, .mcg))
        draft.dose.pickVial(expiredLot.id)

        switch draft.commit(
            for: draft.dose,
            target: target,
            lots: [expiredLot],
            presets: [],
            listed: [expiredStatus],
            compounds: GooseCompoundResolver(customCompounds: [bpcSpec]),
            now: nowDate
        ) {
        case .failure(let refusal):
            XCTAssertEqual(refusal.vial?.reason, .expiredLot)
        case .success:
            XCTFail("Expected expired vial refusal on QuickLog")
        }

        let hosted = HostedQuickLogRefusalView(target: target, initialLot: expiredStatus, draft: draft)
        let png = try await renderWindowPNG(AnyView(self.wrapped(hosted, model: refusalModel, nav: nav)))
        let storedDoses = try await journal.listAllDoses()
        XCTAssertTrue(storedDoses.isEmpty)
        return png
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

    private func renderWindowPNG(_ view: AnyView) async throws -> Data {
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
        window.makeKeyAndVisible()

        // Allow SwiftUI layout, Canvas draws, and async image caches (e.g., Pixel Goose sprite sheet) to settle.
        host.view.setNeedsLayout()
        host.view.layoutIfNeeded()
        try await Task.sleep(for: .milliseconds(250))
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
