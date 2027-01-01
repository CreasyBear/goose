import GooseAppState
import GooseBiohack
import SwiftUI

/// A count: round minus and plus, 44, with the Value between them in 56. The twin of `GooseStepper.kt`.
///
/// - Not set (`nil`) is a dash with no reason beside it, because the control itself asks. It is never 0. The first tap on
///   plus gives the first step.
/// - Minus is off at the lowest value, and while nothing is set.
/// - A tap saves at once.
/// - Never for a dose. A dose has the ruler.
///
/// A screen reader has it as one control that goes up and down, and says `spoken`, then the count.
struct GooseStepper: View {
    /// The round buttons, and the least a finger needs both ways.
    private static let button: CGFloat = 44
    private static let valueWidth: CGFloat = 56
    static let notAnswered = "not answered"

    @Environment(\.gooseCoreTheme) private var theme

    let count: Int?
    let lowest: Int
    var step = 1
    var unit: String?
    let spoken: String
    var enabled = true
    let change: (Int) -> Void

    var body: some View {
        HStack(spacing: 0) {
            round(.minus, to: less)
            value
                .multilineTextAlignment(.center)
                .frame(minWidth: Self.valueWidth)
            round(.plus, to: more)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: spoken))
        .accessibilityValue(Text(verbatim: readout?.spoken ?? Self.notAnswered))
        .accessibilityAdjustableAction { direction in
            guard enabled else { return }
            switch direction {
            case .increment: change(more)
            case .decrement: if let less { change(less) }
            @unknown default: break
            }
        }
    }

    /// Nothing at the lowest value, and while nothing is set.
    private var less: Int? { count.flatMap { $0 > lowest ? max(lowest, $0 - step) : nil } }
    private var more: Int { count.map { $0 + step } ?? max(lowest, step) }
    private var readout: GooseReadout? { count.map { GooseReadout(parts: [GooseReadoutPart(number: String($0), unit: unit)]) } }

    @ViewBuilder private var value: some View {
        if let readout {
            GooseText(readout, role: .value, color: enabled ? nil : .textTertiary)
        } else {
            GooseText(GooseFormatter.noValue, role: .value, color: .textTertiary)
        }
    }

    private func round(_ icon: GooseIcon, to next: Int?) -> some View {
        let active = enabled && next != nil
        return Button { if let next { change(next) } } label: {
            GooseIconView(icon: icon, color: active ? .textPrimary : .textTertiary)
                .frame(width: Self.button, height: Self.button)
                .background(theme.color(.raised), in: Circle())
                .contentShape(Circle())
        }
        .buttonStyle(GoosePressStyle())
        .disabled(!active)
    }
}
