import GooseAppState
import GooseBiohack
import SwiftUI

/// What moved a score. The twin of `GooseContributorRow.kt`: same name, same parameters.
///
/// Name and value; a wide track with the points it added or took; then the note.
///
/// - `points`: added when above 0, taken when below. `nil` when it is not known.
/// - `note`: `Usual 66 to 86 ms. +12 vs 7 days`. When the value is missing, its reason stands there instead, and there are
///   no points.
/// - `domain`: `.sleep` or `.strain` for a measurement that has a domain colour. See `GooseRangeTrack`.
/// - `open`: opens that measurement for that day. Without it there is no chevron.
///
/// The points have one width in every row, so every track in the list ends at the same place: 144 short of the row. Above two
/// steps larger the parts stand one under the other, and the track runs over the full width.
struct GooseContributorRow: View {
    private static let height: CGFloat = 88

    @Environment(\.dynamicTypeSize) private var typeSize
    /// 104, and more at larger text. The same in every row.
    @ScaledMetric(relativeTo: .subheadline) private var pointsWidth: CGFloat = 104
    @ScaledMetric(relativeTo: .body) private var chevron: CGFloat = GooseReadingChevron.width

    private let name: String
    private let shown: GooseShown
    private let track: GooseTrack
    private let points: Double?
    private let share: String?
    private let note: String
    private let domain: GooseColorRole?
    private let swatch: GooseColorRole?
    private let compound: GooseMark?
    private let open: (() -> Void)?

    init(name: String, shown: GooseShown, track: GooseTrack, points: Double? = nil, share: String? = nil, note: String,
         domain: GooseColorRole? = nil, swatch: GooseColorRole? = nil, compound: GooseMark? = nil,
         open: (() -> Void)? = nil) {
        self.name = name
        self.shown = shown.withReason()
        self.track = self.shown.hasValue ? track : track.withoutMarker
        self.points = self.shown.hasValue ? points.flatMap { $0.isFinite ? $0 : nil } : nil
        self.share = self.shown.hasValue ? share.flatMap { $0.isEmpty ? nil : $0 } : nil
        self.note = note
        self.domain = domain
        self.swatch = swatch ?? Self.stageSwatch(for: domain)
        self.compound = compound
        self.open = open
    }

    private static func stageSwatch(for domain: GooseColorRole?) -> GooseColorRole? {
        switch domain {
        case .stageDeep?, .stageRem?, .stageLight?, .stageAwake?: domain
        default: nil
        }
    }

    var body: some View {
        let moved = points.map { GoosePoints(points: $0) }
        let rightSpoken = moved?.readout.spoken ?? share.map(gooseSpokenForm)
        GooseReadingRow(words: [name, shown.aloud(), rightSpoken, shown.hasValue ? gooseSpokenForm(note) : nil], open: open) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s12) {
                        title(wraps: false).frame(maxWidth: .infinity, alignment: .leading)
                        value
                    }
                    HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s12) {
                        title(wraps: true).frame(maxWidth: .infinity, alignment: .leading)
                        value
                    }
                    HStack(alignment: .center, spacing: GooseSpacing.s12) {
                        VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                            title(wraps: false)
                            GooseShownValue(shown: shown)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        GooseReadingChevron(opens: open != nil)
                    }
                }
                if typeSize.isLargerThanTwoSteps {
                    // By itself on its line, the track runs over the full width.
                    GooseRangeTrack(track: track, width: .full, domain: domain, compound: compound)
                    if let moved {
                        moved
                    } else if let share {
                        GooseText(share, role: .body, color: .textPrimary)
                    }
                } else {
                    HStack(spacing: GooseSpacing.s20) {
                        GooseRangeTrack(track: track, width: .full, domain: domain, compound: compound)
                        HStack(spacing: 0) {
                            if let moved {
                                moved
                            } else if let share {
                                GooseText(share, role: .body, color: .textPrimary).fixedSize()
                            }
                        }
                        .frame(width: max(104, pointsWidth), alignment: .trailing)
                    }
                    // The chevron and the 4 before it.
                    .padding(.trailing, CGFloat(GooseSpacing.s4) + min(GooseReadingChevron.most, chevron))
                }
                GooseSecondLine(shown: shown, note: note, tone: .none)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.vertical, GooseSpacing.s12)
            .frame(minHeight: Self.height)
        }
    }

    @ViewBuilder
    private func title(wraps: Bool) -> some View {
        let label = Group {
            if wraps {
                GooseBreakable(mostLines: 2) { GooseText(name, role: .rowTitle) } pieces: { GooseUnbroken(text: name, role: .rowTitle) }
            } else {
                GooseText(name, role: .rowTitle)
            }
        }
        if let swatch {
            HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s8) {
                GooseStageSwatch(role: swatch)
                label
            }
        } else {
            label
        }
    }

    private var value: some View {
        HStack(spacing: GooseSpacing.s4) {
            GooseShownValue(shown: shown)
            GooseReadingChevron(opens: open != nil)
        }
        .fixedSize(horizontal: true, vertical: false)
    }
}

private struct GooseStageSwatch: View {
    @Environment(\.gooseTheme) private var theme
    let role: GooseColorRole

    var body: some View {
        RoundedRectangle(cornerRadius: 2)
            .fill(theme.color(role))
            .frame(width: 12, height: 6)
            .alignmentGuide(.firstTextBaseline) { $0[.bottom] + 2 }
            .accessibilityHidden(true)
    }
}

/// `+16 points` after a small triangle: up and good when it helped the score, down and low when it lowered it.
private struct GoosePoints: View {
    @Environment(\.gooseTheme) private var theme
    let points: Double

    var readout: GooseReadout { GooseFormatter.points(points) }

    /// Nothing for `0 points`, also when it was rounded to that.
    private var helped: Bool? { readout.text.hasPrefix("0") ? nil : points > 0 }

    var body: some View {
        HStack(spacing: GooseSpacing.s8) {
            if let helped {
                Path { path in
                    path.move(to: CGPoint(x: 4, y: helped ? 0 : 7))
                    path.addLine(to: CGPoint(x: 8, y: helped ? 7 : 0))
                    path.addLine(to: CGPoint(x: 0, y: helped ? 7 : 0))
                    path.closeSubpath()
                }
                .fill(theme.color(helped ? .good : .low))
                .frame(width: 8, height: 7)
            }
            GooseText(readout, role: .body, color: .textPrimary).fixedSize()
        }
    }
}
