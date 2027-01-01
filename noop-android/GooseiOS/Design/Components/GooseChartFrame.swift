import GooseAppState
import GooseBiohack
import Observation
import SwiftUI

// The one frame round every plot: the unit, the names of the beams, the grid, the times, and reading with a finger.
// The twin of `GooseChartFrame.kt`: same names, same parameters, same sizes.

// MARK: - The axis

/// A place on an axis: a moment, in seconds since 1970, a day, or a night counted from a dose.
enum GoosePlotPosition: Hashable, Sendable {
    case moment(Int64)
    case day(PkLocalDate)
    /// 0 is the first night after the dose, −1 the night before it.
    case night(Int)
}

/// The clock, the days or the nights a plot runs over, from its left edge to its right edge.
enum GooseChartAxis: Hashable, Sendable {
    case clock(start: Int64, end: Int64, zone: PkZone)
    /// Both days are on it. Each has a column of the same width.
    case days(first: PkLocalDate, last: PkLocalDate)
    /// Nights around a dose, both on it: −3 to 3. Each has a column of the same width.
    case nights(first: Int, last: Int)
}

extension GooseChartAxis {
    /// Most times or dates under a plot.
    static let mostTicks = 5
    /// Most nights named under a plot: `−3` to `+3`.
    static let mostNights = 7
    private static let day: Int64 = 86_400
    /// The steps a clock may have, in seconds: from a second to 12 hours, then whole days. Each is at most 2.5 times the one
    /// before it, so a clock never has fewer than two times under it, but for one of a few seconds.
    private static let clockSteps: [Int64] = [1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1_800, 3_600, 7_200, 10_800, 21_600, 43_200]
    private static let daySteps: [Int64] = [1, 2, 7, 14, 28, 91, 182, 364].map { $0 * day }

    /// How many columns the axis has. A clock has none.
    fileprivate var columns: Int64 {
        switch self {
        case .clock: 0
        case .days(let first, let last): max(1, last.epochDay - first.epochDay + 1)
        case .nights(let first, let last): max(1, Int64(last - first + 1))
        }
    }

    private var clockLength: Int64? {
        if case .clock(let start, let end, _) = self { end - start } else { nil }
    }

    /// Up to two hours a finger reads whole seconds, and the reading says them. On a longer clock a minute is only a few
    /// points wide.
    fileprivate var readsSeconds: Bool { clockLength.map { $0 <= 7_200 } ?? false }

    /// The zone of its clock. Days and nights have none.
    fileprivate var zone: PkZone? {
        if case .clock(_, _, let zone) = self { zone } else { nil }
    }

    /// Where `at` is on a plot by itself. See `GoosePlotSpan`, which is the one owner.
    func fraction(_ at: GoosePlotPosition) -> Double? { GoosePlotSpan(own: self).place(at) }

    /// Where `beam` stands. A mark on a day stands where the day begins, because the change is between two nights.
    func fraction(_ beam: GooseBeam) -> Double? {
        guard beam.kind == .mark, case .day(let day) = beam.at else { return fraction(beam.at) }
        return GoosePlotSpan(own: self).edges(of: day)?.from
    }

    /// Whether a moment, in thousandths of a second, is on the clock. Said here and nowhere else: its first moment is on it, and
    /// its last one too, so a live plot may end at now. But where the next Goose day begins at its end, that moment belongs to
    /// the next day and is not on it.
    func contains(_ moment: Int64) -> Bool {
        guard case .clock(let start, let end, let zone) = self, end > start, moment >= start * 1_000 else { return false }
        if moment < end * 1_000 { return true }
        return moment == end * 1_000 && DoseDueSlots.logicalDayWindow(DoseDueSlots.logicalDay(nowSec: end, zone: zone), zone: zone).start != end
    }

    /// One step along the axis, for a screen reader: a day, a night, or a twenty-fourth of the clock.
    fileprivate func step(from at: GoosePlotPosition, by direction: Int) -> GoosePlotPosition {
        switch (self, at) {
        case (.clock(let start, let end, _), .moment(let moment)):
            let next = moment + Int64(direction) * max(1, (end - start) / 24)
            return .moment(min(max(next, start), last))
        case (.days(let first, let last), .day(let day)): return .day(min(max(day.plusDays(Int64(direction)), first), last))
        case (.nights(let first, let last), .night(let night)): return .night(min(max(night + direction, first), last))
        default: return at
        }
    }

    /// The last second a finger reads on a clock.
    private var last: Int64 {
        guard case .clock(let start, let end, _) = self else { return 0 }
        return contains(end * 1_000) ? end : max(start, end - (readsSeconds ? 1 : 60))
    }

    /// The place at the right edge.
    fileprivate var lastPosition: GoosePlotPosition {
        switch self {
        case .clock: .moment(last)
        case .days(_, let last): .day(last)
        case .nights(_, let last): .night(last)
        }
    }

    /// The part of the axis a finger feels as one step: a quarter of an hour, a day, or a night.
    fileprivate func detent(_ at: GoosePlotPosition) -> Int64 {
        switch at {
        case .moment(let moment): return moment / 900
        case .day(let day): return day.epochDay
        case .night(let night): return Int64(night)
        }
    }

    /// What a finger reads there, and the only place that says how: `14:40`, on a short clock `14:40:25`, over several days
    /// `Tue 22 Dec, 14:40`, `22 Dec`, or `2 nights after`. `today` decides whether a date needs its year.
    /// Without it the year is always there: it is never wrong, only longer.
    func label(_ at: GoosePlotPosition, today: PkLocalDate? = nil) -> String {
        switch (self, at) {
        case (.clock(let start, let end, let zone), .moment(let moment)):
            if readsSeconds { return GooseFormatter.timeWithSeconds(moment, zone: zone) }
            guard end - start > 25 * 3_600 else { return GooseFormatter.time(moment, zone: zone) }
            let farAway = PkLocalDate(epochSec: moment, zone: zone).plusDays(400)
            return GooseFormatter.dateTime(moment, zone: zone, today: today ?? farAway)
        case (_, .day(let day)): return GooseFormatter.axisDate(day)
        case (_, .night(let night)): return GooseFormatter.nightFromDose(night)
        case (.days, .moment), (.nights, .moment): return GooseFormatter.noValue
        }
    }

    /// From its first moment, day or night to its last: `04:00 to 04:00`. Not what a finger reads at the edges, because that is
    /// rounded.
    func spanned(today: PkLocalDate? = nil) -> String {
        let ends: (GoosePlotPosition, GoosePlotPosition) = switch self {
        case .clock(let start, let end, _): (.moment(start), .moment(end))
        case .days(let first, let last): (.day(first), .day(last))
        case .nights(let first, let last): (.night(first), .night(last))
        }
        return "\(label(ends.0, today: today)) to \(label(ends.1, today: today))"
    }

    /// The times or dates of this axis: whole steps of the local clock, at most five. Midnight is a date where the axis is
    /// longer than a day. Nights are counted from the dose, `−3` to `+3`, at most seven, and 0 is one of them.
    /// `byDay` leaves out every other time, for a compound taken once a week.
    func ticks(byDay: Bool = false) -> [GooseTick] {
        switch self {
        case .days(let first, let last):
            let step = (columns + Int64(Self.mostTicks) - 1) / Int64(Self.mostTicks)
            return stride(from: last.epochDay, through: first.epochDay, by: -Int(step)).reversed().map { epochDay in
                let day = PkLocalDate(epochDay: epochDay)
                return GooseTick(at: .day(day), label: GooseFormatter.axisDate(day))
            }
        case .nights(let first, let last):
            guard first <= last else { return [] }
            var step = 1
            var nights = Array(first...last)
            while nights.count > Self.mostNights {
                step += 1
                nights = (first...last).filter { $0 % step == 0 }
            }
            return nights.map { GooseTick(at: .night($0), label: GooseFormatter.change(from: 0, to: Double($0), unit: nil).text) }
        case .clock(let start, let end, let zone):
            guard end > start else { return [] }
            for step in byDay ? Self.daySteps : Self.clockSteps + Self.daySteps {
                let moments = Self.moments(every: step, start: start, end: end, zone: zone)
                guard moments.count <= Self.mostTicks else { continue }
                return moments.map { moment in
                    let day = PkLocalDate(epochSec: moment, zone: zone)
                    let isDate = step >= Self.day || (end - start > 25 * 3_600 && moment == day.atStartOfDay(zone))
                    return GooseTick(at: .moment(moment), label: isDate ? GooseFormatter.axisDate(day)
                        : step < 60 ? GooseFormatter.timeWithSeconds(moment, zone: zone) : GooseFormatter.time(moment, zone: zone))
                }
            }
            return []
        }
    }

    /// Every whole `step` of the local clock from `start` to `end`. It gives up past the most a plot may show.
    private static func moments(every step: Int64, start: Int64, end: Int64, zone: PkZone) -> [Int64] {
        let onTheClock = zone.localSeconds(atEpoch: start)
        // Up to half an hour the steps go by the time that passes. A clock moves by half hours at the least, so they stay on
        // whole ones, and in the hour that it shows twice, both have their times.
        if step <= 1_800 {
            let first = start + (step - onTheClock % step) % step
            return Array(stride(from: first, through: end, by: Int(step)).prefix(mostTicks + 1))
        }
        var local = onTheClock / step * step
        var out: [Int64] = []
        while out.count <= mostTicks {
            let moment = zone.epochSec(ofLocalSeconds: local)
            if moment > end { break }
            if moment >= start { out.append(moment) }
            local += step
        }
        return out
    }
}

// MARK: - Where things stand

/// One place in time that every plot of a stack can find on its own axis. A moment is in whole thousandths of a second, with the
/// zone that says to which Goose day it belongs.
enum GoosePlotSpot: Hashable, Sendable {
    case moment(Int64, PkZone)
    case day(PkLocalDate)
    case night(Int)
}

/// Where things stand across a plot. The one owner: curves, beams, times and the finger all ask it.
///
/// A plot by itself stands on its own axis. In a stack every plot stands on the stack's, so one line down the stack is one
/// moment in all of them. One can have a clock and the next days. A Goose day goes from 04:00 to 04:00 on the clock of its zone,
/// and has 23 or 25 hours where the clocks change, so the two agree there as well.
///
/// `place` leads from a moment to a point, and `spot` from a point to a moment. Both reckon in whole numbers, and nobody else
/// makes a time out of a share of the width. From one plot to another only the spot goes, through `position`, without a point.
struct GoosePlotSpan {
    let own: GooseChartAxis
    var stack: GooseChartAxis?

    /// A column of a day in whole parts, whatever the day's length.
    private static let parts: Int64 = 86_400_000

    /// The axis it stands on. Nights are counted from a dose and have no dates, so they stand only among nights.
    private var ground: GooseChartAxis {
        guard let stack else { return own }
        return switch (own, stack) {
        case (.nights, .nights): stack
        case (.nights, _), (_, .nights): own
        default: stack
        }
    }

    /// When a Goose day opens and closes, in thousandths of a second.
    private static func window(_ day: PkLocalDate, _ zone: PkZone) -> (from: Int64, until: Int64) {
        let window = DoseDueSlots.logicalDayWindow(day, zone: zone)
        return (window.start * 1_000, window.end * 1_000)
    }

    private static func day(_ moment: Int64, _ zone: PkZone) -> PkLocalDate {
        DoseDueSlots.logicalDay(nowSec: Int64((Double(moment) / 1_000).rounded(.down)), zone: zone)
    }

    // From a moment to a point.

    /// From 0 at the left edge to 1 at the right, and beyond them for what lies outside. Nothing where the axis has no such place.
    /// A day or a night is the middle of its column.
    func place(_ spot: GoosePlotSpot) -> Double? {
        switch (ground, spot) {
        case (.clock(let start, let end, _), .moment(let moment, _)):
            return end > start ? Double(moment - start * 1_000) / Double((end - start) * 1_000) : nil
        case (.days(let first, _), .moment(let moment, let zone)):
            let day = Self.day(moment, zone), window = Self.window(day, zone)
            let dayShare = Double(moment - window.from) / Double(max(1, window.until - window.from))
            return (Double(day.epochDay - first.epochDay) + dayShare) / Double(ground.columns)
        case (_, .day(let day)): return edges(of: day).map { ($0.from + $0.to) / 2 }
        case (.nights(let first, _), .night(let night)): return (Double(night - first) + 0.5) / Double(ground.columns)
        case (.nights, .moment), (.clock, .night), (.days, .night): return nil
        }
    }

    /// The same for a place on the plot's own axis. `millis` are for beats.
    func place(_ at: GoosePlotPosition, millis: Int = 0) -> Double? { spot(of: at, millis: millis).flatMap { place($0) } }

    /// The edges of a Goose day.
    func edges(of day: PkLocalDate) -> (from: Double, to: Double)? {
        switch ground {
        case .clock(_, _, let zone):
            let window = Self.window(day, zone)
            guard let from = place(.moment(window.from, zone)), let to = place(.moment(window.until, zone)) else { return nil }
            return (from, to)
        case .days(let first, _):
            let index = Double(day.epochDay - first.epochDay), columns = Double(ground.columns)
            return (index / columns, (index + 1) / columns)
        case .nights: return nil
        }
    }

    /// The part of the width that is the plot's own. In a stack its clock can be shorter than the stack's.
    var extent: (from: Double, to: Double) {
        let ends: (Double?, Double?) = switch own {
        case .clock(let start, let end, let zone): (place(.moment(start * 1_000, zone)), place(.moment(end * 1_000, zone)))
        case .days(let first, let last): (edges(of: first)?.from, edges(of: last)?.to)
        case .nights: (0, 1)
        }
        return (min(1, max(0, ends.0 ?? 0)), min(1, max(0, ends.1 ?? 1)))
    }

    // From a point to a moment.

    /// What a finger at `place` points at: a day, a night, or a moment. A moment is a whole minute, on a short clock a whole
    /// second, and with `isExact` a thousandth of one.
    func spot(at place: Double, isExact: Bool = false) -> GoosePlotSpot? {
        let share = place.isFinite ? min(1, max(0, place)) : 0
        switch ground {
        case .clock(let start, let end, let zone):
            let length = (end - start) * 1_000, passed = Int64((Double(length) * share).rounded())
            return onOwn(moment: start * 1_000 + passed, zone, from: start * 1_000, isLast: { !ground.contains($0) }, isExact: isExact)
        case .days(let first, _):
            let passed = Int64((Double(ground.columns * Self.parts) * share).rounded())
            let index = min(ground.columns - 1, passed / Self.parts), day = first.plusDays(index)
            guard let zone = own.zone else { return .day(day) }
            let window = Self.window(day, zone)
            let offset = Int64((Double(passed - index * Self.parts) * Double(window.until - window.from) / Double(Self.parts)).rounded())
            let moment = window.from + offset
            return onOwn(moment: moment, zone, from: window.from, isLast: { index == ground.columns - 1 && $0 >= window.until },
                         isExact: isExact)
        case .nights(let first, _):
            let passed = Int64((Double(ground.columns * Self.parts) * share).rounded())
            return .night(first + Int(min(ground.columns - 1, passed / Self.parts)))
        }
    }

    /// How long the width is, in thousandths of a second. Nothing without a clock.
    var length: Int64? {
        guard case .moment(let from, _)? = spot(at: 0, isExact: true), case .moment(let until, _)? = spot(at: 1, isExact: true) else { return nil }
        return until - from
    }

    /// How long one screen point is at `moment`, in thousandths of a second. Nothing without a clock.
    func pointLength(at moment: Int64, width: Double) -> Int64? {
        guard width > 0 else { return nil }
        if case .days = ground, let zone = own.zone {
            let window = Self.window(Self.day(moment, zone), zone)
            return Int64(Double((window.until - window.from) * ground.columns) / width)
        }
        return length.map { Int64(Double($0) / width) }
    }

    /// `moment` as the clock axis reads it. `isLast` says that it is past the last one of the width.
    private func onOwn(moment: Int64, _ zone: PkZone, from: Int64, isLast: (Int64) -> Bool, isExact: Bool) -> GoosePlotSpot {
        let showsSeconds = own.zone != nil ? own.readsSeconds : ground.readsSeconds
        // 25.6 seconds are still 25, as on a clock. A minute is the nearest one.
        let unit: Int64 = isExact ? 1 : showsSeconds ? 1_000 : 60_000
        let passed = moment - from, half = showsSeconds ? 0 : unit / 2
        let whole = from + (passed + half) / unit * unit
        guard isLast(whole) else { return .moment(whole, zone) }
        return .moment(from + (passed - 1) / unit * unit, zone)
    }

    // From one plot to another.

    /// What the plot's own axis has at `spot`. Nothing outside its own hours or days.
    func position(of spot: GoosePlotSpot) -> GoosePlotPosition? {
        switch (own, spot) {
        case (.clock, .moment(let moment, _)):
            return own.contains(moment) ? .moment(Int64((Double(moment) / 1_000).rounded(.down))) : nil
        case (.clock(_, _, let zone), .day(let day)):
            let window = Self.window(day, zone), middle = window.from + (window.until - window.from) / 2
            return own.contains(middle) ? .moment(middle / 1_000) : nil
        case (.days(let first, let last), .moment(let moment, let zone)):
            let day = Self.day(moment, zone)
            return day >= first && day <= last ? .day(day) : nil
        case (.days(let first, let last), .day(let day)): return day >= first && day <= last ? .day(day) : nil
        case (.nights(let first, let last), .night(let night)): return night >= first && night <= last ? .night(night) : nil
        case (.nights, _), (_, .night): return nil
        }
    }

    /// The moment at `spot` in thousandths of a second, for a plot whose readings are read one by one.
    func moment(of spot: GoosePlotSpot) -> Int64? {
        if case .moment(let moment, _) = spot { return own.contains(moment) ? moment : nil }
        guard case .moment(let second)? = position(of: spot) else { return nil }
        return second * 1_000
    }

    func spot(of at: GoosePlotPosition, millis: Int = 0) -> GoosePlotSpot? {
        switch at {
        case .moment(let moment): own.zone.map { .moment(moment * 1_000 + Int64(millis), $0) }
        case .day(let day): .day(day)
        case .night(let night): .night(night)
        }
    }

    /// What a finger at `place` reads.
    func position(_ place: Double) -> GoosePlotPosition? { spot(at: place).flatMap { position(of: $0) } }
}

// MARK: - Now

/// What a plot has at now and after it. The one owner: the beams of a plot and of a stack, the dot and a compound's mark ask
/// `onPlot`, what is dim asks `ahead`, and a reading asks `shows`.
extension GoosePlotSpan {
    /// `now` where it has a beam: on the plot's own clock and on that of the stack. A stack of days has no beam for a moment, so
    /// nothing in it is marked at now either.
    func onPlot(_ now: Int64?) -> Int64? {
        now.flatMap { own.contains($0 * 1_000) && (stack ?? own).contains($0 * 1_000) ? $0 : nil }
    }
}

extension GooseChartAxis {
    /// The same for a plot by itself, and for the stack.
    func onPlot(_ now: Int64?) -> Int64? { GoosePlotSpan(own: self).onPlot(now) }

    /// The moment from which all of the clock lies ahead. Nothing when none of it does: on a past day.
    func ahead(of now: Int64?) -> Int64? {
        guard let now, case .clock(let start, let end, _) = self, now < end else { return nil }
        return max(now, start)
    }

    /// Whether a reading at `moment`, in thousandths of a second, is on the clock. After now only when it is worked out. `now` and
    /// `workedOutFrom` are in seconds.
    func shows(_ moment: Int64, now: Int64?, workedOutFrom: Int64?) -> Bool {
        guard contains(moment) else { return false }
        return now.map { moment <= $0 * 1_000 } ?? true || workedOutFrom.map { moment >= $0 * 1_000 } ?? false
    }
}

/// A line across the plot with its value. `at` is 0 at the base line and 1 at the top.
struct GooseGuide {
    let at: Double
    let label: String
}

/// A time or a date under the plot.
struct GooseTick {
    let at: GoosePlotPosition
    let label: String
}

/// What a finger reads at one place: the time or the date, and each value with its name. An empty name is left out. With no
/// values the frame says "No reading" after the title.
struct GoosePlotReading {
    let title: String
    let values: [(name: String, shown: GooseShown)]
}

// MARK: - The plotting area

/// The room a plot draws in, edge to edge, between the top line and the times.
struct GoosePlotArea {
    let size: CGSize
    fileprivate let span: GoosePlotSpan
    /// The room above the highest value, where its label stands.
    fileprivate let headroom: CGFloat

    /// `stack` is the axis of the stack the plot is in.
    init(size: CGSize, axis: GooseChartAxis, stack: GooseChartAxis? = nil, headroom: CGFloat = 0) {
        self.size = size
        span = GoosePlotSpan(own: axis, stack: stack)
        self.headroom = headroom
    }

    /// Not a number when the axis has no such place. `millis` are the thousandths of a moment, such as a beat's.
    func x(_ at: GoosePlotPosition, millis: Int = 0) -> CGFloat {
        span.place(at, millis: millis).map { CGFloat($0) * size.width } ?? .nan
    }

    /// Where a compound's mark for `moment` stands whole: there, or 8 inside where that is nearer to an edge of the plot, with the
    /// moment of that place. So the mark moves along its curve and is never cut.
    func markPlace(_ moment: Int64) -> (x: CGFloat, at: Int64) {
        let edge: CGFloat = 8, place = x(.moment(moment))
        guard place.isFinite, own.width > 2 * edge else { return (place, moment) }
        let inside = min(max(place, own.minX + edge), own.maxX - edge)
        guard inside != place, case .moment(let millis, _)? = span.spot(at: Double(inside / size.width), isExact: true) else {
            return (place, moment)
        }
        return (inside, millis / 1_000)
    }

    /// Where the part after `now` begins. Nothing when none of it does. See `GooseChartAxis.ahead`.
    func aheadX(of now: Int64?) -> CGFloat? { span.own.ahead(of: now).map { x(.moment($0)) } }

    /// `now` where it has a beam. See `GoosePlotSpan.onPlot`.
    func onPlot(_ now: Int64?) -> Int64? { span.onPlot(now) }

    /// The part of the width that is the plot's own.
    fileprivate var own: CGRect {
        let extent = span.extent
        return CGRect(x: CGFloat(extent.from) * size.width, y: 0, width: CGFloat(extent.to - extent.from) * size.width, height: size.height)
    }

    /// 0 is the base line, 1 the highest value.
    func y(_ share: Double) -> CGFloat {
        size.height - CGFloat(share) * max(0, size.height - headroom)
    }
}

/// One reading on a curve. `share` is its height, from 0 to 1. Nothing where there is no reading.
struct GoosePlotPoint: Hashable, Sendable {
    let at: GoosePlotPosition
    let share: Double?
}

/// Where a curve breaks.
enum GooseStretches {
    /// The readings that belong together. A stretch ends at a point with no reading, and where two readings are more than
    /// `longestStep` seconds apart. A curve is drawn along each stretch and never from one to the next.
    static func of(_ points: [GoosePlotPoint], longestStep: Int64? = nil) -> [[GoosePlotPoint]] {
        var stretches: [[GoosePlotPoint]] = []
        var current: [GoosePlotPoint] = []
        func end() {
            if !current.isEmpty { stretches.append(current) }
            current = []
        }
        for point in points {
            guard let share = point.share, share.isFinite else {
                end()
                continue
            }
            if let longestStep, let last = current.last, case .moment(let before) = last.at, case .moment(let now) = point.at,
               now - before > longestStep {
                end()
            }
            current.append(point)
        }
        end()
        return stretches
    }
}

extension GoosePlotArea {
    /// The line through `points`, in order of time, broken at every gap. A reading with a gap on both sides is a dot.
    func line(_ points: [GoosePlotPoint], longestStep: Int64? = nil) -> Path {
        line(along: GooseStretches.of(points, longestStep: longestStep).map { stretch in
            stretch.map { CGPoint(x: x($0.at), y: y($0.share ?? 0)) }
        })
    }

    /// The line along each of `stretches`, and nothing between them. One point is a dot.
    func line(along stretches: [[CGPoint]]) -> Path {
        var path = Path()
        for stretch in stretches {
            let places = stretch.filter { $0.x.isFinite }
            guard let first = places.first else { continue }
            path.move(to: first)
            for place in places.count == 1 ? places[...] : places.dropFirst() { path.addLine(to: place) }
        }
        return path
    }
}

// MARK: - Curves that glow

private enum GooseCurveLook {
    static let core: CGFloat = 2.2
    static let wideGlow: CGFloat = 4.4
    static let wideBlur: CGFloat = 7
    static let tightBlur: CGFloat = 2
    static let fill = 0.32
}

/// A curve: a wide soft glow, a tight glow, a solid line, and a fill that fades to nothing at `baseY`. Without `baseY`
/// there is no fill. `strength` is 0.5 for an estimate after now.
func drawGlowingCurve(_ path: Path, colour: Color, strength: Double = 1, baseY: CGFloat? = nil,
                      in context: inout GraphicsContext) {
    guard !path.isEmpty else { return }
    let lit = colour.opacity(strength)
    GooseCore21CanvasHelpers.strokePhosphor(path, in: &context, color: lit, coreWidth: GooseCurveLook.core,
                                            haloWidth: GooseCurveLook.wideGlow, haloBlur: GooseCurveLook.wideBlur,
                                            tightBlur: GooseCurveLook.tightBlur, haloOpacity: 1, tightOpacity: 1)
    let top = path.boundingRect.minY
    guard let baseY, top < baseY else { return }
    context.fill(areaUnder(path, baseY: baseY), with: .linearGradient(
        Gradient(colors: [lit.opacity(GooseCurveLook.fill), lit.opacity(0)]),
        startPoint: CGPoint(x: 0, y: top), endPoint: CGPoint(x: 0, y: baseY)))
}

/// The room between each stretch of `path` and the base line. Two stretches are never joined.
private func areaUnder(_ path: Path, baseY: CGFloat) -> Path {
    var area = Path()
    var first: CGPoint?
    var last: CGPoint?
    func close() {
        guard let start = first, let end = last else { return }
        area.addLine(to: CGPoint(x: end.x, y: baseY))
        area.addLine(to: CGPoint(x: start.x, y: baseY))
        area.closeSubpath()
        first = nil
        last = nil
    }
    path.forEach { element in
        switch element {
        case .move(let to):
            close()
            area.move(to: to)
            first = to
            last = to
        case .line(let to):
            area.addLine(to: to)
            last = to
        case .quadCurve(let to, let control):
            area.addQuadCurve(to: to, control: control)
            last = to
        case .curve(let to, let control1, let control2):
            area.addCurve(to: to, control1: control1, control2: control2)
            last = to
        case .closeSubpath:
            break
        }
    }
    close()
    return area
}

/// The dot where a curve meets a beam: 8 across, with an edge in the colour of the surface, so it stands off the curve.
func drawGooseDot(at point: CGPoint, colour: Color, edge: Color, in context: inout GraphicsContext) {
    guard point.x.isFinite, point.y.isFinite else { return }
    context.fill(Path(ellipseIn: CGRect(x: point.x - 5, y: point.y - 5, width: 10, height: 10)), with: .color(edge))
    context.fill(Path(ellipseIn: CGRect(x: point.x - 4, y: point.y - 4, width: 8, height: 8)), with: .color(colour))
}

/// A stretch with nothing in it, for inside a frame: hatched, with its reason in the middle when there is room. The strap
/// was off: `Not worn`.
struct GoosePlotGap: View {
    @Environment(\.gooseTheme) private var theme

    let area: GoosePlotArea
    let from: GoosePlotPosition
    let to: GoosePlotPosition
    let reason: GooseMissing

    var body: some View {
        let left = area.x(from), right = area.x(to)
        if left.isFinite, right.isFinite, right > left {
            Canvas { context, size in
                GooseCore21CanvasHelpers.fillHatchRect(CGRect(origin: .zero, size: size), in: &context,
                                                       stroke: theme.color(.line), background: .clear, lineWidth: 1)
            }
            .overlay {
                ViewThatFits(in: .horizontal) {
                    GooseText(reason.text, role: .axis).fixedSize()
                    Color.clear
                }
            }
            .frame(width: right - left, height: area.size.height)
            .offset(x: left)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(reason.text)
        }
    }
}

// MARK: - The finger

// Which readings can be reached, on a plot whose readings are read one by one, such as beats:
//
// - A finger reads the nearest one within its reach, and never one on the other side of a gap. In a gap, and further from every
//   reading than the reach, there is nothing to read.
// - Where one point of the screen holds more than one, a slow finger goes from each to the next, one for every point it moves. The
//   next one has to stand within a point too, with no gap before it. Otherwise the run is over, and the finger goes to where it is,
//   as a quick one does.
// - A screen reader goes from each to the next, also over a gap, and also where two share one moment. Its first step reads the
//   one nearest to now.
//
// `GoosePlotStops` owns which one comes next, and `GoosePlotTouch` what is slow.

/// The readings of a plot that are read one by one. All moments are in whole thousandths of a second.
struct GoosePlotStops {
    /// The moment of each, in order. Two can be the same.
    let moments: [Int64]
    /// How near a finger has to be.
    let reach: Int64
    /// Where nothing was measured. A gap holds its first moment and not its last.
    let gaps: [Range<Int64>]
    /// What stands at one, by its place in `moments`.
    let read: (Int) -> GoosePlotReading?

    /// The one a finger at `moment` reads.
    func near(_ moment: Int64) -> Int? {
        guard !gaps.contains(where: { $0.contains(moment) }) else { return nil }
        let next = moments.partitionIndex { $0 >= moment }
        return [next - 1, next].filter { moments.indices.contains($0) && abs(moments[$0] - moment) <= reach && isOpen(moments[$0], moment) }
            .min { abs(moments[$0] - moment) < abs(moments[$1] - moment) }
    }

    /// Neither moment lies in a gap, and no gap lies between the two.
    fileprivate func isOpen(_ one: Int64, _ other: Int64) -> Bool {
        !gaps.contains {
            $0.contains(one) || $0.contains(other) || ($0.lowerBound < max(one, other) && $0.upperBound > min(one, other))
        }
    }

    /// The next one for a slow finger, or the one before, or `index` itself where `direction` is 0. Nothing where a point of the
    /// screen, `point` long, holds no more than one, or where the run ends.
    func slowStep(from index: Int, by direction: Int, point: Int64) -> Int? {
        func isBeside(_ other: Int) -> Bool {
            moments.indices.contains(other) && abs(moments[other] - moments[index]) <= point && isOpen(moments[other], moments[index])
        }
        if direction != 0 { return isBeside(index + direction) ? index + direction : nil }
        return isBeside(index - 1) || isBeside(index + 1) ? index : nil
    }

    /// `direction` readings on from `index`. It stays at the first and at the last.
    func step(from index: Int, by direction: Int) -> Int { min(max(index + direction, 0), moments.count - 1) }

    /// The next one after a moment at which nothing is read, or the one before it.
    func step(from moment: Int64, by direction: Int) -> Int {
        let next = moments.partitionIndex { $0 > moment }
        return step(from: direction > 0 ? next : next - 1, by: 0)
    }

    /// The one nearest to `moment`, however far.
    func nearest(to moment: Int64) -> Int {
        let next = moments.partitionIndex { $0 >= moment }, before = step(from: next, by: -1), after = step(from: next, by: 0)
        return abs(moments[before] - moment) <= abs(moments[after] - moment) ? before : after
    }
}

/// Tells a slow finger from a quick one, in points and seconds.
struct GoosePlotTouch {
    /// Points a second.
    static let slowest = 24.0
    /// How long a finger is watched before it is called slow again. A quick one is known at once.
    private static let watch = 0.1

    private var x: Double
    private var since: (x: Double, time: Double)
    private var isSlow = true
    /// Points that were moved and have not been a step yet.
    private var rest = 0.0

    init(x: Double, time: Double) {
        self.x = x
        since = (x, time)
    }

    /// One step on or back for a slow finger, or 0 when it has not moved a whole point yet. Never more than one, so that no reading
    /// is passed unseen: what is left comes with the next move. Nothing for a quick finger.
    mutating func step(to x: Double, time: Double) -> Int? {
        let passed = time - since.time
        if abs(x - since.x) > Self.slowest * max(passed, Self.watch) {
            isSlow = false
            since = (x, time)
        } else if passed >= Self.watch {
            isSlow = true
            since = (x, time)
        }
        rest = isSlow ? rest + x - self.x : 0
        self.x = x
        guard isSlow else { return nil }
        guard abs(rest) >= 1 else { return 0 }
        let step = rest > 0 ? 1 : -1
        rest -= Double(step)
        return step
    }
}

/// What a finger reads on one plot: one of the readings that are read one by one, a place on its axis, or nothing.
enum GoosePlotChoice: Hashable, Sendable {
    case stop(Int)
    case at(GoosePlotPosition)
    case nothing
}

/// How a finger reads one plot, or a stack: what stands there, and what is said of it. The readout and the screen reader both ask
/// it, so they cannot differ.
struct GoosePlotCursor {
    let span: GoosePlotSpan
    let read: ((GoosePlotPosition) -> GoosePlotReading?)?
    let part: GoosePlotPart
    /// Decides whether a date needs its year. See `GooseChartAxis.label`.
    var today: PkLocalDate?
    var stops: GoosePlotStops?

    /// What the plot has at a spot, whichever plot of the stack the finger is on.
    func choice(at spot: GoosePlotSpot) -> GoosePlotChoice {
        guard let stops else { return span.position(of: spot).map { .at($0) } ?? .nothing }
        return span.moment(of: spot).flatMap { stops.near($0) }.map { .stop($0) } ?? .nothing
    }

    /// The spot a finger at `place` reads: that of a reading, or the place itself.
    func spot(at place: Double) -> GoosePlotSpot? {
        guard stops != nil, let exact = span.spot(at: place, isExact: true) else { return span.spot(at: place) }
        return self.spot(of: choice(at: exact)) ?? exact
    }

    /// Where a slow finger goes from `choice` on a plot `width` points wide. Nothing where it goes to where it is.
    func slowStep(from choice: GoosePlotChoice?, by direction: Int, width: Double) -> GoosePlotChoice? {
        guard let stops, case .stop(let index)? = choice, stops.moments.indices.contains(index),
              let point = span.pointLength(at: stops.moments[index], width: width) else { return nil }
        return stops.slowStep(from: index, by: direction, point: point).map { .stop($0) }
    }

    func spot(of choice: GoosePlotChoice) -> GoosePlotSpot? {
        switch choice {
        case .stop(let index):
            guard let moment = stops?.moments[index], let zone = span.own.zone else { return nil }
            return .moment(moment, zone)
        case .at(let position): return span.spot(of: position)
        case .nothing: return nil
        }
    }

    func reading(_ choice: GoosePlotChoice) -> GoosePlotReading? {
        switch choice {
        case .stop(let index): stops?.read(index)
        case .at(let position): read?(position)
        case .nothing: nil
        }
    }

    func title(_ spot: GoosePlotSpot, _ reading: GoosePlotReading?) -> String {
        reading?.title ?? span.position(of: spot).map { span.own.label($0, today: today) } ?? GooseFormatter.noValue
    }

    /// A plot without a value says so. A stack only when it was asked for one and has nothing there. A title alone from it means
    /// that the values are its plots'.
    func saysNoReading(_ reading: GoosePlotReading?) -> Bool { part == .stack ? read != nil && reading == nil : true }

    /// One step of a screen reader, from what is read now, or from `now` or the right edge when nothing is.
    func step(from spot: GoosePlotSpot?, _ choice: GoosePlotChoice?, now: GoosePlotPosition?, by direction: Int) -> GoosePlotChoice {
        let start = now ?? span.own.lastPosition
        guard let stops, !stops.moments.isEmpty else {
            return .at(span.own.step(from: spot.flatMap { span.position(of: $0) } ?? start, by: direction))
        }
        if case .stop(let index)? = choice { return .stop(stops.step(from: index, by: direction)) }
        if let moment = spot.flatMap({ span.moment(of: $0) }) { return .stop(stops.step(from: moment, by: direction)) }
        return .stop(stops.nearest(to: self.span.spot(of: start).flatMap { span.moment(of: $0) } ?? 0))
    }
}

/// What a finger reads. Only what follows the finger looks at it, so the curves are not drawn again.
///
/// It holds a spot and not a place of the width: each plot of a stack finds its own moment, day or night there, and the beam
/// stands at it. So when a live plot moves on under a finger, the beam and every value stay at the same moment.
@Observable
@MainActor
final class GoosePlotFinger {
    private(set) var at: GoosePlotSpot?
    /// Which reading of `plot` was chosen. Two can share one moment, so the spot does not say it.
    private var chosen: (plot: ObjectIdentifier, index: Int)?
    @ObservationIgnored private var touch: GoosePlotTouch?
    @ObservationIgnored private lazy var feedback = PlotDetentFeedback()

    /// What `cursor` reads now. `plot` says whose it is.
    func choice(for cursor: GoosePlotCursor, of plot: ObjectIdentifier) -> GoosePlotChoice? {
        guard let at else { return nil }
        // New readings can have come in under the finger, so the index counts only while it is still at the spot.
        if let chosen, chosen.plot == plot, let moments = cursor.stops?.moments, moments.indices.contains(chosen.index),
           cursor.spot(of: .stop(chosen.index)) == at { return .stop(chosen.index) }
        return cursor.choice(at: at)
    }

    /// A finger at `x` on a plot `width` wide, in points.
    func move(to x: Double, width: Double, by cursor: GoosePlotCursor, of plot: ObjectIdentifier,
              time: Double = ProcessInfo.processInfo.systemUptime) {
        guard width > 0 else { return }
        let step = touch?.step(to: x, time: time)
        if touch == nil { touch = GoosePlotTouch(x: x, time: time) }
        if let step,
           let next = cursor.slowStep(from: choice(for: cursor, of: plot), by: step, width: width),
           case .stop(let nextIndex) = next,
           let stops = cursor.stops,
           stops.moments.indices.contains(nextIndex),
           let rawSpot = cursor.span.spot(at: x / width, isExact: true),
           let rawMoment = cursor.span.moment(of: rawSpot),
           stops.isOpen(stops.moments[nextIndex], rawMoment) {
            choose(next, by: cursor, of: plot)
        } else {
            chosen = nil
            rest(at: cursor.spot(at: x / width), by: cursor)
        }
    }

    /// Keeps the beam and the reading on the same stop when live readings update under a held finger.
    func sync(to cursor: GoosePlotCursor, of plot: ObjectIdentifier) {
        guard let at, let chosen, chosen.plot == plot else { return }
        if let moments = cursor.stops?.moments, moments.indices.contains(chosen.index),
           cursor.spot(of: .stop(chosen.index)) == at { return }
        let fallback = cursor.choice(at: at)
        if case .stop = fallback {
            choose(fallback, by: cursor, of: plot)
        } else {
            self.chosen = nil
        }
    }

    func choose(_ choice: GoosePlotChoice, by cursor: GoosePlotCursor, of plot: ObjectIdentifier) {
        if case .stop(let index) = choice { chosen = (plot, index) } else { chosen = nil }
        rest(at: cursor.spot(of: choice), by: cursor)
    }

    private func rest(at spot: GoosePlotSpot?, by cursor: GoosePlotCursor) {
        if spot != at { at = spot }
        feedback.detent(spot.flatMap { cursor.span.position(of: $0) }.map { cursor.span.own.detent($0) })
    }

    func lift() {
        at = nil
        chosen = nil
        touch = nil
        feedback.reset()
    }
}

/// Whose reading it is.
enum GoosePlotPart { case plot, inStack, stack }

/// What a plot inside a `GooseStack` shares with the others: the finger and the axis. The stack draws the beams and the times.
struct GooseStackPlace: Sendable {
    let finger: GoosePlotFinger
    let reads: Bool
    /// Every plot in the stack stands on it.
    let axis: GooseChartAxis
}

private struct GooseStackPlaceKey: EnvironmentKey {
    static let defaultValue: GooseStackPlace? = nil
}

private struct GooseGuidesAtLeftKey: EnvironmentKey {
    static let defaultValue = false
}

private struct GoosePlotGroundKey: EnvironmentKey {
    static let defaultValue = GooseColorRole.page
}

private struct GoosePlotIsReadingKey: EnvironmentKey {
    static let defaultValue = false
}

extension EnvironmentValues {
    /// Set by `GooseStack` for the plots in it.
    var gooseStackPlace: GooseStackPlace? {
        get { self[GooseStackPlaceKey.self] }
        set { self[GooseStackPlaceKey.self] = newValue }
    }

    /// The values of the grid stand at the left. For a line that only climbs through the day: strain, eaten, burned.
    var gooseGuidesAtLeft: Bool {
        get { self[GooseGuidesAtLeftKey.self] }
        set { self[GooseGuidesAtLeftKey.self] = newValue }
    }

    /// The surface a plot stands on: the page, or a sheet.
    var goosePlotGround: GooseColorRole {
        get { self[GoosePlotGroundKey.self] }
        set { self[GoosePlotGroundKey.self] = newValue }
    }

    /// True while a finger readout stands over the plot.
    var goosePlotIsReading: Bool {
        get { self[GoosePlotIsReadingKey.self] }
        set { self[GoosePlotIsReadingKey.self] = newValue }
    }
}

// MARK: - The frame

private enum GooseFrameSize {
    /// The top line, or the times, with the gap beside it: 16 and 4.
    static let line: CGFloat = 20
    static let gap: CGFloat = 4
    /// Room for the glow of the highest point, where no line has a label.
    static let glowRoom: CGFloat = 6
    /// Between two names in the top line.
    static let between: CGFloat = 8
    /// Between two times or dates.
    static let betweenTicks: CGFloat = 16
    static let margin = CGFloat(GooseSpacing.pageMargin)
}

/// The frame round a plot. It runs edge to edge and its labels keep the 20 margin.
///
/// - `height`: the plot with its top line and its times, at the default text size. Larger text adds to it.
/// - `guides`: the base line and at most two others, or three when the lowest of them is not at 0. The base line is always
///   drawn, with or without a label.
/// - `ticks`: at most five, and seven on an axis of nights. One that comes nearer than 16 to another is left out, never one of the
///   two ends.
/// - `beams`: drawn behind the plot. One outside the axis is left out.
/// - `read`: what a finger moved sideways reads. Nothing at that place: "No reading". Without `read` no finger is followed.
/// - `emptyReason`: stands in the middle in place of the plot and the beams.
/// - `loadingText`: stands in the middle while it loads, in place of the bar: "Loading Mon 21 Dec". Only for the first plot of a
///   page about a day.
/// - `spoken`: what a screen reader calls the plot, where the `unit` does not say it.
/// - `stops`: the readings a finger goes to one by one. Away from them it reads `read`.
/// - `plot`: draws in the area it is given. It is not drawn again while a finger moves.
///
/// An empty `unit` with no named beam has no top line. In a `GooseStack` the beams, their names and the times are the
/// stack's, and the frame leaves them out.
struct GooseChartFrame<Plot: View>: View {
    private let unit: String
    private let height: CGFloat
    private let axis: GooseChartAxis
    private let guides: [GooseGuide]
    private let ticks: [GooseTick]
    private let beams: [GooseBeam]
    private let read: ((GoosePlotPosition) -> GoosePlotReading?)?
    private let emptyReason: GooseMissing?
    private let loading: Bool
    private let loadingText: String?
    private let spoken: String?
    private let stops: GoosePlotStops?
    private let plot: (GoosePlotArea) -> Plot

    @Environment(\.gooseStackPlace) private var stack
    @State private var ownFinger = GoosePlotFinger()
    /// One line of Axis at the user's text size: the room for the label above the highest line.
    @ScaledMetric(relativeTo: .caption) private var labelRoom: CGFloat = 16

    init(unit: String, height: CGFloat, axis: GooseChartAxis, guides: [GooseGuide] = [], ticks: [GooseTick] = [],
         beams: [GooseBeam] = [], read: ((GoosePlotPosition) -> GoosePlotReading?)? = nil, emptyReason: GooseMissing? = nil,
         loading: Bool = false, loadingText: String? = nil, spoken: String? = nil, stops: GoosePlotStops? = nil,
         @ViewBuilder plot: @escaping (GoosePlotArea) -> Plot) {
        self.unit = unit
        self.height = height
        self.axis = axis
        self.guides = guides
        let most = if case .nights = axis { GooseChartAxis.mostNights } else { GooseChartAxis.mostTicks }
        self.ticks = Array(ticks.filter { axis.fraction($0.at) != nil }.prefix(most))
        self.beams = beams
        self.read = read
        self.emptyReason = emptyReason
        self.loading = loading
        self.loadingText = loadingText
        self.spoken = spoken
        self.stops = stops
        self.plot = plot
    }

    var body: some View {
        let isEmpty = emptyReason != nil || loading
        let ownBeams = stack != nil || isEmpty ? [] : axis.shown(beams)
        let ownTicks = stack == nil ? ticks : []
        let reading = isEmpty ? nil : read
        let cursor = GoosePlotCursor(span: GoosePlotSpan(own: axis, stack: stack?.axis), read: reading,
                                     part: stack == nil ? .plot : .inStack, stops: isEmpty ? nil : stops)
        let me = ObjectIdentifier(ownFinger)
        let finger = reading != nil || stack?.reads == true ? stack?.finger ?? ownFinger : nil
        let hasTop = !unit.isEmpty || ownBeams.contains { $0.name != nil }
        VStack(alignment: .leading, spacing: GooseFrameSize.gap) {
            if hasTop {
                GoosePlotTopLine(unit: unit, axis: axis, beams: ownBeams, finger: reading == nil ? nil : finger)
            }
            stage(isEmpty: isEmpty, beams: ownBeams, finger: finger, cursor: cursor, me: me, readsHere: reading != nil)
                .frame(height: max(1, height - (hasTop ? GooseFrameSize.line : 0)
                                   - (ownTicks.isEmpty ? 0 : GooseFrameSize.line)))
                .overlay {
                    if reading != nil, let finger {
                        GoosePlotReader(name: spoken ?? unit, beams: ownBeams, cursor: cursor, finger: finger, plot: me)
                    }
                }
            if !ownTicks.isEmpty { GoosePlotTicks(axis: axis, ticks: ownTicks) }
        }
        .overlay(alignment: .topLeading) {
            if reading != nil, let finger { GoosePlotReadout(cursor: cursor, finger: finger, plot: me) }
        }
        // Axis text inside plots scales up to ~2.0x (accessibility1), matching Android's 2.0 max fontScale so ticks and guide numbers fit identically.
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .onChange(of: stops?.moments) { _, _ in
            finger?.sync(to: cursor, of: me)
        }
        .accessibilityElement(children: .contain)
    }

    private func stage(isEmpty: Bool, beams: [GooseBeam], finger: GoosePlotFinger?, cursor: GoosePlotCursor,
                       me: ObjectIdentifier, readsHere: Bool) -> some View {
        GeometryReader { proxy in
            let size = proxy.size
            let area = GoosePlotArea(size: size, axis: axis, stack: stack?.axis,
                                     headroom: guides.isEmpty ? GooseFrameSize.glowRoom : labelRoom)
            let beamSpot = finger.flatMap { f in
                f.choice(for: cursor, of: me).flatMap { cursor.spot(of: $0) } ?? f.at
            }
            ZStack(alignment: .topLeading) {
                if stack == nil, !isEmpty { GooseBeams(axis: axis, beams: beams, finger: finger, spot: beamSpot) }
                GoosePlotGrid(area: area, guides: guides)
                // The lines stand under the data, the numbers over it.
                if isEmpty {
                    middle.frame(width: size.width, height: size.height)
                } else {
                    plot(area)
                        .environment(\.goosePlotIsReading, readsHere && finger?.at != nil)
                        .frame(width: size.width, height: size.height, alignment: .topLeading)
                        // In a stack a plot draws its own hours and not those around them.
                        .mask(alignment: .topLeading) {
                            Rectangle().frame(width: area.own.width, height: size.height).offset(x: area.own.minX)
                        }
                }
                GoosePlotGuideLabels(area: area, guides: guides, labelRoom: labelRoom)
            }
            .frame(width: size.width, height: size.height, alignment: .topLeading)
            .clipped()
            .contentShape(Rectangle())
            .modifier(PlotScrubModifier(kind: .cartesian, enabled: finger != nil, size: size, onScrub: { point in
                finger?.move(to: Double(point.x), width: Double(size.width), by: cursor, of: me)
            }, onEnd: { finger?.lift() }))
        }
    }

    @ViewBuilder private var middle: some View {
        if let words = emptyReason?.text ?? loadingText {
            GooseText(words, role: .body)
                .multilineTextAlignment(.center)
                .padding(.horizontal, GooseFrameSize.margin)
        } else {
            GoosePlaceholder(width: 120)
        }
    }
}

private extension [GooseGuide] {
    /// The lines over the base line: two at most, and three when none is at 0, as over the stages of a night.
    var others: [GooseGuide] { Array(filter { $0.at > 0 }.prefix(base == nil ? 3 : 2)) }
    var base: GooseGuide? { first { $0.at <= 0 } }
}

/// The base line and the other lines, under the data.
private struct GoosePlotGrid: View {
    @Environment(\.gooseTheme) private var theme

    let area: GoosePlotArea
    let guides: [GooseGuide]

    var body: some View {
        ZStack(alignment: .topLeading) {
            line(.line, area.size.height - 1)
            ForEach(Array(guides.others.enumerated()), id: \.offset) { _, guide in line(.faintLine, area.y(guide.at)) }
        }
        .frame(width: area.size.width, height: area.size.height, alignment: .topLeading)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private func line(_ colour: GooseColorRole, _ y: CGFloat) -> some View {
        Rectangle().fill(theme.color(colour)).frame(width: area.size.width, height: 1).offset(y: y)
    }
}

/// The value of each line above it, over the data, so that a curve passes behind a number and never through a digit.
private struct GoosePlotGuideLabels: View {
    @Environment(\.gooseGuidesAtLeft) private var atLeft

    let area: GoosePlotArea
    let guides: [GooseGuide]
    let labelRoom: CGFloat

    var body: some View {
        let shown = nonOverlappingGuides
        ZStack(alignment: .topLeading) {
            ForEach(Array(shown.enumerated()), id: \.offset) { _, guide in label(guide.label, max(0, guide.at)) }
        }
        .frame(width: area.size.width, height: area.size.height, alignment: .topLeading)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private var nonOverlappingGuides: [GooseGuide] {
        let candidates = (guides.others + (guides.base.map { [$0] } ?? [])).sorted { $0.at > $1.at }
        var kept: [GooseGuide] = []
        var lastY: CGFloat?
        for guide in candidates {
            let y = area.y(max(0, guide.at))
            guard y >= labelRoom - 0.5 else { continue }
            if let previous = lastY, y - previous < labelRoom { continue }
            kept.append(guide)
            lastY = y
        }
        return kept
    }

    private func label(_ text: String, _ share: Double) -> some View {
        GooseText(text, role: .axis, lines: 1)
            .fixedSize()
            .goosePlotRim()
            .padding(.horizontal, GooseFrameSize.margin)
            .frame(width: area.size.width, height: area.y(share), alignment: atLeft ? .bottomLeading : .bottomTrailing)
    }
}

extension View {
    /// A soft rim about 3 wide in the colour of the ground, for a number that stands over a plot. A rim and not a box: a box
    /// would cut a hole in the colour under a curve.
    func goosePlotRim() -> some View { modifier(GoosePlotRim()) }
}

private struct GoosePlotRim: ViewModifier {
    @Environment(\.gooseTheme) private var theme
    @Environment(\.goosePlotGround) private var ground

    func body(content: Content) -> some View {
        let colour = theme.color(ground)
        // A feathered ground halo knocks out bright curves inside and between digits without cutting a sharp box in curve fills.
        content
            .shadow(color: colour, radius: 1.5)
            .shadow(color: colour, radius: 1.5)
            .background {
                Capsule()
                    .fill(colour)
                    .padding(.horizontal, -3)
                    .padding(.vertical, 2)
                    .blur(radius: 2.5)
            }
    }
}

/// The unit at the left and the names of the beams at their beams. While a finger reads, the reading stands here instead.
struct GoosePlotTopLine: View {
    let unit: String
    let axis: GooseChartAxis
    let beams: [GooseBeam]
    /// Nothing when this line is not replaced.
    let finger: GoosePlotFinger?

    var body: some View {
        let named = beams.filter { $0.name != nil }
        GooseTopLineLayout(centres: named.map { axis.fraction($0) ?? 0 }) {
            GooseText(GooseReadout(parts: [GooseReadoutPart(number: unit)]), role: .axis)
            ForEach(Array(named.enumerated()), id: \.offset) { _, beam in
                GooseText(beam.name ?? "", role: .axis, color: beam.kind == .bed ? .bedWord : .textPrimary)
            }
        }
        .opacity(finger?.at == nil ? 1 : 0)
        .allowsHitTesting(false)
        .accessibilityHidden(finger != nil) // `GoosePlotReader` says the same words with the reading.
    }
}

/// The times or dates, each centred under its place. The night of the dose is in Primary.
struct GoosePlotTicks: View {
    let axis: GooseChartAxis
    let ticks: [GooseTick]

    var body: some View {
        GooseTickLayout(centres: ticks.map { axis.fraction($0.at) ?? 0 }) {
            ForEach(Array(ticks.enumerated()), id: \.offset) { _, tick in
                GooseText(tick.label, role: .axis, color: tick.at == .night(0) ? .textPrimary : nil, lines: 1).fixedSize()
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

/// What the finger reads, in place of the top line. More than one row goes down over the plot and moves nothing. A plot in a
/// stack leaves the place to the stack, and the stack leaves to its plots what they read, so that neither says it twice.
struct GoosePlotReadout: View {
    @Environment(\.gooseTheme) private var theme
    @Environment(\.goosePlotGround) private var ground

    let cursor: GoosePlotCursor
    let finger: GoosePlotFinger
    /// Whose readout it is.
    let plot: ObjectIdentifier

    var body: some View {
        if let at = finger.at, let choice = finger.choice(for: cursor, of: plot) {
            let reading = cursor.reading(choice)
            GooseFlowLayout(spacing: GooseSpacing.s12, lineSpacing: 0) {
                if cursor.part != .inStack { GooseText(cursor.title(at, reading), role: .axis, color: .textPrimary) }
                if let reading, !reading.values.isEmpty {
                    ForEach(Array(reading.values.enumerated()), id: \.offset) { _, value in
                        HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s4) {
                            if !value.name.isEmpty { GooseText(value.name, role: .axis, color: .textSecondary) }
                            GoosePlotShown(shown: value.shown)
                        }
                    }
                } else if cursor.saysNoReading(reading) {
                    GooseText(GoosePlotReader.noReading, role: .axis, color: .textSecondary)
                }
            }
            .background(theme.color(ground))
            .padding(.horizontal, GooseFrameSize.margin)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
        }
    }
}

/// A value in the reading, whole: its number, its unit and its `est.`
private struct GoosePlotShown: View {
    let shown: GooseShown

    var body: some View {
        switch shown.withReason() {
        case .value(let readout): GooseText(readout, role: .axis, color: .textPrimary)
        case .missing(let reason): GooseText("\(GooseFormatter.noValue) \(reason.text)", role: .axis, color: .textSecondary)
        case .loading: GoosePlaceholder(width: 40)
        }
    }
}

/// The plot for a screen reader: its name or its unit, the reading, and steps along the axis.
struct GoosePlotReader: View {
    static let noReading = "No reading"

    let name: String
    let beams: [GooseBeam]
    let cursor: GoosePlotCursor
    let finger: GoosePlotFinger
    /// Whose reader it is.
    let plot: ObjectIdentifier

    var body: some View {
        Color.clear
            .allowsHitTesting(false)
            .accessibilityElement()
            .accessibilityLabel(Text(verbatim: label))
            .accessibilityValue(Text(verbatim: value))
            .accessibilityAdjustableAction { direction in
                switch direction {
                case .increment: step(1)
                case .decrement: step(-1)
                @unknown default: break
                }
            }
    }

    private var label: String {
        ([GooseReadout(parts: [GooseReadoutPart(number: name)]).spoken] + beams.compactMap(\.name))
            .filter { !$0.isEmpty }.joined(separator: ", ")
    }

    private var value: String {
        guard let at = finger.at, let choice = finger.choice(for: cursor, of: plot) else { return "" }
        let reading = cursor.reading(choice)
        var words = [cursor.title(at, reading)]
        if let reading, !reading.values.isEmpty {
            words += reading.values.map { value in
                [value.name, value.shown.aloud()].filter { !$0.isEmpty }.joined(separator: " ")
            }
        } else if cursor.saysNoReading(reading) {
            words.append(Self.noReading)
        }
        return words.joined(separator: ", ")
    }

    private func step(_ direction: Int) {
        let next = cursor.step(from: finger.at, finger.choice(for: cursor, of: plot), now: beams.first { $0.kind == .now }?.at,
                               by: direction)
        finger.choose(next, by: cursor, of: plot)
    }
}

// MARK: - Where the labels stand

/// Where the labels of a plot stand. None covers another, and none is left out above the plot.
enum GoosePlotLabels {
    /// The left edge and the row of each name, and how many rows there are. The unit is at the left, on the first row, and has
    /// it to itself when a name stands there. A name is centred on its beam and pushed aside by the next one. One that has no
    /// room goes to the next row: a line down the plot without its name says nothing.
    static func topLine(width: CGFloat, unit: CGFloat, centres: [CGFloat], widths: [CGFloat])
        -> (names: [(left: CGFloat, row: Int)], rows: Int) {
        let margin = GooseFrameSize.margin, between = GooseFrameSize.between
        var names: [(left: CGFloat, row: Int)] = widths.map { _ in (margin, 0) }
        var waiting = Array(widths.indices), row = 0
        while !waiting.isEmpty {
            let lefts = GooseCartesianPlotRenderers.railPillLefts(centers: waiting.map { centres[$0] - margin },
                                                                  widths: waiting.map { widths[$0] },
                                                                  width: max(0, width - 2 * margin), gap: between)
            for (name, left) in zip(waiting, lefts) { names[name] = ((left ?? 0) + margin, row) }
            let left = zip(waiting, lefts).compactMap { name, place in place == nil ? name : nil }
            guard left.count < waiting.count else { break }
            waiting = left
            row += 1
        }
        let first = names.filter { $0.row == 0 }.map { $0.left }.min()
        if unit > 0, let first, margin + unit + between > first { names = names.map { ($0.left, $0.row + 1) } }
        return (names, (names.map { $0.row }.max() ?? 0) + 1)
    }

    /// The left edge of each time. It is centred under its place. One nearer than 16 to the one before it or to the last is left
    /// out, but never the first or the last: they say where the plot begins and ends. No plot needs a rule of its own for it.
    static func ticks(width: CGFloat, centres: [CGFloat], widths: [CGFloat]) -> [CGFloat?] {
        let margin = GooseFrameSize.margin, apart = GooseFrameSize.betweenTicks
        let lefts = zip(centres, widths).map { centre, label in max(margin, min(centre - label / 2, width - margin - label)) }
        var edge = -CGFloat.infinity
        return lefts.indices.map { index in
            let left = lefts[index], isEnd = index == 0 || index == lefts.count - 1
            guard isEnd || (left >= edge + apart && left + widths[index] + apart <= lefts[lefts.count - 1]) else { return nil }
            edge = left + widths[index]
            return left
        }
    }
}

/// A label with no room is placed out of sight.
private let outOfSight: CGFloat = -10_000

private struct GooseTopLineLayout: Layout {
    /// Each name's beam, from 0 to 1. The first subview is the unit.
    let centres: [Double]

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.replacingUnspecifiedDimensions().width
        return CGSize(width: width, height: placed(width, subviews).heights.reduce(0, +))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let placed = placed(bounds.width, subviews), size = room(bounds.width)
        subviews.first?.place(at: CGPoint(x: bounds.minX + GooseFrameSize.margin, y: bounds.minY), proposal: size)
        for (name, place) in zip(subviews.dropFirst(), placed.names) {
            let y = bounds.minY + placed.heights.prefix(place.row).reduce(0, +)
            name.place(at: CGPoint(x: bounds.minX + place.left, y: y), proposal: size)
        }
    }

    /// In very large text one name can be wider than the plot. It goes on under itself.
    private func room(_ width: CGFloat) -> ProposedViewSize {
        ProposedViewSize(width: max(0, width - 2 * GooseFrameSize.margin), height: nil)
    }

    private func placed(_ width: CGFloat, _ subviews: Subviews) -> (names: [(left: CGFloat, row: Int)], heights: [CGFloat]) {
        let sizes = subviews.map { $0.sizeThatFits(room(width)) }
        let placed = GoosePlotLabels.topLine(width: width, unit: sizes.first?.width ?? 0, centres: centres.map { CGFloat($0) * width },
                                             widths: sizes.dropFirst().map(\.width))
        // The reading stands here too, so the line keeps its height when it has no words of its own.
        var heights = [CGFloat](repeating: GooseFrameSize.line - GooseFrameSize.gap, count: placed.rows)
        for (size, row) in zip(sizes, [0] + placed.names.map { $0.row }) { heights[row] = max(heights[row], size.height) }
        return (placed.names, heights)
    }
}

private struct GooseTickLayout: Layout {
    let centres: [Double]

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        CGSize(width: proposal.replacingUnspecifiedDimensions().width,
               height: subviews.map { $0.sizeThatFits(.unspecified).height }.max() ?? 0)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let lefts = GoosePlotLabels.ticks(width: bounds.width, centres: centres.map { CGFloat($0) * bounds.width },
                                          widths: subviews.map { $0.sizeThatFits(.unspecified).width })
        for (tick, left) in zip(subviews, lefts) {
            tick.place(at: CGPoint(x: bounds.minX + (left ?? outOfSight), y: bounds.minY), proposal: .unspecified)
        }
    }
}
