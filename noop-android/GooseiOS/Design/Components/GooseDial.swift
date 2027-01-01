import GooseAppState
import GooseBiohack
import Observation
import SwiftUI

// The day as a clock of 24 hours, noon at the top. The twin of `GooseDial.kt`: same names, same parameters, same sizes.

/// Last night's sleep, from one moment to a later one, in seconds since 1970.
///
/// `zone` and `place` are the clock and the place it was slept on: "Sydney". Leave out what is not known. They change only the
/// words in the key. The arc stands on the dial's own clock, like everything else on it.
struct GooseDialSpan: Hashable, Sendable {
    let start: Int64
    let end: Int64
    var zone: PkZone?
    var place: String?
}

/// The compound on the inner ring: the one the user chose, or the one with the largest share of its limit at bed.
struct GooseDialCompound: Hashable, Sendable {
    let mark: GooseMark
    let name: String
    /// When the dose was taken.
    let from: Int64
    /// When it falls below its limit. With no limit, when it falls to 1% of its last dose, or the end of the day.
    let until: Int64
    /// The part after this is dim. It counts on today only: nothing is dimmed on a past day.
    let estimatedFrom: Int64?
}

/// A dose that was taken. One that is snoozed or still due is not on the ring, so the caller leaves it out.
struct GooseDialDose: Hashable, Sendable {
    let at: Int64
    let mark: GooseMark
    let spoken: String
}

/// What stands under the Recovery figure. A band has its words and the colour of its dot from one place, so they cannot
/// disagree. Anything else, such as "Recovery" or "Loading Mon 21 Dec", has no dot.
enum GooseDialBand: Hashable, Sendable {
    case high, middle, low
    case words(String)

    var text: String {
        switch self {
        case .high: "High recovery"
        case .middle: "Middle recovery"
        case .low: "Low recovery"
        case .words(let words): words
        }
    }

    var tone: GooseTone {
        switch self {
        case .high: .good
        case .middle: .middle
        case .low: .low
        case .words: .none
        }
    }

    /// A band is a score's. Without one, only words of their own can stand there.
    func under(_ shown: GooseShown) -> GooseDialBand? {
        if case .value = shown { return self }
        return tone == .none ? self : nil
    }
}

/// Where a moment stands on the dial, and which moment stands at an angle. Degrees clockwise from the top.
/// The same arithmetic as `GooseDialClock` in `GooseDial.kt`.
enum GooseDialClock {
    private static let day: Int64 = 86_400

    /// `(minutes after midnight − 720) / 1440 × 360`, from 0 up to 360.
    static func angle(minutes: Double) -> Double {
        let turn = ((minutes - 720) / 1_440 * 360).truncatingRemainder(dividingBy: 360)
        return turn < 0 ? turn + 360 : turn
    }

    /// The angle of the time the local clock shows at `moment`. When the clocks go back, two moments share an angle.
    static func angle(_ moment: Int64, zone: PkZone) -> Double {
        angle(minutes: Double(floorMod(zone.localSeconds(atEpoch: moment), day)) / 60)
    }

    /// The places on the dial from `start` to `end`, in degrees: where each arc starts and how far it goes, a full turn at
    /// most. By the local clock, so an arc ends at the angle of `end`.
    ///
    /// Where the clocks go back, the time before and after stands on the hour it was, so 01:45 to 01:15 is 01:45 to 02:00 and
    /// 01:00 to 01:15. Where they meet they are one arc. No arc for no time.
    static func arcs(from start: Int64, to end: Int64, zone: PkZone) -> [(start: Double, sweep: Double)] {
        pieces(from: start, to: end, zone: zone).map { piece in
            (angle(minutes: Double(floorMod(piece.from, day)) / 60),
             min(max(Double(piece.to - piece.from) / Double(day) * 360, 0), 360))
        }
    }

    /// The same in words, for a screen reader: `18:00 to 01:05`, or `01:45 to 02:00 and 01:00 to 01:15` where two arcs stand.
    static func words(from start: Int64, to end: Int64, zone: PkZone) -> String {
        let arcs = pieces(from: start, to: end, zone: zone)
        guard arcs.count > 1 else { return GooseFormatter.timeRange(start: start, end: end, zone: zone) }
        return arcs.map { "\(clock($0.from)) to \(clock($0.to))" }.joined(separator: " and ")
    }

    private static func clock(_ local: Int64) -> String {
        GooseFormatter.time(minutesAfterMidnight: Int(floorMod(local, day) / 60))
    }

    /// What lies between two moments, in seconds of the local clock.
    private static func pieces(from start: Int64, to end: Int64, zone: PkZone) -> [(from: Int64, to: Int64)] {
        guard end > start else { return [] }
        let from = zone.localSeconds(atEpoch: start), to = zone.localSeconds(atEpoch: end)
        let offset = zone.offsetSec(atEpoch: start)
        guard zone.offsetSec(atEpoch: end) < offset else { return [(from, to)] }
        // The first second on the new clock.
        var before = start, turn = end
        while turn - before > 1 {
            let middle = before + (turn - before) / 2
            if zone.offsetSec(atEpoch: middle) == offset { before = middle } else { turn = middle }
        }
        let left = turn + Int64(offset), again = zone.localSeconds(atEpoch: turn)
        if from > again, to < from { return [(from, left), (again, to)] }
        return [(min(from, again), max(left, to))]
    }

    /// 04:00 on the next date: 23, 24 or 25 hours after `dayStart`.
    static func dayEnd(dayStart: Int64, zone: PkZone) -> Int64 {
        zone.epochSec(ofLocalSeconds: zone.localSeconds(atEpoch: dayStart) + day)
    }

    /// The minute at `angle` in the day that starts at `dayStart`. A time the clocks skip gives the time they jumped to. One
    /// that comes twice gives the pass that lies in `drawn`, so that what is read belongs to the arc under the finger, and the
    /// first when both or neither do.
    static func moment(at angle: Double, dayStart: Int64, zone: PkZone, drawn: (from: Int64, until: Int64)? = nil) -> Int64 {
        let first = firstMoment(at: angle, dayStart: dayStart, zone: zone)
        guard let drawn, !(drawn.from...drawn.until).contains(first) else { return first }
        let second = first + Int64(zone.offsetSec(atEpoch: first) - zone.offsetSec(atEpoch: first + day))
        let isPass = second > first && zone.localSeconds(atEpoch: second) == zone.localSeconds(atEpoch: first)
        return isPass && (drawn.from...drawn.until).contains(second) ? second : first
    }

    private static func firstMoment(at angle: Double, dayStart: Int64, zone: PkZone) -> Int64 {
        let start = zone.localSeconds(atEpoch: dayStart)
        let minutes = Int64((angle / 360 * 1_440).rounded()) + 720
        let local = start - floorMod(start, day) + (minutes % 1_440) * 60
        return zone.epochSec(ofLocalSeconds: local < start ? local + day : local)
    }

    /// The angle of each dose's mark, in the order given. Marks that would touch are set side by side, `pitch` degrees
    /// apart, around the times they stand for.
    static func markAngles(_ doses: [Int64], dayStart: Int64, zone: PkZone, pitch: Double) -> [Double] {
        let first = angle(dayStart, zone: zone)
        let turned = doses.map { at -> Double in
            let turn = angle(at, zone: zone) - first
            return turn < 0 ? turn + 360 : turn
        }
        let order = doses.indices.sorted { (turned[$0], $0) < (turned[$1], $1) }
        var groups: [(centre: Double, members: [Int])] = []
        for index in order {
            var group = (centre: turned[index], members: [index])
            while let last = groups.last,
                  group.centre - last.centre < Double(last.members.count + group.members.count) / 2 * pitch {
                let count = Double(last.members.count + group.members.count)
                group = ((last.centre * Double(last.members.count) + group.centre * Double(group.members.count)) / count,
                         last.members + group.members)
                groups.removeLast()
            }
            groups.append(group)
        }
        var out = turned
        for group in groups {
            for (place, index) in group.members.enumerated() {
                let at = first + group.centre + (Double(place) - Double(group.members.count - 1) / 2) * pitch
                out[index] = (at + 360).truncatingRemainder(dividingBy: 360)
            }
        }
        return out
    }

    private static func floorMod(_ a: Int64, _ n: Int64) -> Int64 { ((a % n) + n) % n }
}

/// The dial's sizes, in points. The same numbers as `GooseDialSize` in `GooseDial.kt`.
enum GooseDialSize {
    /// The face is as wide as the page allows, up to this.
    static let widest: CGFloat = 320
    /// From the edge of the face to the middle of the outer ring, and from one ring to the next.
    static let ringInset: CGFloat = 24
    static let ringStep: CGFloat = 14
    static let outerWidth: CGFloat = 7
    static let innerWidth: CGFloat = 5
    /// From the edge of the face to the middle of an hour's numerals.
    static let numeralInset: CGFloat = 8
    /// A beam crosses both rings and stands out this much at each end.
    static let beamOver: CGFloat = 4
    /// The core of the white beam, and of the one for bed.
    static let beamWidth: CGFloat = 3
    static let bedWidth: CGFloat = 2.5
    /// The black on each side of a beam's core. A wider one turns the beam black.
    static let beamRim: CGFloat = 1
    static let beamHalo: CGFloat = 22
    static let mark: CGFloat = 8
    /// The black rim that parts a mark from the ring under it.
    static let rim: CGFloat = 2
    /// The square the goose view stands in. It holds Android's twin at its own size, which it must not scale. The goose
    /// stands between `gooseTop` and `waterFoot` of it.
    static let pond: CGFloat = 196
    static let gooseTop: CGFloat = 68
    static let waterFoot: CGFloat = 159
    /// The figure at 40, grown to its most, 1.2 times.
    static let figure: CGFloat = 48
    /// Room over the standing goose for a honk and a hat.
    static let headroom: CGFloat = 32
    /// What stands in the key's place may use the gap below it. `GooseHomePage` puts the next part 24 under the dial.
    static let roomBelow: CGFloat = 24
    /// The compound in the key takes a tap from the 12 above its line to this far below it: 44 in all.
    static let tapAbove: CGFloat = 12
    static let tapBelow: CGFloat = 14
    /// It is never less than this, both ways, when the user has smaller text.
    static let tap: CGFloat = 44
    /// A finger is read while it is at least this share of the radius from the centre.
    static let readsFrom: CGFloat = 0.5

    /// The middle of ring `index`, 0 outermost, on a face of this radius.
    static func ring(_ index: Int, radius: CGFloat) -> CGFloat { radius - ringInset - CGFloat(index) * ringStep }
    static func width(_ index: Int) -> CGFloat { index == 0 ? outerWidth : innerWidth }
    /// The radius of the open centre, inside the two rings. A whole number, so that the goose stands on whole pixels.
    static func centre(radius: CGFloat) -> CGFloat { max((ring(1, radius: radius) - innerWidth / 2).rounded(.down), 0) }

    static func point(_ centre: CGPoint, _ radius: CGFloat, _ angle: Double) -> CGPoint {
        let radians = angle * .pi / 180
        return CGPoint(x: centre.x + sin(radians) * radius, y: centre.y - cos(radians) * radius)
    }
}

/// The day as a clock of 24 hours, on Today: noon at the top, midnight at the bottom, the goose and the Pond in the middle.
///
/// - `now`: read on today only. A past day has no now beam and nothing is dimmed.
/// - `recovery`: a missing one shows the dash and its reason, and no comparison. While it loads, `band` says which day, in
///   words of its own.
/// - `band`: the core's band for that score. Without a score only `words` are drawn.
/// - `read`: what the finger reads at a moment, best first: the heart rate, then the compound on the ring. The line under the
///   dial shows them all, and keeps room for the longest reading of the day. Nothing at all reads "No reading".
/// - `chooseCompound`: opens the sheet "On the dial". Give it when two or more compounds are on board, and also with one that has
///   no limit at bed, because the ring is then empty. The compound in the key is a button, or it reads "Choose a compound".
/// - `says`: what the goose says, in the key's place while it is given. Take it away after 1.6 seconds, or 3 with a number in it.
///   A finger on the ring takes the line at once. Whoever took the tap speaks the words to a screen reader: the line is not read.
/// - `place`: where a past day ended, when `zone` is not this phone's: "Sydney". Today is always on the phone's clock.
/// - `pond`: the live goose view, unchanged. It takes its own touches: a tap honks, and a long press opens the Pond.
///
/// It fills the width it is given and brings its own key, so a page has no other key for it.
struct GooseDial<Pond: View>: View {
    @Environment(\.gooseTheme) private var theme

    private let zone: PkZone
    private let dayStart: Int64
    private let now: Int64?
    private let sleep: GooseDialSpan?
    private let bedCompound: GooseDialCompound?
    private let doses: [GooseDialDose]
    private let bed: Int64?
    private let recovery: GooseShown
    private let band: GooseDialBand?
    private let comparison: String?
    private let chooseCompound: (() -> Void)?
    private let says: String?
    /// The last word of the key on a past day that has another clock: "Sydney time".
    private let place: String?
    private let read: (Int64) -> [(name: String, shown: GooseShown)]
    private let openTimeline: () -> Void
    private let openPond: () -> Void
    private let pond: () -> Pond

    @State private var finger = GooseDialFinger()

    init(zone: PkZone, dayStart: Int64, isToday: Bool, now: Int64, sleep: GooseDialSpan? = nil,
         bedCompound: GooseDialCompound? = nil, doses: [GooseDialDose] = [], bed: Int64? = nil, recovery: GooseShown,
         band: GooseDialBand? = nil, comparison: String? = nil,
         chooseCompound: (() -> Void)? = nil, says: String? = nil, place: String? = nil,
         read: @escaping (Int64) -> [(name: String, shown: GooseShown)], openTimeline: @escaping () -> Void,
         openPond: @escaping () -> Void, @ViewBuilder pond: @escaping () -> Pond) {
        self.zone = zone
        self.dayStart = dayStart
        self.now = isToday ? now : nil
        self.sleep = sleep
        self.bedCompound = bedCompound
        self.doses = doses
        self.bed = bed
        self.recovery = recovery.withReason()
        self.band = band?.under(recovery.withReason())
        self.comparison = comparison
        self.chooseCompound = chooseCompound
        self.says = says
        self.place = isToday ? nil : Self.placeWords(place)
        self.read = read
        self.openTimeline = openTimeline
        self.openPond = openPond
        self.pond = pond
    }

    var body: some View {
        VStack(spacing: GooseSpacing.s12) {
            GooseDialLayout {
                GooseDialRing(finger: finger, zone: zone, dayStart: dayStart, now: now, bed: bed, arcs: arcs, drawn: bedCompound.flatMap(onDay), doses: doses,
                              spoken: spoken, read: read)
                    .dialPart(.face)
                GooseFigure(shown: recovery, size: .small)
                    .allowsHitTesting(false)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(Text(verbatim: spokenRecovery))
                    .dialPart(.figure)
                words
                    .dialPart(.words)
                // The goose keeps its place while there is none to draw: an empty view with these modifiers would be no part at all.
                GeometryReader { proxy in
                    let top = GooseDialSize.headroom - GooseDialSize.gooseTop
                    ZStack { pond() }
                        .frame(width: GooseDialSize.pond, height: GooseDialSize.pond)
                        // The goose stands at the same place under the top of the circle on every phone, so how far the middle of the
                        // dial is from it depends on the dial's size. The Pond behind it is drawn round that middle.
                        .environment(\.gooseDialMiddle, proxy.size.height / 2 - top - GooseDialSize.pond / 2)
                        .offset(y: top)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
                }
                // A burst or a tall hat stops at the inner ring.
                .clipShape(Circle())
                .dialPart(.goose)
                GooseButton(label: "Timeline", kind: .quiet, opensPage: true, press: openTimeline)
                    .dialPart(.timeline)
                GooseButton(label: "Pond", kind: .quiet, opensPage: true, press: openPond)
                    .dialPart(.pond)
            }
            GooseDialKey(finger: finger, zone: zone, dayStart: dayStart, night: sleep.map { nightWords($0, always: false) }, compound: bedCompound,
                         marks: keyMarks, now: now != nil, bed: bed != nil, place: place, says: says,
                         chooseCompound: chooseCompound, read: read)
        }
        .onChange(of: dayStart) { finger.moment = nil }
    }

    // MARK: Rings

    private var arcs: [GooseDialArc] {
        var out: [GooseDialArc] = []
        if let sleep {
            for arc in GooseDialClock.arcs(from: sleep.start, to: sleep.end, zone: zone) {
                out.append(GooseDialArc(ring: 0, start: arc.start, sweep: arc.sweep, colour: theme.color(.sleep)))
            }
        }
        if let bedCompound, let (from, until) = onDay(bedCompound) {
            let dimFrom = now == nil ? until : min(max(bedCompound.estimatedFrom ?? until, from), until)
            let colour = markColour(bedCompound.mark)
            for (start, end, dim) in [(dimFrom, until, true), (from, dimFrom, false)] {
                for arc in GooseDialClock.arcs(from: start, to: end, zone: zone) {
                    out.append(GooseDialArc(ring: 1, start: arc.start, sweep: arc.sweep, colour: colour, dim: dim))
                }
            }
        }
        return out
    }

    /// The part of its time that falls on this day: what the ring draws and what is said of it. A dose from the evening before
    /// would otherwise stand on this evening's hours. `nil` when it has none.
    private func onDay(_ compound: GooseDialCompound) -> (from: Int64, until: Int64)? {
        let from = max(compound.from, dayStart)
        let until = min(compound.until, GooseDialClock.dayEnd(dayStart: dayStart, zone: zone))
        return from < until ? (from, until) : nil
    }

    private func markColour(_ mark: GooseMark) -> Color {
        if case .place(let place) = mark, let rgba = theme.compoundRGBA(slot: place) { return Color(goose: rgba) }
        return theme.color(.textTertiary)
    }

    /// The marks on the ring, each once, four at most.
    private var keyMarks: [GooseMark] {
        var out: [GooseMark] = []
        for dose in doses where !out.contains(dose.mark) && out.count < 4 { out.append(dose.mark) }
        return out
    }

    // MARK: Centre

    /// The band in words, and the comparison under it. The reason for a missing recovery is `GooseFigure`'s to draw.
    private var words: some View {
        VStack(spacing: GooseSpacing.s4) {
            if let band {
                HStack(spacing: GooseSpacing.s8) {
                    if let tone = toneRole(band) {
                        Circle().fill(theme.color(tone)).frame(width: GooseDialSize.mark, height: GooseDialSize.mark)
                    }
                    GooseText(band.text, role: .body, color: .textPrimary)
                }
            }
            if !hasReason, let comparison { GooseText(comparison, role: .detail) }
        }
        .multilineTextAlignment(.center)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private func toneRole(_ band: GooseDialBand) -> GooseColorRole? {
        switch band.tone {
        case .good: .good
        case .middle: .middle
        case .low: .low
        case .none: nil
        }
    }

    /// There is no figure, so there is nothing to compare.
    private var hasReason: Bool {
        if case .missing = recovery { return true }
        return false
    }

    // MARK: Spoken

    private var spokenRecovery: String {
        ["Recovery", recovery.aloud(), band?.text, hasReason ? nil : comparison].compactMap { $0 }.joined(separator: ", ")
    }

    private var spoken: String {
        var parts = ["Day dial"]
        if let sleep { parts.append(nightWords(sleep, always: true)) }
        if let bedCompound, let (from, until) = onDay(bedCompound) {
            let isWhole = from == dayStart && until == GooseDialClock.dayEnd(dayStart: dayStart, zone: zone)
            parts.append("\(bedCompound.name), \(isWhole ? "all day" : GooseDialClock.words(from: from, to: until, zone: zone))")
        }
        parts += doses.map(\.spoken)
        if let now { parts.append("Now, \(GooseFormatter.time(now, zone: zone))") }
        if let bed { parts.append("Bed, \(GooseFormatter.time(bed, zone: zone))") }
        if let place { parts.append(place) }
        return parts.joined(separator: ". ")
    }

    // MARK: Words of the key

    /// "Last night", or "The night before" on a past day. A night slept on another clock stands at other hours than the
    /// bedside clock showed, so its own come after it: "Last night, 22:18 to 06:45 Sydney time". It was another clock if it
    /// differed from the dial's at either end. Not when the place is not known. `always` gives the hours on the dial's clock too, for a screen reader.
    private func nightWords(_ night: GooseDialSpan, always: Bool) -> String {
        let name = now == nil ? "The night before" : "Last night"
        if let slept = night.zone, let place = Self.placeWords(night.place),
           [night.start, night.end].contains(where: { slept.offsetSec(atEpoch: $0) != zone.offsetSec(atEpoch: $0) }) {
            return "\(name), \(GooseFormatter.timeRange(start: night.start, end: night.end, zone: slept)) \(place)"
        }
        return always ? "\(name), \(GooseDialClock.words(from: night.start, to: night.end, zone: zone))" : name
    }

    /// "Sydney time". `nil` for a place that is not known, and for one that is only spaces.
    private static func placeWords(_ place: String?) -> String? {
        guard let name = place.map(KotlinText.trim), !name.isEmpty else { return nil }
        return "\(name) time"
    }
}

private struct GooseDialMiddleKey: EnvironmentKey {
    static let defaultValue: CGFloat? = nil
}

extension EnvironmentValues {
    /// How far under the middle of the goose's own square the middle of the dial is. Nothing outside a dial: then no Pond stands
    /// behind it.
    var gooseDialMiddle: CGFloat? {
        get { self[GooseDialMiddleKey.self] }
        set { self[GooseDialMiddleKey.self] = newValue }
    }
}

/// The moment under the finger. Only the beam and the key read it, so a drag never redraws the goose.
@MainActor
@Observable
final class GooseDialFinger {
    var moment: Int64?
}

// MARK: - Layout

private enum GooseDialPart: Equatable { case face, figure, words, goose, timeline, pond }

private struct GooseDialPartKey: LayoutValueKey {
    static let defaultValue: GooseDialPart? = nil
}

private extension View {
    /// What this is on the dial. It goes on last, so that the layout sees it.
    func dialPart(_ part: GooseDialPart) -> some View { layoutValue(key: GooseDialPartKey.self, value: part) }
}

/// The face on top, the centre in it, and the two buttons in the lower corners. Each is found by its name and never by its place
/// in the list, so one that is not there takes no room, and nothing else moves into its place.
///
/// The buttons rise beside the face as far as its edge lets them, at any text size. Words that do not fit inside the inner
/// ring, on a very narrow phone or at large text, stand under the dial.
private struct GooseDialLayout: Layout {
    private struct Plan {
        var radius: CGFloat = 0
        var figureTop: CGFloat = 0
        var figureWidth: CGFloat = 0
        var wordsTop: CGFloat = 0
        var wordsWidth: CGFloat = 0
        var buttonsTop: CGFloat = 0
        var size = CGSize.zero
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        plan(proposal.width, subviews).size
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let plan = plan(bounds.width, subviews)
        let middle = CGPoint(x: bounds.midX.rounded(.down), y: bounds.minY + plan.radius)
        let centre = GooseDialSize.centre(radius: plan.radius)
        part(.face, subviews)?.place(at: middle, anchor: .center, proposal: .init(width: 2 * plan.radius, height: 2 * plan.radius))
        part(.figure, subviews)?.place(at: CGPoint(x: middle.x, y: bounds.minY + plan.figureTop), anchor: .top,
                                       proposal: .init(width: plan.figureWidth, height: nil))
        part(.words, subviews)?.place(at: CGPoint(x: middle.x, y: bounds.minY + plan.wordsTop), anchor: .top,
                                      proposal: .init(width: plan.wordsWidth, height: nil))
        part(.goose, subviews)?.place(at: middle, anchor: .center, proposal: .init(width: 2 * centre, height: 2 * centre))
        part(.timeline, subviews)?.place(at: CGPoint(x: bounds.minX, y: bounds.minY + plan.buttonsTop), anchor: .topLeading, proposal: .unspecified)
        part(.pond, subviews)?.place(at: CGPoint(x: bounds.maxX, y: bounds.minY + plan.buttonsTop), anchor: .topTrailing, proposal: .unspecified)
    }

    private func part(_ part: GooseDialPart, _ subviews: Subviews) -> LayoutSubview? {
        subviews.first { $0[GooseDialPartKey.self] == part }
    }

    private func size(_ part: GooseDialPart, _ proposal: ProposedViewSize, _ subviews: Subviews) -> CGSize {
        self.part(part, subviews)?.sizeThatFits(proposal) ?? .zero
    }

    private func plan(_ proposed: CGFloat?, _ subviews: Subviews) -> Plan {
        var width = GooseDialSize.widest
        if let proposed, proposed.isFinite { width = max(proposed, 0) }
        var plan = Plan()
        plan.radius = (min(width, GooseDialSize.widest) / 2).rounded(.down)
        let centre = GooseDialSize.centre(radius: plan.radius)

        let gap = CGFloat(GooseSpacing.s4)
        let gooseSlotTop = plan.radius - centre + GooseDialSize.headroom - GooseDialSize.gooseTop
        plan.figureTop = gooseSlotTop + GooseDialSize.waterFoot + gap
        // As wide as the circle is at the foot of the figure, at its largest.
        let foot = min(plan.figureTop + GooseDialSize.figure - plan.radius, centre)
        plan.figureWidth = 2 * max(centre * centre - foot * foot, 0).squareRoot()
        let figure = size(.figure, .init(width: plan.figureWidth, height: nil), subviews)
        plan.wordsTop = plan.figureTop + figure.height + gap

        let timeline = size(.timeline, .unspecified, subviews), pond = size(.pond, .unspecified, subviews)
        let buttonHeight = max(timeline.height, pond.height)
        // How far from the middle a button's inner edge stands, and how low the face still reaches there.
        let inner = max(width / 2 - max(timeline.width, pond.width), 0), reach = plan.radius + gap
        let faceFoot = inner < reach ? (reach * reach - inner * inner).squareRoot() : 0
        plan.buttonsTop = plan.radius + max(faceFoot, plan.radius - buttonHeight)
        plan.size = CGSize(width: width, height: plan.buttonsTop + buttonHeight)

        plan.wordsWidth = 1.2 * centre
        var words = size(.words, .init(width: plan.wordsWidth, height: nil), subviews)
        if hypot(words.width / 2, plan.wordsTop + words.height - plan.radius) > centre {
            plan.wordsWidth = width
            words = size(.words, .init(width: width, height: nil), subviews)
            plan.wordsTop = plan.size.height + CGFloat(GooseSpacing.s12)
            plan.size.height = plan.wordsTop + words.height
        }
        return plan
    }
}

// MARK: - Ring

/// The face with its beams and marks. A finger that sets off sideways on the ring reads; one that sets off up or down
/// scrolls the page.
private struct GooseDialRing: View {
    let finger: GooseDialFinger
    let zone: PkZone
    let dayStart: Int64
    let now: Int64?
    let bed: Int64?
    let arcs: [GooseDialArc]
    /// When the compound on the ring is drawn.
    let drawn: (from: Int64, until: Int64)?
    let doses: [GooseDialDose]
    let spoken: String
    let read: (Int64) -> [(name: String, shown: GooseShown)]

    private enum Touch {
        case none, down(CGPoint), reading, ignored
    }

    private static let slop: CGFloat = 8

    @Environment(\.gooseTheme) private var theme
    @State private var touch = Touch.none

    var body: some View {
        GeometryReader { proxy in
            let radius = min(proxy.size.width, proxy.size.height) / 2
            let centre = CGPoint(x: proxy.size.width / 2, y: proxy.size.height / 2)
            ZStack {
                GooseDialFace(arcs: arcs, beams: beams)
                marks(centre: centre, radius: GooseDialSize.ring(1, radius: radius))
            }
            .contentShape(Circle())
            .gooseScrub(onChanged: { moved(to: $0, centre: centre, radius: radius) }, onEnded: { _ in
                if case .reading = touch { finger.moment = nil }
                touch = .none
            })
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: spoken))
        .accessibilityValue(Text(verbatim: finger.moment.map { GooseDialReading.spoken($0, zone: zone, read: read) } ?? ""))
        .accessibilityAction(named: Text(verbatim: "An hour earlier")) { step(-3_600) }
        .accessibilityAction(named: Text(verbatim: "An hour later")) { step(3_600) }
        .accessibilityAction(named: Text(verbatim: "Stop reading")) { finger.moment = nil }
    }

    /// The white beam stands at the finger while it reads, and at now otherwise.
    private var beams: [GooseDialBeam] {
        var out: [GooseDialBeam] = []
        if let bed {
            out.append(GooseDialBeam(angle: GooseDialClock.angle(bed, zone: zone), colour: theme.color(.bedBeam), width: GooseDialSize.bedWidth))
        }
        if let here = finger.moment ?? now {
            out.append(GooseDialBeam(angle: GooseDialClock.angle(here, zone: zone), colour: theme.color(.nowBeam)))
        }
        return out
    }

    private func marks(centre: CGPoint, radius: CGFloat) -> some View {
        let apart = Double((GooseDialSize.mark + 2 * GooseDialSize.rim) / max(radius, 1)) * 180 / .pi
        let angles = GooseDialClock.markAngles(doses.map(\.at), dayStart: dayStart, zone: zone, pitch: apart)
        return ForEach(Array(doses.enumerated()), id: \.offset) { index, dose in
            GooseCompoundMark(mark: dose.mark)
                .padding(GooseDialSize.rim)
                .background(theme.color(.page), in: Circle())
                .position(GooseDialSize.point(centre, radius, angles[index]))
        }
    }

    private func moved(to at: CGPoint, centre: CGPoint, radius: CGFloat) {
        switch touch {
        case .none:
            touch = .down(at)
        case .down(let start):
            let dx = at.x - start.x, dy = at.y - start.y
            guard hypot(dx, dy) > Self.slop else { return }
            guard abs(dx) > abs(dy), angle(start, centre, radius) != nil else { return touch = .ignored }
            touch = .reading
            point(at, centre, radius)
        case .reading:
            point(at, centre, radius)
        case .ignored:
            break
        }
    }

    private func point(_ at: CGPoint, _ centre: CGPoint, _ radius: CGFloat) {
        guard let angle = angle(at, centre, radius) else { return }
        finger.moment = GooseDialClock.moment(at: angle, dayStart: dayStart, zone: zone, drawn: drawn)
    }

    /// `nil` near the middle, where a small move would jump hours.
    private func angle(_ at: CGPoint, _ centre: CGPoint, _ radius: CGFloat) -> Double? {
        let dx = at.x - centre.x, dy = at.y - centre.y
        guard hypot(dx, dy) >= radius * GooseDialSize.readsFrom else { return nil }
        let degrees = Double(atan2(dx, -dy)) * 180 / .pi
        return degrees < 0 ? degrees + 360 : degrees
    }

    /// VoiceOver's way round the dial, from now, or from noon on a past day.
    private func step(_ seconds: Int64) {
        let from = finger.moment ?? now ?? GooseDialClock.moment(at: 0, dayStart: dayStart, zone: zone)
        finger.moment = min(max(from + seconds, dayStart), GooseDialClock.dayEnd(dayStart: dayStart, zone: zone) - 60)
    }
}

// MARK: - Key and reading

/// The line under the dial: what each part of it is, what the finger reads while it is down, or what the goose says.
///
/// All of it is always shown, and nothing below moves for it: at rest it already has room for the key and, with the gap below,
/// for the longest of the day's 24 hourly readings. Something longer still than that makes it higher while it stands there. It
/// is never cut and never covers the row below. With nothing to name, on a day that is loading or empty, it keeps one line.
private struct GooseDialKey: View {
    let finger: GooseDialFinger
    let zone: PkZone
    let dayStart: Int64
    let night: String?
    let compound: GooseDialCompound?
    let marks: [GooseMark]
    let now: Bool
    let bed: Bool
    let place: String?
    let says: String?
    let chooseCompound: (() -> Void)?
    let read: (Int64) -> [(name: String, shown: GooseShown)]

    var body: some View {
        // This does not read the finger, so a drag does not look for the longest reading again.
        ZStack(alignment: .top) {
            GooseText(GooseFormatter.time(0, zone: zone), role: .detail).hidden()
            GooseDialReading(moment: GooseDialReading.longest(dayStart: dayStart, zone: zone, read: read), zone: zone, read: read)
                .usingGapBelow()
                .hidden()
            GooseDialLine(finger: finger, zone: zone, night: night, compound: compound, marks: marks, now: now, bed: bed, place: place,
                          says: says, chooseCompound: chooseCompound, read: read)
        }
        .frame(maxWidth: .infinity)
    }
}

private extension View {
    /// As high as it needs to be, less the gap that stands below the dial anyway.
    func usingGapBelow() -> some View {
        fixedSize(horizontal: false, vertical: true).padding(.bottom, -GooseDialSize.roomBelow)
    }
}

/// The one of the three that stands there now.
private struct GooseDialLine: View {
    let finger: GooseDialFinger
    let zone: PkZone
    let night: String?
    let compound: GooseDialCompound?
    let marks: [GooseMark]
    let now: Bool
    let bed: Bool
    let place: String?
    let says: String?
    let chooseCompound: (() -> Void)?
    let read: (Int64) -> [(name: String, shown: GooseShown)]

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let atRest = finger.moment == nil && says == nil
        ZStack(alignment: .top) {
            GooseFlowLayout(spacing: GooseSpacing.s8, lineSpacing: GooseSpacing.s4) {
                if let night {
                    entry(night) {
                        Circle().fill(theme.color(.sleep)).frame(width: GooseDialSize.mark, height: GooseDialSize.mark)
                    }
                }
                if let chooseCompound {
                    choice(chooseCompound)
                } else if let compound {
                    entry(compound.name) { GooseCompoundMark(mark: compound.mark) }
                }
                if !marks.isEmpty {
                    entry("Dose") {
                        HStack(spacing: GooseSpacing.s4) { ForEach(marks, id: \.self) { GooseCompoundMark(mark: $0) } }
                    }
                }
                if now { entry("Now") { beam(.nowBeam, GooseDialSize.beamWidth) } }
                if bed { entry("Bed", color: .bedWord) { beam(.bedBeam, GooseDialSize.bedWidth) } }
                if let place { GooseText(place, role: .detail).accessibilityHidden(true) }
            }
            .opacity(atRest ? 1 : 0)
            .allowsHitTesting(atRest)
            Group {
                if let moment = finger.moment {
                    GooseDialReading(moment: moment, zone: zone, read: read).usingGapBelow()
                } else if let says {
                    GooseText(says, role: .detail).multilineTextAlignment(.center).usingGapBelow()
                }
            }
            .allowsHitTesting(false)
            .accessibilityHidden(true)
        }
    }

    /// The compound on the ring as a button, and the only part of the key a screen reader meets.
    private func choice(_ open: @escaping () -> Void) -> some View {
        let name = compound?.name ?? "Choose a compound"
        return Button(action: open) {
            GooseDialChoiceLayout {
                choiceWords(name)
            }
            // The tap area grows and the drawing stays where it is.
            .padding(.top, GooseDialSize.tapAbove)
            .padding(.bottom, GooseDialSize.tapBelow)
            .frame(minWidth: GooseDialSize.tap, minHeight: GooseDialSize.tap, alignment: .topLeading)
            .contentShape(Rectangle())
        }
        .buttonStyle(GoosePressStyle())
        .padding(.top, -GooseDialSize.tapAbove)
        .padding(.bottom, -GooseDialSize.tapBelow)
        .accessibilityLabel(Text(verbatim: "On the dial, \(name)"))
    }

    private func choiceWords(_ name: String) -> some View {
        HStack(spacing: GooseSpacing.s4) {
            if let compound { GooseCompoundMark(mark: compound.mark) }
            GooseText(name, role: .detail, color: .textPrimary)
            GooseIconView(icon: .down, size: 16, color: .textTertiary)
        }
    }

    /// The dial's own label and value say all of this, so a screen reader skips it.
    private func entry(_ name: String, color: GooseColorRole? = nil, @ViewBuilder mark: @escaping () -> some View) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: GooseSpacing.s4) {
                mark()
                GooseText(name, role: .detail, color: color)
            }
            .fixedSize()
            HStack(spacing: GooseSpacing.s4) {
                mark()
                GooseText(name, role: .detail, color: color)
            }
            .fixedSize(horizontal: false, vertical: true)
        }
        .accessibilityHidden(true)
    }

    private func beam(_ role: GooseColorRole, _ width: CGFloat) -> some View {
        Capsule().fill(theme.color(role)).frame(width: width, height: 12)
    }
}

/// The flow measures each item against the whole line, then places it at its measured
/// width. Keep a fitting label at its ideal size in both passes. Re-proposing its
/// fractional width can otherwise wrap the final letter into the next line of the key.
private struct GooseDialChoiceLayout: Layout {
    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard let label = subviews.first else { return .zero }
        let ideal = label.sizeThatFits(.unspecified)
        guard let width = proposal.width, width < ideal.width.rounded(.up) else {
            return CGSize(width: ideal.width.rounded(.up), height: ideal.height)
        }
        // A long name has a whole line and the height of every line it wraps onto.
        let wrapped = label.sizeThatFits(.init(width: width, height: nil))
        return CGSize(width: width, height: wrapped.height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard let label = subviews.first else { return }
        let fits = label.sizeThatFits(.unspecified).width <= bounds.width
        label.place(at: bounds.origin, anchor: .topLeading,
                    proposal: fits ? .unspecified : .init(width: bounds.width, height: nil))
    }
}

/// The time under the finger, and what was measured or estimated then: all of it, in the order given.
private struct GooseDialReading: View {
    let moment: Int64
    let zone: PkZone
    let read: (Int64) -> [(name: String, shown: GooseShown)]

    private static let nothing = "No reading"

    var body: some View {
        let values = read(moment)
        GooseFlowLayout(spacing: GooseSpacing.s16, lineSpacing: GooseSpacing.s4) {
            GooseText(GooseFormatter.time(moment, zone: zone), role: .detail, color: .textPrimary, digits: true)
            if values.isEmpty { GooseText(Self.nothing, role: .detail) }
            ForEach(Array(values.enumerated()), id: \.offset) { _, value in
                HStack(spacing: GooseSpacing.s8) {
                    GooseText(value.name, role: .detail)
                    switch value.shown.withReason() {
                    case .value(let readout):
                        GooseText(readout, role: .detail, color: .textPrimary)
                    case .missing(let missing):
                        GooseText(GooseFormatter.noValue, role: .detail, color: .textTertiary)
                        GooseText(missing.text, role: .detail)
                    case .loading:
                        GoosePlaceholder(width: 40)
                    }
                }
            }
        }
    }

    /// Which of the day's hours reads longest. The room for it is kept at rest.
    static func longest(dayStart: Int64, zone: PkZone, read: (Int64) -> [(name: String, shown: GooseShown)]) -> Int64 {
        let hours = stride(from: dayStart, to: GooseDialClock.dayEnd(dayStart: dayStart, zone: zone), by: 3_600)
        return hours.map { (moment: $0, length: length(read($0))) }.max { $0.length < $1.length }?.moment ?? dayStart
    }

    private static func length(_ values: [(name: String, shown: GooseShown)]) -> Int {
        values.reduce(0) { sum, value in
            let words = switch value.shown.withReason() {
            case .value(let readout): readout.text
            case .missing(let missing): "\(GooseFormatter.noValue) \(missing.text)"
            case .loading: ""
            }
            // The gaps count as letters, so that more entries are longer than fewer.
            return sum + value.name.count + words.count + 4
        }
    }

    static func spoken(_ moment: Int64, zone: PkZone, read: (Int64) -> [(name: String, shown: GooseShown)]) -> String {
        let values = read(moment).map { "\($0.name), \($0.shown.aloud())" }
        return ([GooseFormatter.time(moment, zone: zone)] + (values.isEmpty ? [nothing] : values)).joined(separator: ". ")
    }
}

// MARK: - Face

/// An arc on a ring, in degrees clockwise from the top.
struct GooseDialArc: Equatable {
    /// 0 is the outermost.
    let ring: Int
    let start: Double
    let sweep: Double
    let colour: Color
    /// Half strength and no glow: estimated, after now.
    var dim = false
}

/// A beam across the rings.
struct GooseDialBeam: Equatable {
    let angle: Double
    let colour: Color
    var width = GooseDialSize.beamWidth
}

/// Ticks, the four hours, the rings with their arcs, and the beams. It knows angles only, so the old Setup dial is drawn by
/// it too.
struct GooseDialFace: View {
    let arcs: [GooseDialArc]
    var beams: [GooseDialBeam] = []
    var rings = 2

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        GeometryReader { proxy in
            let centre = CGPoint(x: proxy.size.width / 2, y: proxy.size.height / 2)
            let radius = min(proxy.size.width, proxy.size.height) / 2
            ZStack {
                GooseDialRings(arcs: arcs, rings: rings).equatable()
                Canvas { context, _ in
                    for beam in beams { draw(beam, centre: centre, radius: radius, in: context) }
                }
                ForEach([0, 6, 12, 18], id: \.self) { hour in
                    GooseText(String(GooseFormatter.time(minutesAfterMidnight: hour * 60).prefix(2)), role: .axis)
                        .position(GooseDialSize.point(centre, radius - GooseDialSize.numeralInset,
                                                      GooseDialClock.angle(minutes: Double(hour * 60))))
                }
            }
        }
        // The numerals stand between the edge and the outer ring. Two steps larger is all the room there.
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private func draw(_ beam: GooseDialBeam, centre: CGPoint, radius: CGFloat, in context: GraphicsContext) {
        let inner = GooseDialSize.ring(rings - 1, radius: radius) - GooseDialSize.innerWidth / 2 - GooseDialSize.beamOver
        let outer = GooseDialSize.ring(0, radius: radius) + GooseDialSize.outerWidth / 2 + GooseDialSize.beamOver
        guard inner > 0 else { return }
        let half = (outer - inner) / 2
        let middle = GooseDialSize.point(centre, inner + half, beam.angle)
        var here = context
        here.translateBy(x: middle.x, y: middle.y)
        here.rotate(by: .degrees(beam.angle))
        var line = Path()
        line.move(to: CGPoint(x: 0, y: -half))
        line.addLine(to: CGPoint(x: 0, y: half))
        // A black rim parts the beam from an arc of nearly its own colour: bed over last night. The halo lies over it and under
        // the core, so the rim is dark and never a black line.
        here.stroke(line, with: .color(theme.color(.page)), lineWidth: beam.width + 2 * GooseDialSize.beamRim)
        // The halo reaches 22 to each side and fades to nothing there and at both ends.
        let reach = GooseDialSize.beamHalo
        var halo = here
        halo.scaleBy(x: 1, y: (half + GooseDialSize.beamOver) / reach)
        halo.fill(Path(ellipseIn: CGRect(x: -reach, y: -reach, width: 2 * reach, height: 2 * reach)),
                  with: .radialGradient(Gradient(colors: [beam.colour.opacity(0.45), beam.colour.opacity(0)]), center: .zero,
                                        startRadius: 0, endRadius: reach))
        here.stroke(line, with: .color(beam.colour), style: StrokeStyle(lineWidth: beam.width, lineCap: .round))
    }
}

/// The part of the face a finger never changes, drawn once: its glow is the costly part.
private struct GooseDialRings: View, Equatable {
    let arcs: [GooseDialArc]
    let rings: Int

    @Environment(\.gooseTheme) private var theme

    nonisolated static func == (a: Self, b: Self) -> Bool { a.arcs == b.arcs && a.rings == b.rings }

    var body: some View {
        Canvas { context, size in
            let centre = CGPoint(x: size.width / 2, y: size.height / 2)
            let radius = min(size.width, size.height) / 2
            for quarter in 0..<96 where min(quarter % 24, 24 - quarter % 24) > 2 {
                // None beside the four numerals.
                let angle = GooseDialClock.angle(minutes: Double(quarter * 15)), isHour = quarter % 4 == 0
                var tick = Path()
                tick.move(to: GooseDialSize.point(centre, radius, angle))
                tick.addLine(to: GooseDialSize.point(centre, radius - (isHour ? 8 : 4), angle))
                context.stroke(tick, with: .color(theme.color(isHour ? .textTertiary : .line)), lineWidth: isHour ? 1.5 : 1)
            }
            for ring in 0..<rings {
                context.stroke(circle(centre, GooseDialSize.ring(ring, radius: radius)), with: .color(theme.color(.faintLine)),
                               lineWidth: GooseDialSize.width(ring))
            }
            for arc in arcs where arc.sweep > 0 { draw(arc, centre: centre, radius: radius, in: context) }
        }
    }

    private func draw(_ arc: GooseDialArc, centre: CGPoint, radius: CGFloat, in context: GraphicsContext) {
        let at = GooseDialSize.ring(arc.ring, radius: radius)
        guard at > 0 else { return }
        let path = arc.sweep >= 360 ? circle(centre, at) : Path {
            $0.addArc(center: centre, radius: at, startAngle: .degrees(arc.start - 90),
                      endAngle: .degrees(arc.start + arc.sweep - 90), clockwise: false)
        }
        let style = StrokeStyle(lineWidth: GooseDialSize.width(arc.ring), lineCap: .round)
        guard !arc.dim else { return context.stroke(path, with: .color(arc.colour.opacity(0.5)), style: style) }
        for blur in [7.0, 2.0] {
            context.drawLayer { layer in
                layer.addFilter(.blur(radius: blur))
                layer.stroke(path, with: .color(arc.colour.opacity(0.6)), style: style)
            }
        }
        context.stroke(path, with: .color(arc.colour), style: style)
    }

    private func circle(_ centre: CGPoint, _ radius: CGFloat) -> Path {
        Path(ellipseIn: CGRect(x: centre.x - radius, y: centre.y - radius, width: 2 * radius, height: 2 * radius))
    }
}
