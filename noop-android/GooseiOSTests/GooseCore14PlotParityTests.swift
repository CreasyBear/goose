import Foundation
import GooseAppState
import SwiftUI
import Testing
import UIKit
@testable import GooseiOS

@MainActor
struct GooseCore14PlotParityTests {
    private let send: Send = { _ in }

    @Test func axisFormatFormatsAllFourModesAndPreservesBackwardCompatibility() throws {
        let gmt = try #require(TimeZone(secondsFromGMT: 0))
        // 2026-11-19T21:07:00Z
        let epochMs: Int64 = 1_795_122_420_000
        #expect(AxisFormat.clock24h.format(epochMs: epochMs, timeZone: gmt) == "21:07")
        #expect(AxisFormat.calendarDays.format(epochMs: epochMs, timeZone: gmt) == "Nov 19")

        let hourMs: Int64 = 3_600_000
        let origin = epochMs
        let rel = AxisFormat.relativeHours(originEpochMs: origin)
        #expect(rel.format(epochMs: origin - 3 * hourMs, timeZone: gmt) == "-3h")
        #expect(rel.format(epochMs: origin, timeZone: gmt) == "0h")
        #expect(rel.format(epochMs: origin + 8 * hourMs, timeZone: gmt) == "+8h")
        #expect(rel.format(epochMs: origin + 5_400_000, timeZone: gmt) == "+1.5h")
        #expect(rel.format(epochMs: origin - 5_400_000, timeZone: gmt) == "-1.5h")

        let mmss = AxisFormat.minutesSeconds
        #expect(mmss.format(epochMs: origin, domainStartMs: origin, timeZone: gmt) == "00:00")
        #expect(mmss.format(epochMs: origin + 90_000, domainStartMs: origin, timeZone: gmt) == "01:30")
        #expect(mmss.format(epochMs: origin + 185_000, domainStartMs: origin, timeZone: gmt) == "03:05")

        // Extreme Int64 bounds must never overflow.
        _ = rel.format(epochMs: Int64.max, timeZone: gmt)
        _ = rel.format(epochMs: Int64.min, timeZone: gmt)
        _ = mmss.format(epochMs: Int64.max, domainStartMs: Int64.min, timeZone: gmt)

        // Default PlotSpec leaves axisLabels empty unless explicitly provided or showsAxisLabels is true.
        let defaultSpec = PlotSpec(mode: .line, domain: origin...(origin + 8 * hourMs), lanes: [], spoken: "Default")
        #expect(defaultSpec.resolvedAxisLabels(timeZone: gmt).isEmpty)

        let explicitSpec = PlotSpec(mode: .line, domain: origin...(origin + 8 * hourMs), lanes: [],
                                    spoken: "Explicit", axisLabels: ["A", "B"],
                                    axisFormat: .relativeHours(originEpochMs: origin))
        #expect(explicitSpec.resolvedAxisLabels(timeZone: gmt) == ["A", "B"])

        let alignedSpec = PlotSpec(mode: .line,
                                   domain: (origin - 3 * hourMs)...(origin + 8 * hourMs),
                                   lanes: [],
                                   spoken: "Aligned",
                                   axisFormat: .relativeHours(originEpochMs: origin),
                                   showsAxisLabels: true)
        #expect(alignedSpec.resolvedAxisLabels(timeZone: gmt) == ["-3h", "+2.5h", "+8h"])

        let rrSpec = PlotSpec(mode: .line, domain: origin...(origin + 180_000), lanes: [],
                              spoken: "R-R", axisFormat: .minutesSeconds, showsAxisLabels: true)
        #expect(rrSpec.resolvedAxisLabels(timeZone: gmt) == ["00:00", "01:30", "03:00"])

        let hiddenCalendar = PlotSpec(mode: .line, domain: origin...(origin + 7 * 24 * hourMs), lanes: [],
                                      spoken: "Hidden calendar", axisFormat: .calendarDays, showsAxisLabels: false)
        #expect(hiddenCalendar.resolvedAxisLabels(timeZone: gmt).isEmpty)

        let hiddenRelative = PlotSpec(mode: .line, domain: origin...(origin + 8 * hourMs), lanes: [],
                                      spoken: "Hidden rel", axisFormat: .relativeHours(originEpochMs: origin),
                                      showsAxisLabels: false)
        #expect(hiddenRelative.resolvedAxisLabels(timeZone: gmt).isEmpty)
    }

    @Test func envelopeBandClipsToDomainAndSplitsAroundGaps() {
        let band = EnvelopeBand(
            points: [
                BandPoint(epochMs: 20_000, low: 50, high: 70),
                BandPoint(epochMs: 0, low: 40, high: 60),
                BandPoint(epochMs: 10_000, low: 45, high: 65)
            ],
            signal: .signalRecoveryHigh,
            alpha: 0.16
        )
        let spec = PlotSpec(
            mode: .line,
            domain: 2_000...18_000,
            lanes: [],
            gaps: [8_000...12_000],
            spoken: "IQRs",
            envelopeBands: [band]
        )
        let trace = CorePlotTrace(spec)
        #expect(trace.bands.count == 1)
        let segments = trace.bands[0].segments
        #expect(segments.count == 2)

        // Segment 1: clipped start at 2_000 up to gap start at 8_000
        #expect(segments[0].points.first?.epochMs == 2_000)
        #expect(segments[0].points.last?.epochMs == 8_000)
        #expect(abs((segments[0].points.first?.low ?? 0) - 41.0) < 0.001)
        #expect(abs((segments[0].points.last?.high ?? 0) - 64.0) < 0.001)

        // Segment 2: gap end at 12_000 up to clipped end at 18_000
        #expect(segments[1].points.first?.epochMs == 12_000)
        #expect(segments[1].points.last?.epochMs == 18_000)
        #expect(abs((segments[1].points.first?.low ?? 0) - 46.0) < 0.001)
        #expect(abs((segments[1].points.last?.high ?? 0) - 69.0) < 0.001)

        // Non-finite points break segments cleanly and inverted low/high is normalized.
        let noisyBand = EnvelopeBand(
            points: [
                BandPoint(epochMs: 1_000, low: 30, high: 20),
                BandPoint(epochMs: 2_000, low: .nan, high: 40),
                BandPoint(epochMs: 3_000, low: 10, high: 15),
                BandPoint(epochMs: 4_000, low: 12, high: 18)
            ],
            signal: .signalSleep,
            alpha: 2.5
        )
        let noisyTrace = CorePlotTrace(PlotSpec(mode: .line, domain: 0...5_000, lanes: [],
                                                spoken: "Noisy", envelopeBands: [noisyBand]))
        #expect(noisyTrace.bands[0].alpha == 1.0)
        #expect(noisyTrace.bands[0].segments.count == 2)
        #expect(noisyTrace.bands[0].segments[0].points == [BandPoint(epochMs: 1_000, low: 20, high: 30)])
        #expect(noisyTrace.bands[0].segments[1].points.count == 2)
    }

    @Test func verticalMarkersAndEnvelopeBandsRenderDistinctly() throws {
        let baseSamples = [
            PlotSpec.Sample(utcMs: 0, value: 52, source: "hr", unit: "bpm"),
            PlotSpec.Sample(utcMs: 5_000, value: 48, source: "hr", unit: "bpm"),
            PlotSpec.Sample(utcMs: 10_000, value: 55, source: "hr", unit: "bpm")
        ]
        let base = PlotSpec(mode: .line, domain: 0...10_000,
                            lanes: [.init(samples: baseSamples, signal: .signalRecoveryHigh)],
                            spoken: "HR")
        let withBand = PlotSpec(mode: .line, domain: 0...10_000,
                                lanes: [.init(samples: baseSamples, signal: .signalRecoveryHigh)],
                                spoken: "HR with IQR",
                                envelopeBands: [EnvelopeBand(points: [
                                    BandPoint(epochMs: 0, low: 45, high: 58),
                                    BandPoint(epochMs: 10_000, low: 46, high: 60)
                                ], signal: .signalRecoveryHigh)])
        let withMarkers = PlotSpec(mode: .line, domain: 0...10_000,
                                   lanes: [.init(samples: baseSamples, signal: .signalRecoveryHigh)],
                                   spoken: "HR with markers",
                                   verticalMarkers: [
                                       VerticalMarker(epochMs: 5_000, label: "Now", signal: .lineNow, dashed: true, pillAtTop: true),
                                       VerticalMarker(epochMs: 20_000, label: "Out", signal: .lineBedtime, dashed: false, pillAtTop: true)
                                   ])
        let basePx = try rasterPixels(GoosePlot(model: base, twin: { EmptyView() }, send: send).frame(width: 220, height: 120))
        let bandPx = try rasterPixels(GoosePlot(model: withBand, twin: { EmptyView() }, send: send).frame(width: 220, height: 120))
        let markerPx = try rasterPixels(GoosePlot(model: withMarkers, twin: { EmptyView() }, send: send).frame(width: 220, height: 120))
        #expect(basePx != bandPx)
        #expect(basePx != markerPx)
        #expect(bandPx != markerPx)
    }

    @Test func circularHitZoneRejectsPortholeAndOutsideAcceptsOuterRing() {
        let size = CGSize(width: 204, height: 204) // center (102, 102), radius = 100
        let center = CGPoint(x: 102, y: 102)
        // Inside Twin porthole (< 0.55R = 55) -> rejected for dial scrub
        #expect(!CorePlotGestureGate.isCircularScrubHit(point: center, size: size))
        #expect(!CorePlotGestureGate.isCircularScrubHit(point: CGPoint(x: 102 + 54.9, y: 102), size: size))
        #expect(!CorePlotGestureGate.isCircularScrubHit(point: CGPoint(x: 102, y: 102 - 40), size: size))

        // On outer ring band [0.55R, R + 12] -> accepted for dial scrub
        #expect(CorePlotGestureGate.isCircularScrubHit(point: CGPoint(x: 102 + 55.0, y: 102), size: size))
        #expect(CorePlotGestureGate.isCircularScrubHit(point: CGPoint(x: 102, y: 102 - 78), size: size))
        #expect(CorePlotGestureGate.isCircularScrubHit(point: CGPoint(x: 102 + 112.0, y: 102), size: size))

        // Outside outer ring (> R + 12) -> rejected
        #expect(!CorePlotGestureGate.isCircularScrubHit(point: CGPoint(x: 102 + 112.1, y: 102), size: size))
        #expect(!CorePlotGestureGate.isCircularScrubHit(point: .zero, size: size)) // corner ~144pt > 112pt

        // Invalid / zero / non-finite geometry -> rejected
        #expect(!CorePlotGestureGate.isCircularScrubHit(point: center, size: .zero))
        #expect(!CorePlotGestureGate.isCircularScrubHit(point: CGPoint(x: CGFloat.nan, y: 102), size: size))
        #expect(!CorePlotGestureGate.isCircularScrubHit(point: center, center: center, radius: 0))

        // Linear scroll-safe intent gating
        #expect(CorePlotGestureGate.linearIntent(translation: CGSize(width: 5, height: 1)) == .undecided)
        #expect(CorePlotGestureGate.linearIntent(translation: CGSize(width: 2, height: 14)) == .passToScroll)
        #expect(CorePlotGestureGate.linearIntent(translation: CGSize(width: 10, height: 10)) == .passToScroll)
        #expect(CorePlotGestureGate.linearIntent(translation: CGSize(width: 14, height: 3)) == .scrub)
    }

    @Test func plotSyncCursorSynchronizesLinkedPlotsWithoutParentRecomposition() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let cursor = PlotSyncCursor()
        var parentBodyCount = 0

        let samples = (0...10).map {
            PlotSpec.Sample(utcMs: Int64($0 * 1_000), value: Double($0), source: "test", unit: "ms")
        }
        let specA = PlotSpec(mode: .line, domain: 0...10_000,
                             lanes: [.init(samples: samples, signal: .signalRecoveryHigh)],
                             spoken: "Lane A")
        let specB = PlotSpec(mode: .stage, domain: 0...10_000,
                             lanes: [.init(samples: samples, signal: .signalSleep)],
                             spoken: "Lane B")

        struct SyncedParent: View {
            let specA: PlotSpec
            let specB: PlotSpec
            let cursor: PlotSyncCursor
            let onBody: () -> Void
            let send: Send

            var body: some View {
                let _ = onBody()
                VStack(spacing: 8) {
                    GoosePlot(model: specA, syncCursor: cursor, twin: { EmptyView() }, send: send)
                        .frame(height: 70)
                    GoosePlot(model: specB, syncCursor: cursor, twin: { EmptyView() }, send: send)
                        .frame(height: 70)
                }
                .frame(width: 240, height: 160)
            }
        }

        let window = UIWindow(windowScene: scene)
        let host = UIHostingController(rootView: SyncedParent(specA: specA, specB: specB, cursor: cursor,
                                                              onBody: { parentBodyCount += 1 }, send: send))
        window.frame = CGRect(x: 0, y: 0, width: 260, height: 200)
        window.rootViewController = host
        window.isHidden = false
        defer { window.isHidden = true }
        try await Task.sleep(for: .milliseconds(80))
        host.view.layoutIfNeeded()

        let initialParentCount = parentBodyCount
        let beforePng = try #require(renderView(host.view).pngData())

        cursor.cursorEpochMs = 5_000
        try await Task.sleep(for: .milliseconds(50))
        host.view.layoutIfNeeded()
        let scrubbedPng = try #require(renderView(host.view).pngData())

        #expect(scrubbedPng != beforePng)
        #expect(parentBodyCount == initialParentCount)

        cursor.cursorEpochMs = nil
        try await Task.sleep(for: .milliseconds(50))
        host.view.layoutIfNeeded()
        let clearedPng = try #require(renderView(host.view).pngData())
        #expect(clearedPng == beforePng)
        #expect(parentBodyCount == initialParentCount)
    }

    @Test func engravedCircularDialConfigAndEdgeCaseGeometryDoNotCrash() throws {
        let hour: Int64 = 3_600_000
        let lane = PlotSpec.Lane(
            samples: [
                .init(utcMs: 0, value: 1, source: "dial", unit: ""),
                .init(utcMs: 12 * hour, value: 1, source: "dial", unit: "")
            ],
            signal: .signalRecoveryHigh
        )
        let plain = PlotSpec(mode: .circular24h, domain: 0...(24 * hour), lanes: [lane], spoken: "Plain dial")
        let engraved = PlotSpec(
            mode: .circular24h,
            domain: 0...(24 * hour),
            lanes: [lane],
            spoken: "Engraved dial",
            verticalMarkers: [VerticalMarker(epochMs: 6 * hour, label: "Now", signal: .lineNow, dashed: false)],
            circularDialConfig: CircularDialConfig(ticks: 96, majorEvery: 4,
                                                   ambientGlowSignal: .signalRecoveryHigh,
                                                   ambientGlowAlpha: 0.20,
                                                   clockLabel: "21:07")
        )
        let plainPx = try rasterPixels(GoosePlot(model: plain, twin: { EmptyView() }, send: send).frame(width: 220, height: 220))
        let engravedPx = try rasterPixels(GoosePlot(model: engraved, twin: { EmptyView() }, send: send).frame(width: 220, height: 220))
        #expect(plainPx != engravedPx)

        // Edge-case geometry: 0x0, empty, single-point, NaN/Inf values, degenerate CircularDialConfig across all modes.
        let singleBand = EnvelopeBand(points: [BandPoint(epochMs: 500, low: .nan, high: .infinity),
                                               BandPoint(epochMs: 1_000, low: 10, high: 10)],
                                      signal: .signalSleep, alpha: .nan)
        let nanLane = PlotSpec.Lane(samples: [.init(utcMs: 1_000, value: .nan, source: "x", unit: "ms"),
                                              .init(utcMs: 1_500, value: .infinity, source: "x", unit: "ms"),
                                              .init(utcMs: 2_000, value: 42, source: "x", unit: "ms")],
                                    signal: .coreFocus)
        let badDial = CircularDialConfig(ticks: 0, majorEvery: 0, ambientGlowSignal: .signalRecoveryLow,
                                         ambientGlowAlpha: .infinity, clockLabel: "00:00")
        for mode in [PlotSpec.Mode.line, .stage, .stackedBars, .distribution, .circular24h] {
            let emptySpec = PlotSpec(mode: mode, domain: 0...0, lanes: [], spoken: "Empty",
                                     circularDialConfig: mode == .circular24h ? badDial : nil)
            let edgeSpec = PlotSpec(mode: mode, domain: 0...2_000, lanes: [nanLane],
                                    quartiles: -Double.infinity...Double.infinity,
                                    gaps: [500...1_200],
                                    cursor: 1_000,
                                    spoken: "Edge",
                                    verticalMarkers: [VerticalMarker(epochMs: 1_000, label: "Now")],
                                    envelopeBands: [singleBand],
                                    circularDialConfig: mode == .circular24h ? badDial : nil)
            for size in [CGFloat(0), CGFloat(1), CGFloat(140)] {
                let emptyRenderer = ImageRenderer(content: GoosePlot(model: emptySpec, twin: { EmptyView() }, send: send)
                    .frame(width: size, height: size))
                let edgeRenderer = ImageRenderer(content: GoosePlot(model: edgeSpec, twin: { EmptyView() }, send: send)
                    .frame(width: size, height: size))
                _ = emptyRenderer.cgImage
                _ = edgeRenderer.cgImage
            }
        }
    }

    private func rasterPixels<V: View>(_ view: V) throws -> [UInt8] {
        let renderer = ImageRenderer(content: view.environment(\.colorScheme, .dark))
        let image = try #require(renderer.cgImage)
        var bytes = [UInt8](repeating: 0, count: image.width * image.height * 4)
        let context = try #require(CGContext(
            data: &bytes,
            width: image.width,
            height: image.height,
            bitsPerComponent: 8,
            bytesPerRow: image.width * 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ))
        context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        return bytes
    }

    private func renderView(_ view: UIView) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.opaque = true
        format.scale = 1
        return UIGraphicsImageRenderer(bounds: view.bounds, format: format).image { _ in
            view.drawHierarchy(in: view.bounds, afterScreenUpdates: true)
        }
    }
}
