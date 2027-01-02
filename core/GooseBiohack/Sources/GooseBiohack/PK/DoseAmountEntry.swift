import Foundation

/// An amount as it is typed on a form, together with its unit. A form keeps this one value and never a number beside a unit,
/// so a number is not read in a unit it was not typed in: 250 µg becomes 0.25 mg or is cleared. It never becomes 250 mg.
public struct DoseAmountEntry: Codable, Sendable, Hashable {
    /// What is in the field. Typing changes it and leaves the unit alone.
    public var text: String
    public private(set) var unit: DoseUnit

    public init(text: String = "", unit: DoseUnit) {
        self.text = text
        self.unit = unit
    }

    /// A stored amount, opened for editing in its own unit and with every digit.
    public init(_ quantity: DoseQuantity) { self.init(text: quantity.exactAmountText, unit: quantity.unit) }

    /// The amount, or nil when the field is blank or is not a number above zero. A comma is a decimal point.
    public var quantity: DoseQuantity? {
        let plain = text.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
        guard plain.allSatisfy({ $0.isASCII && $0.isNumber || $0 == "." }), let amount = Double(plain), amount.isFinite, amount > 0 else {
            return nil
        }
        return DoseQuantity(amount, unit)
    }

    /// What a unit picker binds to. The dose stays the dose: a mass is written in the new unit, digit for digit. An amount
    /// with no value in the new unit (mg to mL or IU) is cleared for the wearer to type again.
    public var pickedUnit: DoseUnit {
        get { unit }
        set {
            guard newValue != unit else { return }
            let converted = quantity.flatMap { try? $0.convertTo(newValue) }
            unit = newValue
            text = converted?.exactAmountText ?? ""
        }
    }
}

extension PkPreset {
    /// The dose this preset stands for, in its own unit. A vial preset holds the dose. A capsule or pen preset holds a count,
    /// so its dose is the count times what one piece holds, and nil when that is not known: two capsules are not 2 mg.
    public var doseQuantity: DoseQuantity? {
        switch mode {
        case .vialReconstitution: return DoseQuantity(defaultCountOrDose, unit)
        case .capsuleTablet, .clickPen:
            // What one piece holds is stored in mg, so two capsules are not 2 IU either.
            guard unit.family == .mass else { return nil }
            return PkReconstitutionMath.computeUnitPresetTotalOrNull(unitStrengthMg, defaultCountOrDose)
                .flatMap { try? DoseQuantity($0.totalMg, .mg).convertTo(unit) }
        }
    }
}

extension PkCompoundSpec {
    /// The units that can measure this compound, for every form with an amount (SHARED-040): µg, mg and g for a mass, IU for a
    /// compound in IU, mL for one in mL. With a vial of this compound that says how strong it is, mL as well.
    public func units(from vial: InventoryLot? = nil) -> [DoseUnit] {
        switch unitFamily {
        case .mass:
            let isDrawn = vial.map {
                BiohackStoreValidation.normalizeCompoundKey($0.compoundId) == BiohackStoreValidation.normalizeCompoundKey(id)
                    && $0.concentrationMgPerMl != nil
            } ?? false
            return [.mcg, .mg, .g] + (isDrawn ? [.ml] : [])
        case .volume: return [.ml]
        case .activity: return [.iu]
        }
    }
}
