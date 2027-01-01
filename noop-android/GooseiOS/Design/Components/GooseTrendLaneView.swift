import GooseAppState
import GooseBiohack
import SwiftUI

/// One reading of a `GooseTrendLaneView`. Several may share a place: around a dose, each dose has one on each of its nights.
struct GooseTrendDay {
    /// A day, or a night counted from a dose. A lane has one or the other, and never a moment.
    let at: GoosePlotPosition
    /// The value as it is written, or why there is none. `notWorn` hatches the day.
    let shown: GooseShown
    /// Where it stands on the lane's scale. It counts only when `shown` is a value.
    let value: Double

    /// Nothing for a day without a reading, whatever `value` says.
    var reading: Double? {
        guard case .value = shown.withReason(), value.isFinite else { return nil }
        return value
    }
}

/// One end of a scale: the number, and how the formatter writes it. Percent and hours keep their sign, `98%` and `6h`. Any
/// other unit is left out, because the value above the strip has it: `95` for HRV.
struct GooseTrendEnd {
    let value: Double
    let label: GooseReadout
}

enum GooseTrendColour {
    case white
    case domain(GooseColorRole)
    /// Recovery only: the line takes the colour of each band it runs through.
    case bands
}

/// One place of a lane, with everything that was read there.
struct GooseTrendPlace {
    let at: GoosePlotPosition
    /// The day or the night as a number. The next one is 1 more.
    let count: Int64
    let readings: Int
    /// The strap was off every time.
    let isNotWorn: Bool
}

/// The average as the lines that may be drawn.
enum GooseTrendLines {
    /// Every place in `days` once, from the first to the last.
    static func places(_ days: [GooseTrendDay]) -> [GooseTrendPlace] {
        Dictionary(grouping: days, by: { $0.at }).compactMap { place -> GooseTrendPlace? in
            guard let count = number(place.key) else { return nil }
            let here = place.value
            return GooseTrendPlace(at: place.key, count: count, readings: here.filter { $0.reading != nil }.count,
                                   isNotWorn: here.allSatisfy { $0.shown == .missing(.notWorn) })
        }
        .sorted { $0.count < $1.count }
    }

    /// How much there is of what `least` asks for. Over days it is the days with a reading, however many each of them has.
    /// Around a dose each night has an average of its own, so it is the readings of the night with the most.
    static func have(_ places: [GooseTrendPlace], aroundDose: Bool) -> Int {
        aroundDose ? places.map(\.readings).max() ?? 0 : places.filter { $0.readings > 0 }.count
    }

    /// The average in runs of places that follow each other. A place with fewer readings than `least`, without an average, or
    /// left out ends a run, so nothing is ever drawn across it. A run also ends before each place in `startsAnew`.
    static func runs(_ places: [GooseTrendPlace], average: [GoosePlotPosition: Double], startsAnew: Set<GoosePlotPosition> = [],
                     least: Int = 1) -> [[(at: GoosePlotPosition, average: Double)]] {
        var runs: [[(at: GoosePlotPosition, average: Double)]] = []
        var before: Int64?
        for place in places where place.readings >= max(1, least) {
            guard let mean = average[place.at], mean.isFinite else { continue }
            if let before, before + 1 == place.count, !startsAnew.contains(place.at) {
                runs[runs.count - 1].append((place.at, mean))
            } else {
                runs.append([(place.at, mean)])
            }
            before = place.count
        }
        return runs
    }

    /// Side by side places that were not worn, as one stretch.
    static func notWorn(_ places: [GooseTrendPlace]) -> [(first: GooseTrendPlace, last: GooseTrendPlace)] {
        var stretches: [(first: GooseTrendPlace, last: GooseTrendPlace)] = []
        for place in places where place.isNotWorn {
            if let last = stretches.last, last.last.count + 1 == place.count {
                stretches[stretches.count - 1].last = place
            } else {
                stretches.append((place, place))
            }
        }
        return stretches
    }

    /// Nothing for a moment.
    private static func number(_ at: GoosePlotPosition) -> Int64? {
        switch at {
        case .day(let day): day.epochDay
        case .night(let night): Int64(night)
        case .moment: nil
        }
    }

    /// A run of Recovery cut where it goes from one band to the next. Each piece begins where the one before it ends.
    static func bands(_ run: [(x: Double, score: Double)]) -> [(role: GooseColorRole, points: [(x: Double, score: Double)])] {
        var pieces: [(role: GooseColorRole, points: [(x: Double, score: Double)])] = []
        for (from, to) in zip(run, run.dropFirst()) {
            let cuts = [GooseRecoveryBands.middleFrom, GooseRecoveryBands.goodFrom]
                .filter { min(from.score, to.score) < $0 && $0 < max(from.score, to.score) }
                .map { ($0 - from.score) / (to.score - from.score) }.sorted()
            var begin = from
            for share in cuts + [1] {
                let end = (x: from.x + (to.x - from.x) * share, score: from.score + (to.score - from.score) * share)
                let role = GooseRecoveryBands.role((begin.score + end.score) / 2)
                if pieces.last?.role == role {
                    pieces[pieces.count - 1].points.append(end)
                } else {
                    pieces.append((role, [begin, end]))
                }
                begin = end
            }
        }
        return pieces
    }
}

/// One measurement over weeks, or over the nights around a dose: its name and value, and a strip under them. The twin of
/// `GooseTrendLaneView.kt`: same name, same parameters. The core's `GooseTrendLane` is the measurement; this is the part that
/// draws one.
///
/// - `shown`: the value of the page's day. For a step or two periods, their difference.
/// - `days`: every day of the range, or every night around the dose, so that its axis is the stack's. A place without a
///   reading says why.
/// - `today`: the day of the app's one clock. A date far from it has its year.
/// - `average`: the 7-day average on each day, or the average of each night, from places with a reading only. The caller
///   works it out. For a step it is the average of the whole side, the same on every day of it.
/// - `usual`: the user's own range. Nothing while there is none.
/// - `guide`: a faint line for what is expected of everyone, where there is no usual range: 95 for blood oxygen.
/// - `scaleLow`, `scaleHigh`: every reading lies between them.
/// - `open`: the measurement's page. Without it there is no chevron.
/// - `detail`: the line under the name: `63%, then 72%`.
/// - `height`: 44 in a list of lanes, 138 for two that are read against each other, 226 alone on a page.
/// - `guides`: at 138 and 226, up to two lines across with their values. `at` is 0 at `scaleLow` and 1 at `scaleHigh`. They
///   stand in place of the numbers of the two ends. Where they do not fit, the key under the plot has them.
/// - `startsAnew`: the line ends before each of these places. The first day after a step.
/// - `least`: how many days with a reading the average needs, 7. Around a dose, how many readings each night needs, 3.
///
/// The beams, the mark and the dates are those of the `GooseStack` it stands in, also when it stands there alone. A finger
/// reads a day here. On nights around a dose the page gives the reading, through the stack's `read`: the night, its average and
/// how many nights that rests on.
struct GooseTrendLaneView: View {
    /// The height of the lowest reading, as a share of the plot.
    private static let floor = 0.1
    /// A flat average stops this far short of the edge of its last column, so its round end stands clear of the mark.
    private static let clearOfMark: CGFloat = 3

    @Environment(\.gooseTheme) private var theme
    /// One line of `axis`.
    @ScaledMetric(relativeTo: .caption) private var line: Double = 16
    @State private var fit = GooseGuideFit()
    /// `Not worn` in a gap, as wide as it is drawn.
    @State private var gapWord: CGFloat?

    private let name: String
    private let shown: GooseShown
    private let days: [GooseTrendDay]
    private let today: PkLocalDate
    private let average: [GoosePlotPosition: Double]
    private let usual: GooseTrack.Band?
    private let scaleLow: GooseTrendEnd
    private let scaleHigh: GooseTrendEnd
    private let colour: GooseTrendColour
    private let open: (() -> Void)?
    private let guide: Double?
    private let detail: String?
    private let height: GooseDayLineHeight
    private let guides: [GooseGuide]
    private let startsAnew: Set<GoosePlotPosition>
    private let least: Int

    init(name: String, shown: GooseShown, days: [GooseTrendDay], today: PkLocalDate, average: [GoosePlotPosition: Double],
         usual: GooseTrack.Band? = nil, scaleLow: GooseTrendEnd, scaleHigh: GooseTrendEnd, colour: GooseTrendColour,
         open: (() -> Void)? = nil, guide: Double? = nil, detail: String? = nil, height: GooseDayLineHeight = .strip,
         guides: [GooseGuide] = [],
         startsAnew: Set<GoosePlotPosition> = [], least: Int = 7) {
        self.name = name
        self.shown = shown
        self.days = days
        self.today = today
        self.average = average
        self.usual = usual
        self.scaleLow = scaleLow
        self.scaleHigh = scaleHigh
        self.colour = colour
        self.open = open
        self.guide = guide
        self.detail = detail
        self.height = height
        // A strip has no room for a line with its value.
        self.guides = height == .strip ? [] : Array(guides.prefix(2))
        self.startsAnew = startsAnew
        self.least = least
    }

    var body: some View {
        let places = GooseTrendLines.places(days)
        VStack(alignment: .leading, spacing: 0) {
            GooseListRow(title: name, detail: detail, kind: open == nil ? .reading(shown) : .value(shown), open: open)
                .padding(.horizontal, GooseSpacing.pageMargin)
            switch (places.first?.at, places.last?.at) {
            case (.day(let first)?, .day(let last)?):
                strip(places, axis: .days(first: first, last: last), leastHere: 1, read: dayReading)
            case (.night(let first)?, .night(let last)?):
                strip(places, axis: .nights(first: first, last: last), leastHere: least)
            default:
                // Nothing was given, so there is no range. The frame still says why. It has no place that a finger could read,
                // so it leaves the finger of its stack alone.
                strip([], axis: .nights(first: 0, last: 0), leastHere: least).environment(\.gooseStackPlace, nil)
            }
        }
    }

    private func strip(_ places: [GooseTrendPlace], axis: GooseChartAxis, leastHere: Int,
                       read: ((GoosePlotPosition) -> GoosePlotReading?)? = nil) -> some View {
        let have = GooseTrendLines.have(places, aroundDose: isAroundDose(axis))
        let isLoading = have == 0 && (shown == .loading || days.contains { $0.shown == .loading })
        let few = have < least
        let shownGuides = guides.map { GooseGuide(at: Self.floor + (1 - Self.floor) * $0.at, label: $0.label) }
        // In very large text the lowest number needs more.
        let tall = max(Double(height.rawValue), line * 2 + GooseSpacing.s8)
        return VStack(alignment: .leading, spacing: 0) {
            legend(few ? tooFew(have, axis) : nil, hasHatching: places.contains(where: \.isNotWorn))
                // It keeps its room, so nothing moves when the readings come.
                .opacity(have > 0 ? 1 : 0)
                .accessibilityHidden(have == 0)
            GooseChartFrame(
                unit: "",
                height: tall,
                axis: axis,
                // Without a reading there is no scale either.
                guides: have == 0 ? [] : GooseGuideNumbers.lines(shownGuides),
                read: read,
                emptyReason: have == 0 && !isLoading ? reason : nil,
                loading: isLoading,
                spoken: name
            ) { area in
                ZStack {
                    Canvas { context, _ in draw(places, area, few: few, leastHere: leastHere, in: &context) }
                        .accessibilityHidden(true)
                    let stretches = GooseTrendLines.notWorn(places)
                    ForEach(stretches.indices, id: \.self) { index in
                        let off = edges(stretches[index], places, area)
                        let middle = (off.from + off.until) / 2
                        if off.until - off.from > line * 4 {
                            // Over the line of the lowest number.
                            GoosePlotLabel(x: middle, y: (area.y(0) - line) / 2) {
                                GooseText(GooseMissing.notWorn.text, role: .axis, color: .textSecondary)
                                    .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { gapWord = $0 }
                            }
                            .opacity(isLeftOfNumbers(middle, area) ? 1 : 0)
                            // The key says it, for every gap.
                            .accessibilityHidden(true)
                        }
                    }
                    // Over the readings, with the rim that every number in a plot has.
                    if guides.isEmpty {
                        GoosePlotLabel(x: area.size.width, y: area.y(0), edge: .bottom) {
                            GooseText(scaleLow.label, role: .axis, color: .textTertiary).goosePlotRim()
                        }
                        .accessibilityHidden(true)
                    } else {
                        GooseGuideNumbers(area: area, guides: shownGuides,
                                          most: max(0, area.size.width - 2 * GooseSpacing.pageMargin), fit: $fit)
                        // The same words, whether the numbers stand at their lines or in the key.
                        Color.clear.allowsHitTesting(false).accessibilityElement().accessibilityLabel(Text(verbatim: linesAt))
                    }
                }
            }
            if have > 0, !guides.isEmpty, fit.isInKey {
                GooseGuideKeyEntry(text: linesAt)
                    .padding(.horizontal, GooseSpacing.pageMargin)
                    .padding(.top, GooseSpacing.s8)
                    .accessibilityHidden(true)
            }
        }
    }

    /// `Lines at 50% and 70%`
    private var linesAt: String {
        GooseFormatter.linesAt(guides.sorted { $0.at < $1.at }.map { GooseReadout(parts: [GooseReadoutPart(number: $0.label)]) })
    }

    /// `Not worn` gives way to the numbers of the lines, because the key has it too.
    private func isLeftOfNumbers(_ middle: CGFloat, _ area: GoosePlotArea) -> Bool {
        guard let gapWord else { return false }
        guard !guides.isEmpty, !fit.isInKey else { return true }
        let end = GoosePlotLabel.middle(middle, wide: gapWord, in: area.size.width) + gapWord / 2
        return end + GooseSpacing.s4 <= area.size.width - GooseSpacing.pageMargin - fit.widest
    }

    /// The line over the strip: what has to be said about it, and the highest number of its scale. They stand here and not in
    /// the strip, so no reading runs behind them.
    private func legend(_ tooFew: GooseMissing?, hasHatching: Bool) -> some View {
        HStack(alignment: .bottom, spacing: GooseSpacing.s12) {
            GooseFlowLayout(spacing: GooseSpacing.s12, lineSpacing: 0) {
                if let tooFew { GooseText(tooFew.text, role: .axis) }
                if let unit { GooseText(unit, role: .axis).accessibilityHidden(true) }
                if hasHatching { GooseNotWornKey(role: .axis) }
            }
            Spacer(minLength: 0)
            if guides.isEmpty {
                GooseText(scaleHigh.label, role: .axis, color: .textTertiary).fixedSize().accessibilityHidden(true)
            }
        }
        .padding(.horizontal, GooseSpacing.pageMargin)
        .frame(minHeight: guides.isEmpty ? line : 0)
    }

    /// With no reading at all: why the value itself has none, else that there are no nights.
    private var reason: GooseMissing {
        if case .missing(let reason) = shown.withReason() { return reason }
        return .noNights
    }

    /// The unit of the two ends, where neither they nor the value of the row have it: `ms`, on a day without a reading.
    private var unit: String? {
        if case .value = shown.withReason() { return nil }
        guard scaleHigh.label.parts.allSatisfy({ $0.unit == nil }) else { return nil }
        for day in days {
            if day.reading != nil, case .value(let readout) = day.shown { return readout.parts.first?.unit }
        }
        return nil
    }

    private func tooFew(_ have: Int, _ axis: GooseChartAxis) -> GooseMissing {
        isAroundDose(axis) ? .tooFewDoseNights(have: have, need: least) : .tooFewNights(have: have, need: least)
    }

    private func isAroundDose(_ axis: GooseChartAxis) -> Bool {
        if case .nights = axis { true } else { false }
    }

    // MARK: - Drawing

    /// The lowest and the highest reading keep clear of the edges.
    private func y(_ value: Double, _ area: GoosePlotArea) -> CGFloat {
        let share = (value - scaleLow.value) / max(scaleHigh.value - scaleLow.value, .leastNonzeroMagnitude)
        return area.y(Self.floor + (1 - Self.floor) * share)
    }

    /// Half the width of a column.
    private func halfColumn(_ places: [GooseTrendPlace], _ area: GoosePlotArea) -> CGFloat {
        guard let first = places.first, let last = places.last else { return 0 }
        return area.size.width / CGFloat(last.count - first.count + 1) / 2
    }

    /// The outer edges of the columns of a stretch.
    private func edges(_ stretch: (first: GooseTrendPlace, last: GooseTrendPlace), _ places: [GooseTrendPlace],
                       _ area: GoosePlotArea) -> (from: CGFloat, until: CGFloat) {
        let half = halfColumn(places, area)
        return (area.x(stretch.first.at) - half, area.x(stretch.last.at) + half)
    }

    private func draw(_ places: [GooseTrendPlace], _ area: GoosePlotArea, few: Bool, leastHere: Int, in context: inout GraphicsContext) {
        let base = area.y(0), white = theme.color(.textPrimary)
        if let usual {
            let top = max(0, y(usual.high, area)), bottom = min(base, y(usual.low, area))
            context.fill(Path(CGRect(x: 0, y: top, width: area.size.width, height: max(0, bottom - top))),
                         with: .color(theme.color(.textTertiary, opacity: 0.17)))
        }
        if let guide {
            context.fill(Path(CGRect(x: 0, y: y(guide, area) - 0.5, width: area.size.width, height: 1)), with: .color(theme.color(.faintLine)))
        }
        for stretch in GooseTrendLines.notWorn(places) {
            let off = edges(stretch, places, area)
            drawGooseNotWorn(CGRect(x: off.from, y: 0, width: off.until - off.from, height: base),
                             colour: theme.color(.textTertiary), in: &context)
        }
        let isStrip = height == .strip, isDense = places.count > 30
        let radius: CGFloat = few || (!isStrip && !isDense) ? 2.5 : isDense && isStrip ? 1 : 1.5
        for day in days {
            guard let value = day.reading else { continue }
            let left = area.x(day.at) - radius, top = y(value, area) - radius
            context.fill(Path(ellipseIn: CGRect(x: left, y: top, width: radius * 2, height: radius * 2)),
                         with: .color(white.opacity(few ? 0.8 : isStrip ? 0.45 : 0.5)))
        }
        guard !few else { return }
        // The average of a side of a step holds for all of its days, so it reaches over the whole of their columns.
        let reach = startsAnew.isEmpty ? 0 : max(0, halfColumn(places, area) - Self.clearOfMark)
        for run in GooseTrendLines.runs(places, average: average, startsAnew: startsAnew, least: leastHere) {
            var points = run.map { (x: Double(area.x($0.at)), score: $0.average) }
            // An average with a gap on both sides is a dot. In a step it is a line as wide as its column.
            if !startsAnew.isEmpty || points.count == 1, let first = points.first, let last = points.last {
                points.insert((x: first.x - Double(reach), score: first.score), at: 0)
                points.append((x: last.x + Double(reach), score: last.score))
            }
            switch colour {
            case .white: line(points, theme.color(.textPrimary), area, in: &context)
            case .domain(let role): line(points, theme.color(role), area, in: &context)
            case .bands:
                for piece in GooseTrendLines.bands(points) { line(piece.points, theme.color(piece.role), area, in: &context) }
            }
        }
    }

    private func line(_ points: [(x: Double, score: Double)], _ colour: Color, _ area: GoosePlotArea, in context: inout GraphicsContext) {
        var path = Path()
        path.addLines(points.map { CGPoint(x: $0.x, y: y($0.score, area)) })
        drawGlowingCurve(path, colour: colour, in: &context)
    }

    private func dayReading(_ position: GoosePlotPosition) -> GoosePlotReading? {
        let here = days.filter { $0.at == position }
        guard case .day(let date) = position, !here.isEmpty else { return nil }
        return GoosePlotReading(title: GooseFormatter.shortDate(date, today: today), values: here.map { (name: name, shown: $0.shown.withReason()) })
    }
}
