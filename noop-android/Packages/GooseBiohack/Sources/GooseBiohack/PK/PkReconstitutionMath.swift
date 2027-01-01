import Foundation

/// Swift port of `biohack-core` `PkReconstitutionMath.kt`: vial reconstitution and capsule / tablet / pen arithmetic.
/// Unit conversion only, never dosing advice.
public enum PkPresetMode: String, Codable, Sendable, Hashable, CaseIterable {
    case vialReconstitution = "VIAL_RECONSTITUTION", capsuleTablet = "CAPSULE_TABLET", clickPen = "CLICK_PEN"

    public var label: String {
        switch self {
        case .vialReconstitution: "Vial + U-100"
        case .capsuleTablet: "Capsule / Tablet"
        case .clickPen: "Click Pen"
        }
    }

    package static func fromCodeOrDefault(_ raw: String?, default fallback: PkPresetMode = .vialReconstitution) -> PkPresetMode {
        guard let raw, !raw.isKotlinBlank else { return fallback }
        let trimmed = raw.kotlinTrimmed
        return allCases.first { $0.rawValue.equalsIgnoreCase(trimmed) } ?? fallback
    }
}

/// A vial mixed with water and one dose from it, both in mg or both in IU.
public struct VialMix: Sendable, Hashable {
    public let strength: VialStrength
    public let drawMl: Double
    /// Units on a U-100 syringe, 100 to the mL. They are never IU.
    public let u100SyringeUnits: Double
    public let dosesPerVial: Double
    public let wholeDosesPerVial: Int
}

struct VialReconstitutionResult: Sendable, Hashable {
    var vialTotalMg: Double
    var diluentMl: Double
    var targetDoseMg: Double
    var concentrationMgPerMl: Double
    var drawMl: Double
    var u100SyringeUnits: Double
    var dosesPerVial: Double
    var wholeDosesPerVial: Int
    var mgPerTenU100Units: Double
}

struct UnitPresetConversionResult: Sendable, Hashable {
    var unitStrengthMg: Double
    var count: Double
    var totalMg: Double
    var totalMcg: Double
    var totalG: Double
}

public enum PkReconstitutionMath {
    /// Caption on every arithmetic readout.
    public static let arithmeticDisclaimer = "Arithmetic conversion only — verify with your label/prescriber"
    public static let u100UnitsPerMl = 100.0

    /// Concentration (mg/mL), draw volume (mL), U-100 units and doses per vial. Throws on any non-finite or `<= 0` input.
    static func computeVialReconstitution(vialTotalMg: Double, diluentMl: Double,
                                                 targetDoseMg: Double) throws -> VialReconstitutionResult {
        let mixed = try mix(DoseQuantity(vialTotalMg, .mg), diluentMl: diluentMl, dose: DoseQuantity(targetDoseMg, .mg))
        return VialReconstitutionResult(vialTotalMg: vialTotalMg, diluentMl: diluentMl, targetDoseMg: targetDoseMg,
                                        concentrationMgPerMl: mixed.strength.perMl, drawMl: mixed.drawMl,
                                        u100SyringeUnits: mixed.u100SyringeUnits, dosesPerVial: mixed.dosesPerVial,
                                        wholeDosesPerVial: mixed.wholeDosesPerVial,
                                        mgPerTenU100Units: mixed.strength.perMl * (10.0 / u100UnitsPerMl))
    }

    /// `amount` in `diluentMl` of water, and what `dose` draws from it. 5000 IU in 2 mL is 2500 IU/mL, and 250 IU of it is 10 units.
    /// Throws for an amount that is not a number over 0, and for a dose in mg from a vial in IU or the other way round.
    public static func mix(_ amount: DoseQuantity, diluentMl: Double, dose: DoseQuantity) throws -> VialMix {
        try requirePositiveFinite(amount.toCanonical(), "vial amount")
        try requirePositiveFinite(diluentMl, "diluentMl")
        try requirePositiveFinite(dose.toCanonical(), "dose")
        guard let strength = VialStrength(amount, inMilliliters: diluentMl), dose.family == strength.unit.family,
              let drawMl = strength.milliliters(of: dose) else {
            throw PkInvalidArgument("A dose in \(dose.unit.symbol) cannot be measured in a vial in \(amount.unit.symbol).", forTheUser: true)
        }
        try requirePositiveFinite(drawMl, "drawMl")
        let u100Units = drawMl * u100UnitsPerMl
        try requirePositiveFinite(u100Units, "u100SyringeUnits")
        let dosesPerVial = amount.toCanonical() / dose.toCanonical()
        try requirePositiveFinite(dosesPerVial, "dosesPerVial")
        return VialMix(strength: strength, drawMl: drawMl, u100SyringeUnits: u100Units, dosesPerVial: dosesPerVial,
                       wholeDosesPerVial: floor(dosesPerVial + 1e-9).kotlinToInt.coerceAtLeast(0))
    }

    /// Non-throwing variant for live typing; `nil` when any input is missing or invalid.
    static func computeVialReconstitutionOrNull(_ vialTotalMg: Double?, _ diluentMl: Double?,
                                                       _ targetDoseMg: Double?) -> VialReconstitutionResult? {
        guard let vialTotalMg, let diluentMl, let targetDoseMg else { return nil }
        return try? computeVialReconstitution(vialTotalMg: vialTotalMg, diluentMl: diluentMl, targetDoseMg: targetDoseMg)
    }

    /// `unitStrengthMg * count` as mg, µg and g. Throws on any non-finite or `<= 0` input.
    static func computeUnitPresetTotal(unitStrengthMg: Double, count: Double) throws -> UnitPresetConversionResult {
        try requirePositiveFinite(unitStrengthMg, "unitStrengthMg")
        try requirePositiveFinite(count, "count")
        let totalMg = unitStrengthMg * count
        try requirePositiveFinite(totalMg, "totalMg")
        let total = DoseQuantity(totalMg, .mg)
        let totalMcg = try total.convertTo(.mcg).amount
        let totalG = try total.convertTo(.g).amount
        try requirePositiveFinite(totalMcg, "totalMcg")
        try requirePositiveFinite(totalG, "totalG")
        return UnitPresetConversionResult(unitStrengthMg: unitStrengthMg, count: count, totalMg: totalMg, totalMcg: totalMcg, totalG: totalG)
    }

    static func computeUnitPresetTotalOrNull(_ unitStrengthMg: Double?, _ count: Double?) -> UnitPresetConversionResult? {
        guard let unitStrengthMg, let count else { return nil }
        return try? computeUnitPresetTotal(unitStrengthMg: unitStrengthMg, count: count)
    }

    /// A µg / mg / g amount in canonical milligrams.
    package static func toCanonicalMg(_ amount: Double, _ inputUnit: DoseUnit) throws -> Double {
        try requirePositiveFinite(amount, "amount")
        try pkRequire(inputUnit.family == .mass,
                      "Expected MASS unit for milligram conversion, got \(inputUnit.symbol) (\(inputUnit.family.rawValue))")
        let mg = amount * inputUnit.toCanonicalFactor
        try requirePositiveFinite(mg, "canonicalMg")
        return mg
    }

    private static func requirePositiveFinite(_ value: Double, _ field: String) throws {
        try pkRequire(value.isFinite && value > 0.0, "\(field) must be finite and > 0 (got \(kotlinDoubleString(value)))")
    }
}

/// Kotlin `Double.toString()` for the values an error message can hold.
func kotlinDoubleString(_ v: Double) -> String {
    if v.isNaN { return "NaN" }
    if v.isInfinite { return v < 0 ? "-Infinity" : "Infinity" }
    return "\(v)"
}
