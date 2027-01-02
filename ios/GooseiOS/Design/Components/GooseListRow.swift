import GooseAppState
import GooseBiohack
import SwiftUI

/// What stands at the right of a row, and with it what a tap does. The chevron follows from this, never from the screen.
enum GooseRowKind {
    /// A word, or nothing, then a chevron. A tap opens a page. A value from the formatter goes in whole as `readout`, in place of
    /// the word: its text alone would lose what a screen reader says, "190 beats per minute".
    case link(String? = nil, readout: GooseReadout? = nil)
    /// A value with its unit, then a chevron. A tap opens that item.
    case value(GooseShown)
    /// A value with its unit. No chevron, no tap.
    case reading(GooseShown)
    /// Words. No chevron, no tap. An empty text leaves the right side empty. `readout` as in `link`. `tone` puts its dot before the
    /// words, for one that needs a look: "Missed".
    case fact(String = "", readout: GooseReadout? = nil, tone: GooseTone = .none)
    /// Not available yet: the title in secondary, the reason on the second line, nothing at the right, no tap.
    case notYet(String)
    /// `GooseSwitch`. A tap anywhere on the row flips it, and it acts at once.
    case toggle(isOn: Bool, change: (Bool) -> Void)
    /// A check when it is the current choice. A tap calls `open`, which chooses it.
    case pick(chosen: Bool)
    /// `GooseAnswer`. The two pills act at once, the row itself does nothing.
    case answer(Bool?, change: (Bool?) -> Void)
    /// `GooseStepper`. Never for a dose. The round buttons act at once, the row itself does nothing.
    case count(Int?, lowest: Int, step: Int, unit: String?, change: (Int) -> Void)
}

/// The one row: a title at the left, one thing at the right. The twin of `GooseListRow.kt`: same name, same parameters.
///
/// - **A chevron means it opens. No chevron means it does not.** `link` and `value` draw one, and open, when `open` is
///   there. Without it, as for a dash whose page has nothing to show, or while the row is off, both are gone.
/// - `detail` is the line under the title, `note` a second one. `detailAmount` is the part of `detail` that reads the same,
///   drawn in primary: `07:30, 300 mg`. A titration has its step in `detail` and when it is taken in `note`.
/// - `detailTone` puts its dot before `detail`: "Expired, use by Mon 14 Dec", "Used Thu 24 Dec, 2 days ago".
/// - A missing value is a dash, and its reason stands on a line under the title.
/// - `action` is one small button at the end: "Put back", or only `actionIcon`, such as the close mark that takes a dose out
///   of a stack, whose words are then read aloud. A row with one does not open. A switch, a pick,
///   an answer, a count and `notYet` have none: there is one thing to do in a row.
/// - `isRemoved`: what was taken out, "Removed 200 mg L-Theanine". Its title is in secondary, so it cannot be read as still in the
///   stack, and its button is as always.
/// - `enabled: false` turns the whole row off, its button too. A screen reader then has one thing: the title, the lines under
///   it with the reason, what stands at the right, and that it is off. `notYet` is read the same way.
/// - `problem` stands straight under the row and stays until the user acts. `retry` is its way out, at the right of it.
///   With `retryOpensPage` that has a chevron, because it opens the place where this is fixed.
/// - Nothing is saved by tapping a row. Only a switch, an answer and a count act at once.
/// - Everything wraps, and a title only between its words. When there is no room beside it, or not for its longest word, what is
///   at the right moves under it. With a button at the end the
///   title wraps first, then the value goes under it, and the button stays at the right with its words whole.
///
/// The row has no side margin: its page, sheet or card gives it. The pressed colour reaches 20 past both sides, so clip a
/// card to its own shape. `GooseRows` puts a `GooseRowLine` between two rows.
struct GooseListRow: View {
    /// The least a finger needs, both ways, for a button in a row. The row itself is higher.
    private static let tapTarget: CGFloat = 44

    private let title: String
    private let detail: String?
    private let detailAmount: GooseReadout?
    private let detailTone: GooseTone
    private let note: String?
    private let mark: GooseMark?
    private let kind: GooseRowKind
    private let inSheet: Bool
    private let isRemoved: Bool
    private let enabled: Bool
    private let problem: String?
    private let retry: GooseAction?
    private let retryOpensPage: Bool
    private let action: GooseAction?
    private let actionIcon: GooseIcon?
    private let open: (() -> Void)?

    init(title: String, detail: String? = nil, detailAmount: GooseReadout? = nil, detailTone: GooseTone = .none, note: String? = nil,
         mark: GooseMark? = nil, kind: GooseRowKind, inSheet: Bool = false, isRemoved: Bool = false, enabled: Bool = true,
         problem: String? = nil, retry: GooseAction? = nil, retryOpensPage: Bool = false, action: GooseAction? = nil,
         actionIcon: GooseIcon? = nil, open: (() -> Void)? = nil) {
        self.title = title
        self.detail = detail
        self.detailAmount = detailAmount
        self.detailTone = detailTone
        self.note = note
        self.mark = mark
        self.kind = switch kind {
        case .value(let shown): .value(shown.withReason())
        case .reading(let shown): .reading(shown.withReason())
        default: kind
        }
        self.inSheet = inSheet
        self.isRemoved = isRemoved
        self.enabled = enabled
        self.problem = problem
        self.retry = retry
        self.retryOpensPage = retryOpensPage
        self.action = action
        self.actionIcon = actionIcon
        self.open = open
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            row
            if let problem {
                GooseProblemLine(text: problem, retry: retry, opensPage: retryOpensPage).padding(.bottom, GooseSpacing.s12)
            }
        }
    }

    // MARK: What a tap does

    /// The small button at the end, for the kinds that can have one.
    private var button: GooseAction? {
        switch kind {
        case .link, .value, .reading, .fact:
            // A row that is off is off as a whole.
            return action.map { GooseAction(label: $0.label, spoken: $0.spoken, enabled: $0.enabled && enabled, run: $0.run) }
        case .notYet, .toggle, .pick, .answer, .count: return nil
        }
    }

    /// A row that opens something: it has the chevron and the tap. No other row has either.
    private var opens: (() -> Void)? { leads && enabled ? open : nil }

    /// Where the row goes, also while it is off. Then a screen reader says that it is off, with or without an `open`.
    private var leads: Bool {
        guard button == nil, open != nil || !enabled else { return false }
        switch kind {
        case .link, .value: return true
        default: return false
        }
    }

    /// Off as a whole, with nothing in it that says so for the row: what is in it says so only for itself, or is not there.
    private var isOff: Bool {
        switch kind {
        case .notYet: return true
        // Without a button these two lead somewhere, and say it themselves: see `leads`.
        case .link, .value: return !enabled && button != nil
        case .reading, .fact, .answer, .count: return !enabled
        case .toggle, .pick: return false
        }
    }

    @ViewBuilder private var row: some View {
        if isOff {
            // Read as the row that is off and leads somewhere. Only a control can say that it is off.
            face.accessibilityRepresentation {
                Button {} label: {
                    GooseText(title, role: .rowTitle)
                    ForEach(lines.indices, id: \.self) { GooseRowLineText(line: lines[$0]) }
                    said
                }
                .disabled(true)
            }
        } else {
            control
        }
    }

    @ViewBuilder private var control: some View {
        switch kind {
        case .toggle(let isOn, let change):
            Toggle(isOn: Binding(get: { isOn }, set: { change($0) })) { face }
                .toggleStyle(GooseRowToggleStyle(inSheet: inSheet))
                .disabled(!enabled)
        case .pick(let chosen):
            Button { open?() } label: { face }
                .buttonStyle(GooseRowPressStyle(inSheet: inSheet))
                .disabled(!enabled || open == nil)
                .accessibilityAddTraits(chosen ? .isSelected : [])
        case .answer, .count:
            face.accessibilityElement(children: .contain)
        case .link, .value, .reading, .fact, .notYet:
            if leads {
                Button { opens?() } label: { face }
                    .buttonStyle(GooseRowPressStyle(inSheet: inSheet))
                    .disabled(!enabled)
            } else {
                // One thing to a screen reader, unless a button of its own stands in it.
                face.accessibilityElement(children: button == nil ? .combine : .contain)
            }
        }
    }

    // MARK: What it draws

    private var face: some View {
        GooseRowFace(title: title, muted: muted, lines: lines, minHeight: minHeight, opens: opens != nil) {
            if let mark { GooseCompoundMark(mark: mark) }
        } under: {
            EmptyView()
        } trail: {
            right
        } end: {
            if let button { actionButton(button) }
        }
    }

    private var muted: Bool {
        if isRemoved { return true }
        switch kind {
        case .toggle, .pick: return !enabled
        default: return isOff || leads && !enabled
        }
    }

    private var lines: [GooseRowText] {
        var lines: [GooseRowText] = []
        if case .notYet(let reason) = kind { lines.append(GooseRowText(text: reason)) }
        if let detail { lines.append(GooseRowText(text: detail, amount: detailAmount, tone: detailTone)) }
        if let note { lines.append(GooseRowText(text: note)) }
        // A dash is never without its reason.
        if case .missing(let reason)? = shown { lines.append(GooseRowText(text: reason.text)) }
        return lines
    }

    private var shown: GooseShown? {
        switch kind {
        case .value(let shown), .reading(let shown): return shown
        default: return nil
        }
    }

    private var minHeight: CGFloat {
        if case .toggle = kind { return GooseRowHeight.toggle }
        return GooseRowHeight.of(lines: lines.count + 1, inSheet: inSheet)
    }

    @ViewBuilder private var right: some View {
        switch kind {
        case .link(let word, let readout):
            words(word ?? "", readout)
        case .value(let shown), .reading(let shown):
            value(shown)
        case .fact(let word, let readout, let tone):
            if tone == .none {
                words(word, readout)
            } else {
                HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s8) {
                    GooseNoteDot(tone: tone)
                    words(word, readout)
                }
            }
        case .notYet:
            EmptyView()
        case .toggle(let isOn, _):
            GooseSwitchFace(isOn: isOn, enabled: enabled)
        case .pick(let chosen):
            if chosen { GooseIconView(icon: .check) }
        case .answer(let answer, let change):
            GooseAnswer(answer: answer, spoken: title, enabled: enabled, change: change)
        case .count(let count, let lowest, let step, let unit, let change):
            GooseStepper(count: count, lowest: lowest, step: step, unit: unit, spoken: title, enabled: enabled, change: change)
        }
    }

    /// What stands at the right, in words, for a row that is off. An answer and a count give what is stored and not their buttons.
    @ViewBuilder private var said: some View {
        switch kind {
        case .answer(let answer, _):
            GooseText(answer.map { $0 ? "Yes" : "No" } ?? GooseStepper.notAnswered, role: .body)
        case .count(let count?, _, _, let unit, _):
            GooseText(GooseReadout(parts: [GooseReadoutPart(number: String(count), unit: unit)]), role: .body)
        case .count:
            GooseText(GooseStepper.notAnswered, role: .body)
        default:
            right
        }
    }

    @ViewBuilder private func words(_ word: String, _ readout: GooseReadout?) -> some View {
        if let readout {
            GooseText(readout, role: .body)
        } else if !word.isEmpty {
            GooseText(word, role: .body)
        }
    }

    @ViewBuilder private func value(_ shown: GooseShown) -> some View {
        switch shown {
        case .value(let readout): GooseText(readout, role: .value)
        // The reason under the title is what is read aloud.
        case .missing: GooseText(GooseFormatter.noValue, role: .value, color: .textTertiary).accessibilityHidden(true)
        case .loading: GoosePlaceholder(width: 56)
        }
    }

    @ViewBuilder private func actionButton(_ action: GooseAction) -> some View {
        if let actionIcon {
            Button { action.run() } label: {
                GooseIconView(icon: actionIcon, color: action.enabled ? .textPrimary : .textTertiary)
                    .frame(minWidth: Self.tapTarget, minHeight: Self.tapTarget, alignment: .trailing)
                    .contentShape(Rectangle())
            }
            .buttonStyle(GoosePressStyle())
            .disabled(!action.enabled)
            .accessibilityLabel(Text(verbatim: action.spoken))
        } else {
            GooseButton(action, kind: .quiet)
        }
    }
}

/// The hairline between two rows. None above the first, none below the last. Like the row it has no side margin.
struct GooseRowLine: View {
    @Environment(\.gooseCoreTheme) private var theme

    var inSheet = false

    var body: some View {
        Rectangle()
            .fill(theme.color(inSheet ? .line : .faintLine))
            .frame(height: 1)
            .accessibilityHidden(true)
    }
}

// MARK: - The parts `GooseListRow` and the old `GooseRow` share

/// The least height of a row. It grows when its text wraps.
enum GooseRowHeight {
    static let toggle: CGFloat = 72

    static func of(lines: Int, inSheet: Bool) -> CGFloat {
        switch lines {
        case ...1: return inSheet ? 52 : 56
        case 2: return inSheet ? 64 : 68
        default: return 88
        }
    }
}

/// One line under the title. The part that reads like `amount` is in primary. `tone` puts its dot before the line.
struct GooseRowText {
    let text: String
    var amount: GooseReadout?
    var color: GooseColorRole = .textSecondary
    var tone = GooseTone.none
}

/// What every row draws. `lead` stands before the title and level with it, so the lines under the title line up with the
/// name. An old row with something taller there centres it. `under` stands below them. `end` is the button after `trail`.
/// Empty, either of the two takes no room. A row that `opens` has the chevron in the place of the button: always at the right
/// edge and in the middle of the row's height, also when the value has gone under the name.
struct GooseRowFace<Lead: View, Under: View, Trail: View, End: View>: View {
    @ScaledMetric(relativeTo: .body) private var titleLine: CGFloat = 22

    private let title: String
    private let muted: Bool
    private let lines: [GooseRowText]
    private let minHeight: CGFloat
    private let centresLead: Bool
    private let opens: Bool
    private let lead: Lead
    private let under: Under
    private let trail: Trail
    private let end: End

    init(title: String, muted: Bool, lines: [GooseRowText], minHeight: CGFloat, centresLead: Bool = false, opens: Bool = false,
         @ViewBuilder lead: () -> Lead, @ViewBuilder under: () -> Under, @ViewBuilder trail: () -> Trail,
         @ViewBuilder end: () -> End) {
        self.title = title
        self.muted = muted
        self.lines = lines
        self.minHeight = minHeight
        self.centresLead = centresLead
        self.opens = opens
        self.lead = lead()
        self.under = under()
        self.trail = trail()
        self.end = end()
    }

    var body: some View {
        GooseRowLayout(minHeight: minHeight, centresLead: centresLead, opens: opens) {
            HStack(spacing: GooseSpacing.s8) { lead }
                .frame(minHeight: titleLine)
            VStack(alignment: .leading, spacing: 0) {
                // No line limit: a name wraps.
                GooseText(title, role: .rowTitle, color: muted ? .textSecondary : .textPrimary)
                ForEach(lines.indices, id: \.self) { index in
                    GooseRowLineText(line: lines[index])
                        .padding(.top, index == 0 ? GooseSpacing.s4 : 0)
                }
                under
            }
            HStack(spacing: GooseSpacing.s12) { trail }
            HStack(spacing: 0) {
                if opens { GooseReadingChevron(opens: true) } else { end }
            }
            // Only measured: a name never breaks inside its longest word.
            GooseUnbroken(text: title, role: .rowTitle).hidden().accessibilityHidden(true)
        }
        .contentShape(Rectangle())
    }
}

extension GooseRowFace where End == EmptyView {
    init(title: String, muted: Bool, lines: [GooseRowText], minHeight: CGFloat, centresLead: Bool = false, opens: Bool = false,
         @ViewBuilder lead: () -> Lead, @ViewBuilder under: () -> Under, @ViewBuilder trail: () -> Trail) {
        self.init(title: title, muted: muted, lines: lines, minHeight: minHeight, centresLead: centresLead, opens: opens,
                  lead: lead, under: under, trail: trail, end: { EmptyView() })
    }
}

private struct GooseRowLineText: View {
    @Environment(\.gooseCoreTheme) private var theme

    let line: GooseRowText

    var body: some View {
        if line.tone == .none {
            words
        } else {
            HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s8) {
                GooseNoteDot(tone: line.tone)
                words
            }
        }
    }

    @ViewBuilder private var words: some View {
        if let amount = line.amount,
           let parts = Self.split(GooseText.keepTogether(line.text), at: GooseText.keepTogether(amount.text)) {
            // Joined from three pieces, so it takes `GooseText`'s breaks and its style by hand.
            (Text(verbatim: parts.before) + Text(verbatim: parts.amount).foregroundStyle(theme.color(.textPrimary))
                + Text(verbatim: parts.after))
                .gooseType(.detail, color: line.color)
                .accessibilityLabel(Text(verbatim: Self.plain(parts.before) + amount.spoken + Self.plain(parts.after)))
        } else {
            GooseText(line.text, role: .detail, color: line.color)
        }
    }

    /// Without the joining characters `keepTogether` put in, which are only for the eye. So the line is searched once, and what is
    /// said as an amount is always what is drawn in primary.
    private static func plain(_ drawn: String) -> String {
        drawn.replacingOccurrences(of: "\u{A0}", with: " ").replacingOccurrences(of: "\u{2060}", with: "")
    }

    /// The first place in `text` that reads `amount` and is not the tail of a longer number, such as the 3 mg of 13 mg.
    private static func split(_ text: String, at amount: String) -> (before: String, amount: String, after: String)? {
        guard !amount.isEmpty else { return nil }
        var from = text.startIndex
        while let found = text.range(of: amount, range: from..<text.endIndex) {
            let before = text[..<found.lowerBound].last
            let after = text[found.upperBound...].first
            if before.map({ !$0.isNumber && $0 != "." && $0 != "," }) ?? true, after.map({ !$0.isLetter && !$0.isNumber }) ?? true {
                return (String(text[..<found.lowerBound]), amount, String(text[found.upperBound...]))
            }
            from = found.upperBound
        }
        return nil
    }
}

/// Four parts: what stands before the title, the words, the value, and the button at the end. The value and the button stand
/// beside the words while all fit, or while they leave the words two fifths of the width to wrap in and the longest word of the
/// title fits there. Otherwise the value moves under the words, and the button stays at the right by the same measure. Only a
/// button with no room there moves under them too. The fifth part is the title's longest word, which is measured and not drawn.
/// With `opens` the fourth part is the chevron: 4 after the value, and always at the right.
private struct GooseRowLayout: Layout {
    private static let gap: CGFloat = GooseSpacing.s12
    private static let chevronGap: CGFloat = GooseSpacing.s4
    private static let leadGap: CGFloat = GooseSpacing.s8
    private static let below: CGFloat = GooseSpacing.s8
    private static let mostForTheRight: CGFloat = 0.6
    /// A title and one line. With more text than this there is at least 12 above and below it.
    private static let twoLines: CGFloat = 44

    let minHeight: CGFloat
    let centresLead: Bool
    let opens: Bool

    private struct Plan {
        var lead = CGSize.zero
        var words = CGSize.zero
        var value = CGSize.zero
        var end = CGSize.zero
        var indent: CGFloat = 0
        var valueBeside = true
        var endBeside = true
        /// The words, and what stands under them.
        var column: CGFloat = 0
        var content: CGFloat = 0
        var height: CGFloat = 0
    }

    private func arranged(width: CGFloat?, _ subviews: Subviews) -> (Plan, CGFloat) {
        var plan = Plan()
        plan.lead = subviews[0].sizeThatFits(.unspecified)
        plan.indent = plan.lead.width > 0 ? plan.lead.width + Self.leadGap : 0
        let ideal = subviews[1].sizeThatFits(.unspecified).width
        plan.value = subviews[2].sizeThatFits(.unspecified)
        plan.end = subviews[3].sizeThatFits(.unspecified)
        let value = plan.value.width > 0 ? plan.value.width + Self.gap : 0
        let end = plan.end.width > 0 ? plan.end.width + Self.gap : 0
        let atTheRight = value + endAfterValue(plan)
        let whole = plan.indent + ideal + atTheRight
        let width = width.map { $0.isFinite ? max(0, $0) : whole } ?? whole
        let longest = subviews[4].sizeThatFits(.unspecified).width
        /// The words keep enough room beside what is `wide` at the right.
        func leavesRoom(_ wide: CGFloat) -> Bool {
            plan.indent + wide <= width * Self.mostForTheRight && plan.indent + longest + wide <= width
        }
        plan.valueBeside = whole <= width || leavesRoom(atTheRight)
        plan.endBeside = opens || plan.valueBeside || end == 0 || plan.indent + max(ideal, plan.value.width) + end <= width
            || leavesRoom(end)
        let room = max(0, width - plan.indent - (plan.endBeside ? end : 0))
        let wordsRoom = plan.valueBeside ? max(0, width - plan.indent - atTheRight) : room
        plan.words = subviews[1].sizeThatFits(ProposedViewSize(width: wordsRoom, height: nil))
        plan.column = plan.words.height
        if !plan.valueBeside, value > 0 {
            plan.value = subviews[2].sizeThatFits(ProposedViewSize(width: room, height: nil))
            plan.column += Self.below + plan.value.height
        }
        if !plan.endBeside {
            plan.end = subviews[3].sizeThatFits(ProposedViewSize(width: room, height: nil))
            plan.column += Self.below + plan.end.height
        }
        plan.content = max(plan.column, plan.lead.height, plan.valueBeside ? plan.value.height : 0,
                           plan.endBeside ? plan.end.height : 0)
        let text = plan.valueBeside ? plan.words.height : max(plan.column, plan.lead.height)
        let margin: CGFloat = text > Self.twoLines ? GooseSpacing.s12 : GooseSpacing.s8
        plan.height = max(minHeight, text + 2 * margin, plan.content + 2 * GooseSpacing.s8)
        return (plan, width)
    }

    /// The button or the chevron, with the room between it and what stands before it on its line.
    private func endAfterValue(_ plan: Plan) -> CGFloat {
        guard plan.end.width > 0 else { return 0 }
        return plan.end.width + (opens && plan.value.width > 0 ? Self.chevronGap : Self.gap)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let (plan, width) = arranged(width: proposal.width, subviews)
        return CGSize(width: width, height: plan.height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let (plan, width) = arranged(width: bounds.width, subviews)
        let top = bounds.minY + (bounds.height - plan.content) / 2
        let wordsTop = top + (plan.content - plan.column) / 2
        let left = bounds.minX + plan.indent
        let right = bounds.minX + width
        func place(_ index: Int, _ size: CGSize, x: CGFloat, y: CGFloat) {
            subviews[index].place(at: CGPoint(x: x, y: y), anchor: .topLeading, proposal: ProposedViewSize(size))
        }
        func centred(_ size: CGSize) -> CGFloat { top + (plan.content - size.height) / 2 }

        subviews[4].place(at: bounds.origin, proposal: .unspecified)
        place(0, plan.lead, x: bounds.minX, y: centresLead ? centred(plan.lead) : wordsTop)
        place(1, plan.words, x: left, y: wordsTop)
        if plan.valueBeside {
            place(2, plan.value, x: right - endAfterValue(plan) - plan.value.width, y: centred(plan.value))
        } else {
            place(2, plan.value, x: left, y: wordsTop + plan.words.height + Self.below)
        }
        if plan.endBeside {
            place(3, plan.end, x: right - plan.end.width, y: centred(plan.end))
        } else {
            place(3, plan.end, x: left, y: wordsTop + plan.column - plan.end.height)
        }
    }
}

/// A pressed row is the next surface up, `reach` past both sides: Raised on the page, Pressed on a sheet or a card. An old
/// row has its margin inside, so it reaches no further.
struct GooseRowPressStyle: ButtonStyle {
    let inSheet: Bool
    var reach: CGFloat = GooseSpacing.pageMargin

    func makeBody(configuration: Configuration) -> some View {
        Pressed(configuration: configuration, inSheet: inSheet, reach: reach)
    }

    private struct Pressed: View {
        @Environment(\.gooseCoreTheme) private var theme

        let configuration: ButtonStyleConfiguration
        let inSheet: Bool
        let reach: CGFloat

        var body: some View {
            configuration.label
                .background {
                    if configuration.isPressed {
                        theme.color(inSheet ? .pressed : .raised).padding(.horizontal, -reach)
                    }
                }
        }
    }
}

/// A row that is a switch: a tap anywhere flips it.
struct GooseRowToggleStyle: ToggleStyle {
    let inSheet: Bool
    var reach: CGFloat = GooseSpacing.pageMargin

    func makeBody(configuration: Configuration) -> some View {
        Button { configuration.isOn.toggle() } label: { configuration.label }
            .buttonStyle(GooseRowPressStyle(inSheet: inSheet, reach: reach))
            .accessibilityRepresentation { Toggle(isOn: configuration.$isOn) { configuration.label } }
    }
}

/// A row with how much of a whole under it, over the full width, and then what there is to say about that: a vial with what is left,
/// a step of a titration with its doses, or an energy budget. It is a `GooseListRow` and a `GooseAmountBar`, and all of it opens the
/// same thing. The twin of `GooseBarRow` in `GooseListRow.kt`.
struct GooseBarRow<Under: View>: View {
    private let row: GooseListRow
    private let part: Double?
    private let whole: Double?
    private let wholeName: String
    private let open: (() -> Void)?
    private let under: Under

    init(title: String, detail: String?, note: String? = nil, mark: GooseMark?, kind: GooseRowKind, part: Double?, whole: Double?,
         wholeName: String, open: (() -> Void)? = nil, @ViewBuilder under: () -> Under) {
        row = GooseListRow(title: title, detail: detail, note: note, mark: mark, kind: kind, open: open)
        self.part = part
        self.whole = whole
        self.wholeName = wholeName
        self.open = open
        self.under = under()
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            row
            let barContent = VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                // The row has said how much, so a screen reader does not hear it twice.
                GooseAmountBar(part: part, whole: whole, wholeName: wholeName, width: .full).accessibilityHidden(true)
                VStack(alignment: .leading, spacing: GooseSpacing.s4) { under }
                    .accessibilityElement(children: .combine)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.bottom, GooseSpacing.s16)
            .contentShape(Rectangle())
            if let open {
                barContent.onTapGesture(perform: open)
            } else {
                barContent
            }
        }
    }
}

/// A Detail line with a dot before it, for a word that needs a look.
struct GooseDotLine: View {
    let text: String
    let tone: GooseTone

    var body: some View {
        HStack(alignment: .top, spacing: GooseSpacing.s8) {
            if tone != .none { GooseToneDot(tone: tone, role: .detail) }
            GooseText(text, role: .detail)
        }
    }
}
