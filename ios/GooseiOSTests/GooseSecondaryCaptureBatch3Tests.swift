import Foundation
import GooseAppState
import GooseScreens
import StrandCore
import SwiftUI
import UIKit
import XCTest
@testable import GooseiOS

/// Wave S3-I3 capture harness rendering 13 production screens from synthetic
/// `v4/07_dense_mixed_models.json` and isolated preferences for the two Settings views.
///
/// Activated only when `GOOSE_GATE4A_CAPTURE=1` (passed via `TEST_RUNNER_GOOSE_GATE4A_CAPTURE=1` in xcodebuild).
/// Mirrors `GooseGate4ACaptureTests`: real `UIWindow` + `UIHostingController` + `drawHierarchy(in:afterScreenUpdates:true)`
/// at iPhone 17 Pro logical viewport (`402 × 874`, dark mode, Dynamic Type `.large`).
@MainActor
final class GooseSecondaryCaptureBatch3Tests: XCTestCase {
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
        fatalError("Wave S3-I3 fixture capture must never open a real store")
    }

    func testCapture14Batch3SecondaryScreens() async throws {
        let shouldWritePNGs = ProcessInfo.processInfo.environment["GOOSE_GATE4A_CAPTURE"] == "1"
        let outURL = URL(fileURLWithPath: Self.secondaryOutDir, isDirectory: true)
        if shouldWritePNGs {
            try FileManager.default.createDirectory(at: outURL, withIntermediateDirectories: true)
        }

        let defaultsSuite = "goose.s3i3.capture.\(UUID().uuidString)"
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
        let initialDay = model.selectedDay
        XCTAssertTrue(model.isFixtureLaunch)
        XCTAssertFalse(model.canReadECGArchive)
        XCTAssertNil(model.strap)

        // Drive every retained Batch 3 route through the shell navigator and verify selection survives reopening the shell.
        let shellNav = GooseNavigator()
        for route in [
            GooseRoute.aboutLicences, .backupRestore, .strapAdvancedBleSafety, .strapHubAndDevices,
            .hardwareTelemetryTab(.diagnostics), .ecgArchive, .hardwareTelemetryTab(.imuScope),
            .profile, .dayReviewAndSettings, .privacyHealthData, .privacyLockPrefs,
        ] {
            shellNav.select(.more)
            shellNav.open(route)
            XCTAssertEqual(shellNav.tab, .more)
            XCTAssertEqual(shellNav.path.count, 1)
            shellNav.select(.more)
            XCTAssertTrue(shellNav.path.isEmpty)
            XCTAssertEqual(model.selectedDay, initialDay)
        }

        // Render the production sheet directly. The archive must never admit a recording
        // in this fixture, and this isolated view has no owner or transport.
        let offline = ECGArchiveScreen.offlineCapability
        guard case .unavailable = offline else { return XCTFail("Expected offline ECG refusal") }
        let capture = GooseScreens.ECGRead(strips: [], capability: offline, capture: .idle)

        let sourceFlow = GooseSourceFlow()
        let sourceServices = GooseSourceServices()

        // Golden launches force Sample, which replaces the lock switch with "Not in sample data".
        // Only Settings uses an unstarted model with inert stores and the golden clock.
        let settingsSuite = "\(defaultsSuite).settings"
        let settingsDefaults = try XCTUnwrap(UserDefaults(suiteName: settingsSuite))
        defer { settingsDefaults.removePersistentDomain(forName: settingsSuite) }
        let fixtureLock = GooseAppLock(defaults: settingsDefaults, phoneHasLock: { true }, ask: {
            XCTFail("Settings capture must never request authentication")
            return false
        })
        XCTAssertTrue(fixtureLock.isAvailable)
        XCTAssertFalse(fixtureLock.isOn)

        func settings(_ focus: DayReviewAndSettingsScreen.SettingsFocus) -> AnyView {
            let clock = model.sessionSnapshot()
            let preferences = GooseAppModel(
                arguments: [], defaults: settingsDefaults, store: GooseStoreCoordinator.inert,
                clock: .fixed(instant: clock.instant, zone: clock.zone),
                readHealth: { .unprovisioned }, requestHealth: { .unprovisioned },
                ownPages: settingsDefaults, ownFiles: .nobodys
            )
            XCTAssertFalse(preferences.inSample)
            XCTAssertNil(preferences.strap)
            let page = NavigationStack {
                ScrollViewReader { proxy in
                    DayReviewAndSettingsScreen(initialFocus: focus)
                        .task {
                            guard focus == .privacyLock else { return }
                            // GoosePage keys the parts by index. Settings reserves
                            // slot 0 for its card, then Units, Day, Display, Sound, Privacy.
                            let privacySection = 5
                            await Task.yield()
                            proxy.scrollTo(privacySection, anchor: .top)
                        }
                }
            }
            .defaultAppStorage(settingsDefaults)
            .environment(fixtureLock)
            .environment(\.scenePhase, .inactive) // Keep the Apple Health read offline.
            return AnyView(self.wrapped(page, model: preferences, nav: self.makeNav(tab: .more)))
        }

        let captures: [(slug: String, makeView: () -> AnyView)] = [
            ("about-licences", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { AboutLicencesView() }, model: model, nav: nav))
            }),
            ("backup-restore", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { GooseBackupRestoreView() }, model: model, nav: nav))
            }),
            ("ble-safety", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { StrapAdvancedBleSafetyView() }, model: model, nav: nav))
            }),
            ("data-sources", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(
                    GooseDataSourcesSheet(
                        flow: sourceFlow,
                        identifier: GooseMoreLayout.sourceId,
                        onOpenPrivacy: {},
                        onClose: {}
                    )
                    .environment(\.gooseSourceServices, sourceServices),
                    model: model,
                    nav: nav
                ))
            }),
            ("devices-pairing", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { StrapHubAndDevicesScreen(pairingStandby: true) }, model: model, nav: nav))
            }),
            ("diagnostics", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { HardwareTelemetryScreen(initialTab: .diagnostics) }, model: model, nav: nav))
            }),
            ("ecg-archive", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { ECGArchiveScreen() }, model: model, nav: nav))
            }),
            ("ecg-capture", {
                let nav = self.makeNav(tab: .more)
                let page = ECGCapturePage(read: capture) { intent in
                    if case .start = intent { XCTFail("Offline capture must not request recording") }
                }
                return AnyView(self.wrapped(page, model: model, nav: nav))
            }),
            ("imu-scope", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { HardwareTelemetryScreen(initialTab: .imuScope) }, model: model, nav: nav))
            }),
            ("profile", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { ProfileView() }, model: model, nav: nav))
            }),
            ("settings", { settings(.overview) }),
            ("privacy-hc", {
                let nav = self.makeNav(tab: .more)
                return AnyView(self.wrapped(NavigationStack { PrivacyHealthDataView() }, model: model, nav: nav))
            }),
            ("privacy-lock-prefs", { settings(.privacyLock) }),
        ]

        var captured = Set<String>()
        var pngBySlug: [String: Data] = [:]
        for item in captures {
            // GooseAppModel installs these process-wide bindings in its initializer.
            let pages = GoalPreferences.standard
            let files = GooseInSample.files
            defer {
                GoalPreferences.standard = pages
                GooseInSample.files = files
            }
            let png = try await renderWindowPNG(item.makeView(), settleDelay: shouldWritePNGs || item.slug == "privacy-lock-prefs")
            if shouldWritePNGs {
                let outFile = outURL.appendingPathComponent("\(item.slug).png")
                try png.write(to: outFile, options: .atomic)
            }
            pngBySlug[item.slug] = png
            XCTAssertGreaterThan(png.count, 1_000, "\(item.slug).png looks unexpectedly tiny (\(png.count) bytes)")
            XCTAssertTrue(captured.insert(item.slug).inserted, "Duplicate capture: \(item.slug)")
        }
        XCTAssertEqual(captured.count, 13)
        XCTAssertTrue(captured.isSuperset(of: ["ecg-archive", "ecg-capture", "diagnostics", "imu-scope"]))
        XCTAssertTrue(captured.isSuperset(of: ["settings", "privacy-lock-prefs"]))
        let overview = try XCTUnwrap(pngBySlug["settings"])
        let privacy = try XCTUnwrap(pngBySlug["privacy-lock-prefs"])
        XCTAssertNotEqual(overview, privacy, "Privacy must show the app lock section instead of duplicating the overview")
        XCTAssertFalse(fixtureLock.isOn)
        XCTAssertEqual(model.selectedDay, initialDay)

        // Negative control: disconnected strap / sample mode refuses backup restore without confirmation or fallback fabrication.
        let scratchDir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-s3i3-neg-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: scratchDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: scratchDir) }
        let bogusArchive = scratchDir.appendingPathComponent("cancelled.noopbak")
        try Data("not-a-noopbak".utf8).write(to: bogusArchive)
        let dstPaths = GooseArchiveRestore.Paths(
            core: scratchDir.appendingPathComponent("core.sqlite"),
            journal: scratchDir.appendingPathComponent("biohack.sqlite")
        )
        let restoreOutcome = await model.importArchive(bogusArchive, replaceLocalData: false, paths: dstPaths)
        if case .imported = restoreOutcome {
            XCTFail("Disconnected/sample model must never report a cancelled or invalid restore as imported")
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: scratchDir.appendingPathComponent("fallback.png").path))
    }

    private func makeNav(tab: RootTabView.Tab) -> GooseNavigator {
        let nav = GooseNavigator()
        nav.select(tab)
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
