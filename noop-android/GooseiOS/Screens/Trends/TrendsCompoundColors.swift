import GooseAppState
import GooseBiohack
import SwiftUI

/// One tint per compound for every Trends instrument (Trends exposure ribbon, its legend, Aligned Nights, Night
/// Breakdown, Recovery, Stress and the Doses overlay). The tint is the colour of the compound's place in the store
/// (`GooseCompoundTints`), so the legend dot and the curve read the same RGB here and on Today and Journal. Every fifth
/// compound shares a colour, which is why every chip, readout and caption also names its compound.
enum TrendsCompoundColors {
    /// The key a compound is coloured and de-duplicated by: its catalogue id when known, else its canonical id.
    static func key(_ id: String) -> String {
        PkCompoundCatalog.findByIdOrAlias(id)?.id ?? DoseDueSlots.canonicalCompoundId(id)
    }

    /// Unique compound keys in first-seen order.
    static func unique(_ ids: [String]) -> [String] {
        var seen = Set<String>()
        var out: [String] = []
        for id in ids.map(key) where !id.isEmpty && seen.insert(id).inserted { out.append(id) }
        return out
    }

    /// Tints for `ids`. Assignment depends only on the set of ids and the bundle's slots, so the 21d and 90d views,
    /// the legend and every card that receives the same history give a compound the same tint.
    static func assign(_ ids: [String], slots: [String: Int]) -> [String: GooseSeriesTint] {
        GooseCompoundTints.assign(unique(ids), slots: slots)
    }

    static func role(_ id: String, in roles: [String: GooseSeriesTint]) -> GooseSeriesTint {
        roles[key(id)] ?? GooseCompoundTints.unplaced
    }

    /// The short display name, the catalogue name when there is no short one, and never a raw `snake_case` id.
    static func name(_ id: String) -> String {
        let key = key(id)
        let short = GooseAppModel.compoundShortName(key)
        if short != key { return short }
        let full = GooseAppModel.compoundName(key)
        if full != key { return full }
        let words = key.split(separator: "_").map(String.init)
        guard let first = words.first else { return key }
        return ([first.prefix(1).uppercased() + first.dropFirst()] + words.dropFirst()).joined(separator: " ")
    }
}

/// Wrapping chips that lay out every compound on as many rows as it takes: nothing is clipped, nothing is truncated
/// behind a `•••`, and twelve compounds stay twelve readable names.
struct TrendsFlowLayout: Layout {
    var spacing: CGFloat = 6

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let rows = arrange(width: proposal.width ?? .infinity, subviews: subviews)
        let height = rows.reduce(0) { $0 + $1.height } + spacing * CGFloat(max(0, rows.count - 1))
        let width = rows.map(\.width).max() ?? 0
        return CGSize(width: proposal.width ?? width, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var y = bounds.minY
        for row in arrange(width: bounds.width, subviews: subviews) {
            var x = bounds.minX
            for index in row.indices {
                let size = subviews[index].sizeThatFits(ProposedViewSize(width: bounds.width, height: nil))
                subviews[index].place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(width: min(size.width, bounds.width), height: size.height))
                x += min(size.width, bounds.width) + spacing
            }
            y += row.height + spacing
        }
    }

    private struct Row {
        var indices: [Int] = []
        var width: CGFloat = 0
        var height: CGFloat = 0
    }

    private func arrange(width: CGFloat, subviews: Subviews) -> [Row] {
        var rows: [Row] = []
        var current = Row()
        for index in subviews.indices {
            let size = subviews[index].sizeThatFits(ProposedViewSize(width: width.isFinite ? width : nil, height: nil))
            let itemWidth = width.isFinite ? min(size.width, width) : size.width
            let next = current.indices.isEmpty ? itemWidth : current.width + spacing + itemWidth
            if !current.indices.isEmpty, width.isFinite, next > width {
                rows.append(current)
                current = Row()
            }
            current.width = current.indices.isEmpty ? itemWidth : current.width + spacing + itemWidth
            current.height = max(current.height, size.height)
            current.indices.append(index)
        }
        if !current.indices.isEmpty { rows.append(current) }
        return rows
    }
}

/// The compound selector and legend in one: a dot in the compound's role (filled when drawn, hollow when hidden), its
/// name, and an optional quiet note (`no 21d series`). Tapping toggles whether the compound is drawn.
struct TrendsCompoundLegend: View {
    let compoundIds: [String]
    let roles: [String: GooseSeriesTint]
    @Binding var hidden: Set<String>
    var focusedCompoundId: String? = nil
    var onFocus: ((String) -> Void)? = nil
    var note: (String) -> String? = { _ in nil }
    var identifierPrefix = "door3.compound"
    /// One caption-size row that scrolls sideways, for a card whose data must read louder than its legend. Every chip
    /// stays (a toggle each); off, the chips wrap onto as many rows as they need.
    var singleRow = false

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        Group {
            if singleRow {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) { chips }
                }
            } else {
                TrendsFlowLayout(spacing: 6) { chips }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(identifierPrefix)
    }

    private var chips: some View {
        ForEach(compoundIds, id: \.self) { id in chip(id) }
    }

    private func chip(_ id: String) -> some View {
        let canonicalFocus = focusedCompoundId.map(TrendsCompoundColors.key)
        let shown = onFocus != nil
            ? (canonicalFocus == nil || canonicalFocus == TrendsCompoundColors.key(id))
            : !hidden.contains(id)
        let role = TrendsCompoundColors.role(id, in: roles)
        let dot: CGFloat = singleRow ? 7 : 9
        return Button {
            if let onFocus {
                onFocus(id)
            } else if shown {
                hidden.insert(id)
            } else {
                hidden.remove(id)
            }
        } label: {
            HStack(spacing: singleRow ? 5 : 6) {
                Circle()
                    .fill(shown ? theme.color(role) : .clear)
                    .overlay(Circle().strokeBorder(theme.color(role), lineWidth: 1.5))
                    .frame(width: dot, height: dot)
                    .accessibilityHidden(true)
                if singleRow {
                    Text(TrendsCompoundColors.name(id))
                        .gooseType(.caption, color: shown ? .contentPrimary : .contentTertiary)
                        .fixedSize()
                } else {
                    Text(TrendsCompoundColors.name(id))
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(theme.color(shown ? .contentPrimary : .contentTertiary))
                        .fixedSize()
                }
                if let text = note(id) {
                    Text(text).font(.caption2.monospacedDigit())
                        .foregroundStyle(theme.color(.contentTertiary))
                        .fixedSize()
                }
            }
            .padding(.horizontal, singleRow ? 8 : 10)
            .frame(minHeight: singleRow ? 30 : 36)
            .background(Capsule().fill(theme.color(shown ? .surfaceDockActive : .surfaceSlab)))
            .overlay(Capsule().strokeBorder(theme.color(.surfaceHairlineRim), lineWidth: GooseSpacing.surfaceHairlineWidth))
            .contentShape(Capsule())
            .modifier(CompactChipHitArea(enabled: singleRow))
        }
        .buttonStyle(GoosePressButtonStyle(scale: 0.97))
        .accessibilityLabel(TrendsCompoundColors.name(id))
        .accessibilityValue(shown ? "Shown" : "Hidden")
        .accessibilityAddTraits(shown ? .isSelected : [])
        .accessibilityIdentifier("\(identifierPrefix).\(id)")
    }
}

/// A compact chip keeps its 30 pt capsule but takes touches over a full touch target around it.
private struct CompactChipHitArea: ViewModifier {
    let enabled: Bool

    @ViewBuilder
    func body(content: Content) -> some View {
        if enabled {
            content
                .frame(minWidth: GooseSpacing.touchTarget, minHeight: GooseSpacing.touchTarget)
                .contentShape(Rectangle())
        } else {
            content
        }
    }
}
