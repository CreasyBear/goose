import Foundation
import GooseAppState
import SwiftUI
import Testing
import UIKit
@testable import GooseiOS

@MainActor
struct GooseCore14PrimitivesTests {
    private let send: Send = { _ in }

    @Test func nestedSurfaceHasIdenticalPixelsToSinglePerimeter() throws {
        let single = GooseSurface(tier: .slab, wash: .active(.signalSleep), cornerMark: false) {
            Color.clear.frame(width: 100, height: 80)
        }
        let nested = GooseSurface(tier: .slab, wash: .active(.signalSleep), cornerMark: false) {
            GooseSurface(tier: .elevated, wash: .hero(.signalRecoveryHigh), cornerMark: false) {
                Color.clear.frame(width: 100, height: 80)
            }
        }
        let independent = GooseSurface(tier: .slab, wash: .active(.signalSleep), cornerMark: false) {
            GooseSurface(tier: .elevated, wash: .hero(.signalRecoveryHigh), cornerMark: false) {
                Color.clear.frame(width: 100, height: 80)
            }
            .environment(\.gooseInsideSurface, false)
        }
        let expected = try pixels(single)
        #expect(try pixels(nested) == expected)
        #expect(try pixels(independent) != expected)
    }

    @Test func oledAndHighContrastCompose() throws {
        let theme = GooseSwiftUITheme(pureOled: true, highContrast: true)
        #expect(theme.roles[.surfaceVoid].red == 0)
        #expect(theme.roles[.surfaceVoid].green == 0)
        #expect(theme.roles[.surfaceVoid].blue == 0)
        #expect(theme.roles[.coreRimTop] == theme.roles[.coreRimStrong])
        #expect(Wash.hero(.signalRecoveryHigh).resolve(oled: true) == nil)
        #expect(Wash.hero(.signalRecoveryHigh).resolve(oled: false)?.1 == 0.20)
        #expect(Wash.active(.signalRecoveryHigh).resolve(oled: false)?.1 == 0.13)
        func contrast(_ a: GooseColorRole, _ b: GooseColorRole) -> Double {
            func luminance(_ role: GooseColorRole) -> Double {
                let ink = theme.roles[role]
                let channels = [ink.red, ink.green, ink.blue].map { Double($0) / 255 }
                let linear = channels.map { $0 <= 0.04045 ? $0 / 12.92 : pow(($0 + 0.055) / 1.055, 2.4) }
                return 0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2]
            }
            let pair = [luminance(a), luminance(b)].sorted()
            return (pair[1] + 0.05) / (pair[0] + 0.05)
        }
        #expect(contrast(.surfaceInstrument, .signalRecoveryHigh) >= 8)
        #expect(contrast(.contentPrimary, .coreSwitchWell) >= 8)
        #expect(contrast(.coreFocus, .coreField) >= 3)
        #expect(contrast(.coreTitleTail, .surfaceElevated) >= 4.5)
        #expect(contrast(.coreSwitchWell, .surfaceInstrument) < 8)
    }

    @Test func commaGeometryAndTabularFallback() throws {
        let comma = try #require(CoreMatrix.layout(",", pitch: 10))
        #expect(comma.size == CGSize(width: 20, height: 80))
        #expect(comma.dots == [CGPoint(x: 15, y: 55), CGPoint(x: 15, y: 65), CGPoint(x: 5, y: 75)])
        #expect(CoreMatrix.layout("Pending", pitch: 8) == nil)
        #expect(CoreMatrix.layout("84", pitch: 0) == nil)
        let numeral = GooseNumeral(value: "8,241", unit: nil, type: .focal(55), spoken: "8,241")
        let tabular = numeral.environment(\.gooseNumeralStyle, .tabular)
        #expect(try pixels(numeral.frame(width: 250, height: 100)) != pixels(tabular.frame(width: 250, height: 100)))
        #expect(try pixels(numeral.frame(width: 84, height: 100)) == pixels(tabular.frame(width: 84, height: 100)))
        #expect(try pixels(numeral.dynamicTypeSize(.accessibility3).frame(width: 250, height: 120))
                == pixels(tabular.dynamicTypeSize(.accessibility3).frame(width: 250, height: 120)))
    }

    @Test func levelsDisplayTitleDrawsItsLastLetterAtBothPhoneWidths() throws {
        // The spoken heading includes the suffix even when the two titles end in the same visible ellipsis.
        func renderTitle(_ tail: String, width: CGFloat, size: DynamicTypeSize) throws -> (height: Int, pixels: Data) {
            let bar = GooseBar(mode: .top(), title: .displayTitle(primary: "Levels", secondary: tail),
                               leading: { EmptyView() }, trailing: { EmptyView() }, send: send)
            let renderer = ImageRenderer(content: bar.padding(.horizontal, GooseSpacing.pageEdge)
                .frame(width: width).environment(\.displayScale, 2).dynamicTypeSize(size))
            renderer.scale = 2
            let image = try #require(renderer.cgImage)
            let pixels = try #require(image.dataProvider?.data)
            return (image.height, pixels as Data)
        }
        for width: CGFloat in [375, 402] {
            let regular = try renderTitle("against measurements", width: width, size: .large)
            let large = try renderTitle("against measurements", width: width, size: .accessibility3)
            let missingEnd = try renderTitle("against measurement", width: width, size: .accessibility3)
            #expect(large.height > regular.height)
            let drawsSuffix = large.pixels != missingEnd.pixels
            #expect(drawsSuffix, "The final s is absent at \(width) pt")
        }
    }

    @Test func pillRulerFlanksAreSymmetricAndOmitOutOfRangeTicks() {
        let model = ScaleSpec(mode: .pillRuler, min: 0, max: 500, value: 0, step: 100,
                              action: CoreAction("meal", "Calories"), format: { String($0 / 4) })
        #expect(model.rulerLabel(at: 0, steps: -5) == nil)
        #expect(model.rulerLabel(at: 0, steps: 5).map(model.format) == "125")
        let interior = ScaleSpec(mode: .pillRuler, min: 0, max: 1_800, value: 500, step: 100,
                                 action: CoreAction("meal", "Calories"))
        #expect(interior.rulerLabel(at: 500, steps: -5) == 0)
        #expect(interior.rulerLabel(at: 500, steps: 5) == 1_000)
        #expect(interior.rulerLabel(at: 1_800, steps: 5) == nil)
    }

    @Test func actionIdentityAndDisabledGate() {
        let disabled = CoreAction("dose.log", "Log", enabled: false)
        #expect(disabled.event(.commit("draft")) == nil)
        let enabled = CoreAction("dose.log", "Record")
        #expect(enabled.event(.commit("draft")) == Event(id: "dose.log", operation: .commit("draft")))
        #expect(StateSpec(kind: .loading, message: "Loading", action: enabled).availableAction == nil)
        #expect(StateSpec(kind: .statusBanner(.syncing), message: "Syncing", action: enabled).availableAction == nil)
        #expect(StateSpec(kind: .errorRetry, message: "Sync failed", action: enabled).availableAction == enabled)
    }

    @Test func quarterQuantumBalanceClampsAndWraps() {
        let coarse = ScaleSpec(mode: .pillRuler, min: 0, max: 400, value: 52, step: 4,
                               action: CoreAction("amount", "Amount"))
        let fine = ScaleSpec(mode: .pillRuler, min: 0, max: 400, value: 52, step: 4, fine: true,
                             action: coarse.action)
        #expect(coarse.advanced(from: 52, steps: 1) == 56)
        #expect(fine.advanced(from: 52, steps: 1) == 53)
        #expect(fine.value == coarse.value)
        #expect(fine.advanced(from: 52, steps: -1_000) == 0)
        #expect(coarse.quantized(0.749) == 300)
        #expect(coarse.fraction(coarse.quantized(0.749)) == 0.75)
        #expect(coarse.quantized(-0.5) == 0)
        #expect(coarse.quantized(2) == 400)
        let clock = ScaleSpec(mode: .radialDial, min: 0, max: 1439, value: 0, step: 1, action: coarse.action, cyclic: true)
        #expect(clock.advanced(from: 0, steps: -1) == 1439)
        #expect(clock.advanced(from: 1439, steps: 1) == 0)
    }

    @Test func radialCommitRequiresCurrentResolvedOffset() {
        let clockContext = "2026-11-01T01:30 America/New_York"
        let choices = [
            ScaleSpec.Choice(id: "first", label: "First UTC−04", utcMs: 1_793_511_000_000, context: clockContext),
            ScaleSpec.Choice(id: "second", label: "Second UTC−05", utcMs: 1_793_514_600_000, context: clockContext)
        ]
        func scale(context: String, state: ScaleSpec.Clock.Resolution = .chooseOffset,
                   selected: String? = nil, enabled: Bool = true) -> ScaleSpec {
            ScaleSpec(mode: .radialDial, min: 0, max: 1439, value: 90, step: 1, choices: choices,
                      enabled: enabled, action: CoreAction("taken", "Taken time"),
                      clock: .init(context: context, resolution: state, selectedId: selected), sessionId: "draft")
        }
        #expect(scale(context: clockContext).commitEvent == nil)
        #expect(scale(context: clockContext, selected: "second").resolvedInstant == choices[1].utcMs)
        #expect(scale(context: clockContext, selected: "second").commitEvent?.operation == .commit("draft"))
        #expect(scale(context: clockContext, selected: "second", enabled: false).commitEvent == nil)
        #expect(scale(context: "2026-03-08T02:30 America/New_York", selected: "first").commitEvent == nil)
        #expect(scale(context: clockContext, state: .unavailable, selected: "first").commitEvent == nil)
    }

    @Test func meterBoundsAndPlotGapRejectMisleadingValues() {
        let meter = MeterSpec(mode: .led, samples: [nil, 0.86], signal: .signalRecoveryHigh, spoken: "Eighty-six percent")
        #expect(meter.fraction(4) == 1)
        #expect(meter.fraction(-1) == 0)
        #expect(meter.fraction(.infinity) == nil)
        #expect(meter.fraction(nil) == nil)

        let points: [PlotSpec.Sample] = [0, 1_000, 3_500, 6_001, 8_000].map {
            PlotSpec.Sample(utcMs: $0, value: 10, source: "strap", unit: "ms")
        }
        let model = PlotSpec(mode: .line, domain: 500...7_000,
                             lanes: [.init(samples: points.reversed(), signal: .signalRecoveryHigh, offWristThresholdMs: 2_500)],
                             spoken: "Beat intervals")
        let trace = CorePlotTrace(model)
        #expect(trace.lanes[0].map(\.utcMs) == points.map(\.utcMs))
        #expect(trace.gaps == [3_500...6_001])
        #expect(trace.canConnect(points[1], points[2]))
        #expect(!trace.canConnect(points[2], points[3]))
        #expect(trace.reticle(in: trace.lanes[0], at: 4_200, domain: model.domain) == nil)
        #expect(trace.reticle(in: trace.lanes[0], at: 2_000, domain: model.domain)?.utcMs == 1_000)
        #expect(trace.reticle(in: trace.lanes[0], at: 0, domain: model.domain) == nil)
    }

    @Test func scientificAndMeterModesDrawDistinctNativeRasters() throws {
        let points = [0.2, 0.7, 0.4, 0.85, 0.55].enumerated().map { index, value in
            PlotSpec.Sample(utcMs: Int64(index * 1_000), value: value, source: "sample", unit: "ms")
        }
        let lane = PlotSpec.Lane(samples: points, signal: .signalRecoveryHigh)
        let secondary = PlotSpec.Lane(samples: points.reversed().enumerated().map { index, point in
            // Put both lanes on the same side of zero at several timestamps so stacking changes the raster.
            let value = (point.value ?? 0) * (index.isMultiple(of: 2) ? 1 : -1)
            return PlotSpec.Sample(utcMs: point.utcMs, value: value, source: "compare", unit: "ms")
        }, signal: .signalSleep, comparison: true)
        let plotRasters = try [PlotSpec.Mode.line, .stage, .stackedBars, .distribution, .circular24h].map { mode in
            try pixels(GoosePlot(model: PlotSpec(mode: mode, domain: 0...4_000, lanes: [lane, secondary],
                                               cursor: 2_500, spoken: "Sample trace"),
                                 twin: { EmptyView() }, send: send)
                .frame(width: 180, height: 130))
        }
        #expect(Set(plotRasters).count == 5)
        let meterRasters = try [MeterSpec.Mode.led, .track, .spark, .wave, .ring].map { mode in
            try pixels(GooseMeter(model: MeterSpec(mode: mode, samples: [0.2, 0.7, nil, 0.85, 0.55],
                                                  signal: .signalRecoveryHigh, spoken: "Sample level"))
                .frame(width: 120, height: 20))
        }
        #expect(Set(meterRasters).count == 5)
        let stale = StateSpec(kind: .loading, message: "Syncing", action: CoreAction("retry", "Retry"))
        let retry = StateSpec(kind: .errorRetry, message: "Sync failed", action: CoreAction("retry", "Retry"))
        #expect(try pixels(GooseState(model: stale, send: send).frame(width: 220))
                != pixels(GooseState(model: retry, send: send).frame(width: 220)))
    }

    @Test func missingHourCommitsOnlyAnExplicitAdjacentValidInstant() throws {
        let formatter = ISO8601DateFormatter()
        let before = try #require(formatter.date(from: "2026-03-08T06:59:00Z"))
        let after = try #require(formatter.date(from: "2026-03-08T07:00:00Z"))
        let zone = try #require(TimeZone(identifier: "America/New_York"))
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        #expect(calendar.component(.hour, from: before) == 1)
        #expect(calendar.component(.hour, from: after) == 3)
        let context = "2026-03-08T02:30 America/New_York"
        let choices = [
            ScaleSpec.Choice(id: "previous", label: "01:59", utcMs: Int64(before.timeIntervalSince1970 * 1000), context: context),
            ScaleSpec.Choice(id: "next", label: "03:00", utcMs: Int64(after.timeIntervalSince1970 * 1000), context: context)
        ]
        func scale(_ selection: String?) -> ScaleSpec {
            ScaleSpec(mode: .radialDial, min: 0, max: 1439, value: 150, step: 1, choices: choices,
                      action: CoreAction("taken", "Taken time"), clock: .init(context: context, resolution: .chooseOffset,
                                                                            selectedId: selection), sessionId: "draft")
        }
        #expect(scale(nil).commitEvent == nil)
        #expect(scale("02:30").commitEvent == nil)
        #expect(scale("next").resolvedInstant == choices[1].utcMs)
        #expect(scale("next").commitEvent == Event(id: "taken", operation: .commit("draft")))
    }

    @Test func plotPreparationScalesAtMostNinefold() {
        func fixture(_ count: Int) -> PlotSpec {
            let points = (0..<count).reversed().map { i in
                PlotSpec.Sample(utcMs: Int64(i * 1_000), value: Double(i % 17), source: "strap", unit: "ms")
            }
            return PlotSpec(mode: .line, domain: 0...Int64(count * 1_000),
                            lanes: [.init(samples: points, signal: .signalRecoveryHigh, offWristThresholdMs: 2_500)],
                            spoken: "Trace")
        }
        let short = fixture(500)
        let long = fixture(4_000)
        func measure(_ model: PlotSpec) -> Double {
            let start = ProcessInfo.processInfo.systemUptime
            var count = 0
            for _ in 0..<25 { count += CorePlotTrace(model).lanes[0].count }
            let elapsed = ProcessInfo.processInfo.systemUptime - start
            #expect(count == model.lanes[0].samples.count * 25)
            return elapsed
        }
        _ = measure(short)
        _ = measure(long)
        var ratios: [Double] = []
        for _ in 0..<7 { ratios.append(measure(long) / measure(short)) }
        let ratio = ratios.sorted()[3]
        print("Core 14 plot preparation 500 → 4,000 points, median ratio \(ratio)")
        #expect(ratio <= 9)
    }

    @Test func deckGeometryUndoAndReducedMotion() {
        #expect(SheetSpec.deck(depth: 1).scale == 0.955)
        #expect(SheetSpec.deck(depth: 1).y == -10)
        #expect(abs(SheetSpec.deck(depth: 2).scale - 0.91) < 0.00001)
        #expect(SheetSpec.deck(depth: 2).y == -20)
        #expect(sheet(keys: ["quick"], inset: 0).previewHeight == 112)
        #expect(sheet(keys: ["quick"], inset: 1).previewHeight == 32)
        let undo = SheetSpec(kind: .undo, sessionId: "session", stackKeys: ["undo"], dirty: false,
                             keyboardInset: 0, canCommit: false, receiptId: "receipt", expiryMs: 6_000)
        #expect(undo.undoEvent(now: 5_999)?.operation == .undo("receipt"))
        #expect(undo.undoEvent(now: 6_000) == nil)
        #expect(undo.commitEvent == nil)
        let spring = GooseMotion.resolve(level: .L2, reduced: false, progress: 4)
        #expect(spring.progress == 1)
        #expect(spring.stiffness == 380)
        #expect(spring.damping == 2 * 0.88 * sqrt(380))
        #expect(spring.scrim == 0.62)
        #expect(GooseMotion.resolve(level: .L0, reduced: false, progress: -1).alpha == 0)
        #expect(GooseMotion.resolve(level: .L1, reduced: false, progress: 0).translation == 24)
        #expect(GooseMotion.resolve(level: .L2_5, reduced: false, progress: nil).durationMs == 240)
        #expect(GooseMotion.resolve(level: .L3, reduced: false, progress: nil).scale == 0.97)
        let reduced = GooseMotion.resolve(level: .L2_5, reduced: true, progress: 0.5)
        #expect(reduced.progress == 1)
        #expect(reduced.animation == nil)
        #expect(reduced.durationMs == 0)
        #expect(GooseMotion.detent(previous: 0, next: 1, elapsedMs: 55, enabled: true))
        #expect(!GooseMotion.detent(previous: 0, next: 1, elapsedMs: 54, enabled: true))
        #expect(!GooseMotion.detent(previous: 1, next: 1, elapsedMs: 55, enabled: true))
        #expect(!GooseMotion.detent(previous: 0, next: 1, elapsedMs: 100, enabled: false))
    }

    @Test func hostedDeckKeepsFooterIdentityAndPosition() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let fixture = SheetFixture()
        let window = UIWindow(windowScene: scene)
        let controller = UIHostingController(rootView: fixtureView(fixture))
        window.rootViewController = controller
        window.isHidden = false
        defer { window.isHidden = true }
        try await settle(controller)
        let footer = try #require(fixture.footer)
        let initial = footer.convert(footer.bounds, to: window)
        #expect(initial.width > 0 && initial.height > 0)
        #expect(fixture.paneInheritedSurface == false)
        for keys in [["quick", "more"], ["quick", "more", "supply"], ["quick", "more"], ["quick"]] {
            fixture.keys = keys
            try await settle(controller)
            #expect(fixture.footer === footer)
            #expect(footer.convert(footer.bounds, to: window) == initial)
        }
    }

    @Test func widgetPrivacyRemovesVisibleAndSpokenPayloadAndIntents() throws {
        let privateSnapshot = WidgetContent.Snapshot(title: "Private compound", value: "65", unit: "mg",
                                                 spoken: "Private compound, 65 milligrams", signal: .signalPkCaffeine,
                                                 containsCompounds: true, approvedIntentIds: ["log"])
        func model(_ family: WidgetContent.Family = .small, _ locked: Bool = false, _ hidden: Bool = false,
                   snapshot: WidgetContent.Snapshot? = nil) -> WidgetContent {
            WidgetContent(family: family, snapshot: snapshot ?? privateSnapshot, rendering: .fullColor,
                       locked: locked, hideCompounds: hidden, numeralStyle: .dotMatrix,
                       intentIds: ["log", "unknown", "log"])
        }
        let allowed = model()
        #expect(allowed.visible?.spoken == privateSnapshot.spoken)
        #expect(allowed.intentIds == ["log"])
        for redacted in [model(.small, true), model(.medium, false, true), model(.gallery)] {
            #expect(redacted.visible == nil)
            #expect(redacted.intentIds.isEmpty)
        }
        let stale = WidgetContent.Snapshot(title: "Latest", value: "65", spoken: "Latest 65", signal: .signalSleep,
                                        approvedIntentIds: ["log"], stale: true)
        #expect(model(snapshot: stale).intentIds.isEmpty)
        let locked = WidgetHeadline(model: model(.small, true)).frame(width: 160, height: 130)
        let unlocked = WidgetHeadline(model: allowed).frame(width: 160, height: 130)
        #expect(try pixels(locked) != pixels(unlocked))
    }

    @Test func nativeStorybookRendersAtSupportedWidths() async throws {
        for (index, (_, page)) in storybook().enumerated() {
            let image = try await renderPage(page, index: index, width: 360, scale: 1)
            #expect(image.width == 360)
            #expect(image.height == 915)
        }
        let surface = GooseCore14.GooseScreen<EmptyView, EmptyView, EmptyView, EmptyView>.self
        #expect(surface.heroMinimum(usable: 800) == 460)
        #expect(surface.heroMinimum(usable: 1_080) == 540)
    }

    @Test func exportNativeStorybookWhenRequested() async throws {
        guard let path = ProcessInfo.processInfo.environment["GOOSE_RENDER_CORE14_DIR"], !path.isEmpty else { return }
        let directory = URL(fileURLWithPath: path, isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        for (index, (name, page)) in storybook().enumerated() {
            let image = try await renderPage(page, index: index, width: 412, scale: 2)
            #expect(image.width == 824 && image.height == 1830)
            let png = try #require(UIImage(cgImage: image).pngData())
            try png.write(to: directory.appendingPathComponent(name), options: .atomic)
            print("Core 14 exported \(name) (\(image.width) × \(image.height))")
        }
    }

    private func renderPage<V: View>(_ view: V, index: Int, width: CGFloat, scale: CGFloat) async throws -> CGImage {
        if index == 0 || index == 4 { return try render(view, width: width, scale: scale) }

        // Native text entry and scroll hosts need a window-backed render pass.
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let frame = CGRect(x: 0, y: 0, width: width, height: 915)
        let window = UIWindow(windowScene: scene)
        window.frame = frame
        window.overrideUserInterfaceStyle = .dark
        let container = UIViewController()
        let host = UIHostingController(rootView: view.frame(width: width, height: frame.height)
            .environment(\.displayScale, scale)
            .environment(\.colorScheme, .dark)
            .environment(\.dynamicTypeSize, .large))
        host.safeAreaRegions = []
        window.rootViewController = container
        container.addChild(host)
        host.view.frame = frame
        container.view.addSubview(host.view)
        host.didMove(toParent: container)
        window.isHidden = false
        defer { window.isHidden = true }
        try await settle(host)
        let format = UIGraphicsImageRendererFormat()
        format.opaque = true
        format.scale = scale
        let image = UIGraphicsImageRenderer(bounds: frame, format: format).image { _ in
            #expect(host.view.drawHierarchy(in: frame, afterScreenUpdates: true))
        }
        return try #require(image.cgImage)
    }

    private func render<V: View>(_ view: V, width: CGFloat, scale: CGFloat) throws -> CGImage {
        let renderer = ImageRenderer(content: view.frame(width: width, height: 915)
            .environment(\.displayScale, scale)
            .environment(\.colorScheme, .dark)
            .environment(\.dynamicTypeSize, .large))
        renderer.scale = scale
        return try #require(renderer.cgImage)
    }

    private func pixels<V: View>(_ view: V) throws -> Data {
        let renderer = ImageRenderer(content: view.environment(\.displayScale, 2)
            .environment(\.colorScheme, .dark).environment(\.dynamicTypeSize, .large))
        renderer.scale = 2
        let image = try #require(renderer.cgImage)
        let data = try #require(image.dataProvider?.data)
        return data as Data
    }

    private func sheet(keys: [String], inset: CGFloat = 0) -> SheetSpec {
        SheetSpec(kind: .drawer, sessionId: "dose", stackKeys: keys, dirty: false, keyboardInset: inset,
                  canCommit: true, titles: ["quick": .title(primary: "Quick", secondary: "Dose"),
                                            "more": .displayTitle(primary: "More", secondary: "options"),
                                            "supply": .title(primary: "Supply", secondary: "& Vial")])
    }

    private func fixtureView(_ fixture: SheetFixture) -> some View {
        @Bindable var fixture = fixture
        return GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
            GooseSheet(model: sheet(keys: fixture.keys), pane: { _ in
                SurfaceFlagProbe(fixture: fixture)
            }, footer: {
                FooterProbe(fixture: fixture).frame(height: 52)
            }, send: send)
        }
    }

    private func settle(_ controller: UIViewController) async throws {
        controller.view.setNeedsLayout()
        controller.view.layoutIfNeeded()
        try await Task.sleep(for: .milliseconds(330))
        controller.view.layoutIfNeeded()
    }
}

@Observable @MainActor
private final class SheetFixture {
    var keys = ["quick"]
    @ObservationIgnored weak var footer: UIView?
    @ObservationIgnored var paneInheritedSurface: Bool?
}

private struct FooterProbe: UIViewRepresentable {
    let fixture: SheetFixture

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        fixture.footer = view
        return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {}
}

private struct SurfaceFlagProbe: UIViewRepresentable {
    @Environment(\.gooseInsideSurface) private var inside
    let fixture: SheetFixture

    func makeUIView(context: Context) -> UIView { UIView() }

    func updateUIView(_ uiView: UIView, context: Context) {
        fixture.paneInheritedSurface = inside
    }
}

@MainActor
private extension GooseCore14PrimitivesTests {
    func storybook() -> [(String, AnyView)] {
        [
            ("ios-c14-k01-surface-type-orb-pill.png", AnyView(materialPage)),
            ("ios-c14-k02-row-field-scales.png", AnyView(inputPage)),
            ("ios-c14-k03-meter-plot-bar-state.png", AnyView(signalPage)),
            ("ios-c14-k04-dose-peeking-deck.png", AnyView(dosePage)),
            ("ios-c14-k05-radial-and-widgets.png", AnyView(clockPage))
        ]
    }

    var theme: GooseSwiftUITheme { .standard }

    func title(_ first: String, _ last: String = "", display: Bool = false) -> some View {
        GooseNumeral(value: "", unit: nil, type: display ? .displayTitle(primary: first, secondary: last) :
                        .cardTitle(primary: first, secondary: last),
                     spoken: [first, last].joined(separator: " "))
    }

    func page<V: View>(_ first: String, _ last: String, @ViewBuilder content: () -> V) -> some View {
        VStack(alignment: .leading, spacing: 7) {
            title(first, last, display: true).padding(.bottom, 3)
            content()
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .foregroundStyle(theme.color(.contentPrimary))
        .background(theme.void)
    }

    func panel<V: View>(_ tier: Tier = .slab, _ wash: Wash = .none, minHeight: CGFloat? = nil,
                        padding: CGFloat = 11, spacing: CGFloat = 8, cornerMark: Bool = false, @ViewBuilder content: @escaping () -> V) -> some View {
        GooseSurface(tier: tier, wash: wash, cornerMark: cornerMark) {
            VStack(alignment: .leading, spacing: spacing, content: content)
                .frame(minHeight: minHeight, alignment: .topLeading)
                .padding(padding)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    func orb(_ glyph: OrbSpec.Glyph, _ label: String, kind: OrbSpec.Kind = .action,
             active: Bool = false) -> some View {
        GooseOrb(model: OrbSpec(kind: kind, glyph: glyph, action: CoreAction(glyph.rawValue, label), active: active), send: send)
    }

    func pill(_ id: String, _ label: String, kind: PillSpec.Kind = .glass, dot: GooseColorRole? = nil,
              selected: Bool = false, enabled: Bool = true, icon: String? = nil) -> some View {
        GoosePill(model: PillSpec(kind: kind, actions: [CoreAction(id, label, enabled: enabled, selected: selected)],
                                  dot: dot, icon: icon), send: send)
    }

    var materialPage: some View {
        page("Material", "& type") {
            panel(.slab, .active(.signalRecoveryHigh)) {
                title("Surface", "levels")
                let swatches: [(String, GooseColorRole)] = [
                    ("Void", .surfaceVoid), ("Instrument", .coreField), ("Slab", .surfaceSlab),
                    ("Elevated", .surfaceElevated), ("Dock", .surfaceDock)
                ]
                ForEach(swatches.indices, id: \.self) { index in
                    StorybookSwatch(label: swatches[index].0, role: swatches[index].1)
                }
            }
            panel(.slab, .active(.signalSleep), cornerMark: true) {
                title("Sleep", "quality")
                GooseNumeral(value: "09:56", unit: nil, type: .focal(60), spoken: "Nine hours, fifty-six minutes")
                GooseMeter(model: MeterSpec(mode: .wave, samples: wave, signal: .signalSleep, spoken: ""))
                    .frame(height: 24)
                HStack {
                    GooseNumeral(value: "8,241", unit: "steps", type: .focal(35), spoken: "8,241 steps")
                    Spacer()
                    GooseNumeral(value: "↑ 1,052", unit: nil, type: .dense(15), spoken: "Up 1,052")
                }
                HStack {
                    Text("Samples · 10:33").foregroundStyle(theme.color(.coreMeta))
                    Spacer()
                    Text("24,801").fontDesign(.monospaced)
                }
                .font(.footnote.monospacedDigit())
            }
            panel(.slab, .active(.signalRecoveryHigh)) {
                HStack {
                    orb(.back, "Back", kind: .navigation)
                    Spacer()
                    orb(.close, "Close")
                    Spacer()
                    orb(.check, "Apply")
                    Spacer()
                    orb(.minus, "Decrease")
                    Spacer()
                    orb(.plus, "Increase")
                    Spacer()
                    orb(.overflow, "More options")
                }
                HStack {
                    orb(.on, "On", kind: .state, active: true)
                    Spacer()
                    orb(.off, "Off", kind: .state)
                    Spacer()
                    orb(.live, "Live", kind: .state, active: true)
                    Spacer()
                    orb(.plus, "Capture", kind: .capture)
                }
            }
            panel {
                GoosePill(model: PillSpec(kind: .segmented, actions: [
                    CoreAction("search", "Search"), CoreAction("barcode", "Barcode"), CoreAction("ocr", "OCR"),
                    CoreAction("macros", "Macros"), CoreAction("coach", "Coach")
                ], selectedId: "search"), send: send)
                HStack {
                    pill("caffeine", "Caffeine", kind: .chip, dot: .signalPkCaffeine)
                    Spacer()
                    pill("options", "More options")
                }
                pill("meal", "Log meal", kind: .primary)
                pill("remove", "Remove strap", kind: .destructive)
            }
        }
    }

    var inputPage: some View {
        page("Input", "& scale") {
            GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                GooseRow<EmptyView, EmptyView>.group(["alarm", "haptics", "transport", "stats"]) { row in
                    switch row {
                    case "alarm":
                        GooseRow(model: RowSpec(title: "Morning alarm", subtitle: "Weekdays", timestamp: "07:30",
                                                accessory: .state(.init(kind: .state, glyph: .on, action: nil, active: true))),
                                 leading: { EmptyView() }, trailing: { EmptyView() }, send: send)
                    case "haptics":
                        GooseRow(model: RowSpec(title: "Haptics", accessory: .toggle(true),
                                                action: CoreAction("haptics", "Haptics")),
                                 leading: { EmptyView() }, trailing: { EmptyView() }, send: send)
                    case "transport":
                        GooseRow(model: RowSpec(mode: .compact, title: "Transport", accessory: .value("BLE")),
                                 leading: { EmptyView() }, trailing: { EmptyView() }, send: send)
                    default:
                        GooseRow(model: RowSpec(mode: .statColumns, title: "", columns: [
                            .init("recent", "Recent", "84 ms"), .init("median", "Median", "79 ms"), .init("shift", "Shift", "+5 ms")
                        ]), leading: { EmptyView() }, trailing: { EmptyView() }, send: send)
                    }
                }
            }
            GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                HStack(alignment: .top, spacing: 6) {
                    GooseCore14.GooseField(model: FieldSpec(id: "dose", kind: .numeric, value: "65", label: "Amount",
                                                            unit: "mg"), send: send)
                        .frame(maxWidth: .infinity)
                    GooseCore14.GooseField(model: FieldSpec(id: "volume", kind: .numeric, value: "", label: "Volume",
                                                            unit: "mL", error: "Volume is required"), send: send)
                        .frame(maxWidth: .infinity)
                }
                .padding(.horizontal, 6)
                .padding(.vertical, 6)
            }
            panel(.slab, .active(.signalPkCaffeine), padding: 8) { doseRuler() }
            panel(.slab, .active(.signalSleep), padding: 8) {
                GooseScale(model: clockScale(ambiguous: false), send: send)
            }
            HStack(alignment: .top, spacing: 9) {
                panel(.slab, .active(.signalRecoveryHigh), minHeight: 80, padding: 9, spacing: 4) {
                    title("Sleep", "quality")
                    HStack {
                        GooseNumeral(value: "93", unit: "%", type: .focal(36), spoken: "93 percent")
                        Spacer(minLength: 0)
                        GooseScale(model: balance(.vertical, value: 93), send: send)
                            .frame(width: 50, height: 54)
                    }
                }
                panel(.slab, .active(.signalStrain), minHeight: 80, padding: 9, spacing: 4) {
                    title("HRV", "shift")
                    GooseScale(model: ScaleSpec(mode: .deltaSpectrum, min: -3, max: 3, value: 2, step: 1,
                                                unit: "ms", action: CoreAction("hrv", "Heart rate variability shift")), send: send)
                }
            }
        }
    }

    var signalPage: some View {
        GooseCore14.GooseScreen(mode: .utility, top: {
            GooseBar(mode: .top(back: CoreAction("back", "Back")),
                     title: .displayTitle(primary: "Signal", secondary: "& structure"),
                     leading: { EmptyView() }, trailing: { orb(.overflow, "More options") }, send: send)
                .padding(.vertical, 8)
        }, hero: {
            GooseSurface(tier: .instrument, wash: .active(.signalStrain), cornerMark: true) {
                VStack(alignment: .leading, spacing: 6) {
                    title("Circadian", "dial")
                    GoosePlot(model: dayRing, twin: { twinStage }, send: send)
                        .frame(width: 224, height: 224)
                        .frame(maxWidth: .infinity)
                }
                .padding(10)
            }
        }, body: {
            panel(.slab, .active(.signalRecoveryHigh), padding: 8, spacing: 4) {
                HStack {
                    title("Signal", "level")
                    Spacer()
                    GooseNumeral(value: "86", unit: "%", type: .focal(29), spoken: "86 percent")
                }
                GooseMeter(model: MeterSpec(mode: .led, samples: [0.86], signal: .signalRecoveryHigh, spoken: "")).frame(height: 12)
                GooseMeter(model: MeterSpec(mode: .track, samples: [0.76], signal: .signalSleep, spoken: "")).frame(height: 9)
                GooseMeter(model: MeterSpec(mode: .wave, samples: wave, signal: .coreFocus, spoken: "")).frame(height: 18)
                GooseMeter(model: MeterSpec(mode: .spark, samples: [0.3, 0.3, 0.52, 0.32, 0.3, 0.8, 0.13, 0.48, 0.32, 0.35, 0.62, 0.4],
                                            signal: .contentPrimary, spoken: "")).frame(height: 17)
            }
            panel(padding: 9, spacing: 5) {
                HStack {
                    title("R-R", "intervals")
                    Spacer()
                    Text("Personal IQR").font(.footnote).foregroundStyle(theme.color(.coreMeta))
                }
                GoosePill(model: PillSpec(kind: .segmented,
                                         actions: [CoreAction("line", "Line"), CoreAction("pk", "PK"),
                                                   CoreAction("stage", "Stage"), CoreAction("bars", "Bars"),
                                                   CoreAction("dist", "Dist")],
                                         selectedId: "line"), send: send)
                GoosePlot(model: chart(pk: false), twin: { EmptyView() }, send: send)
                    .frame(height: 89)
            }
            VStack(spacing: 4) {
                GooseState(model: StateSpec(kind: .empty, message: "No entries", action: CoreAction("add", "Add"),
                                            compact: true), send: send)
                GooseState(model: StateSpec(kind: .errorRetry, message: "Sync failed", action: CoreAction("retry", "Retry"),
                                            compact: true), send: send)
                GooseState(model: StateSpec(kind: .loading, message: "Loading", compact: true), send: send)
                GooseState(model: StateSpec(kind: .statusBanner(.calibration), message: "Calibration · Night 2 of 4",
                                            compact: true), send: send)
            }
        }, dock: {
            GooseBar(mode: .dock(selected: .today, selection: CoreAction("tab", "Tabs"), capture: CoreAction("capture", "Capture")),
                     title: nil, leading: { EmptyView() }, trailing: { EmptyView() }, send: send)
                .padding(.vertical, 8)
        })
        .foregroundStyle(theme.color(.contentPrimary))
    }

    private var twinStage: some View {
        let url = Bundle.main.url(forResource: "goose_twin_atlas", withExtension: "png", subdirectory: "Twin")
        let sprite = url.flatMap(GooseRaster.loadAtlasPng).flatMap {
            GooseTwinSpriteCache(atlas: $0, roles: theme.roles).frame(.idlePerch, 0)
        }
        return VStack(spacing: 2) {
            if let sprite {
                Image(decorative: sprite, scale: 1)
                    .interpolation(.none)
                    .resizable()
                    .frame(width: 76, height: 76)
                    .accessibilityLabel("Goose Twin")
            }
            GooseNumeral(value: "10:33", unit: nil, type: .focal(27), spoken: "10:33")
        }
        .padding(.bottom, 6)
    }

    var dosePage: some View {
        ZStack {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    title("Today", display: true)
                    Spacer()
                    pill("strap", "Strap · 86%", dot: .signalRecoveryHigh)
                }
                GooseSurface(tier: .instrument, wash: .hero(.signalRecoveryHigh), cornerMark: false) {
                    Color.clear.frame(height: 130)
                }
                .accessibilityHidden(true)
                Spacer(minLength: 0)
            }
            .padding(16)
            .background(theme.void)
            GooseSheet(model: sheet(keys: ["quick", "more"]), pane: { key in
                VStack(spacing: 14) {
                    panel(.instrument, .active(.signalPkCaffeine)) {
                        HStack {
                            Circle().fill(theme.color(.signalPkCaffeine)).frame(width: 7, height: 7)
                            title("Caffeine", "Oral")
                            Spacer(minLength: 0)
                            pill("compare", "Compare baseline", selected: true)
                        }
                        GooseNumeral(value: "65", unit: "mg", type: .focal(52), spoken: "65 milligrams")
                        if key == "more" {
                            GoosePlot(model: chart(pk: true), twin: { EmptyView() }, send: send).frame(height: 133)
                        }
                    }
                    doseRuler()
                    GooseSurface(tier: .instrument, wash: .none, cornerMark: false) {
                        GooseRow<EmptyView, EmptyView>.group(["inventory", "taken"]) { id in
                            GooseRow(model: RowSpec(title: id == "inventory" ? "Inventory" : "Taken",
                                                    subtitle: id == "inventory" ? "Concentration & stock" : "01:30 · Local time"),
                                     leading: { EmptyView() }, trailing: {
                                pill(id, id == "inventory" ? "Supply & Vial" : "Time",
                                     icon: id == "taken" ? "clock" : nil)
                            }, send: send)
                        }
                    }
                    GooseCore14.GooseField(model: FieldSpec(id: "note", kind: .text, value: "", label: "Note (optional)"), send: send)
                }
                .padding(.top, 8)
            }, footer: {
                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("Caffeine").font(.footnote).foregroundStyle(theme.color(.coreMeta))
                        GooseNumeral(value: "65 mg · 01:30", unit: nil, type: .dense(16), spoken: "65 milligrams at 01:30")
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    GoosePill(model: PillSpec(kind: .primary, actions: [CoreAction("log", "Log")],
                                              operation: .commit("dose")), send: send)
                        .frame(maxWidth: 166)
                }
            }, send: send)
        }
    }

    var clockPage: some View {
        page("Time", "picker") {
            GoosePill(model: PillSpec(kind: .segmented, actions: [
                CoreAction("repeated", "Repeated hour"), CoreAction("missing", "Missing hour")
            ], selectedId: "repeated"), send: send)
            panel(.instrument, .active(.signalSleep)) {
                title("1", "November")
                Text("New York · 2026 · Sample clock change")
                    .font(.footnote.monospacedDigit()).foregroundStyle(theme.color(.coreMeta))
                Text("01:00–01:59 occurs twice. Select an offset.")
                    .font(.footnote.monospacedDigit()).foregroundStyle(theme.color(.coreMeta))
            }
            panel(.elevated, .active(.signalSleep)) {
                GooseScale(model: clockScale(ambiguous: true), send: send)
            }
            title("Widget", "snapshots").padding(.top, 6)
            HStack(spacing: 10) {
                widget(.small, .fullColor, title: "Steps", value: "8,241", unit: "steps",
                       signal: .signalRecoveryHigh, meter: .wave, level: wave)
                    .frame(height: 104)
                widget(.small, .vibrant, title: "Sleep", value: "09:56", unit: "h",
                       signal: .signalSleep, meter: .wave, level: wave)
                    .frame(height: 104)

            }
            HStack(spacing: 10) {
                widget(.lockCirc, .fullColor, title: "Battery", value: "86", unit: "%",
                       signal: .signalRecoveryHigh, meter: .ring, level: [0.86])
                    .frame(width: 82, height: 82)
                    .frame(maxWidth: .infinity, alignment: .leading)
                widget(.compact, .fullColor, title: "Heart rate", value: "68", unit: "bpm", signal: .signalStrain)
                    .frame(height: 82)
                    .frame(maxWidth: .infinity)
                widget(.small, .fullColor, title: "Caffeine", value: "65", unit: "mg",
                       signal: .signalPkCaffeine, locked: true)
                    .frame(height: 82)
                    .frame(maxWidth: .infinity)
            }
        }
    }

    func widget(_ family: WidgetContent.Family, _ rendering: WidgetContent.Rendering, title: String, value: String,
                unit: String, signal: GooseColorRole, meter: MeterSpec.Mode? = nil, level: [Double?] = [],
                locked: Bool = false) -> some View {
        let data = WidgetContent.Snapshot(title: title, value: value, unit: unit,
                                       spoken: "\(title), \(value) \(unit)", signal: signal,
                                       meter: meter.map { MeterSpec(mode: $0, samples: level, signal: signal, spoken: "") },
                                       containsCompounds: locked)
        return WidgetHeadline(model: WidgetContent(family: family, snapshot: data, rendering: rendering,
                                           locked: locked, hideCompounds: locked, numeralStyle: .dotMatrix, intentIds: []))
    }

    var wave: [Double?] {
        let cycle: [Double] = [0.54, 0.85, 1, 0.88, 0.56, 0.36, 0.23, 0.12, 0.23]
        return (0..<54).map { cycle[$0 % cycle.count] }
    }

    func doseRuler() -> some View {
        GooseScale(model: ScaleSpec(mode: .pillRuler, min: 0, max: 160, value: 52, step: 4, unit: "mg",
                                    action: CoreAction("dose", "Dose amount"), format: { quanta in
            (Double(quanta) * 1.25).formatted(.number.precision(.fractionLength(0...2)))
        }), send: send)
    }

    func balance(_ axis: ScaleSpec.Axis, value: Int64) -> ScaleSpec {
        ScaleSpec(mode: .vernierBar, axis: axis, min: 0, max: 100, value: value, step: 1, unit: "%",
                  action: CoreAction("balance", "Balance"))
    }

    func clockScale(ambiguous: Bool) -> ScaleSpec {
        let context = "2026-11-01T01:30 America/New_York"
        return ScaleSpec(mode: .radialDial, min: 0, max: 1439, value: 90, step: 1, unit: "minutes",
                         choices: [.init(id: "first", label: "First UTC−04", utcMs: 1_793_511_000_000, context: context),
                                   .init(id: "second", label: "Second UTC−05", utcMs: 1_793_514_600_000, context: context)],
                         action: CoreAction("taken", "Local time"),
                         clock: .init(context: context, resolution: ambiguous ? .chooseOffset : .unique(1_793_511_000_000)),
                         cyclic: true, sessionId: "dose", format: { minutes in
            String(format: "%02lld:%02lld", minutes / 60, minutes % 60)
        })
    }

    func chart(pk: Bool) -> PlotSpec {
        let step: Int64 = 600_000
        let main = (0...72).map { index -> PlotSpec.Sample in
            let t = Double(index) / 72
            let value = pk ? 0.8 * (1 - exp(-24 * t)) * exp(-2.8 * t) + 0.16 * exp(-4 * t)
                           : 0.7 + 0.075 * sin(t * 36) + 0.035 * cos(t * 229)
            return .init(utcMs: Int64(index) * step, value: value, source: pk ? "model" : "strap", unit: pk ? "mg" : "ms")
        }
        let compare = main.enumerated().map { index, point in
            let t = Double(index) / 72
            return PlotSpec.Sample(utcMs: point.utcMs, value: pk ? 0.46 * exp(-3.2 * t) : 0.27 + 0.069 * cos(t * 37) + 0.019 * sin(t * 241),
                                   source: "baseline", unit: point.unit)
        }
        return PlotSpec(mode: .line, domain: 0...(72 * step),
                        lanes: [.init(samples: main, signal: pk ? .signalPkCaffeine : .signalRecoveryHigh, showsEndpoint: pk),
                                .init(samples: compare, signal: pk ? .coreMeta : .signalSleep, comparison: pk)],
                        quartiles: pk ? nil : 0.61...0.78, gaps: pk ? [] : [(32 * step)...(38 * step)], cursor: 49 * step,
                        spoken: pk ? "Modeled concentration with comparison" : "Beat intervals with an off-wrist gap",
                        action: CoreAction("trace", "Scrub time"), axisLabels: ["00:00", "06:00", "12:00"])
    }

    var dayRing: PlotSpec {
        let hour: Int64 = 3_600_000
        func lane(_ start: Double, _ end: Double, _ role: GooseColorRole) -> PlotSpec.Lane {
            PlotSpec.Lane(samples: [.init(utcMs: Int64(start * Double(hour)), value: 1, source: "sample", unit: ""),
                                    .init(utcMs: Int64(end * Double(hour)), value: 1, source: "sample", unit: "")], signal: role)
        }
        return PlotSpec(mode: .circular24h, domain: 0...(24 * hour),
                        lanes: [lane(0, 21, .signalRecoveryHigh), lane(5.6, 11, .signalSleep)],
                        cursor: hour + 30 * 60_000, spoken: "24-hour clock",
                        eventTimes: [19 * hour + 15 * 60_000, 20 * hour + 10 * 60_000])
    }
}

private struct StorybookSwatch: View {
    @Environment(\.displayScale) private var scale
    @Environment(\.gooseCoreTheme) private var theme
    let label: String
    let role: GooseColorRole

    var body: some View {
        let color = theme.roles[role]
        let shape = RoundedRectangle(cornerRadius: 12)
        HStack {
            Text(label).font(.subheadline.weight(.medium))
            Spacer()
            Text(String(format: "#%02X%02X%02X", color.red, color.green, color.blue))
                .font(.system(.footnote, design: .monospaced))
                .foregroundStyle(theme.color(.contentPrimary))
        }
        .padding(.horizontal, 12)
        .frame(minHeight: 29)
        .background(theme.color(role), in: shape)
        .overlay { shape.strokeBorder(theme.coreRim, lineWidth: 1 / scale) }
    }
}
