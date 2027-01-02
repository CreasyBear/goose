import Foundation

// `DoseSupplyEffect.kt`: a supply can give only what is in it when the dose is saved.

/// What a debit can take without driving the balance below zero (`balance - max(balance - requested, 0)`, NaN-preserving).
func appliedDoseDebit(balance: Double, requested: Double) -> Double {
    balance - (balance - requested).coerceAtLeast(0.0)
}

/// What stops a vial.
public enum DosesLeftLimit: String, Codable, Sendable, CaseIterable {
    /// After these doses it is empty, or holds less than one more.
    case amount
    /// Its last day comes first.
    case useBy
    /// Its last day is over, so it gives none.
    case expired
}

/// How many doses a vial still gives, and what stops it there. `GooseFormatter.dosesLeft` says both.
public struct DosesLeft: Codable, Sendable, Hashable {
    public let count: Int
    public let limit: DosesLeftLimit
    /// The vial's last day, when that is what stops it. Nil when the amount does.
    public let useByIso: String?

    public init(count: Int, limit: DosesLeftLimit, useByIso: String? = nil) {
        self.count = count
        self.limit = limit
        self.useByIso = useByIso
    }
}

/// A running program that draws on a vial, with the dose it is at and what that is on the syringe.
public struct VialProgramDose: Sendable, Hashable {
    public let scheduleId: String
    public let programId: String?
    public let dose: DoseQuantity
    /// Nil while the vial has no strength, and when it cannot measure the dose.
    public let draw: PendingSyringeDraw?
}

/// What a page says about one vial.
public struct VialSupply: Sendable, Hashable {
    /// Every running program of its compound, the one whose dose comes next on top. A page that shows units names the program or the dose
    /// they are for, because two programs of one compound can ask for two doses.
    public let programs: [VialProgramDose]
    /// The dose its draw is for: that of the program on top. With no program it is the dose in the vial's own form.
    /// Nil when there is neither, and then no dose is guessed from another vial.
    public let dose: DoseQuantity?
    /// That dose from this vial. Nil while the vial has no strength.
    public let draw: PendingSyringeDraw?
    /// How many more doses it gives, those of every running program together. Nil when there is no dose to count, or the vial cannot
    /// measure it.
    public let dosesLeft: DosesLeft?

    /// Whether `dose` and `draw` are those of every running program, so that they can stand without a name beside them.
    public var isOneDose: Bool { programs.allSatisfy { $0.dose.isSameAmount(as: programs[0].dose) } }
}

/// What counting the doses left needs from the journal (`BiohackStore.supplyHistory`).
public struct SupplyHistory: Sendable, Hashable {
    /// The doses a titration counts its steps by, and those of the last days, so that a dose due today is not counted once more
    /// after it was taken.
    public let doses: [ScheduleDose]
    public let skippedSlotKeys: Set<String>

    public init(doses: [ScheduleDose], skippedSlotKeys: Set<String> = []) {
        self.doses = doses
        self.skippedSlotKeys = skippedSlotKeys
    }
}

extension BiohackStore {
    public func supplyHistory(_ schedules: [DoseSchedule], nowEpochSec: Int64, zone: PkZone) throws -> SupplyHistory {
        let recent = try dosesForWindow(startEpochSec: nowEpochSec - DoseDueSlots.evidenceDays * DoseDueSlots.daySeconds,
                                        endEpochSec: nowEpochSec)
        let ids = Set(recent.map(\.id))
        let earlier = try titrationDoses(schedules).filter { $0.takenAtEpochSec <= nowEpochSec && !ids.contains($0.id) }
        return SupplyHistory(doses: (earlier + recent).map(ScheduleDose.init),
                             skippedSlotKeys: DoseDueSlots.skippedSlotKeys(try listFoodSuppressions(), schedules: schedules, zone: zone))
    }
}

public enum LotSupplyEvaluator {
    /// Without the logged doses a titration that waits for them reads as still on its first step. Pass them where one can.
    public static func evaluate(
        lot: InventoryLot,
        presets: [PkPreset],
        schedules: [DoseSchedule],
        nowEpochSec: Int64,
        zone: PkZone,
        horizonDays: Int = 180
    ) throws -> LotSupplyStatus {
        try evaluate(lot: lot, presets: presets, schedules: schedules, doses: [], nowEpochSec: nowEpochSec, zone: zone,
                     horizonDays: horizonDays)
    }

    /// How a lot stands: the draw of its dose, the doses left in it (`supply`), and the day it runs out as the same doses to come
    /// draw on it, those of every program of its compound. `doses` are those logged since the schedule started and in the last
    /// days (`BiohackStore.supplyHistory`).
    public static func evaluate(
        lot: InventoryLot,
        presets: [PkPreset],
        schedules: [DoseSchedule],
        doses: [ScheduleDose],
        nowEpochSec: Int64,
        zone: PkZone,
        horizonDays: Int = 180,
        skippedSlotKeys: Set<String> = []
    ) throws -> LotSupplyStatus {
        let isEmpty = lot.remainingAmount <= 1e-9
        let isExpired = VialRule.hasExpired(lot, atSec: nowEpochSec, zone: zone)
        let isLow = lot.isLowSupply || isEmpty
        let stands = try Self.supply(lot: lot, presets: presets, schedules: schedules,
                                     history: SupplyHistory(doses: doses, skippedSlotKeys: skippedSlotKeys), nowEpochSec: nowEpochSec,
                                     zone: zone, horizonDays: horizonDays)

        var depletionDayIso: String?
        if !isEmpty {
            var left = lot.remainingAmount
            let toCome = try dosesToCome(programs(on: lot, schedules, nowEpochSec: nowEpochSec, zone: zone), logged: doses.filter { $0.takenAtEpochSec <= nowEpochSec },
                                         skipped: skippedSlotKeys, nowEpochSec: nowEpochSec,
                                         untilEpochSec: nowEpochSec + Int64(horizonDays) * DoseDueSlots.daySeconds, zone: zone)
            for next in toCome {
                left -= BiohackStoreValidation.lotTake(next.quantity, lot, presets)?.amount ?? 0.0
                if left <= VialRule.tolerance {
                    depletionDayIso = DoseDueSlots.logicalDay(nowSec: next.atSec, zone: zone).description
                    break
                }
            }
        }

        return LotSupplyStatus(
            lot: lot,
            remainingDoses: stands.dosesLeft?.count,
            // This answer has no place for the program they are for. With two doses it gives none, and `supply` gives both.
            u100UnitsPerDose: stands.isOneDose ? stands.draw?.units : nil,
            drawMlPerDose: stands.isOneDose ? stands.draw?.milliliters : nil,
            depletionDayIso: depletionDayIso,
            isExpired: isExpired,
            isLow: isLow,
            isEmpty: isEmpty
        )
    }

    /// The dose a vial's draw is for, that draw, and the doses left. The one count of doses in the app.
    ///
    /// Doses left is the smaller of two counts. One is what the amount holds, taking the doses to come at the step each will be
    /// at: a program that moves from 0.25 to 0.5 mg empties the vial sooner. The other is how many planned doses fall up to the
    /// end of the vial's last day. With no program there is only the first.
    public static func supply(lot: InventoryLot, presets: [PkPreset], schedules: [DoseSchedule], history: SupplyHistory,
                              nowEpochSec: Int64, zone: PkZone, horizonDays: Int = 180) throws -> VialSupply {
        let own = VialRule.ownPreset(of: lot, in: presets)
        let running = programs(on: lot, schedules, nowEpochSec: nowEpochSec, zone: zone)
        let today = DoseDueSlots.logicalDay(nowSec: nowEpochSec, zone: zone)
        let logged = history.doses.filter { $0.takenAtEpochSec <= nowEpochSec }
        var asked: [(nextAtSec: Int64, program: VialProgramDose)] = try running.compactMap { schedule -> (nextAtSec: Int64, program: VialProgramDose)? in
            guard let dose = ScheduleProgress(schedule: schedule, doses: logged, zone: zone).dosingStep(on: today)?.doseQuantity else { return nil }
            let next = running.count == 1 ? nil : try dosesToCome([schedule], logged: logged, skipped: history.skippedSlotKeys, nowEpochSec: nowEpochSec,
                                                                  untilEpochSec: nowEpochSec + Int64(horizonDays) * DoseDueSlots.daySeconds, zone: zone).first
            return (nextAtSec: next?.atSec ?? .max, program: VialProgramDose(
                scheduleId: schedule.id, programId: schedule.programId, dose: dose, draw: PendingSyringeDraw(dose, from: lot)))
        }
        asked.sort { ($0.nextAtSec, $0.program.scheduleId) < ($1.nextAtSec, $1.program.scheduleId) }
        let dose = asked.first?.program.dose ?? own.first?.doseQuantity

        /// What a dose takes out of the vial, in the vial's own unit.
        func take(_ quantity: DoseQuantity?) -> Double? {
            if let quantity, let draw = BiohackStoreValidation.lotDraw(quantity, lot, own) { return draw > 0 ? draw : nil }
            return lot.mode == .capsuleTablet && quantity?.family != .mass ? 1 : nil
        }
        func count() throws -> DosesLeft? {
            let lastDay = VialRule.lastDay(of: lot, zone: zone)
            if let lastDay, today > lastDay { return DosesLeft(count: 0, limit: .expired, useByIso: lastDay.description) }
            guard var last = take(dose) else { return nil }

            let horizon = nowEpochSec + Int64(horizonDays) * DoseDueSlots.daySeconds
            let until = lastDay.map { max(horizon, DoseDueSlots.logicalDayWindow($0, zone: zone).end) } ?? horizon
            let planned = try dosesToCome(running, logged: logged, skipped: history.skippedSlotKeys, nowEpochSec: nowEpochSec,
                                          untilEpochSec: until, zone: zone)
            var left = lot.remainingAmount, byAmount = 0, runsOut = false
            for next in planned {
                guard let draw = take(next.quantity) else { return nil }
                guard left + VialRule.tolerance >= draw else { runsOut = true; break }
                left -= draw
                byAmount += 1
                last = draw
            }
            // Past the last planned dose it is counted on with the same one.
            if !runsOut { byAmount += Int(min(((left + VialRule.tolerance) / last).rounded(.down), 1_000_000)) }
            if let lastDay, !planned.isEmpty {
                let byDate = planned.filter { DoseDueSlots.logicalDay(nowSec: $0.atSec, zone: zone) <= lastDay }.count
                if byDate < byAmount { return DosesLeft(count: byDate, limit: .useBy, useByIso: lastDay.description) }
            }
            return DosesLeft(count: max(0, byAmount), limit: .amount)
        }
        return VialSupply(programs: asked.map(\.program), dose: dose, draw: dose.flatMap { PendingSyringeDraw($0, from: lot) }, dosesLeft: try count())
    }

    /// `usable` with the doses left in each vial that is open. A closed one gives no more, so it has no count.
    package static func counting(_ usable: [DueDoseLot], lots: [InventoryLot], presets: [PkPreset], schedules: [DoseSchedule],
                                history: SupplyHistory, nowEpochSec: Int64, zone: PkZone) throws -> [DueDoseLot] {
        try usable.map { offered in
            guard offered.closedDayIso == nil, let lot = lots.first(where: { $0.id == offered.lotId }) else { return offered }
            var counted = offered
            counted.dosesLeft = try supply(lot: lot, presets: presets, schedules: schedules, history: history, nowEpochSec: nowEpochSec,
                                           zone: zone).dosesLeft
            return counted
        }
    }

    /// The programs that draw on the compound of `lot` and have not ended.
    private static func programs(on lot: InventoryLot, _ schedules: [DoseSchedule], nowEpochSec: Int64, zone: PkZone) -> [DoseSchedule] {
        let key = BiohackStoreValidation.normalizeCompoundKey(lot.compoundId), today = DoseDueSlots.logicalDay(nowSec: nowEpochSec, zone: zone)
        return schedules.filter {
            $0.active && !$0.steps.isEmpty && BiohackStoreValidation.normalizeCompoundKey($0.compoundId) == key
                && (PkHorizonEngine.lastDay(of: $0, zone: zone) ?? today) >= today
        }
    }

    /// The doses `schedules` still ask for, in order: the ones that are due and not taken yet, then the planned ones.
    private static func dosesToCome(_ schedules: [DoseSchedule], logged: [ScheduleDose], skipped: Set<String>, nowEpochSec: Int64,
                                    untilEpochSec: Int64, zone: PkZone) throws -> [(atSec: Int64, quantity: DoseQuantity)] {
        let slots = DoseDueSlots.slots(day: DoseDueSlots.logicalDay(nowSec: nowEpochSec, zone: zone), zone: zone, schedules: schedules,
                                       doses: logged.map(DoseDueSlots.DoseEvidence.init), referenceEpochSec: nowEpochSec)
        var toCome: [(atSec: Int64, quantity: DoseQuantity)] = []
        for schedule in schedules {
            var behind = logged
            let slot = slots.first { $0.schedule.id == schedule.id }
            let isSkipped = slot.map { skipped.contains($0.key) } ?? false
            if let slot, !slot.confirmed, slot.atSec <= nowEpochSec {
                if !isSkipped { toCome.append((atSec: slot.atSec, quantity: slot.step.doseQuantity)) }
                // The plan goes on with the step after this dose. A skipped one is behind it too, but is no dose of its step.
                behind.append(ScheduleDose(
                    compoundId: schedule.compoundId, takenAtEpochSec: slot.atSec, scheduleId: schedule.id, slotKey: slot.key,
                    stepIndex: isSkipped ? nil : slot.step.stepIndex, quantity: isSkipped ? nil : slot.step.doseQuantity))
            }
            toCome += try PkHorizonEngine.plan(schedule: schedule, running: schedules, doses: behind, skippedSlotKeys: skipped,
                                               afterEpochSec: nowEpochSec, untilEpochSec: untilEpochSec, asOfEpochSec: nowEpochSec, zone: zone)
                .planned.map { (atSec: $0.epochSec, quantity: $0.quantity) }
        }
        return toCome.sorted { $0.atSec < $1.atSec }
    }
}
