import GooseAppState
import SwiftUI

/// One section of a settings page: its title, and switch, value and link rows.
typealias GooseSettingsSection = GooseSection

/// Page type 6, Settings: choices and links, grouped by what the user wants to change. The twin of `GooseSettingsPage.kt`.
///
/// - `hasDock`: true on More.
/// - `card`: the one thing to do or fix, on a page such as Store locked.
/// - `sections`: the page draws each title. Leave out a section that has nothing in it.
/// - `last`: a destructive action, alone.
struct GooseSettingsPage: View {
    private let header: GooseHeader
    private let hasDock: Bool
    private let parts: [GoosePagePart]

    init<Card: View, Last: View>(
        header: GooseHeader,
        hasDock: Bool = false,
        @ViewBuilder card: () -> Card = { EmptyView() },
        sections: [GooseSettingsSection],
        @ViewBuilder last: () -> Last = { EmptyView() }
    ) {
        self.header = header
        self.hasDock = hasDock
        let middle = sections.map { GoosePagePart(sections: [$0]) }
        parts = [GoosePagePart(above: GoosePageSize.first, card())] + middle + [GoosePagePart(above: GoosePageSize.section, last())]
    }

    var body: some View { GoosePage(header: header, hasDock: hasDock, parts: parts) }
}
