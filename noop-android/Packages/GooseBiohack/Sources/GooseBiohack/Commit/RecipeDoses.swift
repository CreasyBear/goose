import Foundation

/// Why an item of a recipe cannot be logged as it stands. The page names the item and says why, and the others can be logged.
public enum RecipeProblem: String, Codable, Sendable, CaseIterable {
    /// The user deleted the compound, or nothing here has a name for it.
    case compoundGone
    /// The amount is in a unit that cannot measure the compound: a mass of one in IU, or mL with no vial that can give it.
    case unitDoesNotFit
    /// An injection whose every open vial has expired. It can be logged with no vial.
    case onlyVialExpired
}

/// One item of a recipe as it is now.
public struct RecipeDose: Sendable, Hashable {
    /// Its place in the recipe.
    public let index: Int
    public let compoundId: String
    /// Nil when nothing here has a name for the compound.
    public let compoundName: String?
    public let quantity: DoseQuantity
    public let route: Route
    public let formulation: Formulation
    public let presetId: String?
    /// The vials that can give it, by the rule of a due dose.
    public let usableLots: [DueDoseLot]
    public let problem: RecipeProblem?

    /// The vial to show as picked: the only one that can give it. With several the user picks.
    public var drawLot: DueDoseLot? { DoseDueSlots.drawLot(among: usableLots) }
}

public enum RecipeDoses {
    /// Every item of `recipe`, in its order, as it stands at `atSec`. None is left out, and none is put in another's place.
    public static func look(_ recipe: StackRecipeRecord, store: some BiohackStore, atSec: Int64, zone: PkZone) async throws -> [RecipeDose] {
        let customs = try await store.listCustomCompounds()
        let deleted = try await store.deletedCompoundIds()
        // Every vial, as Log dose asks for them. One that was closed since is never the one that is picked.
        let lots = try await store.listInventoryLots(compoundId: nil, activeOnly: false)
        let presets = try await store.listPresets(compoundId: nil)
        let schedules = try await store.activeSchedules()
        let history = try await store.supplyHistory(schedules, nowEpochSec: atSec, zone: zone)

        var doses: [RecipeDose] = []
        for (index, item) in recipe.items.enumerated() {
            let spec = BiohackStoreValidation.resolveCompoundSpec(item.compoundId, customs)
            let compoundId = spec?.id ?? item.compoundId, quantity = DoseQuantity(item.doseAmount, item.doseUnit)
            // Android's own library has compounds that the core knows only by the name on their doses.
            let name = try await store.compoundName(item.compoundId)
            let usable = try LotSupplyEvaluator.counting(
                DoseDueSlots.usableLots(compoundId: compoundId, quantity: quantity, route: item.route, lots: lots, presets: presets,
                                        atSec: atSec, zone: zone),
                lots: lots, presets: presets, schedules: schedules, history: history, nowEpochSec: atSec, zone: zone)

            let isGone = deleted.contains(compoundId) || name == CompoundName.unknown
            let fits = BiohackStoreValidation.unitFits(quantity.unit, compoundId: compoundId, namesVial: !usable.isEmpty, customCompounds: customs)
            let key = BiohackStoreValidation.normalizeCompoundKey(compoundId)
            let open = lots.filter { $0.isActiveDraw && BiohackStoreValidation.normalizeCompoundKey($0.compoundId) == key }
            let areAllExpired = !open.isEmpty && InjectionSiteRotationAdvisor.requiresRotation(route: item.route)
                && open.allSatisfy { VialRule.hasExpired($0, atSec: atSec, zone: zone) }
            doses.append(RecipeDose(
                index: index, compoundId: compoundId, compoundName: name == CompoundName.unknown ? nil : name, quantity: quantity,
                route: item.route, formulation: item.formulation, presetId: item.presetId, usableLots: isGone ? [] : usable,
                problem: isGone ? .compoundGone : !fits ? .unitDoesNotFit : areAllExpired ? .onlyVialExpired : nil))
        }
        return doses
    }
}

extension StackRecipeRecord {
    /// A recipe of the doses it is saved with, so that it holds exactly what was logged. Every dose needs an amount.
    public init(id: String, name: String, of doses: [DoseEvent], savedAtSec: Int64) throws {
        try pkRequire(!name.isKotlinBlank, "Give the recipe a name.", forTheUser: true)
        let items = try doses.map { dose in
            try pkRequire(!dose.doseUnknown, "A recipe needs an amount for every dose, and \(dose.compoundName) has none.", forTheUser: true)
            return try StackRecipeItem(compoundId: dose.compoundId, doseAmount: dose.doseAmount, doseUnit: dose.doseUnit, route: dose.route,
                                       formulation: dose.formulation)
        }
        try self.init(id: id, name: name.kotlinTrimmed,
                      signature: items.map { "\($0.compoundId.lowercasedUS):\($0.doseAmount):\($0.doseUnit.symbol)" }.joined(separator: "|"),
                      items: items, createdAtEpochSec: savedAtSec, updatedAtEpochSec: savedAtSec)
    }
}
