import GooseAppState
import SwiftUI

enum GoosePageSize {
    /// Wider screens centre a column this wide.
    static let column: CGFloat = 430
    /// The last row stops this far above the dock.
    static let clearOfDock = CGFloat(GooseSpacing.s12)
    /// A page without a dock ends this far above the bottom of the screen.
    static let end: CGFloat = 58
    /// Under the header with its tabs or its range, before the first content.
    static let first = CGFloat(GooseSpacing.s24)
    /// One section and the next.
    static let section = CGFloat(GooseSpacing.s40)
}

/// The space a page measures its scroll in.
private let goosePageSpace = "goose.page"

/// The base of every page. The twin of `GoosePage.kt`. A screen uses one of the seven page types, which are made of it:
/// `GooseHomePage`, `GooseDetailPage`, `GooseJournalPage`, `GooseCapturePage`, `GooseLibraryPage`, `GooseSettingsPage` and
/// `GooseAnalysisPage`.
///
/// It owns the black page, the margin of 20, the 24 under the header and the 40 between sections, the pinned title line with
/// its hairline, the date line that scrolls away, the room at the end and the column of 430. `hasDock` is true on the four
/// tab pages: the shell draws the dock and the fade over it, and the page keeps clear of both.
///
/// What a slot draws keeps to the margin. A plot and the Pond band leave it with `edgeToEdge`.
struct GoosePage: View {
    @Environment(\.gooseTheme) private var theme

    private let header: GooseHeader
    private let hasDock: Bool
    private let parts: [GoosePagePart]
    private let sectionsIdentifier: String?

    private enum ScrollState: Equatable { case top, scrolled, pastDate }
    @State private var scrollState = ScrollState.top
    /// The parts that turned out to draw nothing.
    @State private var blank: Set<Int> = []

    init(header: GooseHeader, hasDock: Bool, parts: [GoosePagePart], sectionsIdentifier: String? = nil) {
        self.header = header
        self.hasDock = hasDock
        self.parts = parts
        self.sectionsIdentifier = sectionsIdentifier
    }

    var body: some View {
        var pinned = header
        pinned.scrolled = scrollState != .top
        // The chip and the pinned date can need different numbers of lines. Keep the
        // title outside the measured viewport so swapping them cannot change its origin.
        return VStack(spacing: 0) {
            GooseHeaderTitleLine(header: pinned, showsDate: scrollState == .pastDate)
                .fixedSize(horizontal: false, vertical: true)
            scrollingContent
        }
        // The room at the end is counted from the bottom of the screen. The keyboard still makes its own.
        .ignoresSafeArea(.container, edges: .bottom)
        .background(theme.color(.page), ignoresSafeAreaEdges: .all)
        .accessibilityElement(children: .contain)
        #if os(iOS)
        .toolbar(.hidden, for: .navigationBar)
        .toolbar(.hidden, for: .tabBar)
        #endif
    }

    private var scrollingContent: some View {
        ScrollView {
            VStack(spacing: 0) {
                if let day = header.day {
                    GooseHeaderDateLine(day: day)
                }
                GooseHeaderSampleLine(header: header)
                if let sectionsIdentifier {
                    sections
                        .accessibilityElement(children: .contain)
                        .accessibilityIdentifier(sectionsIdentifier)
                } else {
                    sections
                }
            }
            .background(alignment: .top) {
                Color.clear.frame(height: 1)
                    .onGeometryChange(for: ScrollState.self) {
                        let top = $0.frame(in: .named(goosePageSpace)).minY
                        if top < 1 - GooseHeaderSize.line { return .pastDate }
                        return top < -1 ? .scrolled : .top
                    } action: { scrollState = $0 }
                    .accessibilityHidden(true)
            }
            .padding(.bottom, hasDock ? GooseDock.top + GoosePageSize.clearOfDock : GoosePageSize.end)
        }
        .scrollIndicators(.hidden)
        .scrollDismissesKeyboard(.interactively)
        .coordinateSpace(.named(goosePageSpace))
    }

    private var sections: some View {
        let first = parts.indices.first { !parts[$0].leads && !parts[$0].isEmpty && !blank.contains($0) }
        return LazyVStack(alignment: .leading, spacing: 0) {
            ForEach(parts.indices, id: \.self) { index in
                if !parts[index].isEmpty {
                    GoosePagePartView(part: parts[index], gap: index == first ? GoosePageSize.first : parts[index].gap) { isBlank in
                        if isBlank { blank.insert(index) } else { blank.remove(index) }
                    }
                }
            }
        }
        .padding(.horizontal, GooseSpacing.pageMargin)
        .frame(maxWidth: GoosePageSize.column)
        .frame(maxWidth: .infinity)
    }
}

/// One slot of a page type, with the gap above it. The page types make these. A screen never does.
struct GoosePagePart {
    /// Above it, when something stands above it. The first content stands 24 under the header instead.
    let gap: CGFloat
    /// Tabs or a range straight under the header. They belong to it, so what follows is still the first content.
    let leads: Bool
    /// A `GooseLongList`. Its rows are made as they come into view.
    let isList: Bool
    /// The slot was not given, or its `if` was false.
    let isEmpty: Bool
    let content: AnyView

    init<Content: View>(above gap: CGFloat, leads: Bool = false, isList: Bool = false, _ content: Content) {
        self.gap = gap
        self.leads = leads
        self.isList = isList
        let mirror = Mirror(reflecting: content)
        isEmpty = Content.self == EmptyView.self || (mirror.displayStyle == .optional && mirror.children.isEmpty)
        self.content = AnyView(content)
    }
}

/// A part and the gap above it. A part that draws nothing takes no gap either.
struct GoosePagePartView: View {
    let part: GoosePagePart
    let gap: CGFloat
    let isBlank: (Bool) -> Void

    var body: some View {
        if part.isList {
            // A layout of our own would ask for every row at once.
            part.content.padding(.top, gap)
        } else {
            GooseGapAbove(gap: gap) {
                VStack(alignment: .leading, spacing: 0) { part.content }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .onGeometryChange(for: Bool.self) { $0.size.height < 1 } action: { isBlank($0) }
            }
        }
    }
}

/// `gap` above its one child, and nothing at all when the child has no height.
struct GooseGapAbove: Layout {
    let gap: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard let size = subviews.first?.sizeThatFits(ProposedViewSize(width: proposal.width, height: nil)) else { return .zero }
        return CGSize(width: proposal.width ?? size.width, height: size.height < 1 ? 0 : size.height + gap)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: CGPoint(x: bounds.minX, y: bounds.maxY), anchor: .bottomLeading,
                              proposal: ProposedViewSize(width: bounds.width, height: nil))
    }
}

/// The rows of one section with the hairlines between them, and under them, 8 below, an optional line about them: "Used for
/// heart rate zones and energy burned", or what came of the last tap. The page types draw every section with this. A screen gives
/// them a `GooseSection`, which says what counts as a row.
struct GooseRows<Rows: View, Note: View>: View {
    private let inSheet: Bool
    private let rows: Rows
    private let note: Note

    init(inSheet: Bool = false, @ViewBuilder rows: () -> Rows, @ViewBuilder note: () -> Note) {
        self.inSheet = inSheet
        self.rows = rows()
        self.note = note()
    }

    var body: some View {
        GooseApart(gap: GooseSpacing.s8) {
            GooseApart(gap: GooseRowGap.height) { rows.lineAboveEach(inSheet: inSheet) }
                .clipShape(GooseRowGap())
            VStack(alignment: .leading, spacing: 0) { note }
        }
    }
}

extension GooseRows where Note == EmptyView {
    init(inSheet: Bool = false, @ViewBuilder rows: () -> Rows) {
        self.init(inSheet: inSheet, rows: rows, note: { EmptyView() })
    }
}

/// The room of one hairline between two rows. Every row draws the line above itself. As a shape it cuts off the line above the
/// first row, and nothing at the other sides: a pressed row reaches past them.
struct GooseRowGap: Shape {
    static let height: CGFloat = 1
    private static let beyond: CGFloat = 1_000

    func path(in rect: CGRect) -> Path {
        Path(CGRect(x: rect.minX - Self.beyond, y: rect.minY, width: rect.width + 2 * Self.beyond, height: rect.height + Self.beyond))
    }
}

/// The rows of a long list, one for each item, with the hairlines between them. A row is made as it comes into view, and each
/// brings the 1 of its line with it. The line above the first is cut off.
///
/// **An item is a row.** Nobody can know of a row that was not made yet whether it will draw anything. So each stands at least
/// as high as a row of one line, and what has no row is left out of `items`.
struct GooseLongList<Item: Identifiable, Row: View>: View {
    let items: [Item]
    @ViewBuilder let row: (Item) -> Row

    var body: some View {
        LazyVStack(alignment: .leading, spacing: 0) {
            ForEach(items) { item in
                VStack(alignment: .leading, spacing: 0) {
                    GooseRowLine()
                    VStack(alignment: .leading, spacing: 0) { row(item) }
                        .frame(maxWidth: .infinity, minHeight: GooseRowHeight.of(lines: 1, inSheet: false), alignment: .leading)
                }
            }
        }
        .padding(.top, -GooseRowGap.height)
        .clipShape(GooseRowGap())
    }
}

extension View {
    /// Draws a hairline in the gap above each row that has a height. Put the rows in a `GooseApart` with `GooseRowGap.height`
    /// between them, and `GooseRowGap` as its clip shape.
    func lineAboveEach(inSheet: Bool = false) -> some View {
        // On a group a modifier acts on each view in it, also on each one of a `ForEach`.
        Group { self }
            .frame(maxWidth: .infinity, alignment: .leading)
            .overlay {
                GeometryReader { row in
                    if row.size.height > 0 { GooseRowLine(inSheet: inSheet).offset(y: -GooseRowGap.height) }
                }
            }
    }
}

/// One under the other, `gap` apart. A child that draws nothing takes no gap.
struct GooseApart: Layout {
    let gap: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let sizes = shown(subviews, width: proposal.width).map { $0.size }
        let height = sizes.reduce(0) { $0 + $1.height } + gap * CGFloat(max(sizes.count - 1, 0))
        return CGSize(width: proposal.width ?? sizes.map { $0.width }.max() ?? 0, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var top = bounds.minY
        for (view, size) in shown(subviews, width: bounds.width) {
            view.place(at: CGPoint(x: bounds.minX, y: top), proposal: ProposedViewSize(width: bounds.width, height: size.height))
            top += size.height + gap
        }
    }

    private func shown(_ subviews: Subviews, width: CGFloat?) -> [(view: LayoutSubview, size: CGSize)] {
        subviews
            .map { (view: $0, size: $0.sizeThatFits(ProposedViewSize(width: width, height: nil))) }
            .filter { $0.size.height > 0 }
    }
}

/// Lets a plot or the Pond band leave the page's side margin and reach both edges. Labels inside it keep the margin
/// themselves. Works on a page, in a card list and in a sheet: all have the same 20.
@MainActor
func edgeToEdge<Content: View>(@ViewBuilder _ content: () -> Content) -> some View {
    content().padding(.horizontal, -GooseSpacing.pageMargin)
}
