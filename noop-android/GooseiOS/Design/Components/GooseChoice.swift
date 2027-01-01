import GooseAppState
import SwiftUI

/// One thing to choose in a `GooseChoice`.
struct GooseChoiceOption: Identifiable, Hashable, Sendable {
    let id: String
    let label: String
    let enabled: Bool

    init(id: String, label: String, enabled: Bool = true) {
        self.id = id
        self.label = label
        self.enabled = enabled
    }
}

enum GooseChoiceLayout: Hashable, Sendable {
    /// From the left, 24 apart.
    case tabs
    /// Four or five are spread over the width. Two or three start at the left, 24 apart, so they read as one control.
    case range
}

/// Text with a line 2 thick under the chosen one, 44 high. The only control for tabs and ranges, five at most. A yes or no
/// is a `GooseAnswer`. The twin of `GooseChoice.kt`.
///
/// Options that do not fit beside each other go on to a next line, and then nothing is spread: every line starts at the left,
/// 24 apart. A label is never cut.
///
/// Each is laid out as wide as its word, so 24 stand between the words and the first word stands on the margin. Its tap area
/// reaches 12 further on both sides: to the middle of a gap, and at an outer side into the margin.
struct GooseChoice: View {
    /// The height, and the least a finger needs both ways.
    private static let height: CGFloat = 44
    private static let reach: CGFloat = 12
    private static let lineWidth: CGFloat = 2

    @Environment(\.gooseCoreTheme) private var theme

    let options: [GooseChoiceOption]
    let selected: String?
    var layout = GooseChoiceLayout.tabs
    let select: (String) -> Void

    var body: some View {
        GooseChoiceLine(spreads: spreads) {
            ForEach(options) { option in item(option) }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .contain)
    }

    private var spreads: Bool { layout == .range && options.count > 3 }

    private func item(_ option: GooseChoiceOption) -> some View {
        let chosen = option.id == selected
        return Button { select(option.id) } label: {
            // No line limit: the label wraps.
            GooseText(option.label, role: .choice, color: ink(option, chosen: chosen))
                .padding(.vertical, GooseSpacing.s8)
                .overlay(alignment: .bottom) {
                    if chosen { Rectangle().fill(theme.color(.textPrimary)).frame(height: Self.lineWidth) }
                }
                .frame(minHeight: Self.height)
                .padding(.horizontal, Self.reach)
                .contentShape(Rectangle())
                .padding(.horizontal, -Self.reach)
        }
        .buttonStyle(GoosePressStyle())
        .disabled(!option.enabled)
        .accessibilityAddTraits(chosen ? .isSelected : [])
        .accessibilityIdentifier(option.id)
    }

    private func ink(_ option: GooseChoiceOption, chosen: Bool) -> GooseColorRole {
        guard option.enabled else { return .textTertiary }
        return chosen ? .textPrimary : .textSecondary
    }
}

/// The options side by side, on a next line when they do not fit.
private struct GooseChoiceLine: Layout {
    private static let gap: CGFloat = GooseSpacing.s24

    let spreads: Bool

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let limit = proposal.width ?? .infinity
        let rows = arranged(subviews, limit: limit)
        let widest = rows.map(\.width).max() ?? 0
        return CGSize(width: spreads && limit.isFinite ? max(limit, widest) : widest, height: rows.map(\.height).reduce(0, +))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var y = bounds.minY
        let rows = arranged(subviews, limit: bounds.width)
        for row in rows {
            var gap = Self.gap
            if spreads && rows.count == 1 && row.items.count > 1 {
                gap += max(0, bounds.width - row.width) / CGFloat(row.items.count - 1)
            }
            var x = bounds.minX
            for item in row.items {
                subviews[item.index].place(at: CGPoint(x: x, y: y + (row.height - item.size.height) / 2), anchor: .topLeading,
                                           proposal: ProposedViewSize(item.size))
                x += item.size.width + gap
            }
            y += row.height
        }
    }

    private struct Row {
        var items: [(index: Int, size: CGSize)] = []
        var width: CGFloat = 0
        var height: CGFloat = 0
    }

    private func arranged(_ subviews: Subviews, limit: CGFloat) -> [Row] {
        var rows: [Row] = []
        for (index, view) in subviews.enumerated() {
            var size = view.sizeThatFits(.unspecified)
            if size.width > limit { size = view.sizeThatFits(ProposedViewSize(width: limit, height: nil)) }
            if let last = rows.last, last.width + Self.gap + size.width <= limit {
                rows[rows.count - 1].items.append((index, size))
                rows[rows.count - 1].width += Self.gap + size.width
                rows[rows.count - 1].height = max(last.height, size.height)
            } else {
                rows.append(Row(items: [(index, size)], width: size.width, height: size.height))
            }
        }
        return rows
    }
}
