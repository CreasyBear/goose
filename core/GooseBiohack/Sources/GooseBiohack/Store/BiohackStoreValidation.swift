import Foundation

/// `captureOffsetSeconds` with an injected zone (R6 §1.6 H11: the store never reads the ambient zone).
func captureOffsetSeconds(_ epochSec: Int64, _ zone: PkZone) -> Int { zone.offsetSec(atEpoch: epochSec) }

func stampCaptureOffsetIfMissing(_ event: DoseEvent, _ zone: PkZone) -> DoseEvent {
    guard event.utcOffsetSeconds == nil else { return event }
    var stamped = event
    stamped.utcOffsetSeconds = captureOffsetSeconds(event.takenAtEpochSec, zone)
    return stamped
}

/// Shared persistence validators (Android `BiohackStoreValidation`): strict unit families, distinct `stepIndex`, finite
/// positive thresholds and normalized compound-override keys. D34 B4: every step and spec that enters the
/// store is also run through its Kotlin `init` invariants, because Swift memberwise inits skip them.
public enum BiohackStoreValidation {
    public static func normalizeCompoundKey(_ compoundId: String) -> String { compoundId.kotlinTrimmed.lowercasedUS }

    static func resolveCompoundSpec(_ compoundId: String, _ customCompounds: [PkCompoundSpec]) -> PkCompoundSpec? {
        PkCompoundCatalog.spec(compoundId, customCompounds: customCompounds)
    }

    package static func validateSchedule(_ schedule: DoseSchedule, customCompounds: [PkCompoundSpec] = []) throws -> DoseSchedule {
        for step in schedule.steps { try step.validate() }
        let indices = schedule.steps.map(\.stepIndex)
        try pkRequire(Set(indices).count == indices.count, "DoseSchedule '\(schedule.id)' contains duplicate stepIndex values: \(indices)")
        var families: [UnitFamily] = []
        for f in schedule.steps.map(\.doseQuantity.family) where !families.contains(f) { families.append(f) }
        try pkRequire(families.count == 1, "DoseSchedule '\(schedule.id)' mixes incompatible UnitFamilies across steps: \(families.map(\.rawValue))")
        if let target = resolveCompoundSpec(schedule.compoundId, customCompounds) {
            try pkRequire(families[0] == target.unitFamily,
                          "DoseSchedule '\(schedule.id)' step UnitFamily (\(families[0].rawValue)) does not match '\(target.name)' unitFamily (\(target.unitFamily.rawValue))")
        }
        for step in schedule.steps {
            if let m = step.targetLocalMin {
                try pkRequire((0...1439).contains(m), "TitrationStep \(step.stepIndex) targetLocalMin must be in 0..1439")
            }
        }
        var sorted = schedule
        sorted.steps = BiohackJsonCodec.sortedSteps(schedule.steps)
        return sorted
    }

    static func validateCustomCompound(_ spec: PkCompoundSpec) throws -> PkCompoundSpec {
        try spec.validate()
        if !spec.titrationCadence.isEmpty {
            let indices = spec.titrationCadence.map(\.stepIndex)
            try pkRequire(Set(indices).count == indices.count,
                          "Custom compound '\(spec.id)' titrationCadence contains duplicate stepIndex values: \(indices)")
            for step in spec.titrationCadence {
                try pkRequire(step.doseQuantity.family == spec.unitFamily,
                              "Custom compound '\(spec.id)' titration step \(step.stepIndex) UnitFamily (\(step.doseQuantity.family.rawValue)) does not match unitFamily (\(spec.unitFamily.rawValue))")
            }
        }
        if let v = spec.bedtimeCautionCanonicalMg { try pkRequire(v.isFinite && v > 0.0, "bedtimeCautionCanonicalMg must be finite and > 0") }
        if let v = spec.bedtimeHighRiskCanonicalMg { try pkRequire(v.isFinite && v > 0.0, "bedtimeHighRiskCanonicalMg must be finite and > 0") }
        if let v = spec.clearanceThresholdCanonical { try pkRequire(v.isFinite && v > 0.0, "clearanceThresholdCanonical must be finite and > 0") }
        guard spec.titrationCadence.count > 1 else { return spec }
        var sorted = spec
        sorted.titrationCadence = BiohackJsonCodec.sortedSteps(spec.titrationCadence)
        return sorted
    }

    static func validateAndNormalizeOverride(_ override: PkCompoundOverride, customCompounds: [PkCompoundSpec] = []) throws -> PkCompoundOverride {
        let normId = normalizeCompoundKey(override.compoundId)
        try pkRequire(!normId.isEmpty, "compoundId must not be blank")
        if let target = resolveCompoundSpec(normId, customCompounds) {
            try pkRequire(target.halfLifeHours != nil,
                          "Personal half-life override is only valid for first-order kinetic compounds, not '\(target.name)' (\(target.model.kotlinSimpleName))")
        }
        return try override.withCompoundId(normId)
    }

    /// The dose as an edit leaves it: the fields the edit names are changed, and every other stored one is kept. No form knows every
    /// field of a dose. The iPhone's has no place for an amount in the user's own words, for the name a dose was saved with or for where it
    /// came from, and Android's leaves out the program, the trial and the step. What a form does not send is not cleared by it.
    ///
    /// `presentKeys` are the keys that the form sent, or says that it means. Only with its key there does an empty note, no half-life of
    /// the user's own, no site, no vial, no preset or no program clear what is stored. A site that changed without saying where it came
    /// from does not keep the old source, such as `acceptedSuggestion`.
    ///
    /// Another compound is another dose. Its name, its words, its vial and its slot are then those of the edit.
    static func resolveUpdatedDose(existing: DoseEvent, incoming: DoseEvent, presentKeys: Set<String>? = nil) -> DoseEvent {
        func isNamed(_ key: String) -> Bool { presentKeys?.contains(key) ?? false }
        let isSameCompound = DoseDueSlots.canonicalCompoundId(existing.compoundId)
            .equalsIgnoreCase(DoseDueSlots.canonicalCompoundId(incoming.compoundId))
        let isFromFood = existing.sourceKind.isFoodDerived
        var base = incoming
        base.stack = existing.stack
        base.userModified = incoming.userModified || existing.userModified || existing.sourceKind != .manual || incoming.sourceKind.isFoodDerived

        // A form that says "typed by hand" only does not know where the dose came from.
        if isFromFood ? !incoming.sourceKind.isFoodDerived : isSameCompound && incoming.sourceKind == .manual { base.sourceKind = existing.sourceKind }
        if isFromFood || isSameCompound { base.externalRefId = incoming.externalRefId ?? existing.externalRefId }
        if isSameCompound {
            if !isNamed("route"), presentKeys != nil || incoming.routeOrigin == .omitted {
                base.routeOrigin = existing.routeOrigin
            }
            base.scheduleId = incoming.scheduleId ?? existing.scheduleId
            base.compoundId = existing.compoundId
            // The name it was saved with. A dose that was saved with an id for a name takes a better one.
            if CompoundName.given(existing.compoundName, id: existing.compoundId) != nil { base.compoundName = existing.compoundName }
            if !isNamed("overrideHalfLifeHours"), incoming.overrideHalfLifeHours == nil { base.overrideHalfLifeHours = existing.overrideHalfLifeHours }
            // The iPhone sends 0 for a compound of the user's own.
            if incoming.halfLifeHours == 0 || base.overrideHalfLifeHours == existing.overrideHalfLifeHours { base.halfLifeHours = existing.halfLifeHours }
        }
        // The clock of the place where it was taken, also when nobody recorded which that was. Another time is one on the phone's clock.
        if existing.takenAtEpochSec == incoming.takenAtEpochSec { base.utcOffsetSeconds = existing.utcOffsetSeconds }
        if !isNamed("note"), incoming.note.isEmpty { base.note = existing.note }

        let hasNoAmount = incoming.doseAmount == 0.0 && incoming.doseMg == 0.0
        if !isNamed("doseUnknown"), existing.doseUnknown, hasNoAmount { base.doseUnknown = true }
        // The amount in the user's own words stays until a number takes its place.
        if isSameCompound, !isNamed("journalQuantity"), incoming.journalQuantity == nil, base.doseUnknown, hasNoAmount,
           let words = existing.journalQuantity {
            (base.journalQuantity, base.doseUnit) = (words, existing.doseUnit)
        }

        if !isNamed("injectionSite") { base.injectionSite = incoming.injectionSite ?? existing.injectionSite }
        if incoming.injectionSiteSource == nil {
            let isSameSite = isSameCompound && !isNamed("injectionSiteSource") && base.injectionSite == existing.injectionSite
            base.injectionSiteSource = isSameSite ? existing.injectionSiteSource : nil
        }
        if !isNamed("programId") { base.programId = incoming.programId ?? existing.programId }
        if isSameCompound, !isNamed("lotId") { base.lotId = incoming.lotId ?? existing.lotId }
        if isSameCompound, !isNamed("presetId") { base.presetId = incoming.presetId ?? existing.presetId }
        base.stackCaptureId = incoming.stackCaptureId ?? existing.stackCaptureId
        base.scheduleStepIndex = incoming.scheduleStepIndex ?? existing.scheduleStepIndex
        base.trialId = incoming.trialId ?? existing.trialId
        return base
    }

    /// A schedule that a form wrote back, with what the form could not say (`unsaid`) as it is stored. `stored` is nil for a new one.
    static func withUnsaid(_ given: DoseSchedule, stored: DoseSchedule?, unsaid: Set<ScheduleField>, zone: PkZone) -> DoseSchedule {
        func isTitration(_ schedule: DoseSchedule) -> Bool {
            schedule.steps.count > 1 && schedule.steps.allSatisfy { $0.stepKind != .washout }
        }
        var out = given
        let isSameShape = stored.map { ProgramKind(of: [$0]) == ProgramKind(of: [given]) } ?? false
        if unsaid.contains(.stepAdvanceMode) {
            // Android's form tells the user that a new titration's next step waits for the logged doses.
            out.stepAdvanceMode = if let stored, isSameShape { stored.stepAdvanceMode } else { isTitration(given) ? .actualDoseAligned : .calendar }
        }
        guard let stored else { return out }
        if unsaid.contains(.note) { out.note = stored.note }
        if unsaid.contains(.programId) { out.programId = stored.programId }
        if unsaid.contains(.stackRecipeId) { out.stackRecipeId = stored.stackRecipeId }
        if unsaid.contains(.trialId) { out.trialId = stored.trialId }
        // An end from before the new start ended the run before this one.
        if unsaid.contains(.endEpochSec), isSameShape, let end = stored.endEpochSec, end >= out.startEpochSec { out.endEpochSec = end }

        let steps = Dictionary(stored.steps.map { ($0.stepIndex, $0) }, uniquingKeysWith: { first, _ in first })
        func minute(_ moment: Int64) -> Int { Int(PkLocalDate.floorMod(zone.localSeconds(atEpoch: moment), 86_400) / 60) }
        // A step's own time wins over the start's. A form that shows only the start has moved both when the user typed another time.
        let typed = minute(out.startEpochSec) == minute(stored.startEpochSec) ? nil : minute(out.startEpochSec)
        let isSameCompound = DoseDueSlots.canonicalCompoundId(out.compoundId).equalsIgnoreCase(DoseDueSlots.canonicalCompoundId(stored.compoundId))
        for index in out.steps.indices {
            // A step that was added is like the first.
            guard let was = steps[out.steps[index].stepIndex] ?? stored.steps.first else { continue }
            if unsaid.contains(.targetLocalMin) { out.steps[index].targetLocalMin = was.targetLocalMin.map { typed ?? $0 } }
            // The route, the form and the sites were chosen for the compound.
            guard isSameCompound else { continue }
            if unsaid.contains(.stepRoute) { out.steps[index].route = was.route }
            if unsaid.contains(.stepFormulation) { out.steps[index].formulation = was.formulation }
        }
        guard isSameCompound else { return out }
        if unsaid.contains(.rotateInjectionSites) { out.rotateInjectionSites = stored.rotateInjectionSites }
        if unsaid.contains(.sitePolicy) { out.sitePolicy = stored.sitePolicy }
        if unsaid.contains(.allowedSites) { out.allowedSites = stored.allowedSites }
        return out
    }

    /// `given` with what a schedule keeps of its first dose, so that nobody has to know a zone again to say when a dose falls: its
    /// day, and the minute of the day of every step (`DoseSchedule.startDayIso`).
    ///
    /// A form that gives the day decides it. One that gives only a start instant keeps the stored day while its instant is on the
    /// same day, wherever the phone is now, and otherwise starts again on the day of its instant.
    ///
    /// When nobody knows the first day of the stored one and the form has not given another start, nobody has said it now either. The
    /// result then has the days of this phone's clock to count from, with `isFirstDayKnown` false, and the store writes none of them
    /// (`withoutGuesses`).
    static func dated(_ given: DoseSchedule, stored: DoseSchedule?, zone: PkZone) -> DoseSchedule {
        var out = given
        if let stored, !stored.isFirstDayKnown, given.startEpochSec == stored.startEpochSec,
           given.startDayIso == nil || given.startDayIso == stored.startDayIso {
            out.startDayIso = stored.startDayIso
            if out.cycleOnDays != nil, out.cycleAnchorDayIso == nil { out.cycleAnchorDayIso = stored.cycleAnchorDayIso }
            out = settled(out, zone: zone)
            out.isFirstDayKnown = false
            return out
        }
        if let was = stored.map({ settledAsBefore($0, zone: zone) }) {
            if given.startEpochSec == was.startEpochSec {
                let own = Dictionary(was.steps.map { ($0.stepIndex, $0) }, uniquingKeysWith: { first, _ in first })
                for index in out.steps.indices where out.steps[index].targetLocalMin == nil {
                    out.steps[index].targetLocalMin = (own[out.steps[index].stepIndex] ?? was.steps.first)?.targetLocalMin
                }
            }
            func day(_ schedule: DoseSchedule) -> PkLocalDate { DoseDueSlots.logicalDay(nowSec: schedule.startEpochSec, zone: zone) }
            if given.startDayIso == nil, day(given) == day(was) { out.startDayIso = was.startDayIso }
            // A form that does not know day one of the cycle must not move it within the same run.
            if out.cycleOnDays != nil, out.cycleAnchorDayIso == nil, out.startDayIso == was.startDayIso { out.cycleAnchorDayIso = was.cycleAnchorDayIso }
        }
        out = settled(out, zone: zone)
        // Who gives the day need not work out the instant. An older build reads nothing else.
        if let day = given.startDayIso.flatMap(PkLocalDate.init(iso:)), let minute = BiohackJsonCodec.sortedSteps(out.steps).first?.targetLocalMin {
            let start = DoseDueSlots.instant(ofLocalSecond: Int64(minute) * 60, onDay: day, zone: zone)
            // As many days after it as before (`PkHorizonEngine.lastDay`).
            out.endEpochSec = out.endEpochSec.map { $0 + start - out.startEpochSec }
            out.startEpochSec = start
            out.startDayIso = given.startDayIso
        }
        return out
    }

    /// `schedule` as it goes into the file, when it is one that nobody knows the first day of. `file` is what is there. What a reader worked
    /// out on the clock of the phone in `zone` is taken out again, and what the user gave stays.
    static func withoutGuesses(_ schedule: DoseSchedule, file: DoseSchedule, zone: PkZone) -> DoseSchedule {
        let guessed = settledAsBefore(file, zone: zone), own = Dictionary(file.steps.map { ($0.stepIndex, $0) }, uniquingKeysWith: { first, _ in first })
        let minute = Int(PkLocalDate.floorMod(zone.localSeconds(atEpoch: file.startEpochSec), 86_400) / 60)
        var out = schedule
        out.startDayIso = nil
        if file.cycleAnchorDayIso == nil, out.cycleAnchorDayIso == guessed.cycleAnchorDayIso { out.cycleAnchorDayIso = nil }
        for index in out.steps.indices where own[out.steps[index].stepIndex]?.targetLocalMin == nil && out.steps[index].targetLocalMin == minute {
            out.steps[index].targetLocalMin = nil
        }
        return out
    }

    /// A stored schedule that has no first day yet, with the days it had until now (`PkHorizonEngine.daysFromBefore`), so that an
    /// update moves none of them. One that has its day is unchanged.
    static func settledAsBefore(_ stored: DoseSchedule, zone: PkZone) -> DoseSchedule {
        guard stored.startDayIso == nil else { return settled(stored, zone: zone) }
        let days = PkHorizonEngine.daysFromBefore(stored, zone: zone)
        var out = stored
        out.startDayIso = days.first.description
        if out.cycleOnDays != nil, out.cycleAnchorDayIso == nil { out.cycleAnchorDayIso = days.cycle.description }
        return settled(out, zone: zone)
    }

    /// `schedule` with its first day and its minutes, read from the moment it started at in `zone`. What it has is not changed. A
    /// start that is not on a whole minute gives no minute: no form makes one.
    static func settled(_ schedule: DoseSchedule, zone: PkZone) -> DoseSchedule {
        var out = schedule
        let second = PkLocalDate.floorMod(zone.localSeconds(atEpoch: schedule.startEpochSec), 86_400)
        if second % 60 == 0 {
            for index in out.steps.indices where out.steps[index].targetLocalMin == nil { out.steps[index].targetLocalMin = Int(second / 60) }
        }
        if out.startDayIso == nil { out.startDayIso = PkHorizonEngine.firstDay(byStartOf: out, zone: zone).description }
        return out
    }

    /// What `event` takes from the count of its compound, in the count's own unit. The strength of a pen, and what one capsule
    /// holds, come from the preset that the dose names. Nil when nobody can say, and then nothing is taken and the capture says so
    /// (`DoseCaptureRecord.takeNotKnown`).
    static func computeInventoryDecrement(_ event: DoseEvent, _ inventory: PkInventoryItem, _ compoundPresets: [PkPreset] = []) -> SupplyAmount? {
        let measured = event.doseUnknown ? nil : measuredDraw(
            DoseQuantity(event.doseAmount, event.doseUnit), doseMg: event.doseMg, unitLabel: inventory.unitLabel,
            preset: event.presetId.flatMap { id in compoundPresets.first { $0.id == id } }, strength: nil)
        return taken(measured, from: inventory.unitLabel)
    }

    /// What `event` takes from `lot`, in the lot's own unit. Nil for a dose that its unit cannot measure, such as mL from a vial
    /// of unknown strength. It is never a made-up 1 mg.
    static func computeLotDecrement(_ event: DoseEvent, _ lot: InventoryLot, _ compoundPresets: [PkPreset] = []) -> SupplyAmount? {
        lotTake(event.doseUnknown ? nil : DoseQuantity(event.doseAmount, event.doseUnit), lot, compoundPresets)
    }

    /// The same for an amount that is still to be taken, or is not known.
    static func lotTake(_ quantity: DoseQuantity?, _ lot: InventoryLot, _ compoundPresets: [PkPreset]) -> SupplyAmount? {
        taken(quantity.flatMap { lotDraw($0, lot, compoundPresets) }, from: lot.unitLabel)
    }

    /// `measured` as an amount of the supply. Nil when nobody can say what the dose took: a mass where no preset says what one capsule
    /// holds is not one capsule. A dose is always one dose, whatever it holds.
    private static func taken(_ measured: Double?, from unitLabel: String) -> SupplyAmount? {
        let amount = SupplyUnit(unitLabel) == .doses ? 1 : measured
        return amount.map { SupplyAmount(amount: $0.coerceAtLeast(0.0), unit: unitLabel) }
    }

    /// Whether `unit` can measure a dose of this compound (`PkCompoundSpec.units`). IU is never a mass and a mass is never IU, so
    /// an amount in the wrong one is a mistake and not a dose. A volume needs a vial. For a dose that names one, `VialRule` says
    /// whether that vial can measure it, and its refusal names the vial. A compound nobody has described is taken at its word, and an
    /// answer about such a dose says that its unit was not checked (`isKnown`).
    static func unitFits(_ unit: DoseUnit, compoundId: String, namesVial: Bool, customCompounds: [PkCompoundSpec]) -> Bool {
        guard let compound = resolveCompoundSpec(compoundId, customCompounds) else { return true }
        if namesVial, unit.family == .volume, compound.unitFamily == .mass { return true }
        return compound.units().contains(unit)
    }

    /// Whether anybody has described the compound, so that a unit can be checked for it.
    public static func isKnown(_ compoundId: String, customCompounds: [PkCompoundSpec]) -> Bool { resolveCompoundSpec(compoundId, customCompounds) != nil }

    /// Refuses a dose whose unit cannot measure its compound. Every write of a dose asks this. One worked out from a meal is not
    /// asked, because nobody typed it. A dose that is stored in such a unit already is refused only when the edit is about what
    /// was taken, so that its note and its time can still be corrected.
    static func checkUnit(_ dose: DoseEvent, editing saved: DoseEvent? = nil, customCompounds: [PkCompoundSpec], index: Int = 0) throws {
        if dose.doseUnknown || dose.sourceKind.isFoodDerived { return }
        if let saved, !saved.doseUnknown, saved.doseAmount == dose.doseAmount, saved.doseUnit == dose.doseUnit, saved.lotId == dose.lotId,
           normalizeCompoundKey(saved.compoundId) == normalizeCompoundKey(dose.compoundId) { return }
        guard unitFits(dose.doseUnit, compoundId: dose.compoundId, namesVial: dose.lotId != nil, customCompounds: customCompounds) else {
            throw DoseStackCommitError(index: index, dose, .unitMismatch)
        }
    }

    /// A dose with no amount is kept in its compound's own unit, so that the amount added later is read in it: 2000 for vitamin
    /// D3 is 2000 IU, and never 2000 mg. Any other dose is unchanged.
    static func withOwnUnit(_ dose: DoseEvent, customCompounds: [PkCompoundSpec]) -> DoseEvent {
        guard dose.doseUnknown, dose.journalQuantity == nil, let compound = resolveCompoundSpec(dose.compoundId, customCompounds) else { return dose }
        var own = dose
        own.doseUnit = compound.defaultDose.unit
        return own
    }

    /// A dose that was given its compound's id for a name, or none, is saved with the name. A person reads it long after the
    /// compound may have gone. A dose of a compound nobody has described is unchanged.
    static func withName(_ dose: DoseEvent, customCompounds: [PkCompoundSpec]) -> DoseEvent {
        guard CompoundName.given(dose.compoundName, id: dose.compoundId) == nil,
              let compound = resolveCompoundSpec(dose.compoundId, customCompounds) else { return dose }
        var named = dose
        named.compoundName = compound.name
        return named
    }

    /// `dose` with the mass its mL held, by the strength of the vial it was drawn from (`DoseEvent.heldMg`). The store asks
    /// this before it saves a dose, so its level and its vial agree. Any other dose is unchanged.
    static func withHeldMass(_ dose: DoseEvent, from lot: InventoryLot?) -> DoseEvent {
        guard dose.doseUnit.family == .volume, !dose.doseUnknown, let lot, lot.id == dose.lotId,
              let strength = lot.concentrationMgPerMl, strength.isFinite, strength > 0 else { return dose }
        var measured = dose
        measured.doseMg = DoseQuantity(dose.doseAmount, dose.doseUnit).toCanonical() * strength
        return measured
    }

    /// The same for an edit. A volume that changed, or came from another vial, does not keep the mass it had.
    static func withHeldMass(_ dose: DoseEvent, editing existing: DoseEvent, from lot: InventoryLot?) -> DoseEvent {
        guard dose.doseUnit.family == .volume else { return dose }
        let isSameDraw = dose.doseAmount == existing.doseAmount && dose.doseUnit == existing.doseUnit && dose.lotId == existing.lotId
        var edited = dose
        edited.doseMg = isSameDraw ? existing.doseMg : 0
        return withHeldMass(edited, from: lot)
    }

    /// What `quantity` takes out of `lot`, in the lot's own unit. Nil when that unit cannot measure it, such as a volume from a
    /// vial of unknown strength. The vial says how strong it is, or the preset it was made with does
    /// (`VialRule.ownPreset`). Another vial of the compound never does.
    static func lotDraw(_ quantity: DoseQuantity, _ lot: InventoryLot, _ compoundPresets: [PkPreset] = []) -> Double? {
        measuredDraw(quantity, doseMg: quantity.family == .mass ? quantity.toCanonical() : 0.0,
                     unitLabel: lot.unitLabel, preset: VialRule.ownPreset(of: lot, in: compoundPresets).first, strength: lot.strength)
    }

    /// `quantity` in the unit of a supply, or nil when that unit cannot measure it. A volume counts as what it holds when the
    /// vial's strength is known: 0.1 mL at 5 mg/mL takes 0.5 mg. IU is never a mass, and a mass is never IU.
    /// `doseMg` is the mass of the dose, 0 when a volume does not say what it held.
    private static func measuredDraw(_ quantity: DoseQuantity, doseMg: Double, unitLabel: String, preset: PkPreset?,
                                     strength own: VialStrength?) -> Double? {
        let family = quantity.family, strength = own ?? preset?.strength
        /// What a volume holds in `unit`. Nil when the vial is in the other one.
        func held(_ unit: DoseUnit) -> Double? { strength.flatMap { $0.unit == unit ? quantity.amount * $0.perMl : nil } }
        func mass() -> Double? {
            switch family {
            case .mass: doseMg
            // The store worked out what the mL held when the dose was saved (`withHeldMass`).
            case .volume: doseMg > 0 ? doseMg : held(.mg)
            case .activity: nil
            }
        }
        func volume() -> Double? {
            switch family {
            case .volume: quantity.amount
            case .mass: strength?.mgPerMl.map { doseMg / $0 }
            case .activity: strength.flatMap { $0.unit == .iu ? quantity.amount / $0.perMl : nil }
            }
        }
        func converted(_ unit: DoseUnit) -> Double? { mass().flatMap { try? DoseQuantity($0, .mg).convertTo(unit).amount } }
        switch unitLabel.kotlinTrimmed.lowercasedUS {
        case "mg": return mass()
        case "mcg", "ug", "µg": return converted(.mcg)
        case "g", "gm": return converted(.g)
        case "iu": return family == .activity ? quantity.amount : family == .volume ? held(.iu) : nil
        case "ml": return volume()
        case "units", "u100_units", "u-100", "u100": return volume().map { $0 * PkReconstitutionMath.u100UnitsPerMl }
        case "clicks":
            guard let stepStrength = preset?.unitStrengthMg, stepStrength > 0.0, family == .mass else { return nil }
            return doseMg / stepStrength
        default:
            // Pieces. Only a preset of capsules or tablets says what one holds: a pen's says it of a click, a vial's of a dose.
            guard SupplyUnit(unitLabel) == .pieces, let preset, preset.mode == .capsuleTablet, let holds = preset.unitStrengthMg,
                  holds > 0.0, family == .mass else { return nil }
            let pieces = doseMg / holds
            // 1.2 mg of 0.4 mg tablets is 3, and leaves none of 3.
            return abs(pieces - pieces.rounded()) <= VialRule.tolerance ? pieces.rounded() : pieces
        }
    }

}

/// The facts at capture time, kept with the occurrence through corrections and retirement (`DoseCaptureRecord.kt`).
struct DoseCaptureRecord: Sendable, Hashable {
    let original: DoseEvent
    let stockBefore: PkInventoryItem?
    let applied: Double
    var counterReplaced: Bool = false
    var retirement: String?
    var deletedDose: DoseEvent?
    var deletedNotes: [DoseSessionNote] = []
    var deletedRaw: String?
    var journalOnly: Bool = false
    var previousSuppression: PkFoodSuppression?
    var deletionSuppression: PkFoodSuppression?
    var lotId: String? = nil
    var lotBefore: InventoryLot? = nil
    var lotApplied: Double = 0.0
    var stackCaptureId: String? = nil
    var receiptExpiresAtEpochSec: Int64? = nil
    var commitUtcMs: Int64? = nil
    var undoDeadlineUtcMs: Int64? = nil
    /// The dose drew on its vial or its count, and nobody can say how much. Then `applied` and `lotApplied` are 0 because nothing was
    /// taken off, and not because the dose took nothing (`SupplyNote.mayBeOff`).
    var takeNotKnown: Bool = false

    init(original: DoseEvent, stockBefore: PkInventoryItem?, applied: Double, counterReplaced: Bool = false, retirement: String? = nil,
                deletedDose: DoseEvent? = nil, deletedNotes: [DoseSessionNote] = [], deletedRaw: String? = nil, journalOnly: Bool = false,
                previousSuppression: PkFoodSuppression? = nil, deletionSuppression: PkFoodSuppression? = nil,
                lotId: String? = nil, lotBefore: InventoryLot? = nil, lotApplied: Double = 0.0,
                stackCaptureId: String? = nil, receiptExpiresAtEpochSec: Int64? = nil,
                commitUtcMs: Int64? = nil, undoDeadlineUtcMs: Int64? = nil, takeNotKnown: Bool = false) throws {
        try pkRequire(applied.isFinite && applied >= 0.0 && applied <= (stockBefore?.remainingAmount ?? 0.0), "Failed requirement.")
        try pkRequire(lotApplied.isFinite && lotApplied >= 0.0 && lotApplied <= (lotBefore?.remainingAmount ?? 0.0), "lotApplied exceeds lotBefore remainingAmount.")
        self.original = original
        self.stockBefore = stockBefore
        self.applied = applied
        self.counterReplaced = counterReplaced
        self.retirement = retirement
        self.deletedDose = deletedDose
        self.deletedNotes = deletedNotes
        self.deletedRaw = deletedRaw
        self.journalOnly = journalOnly
        self.previousSuppression = previousSuppression
        self.deletionSuppression = deletionSuppression
        self.lotId = lotId
        self.lotBefore = lotBefore
        self.lotApplied = lotApplied
        self.stackCaptureId = stackCaptureId
        self.receiptExpiresAtEpochSec = receiptExpiresAtEpochSec
        self.commitUtcMs = commitUtcMs
        self.undoDeadlineUtcMs = undoDeadlineUtcMs
        self.takeNotKnown = takeNotKnown
    }

    var stockEffect: (PkInventoryItem, Double)? { stockBefore.map { ($0, applied) } }

    /// A scheduled slot logged and then undone: confirming it again is a new log, not a replay.
    func isUndoneSlot(_ slotKey: String) -> Bool { retirement != nil && (isBare || original.externalRefId == slotKey) }

    /// The `retirement` of a dose that is gone for good.
    static let gone = "deleted"
    var isBare: Bool { retirement == Self.gone }

    /// What stays of a dose that can no longer be put back, on the phone and in a backup: its id, and that it was deleted. A
    /// restore needs both. A dose of a named stack keeps the stack as well while `isLogged` says another dose of it is still
    /// there, which holds the same words itself: a backup in which one of them is missing is refused.
    func bare(isLogged: (String) throws -> Bool) throws -> DoseCaptureRecord {
        try Self.mark(ofDeleted: original.id, stack: original.stack.flatMap { try $0.memberIds.contains(where: isLogged) ? $0 : nil })
    }

    static func mark(ofDeleted id: String, stack: DoseStack?) throws -> DoseCaptureRecord {
        try DoseCaptureRecord(original: DoseEvent(id, gone, "Deleted", 0, 0, 0, doseUnknown: true, stack: stack),
                              stockBefore: nil, applied: 0, retirement: gone)
    }

    /// This record on a phone that has the vial or the count of the dose already, with a number of its own. Nobody can say whether that
    /// number has the dose in it, so nothing of the dose goes back there, and the page says that it may be off (`takeNotKnown`).
    func beside(otherVial: Bool, otherCount: Bool) throws -> DoseCaptureRecord {
        guard (otherVial && lotApplied > 0) || (otherCount && applied > 0) else { return self }
        return try DoseCaptureRecord(
            original: original, stockBefore: stockBefore, applied: otherCount ? 0 : applied, counterReplaced: counterReplaced, retirement: retirement,
            deletedDose: deletedDose, deletedNotes: deletedNotes, deletedRaw: deletedRaw, journalOnly: journalOnly,
            previousSuppression: previousSuppression, deletionSuppression: deletionSuppression, lotId: lotId, lotBefore: lotBefore,
            lotApplied: otherVial ? 0 : lotApplied, stackCaptureId: stackCaptureId, receiptExpiresAtEpochSec: receiptExpiresAtEpochSec,
            commitUtcMs: commitUtcMs, undoDeadlineUtcMs: undoDeadlineUtcMs, takeNotKnown: true)
    }

    func verifyReplay(_ event: DoseEvent) throws {
        var event = event
        // The store worked these out itself when it saved the dose.
        if let held = original.heldMg, event.doseMg == 0 { event.doseMg = held }
        if event.doseUnknown, original.doseUnknown { event.doseUnit = original.doseUnit }
        if CompoundName.given(event.compoundName, id: event.compoundId) == nil { event.compoundName = original.compoundName }
        try storeCheck(retirement == nil, "This dose was removed.")
        try pkRequire(event == original, "The saved dose uses different details.")
    }

    /// Nil when nothing goes back: the dose took nothing from the count, or the count was typed in, removed or measured in
    /// another unit since. What the user typed after the dose is what there was after it, so it is not raised for the dose.
    func creditedStock(_ current: PkInventoryItem?) throws -> PkInventoryItem? {
        if applied == 0.0 { return nil }
        guard let before = stockBefore else { throw BiohackStoreError.illegalState("Required value was null.") }
        guard !counterReplaced, let current, current.unitLabel == before.unitLabel else { return nil }
        if current.remainingAmount == before.remainingAmount - applied { return before }
        return try current.with(remainingAmount: current.remainingAmount + applied)
    }

    /// The vial with what the dose took from it, and never more than it holds when full (SUPPLY-022): what is left may have
    /// been corrected by hand since. `nowSec` is given when the dose goes: a vial that nothing else drew on since is then
    /// exactly as it was before the dose. For an edit, which draws again, the vial keeps the time it has.
    func creditedLot(_ current: InventoryLot?, nowSec: Int64?) throws -> InventoryLot? {
        if lotApplied == 0.0 { return nil }
        guard let before = lotBefore else { throw BiohackStoreError.illegalState("Missing lotBefore for lotApplied refund.") }
        guard let current, current.id == before.id, current.unitLabel == before.unitLabel else { return nil }
        if current.remainingAmount == before.remainingAmount - lotApplied {
            return try current.with(remainingAmount: before.remainingAmount,
                                    updatedAtEpochSec: nowSec == nil ? nil : before.updatedAtEpochSec)
        }
        let full = max(current.initialAmount, current.remainingAmount)
        return try current.with(remainingAmount: min(current.remainingAmount + lotApplied, full), updatedAtEpochSec: nowSec)
    }

    /// Whether an edit can change what the dose took from its supply. A new time or note cannot.
    static func changesSupply(_ before: DoseEvent, _ after: DoseEvent) -> Bool {
        before.doseAmount != after.doseAmount || before.doseUnit != after.doseUnit || before.doseMg != after.doseMg
            || before.doseUnknown != after.doseUnknown || before.lotId != after.lotId || before.presetId != after.presetId
            || BiohackStoreValidation.normalizeCompoundKey(before.compoundId) != BiohackStoreValidation.normalizeCompoundKey(after.compoundId)
    }

    /// Gives back what the dose took and takes what the edited dose needs, so its vial or its count moves by the difference and a
    /// later delete returns the corrected amount. Neither goes below zero, as at capture. A count replaced since the dose was
    /// logged is left alone. `presets` are the edited compound's.
    ///
    /// `stored` is the count on record for a compound, which gets back what was taken from it. `count` is the one that a dose from
    /// no vial takes from now, when there is one (`SqliteBiohackStore.count`).
    func corrected(from before: DoseEvent, to after: DoseEvent, presets: [PkPreset], stored: (String) throws -> PkInventoryItem?,
                   count: (String) throws -> PkInventoryItem?, lot: (String) throws -> InventoryLot?) throws -> DoseSupplyCorrection {
        var stockRows: [PkInventoryItem] = []
        var lotRows: [InventoryLot] = []

        var newStock = (before: stockBefore, applied: applied, replaced: counterReplaced, notKnown: takeNotKnown && stockBefore != nil)
        let compoundChanged = BiohackStoreValidation.normalizeCompoundKey(before.compoundId)
            != BiohackStoreValidation.normalizeCompoundKey(after.compoundId)
        var returned: PkInventoryItem?
        if let counter = stockBefore, !counterReplaced, let current = try stored(counter.compoundId),
           current.unitLabel == counter.unitLabel {
            returned = try creditedStock(current) ?? current
        }
        let counted = after.lotId == nil ? try count(after.compoundId) : nil
        let source: PkInventoryItem?
        if compoundChanged {
            source = counted
        } else if let returned {
            source = counted == nil ? nil : returned
        } else {
            // A count that was typed after a dose from no vial says what there was after it.
            source = before.lotId == nil ? nil : counted
        }
        if let returned, compoundChanged || source == nil { stockRows.append(returned) }
        if compoundChanged || returned != nil { newStock = (nil, 0.0, false, false) }
        if let source {
            let requested = BiohackStoreValidation.computeInventoryDecrement(after, source, presets)?.amount
            let taken = appliedDoseDebit(balance: source.remainingAmount, requested: requested ?? 0.0)
            newStock = (source, taken, false, requested == nil)
            stockRows.append(try source.with(remainingAmount: source.remainingAmount - taken))
        }

        var newLot = (id: lotId, before: lotBefore, applied: lotApplied, notKnown: takeNotKnown && lotBefore != nil)
        var countedShort: Double?
        func draw(from vial: InventoryLot) throws {
            let requested = BiohackStoreValidation.computeLotDecrement(after, vial, presets)?.amount
            countedShort = VialRule.countedShort(vial, draw: requested)
            let taken = appliedDoseDebit(balance: vial.remainingAmount, requested: requested ?? 0.0)
            newLot = (vial.id, vial, taken, requested == nil)
            lotRows.append(try vial.with(remainingAmount: vial.remainingAmount - taken))
        }
        if let drawn = lotBefore, drawn.id == after.lotId {
            if let current = try lot(drawn.id), current.unitLabel == drawn.unitLabel {
                try draw(from: try creditedLot(current, nowSec: nil) ?? current)
            }
        } else if lotBefore != nil || after.lotId != before.lotId {
            if let drawn = lotBefore, let current = try lot(drawn.id),
               let returned = try creditedLot(current, nowSec: nil) {
                lotRows.append(returned)
            }
            newLot = (after.lotId, nil, 0.0, false)
            if let id = after.lotId, let chosen = try lot(id) { try draw(from: chosen) }
        }

        let record = try DoseCaptureRecord(
            original: original, stockBefore: newStock.before, applied: newStock.applied, counterReplaced: newStock.replaced,
            lotId: newLot.id, lotBefore: newLot.before, lotApplied: newLot.applied, stackCaptureId: stackCaptureId,
            receiptExpiresAtEpochSec: receiptExpiresAtEpochSec, commitUtcMs: commitUtcMs, undoDeadlineUtcMs: undoDeadlineUtcMs,
            takeNotKnown: newStock.notKnown || newLot.notKnown)
        return DoseSupplyCorrection(record: record, stock: stockRows, lots: lotRows, lotCountedShort: countedShort)
    }

    /// The compound whose count this capture took from. An edit that changes the compound moves it.
    var stockCompoundId: String { stockBefore?.compoundId ?? original.compoundId }

    func json() throws -> OrgJsonObject {
        var o = OrgJsonObject()
        // Kotlin nests `JSONObject(encodeX(...))`: the encoded text re-parsed, so integral doubles come back as ints. That
        // matters to the vault's canonical SHA (`8.0E7` vs `80000000`), not to the serialized bytes.
        func reparsed(_ text: String) throws -> OrgJsonObject { try OrgJson.parseObject(text) }
        o.put("original", try reparsed(try BiohackJsonCodec.encodeDose(original)))
        if let s = stockBefore { o.put("stockBefore", try reparsed(try BiohackJsonCodec.encodeInventory(s))) }
        try o.put("applied", applied)
        o.put("counterReplaced", counterReplaced)
        if let r = retirement { o.put("retirement", r) }
        if let d = deletedDose { o.put("deletedDose", try reparsed(try BiohackJsonCodec.encodeDose(d))) }
        if let raw = deletedRaw { o.put("deletedRaw", raw) }
        if journalOnly { o.put("journalOnly", true) }
        if let s = previousSuppression { o.put("previousSuppression", try reparsed(try BiohackJsonCodec.encodeFoodSuppression(s))) }
        if let s = deletionSuppression { o.put("deletionSuppression", try reparsed(try BiohackJsonCodec.encodeFoodSuppression(s))) }
        o.put("deletedNotes", try deletedNotes.map { .object(try reparsed(try BiohackJsonCodec.encodeDoseNote($0))) })
        if let lotId { o.put("lotId", lotId) }
        if let lotBefore { o.put("lotBefore", try reparsed(try BiohackJsonCodec.encodeInventoryLot(lotBefore))) }
        if lotApplied > 0.0 { try o.put("lotApplied", lotApplied) }
        if let stackCaptureId { o.put("stackCaptureId", stackCaptureId) }
        if let receiptExpiresAtEpochSec { o.put("receiptExpiresAtEpochSec", receiptExpiresAtEpochSec) }
        if let commitUtcMs { o.put("commitUtcMs", commitUtcMs) }
        if let undoDeadlineUtcMs { o.put("undoDeadlineUtcMs", undoDeadlineUtcMs) }
        if takeNotKnown { o.put("takeNotKnown", true) }
        return o
    }

    static func atCapture(_ event: DoseEvent, _ stock: PkInventoryItem?, _ presets: [PkPreset],
                          lot: InventoryLot? = nil, stackCaptureId: String? = nil,
                          receiptExpiresAtEpochSec: Int64? = nil,
                          commitUtcMs: Int64? = nil, undoDeadlineUtcMs: Int64? = nil) throws -> DoseCaptureRecord {
        let requested = stock.flatMap { BiohackStoreValidation.computeInventoryDecrement(event, $0, presets) }?.amount
        let before = stock?.remainingAmount ?? 0.0
        let lotReq = lot.flatMap { BiohackStoreValidation.computeLotDecrement(event, $0, presets) }?.amount
        let lotBeforeRem = lot?.remainingAmount ?? 0.0
        return try DoseCaptureRecord(original: event, stockBefore: stock,
                                     applied: appliedDoseDebit(balance: before, requested: requested ?? 0.0),
                                     lotId: lot?.id ?? event.lotId, lotBefore: lot,
                                     lotApplied: appliedDoseDebit(balance: lotBeforeRem, requested: lotReq ?? 0.0),
                                     stackCaptureId: stackCaptureId ?? event.stackCaptureId,
                                     receiptExpiresAtEpochSec: receiptExpiresAtEpochSec,
                                     commitUtcMs: commitUtcMs, undoDeadlineUtcMs: undoDeadlineUtcMs,
                                     takeNotKnown: (stock != nil && requested == nil) || (lot != nil && lotReq == nil))
    }

    static func decode(_ json: OrgJsonObject) throws -> DoseCaptureRecord {
        let notes = try json.getJSONArray("deletedNotes")
        func nonEmpty(_ s: String) -> String? { s.isEmpty ? nil : s }
        return try DoseCaptureRecord(
            original: try BiohackJsonCodec.decodeDose(try json.getJSONObject("original")),
            stockBefore: try json.optJSONObject("stockBefore").map(BiohackJsonCodec.decodeInventory),
            applied: try json.getDouble("applied"), counterReplaced: try json.getBoolean("counterReplaced"),
            retirement: nonEmpty(json.optString("retirement")),
            deletedDose: try json.optJSONObject("deletedDose").map(BiohackJsonCodec.decodeDose),
            deletedNotes: try notes.indices.map { try BiohackJsonCodec.decodeDoseNote(try notes.getJSONObject($0)) },
            deletedRaw: nonEmpty(json.optString("deletedRaw")), journalOnly: json.optBoolean("journalOnly"),
            previousSuppression: try json.optJSONObject("previousSuppression").map(BiohackJsonCodec.decodeFoodSuppression),
            deletionSuppression: try json.optJSONObject("deletionSuppression").map(BiohackJsonCodec.decodeFoodSuppression),
            lotId: nonEmpty(json.optString("lotId")),
            lotBefore: try json.optJSONObject("lotBefore").map(BiohackJsonCodec.decodeInventoryLot),
            lotApplied: json.has("lotApplied") ? try json.getDouble("lotApplied") : 0.0,
            stackCaptureId: nonEmpty(json.optString("stackCaptureId")),
            receiptExpiresAtEpochSec: try json.optLongOrNull("receiptExpiresAtEpochSec"),
            commitUtcMs: try json.optLongOrNull("commitUtcMs"),
            undoDeadlineUtcMs: try json.optLongOrNull("undoDeadlineUtcMs"), takeNotKnown: json.optBoolean("takeNotKnown"))
    }

    static func decode(_ text: String) throws -> DoseCaptureRecord { try decode(try OrgJson.parseObject(text)) }
}

/// What an edited dose leaves behind: its capture record, and the supply rows to write with it.
struct DoseSupplyCorrection {
    let record: DoseCaptureRecord
    let stock: [PkInventoryItem]
    let lots: [InventoryLot]
    /// `StockLotEffect.lotCountedShort`
    let lotCountedShort: Double?
}

/// Applies an edit to a raw stored payload, touching only the keys whose encoded value changed, so keys this build does
/// not know survive a correction (Android `correctedDosePayload`).
func correctedDosePayload(_ raw: String, before: DoseEvent, after: DoseEvent) throws -> String {
    // Kotlin compares `JSONObject(encodeDose(x))` values, i.e. the re-parsed types; serialize and re-parse to match.
    let old = try OrgJson.parseObject(try BiohackJsonCodec.encodeDose(before))
    let new = try OrgJson.parseObject(try BiohackJsonCodec.encodeDose(after))
    var result = try OrgJson.parseObject(raw)
    var keys: [String] = []
    for k in old.keys + new.keys where !keys.contains(k) { keys.append(k) }
    for key in keys where !OrgJson.javaEquals(old.opt(key), new.opt(key)) {
        if let v = new.opt(key) { result.putRaw(key, v) } else { result.remove(key) }
    }
    return try result.toString()
}

/// Runs under the writer's lock / transaction. A replay must match the whole original capture (`prepareDoseStack`).
func prepareDoseStack(recipe: StackRecipe, events: [DoseEvent], captured: (String) throws -> DoseCaptureRecord?,
                      saved: (String) throws -> DoseEvent?, history: () throws -> [DoseStack]) throws -> [DoseEvent] {
    try pkRequire(!events.isEmpty && events.allSatisfy { $0.stack == nil && $0.sourceKind == .manual }, "Failed requirement.")
    let ids = events.map(\.id)
    if let previous = try captured(ids[0])?.original.stack {
        try pkRequire(previous.recipe == recipe && previous.memberIds == ids, "This stack was saved with different members.")
        let stillLogged = try ids.compactMap(saved)
        if stillLogged.count != ids.count {
            throw BiohackStoreError.stackChanged("\(previous.recipe.name) has changed. \(stillLogged.count) of \(ids.count) members remain logged.")
        }
        for event in events {
            guard let record = try captured(event.id) else { throw PkInvalidArgument("Required value was null.") }
            var replay = event
            replay.stack = previous
            try record.verifyReplay(replay)
            if try saved(event.id) != record.original {
                throw BiohackStoreError.stackChanged("\(recipe.name) was already logged and a member has been edited.")
            }
        }
        return []
    }
    for id in ids where try captured(id) != nil || saved(id) != nil {
        throw PkInvalidArgument("A member ID already belongs to another entry.")
    }
    let recipes = try history().filter { $0.recipe.name == recipe.name }
    let version = recipes.first { $0.recipe == recipe }?.version ?? ((recipes.map(\.version).max() ?? 0) + 1)
    let stack = try DoseStack(recipe: recipe, version: version, memberIds: ids)
    return events.map { var e = $0; e.stack = stack; return e }
}
