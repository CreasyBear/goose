import GooseAppState
import GooseBiohack
import SwiftUI

/// What stands under one day of a month. The core decides both; `GooseMonth` only draws them.
struct GooseMonthDay {
    /// Two at most, in the order they are drawn. Empty when nothing was due.
    let marks: [GooseDoseMark]
    /// The day and its counts as VoiceOver says them: `Tue 22 Dec, today, 2 taken, 1 planned`.
    let spoken: String?
}

/// The days of one month in rows of seven, Monday first. A place outside the month is `nil`.
struct GooseMonthGrid {
    let first: PkLocalDate
    let weeks: [[PkLocalDate?]]
    /// The Monday of the first row, also when it belongs to the month before.
    let monday: PkLocalDate

    init(month: PkLocalDate) {
        first = Self.firstOfMonth(month)
        // Epoch day 0 was a Thursday, so 3 more counts from a Monday.
        let lead = Int(((first.epochDay + 3) % 7 + 7) % 7)
        monday = first.plusDays(Int64(-lead))
        let days = Int(Self.firstOfMonth(first.plusDays(31)).epochDay - first.epochDay)
        let start = first
        weeks = (0..<(lead + days + 6) / 7).map { week in
            (0..<7).map { column in
                let day = week * 7 + column - lead
                return (0..<days).contains(day) ? start.plusDays(Int64(day)) : nil
            }
        }
    }

    var previous: PkLocalDate { Self.firstOfMonth(first.plusDays(-1)) }
    /// 31 days after the first is always in the next month.
    var next: PkLocalDate { Self.firstOfMonth(first.plusDays(31)) }

    static func firstOfMonth(_ day: PkLocalDate) -> PkLocalDate { day.plusDays(Int64(1 - day.components.day)) }

    /// The day a tap on `day` chooses, or nothing when it is after `latest`.
    static func choice(_ day: PkLocalDate, latest: PkLocalDate?) -> PkLocalDate? {
        if let latest, day > latest { return nil }
        return day
    }
}

/// A month as a grid. The twin of `GooseMonth.kt`: same name, same parameters.
///
/// - With `marks` it is the dose calendar: each day has its marks, and a key under the grid names them. The page's header
///   has the month's name and its arrows.
/// - Without `marks` it is the date picker behind every date line. It has the month's name and arrows itself, and a day
///   after `latest`, or after today when none is given, is off.
/// - `month`, and what `turn` gives, are the first day of a month.
///
/// It stands inside the page's margin. On a narrow phone the days go over it, so nothing around it may clip them.
struct GooseMonth: View {
    /// A day in a month, at least.
    private static let dayHeight: Double = 48
    private static let tapTarget: Double = 44
    /// The longest name in the key with its mark, at the standard text size.
    @ScaledMetric(relativeTo: .footnote) private var keyColumn: Double = 104

    private let grid: GooseMonthGrid
    private let marks: [PkLocalDate: GooseMonthDay]
    private let chosen: PkLocalDate?
    private let today: PkLocalDate
    private let latest: PkLocalDate?
    private let choose: (PkLocalDate) -> Void
    private let turn: (PkLocalDate) -> Void

    init(month: PkLocalDate, marks: [PkLocalDate: GooseMonthDay] = [:], chosen: PkLocalDate? = nil, today: PkLocalDate,
         latest: PkLocalDate? = nil, choose: @escaping (PkLocalDate) -> Void, turn: @escaping (PkLocalDate) -> Void) {
        grid = GooseMonthGrid(month: month)
        self.marks = marks
        self.chosen = chosen
        self.today = today
        self.latest = latest ?? (marks.isEmpty ? today : nil)
        self.choose = choose
        self.turn = turn
    }

    private var isPicker: Bool { marks.isEmpty }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            if isPicker {
                monthLine.padding(.bottom, GooseSpacing.s8)
            }
            GooseMonthWidth(least: 7 * Self.tapTarget) { days }
            if !isPicker {
                key.padding(.top, GooseSpacing.s12)
            }
        }
    }

    /// The weekdays and the weeks.
    private var days: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 0) {
                ForEach(0..<7, id: \.self) { column in
                    GooseText(GooseFormatter.weekday(grid.monday.plusDays(Int64(column))), role: .axis)
                        .frame(maxWidth: .infinity)
                }
            }
            // Each day says its own weekday.
            .accessibilityHidden(true)
            .padding(.bottom, GooseSpacing.s4)
            VStack(spacing: GooseSpacing.s4) {
                ForEach(grid.weeks.indices, id: \.self) { week in
                    HStack(spacing: 0) {
                        ForEach(0..<7, id: \.self) { column in
                            if let day = grid.weeks[week][column] {
                                cell(day)
                            } else {
                                Color.clear.frame(maxWidth: .infinity).frame(height: Self.dayHeight).accessibilityHidden(true)
                            }
                        }
                    }
                }
            }
        }
    }

    // MARK: - The month and its arrows

    private var monthLine: some View {
        HStack(spacing: 0) {
            GooseText(Self.name(grid.first), role: .choice, color: .textPrimary)
                .accessibilityAddTraits(.isHeader)
            Spacer(minLength: GooseSpacing.s8)
            arrow(to: grid.previous, forward: false)
            arrow(to: grid.next, forward: true)
        }
        .frame(minHeight: Self.tapTarget)
    }

    private func arrow(to month: PkLocalDate, forward: Bool) -> some View {
        let target = GooseMonthGrid.choice(month, latest: latest)
        return Button {
            if let target { turn(target) }
        } label: {
            GooseIconView(icon: forward ? .forward : .back, color: target == nil ? .textTertiary : .textPrimary)
                .frame(width: Self.tapTarget, height: Self.tapTarget, alignment: .trailing)
                .contentShape(Rectangle())
        }
        .buttonStyle(GooseMonthPress(chosen: false))
        .disabled(target == nil)
        .accessibilityLabel(Self.name(month))
    }

    private static func name(_ month: PkLocalDate) -> String {
        let date = month.components
        return GooseFormatter.month(year: date.year, month: date.month)
    }

    // MARK: - A day

    private func cell(_ day: PkLocalDate) -> some View {
        let target = GooseMonthGrid.choice(day, latest: latest)
        return Button {
            if let target { choose(target) }
        } label: {
            VStack(spacing: GooseSpacing.s4) {
                GooseText(String(day.components.day), role: .body, color: target == nil ? .textTertiary : .textPrimary,
                          digits: true)
                    .overlay(alignment: .leading) {
                        if day == today { GooseTodayBeam().offset(x: -GooseSpacing.s8 - GooseTodayBeam.width / 2) }
                    }
                if !isPicker {
                    HStack(spacing: GooseSpacing.s4) {
                        ForEach(shownMarks(day), id: \.self) { GooseDoseMarkGlyph(mark: $0) }
                    }
                    .frame(height: GooseDoseMarkGlyph.size)
                }
            }
            .frame(maxWidth: .infinity, minHeight: Self.dayHeight)
            .contentShape(Rectangle())
        }
        .buttonStyle(GooseMonthPress(chosen: day == chosen))
        .disabled(target == nil)
        .accessibilityLabel(spoken(day))
        .accessibilityAddTraits(day == chosen ? .isSelected : [])
    }

    private func shownMarks(_ day: PkLocalDate) -> [GooseDoseMark] { Array((marks[day]?.marks ?? []).prefix(2)) }

    private func spoken(_ day: PkLocalDate) -> String {
        if let words = marks[day]?.spoken { return words }
        let isToday = day == today ? [GooseFormatter.dayTitle(day, today: today)] : []
        return ([GooseFormatter.longDate(day)] + isToday + shownMarks(day).map(\.text)).joined(separator: ", ")
    }

    // MARK: - The key

    private var key: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: keyColumn), spacing: GooseSpacing.s12, alignment: .leading)],
                  alignment: .leading, spacing: GooseSpacing.s12) {
            ForEach(GooseDoseMark.allCases, id: \.self) { mark in
                keyItem(mark.text) { GooseDoseMarkGlyph(mark: mark) }
            }
            if GooseMonthGrid.firstOfMonth(today) == grid.first {
                keyItem(GooseFormatter.dayTitle(today, today: today)) {
                    GooseTodayBeam().frame(width: GooseDoseMarkGlyph.size)
                }
            }
        }
    }

    private func keyItem<Glyph: View>(_ name: String, @ViewBuilder glyph: () -> Glyph) -> some View {
        HStack(spacing: GooseSpacing.s8) {
            glyph()
            GooseText(name, role: .detail)
        }
    }
}

/// Gives the days `least` where the margins leave less: seven tap areas beside each other. They go over the margin by the same
/// amount on both sides, and never past the edge of the screen. What stands above and below keeps the margin.
private struct GooseMonthWidth: Layout {
    let least: CGFloat

    private func wide(_ own: CGFloat) -> CGFloat { max(own, min(own + 2 * CGFloat(GooseSpacing.pageMargin), least)) }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let own = proposal.replacingUnspecifiedDimensions(by: CGSize(width: least, height: 0)).width
        return CGSize(width: own, height: subviews[0].sizeThatFits(ProposedViewSize(width: wide(own), height: nil)).height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews[0].place(at: CGPoint(x: bounds.midX, y: bounds.minY), anchor: .top,
                          proposal: ProposedViewSize(width: wide(bounds.width), height: nil))
    }
}

/// The chosen day sits on Pressed. A press shrinks a little, or with Reduce Motion only takes the colour.
private struct GooseMonthPress: ButtonStyle {
    let chosen: Bool

    @Environment(\.gooseTheme) private var theme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(chosen || (configuration.isPressed && reduceMotion) ? theme.color(.pressed) : .clear, in: Capsule())
            .scaleEffect(configuration.isPressed && !reduceMotion ? GooseMotionTokens.pressScale : 1)
            .animation(GooseMotion.animation(GooseMotionTokens.press, reduceMotion: reduceMotion), value: configuration.isPressed)
    }
}

/// The now beam, short: this day is today.
private struct GooseTodayBeam: View {
    /// The beam and its halo.
    static let width: Double = 13.5
    private static let height: Double = 18

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let white = theme.color(.nowBeam)
        ZStack {
            LinearGradient(colors: [white.opacity(0), white.opacity(0.3), white.opacity(0)], startPoint: .leading, endPoint: .trailing)
                .mask(LinearGradient(colors: [.clear, .black, .clear], startPoint: .top, endPoint: .bottom))
            Rectangle().fill(white).frame(width: 1.5)
        }
        .frame(width: Self.width, height: Self.height)
        .accessibilityHidden(true)
    }
}

/// One mark of the dose calendar. They differ by shape; the colour only repeats it.
private struct GooseDoseMarkGlyph: View {
    static let size: Double = 8

    let mark: GooseDoseMark

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let colour = theme.color(role)
        Canvas { context, size in
            let whole = CGRect(origin: .zero, size: size)
            let centre = CGPoint(x: whole.midX, y: whole.midY)
            let ring = Path(ellipseIn: whole.insetBy(dx: 0.625, dy: 0.625))
            switch mark {
            case .taken:
                context.fill(Path(ellipseIn: whole), with: .color(colour))
            case .takenLate:
                context.stroke(ring, with: .color(colour), lineWidth: 1.25)
                context.fill(Path(ellipseIn: CGRect(x: centre.x - 1.5, y: centre.y - 1.5, width: 3, height: 3)), with: .color(colour))
            case .partTaken:
                context.stroke(ring, with: .color(colour), lineWidth: 1.25)
                var half = Path()
                half.addArc(center: centre, radius: whole.width / 2, startAngle: .degrees(-90), endAngle: .degrees(90), clockwise: false)
                half.closeSubpath()
                context.fill(half, with: .color(colour))
            case .missed:
                var cross = Path()
                cross.move(to: CGPoint(x: 1, y: 1))
                cross.addLine(to: CGPoint(x: size.width - 1, y: size.height - 1))
                cross.move(to: CGPoint(x: size.width - 1, y: 1))
                cross.addLine(to: CGPoint(x: 1, y: size.height - 1))
                context.stroke(cross, with: .color(colour), style: StrokeStyle(lineWidth: 1.75, lineCap: .round))
            case .skipped:
                context.fill(Path(CGRect(x: 0, y: centre.y - 1, width: size.width, height: 2)), with: .color(colour))
            case .planned:
                context.stroke(ring, with: .color(colour), lineWidth: 1.25)
            }
        }
        .frame(width: Self.size, height: Self.size)
        .accessibilityHidden(true)
    }

    private var role: GooseColorRole {
        switch mark {
        case .taken, .takenLate, .skipped: .textPrimary
        case .partTaken, .missed: .middle
        case .planned: .textTertiary
        }
    }
}
