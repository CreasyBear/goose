import GooseAppState
import SwiftUI

/// Page type 7, Analysis: several measurements on one time axis, over many days. The twin of `GooseAnalysisPage.kt`.
///
/// There is no figure. The plots are the answer. The order is fixed here. Leave out a slot that has nothing to say: it
/// leaves no gap.
///
/// `findings` and `related` take sections: the page draws each title, its rows and the hairlines between them.
///
/// - `hasDock`: true on Trends.
/// - `range`: above the plots, because it changes them all. It belongs to the header, 8 under it.
/// - `card`: the days did not load.
/// - `plots`: `edgeToEdge`, on one shared time axis. On the dose calendar the month, with its key.
/// - `choose`: options, each with its mark, under the plots.
/// - `findings`: rows, each with the number of nights behind it. On the dose calendar the chosen day's doses, then "Doses taken".
struct GooseAnalysisPage: View {
    private let header: GooseHeader
    private let hasDock: Bool
    private let parts: [GoosePagePart]

    init<Range: View, Card: View, Plots: View, Choose: View>(
        header: GooseHeader,
        hasDock: Bool = false,
        @ViewBuilder range: () -> Range = { EmptyView() },
        @ViewBuilder card: () -> Card = { EmptyView() },
        @ViewBuilder plots: () -> Plots,
        @ViewBuilder choose: () -> Choose = { EmptyView() },
        findings: [GooseSection] = [],
        related: [GooseSection] = []
    ) {
        self.header = header
        self.hasDock = hasDock
        parts = [
            GoosePagePart(above: GooseSpacing.s8, leads: true, range()),
            GoosePagePart(above: GoosePageSize.first, card()),
            GoosePagePart(above: GooseSpacing.s24, plots()),
            GoosePagePart(above: GooseSpacing.s16, choose()),
            GoosePagePart(sections: findings),
            GoosePagePart(sections: related),
        ]
    }

    var body: some View { GoosePage(header: header, hasDock: hasDock, parts: parts) }
}
