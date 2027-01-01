import GooseAppState
import GooseBiohack
import SwiftUI

/// One measurement in a list: name and comparison, range track, value, chevron. The twin of `GooseMetricRow.kt`: same name,
/// same parameters.
///
/// - `note`: a comparison (`+12 vs 7 days`), a target (`Target 14 to 18`) or a limit (`Above 50 mg`). When the value is
///   missing, its reason stands there instead.
/// - `noteTone`: puts a dot before the note.
/// - `shown`: the whole readout. Without a value the track has no marker.
/// - `domain`: `.sleep` or `.strain` for a measurement that has a domain colour. See `GooseRangeTrack`.
/// - `compound`: the mark of the compound whose level it is, "Caffeine at bed". The band has its colour.
/// - `open`: opens that measurement for that day, from anywhere in the row. Without it there is no chevron. Its room is kept,
///   so that the tracks of a list stay in line.
///
/// At larger text room is found in this order: the track gets narrower, the name takes a second line, the value moves under
/// the name. Above two steps larger the parts stand one under the other. Nothing is ever cut off.
///
/// The page draws the hairline between two rows.
struct GooseMetricRow: View {
    private static let height: CGFloat = 64
    /// The least room for a value, so that the tracks of a list stand in line.
    private static let valueWidth: CGFloat = 88

    @Environment(\.dynamicTypeSize) private var typeSize

    private let name: String
    private let note: String?
    private let noteTone: GooseTone
    private let shown: GooseShown
    private let track: GooseTrack?
    private let domain: GooseColorRole?
    private let compound: GooseMark?
    private let open: (() -> Void)?

    init(name: String, note: String? = nil, noteTone: GooseTone = .none, shown: GooseShown, track: GooseTrack? = nil,
         domain: GooseColorRole? = nil, compound: GooseMark? = nil, open: (() -> Void)? = nil) {
        self.name = name
        self.note = note
        self.noteTone = noteTone
        self.shown = shown.withReason()
        self.track = self.shown.hasValue ? track : track?.withoutMarker
        self.domain = domain
        self.compound = compound
        self.open = open
    }

    var body: some View {
        GooseReadingRow(words: [name, shown.aloud(), shown.hasValue ? note.map(gooseSpokenForm) : nil], open: open) {
            if typeSize.isLargerThanTwoSteps {
                stacked
            } else {
                ViewThatFits(in: .horizontal) {
                    beside(trackWidth: GooseRangeTrack.rowWidth) { words(wraps: false) }
                    beside(trackWidth: GooseRangeTrack.narrowRowWidth) { words(wraps: false) }
                    beside(trackWidth: GooseRangeTrack.narrowRowWidth, padding: GooseSpacing.s12) { words(wraps: true) }
                    valueUnderName
                }
            }
        }
    }

    /// Name and note, track, value, chevron.
    private func beside<Words: View>(trackWidth: CGFloat, padding: Double = GooseSpacing.s8,
                                     @ViewBuilder _ left: () -> Words) -> some View {
        HStack(spacing: GooseSpacing.s12) {
            left().frame(maxWidth: .infinity, alignment: .leading)
            rowTrack(trackWidth)
            HStack(spacing: GooseSpacing.s4) {
                GooseShownValue(shown: shown).frame(minWidth: Self.valueWidth, alignment: .trailing)
                GooseReadingChevron(opens: open != nil)
            }
        }
        .padding(.vertical, padding)
        .frame(minHeight: Self.height)
    }

    private var valueUnderName: some View {
        HStack(spacing: GooseSpacing.s12) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                GooseText(name, role: .rowTitle)
                GooseShownValue(shown: shown)
                GooseSecondLine(shown: shown, note: note, tone: noteTone)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            rowTrack(GooseRangeTrack.narrowRowWidth)
            GooseReadingChevron(opens: open != nil)
        }
        .padding(.vertical, GooseSpacing.s12)
        .frame(minHeight: Self.height)
    }

    /// Above two steps larger: name, value, track, then the note.
    private var stacked: some View {
        HStack(spacing: GooseSpacing.s12) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                GooseText(name, role: .rowTitle)
                GooseShownValue(shown: shown)
                if let track { GooseRangeTrack(track: track, width: .full, domain: domain, compound: compound) }
                GooseSecondLine(shown: shown, note: note, tone: noteTone)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            GooseReadingChevron(opens: open != nil)
        }
        .padding(.vertical, GooseSpacing.s12)
        .frame(minHeight: Self.height)
    }

    @ViewBuilder
    private func rowTrack(_ width: CGFloat) -> some View {
        if let track { GooseRangeTrack(track: track, width: .row, domain: domain, compound: compound).frame(width: width) }
    }

    private func words(wraps: Bool) -> some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s4) {
            if wraps {
                GooseBreakable(mostLines: 2) { GooseText(name, role: .rowTitle) } pieces: { GooseUnbroken(text: name, role: .rowTitle) }
                GooseBreakable {
                    GooseSecondLine(shown: shown, note: note, tone: noteTone)
                } pieces: {
                    if case .loading = shown {
                        Color.clear.frame(width: 88, height: 1)
                    } else {
                        HStack(spacing: GooseSpacing.s8) {
                            if shown.hasValue { GooseNoteDot(tone: noteTone) }
                            GooseUnbroken(text: shown.secondLine(note) ?? "", role: .detail)
                        }
                    }
                }
            } else {
                GooseText(name, role: .rowTitle)
                GooseSecondLine(shown: shown, note: note, tone: noteTone)
            }
        }
    }
}

// MARK: - Shared with `GooseContributorRow`

extension GooseShown {
    var hasValue: Bool {
        if case .value = self { return true }
        return false
    }

    /// The caller's note, or the reason of a missing value. `nil` while the value is coming.
    func secondLine(_ note: String?) -> String? {
        switch self {
        case .value: note
        case .missing(let reason): reason.text
        case .loading: nil
        }
    }
}

/// The line under a measurement's name: the note, the reason of a missing value, or the bar while it is coming.
struct GooseSecondLine: View {
    let shown: GooseShown
    let note: String?
    let tone: GooseTone

    var body: some View {
        if case .loading = shown {
            // As high as the line that will come.
            GooseText(GooseFormatter.noValue, role: .detail).hidden()
                .overlay(alignment: .leading) { GoosePlaceholder(width: 88) }
                .frame(minWidth: 88, alignment: .leading)
        } else if let line = shown.secondLine(note) {
            HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s8) {
                if shown.hasValue { GooseNoteDot(tone: tone) }
                GooseText(line, role: .detail)
            }
        }
    }
}

/// The one chevron of every row: 16, and as much larger as the text is, up to 24. It says that the row opens something. A row
/// without one opens nothing. With `opens: false` its room is kept.
struct GooseReadingChevron: View {
    static let width: CGFloat = 16
    static let most: CGFloat = 24

    let opens: Bool

    var body: some View {
        GooseIconView(icon: .forward, size: Self.width, most: Self.most, color: .textTertiary).opacity(opens ? 1 : 0)
    }
}

/// A row that is one thing to VoiceOver, and one button when it opens something.
struct GooseReadingRow<Content: View>: View {
    private let words: String
    private let open: (() -> Void)?
    private let content: Content

    init(words: [String?], open: (() -> Void)?, @ViewBuilder content: () -> Content) {
        self.words = words.compactMap { $0 }.joined(separator: ", ")
        self.open = open
        self.content = content()
    }

    var body: some View {
        if let open {
            Button(action: open) { content.contentShape(Rectangle()) }
                .buttonStyle(GooseReadingRowPress())
                .accessibilityLabel(Text(verbatim: words))
        } else {
            content
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text(verbatim: words))
        }
    }
}

/// Pressed, a row on the page takes the next surface up, across the whole width: over the side margins too.
private struct GooseReadingRowPress: ButtonStyle {
    @Environment(\.gooseTheme) private var theme

    func makeBody(configuration: Configuration) -> some View {
        configuration.label.background {
            if configuration.isPressed { theme.color(.raised).padding(.horizontal, -GooseSpacing.pageMargin) }
        }
    }
}
