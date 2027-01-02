import GooseAppState
import SwiftUI

/// Page type 3, Day journal: what was taken, eaten or done on one day. The twin of `GooseJournalPage.kt`.
///
/// The order is fixed here. Leave out a slot that has nothing to say: it leaves no gap.
///
/// `active`, `comingUp`, `logged` and `related` take sections: the page draws each title, its rows and the hairlines between them.
///
/// - `tabs`: Doses, Food, Behaviours. They belong to the header, 8 under it.
/// - `card`: something is due. It also stands while a dose is snoozed.
/// - `plot`: with the range choice under it.
/// - `active`: what is active now, one lane or row each. `comingUp`: the next dose of each running program.
/// - `logged`: newest first, with the "Log again" button `below`.
/// - `undo`: what can still be undone, only while something can.
struct GooseJournalPage: View {
    private let header: GooseHeader
    private let parts: [GoosePagePart]
    private let sectionsIdentifier: String?

    init<Tabs: View, Card: View, Figure: View, Plot: View, Undo: View>(
        header: GooseHeader,
        sectionsIdentifier: String? = nil,
        @ViewBuilder tabs: () -> Tabs,
        @ViewBuilder card: () -> Card = { EmptyView() },
        @ViewBuilder figure: () -> Figure = { EmptyView() },
        @ViewBuilder plot: () -> Plot = { EmptyView() },
        active: [GooseSection] = [],
        comingUp: [GooseSection] = [],
        logged: [GooseSection],
        @ViewBuilder undo: () -> Undo = { EmptyView() },
        related: [GooseSection] = []
    ) {
        self.header = header
        self.sectionsIdentifier = sectionsIdentifier
        parts = [
            GoosePagePart(above: GooseSpacing.s8, leads: true, tabs()),
            GoosePagePart(above: GoosePageSize.first, card()),
            GoosePagePart(above: GooseSpacing.s24, figure()),
            GoosePagePart(above: GooseSpacing.s24, plot()),
            GoosePagePart(sections: active),
            GoosePagePart(sections: comingUp),
            GoosePagePart(sections: logged),
            GoosePagePart(above: GoosePageSize.section, undo()),
            GoosePagePart(sections: related),
        ]
    }

    // SwiftUI coalesces single-child wrappers. The page owns Journal, and the
    // selected content inside its scroll view owns the segment's identifier.
    var body: some View {
        GoosePage(header: header, hasDock: true, parts: parts, sectionsIdentifier: sectionsIdentifier)
            .accessibilityIdentifier("screen.journal")
    }
}
