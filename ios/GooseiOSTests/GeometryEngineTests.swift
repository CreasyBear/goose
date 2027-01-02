import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
import UIKit
@testable import GooseiOS

/// The shared geometry engine: polar dial maths, Cartesian lane layout and ruler, concentric radii, the delta spectrum
/// and the three domain compositions rendered against every golden fixture.
@MainActor
struct GeometryEngineTests {
    private let send: Send = { _ in }
    private static let hour: Int64 = 3_600_000

    private static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<2 { root.deleteLastPathComponent() }
        return root
    }

    private func utc(_ iso: String) throws -> Int64 {
        let date = try #require(ISO8601DateFormatter().date(from: iso))
        return Int64(date.timeIntervalSince1970 * 1_000)
    }

    // MARK: - Polar

    @Test func dstBiologicalDaysProjectHonestlyOnBothProjections() throws {
        let zone = try #require(TimeZone(identifier: "America/New_York"))
        // 04:00 → 04:00 across spring-forward is 23 h; across fall-back it is 25 h.
        let springOpen = try utc("2026-03-07T09:00:00Z"), springClose = try utc("2026-03-08T08:00:00Z")
        let fallOpen = try utc("2026-10-31T08:00:00Z"), fallClose = try utc("2026-11-01T09:00:00Z")
        #expect(springClose - springOpen == 23 * Self.hour)
        #expect(fallClose - fallOpen == 25 * Self.hour)
        for (open, close) in [(springOpen, springClose), (fallOpen, fallClose)] {
            let linear = GoosePolarDialSpec(domain: open...close, projection: .domainLinear, spoken: "Day")
            #expect(linear.fraction(open) == 0)
            #expect(linear.fraction(close) == 1)
            #expect(abs(linear.fraction(open + (close - open) / 2) - 0.5) < 1e-9)
            #expect(linear.instant(forFraction: 0.5) == open + (close - open) / 2)
        }
        let wall = GoosePolarDialSpec(domain: springOpen...springClose, projection: .wallClock(zone), spoken: "Day")
        // 01:30 EST and 03:30 EDT are one real hour apart but two engraved hours apart: the 02:00 hour is skipped.
        let beforeJump = try utc("2026-03-08T06:30:00Z"), afterJump = try utc("2026-03-08T07:30:00Z")
        #expect(abs(wall.fraction(beforeJump) - 1.5 / 24) < 1e-9)
        #expect(abs(wall.fraction(afterJump) - 3.5 / 24) < 1e-9)
        #expect(abs(GoosePolarDialGeometry.degrees(fraction: wall.fraction(afterJump)) - (3.5 * 15 - 90)) < 1e-9)
        // The opening instant sits under its own 04:00 engraving, and the scrub inverse lands back on it.
        #expect(abs(wall.fraction(springOpen) - 4.0 / 24) < 1e-9)
        #expect(wall.instant(forFraction: 10.0 / 24) == springOpen + 6 * Self.hour)
        // Fall back: both 01:30s share one angle, the repeated hour overlays itself instead of shifting the ring.
        let fallWall = GoosePolarDialSpec(domain: fallOpen...fallClose, projection: .wallClock(zone), spoken: "Day")
        #expect(fallWall.fraction(try utc("2026-11-01T05:30:00Z")) == fallWall.fraction(try utc("2026-11-01T06:30:00Z")))
        // An arc across midnight unwraps clockwise instead of sweeping backwards.
        let sleep = GoosePolarDialSpec.Arc(startMs: try utc("2026-03-08T03:00:00Z"), endMs: beforeJump, signal: .signalSleep)
        let (from, to) = wall.sweep(sleep)
        #expect(from > 0.9 && to > 1 && to - from < 0.5)
    }

    @Test func legacyCircularSpecKeepsItsDomainGeometry() {
        let lane = PlotSpec.Lane(samples: [.init(utcMs: 0, value: 62, source: "recovery", unit: "%"),
                                           .init(utcMs: 6 * Self.hour, value: 62, source: "recovery", unit: "%"),
                                           .init(utcMs: 12 * Self.hour, value: 62, source: "recovery", unit: "%")],
                                 signal: .signalRecoveryHigh)
        let model = PlotSpec(mode: .circular24h, domain: 0...(24 * Self.hour), lanes: [lane], cursor: 6 * Self.hour,
                             spoken: "Dial", eventTimes: [3 * Self.hour])
        let spec = GoosePolarDialSpec(legacy: model)
        #expect(spec.arcs.count == 1)   // contiguous pairs merge into one sweep
        #expect(spec.arcs[0].startMs == 0 && spec.arcs[0].endMs == 12 * Self.hour)
        #expect(spec.fraction(6 * Self.hour) == 0.25)
        #expect(spec.readout(at: 6 * Self.hour, scrubbing: true) == "06:00, Recovery 62 %")
    }

    // MARK: - Cartesian

    @Test func multiLaneLayoutCollapsesEmptyLanesAndReservesRailAndRuler() throws {
        let slots: [GooseCartesianPlotLayout.Slot] = [.init(weight: 1, hasData: true), .init(weight: 1, hasData: false),
                                                     .init(weight: 2, hasData: true)]
        let frames = GooseCartesianPlotLayout.frames(size: CGSize(width: 375, height: 300), slots: slots, rail: true, ruler: true)
        let hr = try #require(frames.lanes[0]), hrv = try #require(frames.lanes[2])
        #expect(frames.lanes[1] == nil)   // SpO2 with no data gives its height away
        #expect(hr.minY == GooseCartesianPlotLayout.pillRail)
        #expect(abs(hrv.maxY - (300 - GooseCartesianPlotLayout.rulerInset)) < 1e-9)
        #expect(abs(hrv.minY - hr.maxY - GooseCartesianPlotLayout.laneGap) < 1e-9)
        #expect(abs(hrv.height - 2 * hr.height) < 1e-9)
        #expect(frames.rail == CGRect(x: 0, y: 0, width: 375, height: 18))
        #expect(frames.plot?.minY == hr.minY && frames.plot?.maxY == hrv.maxY)
        let empty = GooseCartesianPlotLayout.frames(size: CGSize(width: 375, height: 300),
                                                    slots: [.init(weight: 1, hasData: false)], rail: false, ruler: true)
        #expect(empty.plot == nil)

        let spo2 = CompositePlotSpec.Lane(id: "spo2", title: "SpO2", unit: "%",
                                          plot: PlotSpec(mode: .line, domain: 0...10, lanes: [.init(samples: [
                                              .init(utcMs: 5, value: nil, source: "strap", unit: "%")], signal: .signalOxygen)], spoken: "SpO2"))
        #expect(!spo2.hasData)

        let projection = CartesianProjection(domain: 0...1_000, rect: CGRect(x: 10, y: 20, width: 200, height: 100), yBounds: 0...50)
        #expect(projection.x(500) == 110)
        #expect(projection.y(0) == 120 && projection.y(50) == 20)
        #expect(projection.utc(atX: 60) == 250)
        #expect(projection.utc(atX: -40) == 0)
    }

    @Test func rulerLabelsNeverCollideOrClipAtPhoneWidths() throws {
        let zone = try #require(TimeZone(identifier: "Australia/Perth"))
        let end = try utc("2026-03-08T16:00:00Z")
        let domains: [(ClosedRange<Int64>, AxisFormat)] = [
            ((end - 36 * Self.hour)...end, .clock24h),
            ((end - 21 * 24 * Self.hour)...end, .calendarDays),
            ((end - 90 * 24 * Self.hour)...end, .calendarDays)
        ]
        for width in [CGFloat(375), 430, 343, 398] {
            for (domain, format) in domains {
                let layout = GooseCartesianPlotRuler.layout(domain: domain, width: width, format: format, timeZone: zone)
                #expect(layout.labels.count >= 3, "\(width) \(format)")
                for label in layout.labels {
                    #expect(label.frame.minX >= 0 && label.frame.maxX <= width, "clipped \(label.text) at \(width)")
                }
                for (a, b) in zip(layout.labels, layout.labels.dropFirst()) {
                    #expect(b.frame.minX - a.frame.maxX >= GooseCartesianPlotRuler.labelGap - 1e-9,
                            "\(a.text) collides with \(b.text) at \(width)")
                }
                #expect(layout.ticks.contains { $0.major } && layout.ticks.contains { !$0.major })
                #expect(layout.ticks.allSatisfy { $0.x >= 0 && $0.x <= width })
            }
            let hours = GooseCartesianPlotRuler.layout(domain: domains[0].0, width: width, format: .clock24h, timeZone: zone)
            #expect(hours.labels.contains { $0.chip }, "a 36 h axis carries a midnight date chip")
            let days = GooseCartesianPlotRuler.layout(domain: domains[1].0, width: width, format: .calendarDays, timeZone: zone)
            #expect(days.labels.count == 3)
            #expect(days.labels.first?.frame.minX == 0 && days.labels.last?.frame.maxX == width)
            let mid = try #require(days.labels.dropFirst().first)
            #expect(days.ticks.contains { $0.major && abs($0.x - mid.frame.midX) < 0.5 }, "mid label sits on a major tick")
        }
    }

    @Test func gapSplitNeverBridgesMissingValues() {
        let day: Int64 = 86_400_000
        let values: [Double?] = [50, 52, nil, 49, nil, .nan, 51]
        let samples = values.enumerated().map { PlotSpec.Sample(utcMs: Int64($0.offset) * day, value: $0.element, source: "hrv", unit: "ms") }
        #expect(GooseCartesianPlotLayout.gapSplitRanges(samples) == [0..<2, 3..<4, 6..<7])
        #expect(GooseCartesianPlotLayout.missingSpans(samples) == [day...(3 * day), (3 * day)...(6 * day)])
        // A missing day without a nil placeholder is still a break when the cadence says so.
        let sparse = [0, 1, 3].map { PlotSpec.Sample(utcMs: Int64($0) * day, value: 60, source: "rhr", unit: "bpm") }
        #expect(GooseCartesianPlotLayout.gapSplitRanges(sparse, maxStepMs: day * 3 / 2) == [0..<2, 2..<3])
        #expect(GooseCartesianPlotLayout.gapSplitRanges(sparse) == [0..<3])
        #expect(GooseCartesianPlotLayout.gapSplitRanges([]).isEmpty)
    }

    // MARK: - Core-14 primitives

    @Test func concentricRadiusSubtractsPadding() {
        #expect(GooseConcentricRadius.inner(outer: 24, padding: 12) == 12)
        #expect(GooseConcentricRadius.inner(outer: CGFloat(GooseRadius.coreSlab), padding: 14) == CGFloat(GooseRadius.coreSlab) - 14)
        #expect(GooseConcentricRadius.inner(outer: 10, padding: 16) == 0)
        #expect(GooseConcentricRadius.inner(outer: .nan, padding: 4) == 0)
        #expect(GooseConcentricRadius.outer(inner: 12, padding: 12) == 24)
        #expect(GooseConcentricRadius.inner(outer: GooseConcentricRadius.outer(inner: 9, padding: 7), padding: 7) == 9)
    }

    @Test func aProgramWithTooFewDosesForAShareSaysHowManyWereTaken() {
        func card(_ pct: Double?, _ doses: (taken: Int, due: Int)?) -> ProgramCardSpec {
            ProgramCardSpec(id: "p", title: "Program", kind: .dailyStack, adherencePct: pct, doses: doses)
        }
        #expect(card(nil, (2, 3)).focalText == "2/3" && card(nil, (2, 3)).spoken.contains("2 of 3 doses taken"))
        #expect(card(92, (12, 13)).focalText == "92%")
        #expect(card(nil, (0, 0)).nothingDueYet && card(nil, (0, 0)).spoken.contains("Nothing due yet"))
        #expect(!card(nil, (2, 3)).nothingDueYet && !card(nil, nil).nothingDueYet)
        #expect(card(nil, nil).focalText == "—" && !card(nil, nil).spoken.contains("doses"), "a card with no count says nothing of it")
    }

    @Test func deltaSpectrumLightsTheValueTickNeverAPinnedCentre() {
        func spectrum(_ value: Int64, calibrating: Bool = false) -> ScaleSpec {
            ScaleSpec(mode: .deltaSpectrum, min: -30, max: 30, value: value, step: 1, unit: "ms",
                      enabled: false, action: CoreAction("vital.hrv", "HRV", enabled: false), calibrating: calibrating)
        }
        #expect(DeltaSpectrum.activeTick(for: spectrum(-30)) == -15)
        #expect(DeltaSpectrum.activeTick(for: spectrum(-8)) == -4)
        #expect(DeltaSpectrum.activeTick(for: spectrum(0)) == 0)
        #expect(DeltaSpectrum.activeTick(for: spectrum(12)) == 6)
        #expect(DeltaSpectrum.activeTick(for: spectrum(30)) == 15)
        #expect(DeltaSpectrum.activeTick(for: spectrum(12, calibrating: true)) == nil)
        #expect(DeltaSpectrum.activeTick(fraction: nil) == nil)
        #expect(DeltaSpectrum.activeTick(fraction: .nan) == nil)
        #expect(GooseMeter.litCount(level: 0, count: 32) == 0)
        #expect(GooseMeter.litCount(level: nil, count: 32) == 0)
        #expect(GooseMeter.litCount(level: 0.004, count: 32) == 1)
        #expect(GooseMeter.litCount(level: 0.5, count: 32) == 16)
        #expect(GooseMeter.litCount(level: 1.4, count: 32) == 32)
    }

    // MARK: - Domain compositions against the six golden fixtures

    @Test func compositionsRenderEveryGoldenFixtureHonestly() throws {
        for id in GooseGoldenFixtureBoot.fixtureIds {
            let path = Self.repoRoot.appendingPathComponent("spec/golden-snapshots/\(id).json").path
            let snapshot = try GooseGoldenFixtureBoot.load(path)
            let rows = snapshot.today.dueGroups.map {
                DueStackRowSpec(group: $0, dueTime: "09:00", action: CoreAction("due.\($0.id)", "Take"))
            }
            #expect(rows.count == snapshot.today.dueGroups.count)
            let cards = snapshot.programRollups.map { ProgramCardSpec(rollup: $0, kind: .steppedTitration) }
            for (card, rollup) in zip(cards, snapshot.programRollups) {
                #expect(card.baseline == (rollup.bodyWeightDeltaKg.map { .delta($0, unit: "kg") } ?? .calibrating))
                #expect((card.adherenceText == "—") == (rollup.adherencePct == nil))
                // No share is not "nothing due yet": what was taken of what was due is said in its place.
                if rollup.adherencePct == nil, rollup.dosesPlanned > 0 {
                    #expect(card.focalText == "\(rollup.dosesTaken)/\(rollup.dosesPlanned)" && !card.spoken.contains("Nothing due yet"))
                }
            }
            let grid = AdherenceGridSpec(calendar: snapshot.adherenceSummary, action: CoreAction("adherence", "Day"))
            #expect(grid.days.count == min(90, snapshot.adherenceSummary.days.count))
            #expect(grid.cells.allSatisfy { (0..<7).contains($0.row) && $0.column >= 0 })
            for width in [CGFloat(375), 430] {
                let page = VStack(spacing: 12) {
                    ForEach(rows) { DueStackRow(spec: $0, send: send) }
                    ForEach(cards) { ProgramCard(spec: $0, send: send) }
                    AdherenceGrid(spec: grid, send: send)
                }
                .padding(16)
                .frame(width: width)
                let image = try #require(ImageRenderer(content: page.environment(\.colorScheme, .dark)).cgImage,
                                         "\(id) at \(width)")
                #expect(image.width > 0 && image.height > 0)
            }
        }
        // Fixture 01: the twelve-compound stack keeps its site advice and stack count; fixture 04 is calibrating.
        let multi = try GooseGoldenFixtureBoot.load(Self.repoRoot.appendingPathComponent(
            "spec/golden-snapshots/01_twelve_simultaneous_multi_route.json").path)
        let row = try #require(multi.today.dueGroups.first.map {
            DueStackRowSpec(group: $0, dueTime: "09:00", action: CoreAction("due", "Take"))
        })
        #expect(row.items.count == 2 && row.title == "Due Stack")
        #expect(row.items[0].site == "Abdomen LR" && row.items[0].dose == "5 mg" && row.items[1].site == nil)
        #expect(row.spoken.contains("Tirzepatide (SC Weekly) 5 mg Abdomen LR"))
        let uncalibrated = try GooseGoldenFixtureBoot.load(Self.repoRoot.appendingPathComponent(
            "spec/golden-snapshots/04_uncalibrated_night2_baseline.json").path)
        let card = try #require(uncalibrated.programRollups.first.map { ProgramCardSpec(rollup: $0, kind: .dailyStack) })
        #expect(card.baseline == .calibrating && card.baselineText == "Calibrating")
        let empty = AdherenceGridSpec(calendar: .empty(fromDayIso: "2026-01-01", toDayIso: "2026-03-31"))
        #expect(empty.cells.isEmpty && empty.columns == 0)
        #expect(DueStackRow.countdown(14_200) == "0:15" && DueStackRow.countdown(900_000) == "15:00")
    }

    @Test func polarAndCartesianEnginesRenderDistinctRasters() throws {
        let day = 24 * Self.hour
        let dial = GoosePolarDialSpec(domain: 0...day, projection: .domainLinear,
                                      arcs: [.init(startMs: 22 * Self.hour, endMs: day, signal: .signalSleep, label: "Sleep")],
                                      ticks: [.init(epochMs: 9 * Self.hour, signal: .signalPkCaffeine)],
                                      cursorMs: 9 * Self.hour, spoken: "Dial")
        let lanes = ["hr", "spo2", "hrv"].map { id in
            CompositePlotSpec.Lane(id: id, title: id.uppercased(), unit: "u", plot: PlotSpec(
                mode: .line, domain: 0...day, lanes: [.init(samples: id == "spo2" ? [] : (0...24).map {
                    .init(utcMs: Int64($0) * Self.hour, value: $0 == 12 ? nil : Double($0 % 7), source: id, unit: "u")
                }, signal: .signalRecoveryHigh)], spoken: id))
        }
        let composite = CompositePlotSpec(domain: 0...day, lanes: lanes,
                                          markers: [VerticalMarker(epochMs: 12 * Self.hour, label: "Now", signal: .lineNow)],
                                          spoken: "Composite")
        let dialImage = try #require(ImageRenderer(content: GoosePolarDial(spec: dial, center: { EmptyView() }, send: send)
            .frame(width: 240, height: 240).environment(\.colorScheme, .dark)).cgImage)
        let plotImage = try #require(ImageRenderer(content: GooseCompositePlot(spec: composite, send: send)
            .frame(width: 375, height: 260).environment(\.colorScheme, .dark)).cgImage)
        #expect(dialImage.width > 0 && plotImage.height > 0)
        #expect(composite.showsRail && !composite.lanes[1].hasData)
    }

    @Test func core21InstrumentsPreserveSuppressionAndGapContracts() {
        // Hard <14/14 calibration suppression even when densities are non-empty.
        let uncalibrated = GooseCausalPlotSpec(
            title: "Melatonin ER",
            withCount: 8,
            withoutCount: 80,
            requiredCount: 14,
            withDensity: [0.1, 0.5, 0.2],
            withoutDensity: [0.2, 0.6, 0.3],
            spoken: "Building 8 of 14"
        )
        #expect(!uncalibrated.isCalibrated)

        let calibrated = GooseCausalPlotSpec(
            title: "Caffeine",
            withCount: 14,
            withoutCount: 20,
            requiredCount: 14,
            withDensity: [0.1, 0.5, 0.2],
            withoutDensity: [0.2, 0.6, 0.3],
            spoken: "Calibrated"
        )
        #expect(calibrated.isCalibrated)

        // Broken path segmentation never bridges nil or non-finite values.
        let segments = GooseCore21CanvasHelpers.brokenSegments([
            CGPoint(x: 0, y: 1),
            CGPoint(x: 1, y: 2),
            nil,
            CGPoint(x: 3, y: 4),
            CGPoint(x: CGFloat.nan, y: 5),
            CGPoint(x: 6, y: 7),
        ])
        #expect(segments.count == 3)
        #expect(segments.map(\.count) == [2, 1, 1])
    }

    @Test func dialClockMapsCardinalsAndLogicalDaySweep() throws {
        // Clockwise from the top, starting at noon.
        #expect(GooseDialClock.angle(minutes: 12 * 60) == 0)
        #expect(GooseDialClock.angle(minutes: 18 * 60) == 90)
        #expect(GooseDialClock.angle(minutes: 0) == 180)
        #expect(GooseDialClock.angle(minutes: 6 * 60) == 270)

        // 04:00 to 02:30 the following day, in UTC seconds.
        let arcs = GooseDialClock.arcs(from: 4 * 3_600, to: 26 * 3_600 + 30 * 60, zone: .utc)
        #expect(arcs.count == 1)
        let arc = try #require(arcs.first)
        #expect(arc.start == 240)
        #expect(arc.sweep == 337.5)
    }

    @Test func core14Wave4aExtensionsKeepBoundsFocusAndLabelsHonest() throws {
        let gmt = try #require(TimeZone(secondsFromGMT: 0))
        let exposure = AxisFormat.exposure(unit: "mg", scale: 1_000)
        #expect(exposure.format(epochMs: 12_500, timeZone: gmt) == "12.5 mg")
        let exposureRuler = GooseCartesianPlotRuler.layout(domain: 0...25_000, width: 375, format: exposure, timeZone: gmt)
        #expect(exposureRuler.labels.map(\.text) == ["0 mg", "12.5 mg", "25 mg"])

        let raw = PlotSpec.Sample(utcMs: 500, value: 42, source: "hrv", unit: "ms")
        let band = PlotSpec.EnvelopeBand(points: [.init(epochMs: 0, low: 35, high: 48), .init(epochMs: 1_000, low: 38, high: 52)],
                                         signal: .signalRecoveryHigh)
        let focused = PlotSpec.Lane(samples: [raw], signal: .signalRecoveryHigh, compoundSlot: 0,
                                    rawSamples: [raw], seriesId: "caffeine", envelope: band)
        let peer = PlotSpec.Lane(samples: [.init(utcMs: 500, value: 18, source: "pk", unit: "mg")],
                                 signal: .instrumentIndex, compoundSlot: 1, seriesId: "theanine")
        let plot = PlotSpec(mode: .scatter, domain: 0...1_000, lanes: [peer, focused],
                            spoken: "Focus", focusedSeriesId: "caffeine",
                            phaseBands: [.init(epochMsRange: 200...400, label: "Off", isCycleOff: true)])
        let composite = CompositePlotSpec(legacy: plot)
        let resolved = CartesianGeometry.resolve(composite)
        #expect(composite.focusedSeriesId == "caffeine")
        #expect(composite.lanes[0].hasData)
        let readout = composite.readout(at: 500, lanes: resolved)
        let focusedRange = try #require(readout.range(of: "42 ms"))
        let peerRange = try #require(readout.range(of: "18 mg"))
        #expect(focusedRange.lowerBound < peerRange.lowerBound)

        let row = RowSpec(title: "Overlap", accent: GooseSeriesTint(role: .signalWarning),
                          microTrack: .windowSpan(startFraction: 0.2, endFraction: 0.6, nowFraction: 0.4,
                                                  signal: GooseSeriesTint(role: .signalWarning)),
                          disclosureDetail: "Window overlap detail")
        #expect(row.disclosureDetail == "Window overlap detail")

        let calibration = CoreCalibrationProgress(current: 3, required: 14, isMet: false,
                                                  arms: CoreCalibrationArms(withCount: 3, withoutCount: 5),
                                                  labelKind: .interferometerNights)
        let state = StateSpec(kind: .statusBanner(.calibration), message: "Calibrating",
                              calibration: calibration, emptyHint: "Not modelled.")
        #expect(state.calibration?.arms?.withCount == 3)
        #expect(GooseState.normalizedEmptyHint(state.emptyHint) == "Not modelled")
    }
}
