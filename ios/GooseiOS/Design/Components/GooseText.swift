import GooseAppState
import GooseBiohack
import SwiftUI

/// The one way to draw text. The twin of `GooseText.kt`: same name, same parameters.
///
/// - `role`: one of the eleven text roles in `type.md`: `figureUnit`, `pageTitle`, `sectionTitle`, `value`, `rowTitle`,
///   `button`, `choice`, `body`, `detail`, `axis`, `raw`. The twelfth, the dot-matrix figure, is `GooseFigure`.
/// - `color`: the role's own unless given.
/// - `lines`: pass 1 only for a `pageTitle` or a dock label. A name, a value and a button always wrap.
/// - `digits`: `figureUnit`, `value` and `axis` have tabular digits. Pass true to turn them on for one text in another
///   role, only when it is a date or a time that changes or lines up in a column.
/// - `spoken`: what VoiceOver says instead.
///
/// Lines break by the rule in `type.md`, see `keepTogether`.
struct GooseText: View {
    private enum Source {
        case words(String)
        case readout(GooseReadout)
    }

    @Environment(\.gooseTheme) private var theme

    private let source: Source
    private let role: GooseTypeRole
    private let color: GooseColorRole?
    private let lines: Int?
    private let digits: Bool
    private let spoken: String?

    init(_ text: String, role: GooseTypeRole, color: GooseColorRole? = nil, lines: Int? = nil, digits: Bool = false,
         spoken: String? = nil) {
        self.init(source: .words(text), role: role, color: color, lines: lines, digits: digits, spoken: spoken)
    }

    /// A number from the formatter: the number in `role`, its unit in `body`, secondary. A unit is never larger than its
    /// number, so in `detail` and `axis` it keeps the role. The readout says whether a space stands between them: `91 ms`,
    /// `82%`. It is one piece of text, so a number and its unit stay on one line. The readout brings its own `spoken` words.
    init(_ text: GooseReadout, role: GooseTypeRole, color: GooseColorRole? = nil, lines: Int? = nil, digits: Bool = false,
         spoken: String? = nil) {
        self.init(source: .readout(text), role: role, color: color, lines: lines, digits: digits, spoken: spoken)
    }

    private init(source: Source, role: GooseTypeRole, color: GooseColorRole?, lines: Int?, digits: Bool, spoken: String?) {
        self.source = source
        self.role = role
        self.color = color
        self.lines = lines
        self.digits = digits
        self.spoken = spoken
    }

    var body: some View {
        switch source {
        case .words(let words):
            // VoiceOver reads the words as they were given, without the joining characters.
            styled(face(Self.keepTogether(words)), spoken: spoken ?? words)
        case .readout(let readout):
            styled(joined(readout), spoken: spoken ?? readout.spoken)
        }
    }

    private func styled(_ text: Text, spoken: String) -> some View {
        text
            .gooseType(role, color: color)
            .lineLimit(lines)
            .accessibilityLabel(Text(verbatim: spoken))
    }

    private func face(_ words: String) -> Text {
        digits ? Text(verbatim: words).monospacedDigit() : Text(verbatim: words)
    }

    private func joined(_ readout: GooseReadout) -> Text {
        var text = Text(verbatim: "")
        for (index, part) in readout.parts.enumerated() {
            if index > 0 { text = text + unitFace(Self.nbsp) }
            text = text + face(Self.keepTogether(part.number))
            if let unit = part.unit, !unit.isEmpty {
                text = text + unitFace((part.spaced ? Self.nbsp : "") + Self.keepTogether(unit))
            }
        }
        return text
    }

    private func unitFace(_ words: String) -> Text {
        Text(verbatim: words)
            .font(GooseFonts.font(unitRole))
            .tracking(unitRole.spec.letterSpacing)
            .foregroundStyle(theme.color(.textSecondary))
    }

    private var unitRole: GooseTypeRole {
        role.spec.size > GooseTypeRole.body.spec.size ? .body : role
    }
}

extension GooseText {
    /// A space no line breaks at.
    fileprivate nonisolated static let nbsp = "\u{A0}"
    /// Draws nothing, and no line breaks beside it.
    private nonisolated static let wj = "\u{2060}"

    /// A month's name, short or in full.
    private nonisolated static let month =
        "(?:Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|June?"
        + "|July?|Aug(?:ust)?|Sep(?:tember)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)"

    /// What stays on one line, each found with the spaces it holds. The same patterns, in the same order, as the Kotlin
    /// twin.
    private nonisolated static let whole = try? NSRegularExpression(pattern: [
        #"\([^()\n]{1,24}\)"#, // a name's brackets: `(SC Weekly)`
        #"(?<![\p{L}\p{N}.,:])(?:(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun)(?:[a-z]*day)? )?[0-9]{1,2} \#(month)(?: [0-9]{4})?(?![\p{L}\p{N}])"#, // `Tue 22 Dec`
        #"(?<!\p{L})\#(month) [0-9]{4}(?![\p{L}\p{N}])"#, // `December 2026`
        #"(?<![\p{L}\p{N}.,:])[0-9,]+h [0-9]{1,2}m(?!\p{L})"#, // `7h 40m`
        #"(?<![\p{L}\p{N}.,:])(?<!\p{L}-)[0-9](?:[0-9.,:]*[0-9])? (?:to|of) (?=[−+]?[0-9]|under )"#, // the start of a range or a count: `106 to 190 mg`, `22:18 to 06:45`, `2 of 4`
        #"(?<![\p{L}\p{N}.,:])[0-9,]+ days? and (?=[0-9])"#, // the start of a length in two parts: `3 days and 12 hours`
        #"(?<![\p{L}\p{N}.,:])(?<!\p{L}-)[0-9](?:[0-9.,]*[0-9])? (?:more )?[\p{L}°%][^ \n]*(?: est\.| (?:rounded|assumed)(?!\p{L}))?"#, // `0.125 mg`, `83 mg est.`, `8.3 units rounded`, `70 kg assumed`
        #"[^ \n]+ (?:est\.|(?:rounded|assumed)(?!\p{L}))"#, // a unit alone: `mg est.`, `units rounded`, `kg assumed`
        #"(?<![\p{N}.,:])[0-9]{1,2}:[0-9]{2} (?:local time|on this phone|[^\p{Ll} ,\n][^ ,\n]*(?: [^ ,\n]+){0,3} time)(?!\p{L})"#, // `21:00 New York time`, `18:00 on this phone`
        #"(?<!\p{L})[Uu]nder (?=[0-9])"#, // `under 0.01`. This and the next four hold only the space, so what follows can hold on too
        #"(?<!\p{L})[Nn]ot? (?=[^ \n])"#, // `Not connected`, `no draw`
        #"(?<!\p{L})was (?=[0-9]|under )"#, // `was 5`
        #"(?<!\p{L})chosen from (?=[0-9])"#, // `chosen from 2`
        #"(?<!\p{L})Vial (?=[\p{Lu}\p{N}#])"#, // `Vial A`
    ].joined(separator: "|"))

    /// A hyphen inside a name, and the slash of a unit such as `mg/mL`.
    private nonisolated static let joint = try? NSRegularExpression(
        pattern: #"(?<=[\p{L}\p{N}])(-(?=[\p{L}\p{N}])|/(?=(?:mL|dL|L|kg|min|h|day)(?!\p{L})))"#)

    /// `text` with the "Breaks" rule of `type.md` in it: a number holds on to the word after it, a date and a hyphenated
    /// name stay whole, and a name in brackets breaks before the bracket. It looks the same and only breaks elsewhere.
    /// Brackets with more than 24 characters are a sentence, not part of a name, and break as usual.
    nonisolated static func keepTogether(_ text: String) -> String {
        guard text.contains(where: { $0 == " " || $0 == "-" || $0 == "/" }) else { return text }
        let out = NSMutableString(string: text)
        // A space and `nbsp` are both one unit long, so every range found in `text` still fits `out`.
        for match in whole?.matches(in: text, range: NSRange(location: 0, length: out.length)) ?? [] {
            out.replaceOccurrences(of: " ", with: nbsp, options: [], range: match.range)
        }
        joint?.replaceMatches(in: out, range: NSRange(location: 0, length: out.length), withTemplate: "$1" + wj)
        return out as String
    }
}

extension DynamicTypeSize {
    /// The phone's text size is more than two steps above the default: a metric row stacks.
    var isLargerThanTwoSteps: Bool { self > .xxLarge }
}
