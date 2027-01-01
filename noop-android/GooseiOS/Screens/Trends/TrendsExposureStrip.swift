import GooseAppState
import GooseBiohack
import SwiftUI

/// The exposure strip every secondary physiology screen mounts on its `GooseCompositePlot`: each compound's level as
/// a share of its own peak (`PkOverlaySnapshot`, computed by the Swift Core), clipped to the screen's window and drawn
/// in its Trends legend role. No PK maths here: the samples are the snapshot's own.
enum TrendsExposureStrip {
    /// Compounds with a level above zero somewhere inside `[startSec, endSec]`.
    static func compounds(_ overlay: PkOverlaySnapshot, from startSec: Int64, to endSec: Int64) -> [String] {
        let inside = overlay.epochsSec.indices.filter { overlay.epochsSec[$0] >= startSec && overlay.epochsSec[$0] <= endSec }
        return overlay.lanes.filter { lane in inside.contains { $0 < lane.percentOfPeak.count && lane.percentOfPeak[$0] > 0 } }
            .map { TrendsCompoundColors.key($0.compoundId) }
    }

    /// The strip as one composite lane; nil when nothing was on board in the window (the lane then collapses).
    static func lane(_ overlay: PkOverlaySnapshot, from startSec: Int64, to endSec: Int64,
                     roles: [String: GooseSeriesTint], hidden: Set<String> = [], weight: CGFloat = 0.8) -> CompositePlotSpec.Lane? {
        guard endSec > startSec else { return nil }
        let shown = Set(compounds(overlay, from: startSec, to: endSec)).subtracting(hidden)
        // The samples inside the window plus one either side, so a short night between two overlay samples still
        // draws the segment that crosses it (the plot clips to the domain).
        let inside = overlay.epochsSec.indices.filter { overlay.epochsSec[$0] >= startSec && overlay.epochsSec[$0] <= endSec }
        let before = overlay.epochsSec.indices.last { overlay.epochsSec[$0] < startSec }
        let after = overlay.epochsSec.indices.first { overlay.epochsSec[$0] > endSec }
        let indices = [before].compactMap { $0 } + inside + [after].compactMap { $0 }
        let lanes = overlay.lanes.filter { shown.contains(TrendsCompoundColors.key($0.compoundId)) }.map { lane in
            PlotSpec.Lane(samples: indices.map { i in
                PlotSpec.Sample(utcMs: overlay.epochsSec[i] * 1_000,
                                value: i < lane.percentOfPeak.count && lane.percentOfPeak[i].isFinite ? lane.percentOfPeak[i] : nil,
                                source: lane.compoundId, unit: "%")
            }, tint: TrendsCompoundColors.role(lane.compoundId, in: roles))
        }
        guard !lanes.isEmpty else { return nil }
        let plot = PlotSpec(mode: .line, domain: startSec * 1_000...endSec * 1_000, lanes: lanes, spoken: "Exposure")
        return CompositePlotSpec.Lane(id: "exposure", title: "Exposure", unit: GooseLevelPlot.unit, plot: plot, weight: weight,
                                      style: .pkEnvelope)
    }

    /// The same for a line of its own, with what an empty one means: `Caffeine 42% est.`, `Nothing on board`. A compound that is hidden, or
    /// that nobody can give a level for, is not one that is gone.
    static func words(_ overlay: PkOverlaySnapshot, at epochSec: Int64, hidden: Set<String> = [], logged: [String]) -> String {
        if let shown = readout(overlay, at: epochSec, hidden: hidden) { return shown + " est." }
        if readout(overlay, at: epochSec) != nil { return "On board, but hidden here" }
        let drawn = Set(overlay.lanes.map { TrendsCompoundColors.key($0.compoundId) })
        return logged.contains { !drawn.contains(TrendsCompoundColors.key($0)) } ? "No level for what was logged" : "Nothing on board"
    }

    /// `Caffeine 42% · Magnesium 8%` at one instant (nearest overlay sample), skipping compounds at zero.
    static func readout(_ overlay: PkOverlaySnapshot, at epochSec: Int64, hidden: Set<String> = []) -> String? {
        guard !overlay.epochsSec.isEmpty else { return nil }
        let index = overlay.epochsSec.indices.min { abs(overlay.epochsSec[$0] - epochSec) < abs(overlay.epochsSec[$1] - epochSec) } ?? 0
        let parts = overlay.lanes.compactMap { lane -> String? in
            guard !hidden.contains(TrendsCompoundColors.key(lane.compoundId)), index < lane.percentOfPeak.count,
                  lane.percentOfPeak[index] > 0, let pct = GooseFormat.number(lane.percentOfPeak[index]) else { return nil }
            return "\(TrendsCompoundColors.name(lane.compoundId)) \(pct)%"
        }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }
}

/// A compact read-only legend for a strip: role dot plus name, wrapping, never clipped.
struct TrendsExposureKey: View {
    let compoundIds: [String]
    let roles: [String: GooseSeriesTint]

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        TrendsFlowLayout(spacing: 10) {
            ForEach(compoundIds, id: \.self) { id in
                HStack(spacing: 4) {
                    Circle().fill(theme.color(TrendsCompoundColors.role(id, in: roles))).frame(width: 7, height: 7)
                        .accessibilityHidden(true)
                    Text(TrendsCompoundColors.name(id)).font(.caption2.weight(.semibold))
                        .foregroundStyle(theme.color(.contentSecondary)).fixedSize()
                }
            }
        }
        .accessibilityElement(children: .combine)
    }
}
