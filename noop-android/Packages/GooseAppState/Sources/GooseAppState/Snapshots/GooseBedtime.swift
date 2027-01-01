import Foundation
import GooseBiohack
import struct StrandAnalytics.GooseInstant
import StrandCore

/// When the user goes to bed at the end of a 04:00 day: the moment behind every "at bed". Both phones ask this and none has a bedtime of
/// its own, so the same person has the same level at bed on both.
///
/// It is, in this order,
/// 1. the one the user set for that night: logged for the day, else the bed-by of the sleep planner,
/// 2. the usual one of the last 14 nights that were recorded,
/// 3. 23:00, which is said to be assumed.
///
/// One from the day's local 16:00 through its `04:00` close is a bedtime of that day. Another one is put aside. All of these hours are
/// read on the wall clock, so on a day that the clocks change they shift with it.
public struct GooseBedtime: Codable, Sendable, Hashable {
    public enum Source: String, Codable, Sendable { case planned, usual, assumed }

    private static let daySeconds: Int64 = 86_400

    public let epochSec: Int64
    public let source: Source
    /// Where it is from, to stand beside a figure at bedtime: `Planned bedtime`, `Usual bedtime, from 12 nights`, `23:00 assumed`.
    public let words: String

    /// Nil when nobody planned it and too few nights are known.
    public var known: Int64? { source == .assumed ? nil : epochSec }

    /// `nightStarts` are the starts of the nights before (`CoreBedtime.starts`).
    public static func resolve(windowStart: Int64, windowEnd: Int64, zone: PkZone, logged: Int64? = nil, planned: Int64? = nil,
                               nightStarts: [Int64] = []) -> GooseBedtime {
        let evening = DoseDueSlots.localHour(16, ofDayAt: windowStart, zone: zone)
        func ofTheDay(_ moment: Int64?) -> Int64? { moment.flatMap { (evening...windowEnd).contains($0) ? $0 : nil } }
        if let given = ofTheDay(logged) ?? ofTheDay(planned) {
            return GooseBedtime(epochSec: given, source: .planned, words: GooseFormatter.bedtimeFrom(usualOfNights: nil))
        }
        let clocks = nightStarts.map { zone.localSeconds(atEpoch: $0) % daySeconds }
        let day = PkLocalDate(epochSec: windowStart, zone: zone)
        if let usual = ofTheDay(CoreBedtime.usual(clocks).map { DoseDueSlots.instant(ofLocalSecond: $0, onDay: day, zone: zone) }) {
            return GooseBedtime(epochSec: usual, source: .usual, words: GooseFormatter.bedtimeFrom(usualOfNights: clocks.count))
        }
        let assumed = DoseDueSlots.localHour(23, ofDayAt: windowStart, zone: zone)
        let time = GooseReadout(parts: [GooseReadoutPart(number: GooseFormatter.time(assumed, zone: zone))])
        return GooseBedtime(epochSec: assumed, source: .assumed, words: GooseFormatter.assumed(time).text)
    }

    /// The one at the end of `day`. `logged` is that day's in the journal (`MetabolicDayLog.bedtimeEpochSec`), and `planned` the bed-by the
    /// sleep planner shows. The nights are only read when there is neither. Throws when they could not be.
    public static func read(on day: PkLocalDate, zone: PkZone, logged: Int64?, planned: Int64?, reader: StoreReader) async throws -> GooseBedtime {
        let window = DoseDueSlots.logicalDayWindow(day, zone: zone)
        let given = resolve(windowStart: window.start, windowEnd: window.end, zone: zone, logged: logged, planned: planned)
        if given.source == .planned { return given }
        return resolve(windowStart: window.start, windowEnd: window.end, zone: zone,
                       nightStarts: try await CoreBedtime.starts(through: day.description, reader: reader))
    }

    public enum PlanValidationError: Error, Equatable, Sendable {
        case invalidWakeMinute(Int)
        case deadlineNotInFuture(Int, now: Int)
        case invalidSleepNeedMinutes(Int)
        case invalidSleepNeedPercentage(Int)
    }

    public enum WakeTarget { case deadline(GooseInstant), nextLocalMinute(Int) }
    public struct SleepNeedMinutes {
        public let value: Int
        public init(validating value: Int) throws {
            guard (1...(24 * 60)).contains(value) else {
                throw PlanValidationError.invalidSleepNeedMinutes(value)
            }
            self.value = value
        }
    }
    public enum SleepNeedTier { case full, percentage(Int) }

    /// Resolve both bed-by and wake instants for an explicit wake deadline or next local wake minute,
    /// applying sleep-need tier rounding once without any undecided SLEEP-033 workload coefficient.
    public static func bedBy(wake: WakeTarget, need: SleepNeedMinutes, tier: SleepNeedTier, now: GooseInstant, zone: PkZone) throws -> (bed: GooseInstant, wake: GooseInstant) {
        let effectiveNeedMinutes: Int
        switch tier {
        case .full:
            effectiveNeedMinutes = need.value
        case .percentage(let pct):
            guard (1...200).contains(pct) else {
                throw PlanValidationError.invalidSleepNeedPercentage(pct)
            }
            effectiveNeedMinutes = Int((Double(need.value * pct) / 100.0).rounded())
        }

        let nowSec = Int64(now.epochSeconds)
        let wakeEpochSec: Int64
        switch wake {
        case .deadline(let deadline):
            guard deadline.epochSeconds > now.epochSeconds else {
                throw PlanValidationError.deadlineNotInFuture(deadline.epochSeconds, now: now.epochSeconds)
            }
            wakeEpochSec = Int64(deadline.epochSeconds)
        case .nextLocalMinute(let wakeMinute):
            guard (0..<1_440).contains(wakeMinute) else {
                throw PlanValidationError.invalidWakeMinute(wakeMinute)
            }
            let today = PkLocalDate(epochSec: nowSec, zone: zone)
            let localOffset = Int64(wakeMinute) * 60
            let todayWake = zone.epochSec(ofLocalSeconds: today.epochDay * daySeconds + localOffset)
            wakeEpochSec = todayWake > nowSec
                ? todayWake
                : zone.epochSec(ofLocalSeconds: today.plusDays(1).epochDay * daySeconds + localOffset)
        }

        let bedEpochSec = wakeEpochSec - Int64(effectiveNeedMinutes) * 60
        let bedInstant = try GooseInstant(validatingEpochSeconds: Int(bedEpochSec))
        let wakeInstant = try GooseInstant(validatingEpochSeconds: Int(wakeEpochSec))
        return (bed: bedInstant, wake: wakeInstant)
    }

    /// The bed-by for the next time the clock shows `wakeMinute` after `nowSec`: that moment less what tonight needs. It is the
    /// planner's, and a plan only once the user chose that wake time.
    public static func bedBy(wakeMinute: Int, needMinutes: Double, nowSec: Int64, zone: PkZone) -> Int64 {
        let wholeMinutes = needMinutes.isFinite ? Int(needMinutes.rounded()) : 0
        if (0..<1_440).contains(wakeMinute),
           let need = try? SleepNeedMinutes(validating: wholeMinutes),
           let now = try? GooseInstant(validatingEpochSeconds: Int(clamping: nowSec)),
           let resolved = try? bedBy(wake: .nextLocalMinute(wakeMinute), need: need, tier: .full, now: now, zone: zone) {
            if Double(wholeMinutes) == needMinutes {
                return Int64(resolved.bed.epochSeconds)
            }
            return Int64(resolved.wake.epochSeconds) - Int64((needMinutes * 60).rounded())
        }
        let today = PkLocalDate(epochSec: nowSec, zone: zone)
        func wake(_ day: PkLocalDate) -> Int64 { zone.epochSec(ofLocalSeconds: day.epochDay * daySeconds + Int64(wakeMinute) * 60) }
        let next = wake(today) > nowSec ? wake(today) : wake(today.plusDays(1))
        return next - Int64((needMinutes * 60).rounded())
    }
}

extension GooseBedtime.WakeTarget: Equatable, Sendable {}
extension GooseBedtime.SleepNeedMinutes: Equatable, Hashable, Sendable {}
extension GooseBedtime.SleepNeedTier: Equatable, Sendable {}

extension GooseBedtime {
    /// The phone leads an explicitly planned bedtime by 45 elapsed minutes. Never replay a missed nudge.
    public static func reminder(at planned: Int64?, now: Int64) -> Int64? {
        guard let planned, planned > 2_700, planned - 2_700 > now else { return nil }
        return planned - 2_700
    }
}

/// The same open slot and inventory decision for Today, Journal and reminder reconciliation.
public struct DueNowRead: Identifiable, Equatable, Sendable {
    public enum Vial: Equatable, Sendable { case lot(String), noVial }
    public let item: GooseDueGroupSummary.Item
    public let slot: GooseDueCheckIn
    /// The vials that can give it now, the one to use first on top. Empty for a dose that is not injected.
    public let usable: [DueDoseLot]
    public let phase: DoseSlotPhase
    public let snoozedUntil: Int64?

    public var id: String { slot.slotKey }
    public var isInjected: Bool { InjectionSiteRotationAdvisor.requiresRotation(route: item.route) || item.route == .ivBolus }
    public var amount: GooseReadout { GooseFormatter.amount(item.amount, unit: item.unit) }
    /// The dose as a sentence names it: `250 µg BPC-157`.
    public var words: String { GooseFormatter.dose(amount, compound: item.compoundName) }


    public init(item: GooseDueGroupSummary.Item, slot: GooseDueCheckIn, usable: [DueDoseLot], phase: DoseSlotPhase, snoozedUntil: Int64?) {
        self.item = item
        self.slot = slot
        self.usable = usable
        self.phase = phase
        self.snoozedUntil = snoozedUntil
    }

    public func vial(_ choice: Vial?) -> DueDoseLot? {
        switch choice {
        case .noVial?: return nil
        case .lot(let id)?: if let lot = usable.first(where: { $0.lotId == id }) { return lot }
        case nil: break
        }
        return DoseDueSlots.drawLot(among: usable)
    }

    public func needsVial(_ choice: Vial?) -> Bool {
        choice != .noVial && usable.count > 1 && vial(choice) == nil
    }
}

extension TodaySnapshot {
    public func dueNow(atSec: Int64, zone: PkZone, state: DoseDueState?, vials: [InventoryLot], vialPresets: [PkPreset],
                       dueSnoozes: [String: Int64]) -> [DueNowRead] {
        let slots = Dictionary(dueCheckIns.map { ($0.slotKey, $0) }, uniquingKeysWith: { first, _ in first })
        let counted = Dictionary((state?.dayIso == dayIso ? state?.due ?? [] : []).map { ($0.slotKey, $0.usableLots) }, uniquingKeysWith: { first, _ in first })
        return dueGroups.flatMap(\.items).compactMap { item -> DueNowRead? in
            guard let slot = slots[item.slotKey] else { return nil }
            let phase = slot.phase(nowEpochSec: atSec)
            guard phase != .comingUp else { return nil }
            let usable = counted[item.slotKey] ?? DoseDueSlots.usableLots(
                compoundId: item.compoundId, quantity: DoseQuantity(item.amount, item.unit), route: item.route, lots: vials,
                presets: vialPresets, atSec: atSec, zone: zone)
            return DueNowRead(item: item, slot: slot, usable: usable, phase: phase, snoozedUntil: dueSnoozes[item.slotKey].flatMap { $0 > atSec ? $0 : nil })
        }
        .sorted { ($0.slot.scheduledEpochSec, $0.item.compoundName) < ($1.slot.scheduledEpochSec, $1.item.compoundName) }
    }
}
