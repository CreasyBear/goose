import Foundation
import GooseAppState
import Observation

public struct CoreAction: Identifiable, Equatable, Sendable {
    public let id: String
    public let label: String
    public let enabled: Bool
    public let selected: Bool?
    public let value: String?

    public init(_ id: String, _ label: String, enabled: Bool = true, selected: Bool? = nil, value: String? = nil) {
        self.id = id
        self.label = label
        self.enabled = enabled
        self.selected = selected
        self.value = value
    }

    func permitting(_ condition: Bool) -> Self {
        Self(id, label, enabled: enabled && condition, selected: selected, value: value)
    }

    func event(_ operation: Event.Operation = .activate) -> Event? {
        enabled ? Event(id: id, operation: operation) : nil
    }
}

public struct Event: Equatable, Sendable {
    public enum Operation: Equatable, Sendable {
        case activate, select(String), edit(String), adjust(Int64), scrub(Int64?)
        case push(String), pop, dismiss, commit(String), undo(String), retry
    }

    public let id: String
    public let operation: Operation

    public init(id: String, operation: Operation) {
        self.id = id
        self.operation = operation
    }
}

public typealias Send = @MainActor (Event) -> Void

/// A series colour: a Core-14 signal role plus an optional exact `GooseCompoundColors` palette slot that wins over it.
/// Plots, meters, markers and legend dots that share one tint paint one colour, so a compound's curve, LEDs and dot
/// match 1:1 across up to twelve simultaneous compounds instead of collapsing onto a handful of signal roles.
public struct GooseSeriesTint: Equatable, Hashable, Sendable {
    public let role: GooseColorRole
    public let compoundSlot: Int?

    public init(role: GooseColorRole, compoundSlot: Int? = nil) {
        self.role = role
        self.compoundSlot = compoundSlot
    }
}

public struct MeterSpec: Sendable {
    public enum Mode: Sendable { case led, track, spark, wave, ring }

    public let mode: Mode
    public let samples: [Double?]
    public let domain: ClosedRange<Double>
    public let signal: GooseColorRole
    /// One exact `GooseCompoundColors` palette slot that paints this meter instead of `signal` (a compound's own
    /// colour, so a deck row's LEDs match its curve); nil paints `signal`.
    public let compoundSlot: Int?
    public let spoken: String
    let span: ClosedRange<Double>?
    let nowFraction: Double?
    let highlightIndex: Int?
    let segmentCount: Int?

    public init(mode: Mode, samples: [Double?], domain: ClosedRange<Double> = 0...1,
                signal: GooseColorRole, compoundSlot: Int? = nil, spoken: String) {
        self.init(mode: mode, samples: samples, domain: domain, signal: signal, compoundSlot: compoundSlot,
                  spoken: spoken, span: nil, nowFraction: nil, highlightIndex: nil, segmentCount: nil)
    }

    init(mode: Mode, samples: [Double?], domain: ClosedRange<Double> = 0...1,
         signal: GooseColorRole, compoundSlot: Int? = nil, spoken: String,
         span: ClosedRange<Double>? = nil, nowFraction: Double? = nil,
         highlightIndex: Int? = nil, segmentCount: Int? = nil) {
        self.mode = mode
        self.samples = samples
        self.domain = domain
        self.signal = signal
        self.compoundSlot = compoundSlot
        self.spoken = spoken
        self.span = span
        self.nowFraction = nowFraction
        self.highlightIndex = highlightIndex
        self.segmentCount = segmentCount
    }

    func fraction(_ value: Double?) -> Double? {
        let span = domain.upperBound - domain.lowerBound
        guard let value, value.isFinite, span.isFinite, span > 0 else { return nil }
        return min(1, max(0, (value - domain.lowerBound) / span))
    }
}

public enum CoreCalibrationLabelKind: String, Sendable, Equatable, CaseIterable {
    case baselineNights, interferometerNights, alignedEvents, programBaselineDays, journalDays, labDraws
}

public struct CoreCalibrationArms: Sendable, Equatable {
    public let withCount: Int
    public let withoutCount: Int

    public init(withCount: Int, withoutCount: Int) {
        self.withCount = withCount
        self.withoutCount = withoutCount
    }
}

public struct CoreCalibrationProgress: Sendable, Equatable {
    public let current: Int
    public let required: Int
    public let trusted: Int?
    public let isMet: Bool
    public let arms: CoreCalibrationArms?
    public let labelKind: CoreCalibrationLabelKind

    public init(current: Int, required: Int, trusted: Int? = nil, isMet: Bool,
                arms: CoreCalibrationArms? = nil, labelKind: CoreCalibrationLabelKind) {
        self.current = current
        self.required = required
        self.trusted = trusted
        self.isMet = isMet
        self.arms = arms
        self.labelKind = labelKind
    }
}

public struct PlotSpec: Sendable {
    public enum Mode: Sendable { case line, stage, stackedBars, distribution, scatter, circular24h }

    public struct Sample: Equatable, Sendable {
        public let utcMs: Int64
        public let value: Double?
        public let source: String
        public let unit: String

        public init(utcMs: Int64, value: Double?, source: String, unit: String) {
            self.utcMs = utcMs
            self.value = value
            self.source = source
            self.unit = unit
        }
    }

    public struct Lane: Equatable, Sendable {
        public let samples: [Sample]
        public let signal: GooseColorRole
        /// Tint override: one exact `GooseCompoundColors` palette slot (`GooseColorRoles.compoundPalette`) that paints
        /// this series instead of `signal`. Twelve simultaneous compounds keep twelve distinct colours, matching their
        /// legend dots 1:1, rather than collapsing onto the four signal roles; `signal` stays the semantic fallback.
        public let compoundSlot: Int?
        public let comparison: Bool
        public let offWristThresholdMs: Int64?
        public let showsEndpoint: Bool
        public let rawSamples: [Sample]?
        public let seriesId: String?
        public let envelope: EnvelopeBand?

        public init(samples: [Sample], signal: GooseColorRole, compoundSlot: Int? = nil, comparison: Bool = false,
                    offWristThresholdMs: Int64? = nil, showsEndpoint: Bool = false,
                    rawSamples: [Sample]? = nil, seriesId: String? = nil, envelope: EnvelopeBand? = nil) {
            self.samples = samples
            self.signal = signal
            self.compoundSlot = compoundSlot
            self.comparison = comparison
            self.offWristThresholdMs = offWristThresholdMs
            self.showsEndpoint = showsEndpoint
            self.rawSamples = rawSamples
            self.seriesId = seriesId
            self.envelope = envelope
        }

        public init(samples: [Sample], tint: GooseSeriesTint, comparison: Bool = false,
                    offWristThresholdMs: Int64? = nil, showsEndpoint: Bool = false,
                    rawSamples: [Sample]? = nil, seriesId: String? = nil, envelope: EnvelopeBand? = nil) {
            self.init(samples: samples, signal: tint.role, compoundSlot: tint.compoundSlot, comparison: comparison,
                      offWristThresholdMs: offWristThresholdMs, showsEndpoint: showsEndpoint,
                      rawSamples: rawSamples, seriesId: seriesId, envelope: envelope)
        }

        public var tint: GooseSeriesTint { GooseSeriesTint(role: signal, compoundSlot: compoundSlot) }
    }

    public struct VerticalMarker: Equatable, Sendable {
        public let epochMs: Int64
        public let label: String?
        public let signal: GooseColorRole
        /// A compound's exact palette slot (a dose marker in its compound's colour); nil paints `signal`.
        public let compoundSlot: Int?
        public let dashed: Bool
        public let pillAtTop: Bool

        public init(epochMs: Int64, label: String? = nil, signal: GooseColorRole = .coreMeta, compoundSlot: Int? = nil,
                    dashed: Bool = true, pillAtTop: Bool = true) {
            self.epochMs = epochMs
            self.label = label
            self.signal = signal
            self.compoundSlot = compoundSlot
            self.dashed = dashed
            self.pillAtTop = pillAtTop
        }

        public init(epochMs: Int64, label: String? = nil, tint: GooseSeriesTint, dashed: Bool = true,
                    pillAtTop: Bool = true) {
            self.init(epochMs: epochMs, label: label, signal: tint.role, compoundSlot: tint.compoundSlot, dashed: dashed,
                      pillAtTop: pillAtTop)
        }
    }

    public struct BandPoint: Equatable, Sendable {
        public let epochMs: Int64
        public let low: Double
        public let high: Double

        public init(epochMs: Int64, low: Double, high: Double) {
            self.epochMs = epochMs
            self.low = low
            self.high = high
        }
    }

    public struct EnvelopeBand: Equatable, Sendable {
        public let points: [BandPoint]
        public let signal: GooseColorRole
        /// A compound's own palette slot, painted instead of `signal`.
        public let compoundSlot: Int?
        public let alpha: Double

        public init(points: [BandPoint], signal: GooseColorRole, compoundSlot: Int? = nil, alpha: Double = 0.16) {
            self.points = points
            self.signal = signal
            self.compoundSlot = compoundSlot
            self.alpha = alpha
        }
    }

    public struct PhaseBand: Sendable, Equatable {
        public let epochMsRange: ClosedRange<Int64>
        public let label: String
        public let isCycleOff: Bool

        public init(epochMsRange: ClosedRange<Int64>, label: String, isCycleOff: Bool) {
            self.epochMsRange = epochMsRange
            self.label = label
            self.isCycleOff = isCycleOff
        }
    }

    public enum AxisFormat: Equatable, Sendable {
        case clock24h
        case relativeHours(originEpochMs: Int64)
        case calendarDays
        case minutesSeconds
        /// Continuous PK exposure axis where `Int64` coordinates store `exposure * scale` (displayed as `Double(epochMs) / scale`).
        case exposure(unit: String, scale: Double)

        /// Formats `epochMs` according to the axis mode without overflowing `Int64` spans.
        public func format(epochMs: Int64, domainStartMs: Int64 = 0, timeZone: TimeZone = .current) -> String {
            switch self {
            case .clock24h:
                // The one shared `HH:mm` (`GooseSwiftUITheme.swift`, compiled into the app and the widget).
                return GooseAccessibilityFormat.clock(Date(timeIntervalSince1970: TimeInterval(epochMs) / 1000.0),
                                                      timeZone: timeZone)
            case .relativeHours(let originEpochMs):
                let hours = (Double(epochMs) - Double(originEpochMs)) / 3_600_000.0
                guard hours.isFinite else { return "" }
                if abs(hours) < 0.05 { return "0h" }
                if abs(hours - hours.rounded()) < 0.05,
                   hours.rounded() >= Double(Int.min), hours.rounded() <= Double(Int.max) {
                    let whole = Int(hours.rounded())
                    return whole > 0 ? "+\(whole)h" : "\(whole)h"
                }
                let tenths = (hours * 10).rounded() / 10
                guard tenths.isFinite else { return "" }
                let magnitude = String(format: "%.1f", locale: Locale(identifier: "en_US_POSIX"), abs(tenths))
                return tenths > 0 ? "+\(magnitude)h" : "-\(magnitude)h"
            case .calendarDays:
                var calendar = Calendar(identifier: .gregorian)
                calendar.timeZone = timeZone
                let date = Date(timeIntervalSince1970: TimeInterval(epochMs) / 1000.0)
                return date.formatted(
                    Date.VerbatimFormatStyle(
                        format: "\(month: .abbreviated) \(day: .defaultDigits)",
                        locale: Locale(identifier: "en_US_POSIX"),
                        timeZone: timeZone,
                        calendar: calendar
                    )
                )
            case .minutesSeconds:
                let deltaMs = Double(epochMs) - Double(domainStartMs)
                guard deltaMs.isFinite else { return "00:00" }
                let secondsFloat = min(Double(Int.max / 2), max(0, (deltaMs / 1000.0).rounded()))
                let totalSeconds = Int(secondsFloat)
                return String(format: "%02d:%02d", locale: Locale(identifier: "en_US_POSIX"),
                              totalSeconds / 60, totalSeconds % 60)
            case .exposure(let unit, let scale):
                let divisor = (scale.isFinite && scale > 0) ? scale : 1
                let value = Double(epochMs) / divisor
                guard value.isFinite else { return "" }
                let formatted = value.formatted(.number.precision(.fractionLength(0...2))
                    .locale(Locale(identifier: "en_US_POSIX")))
                return unit.isEmpty ? formatted : "\(formatted) \(unit)"
            }
        }
    }

    public struct CircularDialConfig: Equatable, Sendable {
        public let ticks: Int
        public let majorEvery: Int
        public let ambientGlowSignal: GooseColorRole?
        public let ambientGlowAlpha: Double
        public let clockLabel: String?

        public init(ticks: Int = 96, majorEvery: Int = 4,
                    ambientGlowSignal: GooseColorRole? = nil,
                    ambientGlowAlpha: Double = 0.20,
                    clockLabel: String? = nil) {
            self.ticks = ticks
            self.majorEvery = majorEvery
            self.ambientGlowSignal = ambientGlowSignal
            self.ambientGlowAlpha = ambientGlowAlpha
            self.clockLabel = clockLabel
        }
    }

    public let mode: Mode
    public let domain: ClosedRange<Int64>
    public let lanes: [Lane]
    public let quartiles: ClosedRange<Double>?
    public let gaps: [ClosedRange<Int64>]
    public let cursor: Int64?
    public let spoken: String
    public let action: CoreAction?
    public let axisLabels: [String]
    public let eventTimes: [Int64]
    public let verticalMarkers: [VerticalMarker]
    public let envelopeBands: [EnvelopeBand]
    public let axisFormat: AxisFormat
    public let showsAxisLabels: Bool
    public let circularDialConfig: CircularDialConfig?
    public let focusedSeriesId: String?
    public let phaseBands: [PhaseBand]

    public init(mode: Mode, domain: ClosedRange<Int64>, lanes: [Lane],
                quartiles: ClosedRange<Double>? = nil, gaps: [ClosedRange<Int64>] = [],
                cursor: Int64? = nil, spoken: String, action: CoreAction? = nil, axisLabels: [String] = [],
                eventTimes: [Int64] = [], verticalMarkers: [VerticalMarker] = [],
                envelopeBands: [EnvelopeBand] = [], axisFormat: AxisFormat = .clock24h,
                showsAxisLabels: Bool = false, circularDialConfig: CircularDialConfig? = nil,
                focusedSeriesId: String? = nil, phaseBands: [PhaseBand] = []) {
        self.mode = mode
        self.domain = domain
        self.lanes = lanes
        self.quartiles = quartiles
        self.gaps = gaps
        self.cursor = cursor
        self.spoken = spoken
        self.action = action
        self.axisLabels = axisLabels
        self.eventTimes = eventTimes
        self.verticalMarkers = verticalMarkers
        self.envelopeBands = envelopeBands
        self.axisFormat = axisFormat
        self.showsAxisLabels = showsAxisLabels
        self.circularDialConfig = circularDialConfig
        self.focusedSeriesId = focusedSeriesId
        self.phaseBands = phaseBands
    }

    /// Resolves explicit `axisLabels` first, or synthesizes formatted `[start, mid, end]` labels when requested.
    public func resolvedAxisLabels(timeZone: TimeZone = .current) -> [String] {
        if !axisLabels.isEmpty { return axisLabels }
        guard showsAxisLabels else { return [] }
        let start = Double(domain.lowerBound)
        let end = Double(domain.upperBound)
        guard end > start else { return [] }
        let mid = Int64((start + (end - start) * 0.5).rounded())
        return [domain.lowerBound, mid, domain.upperBound].map {
            axisFormat.format(epochMs: $0, domainStartMs: domain.lowerBound, timeZone: timeZone)
        }
    }
}

public typealias VerticalMarker = PlotSpec.VerticalMarker
public typealias BandPoint = PlotSpec.BandPoint
public typealias EnvelopeBand = PlotSpec.EnvelopeBand
public typealias PhaseBand = PlotSpec.PhaseBand
public typealias AxisFormat = PlotSpec.AxisFormat
public typealias CircularDialConfig = PlotSpec.CircularDialConfig

/// What `GoosePolarDial` draws: pre-computed arcs and ticks over one biological day. No PK, no baseline maths.
public struct GoosePolarDialSpec: Sendable, Equatable {
    /// How an instant becomes a position on the ring.
    public enum Projection: Sendable, Equatable {
        /// Linear over `domain`: the whole ring is exactly one biological day, 23 h, 24 h or 25 h long.
        case domainLinear
        /// Local wall clock: the instant sits under its own engraved hour, so labels never drift on a DST day.
        case wallClock(TimeZone)
    }

    public struct Face: Sendable, Equatable {
        public let hourAtTop: Double
        public let clockwise: Bool
        public let labelEveryHours: Int
        public let ticks: Int
        public let majorEvery: Int

        public init(hourAtTop: Double = 0, clockwise: Bool = true, labelEveryHours: Int = 2, ticks: Int = 96,
                    majorEvery: Int = 4) {
            self.hourAtTop = hourAtTop
            self.clockwise = clockwise
            self.labelEveryHours = max(1, labelEveryHours)
            self.ticks = max(1, ticks)
            self.majorEvery = max(1, majorEvery)
        }

        /// `00` at the top, clockwise, engraved every two hours, a tick every 15 minutes.
        public static let horology = Face()

        func fraction(hour: Double) -> Double {
            let turns = (clockwise ? hour - hourAtTop : hourAtTop - hour) / 24
            return turns - floor(turns)
        }

        func hour(fraction: Double) -> Double {
            let hour = hourAtTop + (clockwise ? fraction : -fraction) * 24
            return hour - floor(hour / 24) * 24
        }

        func clock(fraction: Double) -> String {
            let minutes = Int((hour(fraction: fraction) * 60).rounded()) % 1_440
            return String(format: "%02d:%02d", locale: Locale(identifier: "en_US_POSIX"), minutes / 60, minutes % 60)
        }
    }

    public struct Arc: Sendable, Equatable {
        public let startMs: Int64, endMs: Int64, ring: Int, signal: GooseColorRole
        /// A compound's own palette slot, painted instead of `signal`.
        public let compoundSlot: Int?
        /// Spoken window or compound name and its engine-supplied value with unit, e.g. `"Caffeine"`, `"85 mg"`.
        public let label: String?, value: String?

        public init(startMs: Int64, endMs: Int64, ring: Int = 0, signal: GooseColorRole, compoundSlot: Int? = nil,
                    label: String? = nil, value: String? = nil) {
            self.compoundSlot = compoundSlot
            (self.startMs, self.endMs, self.ring, self.signal) = (min(startMs, endMs), max(startMs, endMs), max(0, ring), signal)
            (self.label, self.value) = (label, value)
        }
    }

    public struct Tick: Sendable, Equatable {
        public let epochMs: Int64, signal: GooseColorRole, compoundSlot: Int?, radial: Bool, dashed: Bool

        /// `radial == false` is a dose mark on the ring; `true` is a full-depth marker line (Now, Cutoff).
        public init(epochMs: Int64, signal: GooseColorRole, compoundSlot: Int? = nil, radial: Bool = false, dashed: Bool = false) {
            (self.epochMs, self.signal, self.compoundSlot, self.radial, self.dashed) = (epochMs, signal, compoundSlot, radial, dashed)
        }
    }

    public let domain: ClosedRange<Int64>
    public let projection: Projection
    public let face: Face
    public let arcs: [Arc]
    public let ticks: [Tick]
    public let gaps: [ClosedRange<Int64>]
    public let cursorMs: Int64?
    public let ambient: GooseColorRole?
    public let ambientAlpha: Double
    public let clockLabel: String?
    public let spoken: String
    public let action: CoreAction?

    public init(domain: ClosedRange<Int64>, projection: Projection, face: Face = .horology, arcs: [Arc] = [],
                ticks: [Tick] = [], gaps: [ClosedRange<Int64>] = [], cursorMs: Int64? = nil,
                ambient: GooseColorRole? = nil, ambientAlpha: Double = 0.2, clockLabel: String? = nil,
                spoken: String, action: CoreAction? = nil) {
        (self.domain, self.projection, self.face, self.arcs, self.ticks) = (domain, projection, face, arcs, ticks)
        (self.gaps, self.cursorMs, self.ambient, self.clockLabel) = (CorePlotTrace.merge(gaps), cursorMs, ambient, clockLabel)
        self.ambientAlpha = ambientAlpha.isFinite ? min(1, max(0, ambientAlpha)) : 0.2
        (self.spoken, self.action) = (spoken, action)
    }

    /// Clockwise turn fraction `0..<1` from the top for an instant.
    public func fraction(_ epochMs: Int64) -> Double {
        switch projection {
        case .domainLinear: min(1, max(0, plotFraction(epochMs, domain: domain)))
        case .wallClock(let zone): face.fraction(hour: GoosePolarDialGeometry.hourOfDay(epochMs: epochMs, timeZone: zone))
        }
    }

    /// The instant inside `domain` that sits under `fraction` (the scrub inverse).
    public func instant(forFraction fraction: Double) -> Int64? {
        switch projection {
        case .domainLinear:
            return plotInstant(fraction, domain: domain)
        case .wallClock(let zone):
            guard fraction.isFinite else { return nil }
            let opening = GoosePolarDialGeometry.hourOfDay(epochMs: domain.lowerBound, timeZone: zone)
            let offset = face.hour(fraction: fraction) - opening
            let hours = offset - floor(offset / 24) * 24
            let (sum, overflow) = domain.lowerBound.addingReportingOverflow(Int64((hours * 3_600_000).rounded()))
            return overflow ? domain.upperBound : min(domain.upperBound, sum)
        }
    }

    /// Start and end turn of an arc in drawing order, the end unwrapped past the top so the sweep is never negative.
    func sweep(_ arc: Arc) -> (Double, Double) {
        let forward = face.clockwise || projection == .domainLinear
        let start = fraction(forward ? arc.startMs : arc.endMs)
        var end = fraction(forward ? arc.endMs : arc.startMs)
        if projection != .domainLinear, end <= start, arc.endMs > arc.startMs { end += 1 }
        return (start, min(end, start + 1))
    }

    func isGap(_ utc: Int64) -> Bool { gaps.contains { $0.lowerBound < utc && utc < $0.upperBound } }

    /// `"06:15, Sleep window, Caffeine 85 mg"`: time, then every arc under the needle with its value and unit.
    func readout(at utc: Int64?, scrubbing: Bool) -> String {
        guard let utc else { return "" }
        let time = scrubbing ? face.clock(fraction: fraction(utc)) : (clockLabel ?? face.clock(fraction: fraction(utc)))
        if isGap(utc) { return "\(time), \(String(localized: "Off wrist"))" }
        let hits = arcs.filter { $0.startMs <= utc && utc <= $0.endMs && $0.label != nil }
            .map { [$0.label, $0.value].compactMap { $0 }.joined(separator: " ") }
        return ([time] + hits).joined(separator: ", ")
    }
}

/// Shared high-frequency scrub cursor synchronized across stacked `GoosePlot` instances.
@Observable
@MainActor
public final class PlotSyncCursor {
    public var cursorEpochMs: Int64?

    public init(cursorEpochMs: Int64? = nil) {
        self.cursorEpochMs = cursorEpochMs
    }
}

enum CoreInstrumentMetrics {
    static let needleWidth: CGFloat = 1.25
}

// MARK: - Polar dial geometry (pure maths for `GoosePolarDial`)

/// Pure polar geometry: `00:00` at `-90°` (top), clockwise in screen space (`06` right, `12` bottom, `18` left).
enum GoosePolarDialGeometry {
    static func degrees(fraction: Double) -> Double { fraction * 360 - 90 }

    static func point(fraction: Double, radius: CGFloat, center: CGPoint) -> CGPoint {
        let angle = degrees(fraction: fraction) * .pi / 180
        return CGPoint(x: center.x + cos(angle) * radius, y: center.y + sin(angle) * radius)
    }

    /// Clockwise turn from the top under a touch; `nil` at the exact centre or for non-finite input.
    static func fraction(at point: CGPoint, center: CGPoint) -> Double? {
        let dx = point.x - center.x, dy = point.y - center.y
        guard dx.isFinite, dy.isFinite, dx != 0 || dy != 0 else { return nil }
        let turns = (atan2(dy, dx) * 180 / .pi + 90) / 360
        return turns - floor(turns)
    }

    /// Hours since local midnight on the wall clock, `0..<24`, DST-correct for the instant itself.
    static func hourOfDay(epochMs: Int64, timeZone: TimeZone) -> Double {
        let seconds = epochMs / 1_000
        let local = seconds + Int64(timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(seconds))))
        let day = ((local % 86_400) + 86_400) % 86_400
        return (Double(day) + Double(((epochMs % 1_000) + 1_000) % 1_000) / 1_000) / 3_600
    }
}

/// Where a radial stroke may run: hour numerals sit on the `0.77R` ring, the engraved ticks start at `0.86R`.
enum PolarNeedleGeometry {
    static let (numeralRing, numeralInner, tickInner): (CGFloat, CGFloat, CGFloat) = (0.77, 0.715, 0.86)
    static func labelSize(radius: CGFloat) -> CGFloat { max(9, min(12, radius * 0.1)) }

    /// True when the needle's angle falls within a labelled hour's numeral (its half-width plus a 4 pt margin).
    static func crossesNumeral(fraction: Double, face: GoosePolarDialSpec.Face, radius: CGFloat) -> Bool {
        guard radius > 0, face.labelEveryHours > 0 else { return false }
        let halfWidth = labelSize(radius: radius) * 0.62 + 4
        let halfTurn = Double(halfWidth / (radius * numeralRing)) / (2 * .pi)
        return stride(from: 0, to: 24, by: face.labelEveryHours).contains { hour in
            let delta = abs(fraction - face.fraction(hour: Double(hour)))
            return min(delta, 1 - delta) <= halfTurn
        }
    }

    /// The one rule every radial stroke on the face follows (the needle, a tick marker, a gap hatch): the stretch from
    /// `inner` to `outer` at `fraction`, whole, or split around the numeral band (`numeralInner…tickInner`) where it
    /// passes an hour numeral, so no stroke ever crosses a numeral's glyph. Fractions of the radius, inner first.
    static func radialSpans(fraction: Double, inner: CGFloat, outer: CGFloat, face: GoosePolarDialSpec.Face,
                            radius: CGFloat) -> [ClosedRange<CGFloat>] {
        guard inner < outer else { return [] }
        guard crossesNumeral(fraction: fraction, face: face, radius: radius),
              inner < tickInner, outer > numeralInner else { return [inner...outer] }
        var spans: [ClosedRange<CGFloat>] = []
        if inner < numeralInner { spans.append(inner...numeralInner) }
        if outer > tickInner { spans.append(tickInner...outer) }
        return spans
    }
}

/// The open well inside the innermost ring, where a host draws its centre content and the needle draws its time pill.
/// The innermost marks (gap hatching) start at `0.56 R`, so nothing inside `radius(dialRadius:)` touches a ring.
enum PolarDialWell {
    static let fraction: CGFloat = 0.56
    /// The time pill: caption words (12 pt, 16 pt line) with 3 pt above and below, never over 24 pt.
    static let pillHeight: CGFloat = 22
    static let pillInset: CGFloat = 7

    static func radius(dialRadius: CGFloat) -> CGFloat {
        guard dialRadius.isFinite, dialRadius > 0 else { return 0 }
        return dialRadius * fraction
    }

    /// The widest pill centred at `centerY` (from the dial's centre) whose far corners stay inside the well.
    static func pillWidthLimit(wellRadius: CGFloat, centerY: CGFloat) -> CGFloat {
        let edge = abs(centerY) + pillHeight / 2
        guard wellRadius.isFinite, edge < wellRadius else { return 0 }
        return 2 * (wellRadius * wellRadius - edge * edge).squareRoot()
    }
}

extension CorePlotGestureGate {
    /// The dial's touch band is the ring `[0.55R, R + 12]`; the centre well belongs to its own content.
    static func isCircularScrubHit(point: CGPoint, center: CGPoint, radius: CGFloat) -> Bool {
        guard point.x.isFinite, point.y.isFinite, center.x.isFinite, center.y.isFinite,
              radius.isFinite, radius > 0 else { return false }
        let distance = hypot(point.x - center.x, point.y - center.y)
        return distance >= (radius * 55) / 100 && distance <= radius + 12
    }

    static func isCircularScrubHit(point: CGPoint, size: CGSize) -> Bool {
        guard size.width.isFinite, size.height.isFinite, size.width > 0, size.height > 0 else { return false }
        return isCircularScrubHit(point: point, center: CGPoint(x: size.width / 2, y: size.height / 2),
                                  radius: min(size.width, size.height) / 2 - 2)
    }

    /// A mostly vertical drag yields to the page scroll wherever on the ring it starts; a hold takes the ring first.
    static func circularIntent(startPoint: CGPoint, translation: CGSize, size: CGSize,
                               minimumDistance: CGFloat = circularMinimumDistance) -> PlotScrubIntent {
        guard translation.width.isFinite, translation.height.isFinite,
              isCircularScrubHit(point: startPoint, size: size) else { return .passToScroll }
        guard hypot(translation.width, translation.height) >= minimumDistance else { return .undecided }
        return abs(translation.height) > abs(translation.width) ? .passToScroll : .scrub
    }
}
