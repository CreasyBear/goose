import GooseAppState
import GooseBiohack
import SwiftUI

/// What a line down the plot stands for.
enum GooseBeamKind: Hashable, Sendable {
    /// This moment, on today only.
    case now
    case bed
    /// Where a finger reads. `GooseBeams` draws it from the finger's place.
    case finger
    /// Where something changed, or what the nights are lined up on. A dashed line and not a beam: it has no halo.
    case mark
}

/// A white or periwinkle light beam, or a dashed mark, at one place on an axis. The twin of `GooseBeam.kt`.
struct GooseBeam: Hashable, Sendable {
    let at: GoosePlotPosition
    let kind: GooseBeamKind
    /// Stands above the beam: `Now`, `Bed 23:00`, `16 Dec`.
    let name: String?

    init(at: GoosePlotPosition, kind: GooseBeamKind, name: String? = nil) {
        self.at = at
        self.kind = kind
        self.name = name
    }

    static func now(_ moment: Int64) -> GooseBeam { GooseBeam(at: .moment(moment), kind: .now, name: "Now") }

    static func bed(_ moment: Int64, zone: PkZone) -> GooseBeam {
        GooseBeam(at: .moment(moment), kind: .bed, name: "Bed \(GooseFormatter.time(moment, zone: zone))")
    }

    /// On an axis of days it stands at the left edge of its day, because the change is between two nights. On an axis of
    /// nights it stands in the middle of its night. On a clock a day begins at 04:00. A plot has one at most: any after the
    /// first is left out.
    static func mark(_ at: GoosePlotPosition, name: String) -> GooseBeam { GooseBeam(at: at, kind: .mark, name: name) }
}

extension GooseChartAxis {
    /// Whether `beam` is drawn. A beam outside the axis is left out, so a past day never has a now beam, whatever its
    /// screen passes. See `onPlot`. A mark belongs to the day it begins, so the day after the last one has none.
    func holds(_ beam: GooseBeam) -> Bool {
        if beam.kind == .now, case .moment(let now) = beam.at { return onPlot(now) != nil }
        guard let fraction = fraction(beam), fraction >= 0 else { return false }
        return beam.kind == .mark ? fraction < 1 : fraction <= 1
    }

    /// The beams that are drawn: those the axis holds, and one mark at most.
    func shown(_ beams: [GooseBeam]) -> [GooseBeam] {
        let held = beams.filter(holds)
        let first = held.firstIndex { $0.kind == .mark }
        return held.enumerated().filter { $0.element.kind != .mark || $0.offset == first }.map { $0.element }
    }
}

/// One beam, as high as the room it is given: a line 1.5 wide, and a soft halo 22 to each side that fades at both ends. In a strip
/// it is only the line: two halos near each other would fill the strip like a box.
struct GooseBeamLine: View {
    static let halo: CGFloat = 22
    /// Lower than this there is no halo.
    static let haloFrom: CGFloat = 60
    private static let core: CGFloat = 1.5
    private static let haloStrength = 0.3

    @Environment(\.gooseTheme) private var theme

    let kind: GooseBeamKind
    var hasHalo = true

    var body: some View {
        let colour = theme.color(kind == .bed ? .bedBeam : .nowBeam)
        ZStack {
            if hasHalo {
                LinearGradient(colors: [colour.opacity(0), colour.opacity(Self.haloStrength), colour.opacity(0)],
                               startPoint: .leading, endPoint: .trailing)
                    .mask {
                        LinearGradient(stops: [.init(color: .clear, location: 0), .init(color: .black, location: 0.3),
                                               .init(color: .black, location: 0.7), .init(color: .clear, location: 1)],
                                       startPoint: .top, endPoint: .bottom)
                    }
            }
            Rectangle().fill(colour).frame(width: Self.core)
        }
        .frame(width: Self.halo * 2)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

/// A mark, as high as the room it is given: a dashed line 1 wide, 3 on and 4 off.
private struct GooseMarkLine: View {
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        Canvas { context, size in
            var line = Path()
            line.move(to: CGPoint(x: size.width / 2, y: 0))
            line.addLine(to: CGPoint(x: size.width / 2, y: size.height))
            context.stroke(line, with: .color(theme.color(.textSecondary)), style: StrokeStyle(lineWidth: 1, dash: [3, 4]))
        }
        .frame(width: GooseBeamLine.halo * 2)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

/// The beams of one axis, and the finger's while it reads. It stands behind what is drawn over it, so a dot on a curve
/// covers the beam.
struct GooseBeams: View {
    let axis: GooseChartAxis
    /// Only beams the axis holds.
    let beams: [GooseBeam]
    let finger: GoosePlotFinger?
    var spot: GoosePlotSpot? = nil

    var body: some View {
        GeometryReader { proxy in
            let activeSpot = spot ?? finger?.at
            ZStack(alignment: .topLeading) {
                ForEach(Array(beams.enumerated()), id: \.offset) { _, beam in
                    line(beam.kind, axis.fraction(beam), proxy.size)
                }
                line(.finger, activeSpot.flatMap { GoosePlotSpan(own: axis).place($0) }, proxy.size)
            }
            .frame(width: proxy.size.width, height: proxy.size.height, alignment: .topLeading)
        }
        .clipped()
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    @ViewBuilder private func line(_ kind: GooseBeamKind, _ fraction: Double?, _ size: CGSize) -> some View {
        if let fraction {
            Group {
                if kind == .mark { GooseMarkLine() } else { GooseBeamLine(kind: kind, hasHalo: size.height >= GooseBeamLine.haloFrom) }
            }
            .frame(height: size.height)
            .offset(x: CGFloat(fraction) * size.width - GooseBeamLine.halo)
        }
    }
}
