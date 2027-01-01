import GooseAppState
import SwiftUI

/// One section of a page: a title and its rows. The twin of `GooseSection.kt`. Every slot of a page type that can hold rows
/// takes sections, and the page draws them, so the hairlines between the rows are never left to a screen.
///
/// - `title` to `icon`: as in `GooseSectionHeader`. Leave out `title` only for the one section of a page whose title already
///   says it.
/// - `rows`: give each row straight, or a `ForEach`, and no `GooseRowLine`. Whatever stands here by itself is a row: something
///   that belongs to one, such as a `GooseProblemLine` under it, goes in one `VStack` with it.
///   It has no default: with one, Swift would take the one closure after a call for `below`. A section without rows, such as
///   one plot, says `rows: {}`.
/// - `note`: a line about the rows, 8 under them: a Detail text, or what came of the last tap.
/// - `above`: what is no row and comes first, such as a plot, 16 above the rows.
/// - `below`: what is no row and comes last, such as "Log again" or "Edit", 16 under them.
@MainActor
struct GooseSection {
    private let header: GooseSectionHeader?
    private let above: AnyView
    private let rows: (_ inSheet: Bool) -> AnyView
    private let below: AnyView

    init<Rows: View, Note: View, Above: View, Below: View>(
        _ title: String? = nil, count: Int? = nil, action: GooseAction? = nil, detail: String? = nil, fact: String? = nil,
        opensPage: Bool = false, icon: GooseIcon? = nil,
        @ViewBuilder rows: () -> Rows,
        @ViewBuilder note: () -> Note = { EmptyView() },
        @ViewBuilder above: () -> Above = { EmptyView() },
        @ViewBuilder below: () -> Below = { EmptyView() }
    ) {
        header = title.map {
            GooseSectionHeader(title: $0, count: count, action: action, detail: detail, fact: fact, opensPage: opensPage, icon: icon)
        }
        let (allRows, itsNote) = (rows(), note())
        self.rows = { inSheet in AnyView(GooseRows(inSheet: inSheet, rows: { allRows }, note: { itsNote })) }
        self.above = AnyView(above())
        self.below = AnyView(below())
    }

    func drawn(inSheet: Bool) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            if let header { header }
            GooseApart(gap: GooseSpacing.s16) {
                VStack(alignment: .leading, spacing: 0) { above }
                rows(inSheet)
                VStack(alignment: .leading, spacing: 0) { below }
            }
        }
    }
}

extension GoosePagePart {
    /// The sections of one slot, 40 apart on a page and in a sheet. No sections, no part.
    @MainActor
    init(above gap: CGFloat = GoosePageSize.section, sections: [GooseSection], inSheet: Bool = false) {
        guard !sections.isEmpty else {
            self.init(above: gap, EmptyView())
            return
        }
        self.init(above: gap, GooseApart(gap: GoosePageSize.section) {
            ForEach(sections.indices, id: \.self) { sections[$0].drawn(inSheet: inSheet) }
        })
    }
}
