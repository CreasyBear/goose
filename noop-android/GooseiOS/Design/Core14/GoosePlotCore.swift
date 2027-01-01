import GooseAppState
import SwiftUI

/// Coordinate-free plot preparation shared by `GoosePolarDial` and `GooseCartesianPlot`.
///
/// Nothing here knows about angles, radii, axes or pixels: it sorts and clips samples to the domain, merges the gaps
/// (spec gaps plus off-wrist spans) and answers connectivity questions. Polar math lives in `GoosePolarDial.swift`,
/// Cartesian projection in `GooseCartesianPlotLayout.swift`. Neither computes PK or baselines: every value arrives
/// pre-computed from Swift Core.
struct CorePlotTrace {
    struct BandSegment: Equatable {
        let points: [PlotSpec.BandPoint]
    }

    struct PreparedBand: Equatable {
        let segments: [BandSegment]
        let signal: GooseColorRole
        var compoundSlot: Int? = nil
        let alpha: Double
    }

    let lanes: [[PlotSpec.Sample]]
    let gaps: [ClosedRange<Int64>]
    let bands: [PreparedBand]

    init(_ model: PlotSpec) {
        var gaps = model.gaps.filter { Double($0.upperBound) - Double($0.lowerBound) > 2_500 }
        lanes = model.lanes.map { lane in
            let points = lane.samples.sorted { $0.utcMs < $1.utcMs }
            let start = points.partitionIndex { $0.utcMs >= model.domain.lowerBound }
            let end = points.partitionIndex { $0.utcMs > model.domain.upperBound }
            let visible = Array(points[max(0, start - 1)..<min(points.count, end + 1)])
            if let threshold = lane.offWristThresholdMs {
                for (from, to) in zip(visible, visible.dropFirst())
                where Double(to.utcMs) - Double(from.utcMs) > Double(max(2_500, threshold)) {
                    gaps.append(from.utcMs...to.utcMs)
                }
            }
            return visible
        }
        let merged = Self.merge(gaps)
        self.gaps = merged
        self.bands = model.envelopeBands.map { Self.prepareBand($0, domain: model.domain, gaps: merged) }
    }

    static func merge(_ gaps: [ClosedRange<Int64>]) -> [ClosedRange<Int64>] {
        var merged: [ClosedRange<Int64>] = []
        for gap in gaps.sorted(by: { $0.lowerBound < $1.lowerBound }) {
            if let last = merged.last, last.upperBound >= gap.lowerBound {
                merged[merged.count - 1] = last.lowerBound...max(last.upperBound, gap.upperBound)
            } else {
                merged.append(gap)
            }
        }
        return merged
    }

    func gapIndex(after utc: Int64) -> Int {
        gaps.partitionIndex { $0.upperBound > utc }
    }

    func isOffWrist(_ utc: Int64) -> Bool {
        let index = gapIndex(after: utc)
        return index < gaps.count && gaps[index].lowerBound < utc
    }

    func canConnect(_ from: PlotSpec.Sample, _ to: PlotSpec.Sample) -> Bool {
        guard from.source == to.source, from.unit == to.unit else { return false }
        let index = gapIndex(after: from.utcMs)
        return index == gaps.count || gaps[index].lowerBound >= to.utcMs
    }

    /// The sample a scrub at `utc` reads: an exact hit, else the nearer neighbour of a connected pair. Never a value
    /// invented across a gap, an off-wrist span or a missing sample.
    func reticle(in lane: [PlotSpec.Sample], at utc: Int64,
                 domain: ClosedRange<Int64>) -> PlotSpec.Sample? {
        guard domain.contains(utc), !isOffWrist(utc) else { return nil }
        let index = lane.partitionIndex { $0.utcMs >= utc }
        if index < lane.count, lane[index].utcMs == utc {
            return lane[index].value?.isFinite == true ? lane[index] : nil
        }
        guard index > 0, index < lane.count else { return nil }
        let before = lane[index - 1]
        let after = lane[index]
        guard before.value?.isFinite == true, after.value?.isFinite == true,
              canConnect(before, after) else { return nil }
        let nearest = Double(utc) - Double(before.utcMs) <= Double(after.utcMs) - Double(utc) ? before : after
        return domain.contains(nearest.utcMs) ? nearest : nil
    }

    /// How a plot prints one of its values in the scrub readout. The plot's own: nought to two fraction digits, which
    /// is right for a heart rate, a millisecond, a percentage and every other lane that arrives here.
    ///
    /// It is wrong for a level in a compound's own unit — a 0.016 g/dL blood alcohol prints `0.02`, which is the
    /// wrong number, and a smaller one prints `0`, which is a measurement hidden. A lane that carries such a level
    /// passes its own formatter (`CompositePlotSpec.Lane.valueFormat`, which the Doses chart sets to
    /// `GooseFormat.level`); every other lane passes none and is formatted exactly as it was.
    ///
    /// Its digits are POSIX whatever the device's language, as every level's are (`GooseFormat.level`) and as Android's
    /// are (`Locale.US`): a German iPhone printed `62,46 %` beside `0.016` in one reading.
    static let defaultValueFormat: @Sendable (Double) -> String = {
        $0.formatted(.number.precision(.fractionLength(0...2)).locale(Locale(identifier: "en_US_POSIX")))
    }

    /// The value and unit a scrub at `utc` reads from `lane`. `.nearerSample` is `reticle`'s sample, the default every
    /// plot has always read. `.linear` reads the same connected pair `reticle` would choose from, under the same guards
    /// (inside the domain, not off wrist, both finite and connected), and returns the value linear between them; an
    /// exact hit is the sample itself.
    func value(in lane: [PlotSpec.Sample], at utc: Int64, domain: ClosedRange<Int64>,
               reading: CompositePlotSpec.Lane.ScrubReading) -> (value: Double, unit: String)? {
        switch reading {
        case .nearerSample:
            guard let point = reticle(in: lane, at: utc, domain: domain), let value = point.value else { return nil }
            return (value, point.unit)
        case .linear:
            guard domain.contains(utc), !isOffWrist(utc) else { return nil }
            let index = lane.partitionIndex { $0.utcMs >= utc }
            if index < lane.count, lane[index].utcMs == utc {
                guard let value = lane[index].value, value.isFinite else { return nil }
                return (value, lane[index].unit)
            }
            guard index > 0, index < lane.count else { return nil }
            let before = lane[index - 1], after = lane[index]
            guard let a = before.value, let b = after.value, a.isFinite, b.isFinite, canConnect(before, after),
                  after.utcMs > before.utcMs else { return nil }
            let f = (Double(utc) - Double(before.utcMs)) / (Double(after.utcMs) - Double(before.utcMs))
            return (a + (b - a) * f, before.unit)
        }
    }

    /// Spoken/visible readout of every lane at `cursor`: `"62 %, 48 bpm"`, `"Off wrist"`, or empty.
    /// With `omitsZero`, a value that prints as zero (`0`, `0.0`) is left out, as a chart of levels lists only what is
    /// on board (`CompositePlotSpec.omitsZeroReadings`). `space` joins a number to its unit (a no-break space where the
    /// plot keeps its clauses whole, `CompositePlotSpec.keepsClausesWhole`).
    func readout(at cursor: Int64?, domain: ClosedRange<Int64>,
                 format: (@Sendable (Double) -> String)? = nil,
                 reading: CompositePlotSpec.Lane.ScrubReading = .nearerSample,
                 separator: String = ", ", omitsZero: Bool = false, space: String = " ") -> String {
        guard let cursor else { return "" }
        if isOffWrist(cursor) { return String(localized: "Off wrist") }
        let number = format ?? Self.defaultValueFormat
        return lanes.compactMap { lane -> String? in
            guard let point = value(in: lane, at: cursor, domain: domain, reading: reading) else { return nil }
            let text = number(point.value)
            if omitsZero, !text.isEmpty, text.allSatisfy({ $0 == "0" || $0 == "." || $0 == "," }) { return nil }
            return point.unit.isEmpty ? text : "\(text)\(space)\(point.unit)"
        }.joined(separator: separator)
    }
}

extension Array {
    /// First index whose element satisfies a monotone `predicate` (binary search).
    func partitionIndex(where predicate: (Element) -> Bool) -> Int {
        var lower = startIndex
        var upper = endIndex
        while lower < upper {
            let middle = lower + (upper - lower) / 2
            if predicate(self[middle]) { upper = middle } else { lower = middle + 1 }
        }
        return lower
    }
}

/// Small LRU so a parent body re-evaluation never re-sorts thousands of samples.
@MainActor
enum CorePlotTraceCache {
    struct Key: Equatable {
        let mode: PlotSpec.Mode
        let domain: ClosedRange<Int64>
        let lanes: [PlotSpec.Lane]
        let quartiles: ClosedRange<Double>?
        let gaps: [ClosedRange<Int64>]
        let envelopeBands: [PlotSpec.EnvelopeBand]

        init(_ model: PlotSpec) {
            mode = model.mode
            domain = model.domain
            lanes = model.lanes
            quartiles = model.quartiles
            gaps = model.gaps
            envelopeBands = model.envelopeBands
        }
    }

    struct Entry {
        let key: Key
        let trace: CorePlotTrace
        let yBounds: ClosedRange<Double>?
    }

    private static var entries: [Entry] = []

    static func resolve(_ model: PlotSpec) -> (trace: CorePlotTrace, yBounds: ClosedRange<Double>?) {
        let key = Key(model)
        if let hit = entries.first(where: { $0.key == key }) { return (hit.trace, hit.yBounds) }
        let prepared = CorePlotTrace(model)
        let bounds = prepared.yBounds(for: model)
        if entries.count >= 24 { entries.removeFirst() }
        entries.append(Entry(key: key, trace: prepared, yBounds: bounds))
        return (prepared, bounds)
    }
}

/// Linear position of `utc` inside `domain`, `0...1` for in-domain instants. Overflow-safe for any `Int64` span.
func plotFraction(_ utc: Int64, domain: ClosedRange<Int64>) -> Double {
    let span = TimeInterval(domain.upperBound) - TimeInterval(domain.lowerBound)
    guard span.isFinite, span > 0 else { return 0 }
    return (TimeInterval(utc) - TimeInterval(domain.lowerBound)) / span
}

/// The inverse of `plotFraction`, clamped into the domain.
func plotInstant(_ fraction: Double, domain: ClosedRange<Int64>) -> Int64? {
    guard fraction.isFinite else { return nil }
    let lower = Decimal(domain.lowerBound)
    let upper = Decimal(domain.upperBound)
    let raw = NSDecimalNumber(decimal: lower + (upper - lower) * Decimal(min(1, max(0, fraction)))).int64Value
    return min(domain.upperBound, max(domain.lowerBound, raw))
}

enum PlotScrubIntent: Equatable, Sendable {
    case undecided
    case scrub
    case passToScroll
}

/// Which geometry arbitrates a touch: the dial's ring (`GoosePolarDial`) or a horizontal-dominant drag
/// (`GooseCartesianPlot`). The arbitration maths live with each engine as `CorePlotGestureGate` extensions.
enum PlotScrubKind: Sendable {
    case polar
    case cartesian
}

enum CorePlotGestureGate {
    static let linearMinimumDistance: CGFloat = 8
    static let circularMinimumDistance: CGFloat = 4
    static let deliberateHoldNanoseconds: UInt64 = 200_000_000

    static func minimumDistance(_ kind: PlotScrubKind) -> CGFloat {
        kind == .polar ? circularMinimumDistance : linearMinimumDistance
    }

    static func intent(_ kind: PlotScrubKind, start: CGPoint, translation: CGSize, size: CGSize,
                       minimumDistance: CGFloat? = nil) -> PlotScrubIntent {
        let distance = minimumDistance ?? Self.minimumDistance(kind)
        switch kind {
        case .polar:
            return circularIntent(startPoint: start, translation: translation, size: size, minimumDistance: distance)
        case .cartesian:
            return linearIntent(translation: translation, minimumDistance: distance)
        }
    }

    static func shouldBegin(_ kind: PlotScrubKind, at point: CGPoint, size: CGSize) -> Bool {
        kind == .cartesian || isCircularScrubHit(point: point, size: size)
    }
}

/// Routes a scrub drag into the shared UIKit arbitration (`GoosePlotScrubGesture.swift`). Widgets are static.
struct PlotScrubModifier: ViewModifier {
    let kind: PlotScrubKind
    let enabled: Bool
    let size: CGSize
    let onScrub: (CGPoint) -> Void
    let onEnd: () -> Void

    func body(content: Content) -> some View {
        #if GOOSE_CORE14_WIDGET
        content
        #else
        content.modifier(PlotScrubGestures(kind: kind, enabled: enabled, size: size, onScrub: onScrub, onEnd: onEnd))
        #endif
    }
}

/// VoiceOver increment/decrement for a scrubbable plot or dial.
struct PlotAdjustable: ViewModifier {
    let enabled: Bool
    let adjust: (Int64) -> Void

    func body(content: Content) -> some View {
        if enabled {
            content.accessibilityAdjustableAction { direction in
                switch direction {
                case .increment: adjust(1)
                case .decrement: adjust(-1)
                @unknown default: break
                }
            }
        } else {
            content
        }
    }
}
