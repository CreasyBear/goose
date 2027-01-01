import GooseAppState
import SwiftUI

/// One group of a library: "In use", "December". `title` to `icon` are as in `GooseSectionHeader`. `note` is a line under the
/// rows, 8 below them. A group with a title and no items keeps the title, and its `note` says why. A group with neither is not
/// there.
struct GooseLibraryGroup<Item: Identifiable> {
    let title: String?
    let count: Int?
    let action: GooseAction?
    let opensPage: Bool
    let icon: GooseIcon?
    let items: [Item]
    let note: AnyView
    var isShown: Bool { title != nil || !items.isEmpty }

    init<Note: View>(_ title: String? = nil, count: Int? = nil, action: GooseAction? = nil, opensPage: Bool = false,
                     icon: GooseIcon? = nil, items: [Item], @ViewBuilder note: () -> Note = { EmptyView() }) {
        self.title = title
        self.count = count
        self.action = action
        self.opensPage = opensPage
        self.icon = icon
        self.items = items
        self.note = AnyView(note())
    }
}

/// Page type 5, Library: a collection the user keeps. The twin of `GooseLibraryPage.kt`.
///
/// The order is fixed here. Leave out a slot that has nothing to say: it leaves no gap.
///
/// - `header`: with back and one add button.
/// - `finder`: search or tabs, for more than about 12 items. It belongs to the header, 8 under it.
/// - `card`: an item needs attention, or the list did not load.
/// - `groups`, `row`: one row for each item. The page makes it as it comes into view, and draws the titles and the hairlines.
///   **An item is a row:** leave out of `items` what has none to show. Each stands at least as high as a row of one line.
/// - `empty`: a `GooseEmptyState`, for a page with nothing in it: no item, and no group with a title. A group with a title says
///   itself that it is empty. While the list is not there yet, leave `empty` out.
/// - `related`: links to other pages, always last.
struct GooseLibraryPage: View {
    private let header: GooseHeader
    private let parts: [GoosePagePart]

    init<Finder: View, Card: View, Item: Identifiable, Row: View, Empty: View>(
        header: GooseHeader,
        @ViewBuilder finder: () -> Finder = { EmptyView() },
        @ViewBuilder card: () -> Card = { EmptyView() },
        groups: [GooseLibraryGroup<Item>],
        @ViewBuilder row: @escaping (Item) -> Row,
        @ViewBuilder empty: () -> Empty = { EmptyView() },
        related: [GooseSection] = []
    ) {
        self.header = header
        let middle: [GoosePagePart] = groups.contains { $0.isShown }
            ? groups.flatMap { Self.parts(of: $0, row: row) } : [GoosePagePart(above: GoosePageSize.first, empty())]
        parts = [
            GoosePagePart(above: GooseSpacing.s8, leads: true, finder()),
            GoosePagePart(above: GoosePageSize.first, card()),
        ] + middle + [GoosePagePart(sections: related)]
    }

    /// The title, the rows and the note of one group, each a part of the page by itself, so that only the rows in view are made.
    private static func parts<Item: Identifiable, Row: View>(
        of group: GooseLibraryGroup<Item>, row: @escaping (Item) -> Row
    ) -> [GoosePagePart] {
        var parts: [GoosePagePart] = []
        if let title = group.title {
            parts.append(GoosePagePart(above: GoosePageSize.section, GooseSectionHeader(
                title: title, count: group.count, action: group.action, opensPage: group.opensPage, icon: group.icon
            )))
        }
        if !group.items.isEmpty {
            parts.append(GoosePagePart(above: group.title == nil ? GoosePageSize.section : 0, isList: true,
                                       GooseLongList(items: group.items, row: row)))
            parts.append(GoosePagePart(above: GooseSpacing.s8, group.note))
        } else if group.title != nil {
            // The title brings the 8 with it.
            parts.append(GoosePagePart(above: 0, group.note))
        }
        return parts
    }

    var body: some View { GoosePage(header: header, hasDock: false, parts: parts) }
}
