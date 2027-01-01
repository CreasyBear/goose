import Foundation

// Swift port of the catalog half of `biohack-core` `PkModels.kt`. Raw values are the Kotlin enum names, which are also
// the `compounds.json` / `BiohackJsonCodec` wire values. Inits stay non-throwing; the Kotlin `init { require(...) }`
// invariants are `validate()` (PK/PkModels.swift), which the codec runs on every decode (D33 F2).

public enum UnitFamily: String, Codable, Sendable, CaseIterable {
    case mass = "MASS", volume = "VOLUME", activity = "ACTIVITY"
}

public enum DoseUnit: String, Codable, Sendable, CaseIterable {
    case mcg = "MCG", mg = "MG", g = "G", ml = "ML", iu = "IU"

    public var symbol: String {
        switch self {
        case .mcg: "µg"
        case .mg: "mg"
        case .g: "g"
        case .ml: "mL"
        case .iu: "IU"
        }
    }

    public var family: UnitFamily {
        switch self {
        case .mcg, .mg, .g: .mass
        case .ml: .volume
        case .iu: .activity
        }
    }

    /// Factor to the family's canonical unit: mg, mL or IU.
    public var toCanonicalFactor: Double {
        switch self {
        case .mcg: 0.001
        case .mg, .ml, .iu: 1.0
        case .g: 1_000.0
        }
    }
}

public struct DoseQuantity: Sendable, Hashable {
    public var amount: Double
    public var unit: DoseUnit

    public init(_ amount: Double, _ unit: DoseUnit) {
        self.amount = amount
        self.unit = unit
    }

    public var family: UnitFamily { unit.family }
    public func toCanonical() -> Double { amount * unit.toCanonicalFactor }
}

public enum Route: String, Codable, Sendable, CaseIterable {
    case oral = "ORAL", subcutaneous = "SUBCUTANEOUS", buccal = "BUCCAL", sublingual = "SUBLINGUAL",
         ivBolus = "IV_BOLUS", insufflated = "INSUFFLATED", inhaled = "INHALED", intramuscular = "INTRAMUSCULAR",
         rectal = "RECTAL", transdermal = "TRANSDERMAL"

    public var label: String {
        switch self {
        case .oral: "Oral"
        case .subcutaneous: "Subcutaneous"
        case .buccal: "Buccal"
        case .sublingual: "Sublingual"
        case .ivBolus: "IV Bolus"
        case .insufflated: "Insufflated"
        case .inhaled: "Inhaled"
        case .intramuscular: "Intramuscular"
        case .rectal: "Rectal"
        case .transdermal: "Transdermal"
        }
    }

    /// Kotlin `Route.fromCodeOrDefault`.
    package static func fromCodeOrDefault(_ raw: String?, default fallback: Route = .oral) -> Route {
        guard let raw, !raw.isKotlinBlank else { return fallback }
        let trimmed = raw.kotlinTrimmed
        switch trimmed.lowercasedUS {
        case "oral": return .oral
        case "subcutaneous", "sc": return .subcutaneous
        case "buccal": return .buccal
        case "sublingual": return .sublingual
        case "iv_bolus", "iv", "intravenous": return .ivBolus
        case "insufflated", "intranasal", "nasal": return .insufflated
        case "inhaled", "inhalation", "smoked", "vaporized", "vapourized": return .inhaled
        case "intramuscular", "im", "i.m.": return .intramuscular
        case "rectal": return .rectal
        case "transdermal": return .transdermal
        default: return allCases.first { $0.rawValue.equalsIgnoreCase(trimmed) } ?? fallback
        }
    }
}

public enum AbsorptionKind: String, Codable, Sendable, CaseIterable {
    case firstOrder = "FIRST_ORDER"
    case zeroOrderDepot = "ZERO_ORDER_DEPOT"
    case bolus = "BOLUS"
    case mucosalFast = "MUCOSAL_FAST"
    case slowDepot = "SLOW_DEPOT"
    case bimodal = "BIMODAL"
}

public struct RouteKinetics: Codable, Sendable, Hashable {
    public var route: Route
    public var bioavailability: Double
    public var tmaxHours: Double
    public var lagHours: Double
    public var absorptionKind: AbsorptionKind
    public var appliesFedEffect: Bool

    public init(route: Route, bioavailability: Double, tmaxHours: Double, lagHours: Double = 0.0,
                absorptionKind: AbsorptionKind = .firstOrder, appliesFedEffect: Bool? = nil) {
        self.route = route
        self.bioavailability = bioavailability
        self.tmaxHours = tmaxHours
        self.lagHours = lagHours
        self.absorptionKind = absorptionKind
        self.appliesFedEffect = appliesFedEffect ?? (route == .oral)
    }

    static func defaultProfile(for route: Route, baseBioavailability: Double, baseTmaxHours: Double) -> RouteKinetics {
        switch route {
        case .ivBolus:
            return RouteKinetics(route: .ivBolus, bioavailability: 1.0, tmaxHours: 0.0, lagHours: 0.0,
                                 absorptionKind: .bolus, appliesFedEffect: false)
        case .oral:
            return RouteKinetics(route: .oral, bioavailability: baseBioavailability, tmaxHours: baseTmaxHours,
                                 lagHours: 0.0, absorptionKind: .firstOrder, appliesFedEffect: true)
        case .subcutaneous:
            return RouteKinetics(route: .subcutaneous, bioavailability: min(0.95, max(baseBioavailability, 0.85)),
                                 tmaxHours: max(2.0, min(48.0, baseTmaxHours * 2.5)), lagHours: 0.25,
                                 absorptionKind: .slowDepot, appliesFedEffect: false)
        case .intramuscular:
            return RouteKinetics(route: .intramuscular, bioavailability: min(0.98, max(baseBioavailability, 0.92)),
                                 tmaxHours: max(0.75, min(24.0, baseTmaxHours * 1.4)), lagHours: 0.10,
                                 absorptionKind: .firstOrder, appliesFedEffect: false)
        case .sublingual:
            return RouteKinetics(route: .sublingual, bioavailability: min(0.92, max(baseBioavailability, 0.65)),
                                 tmaxHours: max(0.25, min(1.5, baseTmaxHours * 0.45)), lagHours: 0.0,
                                 absorptionKind: .mucosalFast, appliesFedEffect: false)
        case .buccal:
            return RouteKinetics(route: .buccal, bioavailability: min(0.90, max(baseBioavailability, 0.60)),
                                 tmaxHours: max(0.35, min(2.0, baseTmaxHours * 0.55)), lagHours: 0.0,
                                 absorptionKind: .mucosalFast, appliesFedEffect: false)
        case .insufflated:
            return RouteKinetics(route: .insufflated, bioavailability: min(0.90, max(baseBioavailability, 0.72)),
                                 tmaxHours: max(0.20, min(1.0, baseTmaxHours * 0.35)), lagHours: 0.0,
                                 absorptionKind: .mucosalFast, appliesFedEffect: false)
        case .inhaled:
            return RouteKinetics(route: .inhaled, bioavailability: min(0.85, max(baseBioavailability, 0.65)),
                                 tmaxHours: 0.08, lagHours: 0.0, absorptionKind: .mucosalFast, appliesFedEffect: false)
        case .transdermal:
            return RouteKinetics(route: .transdermal, bioavailability: min(0.75, max(baseBioavailability * 0.6, 0.35)),
                                 tmaxHours: max(6.0, baseTmaxHours * 4.0), lagHours: 1.0,
                                 absorptionKind: .zeroOrderDepot, appliesFedEffect: false)
        case .rectal:
            return RouteKinetics(route: .rectal, bioavailability: min(0.90, max(baseBioavailability, 0.75)),
                                 tmaxHours: max(0.5, baseTmaxHours * 0.8), lagHours: 0.05,
                                 absorptionKind: .firstOrder, appliesFedEffect: false)
        }
    }
}

public enum PkRouteKineticsMode: Sendable, Hashable {
    case routeAware
    case legacyDefaultModel
}

public enum Formulation: String, Codable, Sendable, CaseIterable {
    case immediateRelease = "IMMEDIATE_RELEASE", extendedBimodal = "EXTENDED_BIMODAL"

    public var label: String {
        switch self {
        case .immediateRelease: "Immediate Release"
        case .extendedBimodal: "Extended / Bimodal"
        }
    }
}

public enum PkProvenanceTier: String, Codable, Sendable, CaseIterable {
    case fdaDailyMed = "FDA_DAILYMED", peerReviewedClinical = "PEER_REVIEWED_CLINICAL",
         pubchemReference = "PUBCHEM_REFERENCE", textbookPharmacology = "TEXTBOOK_PHARMACOLOGY",
         dosewikiCC0 = "DOSEWIKI_CC0", userCustom = "USER_CUSTOM", userOverride = "USER_OVERRIDE"

    public var label: String {
        switch self {
        case .fdaDailyMed: "FDA DailyMed PI"
        case .peerReviewedClinical: "Peer-Reviewed Clinical"
        case .pubchemReference: "PubChem Reference"
        case .textbookPharmacology: "Textbook Pharmacology"
        case .dosewikiCC0: "dose.wiki (CC0)"
        case .userCustom: "User Custom"
        case .userOverride: "Personal Override"
        }
    }
}

public enum PkCompoundCategory: String, Codable, Sendable, CaseIterable {
    case nutritionTiming = "NUTRITION_TIMING", glp1Incretin = "GLP1_INCRETIN",
         supplementNootropic = "SUPPLEMENT_NOOTROPIC", referenceCatalog = "REFERENCE_CATALOG", custom = "CUSTOM"

    public var label: String {
        switch self {
        case .nutritionTiming: "Nutrition & Timing"
        case .glp1Incretin: "GLP-1 / Incretin"
        case .supplementNootropic: "Supplement & Nootropic"
        case .referenceCatalog: "Reference Catalog"
        case .custom: "Custom"
        }
    }
}

public struct FedEffectSpec: Sendable, Hashable {
    public var tmaxMultiplier: Double
    public var lagHours: Double
    public var note: String

    public init(tmaxMultiplier: Double, lagHours: Double = 0.0, note: String = "") {
        self.tmaxMultiplier = tmaxMultiplier
        self.lagHours = lagHours
        self.note = note
    }
}

public struct PkProvenance: Sendable, Hashable {
    public var sourceTier: PkProvenanceTier
    public var citation: String
    public var halfLifeRangeHours: ClosedRange<Double>?
    public var tmaxRangeHours: ClosedRange<Double>?
    public var isProxyKinetic: Bool

    public init(sourceTier: PkProvenanceTier, citation: String, halfLifeRangeHours: ClosedRange<Double>? = nil,
                tmaxRangeHours: ClosedRange<Double>? = nil, isProxyKinetic: Bool = false) {
        self.sourceTier = sourceTier
        self.citation = citation
        self.halfLifeRangeHours = halfLifeRangeHours
        self.tmaxRangeHours = tmaxRangeHours
        self.isProxyKinetic = isProxyKinetic
    }
}

/// Kotlin `sealed interface KineticModel`; `type` strings are the `BiohackJsonCodec.encodeKineticModel` wire names.
public enum KineticModel: Sendable, Hashable {
    case bateman1Comp(Bateman1Comp)
    case bimodalRelease(BimodalRelease)
    case saturableEthanol(SaturableEthanol)
    case tissueSaturation(TissueSaturation)
    case homeostaticIntake(HomeostaticIntake)
    case tissueStore(TissueStore)
    case phaseEnvelope(PhaseEnvelope)

    public var type: String {
        switch self {
        case .bateman1Comp: "BATEMAN_1COMP"
        case .bimodalRelease: "BIMODAL_RELEASE"
        case .saturableEthanol: "SATURABLE_ETHANOL"
        case .tissueSaturation: "TISSUE_SATURATION"
        case .homeostaticIntake: "HOMEOSTATIC_INTAKE"
        case .tissueStore: "TISSUE_STORE"
        case .phaseEnvelope: "PHASE_ENVELOPE"
        }
    }

    public var halfLifeHoursOrNull: Double? {
        switch self {
        case .bateman1Comp(let m): m.halfLifeHours
        case .bimodalRelease(let m): m.halfLifeHours
        default: nil
        }
    }

    public struct Bateman1Comp: Sendable, Hashable {
        public var halfLifeHours: Double
        public var timeToPeakHours: Double
        public var bioavailability: Double
        public var fedEffect: FedEffectSpec?
        public var typicalIntervalHours: Double?

        public init(halfLifeHours: Double, timeToPeakHours: Double, bioavailability: Double = 1.0,
                    fedEffect: FedEffectSpec? = nil, typicalIntervalHours: Double? = nil) {
            self.halfLifeHours = halfLifeHours
            self.timeToPeakHours = timeToPeakHours
            self.bioavailability = bioavailability
            self.fedEffect = fedEffect
            self.typicalIntervalHours = typicalIntervalHours
        }
    }

    public struct BimodalRelease: Sendable, Hashable {
        public var halfLifeHours: Double
        public var irTimeToPeakHours: Double
        public var bioavailability: Double
        public var immediateFraction: Double
        public var erLagHours: Double
        public var erDurationHours: Double

        public init(halfLifeHours: Double, irTimeToPeakHours: Double, bioavailability: Double, immediateFraction: Double,
                    erLagHours: Double, erDurationHours: Double) {
            self.halfLifeHours = halfLifeHours
            self.irTimeToPeakHours = irTimeToPeakHours
            self.bioavailability = bioavailability
            self.immediateFraction = immediateFraction
            self.erLagHours = erLagHours
            self.erDurationHours = erDurationHours
        }

        public var extendedFraction: Double { 1.0 - immediateFraction }
    }

    public struct SaturableEthanol: Sendable, Hashable {
        public var zeroOrderBetaGdLPerHour: Double = 0.015
        public var holfordVmaxGramsPerHourAt70Kg: Double = 8.5
        public var michaelisKmGdL: Double = 0.009
        public var clearThresholdGdL: Double = 0.005

        public init(zeroOrderBetaGdLPerHour: Double = 0.015, holfordVmaxGramsPerHourAt70Kg: Double = 8.5,
                    michaelisKmGdL: Double = 0.009, clearThresholdGdL: Double = 0.005) {
            self.zeroOrderBetaGdLPerHour = zeroOrderBetaGdLPerHour
            self.holfordVmaxGramsPerHourAt70Kg = holfordVmaxGramsPerHourAt70Kg
            self.michaelisKmGdL = michaelisKmGdL
            self.clearThresholdGdL = clearThresholdGdL
        }
    }

    public struct TissueSaturation: Sendable, Hashable {
        public var maintenanceDaysToSaturation: Int
        public var loadingDoseGramsPerDay: Double
        public var loadingDaysToSaturation: Int
        public var washoutDays: Int

        public init(maintenanceDaysToSaturation: Int, loadingDoseGramsPerDay: Double, loadingDaysToSaturation: Int, washoutDays: Int) {
            self.maintenanceDaysToSaturation = maintenanceDaysToSaturation
            self.loadingDoseGramsPerDay = loadingDoseGramsPerDay
            self.loadingDaysToSaturation = loadingDaysToSaturation
            self.washoutDays = washoutDays
        }
    }

    public struct HomeostaticIntake: Sendable, Hashable {
        public static let defaultRefusalReason =
            "Homeostatically clamped by renal regulation; no acute plasma exponential decay curve."
        public var absorptionWindowHours: ClosedRange<Double>?
        public var linkedTelemetry: String?
        public var refusalReason: String = defaultRefusalReason

        public init(absorptionWindowHours: ClosedRange<Double>? = nil, linkedTelemetry: String? = nil,
                    refusalReason: String = defaultRefusalReason) {
            self.absorptionWindowHours = absorptionWindowHours
            self.linkedTelemetry = linkedTelemetry
            self.refusalReason = refusalReason
        }
    }

    public struct TissueStore: Sendable, Hashable {
        public static let defaultRefusalReason =
            "Tissue-stored micronutrient; tracked by adherence and serum/RBC biomarker panels rather than acute plasma decay."
        public var linkedBiomarkerKey: String
        public var steadyStateWeeks: ClosedRange<Int>
        public var washoutDays: Int
        public var refusalReason: String = defaultRefusalReason

        public init(linkedBiomarkerKey: String, steadyStateWeeks: ClosedRange<Int>, washoutDays: Int,
                    refusalReason: String = defaultRefusalReason) {
            self.linkedBiomarkerKey = linkedBiomarkerKey
            self.steadyStateWeeks = steadyStateWeeks
            self.washoutDays = washoutDays
            self.refusalReason = refusalReason
        }
    }

    /// dose.wiki CC0 subjective duration phases, in minutes. Never carries a plasma half-life.
    public struct PhaseEnvelope: Sendable, Hashable {
        public var onsetMinMin: Double, onsetMaxMin: Double
        public var comeupMinMin: Double, comeupMaxMin: Double
        public var peakMinMin: Double, peakMaxMin: Double
        public var offsetMinMin: Double, offsetMaxMin: Double
        public var totalMinMin: Double, totalMaxMin: Double
        public var afterEffectsMinMin: Double = 0.0, afterEffectsMaxMin: Double = 0.0

        public init(onsetMinMin: Double, onsetMaxMin: Double, comeupMinMin: Double, comeupMaxMin: Double, peakMinMin: Double,
                    peakMaxMin: Double, offsetMinMin: Double, offsetMaxMin: Double, totalMinMin: Double, totalMaxMin: Double,
                    afterEffectsMinMin: Double = 0.0, afterEffectsMaxMin: Double = 0.0) {
            self.onsetMinMin = onsetMinMin
            self.onsetMaxMin = onsetMaxMin
            self.comeupMinMin = comeupMinMin
            self.comeupMaxMin = comeupMaxMin
            self.peakMinMin = peakMinMin
            self.peakMaxMin = peakMaxMin
            self.offsetMinMin = offsetMinMin
            self.offsetMaxMin = offsetMaxMin
            self.totalMinMin = totalMinMin
            self.totalMaxMin = totalMaxMin
            self.afterEffectsMinMin = afterEffectsMinMin
            self.afterEffectsMaxMin = afterEffectsMaxMin
        }

        /// Kotlin `PhaseEnvelope.init` `require`s: finite, `>= 0`, `min <= max`, `total > 0`, `total >= onset`.
        public var isValid: Bool {
            func ok(_ lo: Double, _ hi: Double) -> Bool { lo.isFinite && lo >= 0 && hi.isFinite && hi >= lo }
            return ok(onsetMinMin, onsetMaxMin) && ok(comeupMinMin, comeupMaxMin) && ok(peakMinMin, peakMaxMin)
                && ok(offsetMinMin, offsetMaxMin) && ok(totalMinMin, totalMaxMin) && totalMinMin > 0
                && totalMinMin >= onsetMinMin && totalMaxMin >= onsetMaxMin && ok(afterEffectsMinMin, afterEffectsMaxMin)
        }
    }
}

public enum ScheduleStepKind: String, Codable, Sendable, CaseIterable {
    case active = "ACTIVE"
    case washout = "WASHOUT"
    case taper = "TAPER"
}

public struct TitrationStep: Sendable, Hashable {
    public var stepIndex: Int
    public var doseQuantity: DoseQuantity
    public var intervalHours: Double
    public var durationDays: Int
    public var label: String = ""
    public var route: Route? = nil
    public var formulation: Formulation? = nil
    public var targetLocalMin: Int? = nil
    public var stepKind: ScheduleStepKind = .active

    public init(stepIndex: Int, doseQuantity: DoseQuantity, intervalHours: Double, durationDays: Int, label: String = "",
                route: Route? = nil, formulation: Formulation? = nil, targetLocalMin: Int? = nil,
                stepKind: ScheduleStepKind = .active) {
        self.stepIndex = stepIndex
        self.doseQuantity = doseQuantity
        self.intervalHours = intervalHours
        self.durationDays = durationDays
        self.label = label
        self.route = route
        self.formulation = formulation
        self.targetLocalMin = targetLocalMin
        self.stepKind = stepKind
    }

    /// What every page calls this step.
    public var shownLabel: String { Self.shownLabel(label, doseQuantity) }

    /// The name the user gave a step, or its amount.
    package static func shownLabel(_ label: String?, _ quantity: DoseQuantity) -> String {
        let own = (label ?? "").kotlinTrimmed
        return own.isEmpty ? quantity.exactText : own
    }
}

public struct PkCompoundSpec: Sendable, Hashable {
    public var id: String
    public var name: String
    public var category: PkCompoundCategory
    public var defaultRoute: Route
    public var defaultFormulation: Formulation
    public var unitFamily: UnitFamily
    public var defaultDose: DoseQuantity
    public var model: KineticModel
    public var provenance: PkProvenance
    public var qualitativeNotes: String
    public var aliases: Set<String> = []
    public var titrationCadence: [TitrationStep] = []
    public var bedtimeCautionCanonicalMg: Double?
    public var bedtimeHighRiskCanonicalMg: Double?
    public var clearanceThresholdCanonical: Double?
    public var routeOverrides: [Route: RouteKinetics] = [:]

    public init(id: String, name: String, category: PkCompoundCategory, defaultRoute: Route, defaultFormulation: Formulation,
                unitFamily: UnitFamily, defaultDose: DoseQuantity, model: KineticModel, provenance: PkProvenance,
                qualitativeNotes: String, aliases: Set<String> = [], titrationCadence: [TitrationStep] = [],
                bedtimeCautionCanonicalMg: Double? = nil, bedtimeHighRiskCanonicalMg: Double? = nil,
                clearanceThresholdCanonical: Double? = nil, routeOverrides: [Route: RouteKinetics] = [:]) {
        self.id = id
        self.name = name
        self.category = category
        self.defaultRoute = defaultRoute
        self.defaultFormulation = defaultFormulation
        self.unitFamily = unitFamily
        self.defaultDose = defaultDose
        self.model = model
        self.provenance = provenance
        self.qualitativeNotes = qualitativeNotes
        self.aliases = aliases
        self.titrationCadence = titrationCadence
        self.bedtimeCautionCanonicalMg = bedtimeCautionCanonicalMg
        self.bedtimeHighRiskCanonicalMg = bedtimeHighRiskCanonicalMg
        self.clearanceThresholdCanonical = clearanceThresholdCanonical
        self.routeOverrides = routeOverrides
    }

    public var halfLifeHours: Double? { model.halfLifeHoursOrNull }
}

// MARK: - Kotlin string semantics

/// Kotlin/JVM string rules the ports share (one definition for `GooseBiohack` and `GooseAppState`).
public enum KotlinText {
    /// Kotlin/JVM `Char.isWhitespace()`: `Character.isWhitespace || Character.isSpaceChar`, i.e. 9-13, 28-31 and the
    /// Zs/Zl/Zp code points (no-break spaces included, U+0085 and U+180E not). All of them are in the BMP.
    public static func isWhitespace(_ unit: UInt16) -> Bool {
        switch unit {
        case 0x09...0x0D, 0x1C...0x20, 0xA0, 0x1680, 0x2000...0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000: return true
        default: return false
        }
    }

    /// Kotlin `String.trim()`: drops leading and trailing `isWhitespace` UTF-16 units. Foundation's
    /// `.whitespacesAndNewlines` differs (it trims U+0085 and keeps U+001C-U+001F).
    public static func trim(_ text: String) -> String {
        let units = Array(text.utf16)
        var lo = 0, hi = units.count
        while lo < hi, isWhitespace(units[lo]) { lo += 1 }
        while hi > lo, isWhitespace(units[hi - 1]) { hi -= 1 }
        if lo == 0, hi == units.count { return text }
        return String(decoding: units[lo..<hi], as: UTF16.self)
    }

    /// Kotlin `lowercase(Locale.US)`.
    package static func lowercaseUS(_ text: String) -> String { text.lowercased(with: Locale(identifier: "en_US_POSIX")) }
}

extension String {
    /// Kotlin `lowercase(Locale.US)`.
    var lowercasedUS: String { KotlinText.lowercaseUS(self) }

    /// Kotlin `trim()`: drops leading and trailing `Char.isWhitespace` characters.
    var kotlinTrimmed: String { KotlinText.trim(self) }

    var isKotlinBlank: Bool { kotlinTrimmed.isEmpty }

    /// Kotlin `equals(other, ignoreCase = true)`.
    func equalsIgnoreCase(_ other: String) -> Bool {
        self == other || uppercased(with: Locale(identifier: "en_US_POSIX")) == other.uppercased(with: Locale(identifier: "en_US_POSIX"))
            || lowercasedUS == other.lowercasedUS
    }
}
