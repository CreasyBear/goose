import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI

/// What a Quick log or meal capture sheet writes onto, fixed when the sheet opens: the present (today's flow, which
/// stamps its own clock as before) or a past civil journal day, where the owner must pick the time. The source and
/// the day never change under an open sheet; a zone, day or source change refuses the save instead of moving it.
struct GooseEntryTarget: Identifiable, Equatable {
    let source: GooseDataMode
    /// The past civil day the page showed when the sheet opened; nil for the present.
    let pastDay: PkLocalDate?
    /// The zone that day is counted in, as it stood when the sheet opened (a fixed copy, never the autoupdating zone).
    let zone: TimeZone

    var id: String { "\(source.rawValue)|\(pastDay?.description ?? "present")|\(zone.identifier)" }

    static func present(_ source: GooseDataMode) -> GooseEntryTarget {
        GooseEntryTarget(source: source, pastDay: nil, zone: GooseEntryTime.fixedZone(source))
    }

    /// The page's past day, from the bundle the page draws (its `trends.endDayIso`), so the sheet names exactly the day
    /// on screen.
    static func past(_ bundle: GooseSnapshotBundle) -> GooseEntryTarget? {
        guard let day = PkLocalDate(iso: bundle.trends.endDayIso) else { return nil }
        return GooseEntryTarget(source: bundle.mode, pastDay: day, zone: GooseEntryTime.fixedZone(bundle.mode))
    }
}

/// One explicit local civil date and time on a past journal day, resolved to the single instant it names in one zone.
struct GoosePastInstant: Hashable, Sendable {
    let day: PkLocalDate
    let hour: Int
    let minute: Int
    let epochSec: Int64
    /// Seconds east of UTC in force at `epochSec`: which of two repeated wall times this is.
    let offsetSec: Int
    let zoneId: String
}

/// The local civil date/time rules for a past-day entry, independent of the 04:00 logical day: hour 0-23 and minute
/// 0-59 on the civil `day` itself, so 02:15 on D-1 is D-1's 02:15 at any hour it is entered, and 00:00 is that day's
/// own midnight.
enum GooseEntryTime {
    enum Resolution: Equatable {
        /// The wall time names exactly one instant.
        case exact(GoosePastInstant)
        /// The clocks skipped it (a DST gap): no instant has this wall time. Never moved to a neighbouring one.
        case nonexistent
        /// The clocks repeated it (a DST overlap): two instants, earlier first. The owner picks one.
        case repeated([GoosePastInstant])
    }

    /// The zone journal days are counted in, for the user's data and for sample data: the phone's zone now, as a fixed copy
    /// (a snapshot of the autoupdating zone, which itself would follow a later change silently).
    static func fixedZone(_: GooseDataMode) -> TimeZone {
        let zone = TimeZone.autoupdatingCurrent
        return TimeZone(identifier: zone.identifier) ?? TimeZone(secondsFromGMT: zone.secondsFromGMT()) ?? .gmt
    }

    /// Every instant whose wall time in `zone` is `hour:minute` on `day`, earlier first: none in a gap, two in an overlap.
    static func resolve(day: PkLocalDate, hour: Int, minute: Int, zone: TimeZone) -> Resolution {
        guard (0...23).contains(hour), (0...59).contains(minute) else { return .nonexistent }
        let local = day.epochDay * 86_400 + Int64(hour * 3_600 + minute * 60)
        // Every offset in force within two days either side covers any one transition; each candidate must map back to
        // the same wall time under the offset in force at it.
        let probes: [Int64] = [-172_800, -86_400, -3_600 * 6, 0, 3_600 * 6, 86_400, 172_800]
        let offsets = Set(probes.map { zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(local + $0))) })
        let instants = offsets.compactMap { offset -> GoosePastInstant? in
            let epoch = local - Int64(offset)
            guard zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(epoch))) == offset else { return nil }
            return GoosePastInstant(day: day, hour: hour, minute: minute, epochSec: epoch, offsetSec: offset, zoneId: zone.identifier)
        }
        .sorted { $0.epochSec < $1.epochSec }
        switch instants.count {
        case 0: return .nonexistent
        case 1: return .exact(instants[0])
        default: return .repeated(instants)
        }
    }

    /// Why `instant` can no longer be saved from `mode` at `now`, or nil when it still can: the zone it was resolved in
    /// is no longer the mode's zone (or its rules moved the instant), the day is no longer before the civil today, or the
    /// instant is not in the past. Nothing is ever re-resolved or moved to fit.
    /// `allowsToday`: Quick log's explicit time on the present day itself (the civil today, never after `now`), so at 02:00
    /// this calendar morning's 01:00 is a time like any other (DOSES-017).
    static func refusal(_ instant: GoosePastInstant, mode: GooseDataMode, now: Date, zone: TimeZone? = nil,
                        allowsToday: Bool = false) -> String? {
        let current = zone ?? fixedZone(mode)
        let candidates: [GoosePastInstant]
        switch resolve(day: instant.day, hour: instant.hour, minute: instant.minute, zone: current) {
        case .exact(let one): candidates = [one]
        case .repeated(let two): candidates = two
        case .nonexistent: candidates = []
        }
        guard current.identifier == instant.zoneId, candidates.contains(where: { $0.epochSec == instant.epochSec && $0.offsetSec == instant.offsetSec })
        else { return "The time zone changed while this was open. Nothing was saved: cancel and log it again." }
        let today = GooseStoreCoordinator.calendarDay(mode, now: now, in: current)
        if allowsToday {
            guard instant.day <= today, instant.epochSec <= Int64(now.timeIntervalSince1970) else {
                return "\(clock(instant.hour, instant.minute)) on \(GooseFormat.fullDay(instant.day)) has not happened yet. "
                    + "Nothing was saved: choose an earlier time."
            }
            return nil
        }
        guard instant.day < today, instant.epochSec <= Int64(now.timeIntervalSince1970) else {
            return "That time is no longer in the past. Nothing was saved: cancel and log it again."
        }
        return nil
    }

    /// What an explicit time pick on `day` will save, or why nothing can be yet: the one line both the past-day sheets
    /// and Quick log's Taken row show (and VoiceOver reads). `frozen`: a save is in flight or stored.
    static func confirmation(_ draft: GoosePastTimeDraft, day: PkLocalDate, zone: TimeZone, frozen: Bool = false) -> String {
        let words = GooseFormat.fullDay(day)
        switch draft.status(day: day, zone: zone) {
        case .incomplete:
            return "Choose the hour and the minute on \(words). Nothing is saved until you do."
        case .nonexistent:
            let time = clock(draft.hour ?? 0, draft.minute ?? 0)
            return "\(time) did not happen on \(words): the clocks skipped it. Choose another time."
        case .needsChoice(let both):
            return "\(clock(both[0].hour, both[0].minute)) happened twice on \(words). Choose which one."
        case .ready(let instant) where frozen:
            return "Submitted for \(clock(instant.hour, instant.minute)) on \(words) "
                + "(\(offsetLabel(instant.offsetSec))). The time can no longer be changed."
        case .ready(let instant):
            return "Will log at \(clock(instant.hour, instant.minute)) on \(words) (\(offsetLabel(instant.offsetSec)))."
        }
    }

    /// `UTC+8`, `UTC−3:30`, `UTC` for an offset in seconds east of UTC.
    static func offsetLabel(_ offsetSec: Int) -> String {
        guard offsetSec != 0 else { return "UTC" }
        let sign = offsetSec > 0 ? "+" : "−", total = abs(offsetSec) / 60
        return total % 60 == 0 ? "UTC\(sign)\(total / 60)" : String(format: "UTC%@%d:%02d", sign, total / 60, total % 60)
    }

    /// `00:00` .. `23:59`: the picked wall time.
    static func clock(_ hour: Int, _ minute: Int) -> String { GooseFormatter.time(minutesAfterMidnight: hour * 60 + minute) }
}

/// The owner's time pick on a past day: nothing until both the hour and the minute are chosen, and for a repeated wall
/// time nothing until one of the two instants is chosen. There is no default, so neither now nor midnight is ever
/// saved without being picked; 00:00 is a pick like any other.
struct GoosePastTimeDraft: Equatable, Codable {
    var hour: Int?
    var minute: Int?
    /// For a repeated wall time: the epoch second of the instant chosen.
    var repeatedChoice: Int64?

    enum Status: Equatable {
        case incomplete
        case nonexistent
        case needsChoice([GoosePastInstant])
        case ready(GoosePastInstant)
    }

    func status(day: PkLocalDate, zone: TimeZone) -> Status {
        guard let hour, let minute else { return .incomplete }
        switch GooseEntryTime.resolve(day: day, hour: hour, minute: minute, zone: zone) {
        case .exact(let instant): return .ready(instant)
        case .nonexistent: return .nonexistent
        case .repeated(let both):
            guard let pick = both.first(where: { $0.epochSec == repeatedChoice }) else { return .needsChoice(both) }
            return .ready(pick)
        }
    }

    func instant(day: PkLocalDate, zone: TimeZone) -> GoosePastInstant? {
        if case .ready(let instant) = status(day: day, zone: zone) { return instant }
        return nil
    }
}

extension GoosePastTimeDraft.Status {
    var isReady: Bool { if case .ready = self { true } else { false } }
}

struct GooseTimeFields: View {
    @Binding var hour: Int?
    @Binding var minute: Int?
    var hourFocus: FocusState<Bool>.Binding? = nil
    var minuteFocus: FocusState<Bool>.Binding? = nil
    @Environment(\.isEnabled) private var enabled

    var body: some View {
        HStack {
            timeField("Hour", id: "entry.hour", value: $hour, maxValue: 23, focus: hourFocus)
            timeField("Minute", id: "entry.minute", value: $minute, maxValue: 59, focus: minuteFocus)
        }
    }

    private func timeField(_ label: String, id: String, value: Binding<Int?>, maxValue: Int,
                           focus: FocusState<Bool>.Binding?) -> some View {
        GooseCore14.GooseField(model: FieldSpec(id: id, kind: .numeric, value: value.wrappedValue.map(String.init) ?? "",
                                                label: label, enabled: enabled), focus: focus) { event in
            guard case .edit(let text) = event.operation else { return }
            value.wrappedValue = Int(text).flatMap { (0...maxValue).contains($0) ? $0 : nil }
        }
    }
}

struct GooseTakenChoice: Equatable, Codable {
    /// The date the Taken row shows, in the sheet's zone.
    private(set) var day: PkLocalDate
    /// The day that was today when this choice began, so a choice still on Now can follow the day when it rolls over.
    private var openedDay: PkLocalDate
    /// On today: the owner chose to set a time instead of now. Ignored (an explicit time is required) on a past date.
    var setsTime = false
    var draft = GoosePastTimeDraft()

    init(day: PkLocalDate) {
        self.day = day
        openedDay = day
    }

    private enum CodingKeys: String, CodingKey { case day, openedDay, setsTime, draft }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        day = PkLocalDate(epochDay: try values.decode(Int64.self, forKey: .day))
        openedDay = PkLocalDate(epochDay: try values.decode(Int64.self, forKey: .openedDay))
        setsTime = try values.decode(Bool.self, forKey: .setsTime)
        draft = try values.decode(GoosePastTimeDraft.self, forKey: .draft)
    }

    func encode(to encoder: Encoder) throws {
        var values = encoder.container(keyedBy: CodingKeys.self)
        try values.encode(day.epochDay, forKey: .day)
        try values.encode(openedDay.epochDay, forKey: .openedDay)
        try values.encode(setsTime, forKey: .setsTime)
        try values.encode(draft, forKey: .draft)
    }

    /// The same choice on `today`: one still on Now stays on Now when the day rolls over under an open sheet; a picked
    /// date or time is left alone (DOSES-022).
    func rolled(to today: PkLocalDate) -> GooseTakenChoice {
        usesNow(today: openedDay) && day != today ? GooseTakenChoice(day: today) : self
    }

    /// The calendar date the picked time falls on. The app's day runs to 04:00, so after midnight a time from 00:00 to
    /// 03:59 on the day the app still calls today is this calendar morning, never the one 24 hours before (DOSES-017).
    func pickedDay(today: PkLocalDate, zone: TimeZone, now: Date) -> PkLocalDate {
        let civil = PkLocalDate(epochSec: Int64(now.timeIntervalSince1970), zone: .timeZone(zone))
        guard day == today, civil > day, let hour = draft.hour, hour < Int(DoseDueSlots.rolloverHour) else { return day }
        return civil
    }

    /// What the commit stores.
    enum Commit: Equatable {
        case now(Int64)
        case at(GoosePastInstant)
        case refused(String)
    }

    /// A new date: the time pick starts blank, and today goes back to now.
    mutating func select(_ next: PkLocalDate) {
        guard next != day else { return }
        day = next
        setsTime = false
        draft = GoosePastTimeDraft()
    }

    /// Now applies only while the chosen date is `today` and no time was asked for or typed. A time typed on another
    /// date is never dropped for Now because that date has since become today.
    func usesNow(today: PkLocalDate) -> Bool { day == today && !setsTime && draft == GoosePastTimeDraft() }

    /// The explicit instant picked, or nil (now, or not picked yet).
    func instant(today: PkLocalDate, zone: TimeZone, now: Date) -> GoosePastInstant? {
        usesNow(today: today) ? nil : draft.instant(day: pickedDay(today: today, zone: zone, now: now), zone: zone)
    }

    /// Why this choice cannot be saved at `now` from `mode`, given the sheet's `zone`, or nil (also nil while a time is
    /// still to be picked: `line` says that).
    func refusal(mode: GooseDataMode, zone: TimeZone, now: Date, currentZone: TimeZone? = nil,
                 today overrideToday: PkLocalDate? = nil) -> String? {
        let current = currentZone ?? GooseEntryTime.fixedZone(mode)
        guard current.identifier == zone.identifier else {
            return "The time zone changed while this was open. Nothing was saved: cancel and log it again."
        }
        let civil = GooseStoreCoordinator.calendarDay(mode, now: now, in: zone)
        let today = overrideToday ?? civil
        guard day <= max(today, civil) else { return "\(GooseFormat.fullDay(day)) has not happened yet. Nothing was saved: choose another date." }
        guard let instant = instant(today: today, zone: zone, now: now) else { return nil }
        return GooseEntryTime.refusal(instant, mode: mode, now: now, zone: current, allowsToday: true)
    }

    /// The commit at `now`: the instant now, the picked instant, or why nothing can be saved. Never moves a time.
    func commit(mode: GooseDataMode, zone: TimeZone, now: Date, currentZone: TimeZone? = nil,
                today overrideToday: PkLocalDate? = nil) -> Commit {
        if let refusal = refusal(mode: mode, zone: zone, now: now, currentZone: currentZone, today: overrideToday) {
            return .refused(refusal)
        }
        let today = overrideToday ?? GooseStoreCoordinator.calendarDay(mode, now: now, in: zone)
        if usesNow(today: today) { return .now(Int64(now.timeIntervalSince1970)) }
        let picked = pickedDay(today: today, zone: zone, now: now)
        guard let instant = draft.instant(day: picked, zone: zone) else {
            return .refused(GooseEntryTime.confirmation(draft, day: picked, zone: zone))
        }
        return .at(instant)
    }

    /// The Taken row, shown whether Options is open or not: the full date and the time that will be saved, or what is
    /// still missing or wrong.
    func line(mode: GooseDataMode, zone: TimeZone, now: Date, frozen: Bool,
              today overrideToday: PkLocalDate? = nil) -> String {
        let today = overrideToday ?? GooseStoreCoordinator.calendarDay(mode, now: now, in: zone)
        if !frozen, let refusal = refusal(mode: mode, zone: zone, now: now, today: today) { return refusal }
        if usesNow(today: today) { return "Will log now, on \(GooseFormat.fullDay(day))." }
        return GooseEntryTime.confirmation(draft, day: pickedDay(today: today, zone: zone, now: now), zone: zone, frozen: frozen)
    }

    /// The Options summary's short time: `Now`, `21:45`, or `No time` while one is still to be picked.
    func short(today: PkLocalDate, zone: TimeZone, now: Date) -> String {
        if usesNow(today: today) { return "Now" }
        return instant(today: today, zone: zone, now: now).map { GooseEntryTime.clock($0.hour, $0.minute) } ?? "No time"
    }
}

/// What Quick log's dose preview may draw for the sheet's current time choice. The draft dose is drawn only at the
/// instant Log would save: now, or the explicitly picked (and still valid) instant; never at now, or at any other
/// instant, while a historical or same-day time is unpicked, partial, skipped, unresolved or refused. The present
/// bundle's day (its doses on board, meals and bedtime) is used only when the chosen date is that day: a historical
/// date gets no baseline and no bedtime, because the sheet holds no data for it.
struct GooseDosePreviewPlan: Equatable {
    /// Where the draft dose sits; nil when no draft dose may be drawn.
    let draftAt: Int64?
    /// Where the plotted horizon starts.
    let startEpochSec: Int64
    /// The present bundle's own day supports the baseline, meals and bedtime.
    let usesTodayContext: Bool
    /// What the preview shows, in words (its accessibility value).
    let summary: String

    /// Local noon of `day` in `zone`: a neutral horizon start for a date whose time is not chosen yet.
    private static func noon(_ day: PkLocalDate, _ zone: TimeZone) -> Int64 {
        PkZone.timeZone(zone).epochSec(ofLocalSeconds: day.epochDay * 86_400 + 43_200)
    }

    private static func at(_ instant: GoosePastInstant, today: Bool) -> GooseDosePreviewPlan {
        GooseDosePreviewPlan(draftAt: instant.epochSec, startEpochSec: instant.epochSec, usesTodayContext: today,
                             summary: "Preview of this dose at \(GooseEntryTime.clock(instant.hour, instant.minute)) on "
                                + "\(GooseFormat.fullDay(instant.day)) (\(GooseEntryTime.offsetLabel(instant.offsetSec)))")
    }

    private static func none(_ day: PkLocalDate, start: Int64, today: Bool) -> GooseDosePreviewPlan {
        GooseDosePreviewPlan(draftAt: nil, startEpochSec: start, usesTodayContext: today,
                             summary: "No preview of this dose until a valid time is chosen on \(GooseFormat.fullDay(day))")
    }

    /// The demo scenario, which stamps its own now.
    static func demo(nowSec: Int64) -> GooseDosePreviewPlan {
        GooseDosePreviewPlan(draftAt: nowSec, startEpochSec: nowSec, usesTodayContext: true, summary: "Preview of this dose now")
    }

    /// The Doses past-day sheet (#308): only the picked instant, with no present-day context.
    static func pastDay(_ day: PkLocalDate, instant: GoosePastInstant?, zone: TimeZone) -> GooseDosePreviewPlan {
        instant.map { at($0, today: false) } ?? none(day, start: noon(day, zone), today: false)
    }

    /// The present sheet's Taken choice at `now`.
    static func present(_ taken: GooseTakenChoice, mode: GooseDataMode, zone: TimeZone, now: Date,
                        currentZone: TimeZone? = nil, today overrideToday: PkLocalDate? = nil) -> GooseDosePreviewPlan {
        let nowSec = Int64(now.timeIntervalSince1970)
        let today = overrideToday ?? GooseStoreCoordinator.calendarDay(mode, now: now, in: zone)
        let onToday = taken.day == today
        let start = onToday ? nowSec : noon(taken.day, zone)
        if taken.refusal(mode: mode, zone: zone, now: now, currentZone: currentZone, today: overrideToday) != nil {
            return none(taken.day, start: start, today: onToday)
        }
        if taken.usesNow(today: today) {
            return GooseDosePreviewPlan(draftAt: nowSec, startEpochSec: nowSec, usesTodayContext: true,
                                        summary: "Preview of this dose now, on \(GooseFormat.fullDay(today))")
        }
        guard let instant = taken.instant(today: today, zone: zone, now: now) else { return none(taken.day, start: start, today: onToday) }
        return at(instant, today: onToday)
    }
}
