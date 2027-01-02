import Foundation

/// A vial as it is being typed, on either phone's form. Every field is what the user has entered so far, so each is optional and
/// nothing is filled in here: the answer (`VialDraftAnswer`) says what follows from it.
public struct VialDraft: Codable, Sendable, Hashable {
    /// The vial being corrected. Nil for a new one.
    public var vialId: String?
    public var compoundId: String?
    /// The name typed. Nil leaves the one the vial has, or the next free mark for a new one.
    public var name: String?
    /// What the full vial holds, in `unit`.
    public var amount: Double?
    /// mg, µg, g or IU. Nil takes the one the vial has, else the compound's own.
    public var unit: DoseUnit?
    /// The water it was mixed with. Nil or 0 is a vial that is not mixed: it has no strength and no draw.
    public var diluentMl: Double?
    /// What the user says is left in it now, counted by hand. Nil leaves the count as it stands.
    public var leftByHand: Double?
    /// The dose this vial is for. Nil takes the one its program asks for, else the one it was saved with.
    public var dose: Double?
    /// The dose's unit. The form has its own menu for it, so it is given beside the number.
    public var doseUnit: DoseUnit?
    /// The day it was mixed, `2026-12-18`. Nil is today for a new vial, and the stored day for a saved one.
    public var mixedDayIso: String?
    /// How many days it is good for after that day.
    public var useWithinDays: Int?

    public init(vialId: String? = nil, compoundId: String? = nil, name: String? = nil, amount: Double? = nil, unit: DoseUnit? = nil,
                diluentMl: Double? = nil, leftByHand: Double? = nil, dose: Double? = nil, doseUnit: DoseUnit? = nil,
                mixedDayIso: String? = nil, useWithinDays: Int? = nil) {
        self.vialId = vialId
        self.compoundId = compoundId
        self.name = name
        self.amount = amount
        self.unit = unit
        self.diluentMl = diluentMl
        self.leftByHand = leftByHand
        self.dose = dose
        self.doseUnit = doseUnit
        self.mixedDayIso = mixedDayIso
        self.useWithinDays = useWithinDays
    }
}

/// What the core says about a vial that is being typed (`BiohackStore.vialDraft`). Every figure of the form comes from here, and the
/// words from `GooseFormatter`, so both phones say the same about the same draft.
public struct VialDraftAnswer: Codable, Sendable, Hashable {
    /// What is asked before the save, when something about it is unusual. The form shows the question; the core says which.
    public enum Ask: String, Codable, Sendable, CaseIterable {
        case none
        /// The strength is far from the last vial's of this compound (`GooseFormatter.strengthQuestion`).
        case farStrength
        /// The amount typed is what is left, not what the full vial held (`GooseFormatter.fullVialQuestion`).
        case amountIsWhatIsLeft
    }

    /// Why a figure is missing. The form says it with the words it has for each.
    public enum Missing: String, Codable, Sendable, CaseIterable {
        case compound, amount, water, dose
    }

    /// Where the dose this vial draws comes from.
    public enum DoseFrom: String, Codable, Sendable, CaseIterable {
        /// A running program of this compound. `program` says which, and `programCount` how many ask for it.
        case program
        /// Typed on this form.
        case own
        /// The dose the vial was saved with.
        case saved
        case none
    }

    /// The program whose dose the vial draws, when there is one.
    public struct Program: Codable, Sendable, Hashable {
        public let scheduleId: String
        public let programId: String?
        /// What the step is called, when the program has steps.
        public let stepLabel: String?
        public init(scheduleId: String, programId: String?, stepLabel: String?) {
            (self.scheduleId, self.programId, self.stepLabel) = (scheduleId, programId, stepLabel)
        }
    }

    /// The vial this one is compared with: the last one of the same compound.
    public struct Compare: Codable, Sendable, Hashable {
        public let vialId: String
        public let name: String
        public let strengthPerMl: Double
        public let strengthUnit: DoseUnit
        /// The same dose from that vial, in syringe units. Nil when it cannot give it.
        public let unitsPerDose: Double?
        public init(vialId: String, name: String, strengthPerMl: Double, strengthUnit: DoseUnit, unitsPerDose: Double?) {
            (self.vialId, self.name, self.strengthPerMl, self.strengthUnit, self.unitsPerDose) = (vialId, name, strengthPerMl, strengthUnit, unitsPerDose)
        }
    }

    /// The name it will be saved under: the one typed, the one it has, or the next free mark (`Vial E`).
    public let name: String
    /// The vial that already has the typed name, when another one does. The name is not refused here: the save is.
    public let nameTakenBy: String?
    public let compoundId: String?
    /// The unit the vial is kept in.
    public let unit: DoseUnit
    /// What the full vial holds, as typed.
    public let amount: Double?
    /// What is in it now. For a saved vial whose amount changed, the amount less what was already drawn.
    public let left: Double?
    /// What was already drawn from it. 0 for a new vial.
    public let drawn: Double
    /// What was left before this edit, when it differs from `left`.
    public let leftBefore: Double?
    /// The least the amount field takes, which is what was drawn. Nil while the amount is above it.
    public let leastAmount: Double?
    public let strengthPerMl: Double?
    /// The dose it draws, in the unit it is dosed in. `DoseQuantity` is not a record on the wire, so it is given as its two parts.
    public let doseAmount: Double?
    public let doseUnit: DoseUnit?
    public var dose: DoseQuantity? { doseAmount.flatMap { amount in doseUnit.map { DoseQuantity(amount, $0) } } }
    public let doseFrom: DoseFrom
    public let program: Program?
    /// How many running programs of this compound ask for a dose.
    public let programCount: Int
    /// That dose from this vial: units and mL. Nil without a strength or a dose.
    public let draw: PendingSyringeDraw?
    /// How many doses it still gives, and what stops it there.
    public let dosesLeft: DosesLeft?
    public let mixedDayIso: String?
    public let lastDayIso: String?
    public let useWithinDays: Int
    public let compareWith: Compare?
    public let ask: Ask
    /// What is not known yet, and so is not answered.
    public let missing: [Missing]
    /// How many stored schedules could not be read (`BiohackStore.readableSchedules`).
    public let unreadableScheduleCount: Int
    /// How many entries of the journal overall cannot be read (`BiohackStore.leftOutRows`).
    public let leftOutRows: Int

    public init(name: String, nameTakenBy: String?, compoundId: String?, unit: DoseUnit, amount: Double?, left: Double?,
                drawn: Double, leftBefore: Double?, leastAmount: Double?, strengthPerMl: Double?, doseAmount: Double?,
                doseUnit: DoseUnit?, doseFrom: DoseFrom, program: Program?, programCount: Int, draw: PendingSyringeDraw?,
                dosesLeft: DosesLeft?, mixedDayIso: String?, lastDayIso: String?, useWithinDays: Int,
                compareWith: Compare?, ask: Ask, missing: [Missing],
                unreadableScheduleCount: Int = 0, leftOutRows: Int = 0) {
        self.name = name
        self.nameTakenBy = nameTakenBy
        self.compoundId = compoundId
        self.unit = unit
        self.amount = amount
        self.left = left
        self.drawn = drawn
        self.leftBefore = leftBefore
        self.leastAmount = leastAmount
        self.strengthPerMl = strengthPerMl
        self.doseAmount = doseAmount
        self.doseUnit = doseUnit
        self.doseFrom = doseFrom
        self.program = program
        self.programCount = programCount
        self.draw = draw
        self.dosesLeft = dosesLeft
        self.mixedDayIso = mixedDayIso
        self.lastDayIso = lastDayIso
        self.useWithinDays = useWithinDays
        self.compareWith = compareWith
        self.ask = ask
        self.missing = missing
        self.unreadableScheduleCount = unreadableScheduleCount
        self.leftOutRows = leftOutRows
    }
}

/// The figures the user saw and the journal revision they came from. A change of time
/// alone is harmless when the core still gives exactly the same answer.
public struct VialConfirmation: Codable, Sendable {
    public let answer: VialDraftAnswer
    public let revision: UInt64

    public init(answer: VialDraftAnswer, revision: UInt64) {
        self.answer = answer
        self.revision = revision
    }

    public enum Refusal: String, LocalizedError, CustomStringConvertible {
        case stale

        // JNI uses the stable store code. The native form reads the localized explanation.
        public var description: String { rawValue }

        public var errorDescription: String? {
            "The vial preview changed. Check the updated details and save again."
        }
    }

    func check(_ current: VialDraftAnswer, revision: UInt64) throws {
        guard self.revision == revision, answer == current else { throw Refusal.stale }
    }
}

/// The one answer about a vial that is being typed. Pure: it writes nothing and reads only what it is given, so both phones ask the
/// same question of the same facts (`BiohackStore.vialDraft` hands it the store's rows).
enum VialDraftEngine {
    /// How many days a mixed vial is good for when nobody said.
    static let shelfDaysByDefault = 28
    /// A strength this many times the previous strength, or that fraction of it, is asked about (`dose-entry.md`).
    static let farStrength = 5.0

    /// Case- and whitespace-insensitive vial label key, matching `VialNames`.
    static func nameKey(_ label: String) -> String {
        String(label.lowercasedUS.filter { !$0.isWhitespace })
    }

    static func answer(_ draft: VialDraft, lots: [InventoryLot], presets: [PkPreset], schedules: [DoseSchedule],
                              history: SupplyHistory, compounds: [PkCompoundSpec], nextName: String, nowEpochSec: Int64,
                              zone: PkZone, takenNames: [String: String] = [:], unreadableScheduleCount: Int = 0,
                              leftOutRows: Int = 0) throws -> VialDraftAnswer {
        let saved = draft.vialId.flatMap { id in lots.first { $0.id == id } }
        let compoundId = draft.compoundId ?? saved?.compoundId
        let spec = compoundId.flatMap { BiohackStoreValidation.resolveCompoundSpec($0, compounds) }
        let savedUnit = saved.flatMap { DoseUnit(code: $0.unitLabel) }
        let unit = draft.unit ?? savedUnit ?? spec?.unitFamily.canonicalUnit ?? .mg
        let name = draft.name?.kotlinTrimmed.nilWhenBlank ?? saved?.label ?? nextName
        let candidateKey = Self.nameKey(name)
        let takenByLot = lots.first { $0.id != saved?.id && $0.deletedAtEpochSec == nil && Self.nameKey($0.label) == candidateKey }
        let takenByRecord = takenNames.first { $0.value != saved?.id && Self.nameKey($0.key) == candidateKey }.map { entry in
            lots.first { $0.id == entry.value }?.label ?? entry.key
        }
        let nameTakenBy = takenByLot?.label ?? takenByRecord

        func inCurrentUnit(_ value: Double, from sourceUnit: DoseUnit?) -> Double {
            guard let sourceUnit, sourceUnit != unit, sourceUnit.family == unit.family else { return value }
            return DoseQuantity(value, sourceUnit).toCanonical() / unit.toCanonicalFactor
        }
        let savedInitial = saved.map { inCurrentUnit($0.initialAmount, from: savedUnit) }
        let savedRemaining = saved.map { inCurrentUnit($0.remainingAmount, from: savedUnit) }
        let drawn = saved.map { lot -> Double in
            guard let savedUnit, savedUnit != unit, savedUnit.family == unit.family else {
                return max(0, lot.initialAmount - lot.remainingAmount)
            }
            let drawnCanonical = max(0, DoseQuantity(lot.initialAmount, savedUnit).toCanonical()
                                        - DoseQuantity(lot.remainingAmount, savedUnit).toCanonical())
            return drawnCanonical / unit.toCanonicalFactor
        } ?? 0
        let toleranceInUnit: Double = {
            guard let savedUnit, savedUnit != unit, savedUnit.family == unit.family else { return VialRule.tolerance }
            return VialRule.tolerance * (savedUnit.toCanonicalFactor / unit.toCanonicalFactor)
        }()
        let amount = draft.amount ?? savedInitial
        // What is left: counted by hand, else the full amount less what was drawn. A new vial is full.
        let left = draft.leftByHand ?? amount.map { max(0, $0 - drawn) }
        let rawWater = draft.diluentMl ?? saved?.diluentMl
        let water = rawWater.flatMap { $0.isFinite && $0 > 0 ? $0 : nil }
        let strength = amount.flatMap { full -> VialStrength? in
            guard full > 0, let water else { return nil }
            return VialStrength(DoseQuantity(full, unit), inMilliliters: water)
        }

        // The dose: the one typed, else the one a running program asks for, else the one the vial was saved with.
        let key = compoundId.map(BiohackStoreValidation.normalizeCompoundKey)
        let running = schedules.filter { schedule in
            schedule.active && !schedule.steps.isEmpty && BiohackStoreValidation.normalizeCompoundKey(schedule.compoundId) == key
        }
        let today = DoseDueSlots.logicalDay(nowSec: nowEpochSec, zone: zone)
        let asked: [(schedule: DoseSchedule, step: TitrationStep)] = running.compactMap { schedule in
            ScheduleProgress(schedule: schedule, doses: history.doses.filter { $0.takenAtEpochSec <= nowEpochSec }, zone: zone)
                .dosingStep(on: today).map { (schedule, $0) }
        }
        var dose: DoseQuantity?
        var from = VialDraftAnswer.DoseFrom.none
        var program: VialDraftAnswer.Program?
        if let typed = draft.dose, typed.isFinite, typed > 0 {
            dose = DoseQuantity(typed, draft.doseUnit ?? unit)
            from = .own
        } else if let first = asked.first {
            dose = first.step.doseQuantity
            from = .program
            program = VialDraftAnswer.Program(scheduleId: first.schedule.id, programId: first.schedule.programId,
                                              stepLabel: first.schedule.steps.count > 1 ? first.step.shownLabel : nil)
        } else if let own = saved.flatMap({ lot in VialRule.ownPreset(of: lot, in: presets).first }) {
            dose = DoseQuantity(own.defaultCountOrDose, own.unit)
            from = .saved
        }

        let savedMixedDay = saved?.reconstitutedAtEpochSec.map { DoseDueSlots.logicalDay(nowSec: $0, zone: zone) }
        let isDryVial = water == nil && (saved != nil || (amount ?? 0) > 0)
        let mixedDay: PkLocalDate? = isDryVial
            ? nil
            : (draft.mixedDayIso.flatMap(PkLocalDate.init(iso:)) ?? savedMixedDay ?? today)
        let days = draft.useWithinDays ?? saved.flatMap { lot in
            savedMixedDay.flatMap { mixed in
                VialRule.lastDay(of: lot, zone: zone).map { Int($0.epochDay - mixed.epochDay) }
            }
        } ?? shelfDaysByDefault
        let lastDay = mixedDay.map { $0.plusDays(Int64(max(0, days))) }

        // The doses left, counted on the vial as it is typed: a saved one with its own id, a new one as it would be saved.
        var dosesLeft: DosesLeft?
        if let compoundId, !compoundId.isKotlinBlank, let amount, amount > 0, let left {
            let presetId = saved?.presetId ?? "draft-preset"
            let mixedAt = mixedDay.map { day -> Int64 in
                if let savedMixed = saved?.reconstitutedAtEpochSec,
                   DoseDueSlots.logicalDay(nowSec: savedMixed, zone: zone) == day {
                    return savedMixed
                }
                return DoseDueSlots.logicalDayWindow(day, zone: zone).start
            }
            let asTyped = try InventoryLot(
                id: saved?.id ?? "draft", compoundId: compoundId, presetId: presetId, label: name,
                mode: saved?.mode ?? .vialReconstitution, initialAmount: amount, remainingAmount: left, lowThreshold: 0,
                unitLabel: unit.symbol, vialMg: unit.family == .mass ? DoseQuantity(amount, unit).toCanonical() : nil,
                diluentMl: water, reconstitutedAtEpochSec: mixedAt,
                expiresAtEpochSec: lastDay.map { DoseDueSlots.logicalDayWindow($0, zone: zone).end - 1 },
                isActiveDraw: true, updatedAtEpochSec: nowEpochSec, lastDayIso: lastDay?.description)
            // Its own dose is what the form holds, so the count follows the typed vial and not the saved preset.
            let own = try dose.map { [try PkPreset(id: presetId, compoundId: asTyped.compoundId, label: name,
                                                   mode: .vialReconstitution, defaultCountOrDose: $0.amount, unit: $0.unit)] } ?? []
            dosesLeft = try LotSupplyEvaluator.supply(lot: asTyped, presets: own,
                                                      schedules: from == .program ? running : [],
                                                      history: history, nowEpochSec: nowEpochSec, zone: zone).dosesLeft
        }

        // An edited vial with a stored strength is compared with itself before this change; a new or previously unmixed vial
        // is compared with the last mixed vial of the same compound.
        let lastMixed = lots.filter { lot in
            lot.id != saved?.id && lot.deletedAtEpochSec == nil
                && BiohackStoreValidation.normalizeCompoundKey(lot.compoundId) == key && lot.strength != nil
        }.max { ($0.reconstitutedAtEpochSec ?? 0, $0.updatedAtEpochSec) < ($1.reconstitutedAtEpochSec ?? 0, $1.updatedAtEpochSec) }
        let compareLot = (saved?.strength != nil ? saved : nil) ?? lastMixed
        let compare = compareLot.flatMap { lot -> VialDraftAnswer.Compare? in
            guard let its = lot.strength else { return nil }
            return VialDraftAnswer.Compare(vialId: lot.id, name: lot.label, strengthPerMl: its.perMl, strengthUnit: its.unit,
                                           unitsPerDose: dose.flatMap { PendingSyringeDraw($0, from: lot)?.units })
        }

        var ask = VialDraftAnswer.Ask.none
        if let compare, let strength, compare.strengthUnit.family == strength.unit.family {
            let nowPerMl = DoseQuantity(strength.perMl, strength.unit).toCanonical()
            let wasPerMl = DoseQuantity(compare.strengthPerMl, compare.strengthUnit).toCanonical()
            if nowPerMl > 0, wasPerMl > 0 {
                let times = nowPerMl > wasPerMl ? nowPerMl / wasPerMl : wasPerMl / nowPerMl
                if times + VialRule.tolerance >= farStrength { ask = .farStrength }
            }
        }
        // The amount typed is exactly what is left of a vial that has given doses: it is the amount of the full vial that is asked for.
        if ask == .none, let savedRemaining, drawn > toleranceInUnit, let amount,
           abs(amount - savedRemaining) <= toleranceInUnit, draft.leftByHand == nil {
            ask = .amountIsWhatIsLeft
        }

        var missing: [VialDraftAnswer.Missing] = []
        if compoundId == nil { missing.append(.compound) }
        if amount == nil || amount == 0 { missing.append(.amount) }
        if water == nil { missing.append(.water) }
        if dose == nil { missing.append(.dose) }

        return VialDraftAnswer(
            name: name, nameTakenBy: nameTakenBy, compoundId: compoundId, unit: unit, amount: amount, left: left, drawn: drawn,
            leftBefore: savedRemaining.flatMap { left == nil || abs($0 - (left ?? 0)) <= toleranceInUnit ? nil : $0 },
            leastAmount: amount.flatMap { $0 + toleranceInUnit < drawn ? drawn : nil },
            strengthPerMl: strength?.perMl, doseAmount: dose?.amount, doseUnit: dose?.unit, doseFrom: from, program: program, programCount: asked.count,
            draw: dose.flatMap { quantity in strength.flatMap { PendingSyringeDraw(quantity, strength: $0, lotId: saved?.id ?? "", lotLabel: name) } },
            dosesLeft: dosesLeft, mixedDayIso: mixedDay?.description, lastDayIso: lastDay?.description, useWithinDays: days,
            compareWith: compare, ask: ask, missing: missing,
            unreadableScheduleCount: unreadableScheduleCount, leftOutRows: leftOutRows)
    }
}

extension String {
    var nilWhenBlank: String? { isKotlinBlank ? nil : self }
}
