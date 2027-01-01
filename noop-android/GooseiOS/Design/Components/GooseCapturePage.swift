import GooseAppState
import SwiftUI

/// A pane inside a capture sheet: the time, a vial, a site, a compound. It has one job. It takes the place of the sheet's
/// middle and of its buttons, with back in place of close.
///
/// - `line`: which dose or compound it is for, `For 0.25 mg Semaglutide (SC Weekly)`, from the formatter. `mark` is that
///   compound's.
/// - `action`: one quiet button at the right of the title, such as "Add vial" with `actionIcon`, a plus, before it.
/// - `card`: something is refused. It comes first.
/// - `content`: what is no row, such as the time picker. It has no default, for the reason in `GooseSection`: a pane of rows alone
///   says `content: {}`.
/// - `sections`: the vials, sites or compounds to choose from. The page draws the hairlines between their rows.
/// - `footer`: only when the pane has a button of its own, such as "Use Wed 23 Dec, 01:00".
struct GooseCapturePane {
    let title: String
    let line: String?
    let mark: GooseMark?
    let action: GooseAction?
    let actionIcon: GooseIcon?
    let back: () -> Void
    let card: GoosePagePart
    let content: GoosePagePart
    let sections: [GooseSection]
    let footer: AnyView

    init<Card: View, Content: View, Footer: View>(
        title: String, line: String? = nil, mark: GooseMark? = nil, action: GooseAction? = nil, actionIcon: GooseIcon? = nil,
        back: @escaping () -> Void,
        @ViewBuilder card: () -> Card = { EmptyView() },
        @ViewBuilder content: () -> Content,
        sections: [GooseSection] = [],
        @ViewBuilder footer: () -> Footer = { EmptyView() }
    ) {
        self.title = title
        self.line = line
        self.mark = mark
        self.action = action
        self.actionIcon = actionIcon
        self.back = back
        self.card = GoosePagePart(above: 0, card())
        self.content = GoosePagePart(above: GooseSpacing.s16, content())
        self.sections = sections
        self.footer = AnyView(footer())
    }
}

/// Page type 4, Capture sheet: everything needed to log one thing, on one sheet. The twin of `GooseCapturePage.kt`. Give it to
/// `.sheet(…)`.
///
/// The order is fixed here. Leave out a slot that has nothing to say: it leaves no gap. An edit and a form, such as a vial or
/// a program, leave out `kinds`, `recent`, `usual` and `preview`.
///
/// - `name`: takes the title's place once the recent items have scrolled away, so the user always sees what they are logging.
/// - `kinds`: Dose, Food, Activity. `stack`: the section of what is already in it.
/// - `recent`: options. Before anything is chosen: search, and then `usual`, the sections of the usual items.
/// - `fields`: a form's own fields, under the figure, such as the full vial and its water.
/// - `settings`: rows in the order of the saved sentence. For a dose always Route, Site, Vial, Taken, Note and more.
///   The page draws the hairlines between them, and between the rows of every section.
/// - `last`: Delete, 40 under the last row. It scrolls with the rows and never stands beside Save.
/// - `footer`: pinned, a `GooseSheetFooter`.
/// - `pane`: the open pane, or nothing.
/// - `question` and `dismiss`: as in `GooseSheet`.
struct GooseCapturePage: View {
    private let title: String
    private let name: String?
    private let question: GooseSheetQuestion?
    private let dismiss: () -> Void
    private let parts: [GoosePagePart]
    private let footer: AnyView
    private let pane: GooseCapturePane?

    /// The place of `recent` in `parts`.
    private static let recentPart = 2

    @State private var recentIsAway = false

    init<Kinds: View, Recent: View, Figure: View, Fields: View, Preview: View, Ruler: View, Settings: View, Last: View,
         Footer: View>(
        title: String, name: String? = nil, question: GooseSheetQuestion? = nil, pane: GooseCapturePane? = nil,
        dismiss: @escaping () -> Void,
        @ViewBuilder kinds: () -> Kinds = { EmptyView() },
        stack: [GooseSection] = [],
        @ViewBuilder recent: () -> Recent = { EmptyView() },
        usual: [GooseSection] = [],
        @ViewBuilder figure: () -> Figure = { EmptyView() },
        @ViewBuilder fields: () -> Fields = { EmptyView() },
        @ViewBuilder preview: () -> Preview = { EmptyView() },
        @ViewBuilder ruler: () -> Ruler = { EmptyView() },
        @ViewBuilder settings: () -> Settings,
        @ViewBuilder last: () -> Last = { EmptyView() },
        @ViewBuilder footer: () -> Footer
    ) {
        self.title = title
        self.name = name
        self.question = question
        self.dismiss = dismiss
        self.pane = pane
        self.footer = AnyView(footer())
        parts = [
            GoosePagePart(above: GooseSpacing.s8, leads: true, kinds()),
            GoosePagePart(above: GooseSpacing.s24, sections: stack, inSheet: true),
            GoosePagePart(above: GooseSpacing.s24, recent()),
            GoosePagePart(above: GooseSpacing.s24, sections: usual, inSheet: true),
            GoosePagePart(above: GooseSpacing.s16, figure()),
            GoosePagePart(above: GooseSpacing.s16, fields()),
            GoosePagePart(above: GooseSpacing.s16, preview()),
            GoosePagePart(above: GooseSpacing.s16, ruler()),
            GoosePagePart(above: GooseSpacing.s24, GooseRows(inSheet: true, rows: settings)),
            GoosePagePart(above: GoosePageSize.section, last()),
        ]
    }

    var body: some View {
        // A pane opens at its top, however far the sheet was scrolled.
        let shownTitle = pane?.title ?? ((!parts[Self.recentPart].isEmpty && recentIsAway) ? name ?? title : title)
        GooseSheet(title: shownTitle, paneLine: pane?.line, paneMark: pane?.mark,
                   leading: pane.map { GooseSheetLeading.back($0.back) } ?? .close, action: pane?.action,
                   actionIcon: pane?.actionIcon, question: question, startsAnew: pane?.title, dismiss: dismiss) {
            if let pane {
                GooseSheetParts(parts: [
                    pane.card, pane.content,
                    GoosePagePart(above: GooseSpacing.s16, sections: pane.sections, inSheet: true),
                ])
            } else {
                GooseSheetParts(parts: parts, watched: Self.recentPart) { recentIsAway = $0 }
            }
        } footer: {
            if let pane { pane.footer } else { footer }
        }
    }
}

/// The slots of a sheet, one under the other. The sheet itself stands 24 between its title and the first of them. `away` says
/// when the part at `watched` has scrolled out of sight.
struct GooseSheetParts: View {
    let parts: [GoosePagePart]
    var watched: Int?
    var away: (Bool) -> Void = { _ in }

    @State private var blank: Set<Int> = []

    var body: some View {
        let shown = parts.indices.filter { !parts[$0].isEmpty }
        let hasLead = shown.contains { parts[$0].leads && !blank.contains($0) }
        let first = shown.first { !parts[$0].leads && !blank.contains($0) }
        VStack(alignment: .leading, spacing: 0) {
            ForEach(shown, id: \.self) { index in
                GoosePagePartView(part: parts[index], gap: gap(index, first: first, hasLead: hasLead)) { isBlank in
                    if isBlank { blank.insert(index) } else { blank.remove(index) }
                }
                .onGeometryChange(for: Bool.self) {
                    let frame = $0.frame(in: .scrollView)
                    return frame.height > 0 && frame.maxY <= 0
                } action: { isAway in
                    if index == watched { away(isAway) }
                }
            }
        }
    }

    private func gap(_ index: Int, first: Int?, hasLead: Bool) -> CGFloat {
        // Tabs belong to the title: they stand 8 under it, not 24.
        if parts[index].leads { return parts[index].gap - GoosePageSize.first }
        if index == first { return hasLead ? GoosePageSize.first : 0 }
        return parts[index].gap
    }
}
