import GooseAppState
import SwiftUI

/// Page type 2, Metric detail: one measurement or one compound, for one day. The twin of `GooseDetailPage.kt`.
///
/// The order is fixed here. Leave out a slot that has nothing to say: it leaves no gap.
///
/// The slots after `history` take sections: the page draws each title, its rows and the hairlines between them.
///
/// - `card`: a day did not load, something is refused, a sign of illness. Straight under the header.
/// - `stateLine`: one line, only when something is unusual: settling, no sleep found, too few nights.
/// - `history`: the plot, the range choice under it and the line that sums it up.
/// - `parts`: what it is made of. `source`: the night or the day it came from. `switches`: what changes it.
/// - `earlier`: three of them, then a row that opens all.
/// - `last`: a destructive action, alone. It does not need an Edit: where a program cannot be edited, `switches` holds the
///   section "Editing" with its two sentences.
struct GooseDetailPage: View {
    private let header: GooseHeader
    private let parts: [GoosePagePart]

    init<Card: View, Figure: View, StateLine: View, History: View, Last: View>(
        header: GooseHeader,
        @ViewBuilder card: () -> Card = { EmptyView() },
        @ViewBuilder figure: () -> Figure,
        @ViewBuilder stateLine: () -> StateLine = { EmptyView() },
        @ViewBuilder history: () -> History = { EmptyView() },
        parts: [GooseSection] = [],
        source: [GooseSection] = [],
        switches: [GooseSection] = [],
        earlier: [GooseSection] = [],
        related: [GooseSection] = [],
        @ViewBuilder last: () -> Last = { EmptyView() }
    ) {
        self.header = header
        self.parts = [
            GoosePagePart(above: GoosePageSize.first, card()),
            GoosePagePart(above: GooseSpacing.s24, figure()),
            GoosePagePart(above: GooseSpacing.s16, stateLine()),
            GoosePagePart(above: GooseSpacing.s24, history()),
            GoosePagePart(sections: parts),
            GoosePagePart(sections: source),
            GoosePagePart(sections: switches),
            GoosePagePart(sections: earlier),
            GoosePagePart(sections: related),
            GoosePagePart(above: GoosePageSize.section, last()),
        ]
    }

    var body: some View { GoosePage(header: header, hasDock: false, parts: parts) }
}
