import GooseAppState
import GooseBiohack
import SwiftUI
import UIKit

/// Changes an amount with a finger. The twin of `GooseRuler.kt`: same name, same parameters.
///
/// Ticks under a white marker, and two round buttons that show their step and its unit: `−25 mg`, `+25 mg`. The figure above
/// it shows the value, so the ruler does not.
///
/// - `value`: `nil` while nothing is typed. Then there is no marker, minus is off, and plus gives the first step.
/// - `tick`: what one tick is. A drag ends on a tick. A value between two ticks, such as a typed one, stays as it is until
///   the finger has moved by half a tick.
/// - `buttonStep`: what a button adds or takes, from the value as it is.
/// - `unit`: the sign after the step, for `GooseFormatter.step`. The value's own unit comes with `format`.
/// - `format`: a formatter function that gives the whole readout of a value in `unit`, such as an amount. The spoken value is all
///   of it. Under the ticks stands its number alone, "0.2", because the buttons and the figure have the unit.
/// - `spoken`: what it changes, for VoiceOver.
/// - `change`: called at every tick, so that the figure, the plot and the save button change together with it.
struct GooseRuler: View {
    private let value: Double?
    private let tick: Double
    private let buttonStep: Double
    private let range: ClosedRange<Double>
    private let unit: String
    private let format: (Double) -> GooseReadout
    private let enabled: Bool
    private let spoken: String?
    private let change: (Double) -> Void

    /// The value when the finger went down.
    @State private var origin: Double?
    /// Where the ruler is while a finger is on it, in ticks.
    @State private var position: Double?
    @State private var lastFeedback: TimeInterval?
    @State private var feedback = UISelectionFeedbackGenerator()

    init(value: Double?, tick: Double, buttonStep: Double, range: ClosedRange<Double>, unit: String,
         format: @escaping (Double) -> GooseReadout, enabled: Bool = true, spoken: String? = nil,
         change: @escaping (Double) -> Void) {
        self.value = value.flatMap { $0.isFinite ? $0 : nil }
        self.tick = tick.isFinite && tick > 0 ? tick : 1
        self.buttonStep = buttonStep
        self.range = range
        self.unit = unit
        self.format = format
        self.enabled = enabled
        self.spoken = spoken
        self.change = change
    }

    var body: some View {
        GooseRulerFace(
            position: position ?? value.map { $0 / tick },
            bounds: range.lowerBound / tick...range.upperBound / tick,
            enabled: enabled,
            canStep: { stepped($0) != nil },
            tickLabel: { format(onTick(Double($0))).parts.first?.number ?? "" },
            spokenLabel: spoken,
            spokenValue: value.map { format($0).spoken } ?? gooseSpokenForm(GooseFormatter.noValue),
            step: { direction in if let next = stepped(direction) { change(next) } },
            adjust: { direction in
                let from = (value ?? range.lowerBound) / tick
                // The next tick, also from between two.
                move(to: onTick(direction > 0 ? (from + 1e-9).rounded(.down) + 1 : (from - 1e-9).rounded(.up) - 1))
            },
            drag: { dragged($0) },
            dragEnded: {
                origin = nil
                position = nil
            }
        ) { direction, on in
            let step = GooseFormatter.step(Double(direction) * buttonStep, unit: unit)
            VStack(spacing: 0) {
                // The number over its unit: side by side they are wider than the button.
                ForEach(Array(step.parts.enumerated()), id: \.offset) { _, part in
                    GooseText(part.number, role: .choice, color: on ? .textPrimary : .textTertiary).fixedSize()
                    if let unit = part.unit {
                        GooseText(unit, role: .detail, color: on ? .textSecondary : .textTertiary).fixedSize()
                    }
                }
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(Text(verbatim: step.spoken))
        }
    }

    /// What a button gives, or `nil` at the end of the range.
    private func stepped(_ direction: Int) -> Double? {
        guard let value else { return direction > 0 ? clamped(buttonStep) : nil }
        let next = clamped(Self.exact(Self.decimal(value) + Decimal(direction) * Self.decimal(buttonStep)))
        return next == value ? nil : next
    }

    private func dragged(_ ticks: CGFloat) {
        let from = origin ?? value ?? range.lowerBound
        origin = from
        let goal = min(range.upperBound / tick, max(range.lowerBound / tick, from / tick + Double(ticks)))
        position = goal
        // A finger that has not moved by half a tick changes nothing.
        if abs(ticks) >= 0.5 {
            move(to: onTick(goal.rounded()))
        } else if let value, value != from {
            move(to: from)
        }
    }

    private func move(to next: Double) {
        guard next != value else { return }
        let now = ProcessInfo.processInfo.systemUptime
        let elapsed = lastFeedback.map { Int64((now - $0) * 1000) } ?? 55
        if GooseMotion.detent(previous: 0, next: 1, elapsedMs: elapsed, enabled: true) {
            if GooseVibration.isOn { feedback.selectionChanged() }
            lastFeedback = now
        }
        change(next)
    }

    /// The value at a tick, counted from 0, and never outside the range.
    private func onTick(_ index: Double) -> Double { clamped(Self.exact(Self.decimal(index) * Self.decimal(tick))) }

    private func clamped(_ value: Double) -> Double { min(range.upperBound, max(range.lowerBound, value)) }

    /// Sums are made on the digits the user sees: 0.1 and 0.2 is 0.3, not 0.30000000000000004. An amount is shown with all
    /// its digits.
    private static func decimal(_ value: Double) -> Decimal { Decimal(string: "\(value)", locale: nil) ?? 0 }
    private static func exact(_ value: Decimal) -> Double { Double("\(value)") ?? 0 }
}
