import GooseAppState
import GooseBiohack
import SwiftUI

/// One compound's level in a strip 44 high, under its row. The twin of `GooseLane.kt`: same name, same parameters.
///
/// It runs edge to edge and its row keeps the 20 margin. It uses the clock of the plot above it, so the beams line up down
/// the page. In a `GooseStack` the beams and the times are the stack's.
///
/// - `shown`: the level the row states, whole.
/// - `detail`: `Oral, half-life 5.5 h`.
/// - `points`: nothing for a compound with no curve. There is no strip then, and the row says "No curve for this one".
/// - `now`: the present moment, on every day. Outside the clock it has no beam.
/// - `showsTimes`: on the last lane of a list that stands on its own.
struct GooseLane: View {
    static let height: CGFloat = 44
    private static let times: CGFloat = 20

    let mark: GooseMark
    let name: String
    let shown: GooseShown
    let detail: String?
    let measure: GooseLevelMeasure
    let points: [GooseLevelPoint]?
    let start: Int64
    let end: Int64
    let zone: PkZone
    let now: Int64?
    let bed: Int64?
    let showsTimes: Bool
    let rowIdentifier: String
    let open: (() -> Void)?

    init(mark: GooseMark, name: String, shown: GooseShown, detail: String? = nil, measure: GooseLevelMeasure,
         points: [GooseLevelPoint]?, start: Int64, end: Int64, zone: PkZone, now: Int64? = nil, bed: Int64? = nil,
         showsTimes: Bool = false, rowIdentifier: String, open: (() -> Void)? = nil) {
        self.mark = mark
        self.name = name
        self.shown = shown
        self.detail = detail
        self.measure = measure
        self.points = points
        self.start = start
        self.end = end
        self.zone = zone
        self.now = now
        self.bed = bed
        self.showsTimes = showsTimes
        self.rowIdentifier = rowIdentifier
        self.open = open
    }

    var body: some View {
        let value = points == nil ? GooseShown.missing(.noCurve) : shown
        VStack(alignment: .leading, spacing: 0) {
            GooseListRow(title: name, detail: detail, mark: mark, kind: open == nil ? .reading(value) : .value(value), open: open)
                .accessibilityIdentifier(rowIdentifier)
                .padding(.horizontal, GooseSpacing.pageMargin)
            if let points {
                let axis = GooseChartAxis.clock(start: start, end: end, zone: zone)
                // The row above has the name.
                let curve = GooseLevelCurve(mark: mark, name: "", measure: measure, points: points)
                GooseChartFrame(unit: "", height: Self.height + (showsTimes ? Self.times : 0), axis: axis,
                                ticks: showsTimes ? axis.ticks() : [],
                                beams: [now.map { GooseBeam(at: .moment($0), kind: .now) },
                                        bed.map { GooseBeam(at: .moment($0), kind: .bed) }].compactMap { $0 },
                                read: { GooseLevelPlot.read([curve], at: $0, zone: zone) }, spoken: name) { area in
                    GooseLevelCurves(curves: [curve], now: now, area: area)
                }
            }
        }
    }
}
