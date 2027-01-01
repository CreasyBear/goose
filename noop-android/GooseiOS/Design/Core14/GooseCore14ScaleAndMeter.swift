import GooseAppState
import SwiftUI

public struct GooseMeter: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let model: MeterSpec

    public init(model: MeterSpec) { self.model = model }

    public var body: some View {
        Canvas { context, size in
            guard size.width.isFinite, size.height.isFinite, size.width > 0, size.height > 0 else { return }
            let signal = theme.color(model.signal, compoundSlot: model.compoundSlot)
            let well = theme.color(.coreSwitchWell)
            let values = model.samples.map(model.fraction)
            let level = values.last.flatMap { $0 } ?? 0
            switch model.mode {
            case .led:
                let segmented = model.segmentCount != nil
                let count = max(1, model.segmentCount ?? 32)
                let pitch = size.width / CGFloat(count)
                let lit = Self.litCount(level: values.last ?? nil, count: count)
                let segWidth = segmented ? max(1, min(pitch * 0.78, pitch - 2)) : min(pitch * 0.66, size.height * 0.78)
                let segHeight = segmented ? min(size.height * 0.78, 8) : segWidth
                for index in 0..<count {
                    let rect = CGRect(x: CGFloat(index) * pitch + (pitch - segWidth) / 2,
                                      y: (size.height - segHeight) / 2,
                                      width: segWidth, height: segHeight)
                    if index < lit && !theme.pureOled {
                        context.fill(Path(roundedRect: rect.insetBy(dx: -0.7, dy: -0.7), cornerRadius: 2),
                                     with: .color(signal.opacity(GooseMotionTokens.coreActiveAlpha)))
                    }
                    context.fill(Path(roundedRect: rect, cornerRadius: 1),
                                 with: .color(index < lit ? signal : well))
                }
            case .track:
                let rect = CGRect(x: 0, y: size.height * 0.31, width: size.width, height: size.height * 0.38)
                context.fill(Path(roundedRect: rect, cornerRadius: rect.height / 2), with: .color(well))
                if let span = model.span {
                    let lo = span.lowerBound.isFinite ? min(1, max(0, span.lowerBound)) : 0
                    let hi = span.upperBound.isFinite ? min(1, max(lo, span.upperBound)) : lo
                    if hi > lo {
                        let bar = CGRect(x: rect.width * lo, y: rect.minY,
                                         width: max(2, rect.width * (hi - lo)), height: rect.height)
                        context.fill(Path(roundedRect: bar, cornerRadius: min(bar.width, bar.height) / 2),
                                     with: .color(signal))
                    }
                    if let now = model.nowFraction, now.isFinite {
                        let clampedNow = min(1, max(0, now))
                        let x = min(rect.maxX - 1, max(rect.minX + 1, rect.width * clampedNow))
                        let tick = CGRect(x: x - 0.75, y: 0, width: 1.5, height: size.height)
                        context.fill(Path(roundedRect: tick, cornerRadius: 0.75),
                                     with: .color(theme.color(.contentPrimary)))
                    }
                } else if level > 0 {
                    let bar = CGRect(x: 0, y: rect.minY, width: rect.width * level, height: rect.height)
                    context.fill(Path(roundedRect: bar, cornerRadius: min(bar.width, bar.height) / 2),
                                 with: .color(signal))
                }
            case .ring:
                let center = CGPoint(x: size.width / 2, y: size.height / 2)
                let radius = max(0, min(size.width, size.height) / 2 - 2)
                let bounds = CGRect(x: center.x - radius, y: center.y - radius,
                                    width: radius * 2, height: radius * 2)
                context.stroke(Path(ellipseIn: bounds), with: .color(well), lineWidth: 2)
                if level > 0 {
                    var ring = Path()
                    ring.addArc(center: center, radius: radius, startAngle: .degrees(-90),
                                endAngle: .degrees(level * 360 - 90), clockwise: false)
                    context.stroke(ring, with: .color(signal), style: StrokeStyle(lineWidth: 2, lineCap: .round))
                }
            case .spark:
                var trace = Path()
                var lastValid: Int?
                var missing = false
                var gapMarks = Path()
                let pitch = size.width / CGFloat(max(1, values.count - 1))
                func markGap(_ left: CGFloat, _ right: CGFloat) {
                    for x in stride(from: left + 5, through: right - 3, by: 5) {
                        gapMarks.move(to: CGPoint(x: x - 2, y: size.height * 0.56))
                        gapMarks.addLine(to: CGPoint(x: x + 2, y: size.height * 0.44))
                    }
                }
                for (index, value) in values.enumerated() {
                    guard let value else { missing = true; continue }
                    let point = CGPoint(x: CGFloat(index) * pitch, y: 1 + (size.height - 2) * (1 - value))
                    if lastValid != nil && !missing { trace.addLine(to: point) }
                    else { trace.move(to: point) }
                    if missing { markGap(CGFloat(lastValid ?? 0) * pitch, point.x) }
                    lastValid = index
                    missing = false
                }
                if missing { markGap(CGFloat(lastValid ?? 0) * pitch, size.width) }
                context.stroke(gapMarks, with: .color(theme.color(.coreMark)), lineWidth: 0.75)
                context.stroke(trace, with: .color(signal), style: StrokeStyle(lineWidth: 1.5, lineJoin: .round))
                if let hi = model.highlightIndex, values.indices.contains(hi), let v = values[hi] {
                    let pt = CGPoint(x: CGFloat(hi) * pitch, y: 1 + (size.height - 2) * (1 - v))
                    let dot = Path(ellipseIn: CGRect(x: pt.x - 2.5, y: pt.y - 2.5, width: 5, height: 5))
                    context.fill(dot, with: .color(theme.color(.contentPrimary)))
                    context.stroke(dot, with: .color(signal), lineWidth: 1.2)
                }
            case .wave:
                let pitch = size.width / CGFloat(max(1, values.count))
                var bars = Path()
                for (index, value) in values.enumerated() {
                    guard let value else { continue }
                    let height = max(1, value * size.height)
                    bars.addRect(CGRect(x: CGFloat(index) * pitch, y: (size.height - height) / 2,
                                        width: pitch * 0.6, height: height))
                }
                context.fill(bars, with: .color(signal))
            }
        }
        .frame(idealHeight: model.mode == .spark || model.mode == .wave ? 28 : 12)
        .monospacedDigit()
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(model.spoken)
        .accessibilityValue(Self.spokenLevel(model))
        .accessibilityHidden(model.spoken.isEmpty)
    }

    /// LEDs lit for an engine-supplied remaining fraction: none at `0` or `nil`, at least one for any positive
    /// remainder (a sliver left is not "empty"), all only when the fraction rounds to full.
    static func litCount(level: Double?, count: Int) -> Int {
        guard let level, level.isFinite, level > 0, count > 0 else { return 0 }
        return min(count, max(1, Int((min(1, level) * Double(count)).rounded())))
    }

    static func spokenLevel(_ model: MeterSpec) -> String {
        guard model.mode != .spark, model.mode != .wave,
              let level = model.samples.last.flatMap({ model.fraction($0) }) else { return "" }
        return level.formatted(.percent.precision(.fractionLength(0)))
    }
}

/// The delta spectrum's lit tick: `-15...15` across `min...max`, so `0` (baseline) is the centre tick and the
/// indicator moves with the value. `nil` while calibrating or without a finite value, never a fake centre.
public enum DeltaSpectrum {
    public static let halfSpan = 15

    public static func activeTick(fraction: Double?) -> Int? {
        guard let fraction, fraction.isFinite else { return nil }
        return Int((min(1, max(0, fraction)) * Double(halfSpan * 2)).rounded()) - halfSpan
    }
}

func coreLine(_ start: CGPoint, _ end: CGPoint) -> Path {
    Path { path in
        path.move(to: start)
        path.addLine(to: end)
    }
}

#if !GOOSE_CORE14_WIDGET
import UIKit

public struct ScaleSpec: Sendable {
    public enum Mode: Sendable { case pillRuler, radialDial, vernierBar, deltaSpectrum }
    public enum Axis: Sendable { case horizontal, vertical }

    public struct Choice: Identifiable, Sendable {
        public let id: String
        public let label: String
        public let utcMs: Int64
        /// Local-time request identity, including date, time and zone.
        public let context: String

        public init(id: String, label: String, utcMs: Int64, context: String) {
            self.id = id
            self.label = label
            self.utcMs = utcMs
            self.context = context
        }
    }

    public struct Clock: Sendable {
        public enum Resolution: Sendable { case unique(Int64), chooseOffset, unavailable }

        public let context: String
        public let resolution: Resolution
        public let selectedId: String?

        public init(context: String, resolution: Resolution, selectedId: String? = nil) {
            self.context = context
            self.resolution = resolution
            self.selectedId = selectedId
        }
    }

    public let mode: Mode
    public let axis: Axis
    public let min: Int64
    public let max: Int64
    public let value: Int64
    public let step: Int64
    public let fine: Bool
    public let showsFine: Bool
    public let stepLabel: String?
    public let unit: String
    public let choices: [Choice]
    public let enabled: Bool
    public let action: CoreAction
    public let clock: Clock?
    public let cyclic: Bool
    public let feedback: Bool
    public let sessionId: String
    public let format: @Sendable (Int64) -> String
    /// Delta spectrum: show the centred focal numeral (off when the tile already shows the number).
    public let showsFocal: Bool
    /// Pill ruler: draw the `Step` / `Fine` row under the ruler. Off when a capture sheet pins that row to its footer.
    public let showsGearRow: Bool
    /// Delta spectrum: the baseline is still calibrating, so there is no honest value to light.
    public let calibrating: Bool

    struct MicroSpectrum: Sendable {
        let fraction: Double?
        let neutralFraction: Double
        let tint: GooseSeriesTint
    }

    let microSpectrum: MicroSpectrum?

    public init(mode: Mode, axis: Axis = .horizontal, min: Int64, max: Int64, value: Int64, step: Int64,
                fine: Bool = false, showsFine: Bool = true, stepLabel: String? = nil, unit: String = "", choices: [Choice] = [], enabled: Bool = true,
                action: CoreAction, clock: Clock? = nil, cyclic: Bool = false, feedback: Bool = true,
                sessionId: String = "", format: (@Sendable (Int64) -> String)? = nil,
                showsFocal: Bool = true, calibrating: Bool = false, showsGearRow: Bool = true) {
        self.microSpectrum = nil
        self.showsFocal = showsFocal
        self.showsGearRow = showsGearRow
        self.calibrating = calibrating
        self.mode = mode
        self.axis = axis
        self.min = min
        self.max = Swift.max(min, max)
        self.value = Swift.min(self.max, Swift.max(min, value))
        self.step = Swift.max(1, step)
        self.fine = fine && showsFine && step >= 4 && step.isMultiple(of: 4)
        self.showsFine = showsFine
        self.stepLabel = stepLabel
        self.unit = unit
        self.choices = choices
        self.enabled = enabled
        self.action = action
        self.clock = clock
        self.cyclic = cyclic
        self.feedback = feedback
        self.sessionId = sessionId
        self.format = format ?? { value in
            if mode == .deltaSpectrum {
                return Double(value).formatted(.number.precision(.fractionLength(1)))
            }
            return String(value)
        }
    }

    init(microSpectrum: MicroSpectrum, action: CoreAction) {
        self.mode = .deltaSpectrum
        self.axis = .horizontal
        self.min = -Int64(DeltaSpectrum.halfSpan)
        self.max = Int64(DeltaSpectrum.halfSpan)
        self.value = 0
        self.step = 1
        self.fine = false
        self.showsFine = false
        self.stepLabel = nil
        self.unit = ""
        self.choices = []
        self.enabled = false
        self.action = action
        self.clock = nil
        self.cyclic = false
        self.feedback = false
        self.sessionId = ""
        self.format = { String($0) }
        self.showsFocal = false
        self.showsGearRow = false
        self.calibrating = microSpectrum.fraction == nil
        self.microSpectrum = microSpectrum
    }

    var isEnabled: Bool { enabled && action.enabled }
    var quantum: Int64 { fine ? step / 4 : step }
    var canFine: Bool { showsFine && step >= 4 && step.isMultiple(of: 4) }
    /// The ruler's step caption: `Step · 10 mg`, or the caller's own words.
    var gearStepText: String { stepLabel ?? "Step · \(format(quantum)) \(unit)" }
    var activeChoices: [Choice] { choices.filter { $0.context == clock?.context } }

    public var resolvedInstant: Int64? {
        guard let clock else { return nil }
        switch clock.resolution {
        case .unique(let instant): return instant
        case .unavailable: return nil
        case .chooseOffset: return activeChoices.first { $0.id == clock.selectedId }?.utcMs
        }
    }

    var commitEvent: Event? {
        guard isEnabled, resolvedInstant != nil else { return nil }
        return action.event(.commit(sessionId))
    }

    func rulerLabel(at center: Int64, steps: Int64) -> Int64? {
        let (span, spanOverflow) = quantum.multipliedReportingOverflow(by: steps)
        let (value, valueOverflow) = center.addingReportingOverflow(span)
        guard !spanOverflow, !valueOverflow, (min...max).contains(value) else { return nil }
        return value
    }

    func advanced(from start: Int64, steps: Int64) -> Int64 {
        let (delta, multiplyOverflow) = steps.multipliedReportingOverflow(by: quantum)
        let (result, addOverflow) = start.addingReportingOverflow(delta)
        if multiplyOverflow || addOverflow { return steps < 0 ? min : max }
        guard cyclic, result < min || result > max else { return Swift.max(min, Swift.min(max, result)) }
        let span = Decimal(max) - Decimal(min) + 1
        let offset = Decimal(result) - Decimal(min)
        var quotient = offset / span
        var whole = Decimal()
        NSDecimalRound(&whole, &quotient, 0, .down)
        return NSDecimalNumber(decimal: Decimal(min) + offset - whole * span).int64Value
    }

    func fraction(_ value: Int64) -> Double {
        guard min < max else { return 0 }
        return NSDecimalNumber(decimal: (Decimal(value) - Decimal(min)) / (Decimal(max) - Decimal(min))).doubleValue
    }

    func quantized(_ fraction: Double) -> Int64 {
        guard fraction.isFinite, fraction > 0 else { return min }
        guard fraction < 1 else { return max }
        let span = Decimal(max) - Decimal(min)
        var steps = Decimal(fraction) * span / Decimal(quantum)
        var whole = Decimal()
        NSDecimalRound(&whole, &steps, 0, .plain)
        let result = Decimal(min) + whole * Decimal(quantum)
        return result >= Decimal(max) ? max : NSDecimalNumber(decimal: result).int64Value
    }
}

extension DeltaSpectrum {
    /// The lit tick for a delta-spectrum scale: `ScaleSpec.fraction(value)` across the spectrum, `nil` while calibrating.
    static func activeTick(for model: ScaleSpec) -> Int? {
        model.calibrating || model.min >= model.max ? nil : activeTick(fraction: model.fraction(model.value))
    }
}

/// A pill ruler's `Step · 10 mg` caption and its `Fine 0.25×` toggle. It sits under the ruler, or, under a capture
/// sheet, in the sheet's footer directly above Log (`GooseCaptureGearSlot`), so the footer never cuts it at rest.
/// The toggle sends `.select("fine")` / `.select("coarse")` on `actionId`, the same event either way.
public struct GooseScaleGearRow: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let step: String
    private let canFine: Bool
    private let fine: Bool
    private let actionId: String
    private let send: Send

    public init(step: String, canFine: Bool, fine: Bool, actionId: String, send: @escaping Send) {
        self.step = step
        self.canFine = canFine
        self.fine = fine
        self.actionId = actionId
        self.send = send
    }

    public var body: some View {
        HStack {
            Text(step)
                .font(.footnote.monospacedDigit())
                .foregroundStyle(theme.color(.coreMeta))
            Spacer()
            if canFine {
                GoosePill(model: PillSpec(kind: .glass, actions: [CoreAction(actionId, "Fine 0.25×", selected: fine)],
                                          operation: .select(fine ? "coarse" : "fine")), send: send)
            }
        }
    }
}

public struct GooseScale: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    @State private var dragOrigin: Int64?
    @State private var dragValue: Int64?
    @State private var dragRemainder: CGFloat = 0
    @State private var lastFeedback: TimeInterval?
    @State private var feedback = UISelectionFeedbackGenerator()
    private let model: ScaleSpec
    private let send: Send

    public init(model: ScaleSpec, send: @escaping Send) {
        self.model = model
        self.send = send
    }

    private var value: Int64 { dragValue ?? model.value }

    public var body: some View {
        Group {
            switch model.mode {
            case .pillRuler: ruler
            case .radialDial: radial
            case .vernierBar: vernier
            case .deltaSpectrum: spectrum
            }
        }
        .disabled(!model.isEnabled)
    }

    /// The old name for `GooseRuler`, with its look: old parameters, for sheets not rebuilt yet. Some have no figure above
    /// the ruler, so the value stays under the marker. New code calls `GooseRuler`.
    private var ruler: some View {
        let quantum = Double(model.quantum)
        return VStack(spacing: 8) {
            GooseRulerFace(
                position: Double(value) / quantum + Double(dragRemainder / GooseRulerMetrics.tickPitch),
                bounds: Double(model.min) / quantum...Double(model.max) / quantum,
                enabled: model.isEnabled,
                canStep: { model.advanced(from: value, steps: Int64($0)) != value },
                tickLabel: { index in
                    let (at, tooLarge) = Int64(index).multipliedReportingOverflow(by: model.quantum)
                    return tooLarge ? "" : model.format(at)
                },
                centreLabel: model.format(value),
                spokenLabel: model.action.label,
                spokenValue: "\(model.format(value)) \(model.unit)",
                step: { step(Int64($0)) },
                adjust: { step(Int64($0)) },
                drag: { moved($0, pitch: GooseRulerMetrics.tickPitch) },
                dragEnded: { resetDrag() }
            ) { direction, on in
                VStack(spacing: 0) {
                    Text(verbatim: (direction < 0 ? "−" : "+") + model.format(model.quantum))
                        .gooseType(.choice, color: on ? .textPrimary : .textTertiary)
                    if !model.unit.isEmpty {
                        Text(verbatim: model.unit).gooseType(.detail, color: on ? .textSecondary : .textTertiary)
                    }
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(direction < 0 ? "Decrease" : "Increase")
            }
            if model.showsGearRow {
                GooseScaleGearRow(step: model.gearStepText, canFine: model.canFine, fine: model.fine,
                                  actionId: model.action.id, send: send)
            }
        }
    }

    private var radial: some View {
        VStack(spacing: 8) {
            if model.clock?.resolution.requiresChoice == true {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) { offsetChoices }
                    VStack(spacing: 8) { offsetChoices }
                }
                .padding(.bottom, 10)
            }
            GooseNumeral(value: model.format(value), unit: nil, type: .focal(59), spoken: model.format(value))
                .accessibilityHidden(true)
            Canvas { context, size in
                guard size.width.isFinite, size.height.isFinite, size.width > 0, size.height > 0 else { return }
                let radius = size.width * 0.53
                let center = CGPoint(x: size.width / 2, y: 8 + radius)
                func point(_ distance: CGFloat, _ angle: Double) -> CGPoint {
                    CGPoint(x: center.x + sin(angle) * distance, y: center.y - cos(angle) * distance)
                }
                let dome = Path { path in
                    let inner = max(0, radius - 26)
                    // The bottom chord closes the segment, leaving the tick ends above the dome.
                    path.addArc(center: center, radius: inner, startAngle: .degrees(-151),
                                endAngle: .degrees(-29), clockwise: false)
                    path.closeSubpath()
                }
                context.fill(dome, with: .linearGradient(
                    Gradient(colors: [theme.color(.coreMark, opacity: 0.13), .clear]),
                    startPoint: CGPoint(x: center.x, y: 29), endPoint: CGPoint(x: center.x, y: size.height)))
                let dialPhase = (value / model.quantum) % 10
                for index in -45...45 {
                    let angle = (Double(index) - dragRemainder / 6) * 1.35 * .pi / 180
                    let long = (Int64(index) + dialPhase).isMultiple(of: 10)
                    let medium = (Int64(index) + dialPhase).isMultiple(of: 5)
                    let length: CGFloat = long ? 24 : medium ? 15 : 10
                    let dot = point(radius + 4, angle)
                    context.fill(Path(ellipseIn: CGRect(x: dot.x - 0.8, y: dot.y - 0.8, width: 1.6, height: 1.6)),
                                 with: .color(theme.color(.coreMark)))
                    context.stroke(coreLine(point(radius - 3, angle), point(radius - 3 - length, angle)),
                                   with: .color(theme.color(medium ? .contentPrimary : .coreMeta)),
                                   lineWidth: medium ? 1 : 0.75)
                }
                drawNeedle(context, x: center.x, start: 1, end: 58, mirrored: false)
                for (label, fraction) in [("−15", 0.28), ("Minutes", 0.5), ("+15", 0.72)] {
                    context.draw(Text(label).font(.footnote.monospacedDigit()).foregroundStyle(theme.color(.coreMeta)),
                                 at: CGPoint(x: size.width * fraction, y: size.height * 0.68))
                }
            }
            .aspectRatio(3.12, contentMode: .fit)
            .fixedSize(horizontal: false, vertical: true)
            .contentShape(Rectangle())
            .simultaneousGesture(relativeDrag(pitch: 6), including: model.isEnabled ? .all : .none)
            .modifier(ScaleAccessibility(model: model, value: value, adjust: step))
            .padding(.bottom, 18)
            HStack {
                GooseOrb(model: OrbSpec(kind: .action, glyph: .close, action: CoreAction(model.action.id, "Cancel"))) { _ in
                    if let event = model.action.event(.dismiss) { send(event) }
                }
                Spacer()
                stepOrb(-1)
                stepOrb(1)
                Spacer()
                GooseOrb(model: OrbSpec(kind: .action, glyph: .check,
                                       action: CoreAction(model.action.id, "Apply time", enabled: model.commitEvent != nil))) { _ in
                    if let event = model.commitEvent { send(event) }
                }
            }
        }
    }

    private var offsetChoices: some View {
        ForEach(model.activeChoices) { choice in
            GoosePill(model: PillSpec(kind: .glass,
                                     actions: [CoreAction(model.action.id, choice.label,
                                                          selected: model.clock?.selectedId == choice.id)],
                                     operation: .select(choice.id)), send: send)
                .fixedSize(horizontal: true, vertical: false)
        }
    }

    private var vernier: some View {
        let horizontal = model.axis == .horizontal
        return GeometryReader { proxy in
            let size = proxy.size
            let span = horizontal ? size.width * 0.75 : size.height * 0.93
            let margin = ((horizontal ? size.width : size.height) - span) / 2
            let fraction = model.fraction(value)
            Canvas { context, _ in
                let index = theme.color(.coreIndex)
                if horizontal {
                    let y = size.height * 0.6
                    let x = margin + span * fraction
                    let start = CGPoint(x: margin, y: y)
                    context.stroke(coreLine(start, CGPoint(x: margin + span, y: y)),
                                   with: .color(theme.color(.coreMeta)), style: StrokeStyle(lineWidth: 4, lineCap: .round))
                    if fraction > 0 {
                        context.stroke(coreLine(start, CGPoint(x: x, y: y)), with: .color(index),
                                       style: StrokeStyle(lineWidth: 4, lineCap: .round))
                    }
                    triangle(context, tip: CGPoint(x: x, y: y + 4), dx: 7, dy: -11, color: index)
                } else {
                    let x = size.width * 0.42
                    for rung in 0...24 {
                        let y = margin + CGFloat(rung) * span / 24
                        let width: CGFloat = rung.isMultiple(of: 6) ? 11 : 6
                        context.stroke(coreLine(CGPoint(x: x - width, y: y), CGPoint(x: x + width, y: y)),
                                       with: .color(theme.color(.coreMark)), lineWidth: 1 / displayScale)
                    }
                    let y = margin + span * (1 - fraction)
                    context.stroke(coreLine(CGPoint(x: x - 16, y: y), CGPoint(x: x + 16, y: y)),
                                   with: .color(index), lineWidth: 2)
                    var pointer = Path()
                    pointer.move(to: CGPoint(x: x + 20, y: y))
                    pointer.addLine(to: CGPoint(x: x + 26, y: y - 4))
                    pointer.addLine(to: CGPoint(x: x + 26, y: y + 4))
                    pointer.closeSubpath()
                    context.fill(pointer, with: .color(index))
                }
            }
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0).onChanged { gesture in
                let position = horizontal ? gesture.location.x : gesture.location.y
                let normalized = (position - margin) / max(1, span)
                adjust(to: model.quantized(horizontal ? normalized : 1 - normalized), dragging: true)
            }.onEnded { _ in resetDrag() })
        }
        .frame(minWidth: GooseSpacing.coreOrbIOS, minHeight: GooseSpacing.coreOrbIOS,
               idealHeight: horizontal ? 44 : 88)
        .modifier(ScaleAccessibility(model: model, value: value, adjust: step))
    }

    @ViewBuilder
    private var spectrum: some View {
        if let micro = model.microSpectrum {
            let active = DeltaSpectrum.activeTick(fraction: micro.fraction)
            let neutral = DeltaSpectrum.activeTick(fraction: micro.neutralFraction) ?? 0
            let tint = theme.color(micro.tint)
            Canvas { context, size in
                guard size.width > 0, size.height > 0 else { return }
                let half = DeltaSpectrum.halfSpan
                let pitch = size.width / CGFloat(half * 2 + 2)
                let middle = size.height / 2
                let scale = displayScale
                func x(_ tick: Int) -> CGFloat { (floor((size.width / 2 + CGFloat(tick) * pitch) * scale) + 0.5) / scale }
                if let active, active != neutral {
                    context.stroke(coreLine(CGPoint(x: x(neutral), y: middle), CGPoint(x: x(active), y: middle)),
                                   with: .color(tint.opacity(0.45)), lineWidth: 2.5)
                }
                for tick in -half...half where tick != active {
                    let length: CGFloat = tick == neutral ? 4.5 : tick.isMultiple(of: 5) ? 3.5 : 2
                    context.stroke(coreLine(CGPoint(x: x(tick), y: middle - length), CGPoint(x: x(tick), y: middle + length)),
                                   with: .color(theme.color(tick == neutral ? .contentSecondary : .coreMark,
                                                            opacity: active == nil ? 0.5 : 1)),
                                   lineWidth: tick == neutral ? 1.25 : 1 / displayScale)
                }
                if let active {
                    context.stroke(coreLine(CGPoint(x: x(active), y: middle - 4), CGPoint(x: x(active), y: middle + 5)),
                                   with: .color(tint), lineWidth: 2)
                    triangle(context, tip: CGPoint(x: x(active), y: middle - 3.5), dx: 2.5, dy: -3, color: tint)
                }
            }
            .frame(maxWidth: .infinity)
            .frame(height: 14)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(model.action.label)
        } else {
            let active = DeltaSpectrum.activeTick(for: model)
            VStack(spacing: 3) {
                HStack {
                    Text(spectrumLimit(model.min))
                    Spacer(minLength: 3)
                    if active == nil {
                        Text("Calibrating").fontWeight(.semibold).foregroundStyle(theme.color(.coreMeta))
                    } else if model.showsFocal {
                        GooseNumeral(value: model.format(value), unit: model.unit, type: .focal(31), spoken: "")
                    }
                    Spacer(minLength: 3)
                    Text(spectrumLimit(model.max))
                }
                .font(.footnote.monospacedDigit())
                .foregroundStyle(theme.color(.coreMeta))
                Canvas { context, size in
                    guard size.width > 0, size.height > 0 else { return }
                    let half = DeltaSpectrum.halfSpan
                    let pitch = size.width / CGFloat(half * 2 + 2)
                    let middle = size.height / 2
                    let scale = displayScale
                    func x(_ tick: Int) -> CGFloat { (floor((size.width / 2 + CGFloat(tick) * pitch) * scale) + 0.5) / scale }
                    if let active, active != 0 {
                        // The run from baseline to the value, so direction reads without colour.
                        context.stroke(coreLine(CGPoint(x: x(0), y: middle), CGPoint(x: x(active), y: middle)),
                                       with: .color(theme.color(.coreIndex, opacity: 0.45)), lineWidth: 3)
                    }
                    for tick in -half...half where tick != active {
                        let length: CGFloat = tick == 0 ? 8 : tick.isMultiple(of: 5) ? 6 : 3.5
                        context.stroke(coreLine(CGPoint(x: x(tick), y: middle - length), CGPoint(x: x(tick), y: middle + length)),
                                       with: .color(theme.color(tick == 0 ? .contentSecondary : .coreMark,
                                                                opacity: active == nil ? 0.5 : 1)),
                                       lineWidth: tick == 0 ? 1.25 : 1 / displayScale)
                    }
                    if let active {
                        context.stroke(coreLine(CGPoint(x: x(active), y: middle - 12), CGPoint(x: x(active), y: middle + 12)),
                                       with: .color(theme.color(.coreIndex)), lineWidth: 2)
                        triangle(context, tip: CGPoint(x: x(active), y: middle - 13), dx: 3.5, dy: -5,
                                 color: theme.color(.coreIndex))
                    }
                }
                .frame(maxWidth: 154).frame(height: 30)
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(model.action.label)
            .accessibilityValue(active == nil ? String(localized: "Calibrating")
                                : "\(model.format(value)) \(model.unit) relative to baseline")
        }
    }

    private func spectrumLimit(_ limit: Int64) -> String {
        let prefix = limit < 0 ? "−" : limit > 0 ? "+" : ""
        return prefix + limit.magnitude.formatted(.number)
    }

    private func stepOrb(_ direction: Int64) -> some View {
        let canStep = model.advanced(from: value, steps: direction) != value
        return GooseOrb(model: OrbSpec(kind: .action, glyph: direction < 0 ? .minus : .plus,
                                      action: CoreAction(model.action.id, direction < 0 ? "Decrease" : "Increase",
                                                         enabled: model.isEnabled && canStep))) { _ in
            step(direction)
        }
    }

    private func relativeDrag(pitch: CGFloat) -> some Gesture {
        DragGesture(minimumDistance: 3)
            .onChanged { gesture in
                guard model.isEnabled,
                      dragOrigin != nil || abs(gesture.translation.width) >= abs(gesture.translation.height) else { return }
                moved(-gesture.translation.width / pitch, pitch: pitch)
            }
            .onEnded { _ in resetDrag() }
    }

    /// `travel` is how many steps the finger has moved since it went down.
    private func moved(_ travel: CGFloat, pitch: CGFloat) {
        let origin = dragOrigin ?? model.value
        dragOrigin = origin
        let steps = Int64(travel.rounded())
        let next = model.advanced(from: origin, steps: steps)
        let atBound = (next == model.min && travel < Double(steps)) || (next == model.max && travel > Double(steps))
        dragRemainder = model.cyclic || !atBound ? (travel - Double(steps)) * pitch : 0
        adjust(to: next, dragging: true)
    }

    private func resetDrag() {
        dragOrigin = nil
        dragValue = nil
        dragRemainder = 0
    }

    private func step(_ direction: Int64) {
        adjust(to: model.advanced(from: value, steps: direction), dragging: false)
    }

    private func adjust(to next: Int64, dragging: Bool) {
        guard model.isEnabled, next != value, let event = model.action.event(.adjust(next)) else { return }
        let now = ProcessInfo.processInfo.systemUptime
        let elapsed = lastFeedback.map { Int64((now - $0) * 1000) } ?? 55
        if GooseMotion.detent(previous: value, next: next, elapsedMs: elapsed, enabled: model.feedback) {
            if GooseVibration.isOn { feedback.selectionChanged() }
            lastFeedback = now
        }
        if dragging { dragValue = next }
        send(event)
    }

    private func drawNeedle(_ context: GraphicsContext, x: CGFloat, start: CGFloat, end: CGFloat, mirrored: Bool) {
        let needle = theme.color(.coreNeedle)
        let x = (floor(x * displayScale) + 0.5) / displayScale
        context.stroke(coreLine(CGPoint(x: x, y: start), CGPoint(x: x, y: end)),
                       with: .color(needle), lineWidth: CoreInstrumentMetrics.needleWidth)
        triangle(context, tip: CGPoint(x: x, y: start + 6), dx: 5, dy: -6, color: needle)
        if mirrored { triangle(context, tip: CGPoint(x: x, y: end - 6), dx: 5, dy: 6, color: needle) }
    }

    private func triangle(_ context: GraphicsContext, tip: CGPoint, dx: CGFloat, dy: CGFloat, color: Color) {
        let path = Path { path in
            path.move(to: tip)
            path.addLine(to: CGPoint(x: tip.x - dx, y: tip.y + dy))
            path.addLine(to: CGPoint(x: tip.x + dx, y: tip.y + dy))
            path.closeSubpath()
        }
        context.fill(path, with: .color(color))
    }
}

enum GooseRulerMetrics {
    /// From one tick to the next.
    static let tickPitch: CGFloat = 10
    static let buttonSize: CGFloat = 52
    static let ticksHeight: CGFloat = 24
    /// Between the ticks and their labels.
    static let labelGap: CGFloat = 4
    static let markerWidth: CGFloat = 3
    /// The marker reaches this far over the ticks and under them, so it is 40 high.
    static let markerReach: CGFloat = 8
    /// A label nearer than this to the marker is not drawn.
    static let clearOfMarker: CGFloat = 6
    /// The ticks fade out over this much at both ends. Their labels do not.
    static let fade: CGFloat = 24

    /// The halo of a marker that says "here", on a ruler and in `GooseRangeTrack`.
    static let glowRadius: CGFloat = 10
    private static let glowOpacity = 0.45

    static func drawGlow(_ white: Color, at centre: CGPoint, in context: GraphicsContext) {
        let around = CGRect(x: centre.x - glowRadius, y: centre.y - glowRadius, width: 2 * glowRadius, height: 2 * glowRadius)
        context.fill(Path(ellipseIn: around),
                     with: .radialGradient(Gradient(colors: [white.opacity(glowOpacity), white.opacity(0)]), center: centre,
                                           startRadius: 0, endRadius: glowRadius))
    }
}

/// The drawing of the ruler: ticks that move under a white marker in the centre, and a round button at each end. Both
/// `GooseRuler` and the old `GooseScale` draw with it. It stands in this file because the widget target compiles the file
/// without the folder `Components`, so nothing here may call anything there.
///
/// Everything is counted in ticks from 0. `position` is `nil` while nothing is typed: then there is no marker.
struct GooseRulerFace<StepLabel: View>: View {
    let position: Double?
    let bounds: ClosedRange<Double>
    let enabled: Bool
    /// -1 is the button on the left, 1 the one on the right.
    let canStep: (Int) -> Bool
    let tickLabel: (Int) -> String
    /// Only for the old call.
    var centreLabel: String?
    let spokenLabel: String?
    let spokenValue: String
    let step: (Int) -> Void
    /// One tick, for VoiceOver.
    let adjust: (Int) -> Void
    /// How many ticks the finger has moved since it went down.
    let drag: (CGFloat) -> Void
    let dragEnded: () -> Void
    /// The words of a button, and whether it is on.
    @ViewBuilder let stepLabel: (Int, Bool) -> StepLabel

    @Environment(\.gooseTheme) private var theme
    @ScaledMetric(relativeTo: .caption) private var labelHeight: CGFloat = 16
    @GestureState private var touching = false
    @State private var sideways = false

    var body: some View {
        HStack(spacing: GooseSpacing.s12) {
            button(-1)
            Canvas { context, size in draw(context, size) }
                .frame(height: max(GooseRulerMetrics.buttonSize, labelsAt + labelHeight))
                .contentShape(Rectangle())
                .simultaneousGesture(dragging, including: enabled ? .all : .none)
                .onChange(of: touching) { _, isTouching in
                    // Also when the system took the finger away.
                    if !isTouching {
                        sideways = false
                        dragEnded()
                    }
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text(verbatim: spokenLabel ?? ""))
                .accessibilityValue(Text(verbatim: spokenValue))
                .accessibilityAdjustableAction { direction in
                    guard enabled else { return }
                    switch direction {
                    case .increment: adjust(1)
                    case .decrement: adjust(-1)
                    @unknown default: break
                    }
                }
            button(1)
        }
    }

    /// Under the ticks. A label in the centre stands clear of the marker.
    private var labelsAt: CGFloat {
        GooseRulerMetrics.markerReach + GooseRulerMetrics.ticksHeight + GooseRulerMetrics.labelGap
            + (centreLabel == nil ? 0 : GooseRulerMetrics.markerReach)
    }

    /// A finger that starts up or down scrolls the sheet.
    private var dragging: some Gesture {
        DragGesture(minimumDistance: 3)
            .updating($touching) { _, state, _ in state = true }
            .onChanged { gesture in
                guard sideways || abs(gesture.translation.width) >= abs(gesture.translation.height) else { return }
                sideways = true
                drag(-gesture.translation.width / GooseRulerMetrics.tickPitch)
            }
    }

    private func button(_ direction: Int) -> some View {
        let on = enabled && canStep(direction)
        return Button { step(direction) } label: {
            stepLabel(direction, on)
                .padding(.horizontal, GooseSpacing.s4)
                .frame(minWidth: GooseRulerMetrics.buttonSize, minHeight: GooseRulerMetrics.buttonSize)
                .background(theme.color(on ? .pressed : .raised), in: Capsule())
                .contentShape(Capsule())
        }
        .buttonStyle(GoosePressButtonStyle())
        .disabled(!on)
    }

    private func draw(_ context: GraphicsContext, _ size: CGSize) {
        let centre = size.width / 2, at = position ?? bounds.lowerBound
        // Far past any amount, and still exact.
        guard size.width > 0, at.isFinite, abs(at) < 1e12, bounds.lowerBound.isFinite, bounds.upperBound.isFinite else { return }
        let half = Double(centre / GooseRulerMetrics.tickPitch)
        let first = max((at - half).rounded(.up), bounds.lowerBound.rounded(.up))
        let last = min((at + half).rounded(.down), bounds.upperBound.rounded(.down))
        let middle = GooseRulerMetrics.markerReach + GooseRulerMetrics.ticksHeight / 2
        let labelY = labelsAt + labelHeight / 2

        func resolved(_ text: String, _ role: GooseColorRole) -> GraphicsContext.ResolvedText {
            context.resolve(Text(verbatim: text).font(GooseFonts.font(.axis)).foregroundStyle(theme.color(role)))
        }
        // Nothing in it but the marker, or the label in the centre.
        let clear = GooseRulerMetrics.markerWidth / 2 + GooseRulerMetrics.clearOfMarker
        var taken: ClosedRange<CGFloat>? = position == nil ? nil : (centre - clear)...(centre + clear)
        if let centreLabel {
            let text = resolved(centreLabel, .textPrimary)
            let wide = text.measure(in: size).width
            context.draw(text, at: CGPoint(x: centre, y: labelY))
            let room = wide / 2 + 2 * GooseRulerMetrics.labelGap
            taken = (centre - room)...(centre + room)
        }
        if first <= last {
            for index in Int(first)...Int(last) {
                let x = centre + CGFloat(Double(index) - at) * GooseRulerMetrics.tickPitch
                let large = index.isMultiple(of: 5)
                let height: CGFloat = index.isMultiple(of: 10) ? 18 : large ? 14 : 10
                context.stroke(coreLine(CGPoint(x: x, y: middle - height / 2), CGPoint(x: x, y: middle + height / 2)),
                               with: .color(theme.color(large && enabled ? .textSecondary : .textTertiary,
                                                        opacity: min(1, max(0, Double(min(x, size.width - x) / GooseRulerMetrics.fade))))),
                               lineWidth: large ? 1.5 : 1)
                guard index.isMultiple(of: 10) else { continue }
                // A label is there whole or not at all. It does not fade.
                let text = resolved(tickLabel(index), .textTertiary)
                let wide = text.measure(in: size).width
                guard x - wide / 2 >= 0, x + wide / 2 <= size.width,
                      taken.map({ x + wide / 2 < $0.lowerBound || x - wide / 2 > $0.upperBound }) ?? true else { continue }
                context.draw(text, at: CGPoint(x: x, y: labelY))
            }
        }
        if position != nil {
            // It says "here", as the marker of a range track does, and has its halo.
            if enabled { GooseRulerMetrics.drawGlow(theme.color(.nowBeam), at: CGPoint(x: centre, y: middle), in: context) }
            let marker = CGRect(x: centre - GooseRulerMetrics.markerWidth / 2, y: 0, width: GooseRulerMetrics.markerWidth,
                                height: GooseRulerMetrics.ticksHeight + 2 * GooseRulerMetrics.markerReach)
            context.fill(Path(roundedRect: marker, cornerRadius: GooseRulerMetrics.markerWidth / 2),
                         with: .color(theme.color(enabled ? .nowBeam : .textTertiary)))
        }
    }
}

private extension ScaleSpec.Clock.Resolution {
    var requiresChoice: Bool {
        if case .chooseOffset = self { return true }
        return false
    }
}

private struct ScaleAccessibility: ViewModifier {
    let model: ScaleSpec
    let value: Int64
    let adjust: (Int64) -> Void

    func body(content: Content) -> some View {
        content.accessibilityElement(children: .ignore)
            .accessibilityLabel(model.action.label)
            .accessibilityValue("\(model.format(value)) \(model.unit)")
            .accessibilityAdjustableAction { direction in
                switch direction {
                case .increment: adjust(1)
                case .decrement: adjust(-1)
                @unknown default: break
                }
            }
    }
}
#endif
