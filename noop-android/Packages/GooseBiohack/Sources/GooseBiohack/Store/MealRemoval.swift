import Foundation

/// Meals that the user removed, with the doses that went with them. It can be undone for as long as any other tap.
public struct MealRemoval: Codable, Sendable, Hashable {
    /// Of its row in the journal, and the operation that Undo is asked for.
    public let id: String
    /// For the notice: `Deleted Filter coffee, Sun 8 Mar, 09:00. 150 mg Caffeine went with it`.
    public let sentence: String
    public let madeAtMs: Int64
    public let endsAtMs: Int64

    public static let prefix = "food_remove_"

    /// `staying` is how many doses of the meals cannot be read. Those stay, and the sentence says so.
    static func sentence(_ meals: MealSnapshot, _ doses: [DoseEvent], staying: Int, zone: PkZone, today: PkLocalDate) -> String {
        [GooseFormatter.deletedEntry(GooseFormatter.listed(meals.names), moment: meals.loggedAtEpochSec, zone: zone, today: today),
         GooseFormatter.wentWith(programs: 0, vials: doses.map(UndoOperation.name(of:)), doses: staying)]
            .compactMap { $0 }.joined(separator: ". ")
    }
}

/// Meals as they were. The journal keeps them for an Undo and reads nothing in `json` but their ids.
package struct MealSnapshot: Sendable {
    package let names: [String]
    /// Of the first of them.
    package let loggedAtEpochSec: Int64
    package let ids: [String]
    package let days: [String]
    /// An array with every field of each.
    package let json: String

    package init(names: [String], loggedAtEpochSec: Int64, ids: [String], days: [String], json: String) {
        (self.names, self.loggedAtEpochSec, self.ids, self.days, self.json) = (names, loggedAtEpochSec, ids, days, json)
    }
}

/// A dose that was typed on the form of a meal and is saved by the same tap (`MealDoses.change`). It is the user's own dose and none
/// that the meal gives, so it stays when the meal is deleted.
public struct TypedMealDose: Sendable {
    public let dose: DoseEvent
    public let mealId: String
    /// When the tap was, from which its Undo runs.
    public let tapMs: Int64

    public init(_ dose: DoseEvent, mealId: String, tapMs: Int64) { (self.dose, self.mealId, self.tapMs) = (dose, mealId, tapMs) }
}

/// A row in the journal about meals that changed: under way, removed, or being put back.
public struct MealRow: Sendable {
    public enum State: Sendable { case changing, removed, puttingBack }

    public let id: String
    public let state: State
    public let days: [String]
    /// The meals as they were before the change (`MealSnapshot.json`). Nil when none were there.
    public let food: String?
    let foodIds: [String]
    let foodNames: [String]
    /// The change is the Undo of a log and not a removal, so nothing of its meals is kept.
    public let isTakenBack: Bool
    /// The doses typed with those meals, which go once the meals are gone.
    public let typed: [String]
    /// The dose that the change saves with its meal, until it is stored.
    public let toStore: TypedMealDose?
    /// The doses that went with a removal.
    let doseIds: [String]
    let atMs: Int64
    let sentence: String

    /// Nil for a row about something else, and for one that names no day: it has nothing to work out.
    init?(_ id: String, _ payload: String) {
        let isRemoval = id.hasPrefix(MealRemoval.prefix)
        guard isRemoval || id.hasPrefix(PendingFoodWrite.prefix), let row = try? OrgJson.parseObject(payload) else { return nil }
        // Android's removals name one day.
        let list = row.optJSONArray("days") ?? []
        let days = row.has("day") ? [row.optString("day")] : list.indices.map { list.optString($0) }
        guard !days.isEmpty else { return nil }
        let food = row.optJSONArray("food")
        self.id = id
        // Android wrote `removing` before it took anything away.
        state = !isRemoval ? .changing : ["removed": State.removed, "restoring": .puttingBack][row.optString("phase")] ?? .changing
        self.days = days
        self.food = food.flatMap { try? OrgJson.serialize(.array($0)) }
        isTakenBack = row.optBoolean("takenBack")
        let typed = row.optJSONArray("typed") ?? []
        self.typed = typed.indices.map { typed.optString($0) }
        toStore = row.optJSONObject("dose").flatMap { try? BiohackJsonCodec.decodeDose($0) }.map {
            TypedMealDose($0, mealId: row.optString("meal"), tapMs: row.optLong("at"))
        }
        foodIds = (food ?? []).indices.compactMap { i in try? food?.getJSONObject(i).getString("id") }
        foodNames = (food ?? []).indices.compactMap { i in try? food?.getJSONObject(i).getString("name") }
        let taken = row.optJSONArray("doses") ?? []
        doseIds = taken.indices.map { taken.optString($0) }
        atMs = row.optLong("at")
        sentence = row.optString("label")
    }

    var endsAtMs: Int64 { atMs + IntakeCommit.undoWindowMs }
}
