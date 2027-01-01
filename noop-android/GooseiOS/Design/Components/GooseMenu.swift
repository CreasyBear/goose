import GooseAppState
import SwiftUI

/// One choice in a `GooseMenu`.
struct GooseMenuRow: Identifiable, Hashable, Sendable {
    let id: String
    /// The choice: "mg", "Amount not recorded".
    let title: String
    /// What choosing it will do: "Clears the amount", "Saves the dose with no number".
    let detail: String?
    /// What it gives, at the right: the amount in that unit.
    let trailing: String?
    let chosen: Bool

    init(id: String, title: String, detail: String? = nil, trailing: String? = nil, chosen: Bool) {
        self.id = id
        self.title = title
        self.detail = detail
        self.trailing = trailing
        self.chosen = chosen
    }
}

/// Short choices that one word names, such as a unit. Six at most. The twin of `GooseMenu.kt`.
///
/// It opens under the control it belongs to, and above it when there is no room under it. It never covers it. The current
/// choice has a check. A tap calls `select`, then `dismiss`; a tap beside the menu only `dismiss`.
///
/// `anchor` is the control's frame on the screen: put `gooseMenuAnchor` on the control. The menu itself goes over the whole
/// page or sheet, as an overlay, so that a tap anywhere closes it.
///
/// Never for a vial: that choice needs the dose, the draw and a date, so it is the Vial pane. Never for navigation.
struct GooseMenu: View {
    private static let rowHeight: CGFloat = 48
    private static let check: CGFloat = 20

    @Environment(\.gooseCoreTheme) private var theme

    let rows: [GooseMenuRow]
    let anchor: CGRect
    let select: (String) -> Void
    let dismiss: () -> Void

    var body: some View {
        GeometryReader { space in
            let page = space.frame(in: .global)
            ZStack(alignment: .topLeading) {
                Color.clear
                    .contentShape(Rectangle())
                    .onTapGesture(perform: dismiss)
                    .accessibilityHidden(true)
                GooseMenuPlace(anchor: anchor.offsetBy(dx: -page.minX, dy: -page.minY)) {
                    ViewThatFits(in: .vertical) {
                        list
                        ScrollView { list }
                    }
                    .background(theme.color(.pressed))
                    .clipShape(RoundedRectangle(cornerRadius: GooseRadius.cardCorner, style: .continuous))
                    .shadow(color: theme.color(.page, opacity: 0.5), radius: GooseSpacing.s16, y: GooseSpacing.s8)
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("goose.menu")
        .accessibilityAddTraits(.isModal)
        .accessibilityAction(.escape, dismiss)
    }

    private var list: some View {
        VStack(alignment: .leading, spacing: 0) {
            ForEach(rows) { row in
                Button {
                    select(row.id)
                    dismiss()
                } label: {
                    face(row)
                }
                .buttonStyle(GooseMenuPress())
                .accessibilityIdentifier("goose.menu.\(row.id)")
                .accessibilityAddTraits(row.chosen ? .isSelected : [])
            }
        }
    }

    private func face(_ row: GooseMenuRow) -> some View {
        HStack(spacing: GooseSpacing.s12) {
            ZStack { if row.chosen { GooseIconView(icon: .check, size: Self.check) } }
                .frame(minWidth: Self.check)
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                // No line limit: both wrap.
                GooseText(row.title, role: .rowTitle)
                if let detail = row.detail { GooseText(detail, role: .detail) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if let trailing = row.trailing { GooseText(trailing, role: .body) }
        }
        .padding(.horizontal, GooseSpacing.s16)
        .padding(.vertical, GooseSpacing.s8)
        .frame(minHeight: Self.rowHeight)
        .contentShape(Rectangle())
    }
}

private struct GooseMenuPress: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View { Pressed(configuration: configuration) }

    private struct Pressed: View {
        @Environment(\.gooseCoreTheme) private var theme

        let configuration: ButtonStyleConfiguration

        var body: some View {
            configuration.label.background { if configuration.isPressed { theme.color(.line) } }
        }
    }
}

/// Puts the menu 8 under its control, or 8 above it, and 20 clear of the sides. With no room for all of it on either side it
/// takes the larger one and scrolls.
private struct GooseMenuPlace: Layout {
    private static let gap: CGFloat = GooseSpacing.s8
    private static let margin: CGFloat = GooseSpacing.pageMargin

    let anchor: CGRect

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        proposal.replacingUnspecifiedDimensions(by: .zero)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard let menu = subviews.first else { return }
        let widest = max(0, bounds.width - 2 * Self.margin)
        let width = min(max(menu.sizeThatFits(.unspecified).width, anchor.width), widest)
        let under = bounds.height - anchor.maxY - Self.gap - Self.margin
        let above = anchor.minY - Self.gap - Self.margin
        let whole = menu.sizeThatFits(ProposedViewSize(width: width, height: nil)).height
        let opensUnder = whole <= under || under >= above
        let size = CGSize(width: width, height: min(whole, max(0, opensUnder ? under : above)))
        let x = min(max(anchor.minX, Self.margin), max(Self.margin, bounds.width - Self.margin - width))
        let rawY = opensUnder ? anchor.maxY + Self.gap : anchor.minY - Self.gap - size.height
        let y = min(max(rawY, Self.margin), max(Self.margin, bounds.height - Self.margin - size.height))
        menu.place(at: CGPoint(x: bounds.minX + x, y: bounds.minY + y), anchor: .topLeading, proposal: ProposedViewSize(size))
    }
}

extension View {
    /// Keeps `frame` at where this control is on the screen, for the `anchor` of its `GooseMenu`.
    func gooseMenuAnchor(_ frame: Binding<CGRect>) -> some View {
        background {
            GeometryReader { space in
                let now = space.frame(in: .global)
                Color.clear
                    .onAppear { frame.wrappedValue = now }
                    .onChange(of: now) { _, next in frame.wrappedValue = next }
            }
        }
    }
}
