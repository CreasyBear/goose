import GooseAppState
import GooseBiohack
import SwiftUI

/// How high the figure is: 40 inside the day dial, 56 on a journal page, a capture sheet and for a figure with a decimal
/// point or a comma, 72 on a metric detail page with a whole number.
enum GooseFigureSize: Hashable, Sendable {
    case small, medium, large

    fileprivate var height: CGFloat {
        switch self {
        case .small: 40
        case .medium: 56
        case .large: 72
        }
    }
}

/// The one supporting figure. A draw comes only as a whole `GooseDraw`, so its units never stand there without the vial
/// and its strength. A reading can have a tone: its dot stands before the label, "High", or before the line, "Above 100 mg".
enum GooseSupporting {
    case reading(label: String, shown: GooseShown, line: String?, tone: GooseTone = .none, toneAt: GooseTonePlace = .label)
    case draw(GooseDraw)
}

/// Which words of a supporting reading its dot belongs to.
enum GooseTonePlace: Hashable, Sendable {
    case label, line
}

/// The one large number of a page. The twin of `GooseFigure.kt`: same name, same parameters.
///
/// - `shown`: the whole readout. Each number is in dots and has its unit beside it, so `7h 40m` is two numbers. The dots
///   draw digits, the decimal point, the comma and the colon of a time, `23:00`, and nothing else: a number with a sign is in
///   Space Grotesk at the figure's height. Letters, such as `under 0.01`, are Space Grotesk 28 on 32 at first. A missing value
///   is the dash with its reason beside it.
/// - `label`: above, in Body: what kind of number it is.
/// - `status`: "Above 50 mg" with the dot of its tone, at the right end of the label's line, at least 12 from the label. When
///   it cannot be, it goes under the label, at the left.
/// - `supporting`: on the right, at least 12 away. When it cannot be, it goes under the figure, still at the right.
/// - `unitMenu`: on a capture sheet only. The unit is larger and primary, has a down arrow and opens the menu. While
///   the readout has no unit, as while nothing is typed, its `label` stands there: the unit's sign, or "Choose a unit". One
///   that is off has no arrow and is no button: the unit is only read, and it is no part of the number's button either.
/// - `edit`: opens the keyboard. With it, the reason of a missing value is only read aloud, because the control itself asks.
///   One that is off asks nothing, so the figure is then as it is without one.
///
/// It grows to 1.2 times at most and stays in dots. The line it stands on is as high for a dash as for a number, so nothing
/// under it moves when the number comes. When it is too wide even alone, the word after the unit gives way first: `est.`,
/// `rounded` or `assumed` goes under the amount. Then the number gets smaller, in steps of a tenth, and its unit never does:
/// nobody may read an amount without it. It is never under 12 high, and never on another line than its unit. That fits,
/// because an amount has 12 digits at most: what is typed goes through `GooseFormatter.takesDigits` where it is typed. `under`
/// or `over` stays with its number on one line and gets smaller with it. Only words with no digit, such as
/// `Amount not recorded`, keep their size and break between words, and there the unit may go under them.
struct GooseFigure: View {
    /// The ways to draw the figure. `forms` has those of a value, from the one it should have to the last resort.
    private enum Form: Hashable {
        /// On one line, the number at this share of its own size. With `wordUnder` the word after the unit stands under it.
        case beside(CGFloat, wordUnder: Bool = false)
        /// The words, or the reason of a missing value, take more lines.
        case broken(wordUnder: Bool = false)
        /// Words, or a dash, over the unit, which may break too.
        case unitUnder

        var share: CGFloat {
            if case .beside(let share, _) = self { return share }
            return 1
        }

        var breaks: Bool {
            if case .broken = self { return true }
            return false
        }

        var hasWordUnder: Bool {
            switch self {
            case .beside(_, let wordUnder), .broken(let wordUnder): wordUnder
            case .unitUnder: false
            }
        }
    }

    private static let mostGrowth = 1.2
    /// The least height of a number.
    private static let leastHeight: CGFloat = 12

    @Environment(\.gooseTheme) private var theme
    @Environment(\.gooseNumeralStyle) private var numeralStyle
    /// `figureUnit` grows with this style too.
    @ScaledMetric(relativeTo: .title3) private var hundred = 100.0

    private let shown: GooseShown
    private let label: String?
    private let status: (text: String, tone: GooseTone)?
    private let size: GooseFigureSize
    private let supporting: GooseSupporting?
    private let unitMenu: GooseAction?
    private let edit: GooseAction?

    init(shown: GooseShown, label: String? = nil, status: (text: String, tone: GooseTone)? = nil, size: GooseFigureSize,
         supporting: GooseSupporting? = nil, unitMenu: GooseAction? = nil, edit: GooseAction? = nil) {
        self.shown = shown.withReason()
        self.label = label
        self.status = status
        self.size = size
        self.supporting = supporting
        self.unitMenu = unitMenu
        self.edit = edit.flatMap { $0.enabled ? $0 : nil }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            // The figure's own words begin with them.
            above.accessibilityHidden(true)
            if let support = supporting.map(Support.init) {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .bottom, spacing: 0) {
                        line(.beside(1))
                        Spacer(minLength: GooseSpacing.s12)
                        SupportView(support: support).fixedSize(horizontal: true, vertical: false)
                    }
                    HStack(alignment: .bottom, spacing: GooseSpacing.s12) {
                        line(.beside(1)).layoutPriority(1)
                        GooseBreakable { SupportView(support: support) } pieces: { support.pieces }
                            .frame(maxWidth: .infinity, alignment: .trailing)
                    }
                    ForEach(forms, id: \.self) { form in
                        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                            line(form)
                            SupportView(support: support).frame(maxWidth: .infinity, alignment: .trailing)
                        }
                    }
                }
            } else {
                ViewThatFits(in: .horizontal) {
                    ForEach(forms, id: \.self) { line($0) }
                }
            }
        }
    }

    /// The label, and the status at its right. Side by side the label is on one line, else the status goes under it.
    @ViewBuilder
    private var above: some View {
        if let status {
            let words = Noted(tone: status.tone) { GooseText(status.text, role: .detail) }
            ViewThatFits(in: .horizontal) {
                HStack(alignment: .firstTextBaseline, spacing: 0) {
                    if let label { GooseText(label, role: .body) }
                    Spacer(minLength: GooseSpacing.s12)
                    words
                }
                VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                    if let label { GooseText(label, role: .body) }
                    words
                }
            }
        } else if let label {
            GooseText(label, role: .body)
        }
    }

    /// What is read aloud for the number: what it is, its status, and the whole value with its unit.
    private var said: [String?] { [label, status.map { gooseSpokenForm($0.text) }, shown.aloud()] }

    // MARK: The figure

    private var growth: Double { min(Self.mostGrowth, hundred / 100) }
    private var lineHeight: CGFloat { size.height * growth }

    /// The sizes a number can have, as shares of its own, down to the last that is still 12 high. With a word in it, it is
    /// text, which has a height of its own and grows as every text does.
    private func shares(_ readout: GooseReadout) -> [CGFloat] {
        let own = Self.hasLetters(readout) ? CGFloat(Self.wordsSize.size * hundred / 100) : lineHeight
        return (1...10).reversed().map { CGFloat($0) / 10 }.filter { own * $0 >= Self.leastHeight }
    }

    private var forms: [Form] {
        switch shown {
        case .value(let readout):
            let own = readout.parts.last?.unit ?? ""
            let unit = own.isEmpty ? unitMenu?.label ?? "" : own
            let hasWord = Self.unitAndWord(own).word != nil
            if Self.isWords(readout) {
                let broken: [Form] = hasWord ? [.beside(1, wordUnder: true), .broken(wordUnder: true)] : [.broken()]
                return [.beside(1)] + broken + (unit.isEmpty ? [] : [.unitUnder])
            }
            let sizes = shares(readout)
            return hasWord ? [.beside(1)] + sizes.map { Form.beside($0, wordUnder: true) } : sizes.map { Form.beside($0) }
        case .missing:
            return [.beside(1)] + (edit == nil ? [.broken()] : []) + (unitMenu != nil ? [.unitUnder] : [])
        case .loading:
            return [.beside(1)]
        }
    }

    private static func hasLetters(_ readout: GooseReadout) -> Bool {
        readout.parts.contains { $0.number.contains(where: \.isLetter) }
    }

    /// Words alone, which may break. With a digit in it, `over 999,999 mg`, it is a number and never breaks.
    private static func isWords(_ readout: GooseReadout) -> Bool {
        hasLetters(readout) && !readout.parts.contains { $0.number.contains(where: \.isNumber) }
    }

    /// The word after a unit, which may stand under the amount: `rounded` in `mg rounded`. `of 5` and `of 30 s` have none.
    private static func unitAndWord(_ unit: String) -> (unit: String, word: String?) {
        guard let space = unit.firstIndex(of: " ") else { return (unit, nil) }
        let word = String(unit[unit.index(after: space)...])
        return ["est.", "rounded", "assumed"].contains(word) ? (String(unit[..<space]), word) : (unit, nil)
    }

    @ViewBuilder
    private func line(_ form: Form) -> some View {
        Group {
            switch shown {
            case .value(let readout): value(readout, form)
            case .missing(let reason): missing(reason, form)
            case .loading:
                GoosePlaceholder(width: lineHeight)
                    .frame(height: lineHeight)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(Text(verbatim: said.compactMap { $0 }.joined(separator: ", ")))
            }
        }
        .frame(minHeight: lineHeight, alignment: .bottomLeading)
    }

    @ViewBuilder
    private func value(_ readout: GooseReadout, _ form: Form) -> some View {
        let last = readout.parts.last
        if form == .unitUnder {
            unitUnder(last?.unit) {
                speaking(said, height: CGFloat(Self.wordsSize.line)) { numbers(readout, form, leavesUnit: true) }
            }
        } else {
            let gap = last.map { gapAfter($0, form.share) } ?? GooseSpacing.s8
            let height: CGFloat = Self.hasLetters(readout) ? CGFloat(Self.wordsSize.line) * form.share : lineHeight * form.share
            let (unit, word) = Self.unitAndWord(last?.unit ?? "")
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                // The unit has its room first. What is left is for the number.
                HStack(alignment: .lastTextBaseline, spacing: gap) {
                    speaking(said, height: height) { numbers(readout, form, leavesUnit: unitMenu != nil) }
                    if let unitMenu { menuUnit(unitMenu, form.hasWordUnder ? unit : last?.unit, gap: gap, form) }
                }
                .frame(minHeight: lineHeight, alignment: .bottomLeading)
                // The number has said it.
                if form.hasWordUnder, let word { GooseText(word, role: .detail).accessibilityHidden(true) }
            }
        }
    }

    /// Every number of the readout with its unit beside it. The last unit is left out where it stands outside the button. Only
    /// its word goes under the amount: a word on an earlier unit stays there, or nobody would see which number it is about.
    private func numbers(_ readout: GooseReadout, _ form: Form, leavesUnit: Bool) -> some View {
        HStack(alignment: .lastTextBaseline, spacing: GooseSpacing.s12) {
            ForEach(Array(readout.parts.enumerated()), id: \.offset) { index, part in
                let ink: GooseColorRole = readout.isAssumed ? .textSecondary : .textPrimary
                HStack(alignment: .lastTextBaseline, spacing: gapAfter(part, form.share)) {
                    if form.breaks {
                        GooseBreakable { face(part.number, form.share, ink: ink) } pieces: {
                            GooseUnbroken(text: part.number, role: .figureUnit).environment(\.gooseFigureTextSize, Self.wordsSize)
                        }
                    } else {
                        face(part.number, form.share, ink: ink)
                    }
                    let isLast = index == readout.parts.count - 1
                    if let unit = part.unit, !unit.isEmpty, !leavesUnit || !isLast {
                        unitText(form.hasWordUnder && isLast ? Self.unitAndWord(unit).unit : unit, form)
                    }
                }
            }
        }
    }

    private static let wordsSize = GooseFigureTextSize(size: 28, line: 32)

    /// Only beside dots does every unit stand off. In plain digits `%` touches its number, as in a text.
    private func gapAfter(_ part: GooseReadoutPart, _ share: CGFloat) -> Double {
        matrixOf(part.number, share) != nil || part.spaced ? GooseSpacing.s8 : GooseSpacing.zero
    }

    @ViewBuilder
    private func face(_ number: String, _ share: CGFloat, ink: GooseColorRole) -> some View {
        if number.contains(where: \.isLetter) {
            let isNumber = number.contains(where: \.isNumber)
            GooseText(number, role: .figureUnit, color: ink, lines: isNumber ? 1 : nil)
                .environment(\.gooseFigureTextSize,
                             GooseFigureTextSize(size: Self.wordsSize.size * Double(share), line: Self.wordsSize.line * Double(share)))
                .fixedSize(horizontal: isNumber, vertical: false)
        } else if let matrix = matrixOf(number, share) {
            dots(matrix, theme.color(ink))
        } else {
            plain(number, share, ink: ink)
        }
    }

    /// The dots of a number, seven rows in the figure's exact height. `nil` when it is not drawn in dots.
    private func matrixOf(_ number: String, _ share: CGFloat) -> CoreMatrix? {
        guard numeralStyle == .dotMatrix, Self.isForDots(number) else { return nil }
        return CoreMatrix.layout(number, pitch: lineHeight * share / 7)
    }

    /// The colon is for a clock time that is the figure of the page, such as tonight's bedtime.
    private static func isForDots(_ number: String) -> Bool {
        number.contains(where: \.isNumber) && number.allSatisfy { $0.isNumber || ".,:".contains($0) }
    }

    private func dots(_ matrix: CoreMatrix, _ ink: Color) -> some View {
        Canvas { context, _ in
            context.fill(matrix.path(radius: matrix.pitch * CoreMatrix.dotRadiusRatio), with: .color(ink))
        }
        .frame(width: matrix.size.width, height: matrix.size.height)
        // The feet of the digits. A comma goes one row deeper, and does not make the line higher.
        .alignmentGuide(.lastTextBaseline) { _ in matrix.pitch * (6.5 + CoreMatrix.dotRadiusRatio) }
        .padding(.bottom, 7 * matrix.pitch - matrix.size.height)
    }

    /// The dash, a number with a sign, and every number when the user chose plain digits.
    private func plain(_ text: String, _ share: CGFloat, ink: GooseColorRole) -> some View {
        let height = Double(lineHeight * share)
        return GooseText(text, role: .figureUnit, color: ink, lines: 1)
            .environment(\.gooseFigureTextSize, GooseFigureTextSize(size: height, line: height, grows: false))
            .fixedSize()
            .frame(height: height)
    }

    @ViewBuilder
    private func missing(_ reason: GooseMissing, _ form: Form) -> some View {
        let dash = speaking(said, height: lineHeight) { plain(GooseFormatter.noValue, 1, ink: .textTertiary) }
        if form == .unitUnder {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                unitUnder(nil) { dash }
                why(reason)
            }
        } else {
            let first = HStack(alignment: .lastTextBaseline, spacing: GooseSpacing.s8) {
                dash
                if let unitMenu { menuUnit(unitMenu, nil, gap: GooseSpacing.s8, form) }
            }
            if form.breaks {
                VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                    first
                    GooseBreakable { why(reason) } pieces: { GooseUnbroken(text: reason.text, role: .body) }
                }
            } else {
                HStack(alignment: .lastTextBaseline, spacing: GooseSpacing.s8) {
                    first
                    why(reason)
                }
            }
        }
    }

    /// The reason of a missing value. With an `edit` the control itself asks.
    @ViewBuilder
    private func why(_ reason: GooseMissing) -> some View {
        if edit == nil { GooseText(reason.text, role: .body).accessibilityHidden(true) }
    }

    /// Words or a dash over the last unit, `own` or the menu's. With a menu to open they stand 20 apart, so that their tap areas,
    /// 8 under the number and 12 over the unit, do not overlap.
    private func unitUnder<Number: View>(_ own: String?, @ViewBuilder _ number: () -> Number) -> some View {
        VStack(alignment: .leading, spacing: unitMenu?.enabled == true ? GooseSpacing.s20 : GooseSpacing.s4) {
            number()
            if let unitMenu {
                menuUnit(unitMenu, own, gap: GooseSpacing.s8, .unitUnder)
            } else if let own {
                // The number has said it.
                unitText(own, .unitUnder).accessibilityHidden(true)
            }
        }
    }

    /// `content`, which is `height` high, says `words`, and opens the keyboard when there is an `edit`.
    @ViewBuilder
    private func speaking<Content: View>(_ words: [String?], height: CGFloat, @ViewBuilder _ content: () -> Content) -> some View {
        let words = Text(verbatim: words.compactMap { $0 }.joined(separator: ", "))
        if let edit {
            let reach = tapReach(height)
            Button { edit.run() } label: {
                content()
                    .padding(reach)
                    .contentShape(Rectangle())
                    .padding(EdgeInsets(top: -reach.top, leading: -reach.leading, bottom: -reach.bottom, trailing: -reach.trailing))
            }
            .buttonStyle(GoosePressButtonStyle())
            .accessibilityLabel(words)
            .accessibilityHint(Text(verbatim: edit.spoken))
        } else {
            content().accessibilityElement(children: .ignore).accessibilityLabel(words)
        }
    }

    /// How much further than the number its tap area reaches, without moving anything: 8, and as much more as it takes to be
    /// 44 both ways, also for a single digit, which is at least 0.6 as wide as it is high. What it lacks in width it takes at
    /// the start: where the unit opens a menu, the unit's own area begins at the end of the number.
    private func tapReach(_ height: CGFloat) -> EdgeInsets {
        let least: CGFloat = 44, eight: CGFloat = 8
        let end: CGFloat = unitMenu?.enabled == true ? 0 : eight
        let side = max(eight, (least - height) / 2)
        return EdgeInsets(top: side, leading: max(eight, least - 0.6 * height - end), bottom: side, trailing: end)
    }

    // MARK: Its unit

    private var unitSize: GooseFigureTextSize {
        if unitMenu != nil { return GooseFigureTextSize(size: 24, line: 28) }
        return size == .large ? GooseFigureTextSize(size: 28, line: 32) : GooseFigureTextSize(size: 20, line: 24)
    }

    /// As wide as it is. Only on a line of its own, under words, does it get no more than there is.
    private func unitText(_ unit: String, _ form: Form) -> some View {
        GooseText(unit, role: .figureUnit, color: unitMenu == nil ? .textSecondary : .textPrimary, lines: form == .unitUnder ? nil : 1)
            .environment(\.gooseFigureTextSize, unitSize)
            .fixedSize(horizontal: form != .unitUnder, vertical: form != .unitUnder)
    }

    /// The unit on a capture sheet, `gap` after the number and outside its button: the readout's own, or the menu's label
    /// when that has none. It opens the menu, or is only read when the menu is off. The number has said its own unit already.
    @ViewBuilder
    private func menuUnit(_ menu: GooseAction, _ own: String?, gap: Double, _ form: Form) -> some View {
        let unit = own.flatMap { $0.isEmpty ? nil : $0 }
        if menu.enabled {
            unitButton(unit ?? menu.label, menu, gap: gap, form)
        } else {
            unitText(unit ?? menu.label, form)
                .accessibilityLabel(Text(verbatim: gooseSpokenForm(menu.label)))
                .accessibilityHidden(unit != nil)
        }
    }

    private func unitButton(_ unit: String, _ menu: GooseAction, gap: Double, _ form: Form) -> some View {
        Button { menu.run() } label: {
            HStack(alignment: .lastTextBaseline, spacing: GooseSpacing.s4) {
                unitText(unit, form)
                Image(systemName: "chevron.down")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(theme.color(.textTertiary))
            }
            // The tap area is 44 both ways without moving anything. It ends where that of the number begins.
            .padding(.leading, gap)
            .padding(.trailing, GooseSpacing.s8)
            .padding(.vertical, GooseSpacing.s12)
            .contentShape(Rectangle())
            .padding(.leading, -gap)
            .padding(.trailing, -GooseSpacing.s8)
            .padding(.vertical, -GooseSpacing.s12)
        }
        .buttonStyle(GoosePressButtonStyle())
        .accessibilityLabel(Text(verbatim: menu.spoken))
        .accessibilityValue(Text(verbatim: gooseSpokenForm(unit)))
    }

    /// The formatter's dash as a readout.
    fileprivate nonisolated static let noValue = GooseReadout(parts: [GooseReadoutPart(number: GooseFormatter.noValue)])
}

// MARK: - The supporting figure

private struct Support {
    let label: String
    let shown: GooseShown
    /// The caller's, or the draw's.
    let line: String?
    let problem: String?
    let labelTone: GooseTone
    let lineTone: GooseTone

    init(_ supporting: GooseSupporting) {
        switch supporting {
        case .reading(let label, let shown, let line, let tone, let toneAt):
            self.label = label
            self.shown = shown.withReason()
            self.line = line
            problem = nil
            labelTone = toneAt == .label ? tone : .none
            lineTone = toneAt == .line ? tone : .none
        case .draw(let draw):
            label = draw.label
            shown = .value(draw.value)
            line = draw.line
            problem = draw.problem
            labelTone = .none
            lineTone = .none
        }
    }

    /// Under the value. A dash has its reason there, also when there is another line.
    var lines: [(text: String, tone: GooseTone)] {
        var lines: [(text: String, tone: GooseTone)] = []
        if case .missing(let missing) = shown { lines.append((missing.text, .none)) }
        if let line { lines.append((line, lineTone)) }
        return lines
    }

    var spoken: String {
        [label, shown.aloud(), line.map(gooseSpokenForm), problem].compactMap { $0 }.joined(separator: ", ")
    }

    /// What no line of it can be narrower than.
    @MainActor @ViewBuilder var pieces: some View {
        Noted(tone: labelTone) { GooseUnbroken(text: label, role: .detail) }
        GooseShownValue(shown: shown)
        ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
            Noted(tone: line.tone) { GooseUnbroken(text: line.text, role: .detail) }
        }
        if let problem { GooseText(problem, role: .detail).fixedSize() }
    }
}

/// Words with the dot of their tone 8 before them, or the words alone.
private struct Noted<Words: View>: View {
    let tone: GooseTone
    @ViewBuilder let words: () -> Words

    var body: some View {
        if tone == .none {
            words()
        } else {
            HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s8) {
                GooseNoteDot(tone: tone)
                words()
            }
        }
    }
}

private struct SupportView: View {
    let support: Support

    var body: some View {
        VStack(alignment: .trailing, spacing: GooseSpacing.s4) {
            Noted(tone: support.labelTone) { GooseText(support.label, role: .detail) }
            GooseShownValue(shown: support.shown)
            ForEach(Array(support.lines.enumerated()), id: \.offset) { _, line in
                Noted(tone: line.tone) { GooseText(line.text, role: .detail) }
            }
            if let problem = support.problem {
                Noted(tone: .middle) { GooseText(problem, role: .detail) }
            }
        }
        .multilineTextAlignment(.trailing)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: support.spoken))
    }
}

/// A value in a supporting figure or a row: the whole readout, the dash, or the bar while it is coming.
struct GooseShownValue: View {
    let shown: GooseShown

    var body: some View {
        switch shown.withReason() {
        case .value(let readout):
            GooseText(readout, role: .value, color: readout.isAssumed ? .textSecondary : nil)
                .fixedSize(horizontal: true, vertical: false)
        case .missing:
            GooseText(GooseFigure.noValue, role: .value, color: .textTertiary).fixedSize()
        case .loading:
            // As high as the line that will come.
            GooseText(GooseFigure.noValue, role: .value).fixedSize().hidden()
                .overlay(alignment: .trailing) { GoosePlaceholder(width: 56) }
                .frame(minWidth: 56, alignment: .trailing)
                .accessibilityHidden(true)
        }
    }
}

// MARK: - Shared with the rows

/// A text of the formatter's that came as a text and not as a readout, as it is read aloud: `+12 against 7 days`.
func gooseSpokenForm(_ text: String) -> String { GooseReadout(parts: [GooseReadoutPart(number: text)]).spoken }

extension GooseReadout {
    /// A number nobody gave, from `GooseFormatter.assumed`: `70 kg assumed`. It is secondary wherever it stands.
    var isAssumed: Bool { parts.last?.unit?.split(separator: " ").last == "assumed" }
}

/// The dot before a word that has a tone. It says nothing itself: the word does.
struct GooseNoteDot: View {
    @Environment(\.gooseTheme) private var theme
    let tone: GooseTone

    var body: some View {
        if let role = tone.bandRole {
            Circle()
                .fill(theme.color(role))
                .frame(width: 8, height: 8)
                // In the middle of the small letters.
                .alignmentGuide(.firstTextBaseline) { $0[.bottom] + 1 }
                .accessibilityHidden(true)
        }
    }
}

/// The pieces of a text that never break, one under the other. As wide as the widest.
struct GooseUnbroken: View {
    let text: String
    let role: GooseTypeRole

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            ForEach(Array(GooseText.keepTogether(text).split(separator: " ").enumerated()), id: \.offset) { _, piece in
                GooseText(String(piece), role: role).fixedSize()
            }
        }
    }
}

/// Text that `ViewThatFits` takes for as long as it can break between words. `ViewThatFits` asks a view for its ideal
/// width, and that of a text is all of it on one line. Here it is the width of the widest of `pieces`, or as much more as
/// it takes to stay within `mostLines`.
struct GooseBreakable<Content: View, Pieces: View>: View {
    private let mostLines: Int?
    private let content: () -> Content
    private let pieces: () -> Pieces

    init(mostLines: Int? = nil, @ViewBuilder content: @escaping () -> Content, @ViewBuilder pieces: @escaping () -> Pieces) {
        self.mostLines = mostLines
        self.content = content
        self.pieces = pieces
    }

    var body: some View {
        GooseBreakableLayout(mostLines: mostLines) {
            ZStack(alignment: .topLeading) { content() }
            VStack(alignment: .leading, spacing: 0) { pieces() }
                .hidden()
                .accessibilityHidden(true)
        }
    }
}

/// It never gives the text a height. A text that is offered a hair less than its two lines draws one, and cuts it: "Resting he…".
private struct GooseBreakableLayout: Layout {
    let mostLines: Int?

    private static func wide(_ width: CGFloat?) -> ProposedViewSize { ProposedViewSize(width: width, height: nil) }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard subviews.count == 2 else { return .zero }
        let text = subviews[0]
        guard proposal.width == nil else { return text.sizeThatFits(Self.wide(proposal.width)) }
        let whole = text.sizeThatFits(.unspecified)
        var width = min(whole.width, subviews[1].sizeThatFits(.unspecified).width)
        func height(_ width: CGFloat) -> CGFloat { text.sizeThatFits(Self.wide(width)).height }
        if let mostLines {
            while width < whole.width, height(width) > whole.height * CGFloat(mostLines) + 1 { width += 4 }
        }
        width = min(width, whole.width)
        return CGSize(width: width, height: height(width))
    }

    /// The lines of the text, so that what stands beside it finds its baseline.
    func explicitAlignment(of guide: VerticalAlignment, in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews,
                           cache: inout ()) -> CGFloat? {
        subviews.first?.dimensions(in: Self.wide(bounds.width))[explicit: guide]
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for (index, subview) in subviews.enumerated() {
            subview.place(at: bounds.origin, proposal: index == 0 ? Self.wide(bounds.width) : .unspecified)
        }
    }
}
