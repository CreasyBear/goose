import GooseAppState
import GooseBiohack
import SwiftUI

/// One compound's level across the timeline as `PkSolver` models it from the doses the journal holds, sampled every 15
/// minutes over the whole 36 hours. The doses are what was logged; the curve between and after them is the model's, and
/// the band draws the two differently.
struct GooseTimelineLane: Equatable, Sendable {
    static let stepSeconds: Int64 = 900
    /// A dose older than this before the window no longer shapes it enough to pick its compound for the lane.
    static let lookbackSeconds: Int64 = 2 * 86_400

    let compoundId: String
    /// The unit the samples are in: the compound family's canonical one (`mg`, `mL`, `IU`).
    let unitLabel: String
    let samples: [Double]
    /// When each logged dose of this compound inside the window was taken.
    let doseEpochsSec: [Int64]

    var peak: Double { samples.max() ?? 0 }

    static func sampleEpochs(_ domain: GooseTimelineDomain) -> [Int64] {
        stride(from: domain.range.lowerBound, through: domain.range.upperBound, by: Int(stepSeconds)).map { $0 }
    }

    /// The level at `epochSec`, between the two samples around it.
    static func level(_ samples: [Double], at epochSec: Int64, domain: GooseTimelineDomain) -> Double {
        guard !samples.isEmpty else { return 0 }
        let position = min(max(Double(epochSec - domain.range.lowerBound) / Double(stepSeconds), 0), Double(samples.count - 1))
        let low = Int(position.rounded(.down)), high = min(low + 1, samples.count - 1)
        return samples[low] + (samples[high] - samples[low]) * (position - Double(low))
    }

    func level(at epochSec: Int64, domain: GooseTimelineDomain) -> Double { Self.level(samples, at: epochSec, domain: domain) }

    /// Core's own answer: the view does not decide what has a curve.
    static func isKinetic(_ spec: PkCompoundSpec) -> Bool { GooseCompoundLevels.isKinetic(spec) }

    /// The compound the lane shows: caffeine when any was logged in reach of the window, else the compound of the most
    /// recent dose that has a decay curve; nil when the window has neither.
    static func primary(doses: [GooseDoseRecord], compounds: GooseCompoundResolver, domain: GooseTimelineDomain) -> PkCompoundSpec? {
        let reach = (domain.range.lowerBound - lookbackSeconds)..<domain.range.upperBound
        let inReach = doses.filter { reach.contains($0.takenAtEpochSec) && $0.doseUnknown != true && $0.amount > 0 }
        let specs = inReach.sorted { $0.takenAtEpochSec > $1.takenAtEpochSec }
            .compactMap { compounds.spec($0.compoundId) }.filter(isKinetic)
        return specs.first { $0.id == PkCompoundCatalog.caffeine.id } ?? specs.first
    }

    /// The modelled level of `spec` over `domain` from every logged dose of it, or nil when the solver has nothing to
    /// model.
    static func build(spec: PkCompoundSpec, doses: [GooseDoseRecord], compounds: GooseCompoundResolver, meals: [Int64],
                      domain: GooseTimelineDomain) -> GooseTimelineLane? {
        // Core solves the lane, with the wearer's own compounds and half-life overrides applied.
        guard let solved = GooseCompoundLevels.levels(compoundId: spec.id, doses: doses, compounds: compounds,
                                                      meals: meals, at: sampleEpochs(domain)) else { return nil }
        let mine = doses.filter { compounds.canonicalId($0.compoundId) == spec.id && $0.doseUnknown != true }
        return GooseTimelineLane(compoundId: solved.spec.id, unitLabel: GoosePkSampling.displayUnitLabel(solved.spec),
                                 samples: solved.levels,
                                 doseEpochsSec: mine.map(\.takenAtEpochSec).filter(domain.range.contains).sorted())
    }
}

/// The compound lane: logged doses as solid marks, the modelled level as a line that turns dashed where it runs past
/// the anchor into what has not happened yet.
enum GooseTimelineLaneBand {
    static let height: CGFloat = 78

    static func ceiling(_ lane: GooseTimelineLane?) -> Double { max((lane?.peak ?? 0) * 1.15, 1) }

    static func draw(_ gc: GraphicsContext, in rect: CGRect, lane: GooseTimelineLane?,
                     domain: GooseTimelineDomain, accent: Color, theme: GooseSwiftUITheme) {
        gc.fill(Path(CGRect(x: rect.minX, y: rect.maxY - 0.5, width: rect.width, height: 0.5)), with: .color(theme.color(.borderHairline)))
        let top = rect.minY + 18, bottom = rect.maxY - 2
        let ceiling = ceiling(lane)
        let epochs = GooseTimelineLane.sampleEpochs(domain)
        func y(_ value: Double) -> CGFloat { bottom - CGFloat(min(max(value, 0) / ceiling, 1)) * (bottom - top) }
        func path(_ values: [Double], from start: Int64, to end: Int64) -> Path {
            var p = Path()
            var started = false
            for (epoch, value) in zip(epochs, values) where epoch >= start && epoch <= end {
                let point = CGPoint(x: domain.x(epoch, in: rect), y: y(value))
                if started { p.addLine(to: point) } else { p.move(to: point); started = true }
            }
            return p
        }
        let base = lane?.samples ?? [Double](repeating: 0, count: epochs.count)
        if lane != nil {
            let fullCurve = path(base, from: domain.range.lowerBound, to: domain.range.upperBound)
            var fill = fullCurve
            fill.addLine(to: CGPoint(x: rect.maxX, y: bottom))
            fill.addLine(to: CGPoint(x: rect.minX, y: bottom))
            fill.closeSubpath()
            gc.fill(
                fill,
                with: .linearGradient(
                    Gradient(colors: [accent.opacity(0.24), accent.opacity(0.0)]),
                    startPoint: CGPoint(x: rect.minX, y: top),
                    endPoint: CGPoint(x: rect.minX, y: bottom)
                )
            )
            gc.stroke(path(base, from: domain.range.lowerBound, to: domain.anchorEpochSec), with: .color(accent), lineWidth: 1.8)
            gc.stroke(path(base, from: domain.anchorEpochSec, to: domain.range.upperBound), with: .color(accent.opacity(0.8)),
                      style: StrokeStyle(lineWidth: 1.4, dash: [4, 3]))
            for dose in lane?.doseEpochsSec ?? [] {
                let x = domain.x(dose, in: rect), level = y(GooseTimelineLane.level(base, at: dose, domain: domain))
                gc.fill(Path(ellipseIn: CGRect(x: x - 3.2, y: level - 3.2, width: 6.4, height: 6.4)), with: .color(accent))
                gc.fill(Path(CGRect(x: x - 0.5, y: level, width: 1, height: bottom - level)), with: .color(accent.opacity(0.5)))
            }
        }
    }
}
