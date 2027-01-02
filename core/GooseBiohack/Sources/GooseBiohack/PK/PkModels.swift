import Foundation

// Swift port of the engine half of `biohack-core` `PkModels.kt` (the catalog half lives in `Catalog/PkCatalogModels.swift`).
// Kotlin `init { require(...) }` becomes a throwing `init` here; the catalog types keep their memberwise inits and expose
// the same checks as `validate()` (R6-01b-2 review D33 F2).

extension DoseUnit {
    /// The unit a text names, however a file, a form or the other phone writes it. Nil for any other text: a unit nobody knows is
    /// never read as mg, because that would make 250 µg into 250 mg.
    public init?(code raw: String) {
        switch raw.kotlinTrimmed.lowercasedUS {
        case "mcg", "ug", "\u{B5}g", "\u{3BC}g": self = .mcg  // the micro sign and the Greek letter
        case "mg": self = .mg
        case "g", "gm": self = .g
        case "ml": self = .ml
        case "iu": self = .iu
        default: return nil
        }
    }
}

extension DoseUnit {
    /// The power of ten from this unit to its family's canonical one: µg is 10⁻³ mg.
    var decimalExponent: Int {
        switch self {
        case .mcg: -3
        case .mg, .ml, .iu: 0
        case .g: 3
        }
    }
}

extension UnitFamily {
    /// The unit `DoseQuantity.toCanonical()` answers in, and the one every engine level is solved in.
    public var canonicalUnit: DoseUnit {
        switch self {
        case .mass: .mg
        case .volume: .ml
        case .activity: .iu
        }
    }
}

extension DoseQuantity {
    /// Kotlin `DoseQuantity.init` invariant.
    public func validate() throws {
        try pkRequire(amount.isFinite && amount >= 0.0, "Dose amount must be finite and >= 0")
    }

    /// Converts this quantity into another unit of the same family. The decimal point moves and nothing is multiplied, so a
    /// typed amount stays exact: 0.07 g is 70 mg, not 70.00000000000001 mg.
    public func convertTo(_ targetUnit: DoseUnit) throws -> DoseQuantity {
        try pkRequire(family == targetUnit.family,
                      "Illegal cross-family unit conversion: \(unit.symbol) (\(family.rawValue)) -> \(targetUnit.symbol) (\(targetUnit.family.rawValue))")
        let q = DoseQuantity(DoseQuantity.movingPoint(of: amount, by: unit.decimalExponent - targetUnit.decimalExponent), targetUnit)
        try q.validate()
        return q
    }

    /// `value` × 10^`places`, read back from its own shortest decimal text.
    private static func movingPoint(of value: Double, by places: Int) -> Double {
        guard places != 0, value.isFinite else { return value }
        let parts = "\(value)".split(separator: "e")
        let exponent = (parts.count > 1 ? Int(parts[1]) ?? 0 : 0) + places
        return Double("\(parts[0])e\(exponent)") ?? value * pow(10, Double(places))
    }

    /// The amount in plain digits, as it was typed: `0.125`, `250`, `0.00001`. Never rounded, never `1e-05`. Only what arithmetic left on it is
    /// cleared, by the formatter's own rule: three times 0.15 is stored as 0.44999999999999996, and reads `0.45`.
    public var exactAmountText: String {
        guard amount.isFinite else { return "\(amount)" }
        let meant = Double(GooseFormatter.asTyped(amount)) ?? amount.magnitude
        let parts = "\(meant)".split(separator: "e")
        let mantissa = parts[0].split(separator: ".")
        let places = parts.count > 1 ? Int(parts[1]) ?? 0 : 0
        var whole = String(mantissa[0])
        var fraction = mantissa.count > 1 ? String(mantissa[1]) : ""
        if places > 0 {
            fraction += String(repeating: "0", count: max(0, places - fraction.count))
            whole += String(fraction.prefix(places))
            fraction = String(fraction.dropFirst(places))
        } else if places < 0 {
            whole = String(repeating: "0", count: max(0, 1 - places - whole.count)) + whole
            fraction = String(whole.suffix(-places)) + fraction
            whole = String(whole.dropLast(-places))
        }
        while fraction.hasSuffix("0") { fraction.removeLast() }
        return (amount < 0 ? "-" : "") + whole + (fraction.isEmpty ? "" : "." + fraction)
    }

    /// The dose as it was typed, in its own unit and with every digit: `0.125 mg`, `112.5 µg`. Every label that names an amount takes this.
    public var exactText: String { "\(exactAmountText) \(unit.symbol)" }

    /// Whether both are the same amount, whatever unit each is written in: 250 µg and 0.25 mg.
    public func isSameAmount(as other: DoseQuantity) -> Bool {
        guard family == other.family else { return false }
        let mine = toCanonical(), theirs = other.toCanonical()
        return abs(mine - theirs) <= 1e-9 * max(abs(mine), abs(theirs))
    }

    /// Kotlin `operator fun plus`.
    public func plus(_ other: DoseQuantity) throws -> DoseQuantity {
        try pkRequire(family == other.family,
                      "Illegal cross-family dose sum: \(unit.symbol) (\(family.rawValue)) + \(other.unit.symbol) (\(other.family.rawValue))")
        let q = DoseQuantity((toCanonical() + other.toCanonical()) / unit.toCanonicalFactor, unit)
        try q.validate()
        return q
    }
}

public enum FedState: String, Codable, Sendable, CaseIterable {
    case auto = "AUTO", fasted = "FASTED", fed = "FED"

    public var label: String {
        switch self {
        case .auto: "Auto (Food Log)"
        case .fasted: "Fasted"
        case .fed: "Fed"
        }
    }
}

// MARK: - Catalog invariants (D33 F2)

extension FedEffectSpec {
    public func validate() throws {
        try pkRequire(tmaxMultiplier.isFinite && tmaxMultiplier > 0.0, "tmaxMultiplier must be > 0")
        try pkRequire(lagHours.isFinite && lagHours >= 0.0, "lagHours must be >= 0")
    }
}

extension PkProvenance {
    public func validate() throws {
        try pkRequire(!citation.isKotlinBlank, "citation must not be blank")
    }
}

extension KineticModel {
    /// The Kotlin `init { require(...) }` block of each `KineticModel` case.
    public func validate() throws {
        switch self {
        case .bateman1Comp(let m):
            try pkRequire(m.halfLifeHours.isFinite && m.halfLifeHours > 0.0, "halfLifeHours must be > 0")
            try pkRequire(m.timeToPeakHours.isFinite && m.timeToPeakHours >= 0.0, "timeToPeakHours must be >= 0")
            try pkRequire(m.bioavailability.isFinite && m.bioavailability > 0.0 && m.bioavailability <= 1.0,
                          "bioavailability must be in (0, 1]")
            if let t = m.typicalIntervalHours { try pkRequire(t.isFinite && t > 0.0, "typicalIntervalHours must be > 0") }
            try m.fedEffect?.validate()
        case .bimodalRelease(let m):
            try pkRequire(m.halfLifeHours.isFinite && m.halfLifeHours > 0.0, "halfLifeHours must be > 0")
            try pkRequire(m.irTimeToPeakHours.isFinite && m.irTimeToPeakHours >= 0.0, "irTimeToPeakHours must be >= 0")
            try pkRequire(m.bioavailability.isFinite && m.bioavailability > 0.0 && m.bioavailability <= 1.0,
                          "bioavailability must be in (0, 1]")
            try pkRequire(m.immediateFraction.isFinite && m.immediateFraction >= 0.0 && m.immediateFraction <= 1.0,
                          "immediateFraction must be in [0, 1]")
            try pkRequire(m.erLagHours.isFinite && m.erLagHours >= 0.0, "erLagHours must be >= 0")
            try pkRequire(m.erDurationHours.isFinite && m.erDurationHours > 0.0, "erDurationHours must be > 0")
        case .saturableEthanol(let m):
            try pkRequire(m.zeroOrderBetaGdLPerHour.isFinite && m.zeroOrderBetaGdLPerHour > 0.0,
                          "zeroOrderBetaGdLPerHour must be finite and > 0")
            try pkRequire(m.holfordVmaxGramsPerHourAt70Kg.isFinite && m.holfordVmaxGramsPerHourAt70Kg > 0.0,
                          "holfordVmaxGramsPerHourAt70Kg must be finite and > 0")
            try pkRequire(m.michaelisKmGdL.isFinite && m.michaelisKmGdL > 0.0, "michaelisKmGdL must be finite and > 0")
            try pkRequire(m.clearThresholdGdL.isFinite && m.clearThresholdGdL > 0.0, "clearThresholdGdL must be finite and > 0")
        case .tissueSaturation(let m):
            try pkRequire(m.maintenanceDaysToSaturation > 0, "maintenanceDaysToSaturation must be > 0")
            try pkRequireKotlinInt(m.maintenanceDaysToSaturation, m.loadingDaysToSaturation, m.washoutDays)
            try pkRequire(m.loadingDoseGramsPerDay.isFinite && m.loadingDoseGramsPerDay > 0.0,
                          "loadingDoseGramsPerDay must be finite and > 0")
            try pkRequire(m.loadingDaysToSaturation > 0, "loadingDaysToSaturation must be > 0")
            try pkRequire(m.washoutDays > 0, "washoutDays must be > 0")
        case .homeostaticIntake:
            break
        case .tissueStore(let m):
            try pkRequire(!m.linkedBiomarkerKey.isKotlinBlank, "linkedBiomarkerKey must not be blank")
            try pkRequire(m.washoutDays > 0, "washoutDays must be > 0")
            try pkRequireKotlinInt(m.washoutDays, m.steadyStateWeeks.lowerBound, m.steadyStateWeeks.upperBound)
        case .phaseEnvelope(let m):
            try pkRequire(m.isValid, "phase envelope minutes must be finite, >= 0, min <= max, total > 0 and total >= onset")
        }
    }
}

extension TitrationStep {
    public func validate() throws {
        try doseQuantity.validate()
        try pkRequire(stepIndex >= 0, "stepIndex must be >= 0")
        try pkRequire(intervalHours.isFinite && intervalHours > 0.0, "intervalHours must be finite and > 0")
        try pkRequire(durationDays > 0, "durationDays must be > 0")
        // D34 B1: Kotlin `Int` is 32-bit, so `durationDays * 86_400` can never overflow a Long there.
        try pkRequireKotlinInt(stepIndex, durationDays)
    }
}

extension PkCompoundSpec {
    /// Kotlin `PkCompoundSpec.init` plus the invariants of every nested value it holds.
    public func validate() throws {
        try pkRequire(!id.isKotlinBlank, "compound id must not be blank")
        try pkRequire(!name.isKotlinBlank, "compound name must not be blank")
        try defaultDose.validate()
        try pkRequire(defaultDose.family == unitFamily,
                      "defaultDose family (\(defaultDose.family.rawValue)) must match compound unitFamily (\(unitFamily.rawValue))")
        try model.validate()
        try provenance.validate()
        for step in titrationCadence { try step.validate() }
    }

    public var isUserOverride: Bool { provenance.sourceTier == .userOverride }

    /// Copy with a personal half-life override, tagged `USER_OVERRIDE`. Refuses non-first-order models.
    package func withUserOverrideHalfLife(_ overrideHalfLifeHours: Double,
                                         overrideNote: String = "Personal half-life override supplied by wearer.") throws -> PkCompoundSpec {
        try pkRequire(overrideHalfLifeHours.isFinite && overrideHalfLifeHours > 0.0, "overrideHalfLifeHours must be finite and > 0")
        var copy = self
        switch model {
        case .bateman1Comp(var m):
            m.halfLifeHours = overrideHalfLifeHours
            copy.model = .bateman1Comp(m)
        case .bimodalRelease(var m):
            m.halfLifeHours = overrideHalfLifeHours
            copy.model = .bimodalRelease(m)
        default:
            throw PkInvalidArgument("Personal half-life override is only valid for first-order kinetic models, not \(model.kotlinSimpleName)")
        }
        copy.provenance.sourceTier = .userOverride
        copy.provenance.citation = "Personal override (\(javaFormatFixed(overrideHalfLifeHours, 2)) h) · Base: \(provenance.citation)"
        copy.qualitativeNotes = "\(overrideNote) \(qualitativeNotes)".kotlinTrimmed
        return copy
    }
}

extension KineticModel {
    var kotlinSimpleName: String {
        switch self {
        case .bateman1Comp: "Bateman1Comp"
        case .bimodalRelease: "BimodalRelease"
        case .saturableEthanol: "SaturableEthanol"
        case .tissueSaturation: "TissueSaturation"
        case .homeostaticIntake: "HomeostaticIntake"
        case .tissueStore: "TissueStore"
        case .phaseEnvelope: "PhaseEnvelope"
        }
    }
}

// MARK: - Engine inputs

public enum StepAdvanceMode: String, Codable, Sendable, CaseIterable {
    case calendar = "CALENDAR"
    case actualDoseAligned = "ACTUAL_DOSE_ALIGNED"
}

/// Recurring dosing / titration regimen. Never alters confirmed dose history.
public struct DoseSchedule: Sendable, Hashable {
    public var id: String
    public var compoundId: String
    public var startEpochSec: Int64 {
        // Another start is another first day, until something gives that day.
        didSet { if startEpochSec != oldValue { startDayIso = nil } }
    }
    public var active: Bool
    public var steps: [TitrationStep]
    public var route: Route
    public var formulation: Formulation
    public var note: String
    public var programId: String?
    public var stackRecipeId: String?
    public var trialId: String?
    public var endEpochSec: Int64?
    public var cycleOnDays: Int?
    public var cycleOffDays: Int?
    public var cycleAnchorDayIso: String?
    public var stepAdvanceMode: StepAdvanceMode
    public var rotateInjectionSites: Bool
    public var sitePolicy: InjectionSitePolicy?
    public var allowedSites: [InjectionSite]?
    /// The day of its first dose, a 04:00 day. With `targetLocalMin` on each step it says when every dose falls, wherever the
    /// phone is. The store sets both when it saves a schedule. `startEpochSec` stays for older builds, and decides nothing then.
    public var startDayIso: String?
    /// False for one from an older build that nobody knows the zone of. `startDayIso` is then the day on this phone's clock, for the pages
    /// to count from and to say so. The store reads this and never writes it.
    public internal(set) var isFirstDayKnown = true

    public init(id: String, compoundId: String, startEpochSec: Int64, active: Bool = true, steps: [TitrationStep],
                route: Route = .oral, formulation: Formulation = .immediateRelease, note: String = "",
                programId: String? = nil, stackRecipeId: String? = nil, trialId: String? = nil,
                endEpochSec: Int64? = nil, cycleOnDays: Int? = nil, cycleOffDays: Int? = nil,
                cycleAnchorDayIso: String? = nil, stepAdvanceMode: StepAdvanceMode = .calendar,
                rotateInjectionSites: Bool = false, sitePolicy: InjectionSitePolicy? = nil,
                allowedSites: [InjectionSite]? = nil, startDayIso: String? = nil) throws {
        try pkRequire(!id.isKotlinBlank, "schedule id must not be blank")
        try pkRequire(startDayIso.map { PkLocalDate(iso: $0) != nil } ?? true, "startDayIso must be YYYY-MM-DD")
        try pkRequire(!compoundId.isKotlinBlank, "compoundId must not be blank")
        try pkRequire(!steps.isEmpty, "schedule must define at least one step")
        if let on = cycleOnDays { try pkRequire(on > 0, "cycleOnDays must be > 0") }
        if let off = cycleOffDays { try pkRequire(off >= 0, "cycleOffDays must be >= 0") }
        if let end = endEpochSec { try pkRequire(end >= startEpochSec, "endEpochSec must be >= startEpochSec") }
        self.id = id
        self.compoundId = compoundId
        self.startEpochSec = startEpochSec
        self.active = active
        self.steps = steps
        self.route = route
        self.formulation = formulation
        self.note = note
        self.programId = programId
        self.stackRecipeId = stackRecipeId
        self.trialId = trialId
        self.endEpochSec = endEpochSec
        self.cycleOnDays = cycleOnDays
        self.cycleOffDays = cycleOffDays
        self.cycleAnchorDayIso = cycleAnchorDayIso
        self.stepAdvanceMode = stepAdvanceMode
        self.rotateInjectionSites = rotateInjectionSites
        self.sitePolicy = sitePolicy
        self.allowedSites = allowedSites
        self.startDayIso = startDayIso
    }
}

public struct PkDoseInput: Sendable, Hashable {
    public var id: String
    public var compoundId: String
    public var quantity: DoseQuantity
    public var takenAtEpochSec: Int64
    public var route: Route
    public var formulation: Formulation
    public var fedState: FedState
    public var doseUnknown: Bool
    public var overrideHalfLifeHours: Double?
    public var scheduleId: String?
    public var utcOffsetSeconds: Int?
    /// The step of `scheduleId` this dose was offered at. `ScheduleProgress` counts it there.
    public var scheduleStepIndex: Int?
    /// The slot it was taken from (`DoseEvent.externalRefId`), so that a plan knows which dose is behind it.
    public var slotKey: String?
    /// The mass a dose typed in mL held, by the strength of the vial it came from (`DoseEvent.heldMg`).
    public var heldMg: Double?
    /// The dose's row is there and cannot be read (`DoseEvent.unreadable`). `doseUnknown` is true then as well.
    public var isUnreadable = false
    /// Set when a stored dose omitted `"route"` or carried an unrecognized route code, so route-specific PK curves are not fabricated.
    public var isRouteUnrecorded = false
    /// False only when a wire record omitted `route` without marking it unrecorded, so the solver uses the compound's own default route instead of `.oral`.
    public var hasExplicitRoute = true

    public var recordedRoute: Route? {
        isRouteUnrecorded || !hasExplicitRoute ? nil : route
    }

    public init(id: String, compoundId: String, quantity: DoseQuantity, takenAtEpochSec: Int64, route: Route = .oral,
                formulation: Formulation = .immediateRelease, fedState: FedState = .auto, doseUnknown: Bool = false,
                overrideHalfLifeHours: Double? = nil, scheduleId: String? = nil, utcOffsetSeconds: Int? = nil) throws {
        try PkDoseInput.check(utcOffsetSeconds: utcOffsetSeconds, overrideHalfLifeHours: overrideHalfLifeHours)
        try quantity.validate()
        self.id = id
        self.compoundId = compoundId
        self.quantity = quantity
        self.takenAtEpochSec = takenAtEpochSec
        self.route = route
        self.formulation = formulation
        self.fedState = fedState
        self.doseUnknown = doseUnknown
        self.overrideHalfLifeHours = overrideHalfLifeHours
        self.scheduleId = scheduleId
        self.utcOffsetSeconds = utcOffsetSeconds
    }

    static func check(utcOffsetSeconds: Int?, overrideHalfLifeHours: Double?) throws {
        try pkRequire(utcOffsetSeconds.map { (-64_800...64_800).contains($0) } ?? true, "utcOffsetSeconds must be in -64800..64800")
        if let o = overrideHalfLifeHours { try pkRequire(o.isFinite && o > 0.0, "overrideHalfLifeHours must be finite and > 0") }
    }

    /// The dose's recorded capture offset, falling back to `fallback` when unset.
    public func captureZoneOr(_ fallback: PkZone) -> PkZone { utcOffsetSeconds.map(PkZone.fixed(offsetSec:)) ?? fallback }

    /// This dose in the units `compound` is solved in: as it was typed, or the mass its mL held for a compound measured by
    /// mass. Nil when neither is known, so a volume of unknown strength is never read as a mass.
    public func measured(for compound: PkCompoundSpec) -> PkDoseInput? {
        if quantity.family == compound.unitFamily { return self }
        guard quantity.family == .volume, compound.unitFamily == .mass, let heldMg, heldMg > 0 else { return nil }
        var dose = self
        dose.quantity = DoseQuantity(heldMg, .mg)
        return dose
    }
}

/// The stored doses of one compound that no level and no sum can have, because nobody knows how much they were in the unit it is
/// measured in, or because their row cannot be read. Such a dose is never read as 0, and never as its own figure in another unit. An answer that left one out has this
/// beside it, and a page prints `text` as it is.
public struct DosesLeftOut: Codable, Sendable, Hashable {
    public let count: Int
    /// Taken, and no amount was recorded.
    public let withoutAmount: Int
    /// In mL, and nobody knows how strong it was.
    public let withoutStrength: Int
    /// In a unit that says nothing of this compound, such as IU of one that is measured in mg.
    public let inOtherUnit: Int
    /// Stored, and the row cannot be read.
    public let unreadable: Int
    /// `2 doses left out, not in mg`, or `3 doses left out: 1 with no amount, 2 not in mg`.
    public let text: String

    fileprivate init?(_ doses: [PkDoseInput], of compound: PkCompoundSpec) {
        guard !doses.isEmpty else { return nil }
        count = doses.count
        unreadable = doses.filter(\.isUnreadable).count
        withoutAmount = doses.filter { $0.doseUnknown && !$0.isUnreadable }.count
        withoutStrength = doses.filter { !$0.doseUnknown && $0.quantity.family == .volume }.count
        inOtherUnit = count - withoutAmount - withoutStrength - unreadable
        let why = [(withoutAmount, "with no amount"), (withoutStrength, "in mL of unknown strength"),
                   (inOtherUnit, "not in \(compound.unitFamily.canonicalUnit.symbol)"),
                   (unreadable, "that cannot be read")].filter { $0.0 > 0 }
        let start = "\(count) \(count == 1 ? "dose" : "doses") left out"
        // `1 dose left out, it cannot be read` beside `1 dose left out, not in mg`.
        text = unreadable == count ? "\(start), \(count == 1 ? "it" : "they") cannot be read"
            : why.count == 1 ? "\(start), \(why[0].1)" : "\(start): " + why.map { "\($0.0) \($0.1)" }.joined(separator: ", ")
    }
}

extension PkCompoundSpec {
    /// Whether this compound's model can produce a curve for `dose` without guessing an unrecorded route.
    public func canSolve(_ dose: PkDoseInput) -> Bool {
        guard !dose.doseUnknown, dose.measured(for: self) != nil else { return false }
        switch model {
        case .bateman1Comp, .bimodalRelease: return !dose.isRouteUnrecorded
        default: return true
        }
    }

    /// The stored `doses` of this compound that it can be solved with, in its own units (`PkDoseInput.measured`), and those that it
    /// cannot. Every level and every sum of stored doses is made of the first, and its answer has the second.
    public func usable(_ doses: [PkDoseInput]) -> (doses: [PkDoseInput], leftOut: DosesLeftOut?) {
        var usable: [PkDoseInput] = [], rest: [PkDoseInput] = []
        for dose in doses {
            if !dose.doseUnknown, let measured = dose.measured(for: self) { usable.append(measured) } else { rest.append(dose) }
        }
        return (usable, DosesLeftOut(rest, of: self))
    }
}

public struct PkBodyContext: Sendable, Hashable {
    public let weightKg: Double
    public let sex: String
    /// Nobody gave a weight, and `weightKg` is the 75 kg of `standard`.
    public let isWeightAssumed: Bool

    public init(weightKg: Double, sex: String = "unspecified") throws {
        try pkRequire(weightKg.isFinite && weightKg > 0.0, "weightKg must be finite and > 0")
        self.init(unchecked: weightKg, sex, isWeightAssumed: false)
    }

    /// The default body (75 kg, unspecified), which always satisfies the invariant.
    public static let standard = PkBodyContext(unchecked: 75.0, "unspecified", isWeightAssumed: true)
    private init(unchecked weightKg: Double, _ sex: String, isWeightAssumed: Bool) {
        self.weightKg = weightKg
        self.sex = sex
        self.isWeightAssumed = isWeightAssumed
    }

    /// `Assumes 75 kg`, for every page that prints a level of one of `compounds` worked out for this body. Nil when the weight was given,
    /// and for compounds whose level does not depend on it: only that of alcohol does.
    public func weightAssumed(for compounds: some Sequence<PkCompoundSpec>) -> String? {
        guard isWeightAssumed, compounds.contains(where: { if case .saturableEthanol = $0.model { true } else { false } }) else { return nil }
        return GooseFormatter.assumes(kilograms: Int(weightKg.rounded()), centimetres: nil, years: nil)
    }

    /// The wearer's body from whatever a profile or weigh-in supplied, never throwing. What it takes for a weight that nobody gave is
    /// marked (`isWeightAssumed`).
    ///
    /// The two fallbacks are independent, as in Kotlin `PkSnapshotLoader.readBodyContext`: a missing, zero, negative or
    /// non-finite weight reads `.standard`'s 75 kg, and a missing or blank sex reads "unspecified", never "male"
    /// (guessing sex from nothing moves an ethanol peak by about 10 %). Both missing is exactly `.standard`. A given sex
    /// is kept, trimmed; `PkEthanolModel.widmarkFactor` reads it.
    public static func resolved(weightKg: Double?, sex: String?) -> PkBodyContext {
        let given = weightKg.flatMap { $0.isFinite && $0 > 0.0 ? $0 : nil }
        let trimmed = sex?.kotlinTrimmed ?? ""
        return PkBodyContext(unchecked: given ?? standard.weightKg, trimmed.isEmpty ? standard.sex : trimmed, isWeightAssumed: given == nil)
    }
}

// MARK: - Engine outputs

public struct PkSamplePoint: Sendable, Hashable {
    public var epochSec: Int64
    public var centralCanonical: Double
    public var totalCanonical: Double
    public var isProjected: Bool
    public var centralLowCanonical: Double?
    public var centralHighCanonical: Double?

    public init(epochSec: Int64, centralCanonical: Double, totalCanonical: Double, isProjected: Bool = false,
                centralLowCanonical: Double? = nil, centralHighCanonical: Double? = nil) {
        self.epochSec = epochSec
        self.centralCanonical = centralCanonical
        self.totalCanonical = totalCanonical
        self.isProjected = isProjected
        self.centralLowCanonical = centralLowCanonical
        self.centralHighCanonical = centralHighCanonical
    }

    public var depotCanonical: Double { (totalCanonical - centralCanonical).coerceAtLeast(0.0) }
}

public struct EthanolSamplePoint: Sendable, Hashable {
    public var epochSec: Int64
    public var zeroOrderGdL: Double
    public var michaelisMentenGdL: Double
    public var mmLowGdL: Double?
    public var mmHighGdL: Double?

    public init(epochSec: Int64, zeroOrderGdL: Double, michaelisMentenGdL: Double,
                mmLowGdL: Double? = nil, mmHighGdL: Double? = nil) {
        self.epochSec = epochSec
        self.zeroOrderGdL = zeroOrderGdL
        self.michaelisMentenGdL = michaelisMentenGdL
        self.mmLowGdL = mmLowGdL
        self.mmHighGdL = mmHighGdL
    }
}

public struct SteadyStateSummary: Sendable, Hashable {
    public var intervalHours: Double
    public var accumulationRatio: Double
    public var steadyStateTmaxHours: Double
    public var steadyStateTroughCanonical: Double
    public var steadyStatePeakCanonical: Double
    public var hoursTo90Pct: Double
    public var hoursTo95Pct: Double
    public var hoursTo97Pct: Double
    public var exactWashoutHoursTo3Pct: Double
    public var currentFractionOfSteadyStatePeak: Double?
}

/// Kotlin `sealed interface PkCurveResult`.
public enum PkCurveResult: Sendable, Hashable {
    case systemicMass(SystemicMassCurve)
    case ethanolBac(EthanolBacCurve)
    case saturationTimeline(SaturationTimeline)
    case nonKinetic(NonKinetic)
    case phaseEnvelope(PhaseEnvelopeCurve)

    public static let phaseEnvelopeDisclaimer = "Duration phase window (dose.wiki CC0) — not blood concentration"

    public var compoundId: String {
        switch self {
        case .systemicMass(let c): c.compoundId
        case .ethanolBac(let c): c.compoundId
        case .saturationTimeline(let c): c.compoundId
        case .nonKinetic(let c): c.compoundId
        case .phaseEnvelope(let c): c.compoundId
        }
    }

    public struct SystemicMassCurve: Sendable, Hashable {
        public var compoundId: String
        public var displayUnit: DoseUnit
        public var points: [PkSamplePoint]
        public var peakCanonical: Double
        public var clearBelowThresholdEpochSec: Int64?
        public var steadyStateEstimate: SteadyStateSummary?
        public var hasUnknownDose: Bool = false
        public var provenanceTier: PkProvenanceTier = .peerReviewedClinical
        public var clearBelowLowEpochSec: Int64?
        public var clearBelowHighEpochSec: Int64?
        public var halfLifeRangeHoursUsed: ClosedRange<Double>?
        public var isRibbonCollapsed: Bool = false

        public init(compoundId: String, displayUnit: DoseUnit, points: [PkSamplePoint], peakCanonical: Double,
                    clearBelowThresholdEpochSec: Int64? = nil, steadyStateEstimate: SteadyStateSummary? = nil,
                    hasUnknownDose: Bool = false, provenanceTier: PkProvenanceTier = .peerReviewedClinical,
                    clearBelowLowEpochSec: Int64? = nil, clearBelowHighEpochSec: Int64? = nil,
                    halfLifeRangeHoursUsed: ClosedRange<Double>? = nil, isRibbonCollapsed: Bool = false) {
            self.compoundId = compoundId
            self.displayUnit = displayUnit
            self.points = points
            self.peakCanonical = peakCanonical
            self.clearBelowThresholdEpochSec = clearBelowThresholdEpochSec
            self.steadyStateEstimate = steadyStateEstimate
            self.hasUnknownDose = hasUnknownDose
            self.provenanceTier = provenanceTier
            self.clearBelowLowEpochSec = clearBelowLowEpochSec
            self.clearBelowHighEpochSec = clearBelowHighEpochSec
            self.halfLifeRangeHoursUsed = halfLifeRangeHoursUsed
            self.isRibbonCollapsed = isRibbonCollapsed
        }
    }

    public struct EthanolBacCurve: Sendable, Hashable {
        public var compoundId: String
        public var points: [EthanolSamplePoint]
        public var peakZeroOrderBacGdL: Double
        public var peakMichaelisMentenBacGdL: Double
        public var zeroOrderClearedByEpochSec: Int64?
        public var michaelisMentenClearedByEpochSec: Int64?
        /// Conservative `max(Widmark zero-order, Michaelis-Menten)` clearance projection.
        public var clearedByEpochSec: Int64?
        public var disclaimer: String
        public var hasUnknownDose: Bool = false
        public var clearedByFastEpochSec: Int64?
        public var clearedBySlowEpochSec: Int64?

        public init(compoundId: String, points: [EthanolSamplePoint], peakZeroOrderBacGdL: Double,
                    peakMichaelisMentenBacGdL: Double, zeroOrderClearedByEpochSec: Int64? = nil,
                    michaelisMentenClearedByEpochSec: Int64? = nil, clearedByEpochSec: Int64? = nil, disclaimer: String,
                    hasUnknownDose: Bool = false, clearedByFastEpochSec: Int64? = nil, clearedBySlowEpochSec: Int64? = nil) {
            self.compoundId = compoundId
            self.points = points
            self.peakZeroOrderBacGdL = peakZeroOrderBacGdL
            self.peakMichaelisMentenBacGdL = peakMichaelisMentenBacGdL
            self.zeroOrderClearedByEpochSec = zeroOrderClearedByEpochSec
            self.michaelisMentenClearedByEpochSec = michaelisMentenClearedByEpochSec
            self.clearedByEpochSec = clearedByEpochSec
            self.disclaimer = disclaimer
            self.hasUnknownDose = hasUnknownDose
            self.clearedByFastEpochSec = clearedByFastEpochSec
            self.clearedBySlowEpochSec = clearedBySlowEpochSec
        }

        public var peakBacGdL: Double { kotlinMax(peakZeroOrderBacGdL, peakMichaelisMentenBacGdL) }
    }

    public struct SaturationTimeline: Sendable, Hashable {
        public var compoundId: String
        /// `(dayIso, fraction)` pairs.
        public var dailySaturationFraction: [DayFraction]
        public var currentSaturationPct: Double
        public var estimatedWashoutDays: Int
        public var hasUnknownDose: Bool = false

        public struct DayFraction: Sendable, Hashable {
            public var dayIso: String
            public var fraction: Double
        }
    }

    public struct NonKinetic: Sendable, Hashable {
        public var compoundId: String
        public var reason: String
        public var linkedBiomarkerKey: String?
        public var linkedTelemetry: String?
        public var absorptionWindowHours: ClosedRange<Double>?
        public var halfLifeHours: Double?

        public init(compoundId: String, reason: String, linkedBiomarkerKey: String? = nil, linkedTelemetry: String? = nil,
                    absorptionWindowHours: ClosedRange<Double>? = nil, halfLifeHours: Double? = nil) {
            self.compoundId = compoundId
            self.reason = reason
            self.linkedBiomarkerKey = linkedBiomarkerKey
            self.linkedTelemetry = linkedTelemetry
            self.absorptionWindowHours = absorptionWindowHours
            self.halfLifeHours = halfLifeHours
        }
    }

    /// Relative `0...1` subjective duration phase envelope with a non-crossing `[fast, slow]` ribbon. Never plasma
    /// concentration.
    public struct PhaseEnvelopeCurve: Sendable, Hashable {
        public var compoundId: String
        public var points: [PkSamplePoint]
        public var peakIntensity: Double
        public var onsetNominalEpochSec: Int64?
        public var peakStartNominalEpochSec: Int64?
        public var peakEndNominalEpochSec: Int64?
        public var offsetEndFastEpochSec: Int64?
        public var offsetEndNominalEpochSec: Int64?
        public var offsetEndSlowEpochSec: Int64?
        public var disclaimer: String = PkCurveResult.phaseEnvelopeDisclaimer
        public var hasUnknownDose: Bool = false

        public init(compoundId: String, points: [PkSamplePoint], peakIntensity: Double, onsetNominalEpochSec: Int64? = nil,
                    peakStartNominalEpochSec: Int64? = nil, peakEndNominalEpochSec: Int64? = nil,
                    offsetEndFastEpochSec: Int64? = nil, offsetEndNominalEpochSec: Int64? = nil,
                    offsetEndSlowEpochSec: Int64? = nil, disclaimer: String = PkCurveResult.phaseEnvelopeDisclaimer,
                    hasUnknownDose: Bool = false) {
            self.compoundId = compoundId
            self.points = points
            self.peakIntensity = peakIntensity
            self.onsetNominalEpochSec = onsetNominalEpochSec
            self.peakStartNominalEpochSec = peakStartNominalEpochSec
            self.peakEndNominalEpochSec = peakEndNominalEpochSec
            self.offsetEndFastEpochSec = offsetEndFastEpochSec
            self.offsetEndNominalEpochSec = offsetEndNominalEpochSec
            self.offsetEndSlowEpochSec = offsetEndSlowEpochSec
            self.disclaimer = disclaimer
            self.hasUnknownDose = hasUnknownDose
        }
    }
}

package enum MultiCompoundYAxisMode: String, Sendable, Hashable, CaseIterable {
    case exactSingleCompound = "EXACT_SINGLE_COMPOUND", normalizedPctOfPeak = "NORMALIZED_PCT_OF_PEAK"
}

/// `(epochSec, value)` chart point.
package struct PkChartPoint: Sendable, Hashable {
    package var epochSec: Int64
    package var value: Double
    package init(_ epochSec: Int64, _ value: Double) {
        self.epochSec = epochSec
        self.value = value
    }
}

package struct PkNormalizedSeries: Sendable, Hashable {
    package var compoundId: String
    package var compoundName: String
    package var displayUnit: DoseUnit?
    package var peakValue: Double
    /// Exact units when single, or `0...100` % of peak when multi.
    package var points: [PkChartPoint]
}

package struct PkMultiCompoundChartData: Sendable, Hashable {
    package var yAxisMode: MultiCompoundYAxisMode
    package var series: [PkNormalizedSeries]
}

package struct PkForecastTail: Sendable, Hashable {
    package var compoundId: String
    package var displayUnit: DoseUnit
    package var startEpochSec: Int64
    package var endEpochSec: Int64
    package var points: [PkSamplePoint]
    package var plannedDoseEpochsSec: [Int64]
    package var label: String = "Projected if adherent"
}

public struct PkBiometricDayPoint: Sendable, Hashable {
    public var dayIso: String
    public var pkMeanCanonical: Double
    public var pkPeakCanonical: Double
    public var pkTroughCanonical: Double
    public var restingHrBpm: Double?
    public var hrvMs: Double?
    public var titrationStepLabel: String?
}

public struct PkBiometricOverlaySummary: Sendable, Hashable {
    public var compoundId: String
    public var days: [PkBiometricDayPoint]
    public var preStartBaselineRhrBpm: Double?
    public var recent14dMeanRhrBpm: Double?
    public var deltaRhrBpm: Double?
    public var preStartBaselineHrvMs: Double?
    public var recent14dMeanHrvMs: Double?
    public var deltaHrvMs: Double?
    /// The days with a value: of the window before the start, and of the last 14.
    public var preStartRhrDays = 0, recentRhrDays = 0, preStartHrvDays = 0, recentHrvDays = 0
}

package struct PkTrialAdvice: Sendable, Hashable {
    package var compoundId: String
    package var recommendedWashoutDays: Int
    package var exactWashoutHours: Double?
    package var steadyStateRampDays: Int?
    package var isTissueStored: Bool
    package var isNonKinetic: Bool
    package var rationale: String
}

/// Origin of a logged dose event.
public enum DoseSourceKind: String, Codable, Sendable, CaseIterable {
    case manual = "MANUAL", schedule = "SCHEDULE", foodLogMeasured = "FOOD_LOG_MEASURED", foodLogEstimated = "FOOD_LOG_ESTIMATED"

    public var label: String {
        switch self {
        case .manual: "Logged"
        case .schedule: "Scheduled"
        case .foodLogMeasured: "Imported"
        case .foodLogEstimated: "Estimated"
        }
    }

    package static func fromCodeOrDefault(_ raw: String?, default fallback: DoseSourceKind = .manual) -> DoseSourceKind {
        guard let raw, !raw.isKotlinBlank else { return fallback }
        let trimmed = raw.kotlinTrimmed
        return allCases.first { $0.rawValue.equalsIgnoreCase(trimmed) } ?? fallback
    }
}

public enum DoseNoteMood: String, Codable, Sendable, CaseIterable {
    case calm = "CALM", focused = "FOCUSED", energized = "ENERGIZED", smooth = "SMOOTH", jittery = "JITTERY",
         tired = "TIRED", giUpset = "GI_UPSET", wired = "WIRED"

    public var label: String {
        switch self {
        case .calm: "Calm"
        case .focused: "Focused"
        case .energized: "Energized"
        case .smooth: "Smooth"
        case .jittery: "Jittery"
        case .tired: "Tired"
        case .giUpset: "GI Upset"
        case .wired: "Wired"
        }
    }

    static func fromCodeOrNull(_ raw: String?) -> DoseNoteMood? {
        guard let raw, !raw.isKotlinBlank else { return nil }
        let trimmed = raw.kotlinTrimmed
        return allCases.first { $0.rawValue.equalsIgnoreCase(trimmed) }
    }
}

/// Timestamped subjective check-in anchored to a logged `DoseEvent`.
public struct DoseSessionNote: Sendable, Hashable {
    public var id: String
    public var doseId: String
    public var recordedAtEpochSec: Int64
    public var mood: DoseNoteMood?
    public var intensity: Int?
    public var tags: [String]
    public var text: String

    public init(id: String, doseId: String, recordedAtEpochSec: Int64, mood: DoseNoteMood? = nil, intensity: Int? = nil,
                tags: [String] = [], text: String = "") throws {
        try pkRequire(!id.isKotlinBlank, "note id must not be blank")
        try pkRequire(!doseId.isKotlinBlank, "doseId must not be blank")
        if let intensity { try pkRequire((1...5).contains(intensity), "intensity must be in 1..5") }
        self.id = id
        self.doseId = doseId
        self.recordedAtEpochSec = recordedAtEpochSec
        self.mood = mood
        self.intensity = intensity
        self.tags = tags
        self.text = text
    }
}

/// Observed day/night wearable outcome attached to a historical comparison row. No statistical verdicts.
package struct PkDayBodyOutcome: Sendable, Hashable {
    package var dayIso: String
    package var sleepPerfPct: Double?
    package var asleepMinutes: Double?
    package var deepMinutes: Double?
    package var remMinutes: Double?
    package var restingHrBpm: Double?
    package var hrvMs: Double?
    package var recoveryPct: Double?
    package var dayStrain: Double?
    package var rhrNadirOffsetHours: Double?
    package var confounders: Set<String>

    package init(dayIso: String, sleepPerfPct: Double? = nil, asleepMinutes: Double? = nil, deepMinutes: Double? = nil,
                remMinutes: Double? = nil, restingHrBpm: Double? = nil, hrvMs: Double? = nil, recoveryPct: Double? = nil,
                dayStrain: Double? = nil, rhrNadirOffsetHours: Double? = nil, confounders: Set<String> = []) throws {
        try pkRequire(!dayIso.isKotlinBlank, "dayIso must not be blank")
        self.dayIso = dayIso
        self.sleepPerfPct = sleepPerfPct
        self.asleepMinutes = asleepMinutes
        self.deepMinutes = deepMinutes
        self.remMinutes = remMinutes
        self.restingHrBpm = restingHrBpm
        self.hrvMs = hrvMs
        self.recoveryPct = recoveryPct
        self.dayStrain = dayStrain
        self.rhrNadirOffsetHours = rhrNadirOffsetHours
        self.confounders = confounders
    }
}

/// One "Other times like this" row from `PkSimilarDayMatcher`. `doseDiffPct` is `(candidate - target) / target`.
package struct PkSimilarDayMatch: Sendable, Hashable {
    package var referenceDose: DoseEvent
    package var matchTierLabel: String
    package var timeDiffMinutes: Int
    package var doseDiffPct: Double
    package var outcome: PkDayBodyOutcome
}
