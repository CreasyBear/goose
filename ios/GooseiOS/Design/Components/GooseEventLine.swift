import GooseAppState
import GooseBiohack
import SwiftUI

/// Something that was logged, or sleep that is planned, at its own moment. It is never a time of day: a program can
/// have a dose at any interval.
struct GooseEvent: Hashable, Sendable {
    enum Kind: Hashable, Sendable {
        case dose(GooseMark)
        case meal
        /// Its name stands beside the block.
        case session(name: String)
        /// A block like a session's, in Sleep, with "Planned sleep" beside it. On Sleep planner.
        case plannedSleep
    }

    let at: Int64
    /// The end of a session, or of planned sleep.
    let until: Int64?
    let kind: Kind

    init(at: Int64, until: Int64? = nil, kind: Kind) {
        self.at = at
        self.until = until
        self.kind = kind
    }
}

/// What was logged, under a plot, on the same clock: a dose as its compound's mark, a meal as a short white bar, a session as
/// a block 8 high in Strain with its name beside it. Sleep that is planned is the same block in Sleep. The twin of
/// `GooseEventLine.kt`: same name, same parameters.
///
/// Every event stands at its own moment. Two that would touch stand one above the other, and so do a block and its name where
/// neither side of the block has room. With no event there is no line. `spoken` is what a screen reader says for the whole line.
/// Without it the line is skipped, because the page lists the same events in words. In a stack over days it needs the `zone` of
/// its moments.
struct GooseEventLine: View {
    static let plannedSleep = "Planned sleep"

    @Environment(\.gooseTheme) private var theme
    @Environment(\.gooseStackPlace) private var stack

    let events: [GooseEvent]
    let start: Int64
    let end: Int64
    let spoken: String?
    let zone: PkZone?

    init(events: [GooseEvent], start: Int64, end: Int64, spoken: String? = nil, zone: PkZone? = nil) {
        self.events = events
        self.start = start
        self.end = end
        self.spoken = spoken
        self.zone = zone
    }

    var body: some View {
        let shown = GooseEventRows.shown(events, start: start, end: end)
        if !shown.isEmpty {
            GooseEventLayout(events: shown, span: span) {
                ForEach(Array(shown.enumerated()), id: \.offset) { _, event in
                    switch event.kind {
                    case .dose(let mark): ZStack { GooseCompoundMark(mark: mark) }
                    case .meal: Capsule().fill(theme.color(.textPrimary))
                    case .session(let name): block(.strain, name)
                    case .plannedSleep: block(.sleep, Self.plannedSleep)
                    }
                }
            }
            .allowsHitTesting(false)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(Text(verbatim: spoken ?? ""))
            .accessibilityHidden(spoken == nil)
        }
    }

    /// Without a zone it cannot say to which day a moment belongs, so among days it keeps to its own clock.
    private var span: GoosePlotSpan {
        let own = GooseChartAxis.clock(start: start, end: end, zone: zone ?? .fixed(offsetSec: 0))
        if case .clock? = stack?.axis { return GoosePlotSpan(own: own, stack: stack?.axis) }
        return GoosePlotSpan(own: own, stack: zone == nil ? nil : stack?.axis)
    }

    /// Two views, as `GooseEventLayout` expects: the block and its name.
    @ViewBuilder private func block(_ colour: GooseColorRole, _ name: String) -> some View {
        Rectangle().fill(theme.color(colour))
        GooseText(name, role: .axis, color: .textSecondary)
    }
}

/// Which events a line shows, and the row each stands in.
enum GooseEventRows {
    /// The events of this clock, oldest first. A session that began before it, or runs past it, is on it.
    static func shown(_ events: [GooseEvent], start: Int64, end: Int64) -> [GooseEvent] {
        events.filter { $0.kind != .dose(.neverLogged) && max($0.at, $0.until ?? $0.at) >= start && $0.at <= end }
            .sorted { $0.at < $1.at }
    }

    /// The lowest row, from 0, where each span stands clear of the ones before it.
    static func rows(_ spans: [(left: CGFloat, right: CGFloat)], gap: CGFloat) -> [Int] {
        var ends: [CGFloat] = []
        return spans.map { span in
            if let free = ends.firstIndex(where: { $0 + gap <= span.left }) {
                ends[free] = span.right
                return free
            }
            ends.append(span.right)
            return ends.count - 1
        }
    }
}

private struct GooseEventLayout: Layout {
    private static let mark: CGFloat = 8
    private static let meal = CGSize(width: 2, height: 12)
    private static let row: CGFloat = 16
    private static let gap: CGFloat = 2
    private static let nameGap = CGFloat(GooseSpacing.s4)
    private static let margin = CGFloat(GooseSpacing.pageMargin)

    let events: [GooseEvent]
    let span: GoosePlotSpan

    /// One view: its left edge and its size.
    private struct Piece {
        let index: Int
        let left: CGFloat
        let size: CGSize
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.replacingUnspecifiedDimensions().width
        let placed = placed(width, subviews)
        return CGSize(width: width, height: placed.rowHeight * CGFloat((placed.rows.max() ?? 0) + 1))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let placed = placed(bounds.width, subviews)
        for (pieces, row) in zip(placed.pieces, placed.rows) {
            let middle = bounds.maxY - placed.rowHeight * (CGFloat(row) + 0.5)
            for piece in pieces {
                subviews[piece.index].place(at: CGPoint(x: bounds.minX + piece.left, y: middle), anchor: .leading,
                                            proposal: ProposedViewSize(piece.size))
            }
        }
    }

    private func placed(_ width: CGFloat, _ subviews: Subviews) -> (pieces: [[Piece]], rows: [Int], rowHeight: CGFloat) {
        func x(_ moment: Int64) -> CGFloat { CGFloat(span.place(.moment(moment)) ?? 0) * width }
        var index = 0
        var rowHeight = Self.row
        // What stands together in one row: an event, and by itself a name that has no room beside its block.
        let pieces = events.flatMap { event -> [[Piece]] in
            defer { index += 1 }
            switch event.kind {
            case .dose:
                return [[Piece(index: index, left: x(event.at) - Self.mark / 2, size: CGSize(width: Self.mark, height: Self.mark))]]
            case .meal:
                return [[Piece(index: index, left: x(event.at) - Self.meal.width / 2, size: Self.meal)]]
            case .session, .plannedSleep:
                let left = max(0, x(event.at)), right = min(width, max(left + Self.meal.width, x(event.until ?? event.at)))
                let block = Piece(index: index, left: left, size: CGSize(width: right - left, height: Self.mark))
                index += 1
                guard index < subviews.count else { return [[block]] }
                let widest = max(0, width - 2 * Self.margin)
                let name = subviews[index].sizeThatFits(ProposedViewSize(width: widest, height: nil))
                rowHeight = max(rowHeight, name.height)
                // Beside the block at the right, at its left where the plot ends, or above it.
                let after = right + Self.nameGap, before = left - Self.nameGap - name.width
                if after + name.width <= width - Self.margin { return [[block, Piece(index: index, left: after, size: name)]] }
                if before >= Self.margin { return [[block, Piece(index: index, left: before, size: name)]] }
                let above = min(max(Self.margin, left), max(Self.margin, width - Self.margin - name.width))
                return [[block], [Piece(index: index, left: above, size: name)]]
            }
        }
        let spans = pieces.map { event in
            (left: event.map(\.left).min() ?? 0, right: event.map { $0.left + $0.size.width }.max() ?? 0)
        }
        return (pieces, GooseEventRows.rows(spans, gap: Self.gap), rowHeight)
    }
}
