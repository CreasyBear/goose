import Foundation

// Swift port of `biohack-core` `Pharmacokinetics.kt` and the `DoseEvent` / `DoseStack` value types it carries.
// The legacy instantaneous caffeine decay stays next to the Bateman path, as on Android (R6 §1.6 H14); neither touches
// the Strand `CaffeineDecay` model.

/// Legacy first-order reference profile kept for source compatibility; new callers use `PkCompoundSpec`.
package struct CompoundPkProfile: Sendable, Hashable {
    package var id: String
    package var name: String
    package var halfLifeHours: Double
    package var timeToPeakHours: Double
    package var defaultDoseMg: Double
    package var bedtimeCautionMg: Double?
    package var bedtimeHighRiskMg: Double?

    package init(id: String, name: String, halfLifeHours: Double, timeToPeakHours: Double, defaultDoseMg: Double,
                bedtimeCautionMg: Double? = nil, bedtimeHighRiskMg: Double? = nil) throws {
        try pkRequire(halfLifeHours > 0.0, "halfLifeHours must be positive")
        try pkRequire(timeToPeakHours >= 0.0, "timeToPeakHours must be >= 0")
        self.id = id
        self.name = name
        self.halfLifeHours = halfLifeHours
        self.timeToPeakHours = timeToPeakHours
        self.defaultDoseMg = defaultDoseMg
        self.bedtimeCautionMg = bedtimeCautionMg
        self.bedtimeHighRiskMg = bedtimeHighRiskMg
    }

    /// For the literal, valid built-in profiles below.
    init(constant id: String, _ name: String, halfLifeHours: Double, timeToPeakHours: Double, defaultDoseMg: Double,
         bedtimeCautionMg: Double? = nil, bedtimeHighRiskMg: Double? = nil) {
        self.id = id
        self.name = name
        self.halfLifeHours = halfLifeHours
        self.timeToPeakHours = timeToPeakHours
        self.defaultDoseMg = defaultDoseMg
        self.bedtimeCautionMg = bedtimeCautionMg
        self.bedtimeHighRiskMg = bedtimeHighRiskMg
    }
}

/// An amount in the wearer's own unit, kept apart from model inputs. `amount` is a plain positive decimal string.
public struct JournalQuantity: Codable, Sendable, Hashable, CustomStringConvertible {
    public let amount: String
    public let unit: String

    private enum CodingKeys: String, CodingKey {
        case amount, unit
    }

    public init(amount: String, unit: String) throws {
        try pkRequire(JournalQuantity.isValid(amount: amount, unit: unit), "Failed requirement.")
        self.amount = amount
        self.unit = unit
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let amount = try container.decode(String.self, forKey: .amount)
        let unit = try container.decode(String.self, forKey: .unit)
        guard JournalQuantity.isValid(amount: amount, unit: unit) else {
            throw DecodingError.dataCorruptedError(
                forKey: .amount,
                in: container,
                debugDescription: "Invalid JournalQuantity(\(amount), \(unit))."
            )
        }
        self.amount = amount
        self.unit = unit
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(amount, forKey: .amount)
        try container.encode(unit, forKey: .unit)
    }

    /// The exact decimal text and unit as recorded, without numeric rounding or conversion.
    public var readout: GooseReadout {
        GooseReadout(parts: [GooseReadoutPart(number: amount, unit: unit)])
    }

    /// Kotlin `BigDecimal.multiply(count).toPlainString()`: the product keeps the amount's scale.
    public func times(_ count: Int) -> JournalQuantity {
        if count == 1 { return self }
        let scale = amount.firstIndex(of: ".").map { amount.distance(from: $0, to: amount.endIndex) - 1 } ?? 0
        var digits = amount.utf8.filter { $0 != UInt8(ascii: ".") }.map { Int($0 - UInt8(ascii: "0")) }
        if digits.isEmpty { digits = [0] }
        // Schoolbook multiply of the unscaled digits by |count|.
        var result = [Int](repeating: 0, count: digits.count + 20)
        var carry = 0
        let factor = count.magnitude
        var pos = result.count - 1
        for d in digits.reversed() {
            let v = UInt(d) * factor + UInt(carry)
            result[pos] = Int(v % 10)
            carry = Int(v / 10)
            pos -= 1
        }
        while carry > 0 {
            result[pos] = carry % 10
            carry /= 10
            pos -= 1
        }
        while result.count > scale + 1 && result.first == 0 { result.removeFirst() }
        var text = result.map(String.init).joined()
        if scale > 0 { text.insert(".", at: text.index(text.endIndex, offsetBy: -scale)) }
        let isZero = !result.contains { $0 != 0 }
        return JournalQuantity(unchecked: (count < 0 && !isZero ? "-" : "") + text, unit: unit)
    }

    private init(unchecked amount: String, unit: String) {
        self.amount = amount
        self.unit = unit
    }

    public var description: String { "\(amount) \(unit)" }

    /// `unit` not blank; `amount` only digits and dots, parsing as a `BigDecimal` greater than zero.
    package static func isValid(amount: String, unit: String) -> Bool {
        // D34 B3: check UTF-8 bytes like Kotlin checks UTF-16 chars; a `Character` test lets "1\u{0301}" through.
        let bytes = amount.utf8
        guard !unit.isKotlinBlank, bytes.allSatisfy({ $0 == 0x2E || (0x30...0x39).contains($0) }) else { return false }
        guard bytes.filter({ $0 == 0x2E }).count <= 1, bytes.contains(where: { $0 != 0x2E }) else { return false }
        return bytes.contains { (0x31...0x39).contains($0) }
    }
}

public struct StackRecipe: Sendable, Hashable {
    public var name: String
    public var signature: String

    public init(name: String, signature: String) throws {
        try pkRequire(!name.isKotlinBlank && !signature.isKotlinBlank, "Failed requirement.")
        self.name = name
        self.signature = signature
    }
}

/// The ordered ids accepted together, including any member later removed.
public struct DoseStack: Sendable, Hashable {
    public var recipe: StackRecipe
    public var version: Int
    public var memberIds: [String]

    public init(recipe: StackRecipe, version: Int, memberIds: [String]) throws {
        try pkRequire(version > 0 && !memberIds.isEmpty && Set(memberIds).count == memberIds.count, "Failed requirement.")
        self.recipe = recipe
        self.version = version
        self.memberIds = memberIds
    }

    public var id: String { memberIds[0] }
}

/// What the columns of a dose's row still say, when the rest of the row cannot be read.
public struct UnreadableDose: Codable, Sendable, Hashable {
    public let amount: Double?
    /// The unit as it is written in the row.
    public let unit: String?

    public init(amount: Double?, unit: String?) {
        self.amount = amount
        self.unit = unit
    }
}

/// Whether a stored dose carried an explicit known route, omitted the key, or held an unknown code.
public enum DoseRouteOrigin: Sendable, Hashable {
    case recorded(Route)
    case omitted
    case unrecognized(String)

    public var recordedRoute: Route? {
        if case .recorded(let r) = self { return r }
        return nil
    }

    var recordedRouteOrOral: Route { recordedRoute ?? .oral }
}

/// A logged dose. The first six fields are the original `BiohackStore` row; the rest default to an oral dose of `doseMg`.
public struct DoseEvent: Sendable, Hashable {
    public var id: String
    public var compoundId: String
    public var compoundName: String
    public var doseMg: Double
    public var takenAtEpochSec: Int64
    public var halfLifeHours: Double
    public var doseAmount: Double
    public var doseUnit: DoseUnit
    public var routeOrigin: DoseRouteOrigin
    public var recordedRoute: Route? {
        if case .recorded(let r) = routeOrigin { return r }
        return nil
    }
    public var route: Route {
        get { recordedRoute ?? .oral }
        set { routeOrigin = .recorded(newValue) }
    }
    public var formulation: Formulation
    public var fedState: FedState
    public var scheduleId: String?
    public var doseUnknown: Bool
    public var note: String
    public var overrideHalfLifeHours: Double?
    public var sourceKind: DoseSourceKind
    public var externalRefId: String?
    public var userModified: Bool
    public var journalQuantity: JournalQuantity?
    public var utcOffsetSeconds: Int?
    public var stack: DoseStack?
    public var injectionSite: InjectionSite?
    public var injectionSiteSource: String?
    public var programId: String?
    public var lotId: String?
    public var presetId: String?
    public var stackCaptureId: String?
    public var scheduleStepIndex: Int?
    public var trialId: String?
    /// Set when the dose's row is there and cannot be read (`SqliteBiohackStore.dose(_:in:)`). The dose then has its id, its time,
    /// its compound and what it was logged for, and no amount: `doseUnknown` is true, so no level and no sum takes it, and
    /// `DosesLeftOut` counts it by this. `userModified` is true as well, because only the user may change or remove it, so nothing
    /// that works doses out again does. It holds its slot and its meal. The store refuses to write or delete it.
    public var unreadable: UnreadableDose?

    /// Derives `legacyUnknown` on read for pre-fix rows with a saved `injectionSite` and no provenance key,
    /// without rewriting stored payloads.
    public var effectiveInjectionSiteSource: String? {
        if let injectionSiteSource { return injectionSiteSource }
        return injectionSite != nil ? "legacyUnknown" : nil
    }

    /// `doseAmount` and `doseUnit` are one value: 250 alone could be 250 µg or 250 mg, so one without the other throws. With
    /// neither the dose is `doseMg`, which says its unit in its name. A dose with no amount may give the unit one is asked in.
    ///
    /// A blank id names nothing, so the dose has none: a slot of a schedule with no program gives its program as "".
    public init(_ id: String, _ compoundId: String, _ compoundName: String, _ doseMg: Double, _ takenAtEpochSec: Int64,
                _ halfLifeHours: Double, doseAmount: Double? = nil, doseUnit: DoseUnit? = nil, route: Route = .oral,
                formulation: Formulation = .immediateRelease, fedState: FedState = .auto, scheduleId: String? = nil,
                doseUnknown: Bool = false, note: String = "", overrideHalfLifeHours: Double? = nil,
                sourceKind: DoseSourceKind = .manual, externalRefId: String? = nil, userModified: Bool = false,
                journalQuantity: JournalQuantity? = nil, utcOffsetSeconds: Int? = nil, stack: DoseStack? = nil,
                injectionSite: InjectionSite? = nil, injectionSiteSource: String? = nil,
                programId: String? = nil, lotId: String? = nil,
                presetId: String? = nil, stackCaptureId: String? = nil, scheduleStepIndex: Int? = nil,
                trialId: String? = nil, routeOrigin: DoseRouteOrigin? = nil) throws {
        let amount = doseAmount ?? doseMg
        try pkRequire(doseAmount == nil || doseUnit != nil, "doseAmount needs its unit")
        try pkRequire(doseAmount != nil || doseUnit == nil || doseUnit == .mg || doseUnknown, "doseUnit needs its amount")
        try pkRequire(utcOffsetSeconds.map { (-64_800...64_800).contains($0) } ?? true, "Failed requirement.")
        try pkRequire(journalQuantity == nil || (doseUnknown && doseMg == 0.0 && amount == 0.0), "Failed requirement.")
        try pkRequire(doseMg >= 0.0, "doseMg must be >= 0")
        try pkRequire(amount >= 0.0, "doseAmount must be >= 0")
        try pkRequire(halfLifeHours >= 0.0, "halfLifeHours must be >= 0")
        if let o = overrideHalfLifeHours { try pkRequire(o.isFinite && o > 0.0, "overrideHalfLifeHours must be finite and > 0") }
        func named(_ id: String?) -> String? { id.flatMap { $0.isKotlinBlank ? nil : $0 } }
        self.id = id
        self.compoundId = compoundId
        self.compoundName = compoundName
        self.doseMg = doseMg
        self.takenAtEpochSec = takenAtEpochSec
        self.halfLifeHours = halfLifeHours
        self.doseAmount = amount
        self.doseUnit = doseUnit ?? .mg
        self.routeOrigin = routeOrigin ?? .recorded(route)
        self.formulation = formulation
        self.fedState = fedState
        self.scheduleId = named(scheduleId)
        self.doseUnknown = doseUnknown
        self.note = note
        self.overrideHalfLifeHours = overrideHalfLifeHours
        self.sourceKind = sourceKind
        self.externalRefId = named(externalRefId)
        self.userModified = userModified
        self.journalQuantity = journalQuantity
        self.utcOffsetSeconds = utcOffsetSeconds
        self.stack = stack
        self.injectionSite = injectionSite
        self.injectionSiteSource = named(injectionSiteSource)
        self.programId = named(programId)
        self.lotId = named(lotId)
        self.presetId = named(presetId)
        self.stackCaptureId = named(stackCaptureId)
        self.scheduleStepIndex = scheduleStepIndex
        self.trialId = named(trialId)
    }

    /// What was taken, for a list, a detail or an Undo message: `0.125 mg`, the journal's own `1.5 cup`, or `amount not
    /// recorded`. Never `0 mg` for a dose whose amount is unknown.
    public var amountText: String {
        if unreadable != nil { return DoseEvent.unreadableText }
        if let journalQuantity { return "\(journalQuantity)" }
        return doseUnknown ? DoseEvent.unknownAmountText : DoseQuantity(doseAmount, doseUnit).exactText
    }

    public static let unknownAmountText = "amount not recorded"
    public static let unreadableText = "cannot be read"
    /// Beside the time of a dose with no `utcOffsetSeconds`, which is then the time on this phone. A build from before doses kept their time
    /// zone saved it, and nobody can say where that was.
    public static let timeZoneNotRecordedText = "time zone not recorded"

    /// `timeZoneNotRecordedText`, or nil for a dose that knows its clock.
    public var timeZoneNote: String? { utcOffsetSeconds == nil ? Self.timeZoneNotRecordedText : nil }

    /// How far from UTC the clock was that this dose was logged by. Nil when none was recorded, and for an offset that no place has.
    var clockOffsetSec: Int? { utcOffsetSeconds.flatMap { abs($0) <= 64_800 ? $0 : nil } }

    /// The dose's recorded capture offset, falling back to `fallback` when unset.
    public func captureZoneOr(_ fallback: PkZone) -> PkZone { utcOffsetSeconds.map(PkZone.fixed(offsetSec:)) ?? fallback }

    /// The mass a dose typed in mL held, worked out from the strength of its own vial when it was saved (0.1 mL at 2.5 mg/mL
    /// is 0.25 mg). Nil for a dose in any other unit, and when no vial says how strong it was.
    public var heldMg: Double? {
        doseUnit.family == .volume && lotId != nil && !doseUnknown && doseMg > 0 ? doseMg : nil
    }

    /// This persisted event as an engine input.
    public func toPkDoseInput() throws -> PkDoseInput {
        var input = try PkDoseInput(
            id: id, compoundId: compoundId, quantity: DoseQuantity(doseAmount, doseUnit), takenAtEpochSec: takenAtEpochSec,
            route: route, formulation: formulation, fedState: fedState, doseUnknown: doseUnknown,
            overrideHalfLifeHours: overrideHalfLifeHours, scheduleId: scheduleId, utcOffsetSeconds: utcOffsetSeconds)
        input.scheduleStepIndex = scheduleStepIndex
        input.slotKey = externalRefId
        input.heldMg = heldMg
        input.isUnreadable = unreadable != nil
        input.isRouteUnrecorded = recordedRoute == nil
        return input
    }
}

struct PkCurvePoint: Sendable, Hashable {
    let epochSec: Int64
    let remainingMg: Double
}

package enum CaffeineRiskTier: String, Sendable, Hashable, CaseIterable {
    case low = "LOW", moderate = "MODERATE", high = "HIGH"

    package var label: String {
        switch self {
        case .low: "CLEAR"
        case .moderate: "CAUTION"
        case .high: "DISRUPTIVE"
        }
    }
}

package struct CaffeineBedtimeAssessment: Sendable, Hashable {
    package var residualMgAtBedtime: Double
    package var totalDailyMg: Double
    package var riskTier: CaffeineRiskTier
    package var hoursSinceLastDose: Double?
    package var summary: String
}

/// Bateman caffeine bedtime assessment: systemic `A_central`, unabsorbed depot, clearance time and provenance tier.
package struct CaffeineBatemanAssessment: Sendable, Hashable {
    /// This and the two amounts below are nil when caffeine was taken and no dose of it can be used: nobody knows what is left then.
    package var base: CaffeineBedtimeAssessment?
    package var depotMgAtBedtime: Double?
    package var totalBodyMgAtBedtime: Double?
    package var clearBelowCautionEpochSec: Int64?
    package var hasUnknownDose: Bool
    package var provenanceTier: PkProvenanceTier
    /// The doses taken that are in none of the amounts here.
    package var dosesLeftOut: DosesLeftOut?
}

package enum MealTimingClass: String, Sendable, Hashable, CaseIterable {
    case optimalFasted = "OPTIMAL_FASTED", borderline = "BORDERLINE", lateMeal = "LATE_MEAL"

    package var label: String {
        switch self {
        case .optimalFasted: "OPTIMAL FAST"
        case .borderline: "BORDERLINE"
        case .lateMeal: "LATE MEAL"
        }
    }
}

package enum MealTimingSource: String, Sendable, Hashable, CaseIterable {
    case foodLog = "FOOD_LOG", manualOverride = "MANUAL_OVERRIDE"

    package var label: String {
        switch self {
        case .foodLog: "FOOD LOG"
        case .manualOverride: "MANUAL"
        }
    }
}

package struct MealTimingAssessment: Sendable, Hashable {
    package var lastMealToBedtimeHours: Double
    package var classification: MealTimingClass
    package var countsAsConfounder: Bool
    package var rhrNadirOffsetHours: Double?
    package var nadirDelayed: Bool?
    package var summary: String
}

package struct ResolvedMealTiming: Sendable, Hashable {
    package var lastMealEpochSec: Int64
    package var source: MealTimingSource
    package var assessment: MealTimingAssessment
}

/// Compound decay curves and meal-timing classification. The legacy instantaneous methods stay for `:app` callers; the
/// Bateman helpers delegate to `PkSolver`.
package enum Pharmacokinetics {
    package static let caffeineHalfLifeHours = 5.5
    package static let caffeineCautionBedtimeMg = 50.0
    package static let caffeineHighRiskBedtimeMg = 100.0

    package static let caffeine = CompoundPkProfile(constant: "caffeine", "Caffeine", halfLifeHours: caffeineHalfLifeHours,
                                                        timeToPeakHours: 0.75, defaultDoseMg: 100.0,
                                                        bedtimeCautionMg: caffeineCautionBedtimeMg,
                                                        bedtimeHighRiskMg: caffeineHighRiskBedtimeMg)
    static let lTheanine = CompoundPkProfile(constant: "l_theanine", "L-Theanine", halfLifeHours: 1.1, timeToPeakHours: 0.75, defaultDoseMg: 200.0)
    static let magnesiumThreonate = CompoundPkProfile(constant: "magnesium_l_threonate", "Magnesium L-Threonate",
                                                           halfLifeHours: 6.0, timeToPeakHours: 2.0, defaultDoseMg: 144.0)
    static let melatonin = CompoundPkProfile(constant: "melatonin", "Melatonin", halfLifeHours: 0.75, timeToPeakHours: 0.5, defaultDoseMg: 0.3)
    static let creatine = CompoundPkProfile(constant: "creatine", "Creatine Monohydrate", halfLifeHours: 3.0, timeToPeakHours: 1.5, defaultDoseMg: 5000.0)
    static let omega3 = CompoundPkProfile(constant: "omega_3", "Omega-3 EPA/DHA", halfLifeHours: 12.0, timeToPeakHours: 4.0, defaultDoseMg: 2000.0)
    static let defaultCatalog = [caffeine, lTheanine, magnesiumThreonate, creatine, omega3, melatonin]

    /// `doseMg * 0.5^(elapsedHours / halfLifeHours)`; 0 before ingestion.
    package static func instantaneousDecayFromSingleDose(doseMg: Double, takenAtEpochSec: Int64, targetEpochSec: Int64,
                                                        halfLifeHours: Double) throws -> Double {
        try pkRequire(halfLifeHours > 0.0, "halfLifeHours must be positive")
        if doseMg <= 0.0 || targetEpochSec < takenAtEpochSec { return 0.0 }
        let elapsedHours = Double(targetEpochSec - takenAtEpochSec) / 3600.0
        return doseMg * pow(0.5, elapsedHours / halfLifeHours)
    }

    static func residualFromSingleDose(_ doseMg: Double, _ takenAtEpochSec: Int64, _ targetEpochSec: Int64,
                                       _ halfLifeHours: Double) throws -> Double {
        try instantaneousDecayFromSingleDose(doseMg: doseMg, takenAtEpochSec: takenAtEpochSec, targetEpochSec: targetEpochSec,
                                             halfLifeHours: halfLifeHours)
    }

    static func residualMgAt(_ doses: [DoseEvent], _ targetEpochSec: Int64, compoundIdFilter: String? = nil) throws -> Double {
        var sum = 0.0
        for d in doses where !d.doseUnknown && d.halfLifeHours > 0.0 && (compoundIdFilter == nil || d.compoundId == compoundIdFilter) {
            sum += try instantaneousDecayFromSingleDose(doseMg: d.doseMg, takenAtEpochSec: d.takenAtEpochSec,
                                                        targetEpochSec: targetEpochSec,
                                                        halfLifeHours: d.overrideHalfLifeHours ?? d.halfLifeHours)
        }
        return sum
    }

    static func decayCurve(_ doses: [DoseEvent], _ startEpochSec: Int64, _ endEpochSec: Int64, stepMinutes: Int = 30,
                           compoundIdFilter: String? = nil) throws -> [PkCurvePoint] {
        try pkRequire(stepMinutes >= 1, "stepMinutes must be >= 1")
        if endEpochSec < startEpochSec { return [] }
        let stepSec = Int64(stepMinutes) * 60
        var points: [PkCurvePoint] = []
        var t = startEpochSec
        while t <= endEpochSec {
            points.append(PkCurvePoint(epochSec: t, remainingMg: try residualMgAt(doses, t, compoundIdFilter: compoundIdFilter)))
            t += stepSec
        }
        if points.last?.epochSec != endEpochSec {
            points.append(PkCurvePoint(epochSec: endEpochSec, remainingMg: try residualMgAt(doses, endEpochSec, compoundIdFilter: compoundIdFilter)))
        }
        return points
    }

    private static func isCaffeine(_ d: DoseEvent) -> Bool { d.compoundId.equalsIgnoreCase("caffeine") }

    /// Legacy instantaneous 5.5 h decay at bedtime, kept for `:app` callers. Oral absorption lives in
    /// `assessCaffeineAtBedtimeBateman`.
    package static func assessCaffeineAtBedtime(_ doses: [DoseEvent], bedtimeEpochSec: Int64,
                                               cautionThresholdMg: Double = caffeineCautionBedtimeMg,
                                               highRiskThresholdMg: Double = caffeineHighRiskBedtimeMg) throws -> CaffeineBedtimeAssessment {
        let caffeineDoses = doses.filter { isCaffeine($0) && $0.takenAtEpochSec <= bedtimeEpochSec }
        let residual = try residualMgAt(caffeineDoses, bedtimeEpochSec)
        let total = caffeineDoses.filter { !$0.doseUnknown }.reduce(0.0) { $0 + $1.doseMg }
        let hoursSinceLast = caffeineDoses.map(\.takenAtEpochSec).max().map { Double(bedtimeEpochSec - $0) / 3600.0 }
        return buildCaffeineAssessment(residual: residual, total: total, hoursSinceLast: hoursSinceLast,
                                       cautionThresholdMg: cautionThresholdMg, highRiskThresholdMg: highRiskThresholdMg)
    }

    /// Bateman `A_central(bedtime)` for caffeine (`Tmax 0.75 h`, `t½ 5.5 h` or a personal override, `F 0.99`, meal lag).
    package static func assessCaffeineAtBedtimeBateman(_ doses: [DoseEvent], bedtimeEpochSec: Int64, mealEpochsSec: [Int64] = [],
                                                      overrideHalfLifeHours: Double? = nil,
                                                      cautionThresholdMg: Double = caffeineCautionBedtimeMg,
                                                      highRiskThresholdMg: Double = caffeineHighRiskBedtimeMg) throws -> CaffeineBatemanAssessment {
        let caffeineEvents = doses.filter { isCaffeine($0) && $0.takenAtEpochSec <= bedtimeEpochSec }
        let baseSpec = try overrideHalfLifeHours.map { try PkCompoundCatalog.caffeine.withUserOverrideHalfLife($0) } ?? PkCompoundCatalog.caffeine
        let (inputs, leftOut) = baseSpec.usable(try caffeineEvents.map { ev -> PkDoseInput in
            let explicitOverride = ev.overrideHalfLifeHours
                ?? (ev.halfLifeHours > 0.0 && abs(ev.halfLifeHours - caffeineHalfLifeHours) > 1e-6 ? ev.halfLifeHours : nil)
            var input = try ev.toPkDoseInput()
            input.overrideHalfLifeHours = overrideHalfLifeHours ?? explicitOverride
            try PkDoseInput.check(utcOffsetSeconds: input.utcOffsetSeconds, overrideHalfLifeHours: input.overrideHalfLifeHours)
            return input
        })
        let resolved = try inputs.compactMap { try PkSolver.resolveDoseKinetics(baseSpec, $0, mealEpochsSec: mealEpochsSec) }
        let isKnown = !resolved.isEmpty || (caffeineEvents.isEmpty && leftOut == nil)
        let (centralAtBed, totalBodyAtBed) = try PkSolver.evaluateSuperpositionAt(resolved, bedtimeEpochSec)
        let depotAtBed = (totalBodyAtBed - centralAtBed).coerceAtLeast(0.0)
        let clearBelowCaution = try PkSolver.findClearBelowEpochSec(
            resolved, thresholdCanonical: cautionThresholdMg,
            referenceEpochSec: caffeineEvents.map(\.takenAtEpochSec).min() ?? bedtimeEpochSec)
        let total = inputs.reduce(0.0) { $0 + $1.quantity.toCanonical() }
        let hoursSinceLast = caffeineEvents.map(\.takenAtEpochSec).max().map { Double(bedtimeEpochSec - $0) / 3600.0 }
        let tier: PkProvenanceTier = overrideHalfLifeHours != nil || resolved.contains { $0.dose.overrideHalfLifeHours != nil }
            ? .userOverride : baseSpec.provenance.sourceTier
        let base = buildCaffeineAssessment(residual: centralAtBed, total: total, hoursSinceLast: hoursSinceLast,
                                           cautionThresholdMg: cautionThresholdMg, highRiskThresholdMg: highRiskThresholdMg)
        return CaffeineBatemanAssessment(base: isKnown ? base : nil, depotMgAtBedtime: isKnown ? depotAtBed : nil,
                                         totalBodyMgAtBedtime: isKnown ? totalBodyAtBed : nil,
                                         clearBelowCautionEpochSec: clearBelowCaution,
                                         hasUnknownDose: caffeineEvents.contains { $0.doseUnknown }, provenanceTier: tier, dosesLeftOut: leftOut)
    }

    private static func buildCaffeineAssessment(residual: Double, total: Double, hoursSinceLast: Double?,
                                                cautionThresholdMg: Double, highRiskThresholdMg: Double) -> CaffeineBedtimeAssessment {
        let tier: CaffeineRiskTier = residual >= highRiskThresholdMg ? .high : (residual >= cautionThresholdMg ? .moderate : .low)
        let mg = javaFormatFixed(residual, 0)
        let summary = switch tier {
        case .low: "\(mg) mg residual at bedtime · below sleep-architecture threshold"
        case .moderate: "\(mg) mg residual at bedtime · may blunt slow-wave deep sleep"
        case .high: "\(mg) mg residual at bedtime · elevated adenosine blockade risk"
        }
        return CaffeineBedtimeAssessment(residualMgAtBedtime: residual, totalDailyMg: total, riskTier: tier,
                                         hoursSinceLastDose: hoursSinceLast, summary: summary)
    }

    /// Last-meal-to-bedtime class against digestion recovery and the optional nocturnal RHR nadir offset (hours after
    /// sleep onset; `>= 4.5` h is delayed).
    static func classifyMealTiming(lastMealEpochSec: Int64, bedtimeEpochSec: Int64,
                                          rhrNadirOffsetHours: Double? = nil) -> MealTimingAssessment {
        let deltaHours = Double(bedtimeEpochSec - lastMealEpochSec) / 3600.0
        let classification: MealTimingClass = deltaHours >= 3.0 ? .optimalFasted : (deltaHours >= 2.0 ? .borderline : .lateMeal)
        let nadirDelayed = rhrNadirOffsetHours.map { $0 >= 4.5 }
        let deltaStr = javaFormatFixed(deltaHours.coerceAtLeast(0.0), 1) + "h"
        let nadirStr = rhrNadirOffsetHours.map { javaFormatFixed($0, 1) } ?? "null"
        let summary: String
        if classification == .lateMeal && nadirDelayed == true {
            summary = "\(deltaStr) pre-bed meal coincided with delayed RHR nadir (\(nadirStr)h post-onset)."
        } else if classification == .lateMeal {
            summary = "\(deltaStr) pre-bed (<2h) · digestive load elevates early-night RHR (confounder flagged)."
        } else if classification == .borderline {
            summary = "\(deltaStr) pre-bed (2–3h) · moderate digestion buffer before sleep onset."
        } else if rhrNadirOffsetHours != nil && nadirDelayed == false {
            summary = "\(deltaStr) fasted pre-bed · aligned with early RHR nadir (\(nadirStr)h post-onset)."
        } else {
            summary = "\(deltaStr) fasted pre-bed (>=3h) · optimal window for early nocturnal RHR nadir."
        }
        return MealTimingAssessment(lastMealToBedtimeHours: deltaHours, classification: classification,
                                    countsAsConfounder: classification == .lateMeal, rhrNadirOffsetHours: rhrNadirOffsetHours,
                                    nadirDelayed: nadirDelayed, summary: summary)
    }

    /// The manual override when set, else the food-log last meal; `nil` when neither is logged.
    package static func resolveMealTiming(foodLogLastMealEpochSec: Int64?, manualOverrideEpochSec: Int64?, bedtimeEpochSec: Int64,
                                         rhrNadirOffsetHours: Double? = nil) -> ResolvedMealTiming? {
        let manual = manualOverrideEpochSec.flatMap { $0 > 0 ? $0 : nil }
        let food = foodLogLastMealEpochSec.flatMap { $0 > 0 ? $0 : nil }
        let effective: Int64
        let source: MealTimingSource
        if let manual {
            (effective, source) = (manual, .manualOverride)
        } else if let food {
            (effective, source) = (food, .foodLog)
        } else {
            return nil
        }
        return ResolvedMealTiming(lastMealEpochSec: effective, source: source,
                                  assessment: classifyMealTiming(lastMealEpochSec: effective, bedtimeEpochSec: bedtimeEpochSec,
                                                                 rhrNadirOffsetHours: rhrNadirOffsetHours))
    }
}
