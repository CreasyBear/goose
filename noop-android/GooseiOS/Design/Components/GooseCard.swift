import GooseAppState
import GooseBiohack
import SwiftUI

/// Something the user must do or fix, and nothing else. The twin of `GooseCard.kt`.
///
/// - `status`: a word or two behind a middle mark, straight under the title: `Overdue since 21:00`.
/// - `lines`: what the card is about, under the title: `Due since 21:30`, or why a page did not load.
/// - `rows`: what the user picks from or checks, such as a dose and its `GooseVialRow`.
/// - `saved`: what a button here will do, straight above the buttons: `Saves both as taken now, 21:35, site not recorded`.
///   A due dose that this card stands in front of is named in its last line: `Also due: 250 µg BPC-157, since 21:30`.
/// - `buttons`: one or two, the main one last.
/// - `working`: a write runs. See `GooseButtonPair`.
struct GooseCard<Rows: View>: View {
    private let title: String
    private let status: String?
    private let lines: [String]
    private let buttons: [GooseSheetButton]
    private let saved: [String]
    private let working: Bool
    private let rows: () -> Rows

    @Environment(\.gooseCoreTheme) private var theme

    init(title: String, status: String? = nil, lines: [String] = [], buttons: [GooseSheetButton], saved: [String] = [],
         working: Bool = false, @ViewBuilder rows: @escaping () -> Rows) {
        self.title = title
        self.status = status
        self.lines = lines
        self.buttons = buttons
        self.saved = saved
        self.working = working
        self.rows = rows
    }

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s16) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                GooseText(title, role: .rowTitle)
                    .accessibilityAddTraits(.isHeader)
                if let status {
                    HStack(alignment: .top, spacing: GooseSpacing.s8) {
                        GooseToneDot(tone: .middle, role: .body)
                        GooseText(status, role: .body, color: .textPrimary)
                    }
                    .accessibilityElement(children: .combine)
                }
                ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                    GooseText(line, role: .body)
                }
            }
            if Rows.self != EmptyView.self {
                VStack(alignment: .leading, spacing: 0) { rows() }
            }
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                if !saved.isEmpty { GooseSavedLines(lines: saved) }
                GooseButtonPair(buttons: buttons, working: working)
            }
        }
        .padding(GooseSpacing.s16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(theme.color(.raised))
        .clipShape(RoundedRectangle(cornerRadius: GooseRadius.cardCorner, style: .continuous))
        .accessibilityElement(children: .contain)
    }
}

extension GooseCard where Rows == EmptyView {
    init(title: String, status: String? = nil, lines: [String] = [], buttons: [GooseSheetButton], saved: [String] = [],
         working: Bool = false) {
        self.init(title: title, status: status, lines: lines, buttons: buttons, saved: saved, working: working,
                  rows: { EmptyView() })
    }
}

/// Under an injected dose on a card: which vial it is drawn from, and what to draw. It opens the Vial pane. The twin of
/// `GooseVialRow` in `GooseCard.kt`.
///
/// It takes a whole `GooseDraw`, so units cannot stand here without their vial and its strength.
///
/// - `draw`: `nil` while the user has to choose. The row then says `Choose a vial` and shows no units.
/// - `canBeUsed`: how many vials can give this dose. With more than one, a chosen vial says `chosen from 2`, so it never
///   looks as if there was no choice.
/// - `reason`: why there is no vial, under `No vial`: `Vial B has expired, use by Mon 14 Dec`.
struct GooseVialRow: View {
    private static var height: CGFloat { 52 }

    let draw: GooseDraw?
    let canBeUsed: Int
    var reason: String?
    let open: () -> Void

    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let given = shown
        Button(action: open) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                HStack(spacing: GooseSpacing.s12) {
                    if typeSize.isLargerThanTwoSteps {
                        VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                            vial(given)
                            if let given { units(given, alignment: .leading) }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    } else {
                        vial(given).frame(maxWidth: .infinity, alignment: .leading)
                        if let given { units(given, alignment: .trailing).layoutPriority(1) }
                    }
                    GooseReadingChevron(opens: true)
                }
                // On a line of its own, so it never pushes the strength out.
                if let problem = given?.problem {
                    HStack(alignment: .top, spacing: GooseSpacing.s8) {
                        GooseToneDot(tone: .middle, role: .detail)
                        GooseText(problem, role: .detail, color: .textPrimary)
                    }
                }
            }
            .padding(.vertical, GooseSpacing.s4)
            .frame(maxWidth: .infinity, minHeight: Self.height, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(GooseCardRowPress())
    }

    /// `nil` while there is a choice to make. With no vial that can be used the formatter says so.
    private var shown: GooseDraw? {
        if let draw { return draw }
        return canBeUsed > 0 ? nil : GooseFormatter.draw(units: nil, milliliters: nil, vial: nil, strength: nil)
    }

    private func vial(_ shown: GooseDraw?) -> some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s4) {
            GooseText(shown?.vial ?? "Choose a vial", role: .rowTitle)
            if let line = under(shown) { GooseText(line, role: .detail) }
        }
    }

    private func under(_ shown: GooseDraw?) -> String? {
        guard let shown else { return GooseFormatter.canBeUsed(canBeUsed) }
        guard let strength = shown.strength else { return reason }
        return GooseFormatter.chosenFrom(strength, vials: canBeUsed)
    }

    private func units(_ shown: GooseDraw, alignment: HorizontalAlignment) -> some View {
        VStack(alignment: alignment, spacing: GooseSpacing.s4) {
            GooseText(shown.value, role: .rowTitle)
            GooseText(shown.line, role: .detail)
        }
        .multilineTextAlignment(alignment == .trailing ? .trailing : .leading)
    }
}

/// A row of a card under a finger: the next surface up, across the full width of the card.
private struct GooseCardRowPress: ButtonStyle {
    @Environment(\.gooseCoreTheme) private var theme

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background {
                if configuration.isPressed {
                    theme.color(.pressed).padding(.horizontal, -GooseSpacing.s16)
                }
            }
    }
}
