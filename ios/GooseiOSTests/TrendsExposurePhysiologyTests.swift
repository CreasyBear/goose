import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
@testable import GooseiOS

/// The Trends `Exposure × Physiology` card read from the golden fixtures: each lane's latest value and its scale, the
/// dash for a lane with no scored day, the daily exposure bars and their three direct labels, and the change-point
/// cache that must not re-run PELT when only the bundle serial moved.
@MainActor
struct TrendsExposurePhysiologyTests {
    private static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { root.deleteLastPathComponent() }
        return root
    }

    private func fixture(_ id: String) throws -> GooseGoldenSnapshot {
        try GooseGoldenFixtureBoot.load(Self.repoRoot.appendingPathComponent("spec/golden-snapshots/\(id).json").path)
    }

    private func makeModel(_ golden: GooseGoldenSnapshot, days: Int) -> ExposurePhysiologyModel {
        let history = TrendsHistory(golden: golden)
        return ExposurePhysiologyModel(trends: golden.trends, days: days, compounds: history.compounds, roles: history.roles,
                                       calibrated: history.calibration.isCalibrated)
    }

    // MARK: - Lane header: latest value and unit

    @Test func eachLaneHeaderReadsItsLatestValueWithItsUnit() throws {
        let model = try makeModel(fixture("01_twelve_simultaneous_multi_route"), days: 21)
        let headers = Dictionary(uniqueKeysWithValues: model.activeLanes.map { ($0.key, $0.headerValue) })
        // Fixture 01, 21 days: the last day of every series is scored.
        #expect(headers[GooseTrendLane.hrv.rawValue] == "47 ms")
        #expect(headers[GooseTrendLane.restingHr.rawValue] == "59 bpm")
        #expect(headers[GooseTrendLane.recovery.rawValue] == "81%")
        #expect(headers[GooseTrendLane.spo2.rawValue] == "96%")
        #expect(headers[GooseTrendMetric.strain.rawValue] == "14.0/21")
        #expect(headers.count == 6)
        // The plot caption carries it: `HRV · 47 ms`, the title alone left for the scrub callout.
        let spec = model.spec(hidden: [])
        for lane in model.activeLanes {
            let drawn = try #require(spec.lanes.first { $0.id == lane.key })
            #expect(drawn.title == lane.title)
            #expect(drawn.unit == lane.headerValue)
        }
    }

    @Test func sleepReadsHoursAndMinutes() throws {
        let model = try makeModel(fixture("01_twelve_simultaneous_multi_route"), days: 21)
        let sleep = try #require(model.activeLanes.first { $0.lane == .sleep })
        // 429 minutes on the last day.
        #expect(sleep.headerValue == "7h 9m")
        #expect(model.spec(hidden: []).lanes.first { $0.id == sleep.key }?.unit == "7h 9m")
        // The plotted minutes carry their unit, so the in-plot scrub callout is never a bare number.
        let samples = try #require(model.plot(sleep).lanes.first).samples
        #expect(samples.allSatisfy { $0.unit == "min" })
    }

    @Test func theHeaderSkipsAMissingLastDay() {
        let lane = ExposurePhysiologyModel.PhysioLane(key: "HRV", lane: .hrv, title: "HRV", unit: "ms", role: .signalLabActive,
                                                      values: [50, 62, .nan])
        #expect(lane.headerValue == "62 ms")
    }

    @Test func aLaneWithNoScoredDayReadsADashAndTheNote() throws {
        let golden = try fixture("02_sparse_90d_gaps_missing_spo2")
        for days in TrendsSnapshot.windows {
            let model = makeModel(golden, days: days)
            let spo2 = try #require(model.physiology.first { $0.lane == .spo2 })
            #expect(spo2.headerValue == GooseFormat.missing)
            #expect(model.collapseNote == "\(GooseGlossary.spo2) \(GooseFormat.missing) not recorded in this \(days)-day window")
            // Collapsed, never an empty box.
            #expect(!model.spec(hidden: []).lanes.contains { $0.id == spo2.key })
            // A lane with gaps still reads its latest scored day.
            #expect(model.activeLanes.first { $0.lane == .hrv }?.headerValue == "55 ms")
        }
    }

    // MARK: - Lane scale: the window's high and low

    private func lane(_ lane: GooseTrendLane?, _ values: [Float]) -> ExposurePhysiologyModel.PhysioLane {
        ExposurePhysiologyModel.PhysioLane(key: lane?.rawValue ?? GooseTrendMetric.strain.rawValue, lane: lane, title: "",
                                           unit: lane == nil ? "/21" : "", role: .signalLabActive, values: values)
    }

    @Test func eachLaneScaleIsTheWindowHighAndLow() throws {
        let hrv = try #require(lane(.hrv, [50, 62, .nan, 41]).scale)
        #expect(hrv == ExposurePhysiologyModel.LaneScale(high: 62, low: 41, highText: "62", lowText: "41"))
        // Sleep is stored in minutes and printed in hours: 456 min and 390 min.
        let sleep = try #require(lane(.sleep, [420, 456, .nan, 390]).scale)
        #expect(sleep.highText == "7.6h" && sleep.lowText == "6.5h")
        let strain = try #require(lane(nil, [9.5, 14.25, 12]).scale)
        #expect(strain.highText == "14.3" && strain.lowText == "9.5")
        // No scored day, no scale.
        #expect(lane(.spo2, [.nan, .nan]).scale == nil)

        let model = try makeModel(fixture("01_twelve_simultaneous_multi_route"), days: 21)
        #expect(model.laneScales[GooseTrendLane.hrv.rawValue].map { [$0.highText, $0.lowText] } == ["56", "46"])
        #expect(model.laneScales[GooseTrendLane.restingHr.rawValue].map { [$0.highText, $0.lowText] } == ["59", "55"])
        #expect(model.laneScales[GooseTrendLane.recovery.rawValue].map { [$0.highText, $0.lowText] } == ["81", "61"])
        #expect(model.laneScales[GooseTrendLane.spo2.rawValue].map { [$0.highText, $0.lowText] } == ["98", "95"])
        #expect(model.laneScales[GooseTrendMetric.strain.rawValue].map { [$0.highText, $0.lowText] } == ["15.0", "9.0"])
        #expect(model.laneScales["exposure"] == nil)
    }

    @Test func theScaleGutterFitsTheWidestSleepHigh() throws {
        // Highs of 10.5 h (630 min) and 12.25 h (735 min): both must fit the column, measured in the scale face.
        for minutes: Float in [630, 735] {
            let scale = try #require(lane(.sleep, [420, minutes, .nan, 390]).scale)
            #expect(scale.highText.hasPrefix(minutes == 630 ? "10.5" : "12."))
            let gutter = CompositeLabelLayout.gutterWidth([scale])
            let room = gutter - CompositeLabelLayout.gap
            #expect(gutter >= CompositeLabelLayout.minimumGutter)
            #expect(CompositeLabelLayout.scaleTextWidth(scale.highText) > 0)
            // Measured as SwiftUI draws it (the overlay's scale face), not by the measure the column was sized with: if
            // that measure drifts from the drawn face (a font that fails to resolve, a lost weight or tabular figures),
            // the label overflows its column and this fails.
            #expect(try drawnScaleWidth(scale.highText) <= room, "\(scale.highText)")
            #expect(try drawnScaleWidth(scale.lowText) <= room, "\(scale.lowText)")
        }
        // The widest label of any lane sets the column; a short one never narrows it, and it never goes under 40 pt.
        let narrow = try #require(lane(.hrv, [40, 60]).scale)
        let wide = try #require(lane(.sleep, [420, 735]).scale)
        #expect(CompositeLabelLayout.gutterWidth([narrow, wide]) == CompositeLabelLayout.gutterWidth([wide]))
        #expect(CompositeLabelLayout.gutterWidth([narrow], measure: { _ in 12 }) == 40)
        #expect(CompositeLabelLayout.gutterWidth([], measure: { _ in 12 }) == 40)
        // Sized from the measure, plus the inner gap: a 47.2 pt label needs a 52 pt column.
        #expect(CompositeLabelLayout.gutterWidth([wide], measure: { $0 == wide.highText ? 47.2 : 10 }) == 52)
    }

    /// The width SwiftUI lays `text` out at in the face the overlay draws scale labels in, rounded up to the point.
    private func drawnScaleWidth(_ text: String) throws -> CGFloat {
        let face = CompositeLabelLayout.face(CompositeLabelLayout.scaleRole)
        let renderer = ImageRenderer(content: Text(text).font(face).fixedSize())
        renderer.scale = 1
        return CGFloat(try #require(renderer.cgImage).width)
    }

    @Test func scaleLabelsStayInsideTheirLanesAndNeverTouch() throws {
        let model = try makeModel(fixture("01_twelve_simultaneous_multi_route"), days: 21)
        let spec = model.spec(hidden: [])
        let lanes = CartesianGeometry.resolve(spec)
        let plot = CGSize(width: 320, height: ExposurePhysiologyCard.plotHeight(model, hidden: []))
        let marks = CompositeLabelLayout.scaleMarks(spec, lanes, plot: plot, scales: model.laneScales)
        // Six physiology lanes, none flat: a high and a low each. The exposure lane has no scale column.
        #expect(marks.count == 12)
        let (frames, _) = CartesianGeometry.frames(spec, lanes, size: plot)
        let laneFrames = zip(spec.lanes, frames.lanes).compactMap { lane, frame in model.laneScales[lane.id] == nil ? nil : frame }
        #expect(laneFrames.count == 6)
        let half = CompositeLabelLayout.lineHeight / 2
        for (index, frame) in laneFrames.enumerated() {
            let high = marks[index * 2], low = marks[index * 2 + 1]
            #expect(high.y - half >= frame.minY && low.y + half <= frame.maxY)
            #expect(low.y - high.y >= CompositeLabelLayout.lineHeight)
        }
        for (a, b) in zip(marks, marks.dropFirst()) { #expect(b.y - a.y >= CompositeLabelLayout.lineHeight) }
    }

    // MARK: - Exposure lane: daily bars, three names

    @Test func exposureIsDailyLinesWithTroughToPeakEnvelopeAndThreeLargestNamed() throws {
        let model = try makeModel(fixture("01_twelve_simultaneous_multi_route"), days: 21)
        let spec = model.spec(hidden: [])
        let lane = try #require(spec.lanes.first { $0.id == ExposurePhysiologyModel.exposureLaneId })
        #expect(lane.plot.mode == .line)
        #expect(lane.style == .pkEnvelope)
        #expect(lane.plot.lanes.map(\.tint) == model.exposure.map(\.role))
        for series in lane.plot.lanes { #expect(series.samples.count == model.count) }

        func total(_ id: String) -> Double { model.series(id)?.percent.compactMap { $0 }.reduce(0, +) ?? 0 }
        let leaders = model.exposureLeaders(hidden: [])
        #expect(leaders.count == 3)
        let totals = leaders.map { total($0.compoundId) }
        #expect(totals == totals.sorted(by: >))
        for series in model.exposure where !leaders.contains(where: { $0.compoundId == series.compoundId }) {
            #expect(total(series.compoundId) <= totals.last ?? 0, "\(series.compoundId)")
        }
        for leader in leaders {
            let series = try #require(model.series(leader.compoundId))
            #expect(leader.tint == series.role)
            #expect(leader.name == TrendsCompoundColors.name(leader.compoundId))
            // Named over the day of its window peak.
            let day = try #require(model.index(forCursor: leader.peakMs))
            #expect(series.percent[day] == series.percent.compactMap { $0 }.max())
        }
        // Hiding the largest drops its name and moves the next two up.
        let next = model.exposureLeaders(hidden: [leaders[0].compoundId])
        #expect(!next.contains { $0.compoundId == leaders[0].compoundId })
        #expect(next.prefix(2).map(\.compoundId) == leaders.dropFirst().map(\.compoundId))

        // All three named on the exposure lane at phone plot widths, inside it, never one name over another, and never
        // over a bar (days 0 to 11 of the lane are empty, so room exists even though every leader peaks on day 19-20).
        for width in [402.0, 375.0] {
            let marks = try expectNamesClearOfData(model, spec: spec, leaders: leaders, plotWidth: width)
            #expect(marks.map(\.leader) == leaders, "\(width) pt")
        }
    }

    @Test func namesNeverSitOnAGapHatchOrAShiftLine() throws {
        // Fixture 02's 90 days and its strap-off days, with fixture 01's 90-day exposure (the same end day). Core has no
        // exposure value on a strap-off day, so the exposure lane hatches those days. A shift marker stands on each day
        // a leader peaks, where its name would otherwise go.
        var golden = try fixture("02_sparse_90d_gaps_missing_spo2")
        let hrv = try #require(golden.trends.series.first { $0.metric == .hrv && $0.days == 90 })
        let off = Set(hrv.values.values.indices.filter { !hrv.values.values[$0].isFinite })
        try #require(!off.isEmpty)
        golden.trends.overlays = try fixture("01_twelve_simultaneous_multi_route").trends.overlays
            .filter { $0.days == 90 }
            .map { overlay in
                var copy = overlay
                copy.pkMeanCanonical = Float32Samples(overlay.pkMeanCanonical.values.enumerated().map {
                    off.contains($0.offset) ? Float.nan : $0.element
                })
                return copy
            }
        let plain = makeModel(golden, days: 90)
        let peakDays = Set(plain.exposureLeaders(hidden: []).compactMap { plain.index(forCursor: $0.peakMs) }).sorted()
        let history = TrendsHistory(golden: golden)
        let model = ExposurePhysiologyModel(
            trends: golden.trends, days: 90, compounds: history.compounds, roles: history.roles,
            calibrated: history.calibration.isCalibrated,
            shifts: peakDays.enumerated().map { TrendsCanvasMarker(lane: .hrv, dayIndex: $0.element,
                                                                   deltaLabel: $0.offset == 0 ? "+4 ms" : nil) })
        let spec = model.spec(hidden: [])
        let leaders = model.exposureLeaders(hidden: [])
        #expect(leaders.count == 3)
        #expect(!peakDays.isEmpty && spec.markers.count == peakDays.count)
        let lanes = CartesianGeometry.resolve(spec)
        let index = try #require(spec.lanes.firstIndex { $0.id == ExposurePhysiologyModel.exposureLaneId })

        func touches(_ a: CGRect, _ b: CGRect) -> Bool {
            let overlap = a.intersection(b)
            return !overlap.isNull && overlap.width * overlap.height > 0
        }
        for width in [402.0, 375.0, 320.0] {
            let plot = CGSize(width: width, height: ExposurePhysiologyCard.plotHeight(model, hidden: []))
            let marks = CompositeLabelLayout.nameMarks(spec, lanes, plot: plot, leaders: leaders,
                                                               width: { CGFloat($0.count) * 6.5 })
            #expect(!marks.isEmpty, "\(width) pt: a name still finds room")
            let (frames, projections) = CartesianGeometry.frames(spec, lanes, size: plot)
            let projection = try #require(projections[index])
            let whole = try #require(frames.plot)
            // The hatch as the plot draws it: every gap, and every missing run of every series, across the value rect.
            let trace = lanes[index].trace
            let hatches = (trace.gaps + trace.lanes.flatMap { GooseCartesianPlotLayout.missingSpans($0) }).map { gap in
                CGRect(x: projection.x(gap.lowerBound), y: projection.rect.minY,
                       width: projection.x(gap.upperBound) - projection.x(gap.lowerBound), height: projection.rect.height)
            }
            // Each marker line, 1 pt wide on the pixel grid, from the top of the plot to its foot.
            let lines = spec.markers.map { marker in
                CGRect(x: whole.minX + CGFloat(plotFraction(marker.epochMs, domain: spec.domain)) * whole.width - 1,
                       y: whole.minY, width: 2, height: whole.height)
            }
            #expect(!hatches.isEmpty && lines.count == peakDays.count)
            for mark in marks {
                for hatch in hatches { #expect(!touches(mark.rect, hatch), "\(width) pt: \(mark.leader.name) on a hatch") }
                for line in lines { #expect(!touches(mark.rect, line), "\(width) pt: \(mark.leader.name) on a shift line") }
            }
        }
        // And still never over a bar or another name.
        for width in [402.0, 375.0] { try expectNamesClearOfData(model, spec: spec, leaders: leaders, plotWidth: width) }
    }

    @Test func theNearestFreeSpanIsTakenAndABlockedLaneDropsTheName() {
        // Free at the ideal: centred on it.
        #expect(CompositeLabelLayout.nearestFree(width: 20, to: 50, within: 0...100, blocked: []) == 40...60)
        // Clamped inside the lane at an edge.
        #expect(CompositeLabelLayout.nearestFree(width: 20, to: 99, within: 0...100, blocked: []) == 80...100)
        // The ideal is blocked: the nearest gap wide enough, flush against the block.
        #expect(CompositeLabelLayout.nearestFree(width: 20, to: 90, within: 0...100, blocked: [70...100])
                == 50...70)
        // A gap too narrow (45...55) is skipped for a wide-enough one further away, flush against its block.
        #expect(CompositeLabelLayout.nearestFree(width: 20, to: 50, within: 0...100,
                                                         blocked: [25...45, 55...100]) == 5...25)
        // Nowhere wide enough: no span, so the name is left to the legend.
        #expect(CompositeLabelLayout.nearestFree(width: 20, to: 50, within: 0...100,
                                                         blocked: [0...30, 40...70, 80...100]) == nil)
    }

    @Test func namesStepAsideWhileThePlotIsScrubbed() throws {
        let model = try makeModel(fixture("01_twelve_simultaneous_multi_route"), days: 21)
        let leaders = model.exposureLeaders(hidden: [])
        #expect(CompositeLabelLayout.shownLeaders(leaders, scrubAt: nil) == leaders)
        #expect(CompositeLabelLayout.shownLeaders(leaders, scrubAt: model.ms(model.count - 1)).isEmpty)
    }

    /// Places the names at a plot width and checks them against the bars, built here from the samples as the engine
    /// draws them (centred on the day, 72 % of a day slot wide, from the stack top to the lane floor): no name
    /// rectangle intersects a bar rectangle or another name. Widths are a generous 6.5 pt a character (the caption
    /// role measures about 6 pt), plus the pill inset.
    @discardableResult
    private func expectNamesClearOfData(_ model: ExposurePhysiologyModel, spec: CompositePlotSpec,
                                        leaders: [ExposurePhysiologyModel.ExposureLeader],
                                        plotWidth: CGFloat) throws -> [CompositeLabelLayout.NameMark] {
        let lanes = CartesianGeometry.resolve(spec)
        let plot = CGSize(width: plotWidth, height: ExposurePhysiologyCard.plotHeight(model, hidden: []))
        let marks = CompositeLabelLayout.nameMarks(spec, lanes, plot: plot, leaders: leaders,
                                                           width: { CGFloat($0.count) * 6.5 })
        // Largest first, in rank order; the largest always finds room in the caption strip.
        #expect(marks.first?.leader == leaders.first)
        #expect(leaders.filter { leader in marks.contains { $0.leader == leader } } == marks.map(\.leader))
        let (frames, projections) = CartesianGeometry.frames(spec, lanes, size: plot)
        let index = try #require(spec.lanes.firstIndex { $0.id == ExposurePhysiologyModel.exposureLaneId })
        let frame = try #require(frames.lanes[index])
        let projection = try #require(projections[index])
        let exposurePlot = spec.lanes[index].plot
        var tops: [Int64: Double] = [:]
        for series in exposurePlot.lanes {
            for sample in series.samples {
                guard let value = sample.value, value.isFinite, value > 0 else { continue }
                if exposurePlot.mode == .stackedBars {
                    tops[sample.utcMs, default: 0] += value
                } else {
                    tops[sample.utcMs] = max(tops[sample.utcMs] ?? 0, value)
                }
            }
            if exposurePlot.mode != .stackedBars, let points = series.envelope?.points {
                for point in points where exposurePlot.domain.contains(point.epochMs) {
                    guard point.high.isFinite, point.high > 0 else { continue }
                    tops[point.epochMs] = max(tops[point.epochMs] ?? 0, point.high)
                }
            }
        }
        let slotWidth = projection.rect.width / CGFloat(model.count) * 0.72
        let barRects = tops.map { utc, total in
            let topY = max(projection.rect.minY, projection.y(total))
            return CGRect(x: projection.x(utc) - slotWidth / 2, y: topY, width: slotWidth,
                          height: projection.rect.maxY - topY)
        }
        func touches(_ a: CGRect, _ b: CGRect) -> Bool {
            let overlap = a.intersection(b)
            return !overlap.isNull && overlap.width * overlap.height > 0
        }
        for mark in marks {
            #expect(frame.contains(mark.rect))
            for bar in barRects { #expect(!touches(mark.rect, bar), "\(mark.leader.name) covers the bar at \(bar)") }
        }
        for (i, a) in marks.enumerated() {
            for b in marks.dropFirst(i + 1) { #expect(!touches(a.rect, b.rect)) }
        }
        return marks
    }

    @Test func aCompoundWithNoExposureInTheWindowIsNeverNamed() throws {
        var golden = try fixture("01_twelve_simultaneous_multi_route")
        let windowed = golden.trends.overlays.indices.filter { golden.trends.overlays[$0].days == 21 }
        try #require(windowed.count >= 3)
        // One compound on board at zero every day, one with no Core value on any day: both still drawn, neither named.
        let zero = windowed[0], missing = windowed[1]
        let days = golden.trends.overlays[zero].pkMeanCanonical.values.count
        golden.trends.overlays[zero].pkMeanCanonical = Float32Samples([Float](repeating: 0, count: days))
        golden.trends.overlays[missing].pkMeanCanonical =
            Float32Samples([Float](repeating: .nan, count: golden.trends.overlays[missing].pkMeanCanonical.values.count))
        let silent: Set = [TrendsCompoundColors.key(golden.trends.overlays[zero].compoundId),
                           TrendsCompoundColors.key(golden.trends.overlays[missing].compoundId)]
        let model = makeModel(golden, days: 21)
        #expect(silent.count == 2)
        #expect(silent.allSatisfy { model.series($0) != nil })
        // With no cap at all, every other compound is named and these two never are.
        let named = Set(model.exposureLeaders(hidden: [], limit: model.exposure.count).map(\.compoundId))
        #expect(named.isDisjoint(with: silent))
        #expect(named.count == model.exposure.count - 2)
        // Hiding every compound names none.
        #expect(model.exposureLeaders(hidden: Set(model.exposure.map(\.compoundId))).isEmpty)
    }

    // MARK: - Change-point cache

    @Test func sameSeriesUnderANewBundleDoesNotRerunTheDetector() throws {
        let golden = try fixture("01_twelve_simultaneous_multi_route")
        let day = try #require(PkLocalDate(iso: golden.trends.endDayIso))
        var runs = 0
        let cache = TrendsFindingsCache(detect: { series in
            runs += 1
            return GooseRegimeReading.findings(series)
        })
        // Two bundles built apart, as a strap commit rebuilds one (and bumps the serial) with no daily value changed.
        let first = cache.resolve(bundle: GooseSnapshotBundle(golden: golden), selectedDay: day, days: 21)
        let second = cache.resolve(bundle: GooseSnapshotBundle(golden: golden), selectedDay: day, days: 21)
        #expect(runs == 1)
        #expect(first == second)

        // The window is an input: 90 days scans other series.
        _ = cache.resolve(bundle: GooseSnapshotBundle(golden: golden), selectedDay: day, days: 90)
        #expect(runs == 2)

        // A changed daily value is an input: the detector runs again.
        var edited = golden
        edited.trends.series = golden.trends.series.map { series in
            guard series.days == 90, series.metric == .recovery else { return series }
            var copy = series
            var values = series.values.values
            values[values.count - 1] += 7
            copy.values = Float32Samples(values)
            return copy
        }
        _ = cache.resolve(bundle: GooseSnapshotBundle(golden: edited), selectedDay: day, days: 90)
        #expect(runs == 3)

        // No bundle reads no findings and runs nothing.
        #expect(cache.resolve(bundle: nil, selectedDay: day, days: 90).isEmpty)
        #expect(runs == 3)
    }
}
