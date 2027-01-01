import GooseAppState
import GooseBiohack
import SwiftUI

private struct GooseSampleDataKey: EnvironmentKey {
    static var defaultValue: (() -> Void)? { nil }
}

extension EnvironmentValues {
    /// Opens the place where sample data is turned off. Nothing outside sample data. The shell sets it, and `GooseHeader` then
    /// draws the chip "Sample data" on every page, so no page passes anything.
    var gooseSampleData: (() -> Void)? {
        get { self[GooseSampleDataKey.self] }
        set { self[GooseSampleDataKey.self] = newValue }
    }
}

/// The one item at the right of the title line. In sample data the chip "Sample data" stands in the place of `strap` and of
/// `none`.
enum GooseHeaderTrailing {
    case none
    /// Day pages, and the Strap page. `open` is nothing on the Strap page itself.
    case strap(GooseStrapState, open: (() -> Void)? = nil)
    /// Every other page: one quiet button.
    case action(GooseAction, icon: GooseIcon? = nil)

    /// The chip "Sample data" has no room at the right, and stands under the last line.
    var isAction: Bool {
        if case .action = self { return true }
        return false
    }
}

/// The second line of a day page. `of` builds it for a day, `month` for the dose calendar.
struct GooseHeaderDay {
    /// `Tue 22 Dec`, or `December 2026`.
    let dateText: String
    /// `Synced 20:40`. It is drawn on today only.
    let syncedText: String?
    let isToday: Bool
    let previous: () -> Void
    /// Nothing on today: the arrow is dimmed and off.
    let next: (() -> Void)?
    /// Behind the quiet "Today" of a past day. A month has none.
    let goToToday: (() -> Void)?
    /// Behind the date. A month has none, and then no arrow stands beside it.
    let openCalendar: (() -> Void)?
    /// The date as VoiceOver says it: `Tuesday 22 December 2026`.
    let spokenDate: String

    init(dateText: String, syncedText: String? = nil, isToday: Bool, previous: @escaping () -> Void, next: (() -> Void)?,
         goToToday: (() -> Void)?, openCalendar: (() -> Void)?, spokenDate: String) {
        self.dateText = dateText
        self.syncedText = syncedText
        self.isToday = isToday
        self.previous = previous
        self.next = next
        self.goToToday = goToToday
        self.openCalendar = openCalendar
        self.spokenDate = spokenDate
    }

    /// The date line of a day page. `today` is the 04:00 day, and no day after it can be chosen. `syncedAt` is when data was
    /// last saved on this phone.
    static func of(_ day: PkLocalDate, today: PkLocalDate, syncedAt: Int64?, now: Int64, zone: PkZone,
                   select: @escaping (PkLocalDate) -> Void, openCalendar: @escaping () -> Void) -> GooseHeaderDay {
        let isToday = day >= today
        return GooseHeaderDay(
            dateText: GooseFormatter.shortDate(day, today: today),
            syncedText: isToday ? GooseFormatter.synced(syncedAt, now: now, zone: zone) : nil,
            isToday: isToday,
            previous: { select(PkLocalDate(epochDay: day.epochDay - 1)) },
            next: isToday ? nil : { select(PkLocalDate(epochDay: day.epochDay + 1)) },
            goToToday: { select(today) },
            openCalendar: openCalendar,
            spokenDate: GooseFormatter.longDate(day)
        )
    }

    /// The month of the dose calendar, with its two arrows and nothing else. `month` is its first day.
    static func month(_ month: PkLocalDate, today: PkLocalDate, turn: @escaping (PkLocalDate) -> Void) -> GooseHeaderDay {
        let parts = month.components
        let name = GooseFormatter.month(year: parts.year, month: parts.month)
        let first = PkLocalDate(epochDay: month.epochDay - Int64(parts.day - 1))
        // 31 days after the first is always in the next month.
        let later = PkLocalDate(epochDay: first.epochDay + 31)
        let following = PkLocalDate(epochDay: later.epochDay - Int64(later.components.day - 1))
        let before = PkLocalDate(epochDay: first.epochDay - 1)
        return GooseHeaderDay(
            dateText: name, isToday: following > today,
            previous: { turn(PkLocalDate(epochDay: before.epochDay - Int64(before.components.day - 1))) },
            next: following > today ? nil : { turn(following) },
            goToToday: nil, openCalendar: nil, spokenDate: name
        )
    }
}

/// The top of every page. The twin of `GooseHeader.kt`.
///
/// Line 1 has the back arrow of a pushed page, the title and one item. Line 2 is only for the day. `GoosePage` pins line 1,
/// lets line 2 scroll away and sets `scrolled`, so a page only says what stands in it. Drawn on its own it is both lines.
/// In sample data the chip "Sample data" stands at the right, or under the last line where a button has that place.
///
/// - `titleShrinks`: only for a compound's name. It goes to 24, then 20, then onto a second line.
/// - `scrolled`: a hairline under line 1, and on a day page the date in place of the chip.
struct GooseHeader: View {
    let title: String
    let titleShrinks: Bool
    let back: GooseAction?
    let trailing: GooseHeaderTrailing
    let day: GooseHeaderDay?
    var scrolled: Bool

    init(title: String, titleShrinks: Bool = false, back: GooseAction? = nil, trailing: GooseHeaderTrailing = .none,
         day: GooseHeaderDay? = nil, scrolled: Bool = false) {
        self.title = title
        self.titleShrinks = titleShrinks
        self.back = back
        self.trailing = trailing
        self.day = day
        self.scrolled = scrolled
    }

    var body: some View {
        VStack(spacing: 0) {
            GooseHeaderTitleLine(header: self, showsDate: scrolled)
            if let day { GooseHeaderDateLine(day: day) }
            GooseHeaderSampleLine(header: self)
        }
    }
}

enum GooseHeaderSize {
    /// Line 1 and line 2, each. Also the least a finger needs, both ways.
    static let line: CGFloat = 44
    /// An arrow is drawn in the middle of its tap area. The area reaches this far past the margin, so the arrow itself
    /// stands on the margin.
    static let arrowReach: CGFloat = 18
}

/// Line 1, on black, with its hairline once the page has scrolled.
struct GooseHeaderTitleLine: View {
    @Environment(\.gooseTheme) private var theme
    @Environment(\.gooseSampleData) private var openSampleData

    let header: GooseHeader
    /// The date in place of the item at the right, once the date line is out of sight.
    let showsDate: Bool

    var body: some View {
        Group {
            if header.titleShrinks {
                // A name that shrinks finds its own room, and drops a trailing item underneath only if even 20pt cannot fit beside it.
                if hasItem {
                    ViewThatFits(in: .horizontal) {
                        oneLine(size: nil)
                        twoLines
                    }
                } else {
                    oneLine(size: nil)
                }
            } else if hasItem {
                // Shrink 28 -> 24 -> 20 to keep the trailing item on the single title line before falling back to a second row.
                ViewThatFits(in: .horizontal) {
                    oneLine(size: nil)
                    oneLine(size: 24)
                    oneLine(size: 20)
                    twoLines
                }
            } else {
                lead(wraps: true, size: nil)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding(.vertical, GooseSpacing.s4)
        .frame(minHeight: GooseHeaderSize.line)
        .padding(.horizontal, GooseSpacing.pageMargin)
        .frame(maxWidth: GoosePageSize.column)
        .frame(maxWidth: .infinity)
        // Black up to the top of the screen, so nothing shows under the status bar.
        .background(theme.color(.page), ignoresSafeAreaEdges: .top)
        .overlay(alignment: .bottom) {
            if header.scrolled {
                Rectangle().fill(theme.color(.faintLine)).frame(height: GooseSpacing.surfaceHairlineWidth).accessibilityHidden(true)
            }
        }
        .accessibilityElement(children: .contain)
    }

    private var hasItem: Bool {
        if showsDate, header.day != nil { return true }
        if openSampleData != nil, !header.trailing.isAction { return true }
        if case .none = header.trailing { return false }
        return true
    }

    private func oneLine(size: Double?) -> some View {
        HStack(spacing: GooseSpacing.s12) {
            lead(wraps: false, size: size).layoutPriority(1)
            Spacer(minLength: 0)
            item.fixedSize(horizontal: true, vertical: false)
        }
    }

    private var twoLines: some View {
        VStack(alignment: .leading, spacing: 0) {
            lead(wraps: true, size: nil)
            HStack(spacing: 0) {
                Spacer(minLength: 0)
                item
            }
        }
    }

    private func lead(wraps: Bool, size: Double?) -> some View {
        HStack(spacing: 0) {
            if let back = header.back {
                Button {
                    back.run()
                } label: {
                    GooseIconView(icon: .back, size: GooseSpacing.s24)
                        .frame(width: GooseHeaderSize.line, height: GooseHeaderSize.line)
                        .contentShape(Rectangle())
                }
                .buttonStyle(GoosePressStyle())
                .disabled(!back.enabled)
                .padding(.leading, -GooseHeaderSize.arrowReach)
                .accessibilityLabel(Text(verbatim: back.spoken))
                .accessibilityIdentifier("header.back")
            }
            Group {
                if header.titleShrinks {
                    GooseShrinkingTitle(title: header.title)
                } else if let size {
                    GooseScaledPageTitle(title: header.title, size: size)
                        .lineLimit(1)
                        .fixedSize(horizontal: true, vertical: false)
                } else {
                    GooseText(header.title, role: .pageTitle, lines: wraps ? nil : 1)
                        .fixedSize(horizontal: !wraps, vertical: wraps)
                }
            }
            .accessibilityAddTraits(.isHeader)
            .accessibilityIdentifier("header.title")
        }
    }

    @ViewBuilder private var item: some View {
        if showsDate, let day = header.day {
            if let openCalendar = day.openCalendar {
                Button(action: openCalendar) {
                    GooseText(day.dateText, role: .choice, digits: true)
                        .frame(minWidth: GooseHeaderSize.line, minHeight: GooseHeaderSize.line, alignment: .trailing)
                        .contentShape(Rectangle())
                }
                .buttonStyle(GoosePressStyle())
                .accessibilityLabel(Text(verbatim: day.spokenDate))
                .accessibilityHint(Text(verbatim: "Opens the calendar"))
            } else {
                GooseText(day.dateText, role: .choice, digits: true, spoken: day.spokenDate)
            }
        } else if let openSampleData, !header.trailing.isAction {
            GooseChip(state: .sample, open: openSampleData)
        } else {
            switch header.trailing {
            case .none: EmptyView()
            case .strap(let state, let open): GooseChip(state: state, open: open)
            case .action(let action, let icon): GooseButton(action, kind: .quiet, icon: icon)
            }
        }
    }
}

/// A compound's name, and the title of a sheet: 28, then 24, then 20, then onto a second line at 20.
struct GooseShrinkingTitle: View {
    let title: String

    var body: some View {
        ViewThatFits(in: .horizontal) {
            GooseText(title, role: .pageTitle, lines: 1).fixedSize(horizontal: true, vertical: false)
            GooseScaledPageTitle(title: title, size: 24).lineLimit(1).fixedSize(horizontal: true, vertical: false)
            GooseScaledPageTitle(title: title, size: 20).fixedSize(horizontal: false, vertical: true)
        }
    }
}

/// The page title's face at a size `GooseText` has no role for.
private struct GooseScaledPageTitle: View {
    @ScaledMetric(relativeTo: .title) private var hundred: Double = 100

    let title: String
    let size: Double

    var body: some View {
        let spec = GooseTypeRole.pageTitle.spec
        Text(verbatim: GooseText.keepTogether(title))
            .font(GooseFonts.font(spec, fixedSize: size * hundred / 100))
            .tracking(spec.letterSpacing * size / spec.size)
            .gooseInk(.textPrimary)
            .accessibilityLabel(Text(verbatim: title))
    }
}

private struct GooseInk: ViewModifier {
    @Environment(\.gooseTheme) private var theme
    let role: GooseColorRole

    func body(content: Content) -> some View { content.foregroundStyle(theme.color(role)) }
}

private extension View {
    func gooseInk(_ role: GooseColorRole) -> some View { modifier(GooseInk(role: role)) }
}

/// In sample data, the chip "Sample data" of a page with a button at the right: at the left, 8 under the last line. It scrolls
/// away. On every other page it draws nothing.
struct GooseHeaderSampleLine: View {
    @Environment(\.gooseSampleData) private var openSampleData

    let header: GooseHeader

    var body: some View {
        if let openSampleData, header.trailing.isAction {
            GooseChip(state: .sample, hugs: true, open: openSampleData)
                .padding(.top, GooseSpacing.s8)
                .padding(.horizontal, GooseSpacing.pageMargin)
                .frame(maxWidth: GoosePageSize.column, alignment: .leading)
                .frame(maxWidth: .infinity)
        }
    }
}

/// Line 2: the date and the sync time, or the date and "Today", then the two arrows at the right edge.
struct GooseHeaderDateLine: View {
    let day: GooseHeaderDay

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 0) {
                HStack(spacing: GooseSpacing.s12) {
                    date
                    beside
                }
                .fixedSize(horizontal: true, vertical: false)
                Spacer(minLength: 0)
                arrows
            }
            // At large text the second thing goes under the date.
            HStack(spacing: 0) {
                VStack(alignment: .leading, spacing: 0) {
                    date
                    beside
                }
                Spacer(minLength: 0)
                arrows
            }
        }
        .frame(minHeight: GooseHeaderSize.line)
        .padding(.horizontal, GooseSpacing.pageMargin)
        .frame(maxWidth: GoosePageSize.column)
        .frame(maxWidth: .infinity)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("header.day")
    }

    @ViewBuilder private var date: some View {
        if let openCalendar = day.openCalendar {
            Button(action: openCalendar) {
                HStack(spacing: GooseSpacing.s4) {
                    GooseText(day.dateText, role: .choice, digits: true)
                    GooseIconView(icon: .down, size: GooseSpacing.s16, color: .textTertiary)
                }
                .frame(minWidth: GooseHeaderSize.line, minHeight: GooseHeaderSize.line, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(GoosePressStyle())
            .accessibilityLabel(Text(verbatim: day.spokenDate))
            .accessibilityHint(Text(verbatim: "Opens the calendar"))
            .accessibilityIdentifier("date.label")
        } else {
            GooseText(day.dateText, role: .choice, digits: true, spoken: day.spokenDate)
                .accessibilityIdentifier("date.label")
        }
    }

    @ViewBuilder private var beside: some View {
        if !day.isToday, let goToToday = day.goToToday {
            GooseButton(label: "Today", kind: .quiet, spoken: "Go to today", press: goToToday)
                .accessibilityIdentifier("date.today")
        } else if day.isToday, let synced = day.syncedText {
            GooseText(synced, role: .detail, digits: true)
        }
    }

    private var arrows: some View {
        HStack(spacing: 0) {
            arrow(.back, spoken: "Previous", id: "date.prev", press: day.previous)
            arrow(.forward, spoken: "Next", id: "date.next", press: day.next)
        }
        .padding(.trailing, -GooseHeaderSize.arrowReach)
    }

    private func arrow(_ icon: GooseIcon, spoken: String, id: String, press: (() -> Void)?) -> some View {
        Button {
            press?()
        } label: {
            GooseIconView(icon: icon, color: press == nil ? .textTertiary : .textPrimary)
                .frame(width: GooseHeaderSize.line, height: GooseHeaderSize.line)
                .contentShape(Rectangle())
        }
        .buttonStyle(GoosePressStyle())
        .disabled(press == nil)
        .accessibilityLabel(Text(verbatim: day.openCalendar == nil ? "\(spoken) month" : "\(spoken) day"))
        .accessibilityIdentifier(id)
    }
}
