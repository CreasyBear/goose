import GooseAppState
import SwiftUI
import Testing
import UIKit
@testable import GooseiOS

@MainActor
struct NoLegacyUiFallbackTests {
    @Test func zeroSizeTinyNonFiniteAndLargeSeriesRender() throws {
        let zero = ArgbPixels(width: 0, height: 1, pixels: [])
        #expect(GooseRaster.makeImage(zero) == nil)
        #expect(GooseRaster.dilateAlphaMask4Neighbor(zero) == zero)
        #expect(zero.crop(x: .max, y: 0, width: 1, height: 1) == nil)
        #expect(GooseRaster.makeImage(ArgbPixels(width: 1, height: 1, pixels: [.max]))?.width == 1)
        #expect(CoreMatrix.layout("", pitch: 1) == nil)
        #expect(CoreMatrix.layout("18", pitch: .nan) == nil)
        let domain = GooseTimelineDomain(anchorEpochSec: 0)
        var cutoff = GooseBedtimeCutoff(baselineEpochSec: .max, domain: domain)
        cutoff.nudge(bySeconds: .max)
        #expect(cutoff.epochSec == cutoff.range.upperBound)
        cutoff.nudge(bySeconds: .min)
        #expect(cutoff.epochSec == cutoff.range.lowerBound)

        let samples = (0..<4_000).reversed().map { point in
            PlotSpec.Sample(utcMs: Int64(point) * 100, value: point.isMultiple(of: 11) ? .nan : Double(point % 20),
                            source: "test", unit: "ms")
        }
        let spec = PlotSpec(mode: .line, domain: 0...400_000,
                            lanes: [.init(samples: samples, signal: .coreFocus)], cursor: 85_000, spoken: "Trace")
        #expect(CorePlotTrace(spec).lanes.first?.count == 4_000)
        let empty = PlotSpec(mode: .line, domain: 0...0, lanes: [], spoken: "No trace")
        let scale = ScaleSpec(mode: .radialDial, min: 0, max: 0, value: .max, step: 1, action: CoreAction("clock", "Clock"))
        #expect(scale.quantized(.nan) == 0)
        #expect(scale.advanced(from: .max, steps: .max) == 0)
        for dimension: CGFloat in [0, 1, 160] {
            let view = VStack {
                GoosePlot(model: spec, twin: { EmptyView() }, send: { _ in })
                GoosePlot(model: empty, twin: { EmptyView() }, send: { _ in })
                GooseScale(model: scale, send: { _ in })
                GooseMeter(model: MeterSpec(mode: .spark, samples: [nil, .nan, 1], signal: .coreFocus, spoken: ""))
            }
            .frame(width: dimension, height: dimension)
            let renderer = ImageRenderer(content: view)
            if dimension > 0 { #expect(renderer.cgImage?.width == Int(dimension)) }
            else { _ = renderer.cgImage }
        }
    }

    @Test func allSixteenNativeRoutesRenderAgainstSampleStore() async throws {
        let model = try await sampleModel()
        let moreRoutes: [GooseRoute] = [
            .strapHubAndDevices,
            .hardwareTelemetry,
            .bloodworkVault,
            .healthspan,
            .biohackLab,
            .dayReviewAndSettings
        ]
        var screenPNGs = Set<Data>()
        for route in moreRoutes {
            let destination = GooseRouteDestination(route: route)
                .environment(model)
                .environment(GooseNavigator())
                .frame(width: 393, height: 852)
                .environment(\.colorScheme, .dark)
            let renderer = ImageRenderer(content: destination)
            let png = try #require(renderer.uiImage?.pngData(), "Failed to render \(route)")
            #expect(screenPNGs.insert(png).inserted, "Duplicate M5 route \(route)")
        }
        let nativeRoutes: [GooseRoute] = [
            .dosesCalendar, .dosesOverlay, .stackDetail(programId: "test_prog"), .foodEnergyAndPlan,
            .recoveryDetail, .stressAndBreathe, .strainAndWorkouts,
            .sleepHistoryAndPlanner, .healthMonitor, .metricHistory(metricKey: "hrv")
        ]
        for native in nativeRoutes {
            let destination = GooseRouteDestination(route: native)
                .environment(model)
                .environment(GooseNavigator())
                .frame(width: 393, height: 852)
                .environment(\.colorScheme, .dark)
            let renderer = ImageRenderer(content: destination)
            let png = try #require(renderer.uiImage?.pngData(), "Failed to render native \(native)")
            #expect(!png.isEmpty)
        }
    }

    @Test func exportProductionScreensWhenRequested() async throws {
        guard let path = ProcessInfo.processInfo.environment["GOOSE_RENDER_STAGE2C_DIR"], !path.isEmpty else { return }
        let model = try await sampleModel()
        let target = GooseEntryTarget.present(.demo)
        let screens: [(String, AnyView)] = [
            ("01-today", AnyView(RootTabView())),
            ("02-dose-more-options", AnyView(ZStack {
                TodayScreen()
                QuickLogSheet(target: target, initialPane: "More options")
            })),
            ("03-food-drawer", AnyView(ZStack {
                JournalScreen(segment: .constant(.food))
                GooseCaptureSheet(request: GooseCaptureRequest(target: target, mode: .meal))
            })),
            ("04-trends", AnyView(RootTabView(selectedTab: .trends))),
            ("05-bloodwork", AnyView(GooseRouteDestination(route: .bloodworkVault))),
            ("06-healthspan", AnyView(GooseRouteDestination(route: .healthspan))),
            ("07-diagnostics", AnyView(GooseRouteDestination(route: .strapHubAndDevices))),
            ("08-review", AnyView(GooseRouteDestination(route: .dayReviewAndSettings)))
        ]
        let directory = URL(fileURLWithPath: path, isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        for (name, screen) in screens {
            let image = try await capture(screen, model: model)
            let png = try #require(image.pngData())
            try png.write(to: directory.appending(path: "\(name).png"), options: .atomic)
            print("Production iOS exported \(name)")
        }
    }

    private func sampleModel() async throws -> GooseAppModel {
        let suite = "goose.tests.parity.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        let model = SamplePerson.model(arguments: ["Goose"], defaults: defaults)
        await model.start()
        await model.settle()
        #expect(model.mode == .demo && model.selectedBundle?.today.dayIso == SamplePerson.day.description)
        return model
    }

    private func capture(_ view: AnyView, model: GooseAppModel) async throws -> UIImage {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let frame = CGRect(x: 0, y: 0, width: 412, height: 915)
        let host = UIHostingController(rootView: view.environment(model).environment(GooseNavigator())
            .environment(\.gooseTheme, model.theme).environment(\.displayScale, 2)
            .environment(\.colorScheme, .dark).frame(width: frame.width, height: frame.height))
        host.safeAreaRegions = []
        window.frame = frame
        window.rootViewController = host
        window.overrideUserInterfaceStyle = .dark
        window.isHidden = false
        defer { window.isHidden = true }
        try await Task.sleep(for: .milliseconds(300))
        host.view.layoutIfNeeded()
        let format = UIGraphicsImageRendererFormat()
        format.opaque = true
        format.scale = 2
        return UIGraphicsImageRenderer(bounds: frame, format: format).image { _ in
            #expect(host.view.drawHierarchy(in: frame, afterScreenUpdates: true))
        }
    }
}
