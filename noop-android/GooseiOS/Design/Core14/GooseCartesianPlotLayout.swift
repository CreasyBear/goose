import GooseAppState
import SwiftUI

/// Pure Cartesian `(x, y)` projection of one lane: time to x, value to y. No trigonometry, no drawing.
struct CartesianProjection: Equatable {
    let domain: ClosedRange<Int64>
    let rect: CGRect
    let yBounds: ClosedRange<Double>

    func x(_ utc: Int64) -> CGFloat { rect.minX + plotFraction(utc, domain: domain) * rect.width }

    func y(_ value: Double) -> CGFloat {
        let span = max(1e-12, yBounds.upperBound - yBounds.lowerBound)
        return rect.maxY - (value - yBounds.lowerBound) / span * rect.height
    }

    /// The instant under a horizontal position, clamped into the domain.
    func utc(atX x: CGFloat) -> Int64? {
        guard x.isFinite, rect.width > 0 else { return nil }
        return plotInstant((x - rect.minX) / rect.width, domain: domain)
    }
}

/// Multi-lane vertical stack: an `18 pt` pill rail on top, synchronized lanes, one tick ruler at the bottom.
enum GooseCartesianPlotLayout {
    static let pillRail: CGFloat = 18
    static let rulerInset: CGFloat = 30
    static let laneGap: CGFloat = 6

    struct Slot: Equatable {
        let weight: CGFloat
        let hasData: Bool
    }

    struct Frames: Equatable {
        let rail: CGRect?
        let lanes: [CGRect?]
        let ruler: CGRect?
        /// The span every needle and gridline crosses: the first visible lane's top to the last one's bottom.
        var plot: CGRect? {
            let visible = lanes.compactMap { $0 }
            guard let first = visible.first, let last = visible.last else { return nil }
            return CGRect(x: first.minX, y: first.minY, width: first.width, height: last.maxY - first.minY)
        }
    }

    /// Lanes without data collapse to `nil` and give their height to the rest; weights split what remains.
    static func frames(size: CGSize, slots: [Slot], rail: Bool, ruler: Bool) -> Frames {
        guard size.width.isFinite, size.height.isFinite, size.width > 0, size.height > 0 else {
            return Frames(rail: nil, lanes: slots.map { _ in nil }, ruler: nil)
        }
        let top = rail ? pillRail : 0
        let bottom = ruler ? min(rulerInset, max(0, size.height - top) / 2) : 0
        let visible = slots.filter(\.hasData)
        let gaps = laneGap * CGFloat(max(0, visible.count - 1))
        let available = max(0, size.height - top - bottom - gaps)
        let total = visible.reduce(0) { $0 + max(0.01, $1.weight) }
        var y = top
        let lanes: [CGRect?] = slots.map { slot in
            guard slot.hasData, total > 0 else { return nil }
            let height = available * max(0.01, slot.weight) / total
            defer { y += height + laneGap }
            return CGRect(x: 0, y: y, width: size.width, height: height)
        }
        return Frames(rail: rail ? CGRect(x: 0, y: 0, width: size.width, height: pillRail) : nil, lanes: lanes,
                      ruler: ruler ? CGRect(x: 0, y: size.height - bottom, width: size.width, height: bottom) : nil)
    }

    /// The caption strip reserved above a captioned lane's data, so no curve ever strikes its name and unit.
    static let captionStrip: CGFloat = 16
    /// A lane shorter than this draws no caption (and reserves no strip).
    static let captionMinLane: CGFloat = 24

    static func isCaptioned(_ lane: CGRect, title: String?) -> Bool {
        title?.isEmpty == false && lane.height >= captionMinLane
    }

    /// The caption strip of a lane: its top `captionStrip` points (never more than 40 % of a short lane).
    static func captionRect(_ lane: CGRect) -> CGRect {
        CGRect(x: lane.minX, y: lane.minY, width: lane.width, height: min(captionStrip, lane.height * 0.4))
    }

    /// The value rect inside a lane, below its caption strip when captioned: lines breathe at the top, blocks and
    /// bars use the full height.
    static func valueRect(_ lane: CGRect, mode: PlotSpec.Mode, captioned: Bool = false) -> CGRect {
        let strip = captioned ? captionRect(lane).height : 0
        let body = CGRect(x: lane.minX, y: lane.minY + strip, width: lane.width, height: max(0, lane.height - strip))
        let top = (mode == .line || mode == .scatter) ? max(captioned ? 3 : 5, body.height * 0.1) : 2
        return CGRect(x: body.minX, y: body.minY + top, width: body.width, height: max(0, body.height - top - 2))
    }

    /// Index runs of consecutive finite samples. A `nil` (or non-finite) sample always splits the run, and so does a
    /// step longer than `maxStepMs`: a missing day is a break, never an interpolated line.
    static func gapSplitRanges(_ samples: [PlotSpec.Sample], maxStepMs: Int64? = nil) -> [Range<Int>] {
        var runs: [Range<Int>] = []
        var start: Int?
        for (index, sample) in samples.enumerated() {
            let finite = sample.value?.isFinite == true
            if let open = start, !finite || (index > open && maxStepMs.map {
                Double(sample.utcMs) - Double(samples[index - 1].utcMs) > Double($0)
            } == true) {
                runs.append(open..<index)
                start = finite ? index : nil
            } else if start == nil, finite {
                start = index
            }
        }
        if let open = start { runs.append(open..<samples.count) }
        return runs
    }

    /// The honest holes of a lane: from the last finite sample before each missing run to the first one after it.
    static func missingSpans(_ samples: [PlotSpec.Sample], maxStepMs: Int64? = nil) -> [ClosedRange<Int64>] {
        let runs = gapSplitRanges(samples, maxStepMs: maxStepMs)
        return zip(runs, runs.dropFirst()).compactMap { left, right in
            let from = samples[left.upperBound - 1].utcMs, to = samples[right.lowerBound].utcMs
            return from < to ? from...to : nil
        }
    }
}

extension CorePlotTrace {
    /// Value bounds over every visible, on-wrist value, quartile band, envelope and bar stack.
    func yBounds(for model: PlotSpec) -> ClosedRange<Double>? {
        let bars = model.mode == .stackedBars || model.mode == .distribution
        var low = Double.infinity, high = -Double.infinity
        var positive: [Int64: Double] = [:], negative: [Int64: Double] = [:]
        for lane in lanes {
            for sample in lane {
                guard let value = sample.value, value.isFinite, !isOffWrist(sample.utcMs) else { continue }
                low = min(low, value)
                high = max(high, value)
                if model.mode == .stackedBars, model.domain.contains(sample.utcMs) {
                    positive[sample.utcMs, default: 0] += max(0, value)
                    negative[sample.utcMs, default: 0] += min(0, value)
                }
            }
        }
        for point in bands.flatMap(\.segments).flatMap(\.points) {
            low = min(low, point.low)
            high = max(high, point.high)
        }
        for spec in model.lanes {
            for sample in spec.rawSamples ?? [] where model.domain.contains(sample.utcMs) {
                guard let value = sample.value, value.isFinite, !isOffWrist(sample.utcMs) else { continue }
                low = min(low, value)
                high = max(high, value)
            }
            for point in spec.envelope?.points ?? [] where model.domain.contains(point.epochMs) {
                guard point.low.isFinite, point.high.isFinite else { continue }
                low = min(low, min(point.low, point.high))
                high = max(high, max(point.low, point.high))
            }
        }
        if let quartiles = model.quartiles, quartiles.lowerBound.isFinite, quartiles.upperBound.isFinite {
            low = min(low, quartiles.lowerBound)
            high = max(high, quartiles.upperBound)
        }
        if bars {
            low = min(low, negative.values.min() ?? 0)
            high = max(high, positive.values.max() ?? 0)
        }
        guard low.isFinite, high.isFinite, (high - low).isFinite else { return nil }
        if high == low {
            let pad = max(1, abs(high) * 0.02)
            (low, high) = (low - pad, high + pad)
        }
        return low...high
    }

    /// Clips an envelope to the domain and splits it at every gap, interpolating only along a real edge.
    static func prepareBand(_ band: PlotSpec.EnvelopeBand, domain: ClosedRange<Int64>,
                            gaps: [ClosedRange<Int64>]) -> PreparedBand {
        let alpha = band.alpha.isFinite ? min(1, max(0, band.alpha)) : 0.16
        guard domain.lowerBound < domain.upperBound, alpha > 0, !band.points.isEmpty else {
            return PreparedBand(segments: [], signal: band.signal, compoundSlot: band.compoundSlot, alpha: alpha)
        }
        var runs: [[PlotSpec.BandPoint]] = [[]]
        for point in band.points.sorted(by: { $0.epochMs < $1.epochMs }) {
            if point.low.isFinite && point.high.isFinite {
                runs[runs.count - 1].append(.init(epochMs: point.epochMs, low: min(point.low, point.high),
                                                  high: max(point.low, point.high)))
            } else if !(runs.last?.isEmpty ?? true) {
                runs.append([])
            }
        }
        func isGap(_ utc: Int64) -> Bool {
            let index = gaps.partitionIndex { $0.upperBound > utc }
            return index < gaps.count && gaps[index].lowerBound < utc
        }
        func lerp(_ a: PlotSpec.BandPoint, _ b: PlotSpec.BandPoint, _ at: Int64) -> PlotSpec.BandPoint {
            let span = Double(b.epochMs) - Double(a.epochMs)
            guard span > 0 else { return a }
            let t = min(1, max(0, (Double(at) - Double(a.epochMs)) / span))
            return .init(epochMs: at, low: a.low + (b.low - a.low) * t, high: a.high + (b.high - a.high) * t)
        }
        var segments: [BandSegment] = []
        for run in runs where !run.isEmpty {
            if run.count == 1 {
                if domain.contains(run[0].epochMs) && !isGap(run[0].epochMs) { segments.append(.init(points: run)) }
                continue
            }
            var current: [PlotSpec.BandPoint] = []
            func flush() {
                if !current.isEmpty { segments.append(.init(points: current)) }
                current.removeAll(keepingCapacity: true)
            }
            func edge(_ start: PlotSpec.BandPoint, _ end: PlotSpec.BandPoint) {
                if current.last?.epochMs != start.epochMs { current.append(start) } else { current[current.count - 1] = start }
                if end.epochMs != start.epochMs { current.append(end) }
            }
            for (a, b) in zip(run, run.dropFirst()) {
                if b.epochMs < domain.lowerBound || a.epochMs > domain.upperBound { continue }
                let from = a.epochMs < domain.lowerBound ? lerp(a, b, domain.lowerBound) : a
                let to = b.epochMs > domain.upperBound ? lerp(a, b, domain.upperBound) : b
                if to.epochMs < from.epochMs { continue }
                if from.epochMs == to.epochMs {
                    if !isGap(from.epochMs) && current.isEmpty { current.append(from) }
                    continue
                }
                var cursor = from.epochMs
                var index = gaps.partitionIndex { $0.upperBound > cursor }
                while index < gaps.count && gaps[index].lowerBound < to.epochMs {
                    let gap = gaps[index]
                    if gap.lowerBound > cursor {
                        edge(cursor == from.epochMs ? from : lerp(from, to, cursor), lerp(from, to, gap.lowerBound))
                    }
                    flush()
                    cursor = max(cursor, gap.upperBound)
                    index += 1
                }
                if cursor < to.epochMs { edge(cursor == from.epochMs ? from : lerp(from, to, cursor), to) }
            }
            flush()
        }
        return PreparedBand(segments: segments, signal: band.signal, compoundSlot: band.compoundSlot, alpha: alpha)
    }
}
