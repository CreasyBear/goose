import Foundation

/// What some meals say about the doses in the journal, for `SqliteBiohackStore.settle`. `MealDoses` makes one from the food log.
public struct MealDosePlan: Sendable {
    /// The doses that the meals give, by `CoreFoodPkExtractor`. The id of each is the meal and the compound.
    public let doses: [DoseEvent]
    /// The ids of the meals that were read.
    public let there: Set<String>
    /// The ids of meals that a dose in the journal names and that the food log was asked for and does not have.
    public let gone: Set<String>

    public init(meals: [FoodLogEntryInput], gone: Set<String> = [], zone: PkZone) throws {
        doses = try CoreFoodPkExtractor.extractAll(meals.filter { $0.loggedAtEpochSec > 0 }).map {
            var dose = try $0.toDoseEvent()
            dose.utcOffsetSeconds = captureOffsetSeconds(dose.takenAtEpochSec, zone)
            return dose
        }
        there = Set(meals.map(\.entryId))
        self.gone = gone.subtracting(there)
    }

    /// The row of `goose_twin_state` that says every meal on this phone was worked out once for this journal. It is about both, so
    /// a backup of the journal as text does not have it, and an import or a restore takes it away: then every meal is worked out again.
    public static let stateKey = "meal_doses"

    /// A dose of the same compound that was typed or taken this near to a meal is that meal's: the meal gives no second one, and the answer
    /// for the meal says which one stands for it (`BiohackStore.standIns`).
    static let typedNearSec: Int64 = 30 * 60

    /// What the two have in common to be the same dose. The clock it was taken on is not in it: the phone can have travelled since.
    static func isSame(_ stored: DoseEvent, _ given: DoseEvent) -> Bool {
        stored.compoundId == given.compoundId && stored.compoundName == given.compoundName
            && abs(stored.doseMg - given.doseMg) <= 1e-6 && abs(stored.doseAmount - given.doseAmount) <= 1e-6
            && stored.doseUnit == given.doseUnit && stored.takenAtEpochSec == given.takenAtEpochSec
            && stored.sourceKind == given.sourceKind && stored.note == given.note
    }

    /// The id a compound is compared by. The three drinks are names that older builds gave caffeine.
    static func compound(_ id: String) -> String {
        let name = id.kotlinTrimmed.lowercasedUS
        return ["coffee", "espresso", "matcha"].contains(name) ? PkCompoundCatalog.caffeine.id : DoseDueSlots.canonicalCompoundId(name)
    }
}

/// A dose that a meal gives and that is not in the journal, because the user logged one of the same compound within half an hour of the
/// meal and Goose takes the two for one. The page of the meal says so: the amounts can differ, and only the logged one is counted.
package struct MealDoseStandIn: Codable, Sendable, Hashable {
    package let mealId: String
    package let compoundId: String
    /// The logged dose that stands for the meal's.
    package let doseId: String
    /// `80 mg Caffeine from this meal is not counted. 120 mg Caffeine, logged for 09:10, stands for it`.
    package let sentence: String

    init(mealId: String, given: DoseEvent, logged: DoseEvent, zone: PkZone) {
        func named(_ dose: DoseEvent) -> String {
            GooseFormatter.dose(GooseFormatter.amount(dose.doseUnknown ? nil : dose.doseAmount, unit: dose.doseUnit), compound: dose.compoundName)
        }
        self.mealId = mealId
        compoundId = given.compoundId
        doseId = logged.id
        sentence = "\(named(given)) from this meal is not counted. \(named(logged)), logged for "
            + "\(GooseFormatter.time(logged.takenAtEpochSec, zone: logged.captureZoneOr(zone))), stands for it"
    }
}
