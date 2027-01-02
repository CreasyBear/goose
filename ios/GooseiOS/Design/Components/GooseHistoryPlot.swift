import GooseAppState
import GooseBiohack
import SwiftUI

/// The estimated level at one moment, in the plot's measure. Nothing where the model has none: the line breaks there.
struct GooseHistoryPoint {
    let at: Int64
    let level: Double?
}

/// The levels as the lines that may be drawn.
enum GooseHistoryLines {
    /// The points in runs, each ending where a level is missing.
    static func runs(_ points: [GooseHistoryPoint]) -> [[(at: Int64, level: Double)]] {
        var runs: [[(at: Int64, level: Double)]] = [[]]
        for point in points.sorted(by: { $0.at < $1.at }) {
            if let level = point.level, level.isFinite {
                runs[runs.count - 1].append((point.at, level))
            } else if !runs[runs.count - 1].isEmpty {
                runs.append([])
            }
        }
        return runs.filter { !$0.isEmpty }
    }

    /// The level at `moment`, on the straight line between its two neighbours. Nothing outside the runs.
    static func level(at moment: Int64, in runs: [[(at: Int64, level: Double)]]) -> Double? {
        for run in runs {
            guard let first = run.first, let last = run.last, first.at <= moment, last.at >= moment else { continue }
            guard let next = run.firstIndex(where: { $0.at >= moment }), next > 0 else { return first.level }
            let from = run[next - 1], to = run[next]
            return from.level + (to.level - from.level) * Double(moment - from.at) / Double(max(1, to.at - from.at))
        }
        return nil
    }

    /// One run in two parts, what is before `now` and what is after it. They meet at `now`.
    static func parts(_ run: [(at: Int64, level: Double)], now: Int64?) -> (before: [(at: Int64, level: Double)], after: [(at: Int64, level: Double)]) {
        guard let now else { return (run, []) }
        let meeting = level(at: now, in: [run]).map { [(at: now, level: $0)] } ?? []
        return (run.filter { $0.at < now } + meeting, meeting + run.filter { $0.at > now })
    }
}

/// One compound over 7, 30 or 90 days, or all. The twin of `GooseHistoryPlot.kt`: same name, same parameters.
///
/// - `points`: the model's own levels, in `measure`: a dose's unit, or blood alcohol.
/// - `doses`: when each dose was taken. Each is a dot on the base line. `openDose` is the one the page is about: a larger dot.
/// - `mark`: gives the colour of the compound's place. A compound with no curve has no line.
/// - `first`, `last`: Goose days, both in the plot. `last` may be a day still to come.
/// - `today`: the day of the app's one clock. A date far from it has its year.
/// - `zone`: of the clock the dates are read on.
/// - `now`: only when the plot shows today. What comes after it is at half strength.
struct GooseHistoryPlot: View {
    private static let height: Double = 138

    @Environment(\.gooseTheme) private var theme
    @Environment(\.goosePlotGround) private var plotGround
    @Environment(\.gooseStackPlace) private var stack

    private let runs: [[(at: Int64, level: Double)]]
    private let measure: GooseLevelMeasure
    private let doses: [Int64]
    private let openDose: Int64?
    private let mark: GooseMark
    private let first: PkLocalDate
    private let last: PkLocalDate
    private let today: PkLocalDate
    private let zone: PkZone
    private let now: Int64?
    private let start: Int64
    private let end: Int64

    /// The old call, for a level in the unit of a dose. No new callers.
    init(points: [GooseHistoryPoint], unit: DoseUnit, doses: [Int64], openDose: Int64? = nil, mark: GooseMark,
         first: PkLocalDate, last: PkLocalDate, today: PkLocalDate, zone: PkZone, now: Int64? = nil) {
        self.init(points: points, measure: .dose(unit), doses: doses, openDose: openDose, mark: mark, first: first, last: last,
                  today: today, zone: zone, now: now)
    }

    init(points: [GooseHistoryPoint], measure: GooseLevelMeasure, doses: [Int64], openDose: Int64? = nil, mark: GooseMark,
         first: PkLocalDate, last: PkLocalDate, today: PkLocalDate, zone: PkZone, now: Int64? = nil) {
        let start = DoseDueSlots.logicalDayWindow(first, zone: zone).start
        let end = DoseDueSlots.logicalDayWindow(max(first, last), zone: zone).end
        runs = GooseHistoryLines.runs(points.filter { $0.at >= start && $0.at <= end })
        self.measure = measure
        self.doses = doses.filter { $0 >= start && $0 < end }.sorted()
        self.openDose = openDose
        self.mark = mark
        self.first = first
        self.last = max(first, last)
        self.today = today
        self.zone = zone
        self.now = now.flatMap { $0 >= start && $0 < end ? $0 : nil }
        self.start = start
        self.end = end
    }

    var body: some View {
        let scale = GooseHistoryScale(highest: runs.joined().map { $0.level }.max() ?? 0, measure: measure)
        GooseChartFrame(
            unit: scale.unit,
            // The unit stands in it, and the times unless a stack has them.
            height: Self.height + (stack == nil ? 2 : 1) * gooseFrameLine,
            axis: .clock(start: start, end: end, zone: zone),
            guides: scale.guides,
            // The middle of the Goose day it names.
            ticks: gooseTickDays(from: first, to: last).map { day in
                let window = DoseDueSlots.logicalDayWindow(day, zone: zone)
                return GooseTick(at: .moment((window.start + window.end) / 2), label: GooseFormatter.axisDate(day))
            },
            beams: now.map { [GooseBeam(at: .moment($0), kind: .now, name: "Now")] } ?? [],
            read: reading,
            emptyReason: emptyReason
        ) { area in
            Canvas { context, _ in draw(area, scale: scale, in: &context) }
                .accessibilityElement()
                .accessibilityLabel(spoken)
        }
    }

    private var emptyReason: GooseMissing? {
        if mark == .noCurve { return .noCurve }
        guard runs.isEmpty else { return nil }
        return doses.isEmpty ? .notLogged : .notRecorded
    }

    private var colour: Color {
        if case .place(let place) = mark { return theme.color(.textSecondary, compoundSlot: place) }
        return theme.color(.textSecondary)
    }

    private func draw(_ area: GoosePlotArea, scale: GooseHistoryScale, in context: inout GraphicsContext) {
        let base = area.y(0), page = theme.color(plotGround)
        func line(_ points: [(at: Int64, level: Double)]) -> Path {
            var path = Path()
            path.addLines(points.map { CGPoint(x: area.x(.moment($0.at)), y: area.y(scale.share($0.level))) })
            return path
        }
        func dot(at centre: CGPoint, across: CGFloat) {
            let circle = Path(ellipseIn: CGRect(x: centre.x - across / 2, y: centre.y - across / 2, width: across, height: across))
            context.stroke(circle, with: .color(page), lineWidth: across / 2)
            context.fill(circle, with: .color(colour))
        }
        for run in runs {
            let parts = GooseHistoryLines.parts(run, now: now)
            if parts.before.count > 1 { drawGlowingCurve(line(parts.before), colour: colour, baseY: base, in: &context) }
            if parts.after.count > 1 { drawGlowingCurve(line(parts.after), colour: colour, strength: 0.5, baseY: base, in: &context) }
        }
        // They stand on the base line, and their lower half would be cut off at the edge of the plot.
        // Many doses get smaller dots, so that they stay apart.
        let small = max(3, min(8, area.size.width / CGFloat(max(1, doses.count)) * 0.7))
        for dose in doses where dose != openDose {
            dot(at: CGPoint(x: area.x(.moment(dose)), y: base - small / 2), across: small)
        }
        if let openDose, doses.contains(openDose) {
            dot(at: CGPoint(x: area.x(.moment(openDose)), y: base - 6), across: 12)
        }
        if let now, let level = GooseHistoryLines.level(at: now, in: runs) {
            dot(at: CGPoint(x: area.x(.moment(now)), y: area.y(scale.share(level))), across: 8)
        }
    }

    private func reading(at position: GoosePlotPosition) -> GoosePlotReading? {
        guard case .moment(let moment) = position, let level = GooseHistoryLines.level(at: moment, in: runs) else { return nil }
        return GoosePlotReading(title: GooseFormatter.dateTime(moment, zone: zone, today: today),
                                values: [(name: "", shown: .value(measure.readout(level)))])
    }

    private var spoken: String {
        let days = "\(GooseFormatter.shortDate(first, today: today)) to \(GooseFormatter.shortDate(last, today: today))"
        guard let level = now.flatMap({ GooseHistoryLines.level(at: $0, in: runs) }) ?? runs.last?.last?.level else { return days }
        return "\(days), \(measure.readout(level).spoken)"
    }
}

/// The scale of a compound's levels: from 0 to a little over the highest, with two lines at most.
struct GooseHistoryScale {
    /// `mg est.`, one unit for the whole plot.
    let unit: String
    let guides: [GooseGuide]
    private let top: Double

    init(highest: Double, measure: GooseLevelMeasure) {
        let top = highest > 0 ? highest * 1.2 : 1
        // The smallest step of 1, 2 or 5 that needs no third line.
        let power = pow(10, (log10(top) - 1).rounded(.down))
        var step = [1, 2, 5, 10, 20, 50, 100].map { $0 * power }.first { top / $0 < 3 } ?? top
        let shown: GooseLevelMeasure, factor: Double
        switch measure {
        case .dose(let unit):
            // The unit is the one of the lowest line, so every label is a number in it.
            let smaller = GooseFormatter.levelUnit(step, unit: unit)
            shown = .dose(smaller)
            factor = unit.toCanonicalFactor / smaller.toCanonicalFactor
        case .bloodAlcohol:
            // It has no smaller unit, and under 0.001 it is written as "under 0.001", which names no line.
            step = max(step, 0.001)
            shown = .bloodAlcohol
            factor = 1
        }
        self.top = top
        unit = shown.readout(step * factor).parts.first?.unit ?? ""
        guides = [step, step * 2].filter { $0 <= top }.map { line in
            GooseGuide(at: line / top, label: shown.readout(line * factor).parts.first?.number ?? "")
        }
    }

    func share(_ level: Double) -> Double { max(0, level) / top }
}
