import GooseAppState
import SwiftUI

/// Page type 1, Home. Today only. The twin of `GooseHomePage.kt`.
///
/// The order is fixed here. Leave out a slot that has nothing to say: it leaves no gap. Loading, a past day and a day that
/// did not load are this page too, with `loading` or `missing` values and a card.
///
/// - `card`: a dose is due, a day did not load, a strap must be paired. At most one. It also stands while a dose is snoozed.
/// - `metrics`: the rows alone. The page draws the hairlines between them.
/// - `onBoard`, `logged`, `vitals`: one section each. The page draws the title, the rows and the hairlines between them. The
///   level plot stands `above` the rows of `onBoard`.
/// - `undo`: what can still be undone, only while something can.
/// - `pond`: the band, `edgeToEdge`. `pondRow`: the row straight under it.
struct GooseHomePage: View {
    private let header: GooseHeader
    private let parts: [GoosePagePart]

    init<Card: View, Dial: View, DialKey: View, Metrics: View, Undo: View, Pond: View, PondRow: View>(
        header: GooseHeader,
        @ViewBuilder card: () -> Card = { EmptyView() },
        @ViewBuilder dial: () -> Dial,
        @ViewBuilder dialKey: () -> DialKey,
        @ViewBuilder metrics: () -> Metrics,
        onBoard: GooseSection,
        logged: GooseSection,
        vitals: GooseSection,
        @ViewBuilder undo: () -> Undo = { EmptyView() },
        @ViewBuilder pond: () -> Pond,
        @ViewBuilder pondRow: () -> PondRow
    ) {
        self.header = header
        parts = [
            // After scrolling past an empty card, the lazy page can leave that zero-height
            // row unmounted on return. Keep it in the dial's always nonempty row so an
            // Undo that restores the card also moves the dial down.
            GoosePagePart(above: GoosePageSize.first, VStack(alignment: .leading, spacing: GoosePageSize.first) {
                card()
                dial()
            }),
            GoosePagePart(above: GooseSpacing.s12, dialKey()),
            GoosePagePart(above: GooseSpacing.s24, GooseRows(rows: metrics)),
            GoosePagePart(sections: [onBoard]),
            GoosePagePart(sections: [logged]),
            GoosePagePart(sections: [vitals]),
            GoosePagePart(above: GoosePageSize.section, undo()),
            GoosePagePart(above: GoosePageSize.section, pond()),
            GoosePagePart(above: 0, GooseRows(rows: pondRow)),
        ]
    }

    var body: some View { GoosePage(header: header, hasDock: true, parts: parts) }
}
