import GooseAppState
import SwiftUI

/// How wide a `GooseRangeTrack` or a `GooseAmountBar` is. The twin of the Kotlin enum.
enum GooseTrackWidth: Hashable, Sendable {
    /// Its width in a row: 64 for a track, which may be given 48 at larger text, and 88 for a bar.
    case row
    /// All the width it is given.
    case full
}

/// Where one reading sits on its scale. The twin of `GooseRangeTrack.kt`: same name, same parameters.
///
/// - `track`: the scale is the caller's and stays the same from day to day. The band comes from the core. With no band
///   there is none here, and with no marker there is no marker.
/// - `domain`: `.sleep` or `.strain` for a measurement that has a domain colour. It goes before the track's own tone. With
///   neither, the band is grey.
/// - `compound`: the mark of the compound whose level it is, "Caffeine at bed". The band has its colour, as strong as a domain's,
///   and it goes before the other two.
///
/// The row that holds it speaks for it, so VoiceOver passes it by.
struct GooseRangeTrack: View {
    static let narrowRowWidth: CGFloat = 48
    static let rowWidth: CGFloat = 64

    private static let lineHeight: CGFloat = 2
    private static let bandHeight: CGFloat = 6
    /// The least that brings every band colour to 3 to 1 on the page and on a sheet, and still lets the marker stand out.
    private static let bandOpacity = 0.6
    private static let earlierHeight: CGFloat = 12
    private static let earlierWidth: CGFloat = 1.5
    private static let markerHeight: CGFloat = 20
    private static let markerWidth: CGFloat = 3
    /// The glow around the marker. The canvas is that much wider on each side, so it is not cut at the ends of the scale.
    private static let glowRadius = GooseRulerMetrics.glowRadius

    @Environment(\.gooseTheme) private var theme

    private let track: GooseTrack
    private let width: GooseTrackWidth
    private let domain: GooseColorRole?
    private let compound: GooseMark?

    init(track: GooseTrack, width: GooseTrackWidth, domain: GooseColorRole? = nil, compound: GooseMark? = nil) {
        self.track = track
        self.width = width
        self.domain = domain
        self.compound = compound
    }

    var body: some View {
        Canvas { context, size in draw(context, size) }
            .padding(.horizontal, -Self.glowRadius)
            .frame(minWidth: width == .row ? Self.narrowRowWidth : nil, maxWidth: width == .row ? Self.rowWidth : .infinity)
            .frame(height: Self.markerHeight)
            .accessibilityHidden(true)
    }

    private func draw(_ context: GraphicsContext, _ size: CGSize) {
        let left = Self.glowRadius, length = size.width - 2 * left, middle = size.height / 2
        guard length > Self.markerWidth else { return }

        func bar(from start: CGFloat, to end: CGFloat, height: CGFloat) -> Path {
            let rect = CGRect(x: start, y: middle - height / 2, width: end - start, height: height)
            return Path(roundedRect: rect, cornerRadius: min(rect.width, height) / 2)
        }
        context.fill(bar(from: left, to: left + length, height: Self.lineHeight), with: .color(theme.color(.line)))

        // The marker is whole at both ends of the scale, so everything stands half a marker in.
        func x(_ value: Double) -> CGFloat? {
            track.share(of: value).map { left + Self.markerWidth / 2 + CGFloat($0) * (length - Self.markerWidth) }
        }
        if let band = track.band, band.high > band.low, let low = x(band.low), let high = x(band.high), high > low {
            context.fill(bar(from: low, to: max(high, low + Self.lineHeight), height: Self.bandHeight), with: .color(bandColour))
        }
        if width == .full {
            // The newest stands out most.
            for (index, value) in track.earlier.prefix(6).enumerated() {
                guard let at = x(value) else { continue }
                context.fill(bar(from: at - Self.earlierWidth / 2, to: at + Self.earlierWidth / 2, height: Self.earlierHeight),
                             with: .color(theme.color(.textPrimary, opacity: 0.6 - 0.07 * Double(index))))
            }
        }
        if let marker = track.marker, let at = x(marker) {
            let white = theme.color(.nowBeam)
            GooseRulerMetrics.drawGlow(white, at: CGPoint(x: at, y: middle), in: context)
            context.fill(bar(from: at - Self.markerWidth / 2, to: at + Self.markerWidth / 2, height: Self.markerHeight),
                         with: .color(white))
        }
    }
}

private extension GooseRangeTrack {
    var bandColour: Color {
        // Only a compound that has a place has a colour.
        if case .place? = compound, let compound { return compound.curveColour(theme).opacity(Self.bandOpacity) }
        return theme.color(domain ?? track.tone.bandRole ?? .textSecondary, opacity: Self.bandOpacity)
    }
}

extension GooseTrack {
    /// 0 at the lowest value of the scale, 1 at the highest. A value outside it stands at the end. `nil` when there is no
    /// scale or no value.
    func share(of value: Double) -> Double? {
        let span = scaleHigh - scaleLow
        guard value.isFinite, span.isFinite, span > 0 else { return nil }
        return min(1, max(0, (value - scaleLow) / span))
    }

    /// The same track with no reading on it.
    var withoutMarker: GooseTrack {
        GooseTrack(scaleLow: scaleLow, scaleHigh: scaleHigh, band: band, marker: nil, earlier: earlier, tone: tone)
    }
}

extension GooseTone {
    /// The colour of a band, a bar or a dot with this tone. `nil` for `none`.
    var bandRole: GooseColorRole? {
        switch self {
        case .good: .good
        case .middle: .middle
        case .low: .low
        case .none: nil
        }
    }
}
