import Foundation

// Record types the `BiohackStore` persists (Android `BiohackStore.kt` top level plus the `biohack-core` value types it
// stores: `Nof1ProtocolEngine`, `BlockBootstrapStats`, `SailingTelemetryEngine`, `BiomarkerVault`, `DoseSupplyEffect`).
// Kotlin `init { require(...) }` is a throwing `init` (PkInvalidArgument); D34 B4: decoders always go through these inits.

/// Kotlin `check(...)` / `IllegalStateException` and the store's own typed failures.
public enum BiohackStoreError: Error, Hashable, Sendable, CustomStringConvertible {
    /// Kotlin `check(...)` failed.
    case illegalState(String)
    /// Kotlin `UnknownSupplyHistory`. No longer thrown: a counter replaced since a dose is left alone when the dose is deleted.
    case unknownSupplyHistory(String)
    /// Kotlin `StackChangedException`.
    case stackChanged(String)
    /// `PRAGMA user_version` is newer than this build understands (Android `SQLiteOpenHelper.onDowngrade` throws).
    case unsupportedSchemaVersion(found: Int, supported: Int)
    /// A read op encountered a pre-v6 database before `biohack.ensureSchema` upgraded it.
    case schemaUpgradeRequired(found: Int, supported: Int)
    /// Migration failed with `SQLITE_FULL`; the pre-upgrade file was preserved untouched.
    case schemaUpgradeDiskFull(needBytes: Int64)
    /// The copy an upgrade keeps first could not be made, or did not read back whole. The upgrade did not run.
    case journalCopyFailed(String)
    // The other failures of an open (`JournalHold.swift` says which of these an error is).
    /// A step of the upgrade failed, and its one transaction was taken back.
    case journalUpdateFailed(String)
    /// There was no room, and it is not known that the open had written nothing by then.
    case journalNoSpace(needBytes: Int64)
    /// SQLite cannot read the file.
    case journalDamaged(String)
    /// Another process or connection held the file for the whole of `SqliteBiohackStore.openDeadline`.
    case journalInUse
    /// Any other cause.
    case journalNotOpened(String)
    // These four are no longer thrown. A refused dose is a `DoseStackCommitError`, or a `PendingDoseBlockedError` before the save,
    // and `DoseRefusal` says why. They stay because the iOS app still names `expiredLot`.
    case expiredLot(lotId: String)
    case unknownLot(lotId: String)
    case lotCompoundMismatch(lotId: String, expectedCompoundId: String, actualCompoundId: String)
    case invalidSiteForRoute(site: String, route: String)
    /// Commit refused because the computed draft hash did not match the preview hash shown to the user.
    case draftHashMismatch

    /// For the log. What the user reads is `hold`, where there is one.
    public var description: String {
        switch self {
        case .illegalState(let m), .unknownSupplyHistory(let m), .stackChanged(let m): m
        case .schemaUpgradeRequired(let found, let supported):
            "schemaUpgradeRequired(found: \(found), supported: \(supported))"
        case .unsupportedSchemaVersion(let found, let supported):
            "unsupportedSchemaVersion(found: \(found), supported: \(supported))"
        case .schemaUpgradeDiskFull(let needBytes): "schemaUpgradeDiskFull(needBytes: \(needBytes))"
        case .journalNoSpace(let needBytes): "journalNoSpace(needBytes: \(needBytes))"
        case .journalCopyFailed(let why): "journalCopyFailed(\(why))"
        case .journalUpdateFailed(let why): "journalUpdateFailed(\(why))"
        case .journalDamaged(let why): "journalDamaged(\(why))"
        case .journalInUse: "journalInUse"
        case .journalNotOpened(let why): "journalNotOpened(\(why))"
        case .expiredLot(let lotId):
            "expiredLot(\(lotId))"
        case .unknownLot(let lotId):
            "unknownLot(\(lotId))"
        case .lotCompoundMismatch(let lotId, let expected, let actual):
            "lotCompoundMismatch(lotId: \(lotId), expected: \(expected), actual: \(actual))"
        case .invalidSiteForRoute(let site, let route):
            "invalidSiteForRoute(site: \(site), route: \(route))"
        case .draftHashMismatch:
            "draftHashMismatch"
        }
    }
}

/// Why doses were not saved, and which of them it was. None of them is stored. One dose saved on its own is at index 0.
public struct DoseStackCommitError: Error, Hashable, Sendable, CustomStringConvertible {
    /// The refused dose's place in the stack.
    public let index: Int
    public let compoundName: String
    /// Which compound, which vial and why, for the phone to word. Nil when the store itself failed.
    public let refusal: DoseRefusal?
    public let detail: String
    /// The reason as one of the older codes. Nil for a newer reason, and when the store itself failed: read `refusal`.
    public var blocker: PendingDoseBlocker? { refusal?.blocker }

    private init(index: Int, compoundName: String, refusal: DoseRefusal?, detail: String) {
        self.index = index
        self.compoundName = compoundName
        self.refusal = refusal
        self.detail = detail
    }

    init(index: Int, _ dose: DoseEvent, _ reason: DoseRefusal.Reason) {
        self.init(index: index, compoundName: dose.compoundName, DoseRefusal(
            reason, compoundId: dose.compoundId, compoundName: dose.compoundName, amount: dose.doseUnknown ? nil : dose.doseAmount,
            unit: dose.doseUnknown ? nil : dose.doseUnit))
    }

    init(index: Int, compoundName: String, _ refusal: DoseRefusal) {
        var placed = refusal
        placed.doseIndex = index
        self.init(index: index, compoundName: compoundName, refusal: placed, detail: refusal.detail)
    }

    /// Dose `index` was refused with `error`, or was the one being saved when the store itself failed with it.
    public init(index: Int, compoundName: String, _ error: any Error) {
        if let refusal = DoseRefusal(error) {
            self.init(index: index, compoundName: compoundName, refusal)
        } else {
            self.init(index: index, compoundName: compoundName, refusal: nil, detail: "\(error)")
        }
    }

    public var description: String {
        "\(compoundName): " + (blocker.map { "\($0.rawValue). " } ?? "") + detail
    }
}

func storeCheck(_ condition: Bool, _ message: @autoclosure () -> String = "Check failed.") throws {
    if !condition { throw BiohackStoreError.illegalState(message()) }
}

public struct StackCompound: Sendable, Hashable {
    /// The compound. A compound can be in several stacks, and twice in one with two amounts, so this names no row.
    public var id: String
    /// Its row, when another one has the compound's id already. The store gives it.
    public internal(set) var rowId: String? = nil
    public var name: String
    public var defaultDoseMg: Double
    public var halfLifeHours: Double
    public var timingLabel: String
    public var active: Bool

    public init(id: String, name: String, defaultDoseMg: Double, halfLifeHours: Double, timingLabel: String, active: Bool = true) {
        self.id = id
        self.name = name
        self.defaultDoseMg = defaultDoseMg
        self.halfLifeHours = halfLifeHours
        self.timingLabel = timingLabel
        self.active = active
    }

    /// Its key in the store.
    var row: String { rowId ?? id }

    /// Whether both are a dose of the same compound in the same stack.
    func isSamePlace(as other: StackCompound) -> Bool {
        id.equalsIgnoreCase(other.id) && CompoundName.isSame(stackName ?? "", other.stackName ?? "")
    }

    /// Whether both say the same, whatever row they are in.
    func isSameDose(as other: StackCompound) -> Bool {
        var other = other
        other.rowId = rowId
        return self == other
    }

    /// The stack it is saved in. Android writes `Stack: Morning Stack | Oral`. Older rows say only when it is taken, and that is then what
    /// a page shows it under. Nil when the label says nothing.
    var stackName: String? {
        let label = timingLabel.kotlinTrimmed, prefix = "stack:"
        guard label.lowercasedUS.hasPrefix(prefix) else { return label.isEmpty ? nil : label }
        let name = String(label.dropFirst(prefix.count).prefix(while: { $0 != "|" })).kotlinTrimmed
        return name.isEmpty ? nil : name
    }
}

/// Explicit wearer-supplied per-compound personal half-life (`USER_OVERRIDE`). Never fabricated.
public struct PkCompoundOverride: Sendable, Hashable {
    public private(set) var compoundId: String
    public private(set) var overrideHalfLifeHours: Double
    public var note: String
    public var updatedAtEpochSec: Int64

    public init(compoundId: String, overrideHalfLifeHours: Double, note: String = "", updatedAtEpochSec: Int64 = 0) throws {
        try pkRequire(!compoundId.isKotlinBlank, "compoundId must not be blank")
        try pkRequire(overrideHalfLifeHours.isFinite && overrideHalfLifeHours > 0.0, "overrideHalfLifeHours must be finite and > 0")
        self.compoundId = compoundId
        self.overrideHalfLifeHours = overrideHalfLifeHours
        self.note = note
        self.updatedAtEpochSec = updatedAtEpochSec
    }

    func withCompoundId(_ id: String) throws -> PkCompoundOverride {
        try PkCompoundOverride(compoundId: id, overrideHalfLifeHours: overrideHalfLifeHours, note: note, updatedAtEpochSec: updatedAtEpochSec)
    }
}

public struct MetabolicDayLog: Sendable, Hashable {
    public var date: String
    public var lastMealEpochSec: Int64?
    public var bedtimeEpochSec: Int64?
    public var alcoholUnits: Double
    public var electrolytesMg: Double
    public var rhrNadirOffsetHours: Double?
    /// Kotlin `Set<ConfounderType>` (a `LinkedHashSet`): unique, in first-seen order, which is the order the stored JSON
    /// array keeps (D39-4, the twin of `DailyTrialObservation.confounders`).
    public var confounders: [ConfounderType] {
        didSet { confounders = DailyTrialObservation.unique(confounders) }
    }
    public var notes: String

    public init(date: String, lastMealEpochSec: Int64? = nil, bedtimeEpochSec: Int64? = nil, alcoholUnits: Double = 0.0,
                electrolytesMg: Double = 0.0, rhrNadirOffsetHours: Double? = nil, confounders: [ConfounderType] = [], notes: String = "") {
        self.date = date
        self.lastMealEpochSec = lastMealEpochSec
        self.bedtimeEpochSec = bedtimeEpochSec
        self.alcoholUnits = alcoholUnits
        self.electrolytesMg = electrolytesMg
        self.rhrNadirOffsetHours = rhrNadirOffsetHours
        self.confounders = DailyTrialObservation.unique(confounders)
        self.notes = notes
    }

    /// Kotlin data-class equality: the confounders compare as a set, whatever their order.
    public static func == (a: Self, b: Self) -> Bool {
        a.date == b.date && a.lastMealEpochSec == b.lastMealEpochSec && a.bedtimeEpochSec == b.bedtimeEpochSec
            && a.alcoholUnits == b.alcoholUnits && a.electrolytesMg == b.electrolytesMg
            && a.rhrNadirOffsetHours == b.rhrNadirOffsetHours && Set(a.confounders) == Set(b.confounders) && a.notes == b.notes
    }

    public func hash(into hasher: inout Hasher) {
        hasher.combine(date)
        hasher.combine(lastMealEpochSec)
        hasher.combine(bedtimeEpochSec)
        hasher.combine(alcoholUnits)
        hasher.combine(electrolytesMg)
        hasher.combine(rhrNadirOffsetHours)
        hasher.combine(Set(confounders))
        hasher.combine(notes)
    }
}

public struct PkFoodSuppression: Sendable, Hashable {
    public let externalRefId: String
    public let reason: String
    public let suppressedAtEpochSec: Int64

    public init(externalRefId: String, reason: String, suppressedAtEpochSec: Int64) throws {
        try pkRequire(!externalRefId.isKotlinBlank, "externalRefId must not be blank")
        try pkRequire(!reason.isKotlinBlank, "reason must not be blank")
        self.externalRefId = externalRefId
        self.reason = reason
        self.suppressedAtEpochSec = suppressedAtEpochSec
    }
}

public struct ScheduledDoseConfirmation: Sendable, Hashable {
    public let scheduleId: String
    public let slotKey: String
    public let doseEvent: DoseEvent
    /// False when the caller asks "Was it taken from this vial?" and has no yes yet (`DoseRefusal.asksIfTaken`).
    public let takenFromVial: Bool

    public init(scheduleId: String, slotKey: String, doseEvent: DoseEvent, takenFromVial: Bool = true) throws {
        try pkRequire(!scheduleId.isKotlinBlank, "scheduleId must not be blank")
        try pkRequire(!slotKey.isKotlinBlank, "slotKey must not be blank")
        self.scheduleId = scheduleId
        self.slotKey = slotKey
        self.doseEvent = doseEvent
        self.takenFromVial = takenFromVial
    }
}

/// Reconstitution / capsule / click-pen preset (`pk_presets`, schema v4, extended v6). Arithmetic metadata only, never advice.
public struct PkPreset: Sendable, Hashable {
    public private(set) var id: String
    public private(set) var compoundId: String
    public private(set) var label: String
    public private(set) var mode: PkPresetMode
    public private(set) var unitStrengthMg: Double?
    public private(set) var vialMg: Double?
    public private(set) var diluentMl: Double?
    public private(set) var defaultCountOrDose: Double
    public private(set) var unit: DoseUnit
    public private(set) var createdAtEpochSec: Int64
    public private(set) var route: Route?
    public private(set) var formulation: Formulation?
    public private(set) var reconstitutedAtEpochSec: Int64?
    public private(set) var expiresAtEpochSec: Int64?
    public private(set) var concentrationMgPerMl: Double?
    public private(set) var activeVialId: String?

    public init(id: String, compoundId: String, label: String, mode: PkPresetMode, unitStrengthMg: Double? = nil, vialMg: Double? = nil,
                diluentMl: Double? = nil, defaultCountOrDose: Double, unit: DoseUnit, createdAtEpochSec: Int64 = 0,
                route: Route? = nil, formulation: Formulation? = nil, reconstitutedAtEpochSec: Int64? = nil,
                expiresAtEpochSec: Int64? = nil, concentrationMgPerMl: Double? = nil, activeVialId: String? = nil) throws {
        try pkRequire(!id.isKotlinBlank, "preset id must not be blank")
        try pkRequire(!compoundId.isKotlinBlank, "preset compoundId must not be blank")
        try pkRequire(!label.isKotlinBlank, "preset label must not be blank")
        try pkRequire(defaultCountOrDose.isFinite && defaultCountOrDose > 0.0, "defaultCountOrDose must be finite and > 0")
        if let v = unitStrengthMg { try pkRequire(v.isFinite && v > 0.0, "unitStrengthMg must be finite and > 0") }
        if let v = vialMg { try pkRequire(v.isFinite && v > 0.0, "vialMg must be finite and > 0") }
        if let v = diluentMl { try pkRequire(v.isFinite && v > 0.0, "diluentMl must be finite and > 0") }
        if let v = concentrationMgPerMl { try pkRequire(v.isFinite && v > 0.0, "concentrationMgPerMl must be finite and > 0") }
        let derivedConc = concentrationMgPerMl ?? {
            if let v = vialMg, let d = diluentMl, d > 0 { return v / d }
            return nil
        }()
        self.id = id
        self.compoundId = compoundId
        self.label = label
        self.mode = mode
        self.unitStrengthMg = unitStrengthMg
        self.vialMg = vialMg
        self.diluentMl = diluentMl
        self.defaultCountOrDose = defaultCountOrDose
        self.unit = unit
        self.createdAtEpochSec = createdAtEpochSec
        self.route = route
        self.formulation = formulation
        self.reconstitutedAtEpochSec = reconstitutedAtEpochSec
        self.expiresAtEpochSec = expiresAtEpochSec
        self.concentrationMgPerMl = derivedConc
        self.activeVialId = activeVialId
    }

    /// The strength of the vial it was made with, for a vial that does not say its own.
    var strength: VialStrength? {
        if let vialMg, let diluentMl, let mixed = VialStrength(DoseQuantity(vialMg, .mg), inMilliliters: diluentMl) { return mixed }
        return concentrationMgPerMl.flatMap { VialStrength(DoseQuantity($0, .mg), inMilliliters: 1) }
    }
}

/// How strong a mixed vial is: how much of its compound one mL holds, in mg or in IU. One is never turned into the other.
public struct VialStrength: Codable, Sendable, Hashable {
    public let perMl: Double
    /// mg or IU.
    public let unit: DoseUnit

    /// `amount` in `water` mL. Nil when either is not a number over 0, and for an amount that is a volume itself.
    public init?(_ amount: DoseQuantity, inMilliliters water: Double) {
        let held = amount.toCanonical() / water
        guard amount.family != .volume, water > 0, held.isFinite, held > 0 else { return nil }
        perMl = held
        unit = amount.family.canonicalUnit
    }

    /// Its mg/mL. Nil for a vial in IU.
    public var mgPerMl: Double? { unit == .mg ? perMl : nil }

    /// The volume that holds `quantity`. Nil for a mass from a vial in IU, for IU from one in mg, and when it is not over 0.
    public func milliliters(of quantity: DoseQuantity) -> Double? {
        let amount = quantity.toCanonical()
        guard amount.isFinite, amount > 0 else { return nil }
        if quantity.family == .volume { return amount }
        return quantity.family == unit.family ? amount / perMl : nil
    }

    /// What `volume` mL of the vial hold.
    public func held(inMilliliters volume: Double) -> DoseQuantity { DoseQuantity(volume * perMl, unit) }
}

/// An amount of one supply, in the unit that supply is kept in: 0.5 mg of a vial, 2 capsules of a box. `DoseQuantity` cannot say
/// it, because nobody doses in capsules.
struct SupplyAmount: Sendable, Hashable {
    let amount: Double
    let unit: String
}

/// What the unit of a supply says, by its label. The label is one that a person picked or typed.
enum SupplyUnit {
    /// How much of the compound there is: a mass, a volume, IU, units on a syringe, clicks of a pen.
    case measure
    /// How many doses there are. Each dose is one, whatever it holds.
    case doses
    /// How many things there are to take: capsules, tablets, pens.
    case pieces

    init(_ label: String) {
        switch label.kotlinTrimmed.lowercasedUS {
        case "mg", "mcg", "ug", "µg", "g", "gm", "ml", "iu", "units", "u100_units", "u-100", "u100", "clicks": self = .measure
        case "dose", "doses", "shot", "shots": self = .doses
        default: self = .pieces
        }
    }

    /// Whether `label` can follow doses of `compound`, so that a count in it goes down by what each dose took. Doses and pieces always
    /// can. A mass follows a mass and IU follow IU. A volume, or the clicks of a pen, needs a preset that says how much is in one.
    ///
    /// `presets` are the compound's own. A compound nobody has described is taken at its word.
    static func fits(_ label: String, compound: PkCompoundSpec?, presets: [PkPreset]) -> Bool {
        guard let compound else { return true }
        switch label.kotlinTrimmed.lowercasedUS {
        case "mg", "mcg", "ug", "µg", "g", "gm": return compound.unitFamily == .mass
        case "iu": return compound.unitFamily == .activity
        case "ml", "units", "u100_units", "u-100", "u100":
            return compound.unitFamily == .volume || presets.contains { $0.strength?.unit.family == compound.unitFamily }
        case "clicks": return compound.unitFamily == .mass && presets.contains { $0.mode == .clickPen && $0.unitStrengthMg != nil }
        default: return true
        }
    }
}

/// What a page has to say beside what is left of a supply. Goose counts what doses took. Where it cannot, it says so and guesses nothing.
public enum SupplyNote: String, Codable, Sendable, CaseIterable {
    /// The count is in a unit that cannot measure this compound, so no dose takes anything off it. It is what was typed, and no more.
    case cannotFollow
    /// Since it was counted last, a dose drew on it and nobody can say how much: an amount that is not recorded, or a mass where nobody
    /// said what one capsule holds.
    case mayBeOff
}

/// The notes of every supply that has one (`BiohackStore.supplyNotes`). A supply that is not here is counted right, as far as Goose knows.
public struct SupplyNotes: Codable, Sendable, Hashable {
    /// By compound id, about what `getInventory` answers.
    public let compounds: [String: SupplyNote]
    /// By the vial's id.
    public let vials: [String: SupplyNote]

    public init(compounds: [String: SupplyNote] = [:], vials: [String: SupplyNote] = [:]) {
        self.compounds = compounds
        self.vials = vials
    }

    public func compound(_ id: String) -> SupplyNote? { compounds[BiohackStoreValidation.normalizeCompoundKey(id)] }
}

/// What is left of a compound (`BiohackStore.getInventory`): what its open vials hold, or what is counted of it by hand.
public struct PkInventoryItem: Sendable, Hashable {
    public private(set) var compoundId: String
    public private(set) var unitLabel: String
    public private(set) var remainingAmount: Double
    public private(set) var lowThreshold: Double
    public private(set) var updatedAtEpochSec: Int64

    public init(compoundId: String, unitLabel: String, remainingAmount: Double, lowThreshold: Double = 0.0, updatedAtEpochSec: Int64 = 0) throws {
        try pkRequire(!compoundId.isKotlinBlank, "inventory compoundId must not be blank")
        try pkRequire(!unitLabel.isKotlinBlank, "inventory unitLabel must not be blank")
        try pkRequire(remainingAmount.isFinite && remainingAmount >= 0.0, "remainingAmount must be finite and >= 0")
        try pkRequire(lowThreshold.isFinite && lowThreshold >= 0.0, "lowThreshold must be finite and >= 0")
        self.compoundId = compoundId
        self.unitLabel = unitLabel
        self.remainingAmount = remainingAmount
        self.lowThreshold = lowThreshold
        self.updatedAtEpochSec = updatedAtEpochSec
    }

    public var isLowSupply: Bool { lowThreshold > 0.0 && remainingAmount <= lowThreshold }

    func with(compoundId: String? = nil, remainingAmount: Double? = nil) throws -> PkInventoryItem {
        try PkInventoryItem(compoundId: compoundId ?? self.compoundId, unitLabel: unitLabel,
                            remainingAmount: remainingAmount ?? self.remainingAmount, lowThreshold: lowThreshold,
                            updatedAtEpochSec: updatedAtEpochSec)
    }
}

extension DoseSourceKind {
    var isFoodDerived: Bool { self == .foodLogMeasured || self == .foodLogEstimated }
}

/// `foodSourceId`: the food entry id inside `food:<id>:<n>`.
func foodSourceId(_ ref: String?) -> String? {
    guard let ref, ref.hasPrefix("food:") else { return nil }
    let rest = ref.dropFirst(5)
    guard let idx = rest.lastIndex(of: ":") else { return String(rest) }
    return String(rest[..<idx])
}

/// SQLite maintenance outcome (`com.noop.stability.DbMaintenanceResult`).
public struct DbMaintenanceResult: Sendable, Hashable {
    public var dbName: String
    public var quickCheckOk: Bool
    public var quickCheckMessage: String
    public var walCheckpointed: Bool
    public var optimized: Bool
    public var sizeBytes: Int64

    public init(dbName: String, quickCheckOk: Bool, quickCheckMessage: String? = nil, walCheckpointed: Bool = true,
                optimized: Bool = true, sizeBytes: Int64 = 0) {
        self.dbName = dbName
        self.quickCheckOk = quickCheckOk
        self.quickCheckMessage = quickCheckMessage ?? (quickCheckOk ? "ok" : "failed")
        self.walCheckpointed = walCheckpointed
        self.optimized = optimized
        self.sizeBytes = sizeBytes
    }
}

// MARK: - N-of-1 trials (`Nof1ProtocolEngine.kt`, `BlockBootstrapStats.kt`)

public enum ProtocolState: String, Sendable, Hashable, CaseIterable {
    case hypothesis = "HYPOTHESIS", baselineGate = "BASELINE_GATE", activeStack = "ACTIVE_STACK", washout = "WASHOUT",
         verdictAudit = "VERDICT_AUDIT", confirmed = "CONFIRMED", inconclusive = "INCONCLUSIVE", negative = "NEGATIVE",
         confounded = "CONFOUNDED"

    public var isTerminal: Bool { self == .confirmed || self == .inconclusive || self == .negative || self == .confounded }
    public var isActiveTrial: Bool { !isTerminal }
}

public enum ConfounderType: String, Codable, Sendable, Hashable, CaseIterable {
    case fever = "FEVER", alcohol = "ALCOHOL", extremeStrain = "EXTREME_STRAIN", lateMeal = "LATE_MEAL", travel = "TRAVEL",
         illness = "ILLNESS"
}

public enum PrimaryMetric: String, Sendable, Hashable, CaseIterable {
    case hrvMs = "HRV_MS", rhrBpm = "RHR_BPM", deepSleepMin = "DEEP_SLEEP_MIN", recoveryPct = "RECOVERY_PCT"
}

public enum EffectDirection: String, Sendable, Hashable, CaseIterable {
    case increase = "INCREASE", decrease = "DECREASE"
}

public struct BlockBootstrapResult: Sendable, Hashable {
    public var metric: PrimaryMetric
    public var pointEstimate: Double
    public var ciLower95: Double
    public var ciUpper95: Double
    public var baselineMeanResidual: Double
    public var activeMeanResidual: Double
    public var baselineCount: Int
    public var activeCount: Int
    public var blockLengthDays: Int
    public var bootstrapIterations: Int
    public var practicalThreshold: Double

    public init(metric: PrimaryMetric, pointEstimate: Double, ciLower95: Double, ciUpper95: Double, baselineMeanResidual: Double,
                activeMeanResidual: Double, baselineCount: Int, activeCount: Int, blockLengthDays: Int, bootstrapIterations: Int,
                practicalThreshold: Double) {
        self.metric = metric
        self.pointEstimate = pointEstimate
        self.ciLower95 = ciLower95
        self.ciUpper95 = ciUpper95
        self.baselineMeanResidual = baselineMeanResidual
        self.activeMeanResidual = activeMeanResidual
        self.baselineCount = baselineCount
        self.activeCount = activeCount
        self.blockLengthDays = blockLengthDays
        self.bootstrapIterations = bootstrapIterations
        self.practicalThreshold = practicalThreshold
    }
}

/// Pre-registered trial protocol (`T-ID`), frozen before baseline collection begins.
public struct FrozenTrialProtocol: Sendable, Hashable {
    public let trialId: String
    public let hypothesisId: String
    public let hypothesisStatement: String
    public let competingHypothesis: String
    public let compound: String
    /// In `doseUnit`, and 0 when the user gave none. The name is from when every dose here was in mg. A page reads `dose`.
    public let doseMg: Double
    /// The unit that can measure the compound: IU for one that is measured in IU.
    public let doseUnit: DoseUnit
    public let timingRule: String
    public let primaryMetric: PrimaryMetric
    public let expectedDirection: EffectDirection
    public let baselineDaysRequired: Int
    public let activeDaysRequired: Int
    public let washoutDays: Int
    public let minAdherencePct: Double
    public let maxConfounderOverlapPct: Double
    public let frozenAtEpochSec: Int64
    public let notes: String
    public let crossoverBlocks: Int
    public let programId: String?
    public let scheduleIds: [String]
    public let compoundIds: [String]
    public let protocolPhases: [String]
    public let titrationAware: Bool

    public init(trialId: String, hypothesisId: String, hypothesisStatement: String, competingHypothesis: String, compound: String,
                doseMg: Double, timingRule: String, primaryMetric: PrimaryMetric, expectedDirection: EffectDirection,
                baselineDaysRequired: Int = 14, activeDaysRequired: Int = 14, washoutDays: Int = 7, minAdherencePct: Double = 80.0,
                maxConfounderOverlapPct: Double = 25.0, frozenAtEpochSec: Int64, notes: String = "", crossoverBlocks: Int = 1,
                programId: String? = nil, scheduleIds: [String] = [], compoundIds: [String] = [],
                protocolPhases: [String] = [], titrationAware: Bool = false, doseUnit: DoseUnit = .mg) throws {
        try pkRequire(!trialId.isKotlinBlank, "trialId must not be blank")
        try pkRequire(!hypothesisId.isKotlinBlank, "hypothesisId must not be blank")
        try pkRequire(!compound.isKotlinBlank, "compound must not be blank")
        try pkRequire(doseMg >= 0.0, "doseMg must not be negative")
        try pkRequire(baselineDaysRequired >= 3, "baselineDaysRequired must be >= 3")
        try pkRequire(activeDaysRequired >= 3, "activeDaysRequired must be >= 3")
        try pkRequire(washoutDays >= 0, "washoutDays must be >= 0")
        try pkRequire((1.0...100.0).contains(minAdherencePct), "minAdherencePct must be in 1..100")
        try pkRequire((0.0...100.0).contains(maxConfounderOverlapPct), "maxConfounderOverlapPct must be in 0..100")
        try pkRequire(crossoverBlocks >= 1, "crossoverBlocks must be >= 1")
        try pkRequireKotlinInt(baselineDaysRequired, activeDaysRequired, washoutDays, crossoverBlocks)
        self.trialId = trialId
        self.hypothesisId = hypothesisId
        self.hypothesisStatement = hypothesisStatement
        self.competingHypothesis = competingHypothesis
        self.compound = compound
        self.doseMg = doseMg
        self.doseUnit = doseUnit
        self.timingRule = timingRule
        self.primaryMetric = primaryMetric
        self.expectedDirection = expectedDirection
        self.baselineDaysRequired = baselineDaysRequired
        self.activeDaysRequired = activeDaysRequired
        self.washoutDays = washoutDays
        self.minAdherencePct = minAdherencePct
        self.maxConfounderOverlapPct = maxConfounderOverlapPct
        self.frozenAtEpochSec = frozenAtEpochSec
        self.notes = notes
        self.crossoverBlocks = crossoverBlocks
        self.programId = programId
        self.scheduleIds = scheduleIds
        self.compoundIds = compoundIds
        self.protocolPhases = protocolPhases
        self.titrationAware = titrationAware
    }

    public var requiresCrossover: Bool { crossoverBlocks < 2 }

    /// The dose that the user gave this trial, for a person to read. Nil when there is none, as for a trial made from a finding of the
    /// journal. Until 24 December 2026 such a trial was stored with 1 mg that nobody had typed, and that is none either.
    public var dose: DoseQuantity? {
        let isMadeUp = doseMg == 1 && doseUnit == .mg && notes.hasPrefix(Self.promotedNotes)
        return doseMg > 0 && !isMadeUp ? DoseQuantity(doseMg, doseUnit) : nil
    }

    /// How the notes of a trial begin that was made from a finding of the journal.
    static let promotedNotes = "Promoted from Journal Impact:"
}

public struct DailyTrialObservation: Sendable, Hashable {
    public var date: String
    public var metricValue: Double
    public var doseTaken: Bool?
    /// Kotlin `Set<ConfounderType>` (a `LinkedHashSet`): unique, in first-seen order, which is the order the user tapped the
    /// toggles and the order the JSON array keeps. Rationale strings list them in this order (D37 B1).
    public var confounders: [ConfounderType] {
        didSet { confounders = Self.unique(confounders) }
    }

    public init(date: String, metricValue: Double, doseTaken: Bool? = nil, confounders: [ConfounderType] = []) {
        self.date = date
        self.metricValue = metricValue
        self.doseTaken = doseTaken
        self.confounders = Self.unique(confounders)
    }

    static func unique(_ list: [ConfounderType]) -> [ConfounderType] {
        var seen = Set<ConfounderType>()
        return list.filter { seen.insert($0).inserted }
    }

    /// Kotlin data-class equality: the confounders compare as a set, whatever their order.
    public static func == (a: Self, b: Self) -> Bool {
        a.date == b.date && a.metricValue == b.metricValue && a.doseTaken == b.doseTaken && Set(a.confounders) == Set(b.confounders)
    }

    public func hash(into hasher: inout Hasher) {
        hasher.combine(date)
        hasher.combine(metricValue)
        hasher.combine(doseTaken)
        hasher.combine(Set(confounders))
    }
}

public struct ProtocolTransition: Sendable, Hashable {
    public var from: ProtocolState
    public var to: ProtocolState
    public var timestampSec: Int64
    public var note: String

    public init(from: ProtocolState, to: ProtocolState, timestampSec: Int64, note: String) {
        self.from = from
        self.to = to
        self.timestampSec = timestampSec
        self.note = note
    }
}

/// Evidence Ledger record (`E-ID`). Negative and confounded verdicts are kept exactly like confirmed ones.
public struct EvidenceEntry: Sendable, Hashable {
    public var evidenceId: String
    public var trialId: String
    public var hypothesisId: String
    public var compound: String
    /// In `doseUnit`, as in the trial's plan, and 0 when it had no dose.
    public var doseMg: Double
    public var doseUnit: DoseUnit
    public var primaryMetric: PrimaryMetric
    public var expectedDirection: EffectDirection
    public var verdict: ProtocolState
    public var effect: BlockBootstrapResult
    public var adherencePct: Double
    public var confounderOverlapPct: Double
    public var observedConfounders: Set<ConfounderType>
    public var washoutCleanDays: Int
    public var auditedAtEpochSec: Int64
    public var rationale: String
    public var singleBlockWarning: Bool
    public var requiresCrossover: Bool
    /// How many days of the two phases the verdict did not use, because their night is one of a rest or sick day.
    public var leftOut: Int

    public init(evidenceId: String, trialId: String, hypothesisId: String, compound: String, doseMg: Double, doseUnit: DoseUnit = .mg,
                primaryMetric: PrimaryMetric, expectedDirection: EffectDirection, verdict: ProtocolState, effect: BlockBootstrapResult,
                adherencePct: Double, confounderOverlapPct: Double, observedConfounders: Set<ConfounderType>, washoutCleanDays: Int,
                auditedAtEpochSec: Int64, rationale: String, singleBlockWarning: Bool = false, requiresCrossover: Bool? = nil,
                leftOut: Int = 0) {
        self.evidenceId = evidenceId
        self.trialId = trialId
        self.hypothesisId = hypothesisId
        self.compound = compound
        self.doseMg = doseMg
        self.doseUnit = doseUnit
        self.primaryMetric = primaryMetric
        self.expectedDirection = expectedDirection
        self.verdict = verdict
        self.effect = effect
        self.adherencePct = adherencePct
        self.confounderOverlapPct = confounderOverlapPct
        self.observedConfounders = observedConfounders
        self.washoutCleanDays = washoutCleanDays
        self.auditedAtEpochSec = auditedAtEpochSec
        self.rationale = rationale
        self.singleBlockWarning = singleBlockWarning
        self.requiresCrossover = requiresCrossover ?? singleBlockWarning
        self.leftOut = leftOut
    }
}

public struct TrialRecord: Sendable, Hashable {
    public var protocolSpec: FrozenTrialProtocol
    public var state: ProtocolState
    public var baselineObservations: [DailyTrialObservation]
    public var activeObservations: [DailyTrialObservation]
    public var washoutObservations: [DailyTrialObservation]
    public var washoutBreachCount: Int
    public var evidence: EvidenceEntry?
    public var transitions: [ProtocolTransition]

    public init(protocolSpec: FrozenTrialProtocol, state: ProtocolState = .hypothesis, baselineObservations: [DailyTrialObservation] = [],
                activeObservations: [DailyTrialObservation] = [], washoutObservations: [DailyTrialObservation] = [],
                washoutBreachCount: Int = 0, evidence: EvidenceEntry? = nil, transitions: [ProtocolTransition] = []) {
        self.protocolSpec = protocolSpec
        self.state = state
        self.baselineObservations = baselineObservations
        self.activeObservations = activeObservations
        self.washoutObservations = washoutObservations
        self.washoutBreachCount = washoutBreachCount
        self.evidence = evidence
        self.transitions = transitions
    }
}

// MARK: - Sailing (`SailingTelemetryEngine.kt`)

public struct TackBurstEvent: Sendable, Hashable {
    public var startSec: Int64
    public var endSec: Int64
    public var durationSec: Int64
    public var peakHr: Double
    public var avgHr: Double

    public init(startSec: Int64, endSec: Int64, durationSec: Int64, peakHr: Double, avgHr: Double) {
        self.startSec = startSec
        self.endSec = endSec
        self.durationSec = durationSec
        self.peakHr = peakHr
        self.avgHr = avgHr
    }
}

public enum CardiacDriftSeverity: String, Sendable, Hashable, CaseIterable {
    case low = "LOW", moderate = "MODERATE", high = "HIGH"
}

public enum AcwrBand: String, Sendable, Hashable, CaseIterable {
    case calibrating = "CALIBRATING", underload = "UNDERLOAD", sweetSpot = "SWEET_SPOT", caution = "CAUTION", overreach = "OVERREACH"
}

public struct SailingSessionReport: Sendable, Hashable {
    public var sessionId: String
    public var title: String
    public var startedAtSec: Int64
    public var durationSec: Int64
    public var avgHr: Double
    public var peakHr: Double
    /// Zone 1...5 minutes. Encoded in ascending zone order (the engine builds it that way).
    public var zoneMinutes: [Int: Double]
    public var isometricZ1Z2BasePct: Double
    public var anaerobicZ4Z5Pct: Double
    public var tackBursts: [TackBurstEvent]
    public var peakBurstHr: Double?
    public var firstWindowBaselineHr: Double
    public var finalWindowBaselineHr: Double
    public var cardiacDriftPct: Double
    public var driftSeverity: CardiacDriftSeverity
    public var estimatedFluidLossLiters: Double
    public var estimatedSodiumLossMg: Double
    public var sessionLoadScore: Double
    public var acuteLoad7d: Double?
    public var chronicLoad28d: Double?
    public var acwr: Double?
    public var acwrBand: AcwrBand
    public var distanceNm: Double?
    public var avgSpeedKnots: Double?
    public var maxSpeedKnots: Double?

    public init(sessionId: String, title: String, startedAtSec: Int64, durationSec: Int64, avgHr: Double, peakHr: Double,
                zoneMinutes: [Int: Double], isometricZ1Z2BasePct: Double, anaerobicZ4Z5Pct: Double, tackBursts: [TackBurstEvent],
                peakBurstHr: Double?, firstWindowBaselineHr: Double, finalWindowBaselineHr: Double, cardiacDriftPct: Double,
                driftSeverity: CardiacDriftSeverity, estimatedFluidLossLiters: Double, estimatedSodiumLossMg: Double,
                sessionLoadScore: Double, acuteLoad7d: Double?, chronicLoad28d: Double?, acwr: Double?, acwrBand: AcwrBand,
                distanceNm: Double?, avgSpeedKnots: Double?, maxSpeedKnots: Double?) {
        self.sessionId = sessionId
        self.title = title
        self.startedAtSec = startedAtSec
        self.durationSec = durationSec
        self.avgHr = avgHr
        self.peakHr = peakHr
        self.zoneMinutes = zoneMinutes
        self.isometricZ1Z2BasePct = isometricZ1Z2BasePct
        self.anaerobicZ4Z5Pct = anaerobicZ4Z5Pct
        self.tackBursts = tackBursts
        self.peakBurstHr = peakBurstHr
        self.firstWindowBaselineHr = firstWindowBaselineHr
        self.finalWindowBaselineHr = finalWindowBaselineHr
        self.cardiacDriftPct = cardiacDriftPct
        self.driftSeverity = driftSeverity
        self.estimatedFluidLossLiters = estimatedFluidLossLiters
        self.estimatedSodiumLossMg = estimatedSodiumLossMg
        self.sessionLoadScore = sessionLoadScore
        self.acuteLoad7d = acuteLoad7d
        self.chronicLoad28d = chronicLoad28d
        self.acwr = acwr
        self.acwrBand = acwrBand
        self.distanceNm = distanceNm
        self.avgSpeedKnots = avgSpeedKnots
        self.maxSpeedKnots = maxSpeedKnots
    }
}

public struct StoredSailingSession: Sendable, Hashable {
    public var report: SailingSessionReport
    public var hrProfilePreviewBpm: [Double]

    public init(report: SailingSessionReport, hrProfilePreviewBpm: [Double] = []) {
        self.report = report
        self.hrProfilePreviewBpm = hrProfilePreviewBpm
    }
}

// MARK: - Biomarkers (`BiomarkerVault.kt`)

public struct BiomarkerReading: Sendable, Hashable {
    public var markerKey: String
    public var displayName: String
    public var value: Double
    public var unit: String
    public var date: String
    public var labName: String
    public var qualifier: String
    public var valueText: String?
    public var referenceText: String?

    public init(markerKey: String, displayName: String, value: Double, unit: String, date: String, labName: String = "",
                qualifier: String = "", valueText: String? = nil, referenceText: String? = nil) {
        self.markerKey = markerKey
        self.displayName = displayName
        self.value = value
        self.unit = unit
        self.date = date
        self.labName = labName
        self.qualifier = qualifier
        self.valueText = valueText
        self.referenceText = referenceText
    }
}

public struct BiomarkerPanel: Sendable, Hashable {
    public var panelId: String
    public var date: String
    public var labName: String
    public var readings: [BiomarkerReading]

    public init(panelId: String, date: String, labName: String, readings: [BiomarkerReading]) {
        self.panelId = panelId
        self.date = date
        self.labName = labName
        self.readings = readings
    }
}

// MARK: - BiohackSchema v6 Models (`pk_stack_recipes`, `pk_programs`, `pk_inventory_lots`, `pk_custom_behaviours`)

public struct StackRecipeItem: Codable, Sendable, Hashable {
    public var compoundId: String
    public var doseAmount: Double
    public var doseUnit: DoseUnit
    public var route: Route
    public var formulation: Formulation
    public var presetId: String?
    public var sitePolicy: InjectionSitePolicy?
    public var timingOffsetMinutes: Int

    public init(compoundId: String, doseAmount: Double, doseUnit: DoseUnit, route: Route,
                formulation: Formulation = .immediateRelease, presetId: String? = nil,
                sitePolicy: InjectionSitePolicy? = nil, timingOffsetMinutes: Int = 0) throws {
        try pkRequire(!compoundId.isKotlinBlank, "stack item compoundId must not be blank")
        try pkRequire(doseAmount.isFinite && doseAmount > 0.0, "stack item doseAmount must be finite and > 0")
        self.compoundId = compoundId
        self.doseAmount = doseAmount
        self.doseUnit = doseUnit
        self.route = route
        self.formulation = formulation
        self.presetId = presetId
        self.sitePolicy = sitePolicy
        self.timingOffsetMinutes = timingOffsetMinutes
    }
}

public struct StackRecipeRecord: Sendable, Hashable {
    public var id: String
    public var name: String
    public var signature: String
    public var timingLabel: String
    public var defaultHourMin: Int?
    public var routeDefaults: [String: String]
    public var items: [StackRecipeItem]
    public var active: Bool
    public var pinned: Bool
    public var createdAtEpochSec: Int64
    public var updatedAtEpochSec: Int64

    public init(id: String, name: String, signature: String? = nil, timingLabel: String = "",
                defaultHourMin: Int? = nil, routeDefaults: [String: String] = [:], items: [StackRecipeItem],
                active: Bool = true, pinned: Bool = false, createdAtEpochSec: Int64 = 0,
                updatedAtEpochSec: Int64 = 0) throws {
        let trimmedName = name.kotlinTrimmed
        try pkRequire(!id.isKotlinBlank, "stackRecipe id must not be blank")
        try pkRequire(!trimmedName.isEmpty, "stackRecipe name must not be blank")
        try pkRequire(!items.isEmpty, "stackRecipe must contain at least one item")
        if let m = defaultHourMin { try pkRequire((0...1439).contains(m), "defaultHourMin must be in 0..1439") }
        let computedSig = signature?.isKotlinBlank == false
            ? signature!
            : items.map { "\($0.compoundId):\($0.doseAmount)\($0.doseUnit.rawValue)" }.joined(separator: "+")
        self.id = id
        self.name = trimmedName
        self.signature = computedSig
        self.timingLabel = timingLabel
        self.defaultHourMin = defaultHourMin
        self.routeDefaults = routeDefaults
        self.items = items
        self.active = active
        self.pinned = pinned
        self.createdAtEpochSec = createdAtEpochSec
        self.updatedAtEpochSec = updatedAtEpochSec
    }

    public var stackRecipe: StackRecipe { get throws { try StackRecipe(name: name, signature: signature) } }
}

public enum ProgramKind: String, Codable, Sendable, CaseIterable {
    case stack = "STACK"
    case titration = "TITRATION"
    case cycle = "CYCLE"
    case nof1Trial = "NOF1_TRIAL"
}

public struct ProgramRecord: Sendable, Hashable {
    public var id: String
    public var title: String
    public var kind: ProgramKind
    public var stackRecipeId: String?
    public var trialId: String?
    public var startDayIso: String
    public var endDayIso: String?
    /// Both are nil when it has no days off, and when its doses are on different cycles (`cyclesDiffer`).
    public var cycleOnDays: Int?
    public var cycleOffDays: Int?
    /// Its doses are on different cycles, so there is no one to print. Each schedule has its own.
    public internal(set) var cyclesDiffer = false
    /// The zone its times were typed in. Blank when nobody has said it, and never UTC in its place.
    public var timezoneId: String
    public var active: Bool
    public var notes: String
    public var stepAdvanceMode: StepAdvanceMode
    public var rotateInjectionSites: Bool
    public var createdAtEpochSec: Int64
    public var updatedAtEpochSec: Int64

    public init(id: String, title: String, kind: ProgramKind, stackRecipeId: String? = nil, trialId: String? = nil,
                startDayIso: String, endDayIso: String? = nil, cycleOnDays: Int? = nil, cycleOffDays: Int? = nil,
                timezoneId: String = "", active: Bool = true, notes: String = "",
                stepAdvanceMode: StepAdvanceMode = .calendar, rotateInjectionSites: Bool = false,
                createdAtEpochSec: Int64 = 0, updatedAtEpochSec: Int64 = 0) throws {
        try pkRequire(!id.isKotlinBlank, "program id must not be blank")
        try pkRequire(!title.isKotlinBlank, "program title must not be blank")
        try pkRequire(PkLocalDate(iso: startDayIso) != nil, "startDayIso must be YYYY-MM-DD")
        if let end = endDayIso {
            let startDate = PkLocalDate(iso: startDayIso)!
            guard let endDate = PkLocalDate(iso: end), endDate.epochDay >= startDate.epochDay else {
                throw PkInvalidArgument("endDayIso must be valid YYYY-MM-DD >= startDayIso")
            }
        }
        if let on = cycleOnDays { try pkRequire(on > 0, "cycleOnDays must be > 0") }
        if let off = cycleOffDays { try pkRequire(off >= 0, "cycleOffDays must be >= 0") }
        self.id = id
        self.title = title
        self.kind = kind
        self.stackRecipeId = stackRecipeId
        self.trialId = trialId
        self.startDayIso = startDayIso
        self.endDayIso = endDayIso
        self.cycleOnDays = cycleOnDays
        self.cycleOffDays = cycleOffDays
        self.timezoneId = timezoneId
        self.active = active
        self.notes = notes
        self.stepAdvanceMode = stepAdvanceMode
        self.rotateInjectionSites = rotateInjectionSites
        self.createdAtEpochSec = createdAtEpochSec
        self.updatedAtEpochSec = updatedAtEpochSec
    }
}

public struct InventoryLot: Sendable, Hashable {
    public private(set) var id: String
    public private(set) var compoundId: String
    public private(set) var presetId: String?
    public private(set) var label: String
    public private(set) var mode: PkPresetMode
    public private(set) var initialAmount: Double
    public private(set) var remainingAmount: Double
    public private(set) var lowThreshold: Double
    public private(set) var unitLabel: String
    public private(set) var vialMg: Double?
    public private(set) var diluentMl: Double?
    public private(set) var reconstitutedAtEpochSec: Int64?
    public private(set) var expiresAtEpochSec: Int64?
    public private(set) var isActiveDraw: Bool
    public private(set) var updatedAtEpochSec: Int64
    /// When the vial was closed. Nil while it is open, and for one closed before this was stored with no later vial to tell.
    public private(set) var closedAtEpochSec: Int64?
    /// The vial's last day as a date, `2027-01-17`: the Goose day it was mixed plus the days it is good for. It can be used
    /// through all of that day, on the clock where the dose is taken. `expiresAtEpochSec` is the moment older builds compare.
    public private(set) var lastDayIso: String?
    /// When the vial was deleted. It is then in no list, and only its id still finds it, for the doses that name it.
    public private(set) var deletedAtEpochSec: Int64?

    public init(id: String, compoundId: String, presetId: String? = nil, label: String, mode: PkPresetMode,
                initialAmount: Double, remainingAmount: Double? = nil, lowThreshold: Double = 0.0,
                unitLabel: String, vialMg: Double? = nil, diluentMl: Double? = nil,
                reconstitutedAtEpochSec: Int64? = nil, expiresAtEpochSec: Int64? = nil,
                isActiveDraw: Bool = true, updatedAtEpochSec: Int64 = 0,
                closedAtEpochSec: Int64? = nil, lastDayIso: String? = nil, deletedAtEpochSec: Int64? = nil) throws {
        try pkRequire(!id.isKotlinBlank, "lot id must not be blank")
        try pkRequire(!compoundId.isKotlinBlank, "lot compoundId must not be blank")
        try pkRequire(!label.isKotlinBlank, "lot label must not be blank")
        try pkRequire(!unitLabel.isKotlinBlank, "lot unitLabel must not be blank")
        let rem = remainingAmount ?? initialAmount
        try pkRequire(initialAmount.isFinite && initialAmount >= 0.0, "initialAmount must be finite and >= 0")
        try pkRequire(rem.isFinite && rem >= 0.0, "remainingAmount must be finite and >= 0")
        try pkRequire(lowThreshold.isFinite && lowThreshold >= 0.0, "lowThreshold must be finite and >= 0")
        if let v = vialMg { try pkRequire(v.isFinite && v > 0.0, "vialMg must be finite and > 0") }
        if let d = diluentMl { try pkRequire(d.isFinite && d > 0.0, "diluentMl must be finite and > 0") }
        if let day = lastDayIso { try pkRequire(PkLocalDate(iso: day) != nil, "lastDayIso must be YYYY-MM-DD") }
        self.id = id
        self.compoundId = compoundId
        self.presetId = presetId
        self.label = label
        self.mode = mode
        self.initialAmount = initialAmount
        self.remainingAmount = rem
        self.lowThreshold = lowThreshold
        self.unitLabel = unitLabel
        self.vialMg = vialMg
        self.diluentMl = diluentMl
        self.reconstitutedAtEpochSec = reconstitutedAtEpochSec
        self.expiresAtEpochSec = expiresAtEpochSec
        self.isActiveDraw = isActiveDraw
        self.updatedAtEpochSec = updatedAtEpochSec
        self.closedAtEpochSec = closedAtEpochSec
        self.lastDayIso = lastDayIso
        self.deletedAtEpochSec = deletedAtEpochSec
    }

    /// The last day of a vial stored with a moment and no date: the Goose day it was mixed, plus its whole days. A moment that
    /// is not whole days after the mixing, or has none before it, stands for the day it falls in.
    static func lastDay(mixedAtEpochSec: Int64?, expiresAtEpochSec: Int64, zone: PkZone) -> PkLocalDate {
        if let mixed = mixedAtEpochSec, expiresAtEpochSec >= mixed, (expiresAtEpochSec - mixed) % 86_400 == 0 {
            return DoseDueSlots.logicalDay(nowSec: mixed, zone: zone).plusDays((expiresAtEpochSec - mixed) / 86_400)
        }
        return DoseDueSlots.logicalDay(nowSec: expiresAtEpochSec, zone: zone)
    }

    /// The clock on which the day of a mixing at `mixed` is read, for a vial that keeps no more than that moment: the one that the vial's own
    /// dose nearest it was logged by, else that of the nearest of `others`, else the phone's.
    ///
    /// A dose says how far from UTC its clock was and no more, and that is what counts here, whatever zone the phone is in. So one file
    /// gives every phone the same day, unless no dose in it has a clock.
    static func clockOfMixing(_ mixed: Int64, own: [DoseEvent], others: [DoseEvent], phone: PkZone) -> PkZone {
        func clock(of doses: [DoseEvent]) -> PkZone? {
            doses.filter { $0.clockOffsetSec != nil }.min { (abs($0.takenAtEpochSec - mixed), $0.id) < (abs($1.takenAtEpochSec - mixed), $1.id) }?
                .clockOffsetSec.map { .fixed(offsetSec: $0) }
        }
        return clock(of: own) ?? clock(of: others) ?? phone
    }

    /// The vial with its last day filled in from the moment it expires, when only the moment was given.
    func withLastDay(zone: PkZone) -> InventoryLot {
        guard lastDayIso == nil, let expires = expiresAtEpochSec else { return self }
        var dated = self
        dated.lastDayIso = Self.lastDay(mixedAtEpochSec: reconstitutedAtEpochSec, expiresAtEpochSec: expires, zone: zone).description
        return dated
    }

    func named(_ label: String) -> InventoryLot {
        var named = self
        named.label = label
        return named
    }

    func closed(atEpochSec: Int64) -> InventoryLot {
        var closed = self
        closed.isActiveDraw = false
        closed.closedAtEpochSec = atEpochSec
        return closed
    }

    func deleted(atEpochSec: Int64) -> InventoryLot {
        var deleted = self
        deleted.deletedAtEpochSec = atEpochSec
        return deleted
    }

    /// What the vial held when it was new, in the unit of its compound. A mass is stored in mg (`vialMg`). IU has no field of its
    /// own: the vial is counted in IU, so what it started with says it. Nil for a vial that does not say.
    public var vialAmount: DoseQuantity? {
        DoseUnit(code: unitLabel) == .iu ? DoseQuantity(initialAmount, .iu) : vialMg.map { DoseQuantity($0, .mg) }
    }

    /// Nil until water is in it.
    public var strength: VialStrength? {
        vialAmount.flatMap { amount in diluentMl.flatMap { VialStrength(amount, inMilliliters: $0) } }
    }

    /// The strength of a vial in mg. Nil for one in IU, which has a `strength` and no mg.
    public var concentrationMgPerMl: Double? { strength?.mgPerMl }

    public var isLowSupply: Bool { lowThreshold > 0.0 && remainingAmount <= lowThreshold }

    public func with(compoundId: String? = nil, remainingAmount: Double? = nil, isActiveDraw: Bool? = nil,
                     updatedAtEpochSec: Int64? = nil) throws -> InventoryLot {
        try InventoryLot(id: id, compoundId: compoundId ?? self.compoundId, presetId: presetId, label: label, mode: mode,
                         initialAmount: initialAmount, remainingAmount: remainingAmount ?? self.remainingAmount,
                         lowThreshold: lowThreshold, unitLabel: unitLabel, vialMg: vialMg, diluentMl: diluentMl,
                         reconstitutedAtEpochSec: reconstitutedAtEpochSec, expiresAtEpochSec: expiresAtEpochSec,
                         isActiveDraw: isActiveDraw ?? self.isActiveDraw,
                         updatedAtEpochSec: updatedAtEpochSec ?? self.updatedAtEpochSec,
                         closedAtEpochSec: closedAtEpochSec, lastDayIso: lastDayIso, deletedAtEpochSec: deletedAtEpochSec)
    }
}

/// A journal kept beside the one in use.
public struct JournalCopy: Codable, Sendable, Hashable {
    public enum Kind: String, Codable, Sendable, CaseIterable {
        /// The whole copy from before an upgrade changed it.
        case beforeUpdate = "pre"
        /// The whole copy from before a vault was added to it.
        case beforeVault = "old"
        /// No copy: Goose could not open it, a backup has taken its place, and it is as it was then. Its version is 0 where that cannot
        /// be read either.
        case didNotOpen = "shut"
        /// No copy either: it was in use until the user went back to one of the others, and it is as it was then.
        case beforeGoingBack = "back"
        /// The journal in use, when the page has something to say of it. It is never in the folder.
        case inUse = "now"
    }

    public let path: String
    public let kind: Kind
    public var didNotOpen: Bool { kind == .didNotOpen }
    /// The version the journal had when the copy was made.
    public let version: Int
    public let madeAtMs: Int64
    /// From then on the next start deletes it.
    public let endsAtMs: Int64
}

public enum BehaviourAnswerKind: String, Codable, Sendable, CaseIterable {
    case toggle = "TOGGLE"
    case count = "COUNT"
    case timeOfDay = "TIME_OF_DAY"
}

public struct CustomBehaviourRecord: Sendable, Hashable {
    public var id: String
    public var title: String
    public var prompt: String
    public var answerKind: BehaviourAnswerKind
    public var linkedConfounder: ConfounderType?
    public var active: Bool
    public var createdAtEpochSec: Int64
    public var updatedAtEpochSec: Int64
    public var group: String?
    public var unit: String?
    public var sortIndex: Int?
    public var aliases: [String]

    public init(id: String, title: String, prompt: String, answerKind: BehaviourAnswerKind = .toggle,
                linkedConfounder: ConfounderType? = nil, active: Bool = true, createdAtEpochSec: Int64 = 0,
                updatedAtEpochSec: Int64 = 0, group: String? = nil, unit: String? = nil,
                sortIndex: Int? = nil, aliases: [String] = []) throws {
        try pkRequire(!id.isKotlinBlank, "customBehaviour id must not be blank")
        try pkRequire(!title.isKotlinBlank, "customBehaviour title must not be blank")
        try pkRequire(!prompt.isKotlinBlank, "customBehaviour prompt must not be blank")
        self.id = id
        self.title = title
        self.prompt = prompt
        self.answerKind = answerKind
        self.linkedConfounder = linkedConfounder
        self.active = active
        self.createdAtEpochSec = createdAtEpochSec
        self.updatedAtEpochSec = updatedAtEpochSec
        self.group = group
        self.unit = unit
        self.sortIndex = sortIndex
        self.aliases = aliases
    }
}

public struct ReconstituteVialInput: Sendable, Hashable {
    public var compoundId: String
    public var label: String
    /// What is in the vial, in mg or in IU: the unit its compound is measured in.
    public private(set) var amount: DoseQuantity
    public var diluentMl: Double
    public var targetDoseAmount: Double
    public var targetDoseUnit: DoseUnit
    public var lowThresholdDoses: Int
    public var shelfLifeDays: Int
    public var route: Route
    public var formulation: Formulation
    /// When it was mixed, which the form shows and lets be changed. Its last day is counted from this, and no dose from before that day can
    /// have come from it.
    public var reconstitutedAtEpochSec: Int64
    public var deactivatePreviousLots: Bool

    /// `amount` is typed in any unit of the compound (`PkCompoundSpec.units`): 5 mg, 5000 µg or 5000 IU. The dose is in the same
    /// kind of unit. The compound's other vials stay open unless the user closed them on the form (`deactivatePreviousLots`).
    public init(compoundId: String, label: String, amount: DoseQuantity, diluentMl: Double,
                targetDoseAmount: Double, targetDoseUnit: DoseUnit, lowThresholdDoses: Int = 3,
                shelfLifeDays: Int, route: Route, formulation: Formulation = .immediateRelease,
                reconstitutedAtEpochSec: Int64, deactivatePreviousLots: Bool = false) throws {
        try pkRequire(!compoundId.isKotlinBlank, "compoundId must not be blank")
        try pkRequire(!label.isKotlinBlank, "label must not be blank")
        let held = DoseQuantity(amount.toCanonical(), amount.family.canonicalUnit)
        try pkRequire(held.family != .volume, "What is in a vial is a mass or IU, and not a volume.", forTheUser: true)
        try pkRequire(held.amount.isFinite && held.amount > 0.0, "vial amount must be finite and > 0")
        try pkRequire(diluentMl.isFinite && diluentMl > 0.0, "diluentMl must be finite and > 0")
        try pkRequire(targetDoseAmount.isFinite && targetDoseAmount > 0.0, "targetDoseAmount must be finite and > 0")
        try pkRequire(targetDoseUnit.family == held.family, "The vial is in \(held.unit.symbol), so its dose has to be too.", forTheUser: true)
        try pkRequire(lowThresholdDoses >= 0, "lowThresholdDoses must be >= 0")
        try pkRequire(shelfLifeDays > 0, "shelfLifeDays must be > 0")
        self.compoundId = compoundId
        self.label = label
        self.amount = held
        self.diluentMl = diluentMl
        self.targetDoseAmount = targetDoseAmount
        self.targetDoseUnit = targetDoseUnit
        self.lowThresholdDoses = lowThresholdDoses
        self.shelfLifeDays = shelfLifeDays
        self.route = route
        self.formulation = formulation
        self.reconstitutedAtEpochSec = reconstitutedAtEpochSec
        self.deactivatePreviousLots = deactivatePreviousLots
    }

    /// The same for a vial in mg.
    public init(compoundId: String, label: String, vialMg: Double, diluentMl: Double,
                targetDoseAmount: Double, targetDoseUnit: DoseUnit, lowThresholdDoses: Int = 3,
                shelfLifeDays: Int, route: Route, formulation: Formulation = .immediateRelease,
                reconstitutedAtEpochSec: Int64, deactivatePreviousLots: Bool = false) throws {
        try self.init(compoundId: compoundId, label: label, amount: DoseQuantity(vialMg, .mg), diluentMl: diluentMl,
                      targetDoseAmount: targetDoseAmount, targetDoseUnit: targetDoseUnit, lowThresholdDoses: lowThresholdDoses,
                      shelfLifeDays: shelfLifeDays, route: route, formulation: formulation,
                      reconstitutedAtEpochSec: reconstitutedAtEpochSec, deactivatePreviousLots: deactivatePreviousLots)
    }
}

public struct ReconstitutedVialResult: Sendable, Hashable {
    public var preset: PkPreset
    public var lot: InventoryLot
    public var aggregateInventory: PkInventoryItem
    public var math: VialMix

    public init(preset: PkPreset, lot: InventoryLot, aggregateInventory: PkInventoryItem, math: VialMix) {
        self.preset = preset
        self.lot = lot
        self.aggregateInventory = aggregateInventory
        self.math = math
    }
}

public struct LotSupplyStatus: Sendable, Hashable {
    public var lot: InventoryLot
    public var remainingDoses: Int?
    public var u100UnitsPerDose: Double?
    public var drawMlPerDose: Double?
    public var depletionDayIso: String?
    public var isExpired: Bool
    public var isLow: Bool
    public var isEmpty: Bool

    public init(lot: InventoryLot, remainingDoses: Int? = nil, u100UnitsPerDose: Double? = nil,
                drawMlPerDose: Double? = nil, depletionDayIso: String? = nil, isExpired: Bool,
                isLow: Bool, isEmpty: Bool) {
        self.lot = lot
        self.remainingDoses = remainingDoses
        self.u100UnitsPerDose = u100UnitsPerDose
        self.drawMlPerDose = drawMlPerDose
        self.depletionDayIso = depletionDayIso
        self.isExpired = isExpired
        self.isLow = isLow
        self.isEmpty = isEmpty
    }
}

public struct ProgramBundleSaveResult: Sendable, Hashable {
    public var program: ProgramRecord
    public var stackRecipe: StackRecipeRecord?
    public var schedules: [DoseSchedule]
    public var trial: TrialRecord?
    /// The ids of the program's other doses, which the save did not name and which are still in it.
    public var untouched: [String]

    public init(program: ProgramRecord, stackRecipe: StackRecipeRecord?, schedules: [DoseSchedule], trial: TrialRecord?,
                untouched: [String] = []) {
        self.program = program
        self.stackRecipe = stackRecipe
        self.schedules = schedules
        self.trial = trial
        self.untouched = untouched
    }
}

// MARK: - Wave A1 Typed Atomic Receipts & Undo Outcomes (EX-09, EX-10)

public enum StackUndoStatus: String, Codable, Sendable, CaseIterable {
    case undone = "UNDONE"
    case expired = "EXPIRED"
    case alreadyUndone = "ALREADY_UNDONE"
    case ownershipMismatch = "OWNERSHIP_MISMATCH"
    case staleGeneration = "STALE_GENERATION"
    case corruptOrMissingReceipt = "CORRUPT_OR_MISSING_RECEIPT"
    /// Nothing was taken back: one of the doses was changed, deleted or given a note since. `UndoOutcome.inTheWay` says which and when.
    case changedSince = "CHANGED_SINCE"
}

public struct StockLotEffect: Codable, Sendable, Hashable {
    public let doseId: String
    public let compoundId: String
    public let lotId: String?
    public let appliedStock: Double
    public let appliedLot: Double
    /// Goose's count of the vial was off by at least this much: the dose took more than was left by it, in the vial's own unit. The
    /// vial is at 0 now, and the page says so. Nil, and left out of the answer, when the count held the dose.
    public let lotCountedShort: Double?

    public init(doseId: String, compoundId: String, lotId: String?, appliedStock: Double, appliedLot: Double, lotCountedShort: Double? = nil) {
        self.doseId = doseId
        self.compoundId = compoundId
        self.lotId = lotId
        self.appliedStock = appliedStock
        self.appliedLot = appliedLot
        self.lotCountedShort = lotCountedShort
    }

    private enum CodingKeys: String, CodingKey {
        case doseId, compoundId, lotId, appliedStock, appliedLot, lotCountedShort
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(doseId, forKey: .doseId)
        try c.encode(compoundId, forKey: .compoundId)
        try c.encode(lotId, forKey: .lotId)
        try c.encode(appliedStock, forKey: .appliedStock)
        try c.encode(appliedLot, forKey: .appliedLot)
        try c.encodeIfPresent(lotCountedShort, forKey: .lotCountedShort)
    }
}

public struct StackConfirmReceipt: Codable, Sendable, Hashable {
    public let stackCaptureId: String
    public let requestId: String?
    public let payloadHash: String?
    public let operationId: String
    public let expectedGeneration: Int64?
    public let insertedDoseIds: [String]
    public let retakeDoseIds: [String]
    public let stockLotEffects: [StockLotEffect]
    public let commitUtcMs: Int64
    public let undoDeadlineUtcMs: Int64
    public let status: String

    public init(stackCaptureId: String, requestId: String? = nil, payloadHash: String? = nil,
                operationId: String, expectedGeneration: Int64? = nil,
                insertedDoseIds: [String], retakeDoseIds: [String] = [],
                stockLotEffects: [StockLotEffect] = [],
                commitUtcMs: Int64, undoDeadlineUtcMs: Int64, status: String = "COMMITTED") {
        self.stackCaptureId = stackCaptureId
        self.requestId = requestId
        self.payloadHash = payloadHash
        self.operationId = operationId
        self.expectedGeneration = expectedGeneration
        self.insertedDoseIds = insertedDoseIds
        self.retakeDoseIds = retakeDoseIds
        self.stockLotEffects = stockLotEffects
        self.commitUtcMs = commitUtcMs
        self.undoDeadlineUtcMs = undoDeadlineUtcMs
        self.status = status
    }

    func with(status: String) -> StackConfirmReceipt {
        StackConfirmReceipt(stackCaptureId: stackCaptureId, requestId: requestId, payloadHash: payloadHash, operationId: operationId,
                            expectedGeneration: expectedGeneration, insertedDoseIds: insertedDoseIds, retakeDoseIds: retakeDoseIds,
                            stockLotEffects: stockLotEffects, commitUtcMs: commitUtcMs, undoDeadlineUtcMs: undoDeadlineUtcMs, status: status)
    }

    private enum CodingKeys: String, CodingKey {
        case stackCaptureId, requestId, payloadHash, operationId, expectedGeneration
        case insertedDoseIds, retakeDoseIds, stockLotEffects, commitUtcMs, undoDeadlineUtcMs, status
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(stackCaptureId, forKey: .stackCaptureId)
        try c.encode(requestId, forKey: .requestId)
        try c.encode(payloadHash, forKey: .payloadHash)
        try c.encode(operationId, forKey: .operationId)
        try c.encode(expectedGeneration, forKey: .expectedGeneration)
        try c.encode(insertedDoseIds, forKey: .insertedDoseIds)
        try c.encode(retakeDoseIds, forKey: .retakeDoseIds)
        try c.encode(stockLotEffects, forKey: .stockLotEffects)
        try c.encode(commitUtcMs, forKey: .commitUtcMs)
        try c.encode(undoDeadlineUtcMs, forKey: .undoDeadlineUtcMs)
        try c.encode(status, forKey: .status)
    }

    public func isUndoable(nowUtcMs: Int64) -> Bool {
        let age = nowUtcMs - commitUtcMs
        return age >= 0 && nowUtcMs < undoDeadlineUtcMs && age < IntakeCommit.undoWindowMs
    }
}

public struct BatchDeleteReceipt: Codable, Sendable, Hashable {
    public let operationId: String
    public let deletedDoseIds: [String]
    public let deletedCount: Int

    public init(operationId: String, deletedDoseIds: [String]) {
        self.operationId = operationId
        self.deletedDoseIds = deletedDoseIds
        self.deletedCount = deletedDoseIds.count
    }
}

public struct UndoOutcome: Codable, Sendable, Hashable {
    public let status: StackUndoStatus
    public let removedCount: Int
    public let removedDoseIds: [String]
    /// What came after the save, for `changedSince`. Nil otherwise.
    public let inTheWay: UndoAnswer?

    public init(status: StackUndoStatus, removedCount: Int = 0, removedDoseIds: [String] = [], inTheWay: UndoAnswer? = nil) {
        self.status = status
        self.removedCount = removedCount
        self.removedDoseIds = removedDoseIds
        self.inTheWay = inTheWay
    }
}

public struct BackupSnapshotResult: Codable, Sendable, Hashable {
    public let created: Bool
    public let destPath: String
    public let sizeBytes: Int64
    public let walBusy: Int
    public let walLogFrames: Int
    public let walCheckpointedFrames: Int
    public let integrityOk: Bool
    public let sha256Hex: String?

    public init(created: Bool, destPath: String, sizeBytes: Int64, walBusy: Int,
                walLogFrames: Int, walCheckpointedFrames: Int, integrityOk: Bool, sha256Hex: String?) {
        self.created = created
        self.destPath = destPath
        self.sizeBytes = sizeBytes
        self.walBusy = walBusy
        self.walLogFrames = walLogFrames
        self.walCheckpointedFrames = walCheckpointedFrames
        self.integrityOk = integrityOk
        self.sha256Hex = sha256Hex
    }

    private enum CodingKeys: String, CodingKey {
        case created, destPath, sizeBytes, walBusy, walLogFrames, walCheckpointedFrames, integrityOk, sha256Hex
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(created, forKey: .created)
        try c.encode(destPath, forKey: .destPath)
        try c.encode(sizeBytes, forKey: .sizeBytes)
        try c.encode(walBusy, forKey: .walBusy)
        try c.encode(walLogFrames, forKey: .walLogFrames)
        try c.encode(walCheckpointedFrames, forKey: .walCheckpointedFrames)
        try c.encode(integrityOk, forKey: .integrityOk)
        try c.encode(sha256Hex, forKey: .sha256Hex)
    }
}

/// A half-open range of 04:00 logical days `[fromDay, untilDay)` during which a schedule was paused (`PROGRAMS-022`).
/// When `untilDay` is nil, the schedule remains paused from `fromDay` onward.
public struct SchedulePauseSpan: Codable, Sendable, Hashable {
    public let fromDay: PkLocalDate
    public let untilDay: PkLocalDate?

    public init(fromDay: PkLocalDate, untilDay: PkLocalDate? = nil) {
        self.fromDay = fromDay
        self.untilDay = untilDay
    }

    public func contains(_ day: PkLocalDate) -> Bool {
        day >= fromDay && (untilDay.map { day < $0 } ?? true)
    }
}

/// Store-backed adherence calendar evaluation together with unreadable-schedule and left-out row integrity counts (`DROP-1`).
package struct AdherenceCalendarRead: Sendable, Hashable {
    package let summary: AdherenceCalendarSummary
    package let unreadableSchedules: [String]
    package var unreadableScheduleCount: Int { unreadableSchedules.count }
    package let leftOutRows: Int

    package init(summary: AdherenceCalendarSummary, unreadableSchedules: [String], leftOutRows: Int) {
        self.summary = summary
        self.unreadableSchedules = unreadableSchedules
        self.leftOutRows = leftOutRows
    }
}
