import Foundation
import GooseBiohack
import StrandCore
import WhoopStore

/// The caffeine and alcohol doses that logged meals give: the one owner on both phones, and the one that says when it runs.
///
/// Meals are in the strap's store and doses in the journal, so no single write covers both. The days a meal change touches are
/// left in the journal first, then the meal is written, then the doses. After a stop at any point the next run finds the days and
/// works them out again from the meals that are there. It never goes by what the last run meant to do.
///
/// It runs
/// - with every meal that is saved, changed or deleted (`change`),
/// - at every read of a day (`settle(day:)`), which also finishes what a stop or a restore of the journal left,
/// - once for every day that has a meal, on a journal it has never run on: an iPhone's from before this rule, or an older backup.
///
/// Running it twice gives the same doses, and the second run writes nothing.
///
/// A meal whose row cannot be read is there too, so its doses stay as they are until it can be.
///
/// A dose that cannot be read is there, so its meal gives no second one, and it stays whatever becomes of the meal. The same goes for one
/// that the user logged within half an hour of the meal, and `standIns` names it.
///
/// A dose that the user edited or gave a note stays, with one exception: when the user removes the meal, all that it gave goes with
/// it, and Undo (`putBack`) puts the meal and those doses back as they were. Only `change` can say that the user did it. It keeps the
/// meals as they were beside the days, and one that is not there after its write was removed by it. A meal that is gone for any other
/// reason is in no such row.
///
/// The Undo of a log is not a removal (`takeBack`). All that one tap saved goes as if it had never been logged, the meals, the doses
/// they gave and those typed with them, and nothing is kept, so no page offers the meal again. Only the phone knows which of the two
/// the user tapped.
public enum MealDoses {
    /// One write of meals.
    public struct Change<Value: Sendable>: Sendable {
        public let value: Value
        /// False when the meal is saved and its doses are not right yet: the journal is shut, or could not be written. They are at
        /// the next read of the day.
        public let isSettled: Bool
        /// What the user took away with this change, for the notice and its Undo. Nil when no meal went, and when the journal is shut.
        public let removal: MealRemoval?
    }

    // MARK: When a meal changes

    /// Does `write`, which saves, changes or deletes meals, and then makes the doses of its days right. `days` are those the meals
    /// are filed under afterwards. `ids` are the meals that are there already, for the days they are filed under now.
    ///
    /// A meal never waits for a dose: with no `journal`, or one that fails, it is saved all the same. When `write` throws, so does
    /// this, and the doses are those of the meals that are there.
    ///
    /// `typed` is a dose typed on the form of the meal, so one tap saves both. It is in the journal's row before the meal is written:
    /// when the app stops in between, the next run stores it, and when the meal was not saved it is not either. It is stored under its
    /// own id (`commitDoseWithReceipt`), so the same save again finds it. `isSettled` does not say that it was stored.
    public static func change<Value: Sendable>(_ days: some Sequence<String>, ids: [String] = [], typed: TypedMealDose? = nil,
                                               meals: WhoopStore, journal: SqliteBiohackStore?, zone: PkZone,
                                               _ write: () async throws -> Value) async throws -> Change<Value> {
        try await change(days, ids: ids, isTakenBack: false, typed: [], toStore: typed, meals: meals, journal: journal, zone: zone, write)
    }

    private static func change<Value: Sendable>(_ days: some Sequence<String>, ids: [String], isTakenBack: Bool, typed: [String],
                                                toStore: TypedMealDose? = nil, meals: WhoopStore, journal: SqliteBiohackStore?, zone: PkZone,
                                                _ write: () async throws -> Value) async throws -> Change<Value> {
        let before = try await meals.foodLogEntries(ids: ids)
        let touched = Set(days).union(before.map(\.day)).sorted()
        let pending = PendingFoodWrite.shared
        var mark: String?
        if let journal, !touched.isEmpty {
            do {
                mark = try await pending.begin(journal, days: touched, food: before.isEmpty ? nil : MealSnapshot(before).json,
                                               isTakenBack: isTakenBack, typed: typed, toStore: toStore)
            } catch where typed.isEmpty && before.isEmpty {
                // Saving a new meal (`before.isEmpty`) never blocks on a busy journal: the meal saves to `WhoopStore`
                // and `isSettled == false` surfaces the explicit partial-caffeine retry (`DC-P3FBW-004`, `DC-P3FBW-537`).
                // Conversely, modifying or removing an existing meal (`!before.isEmpty`) requires its durable Undo pre-image
                // in `journal` before mutating `meals` (`ERR-1`, `states.md` rule 1).
            }
        }

        func finish() async -> (isSettled: Bool, removal: MealRemoval?) {
            var isSettled = false, removal: MealRemoval?
            if let journal {
                do {
                    if let toStore { _ = try await store(toStore, meals: meals, journal: journal) }
                    let change = mark ?? PendingFoodWrite.prefix + UUID().uuidString.lowercased()
                    removal = try await takeRemoved(of: before, change: change, isTakenBack: isTakenBack, typed: typed, meals: meals,
                                                    journal: journal)
                    for day in touched { _ = try await settle(day, meals: meals, journal: journal, zone: zone) }
                    if let mark { try await journal.deleteRecovery(mark) }
                    isSettled = true
                } catch {}  // What is left to do is still in the journal, and `isSettled` says so.
            }
            if let mark { await pending.release(mark) }
            return (isSettled, removal)
        }
        do {
            let value = try await write()
            let (isSettled, removal) = await finish()
            return Change(value: value, isSettled: isSettled, removal: removal)
        } catch {
            _ = await finish()
            throw error
        }
    }

    /// Stores the dose typed with a meal, when the meal is there. A second time finds it by its id, and one that was taken back stays away.
    private static func store(_ typed: TypedMealDose, meals: WhoopStore, journal: SqliteBiohackStore) async throws -> Bool {
        guard try await meals.foodLogIds(among: [typed.mealId]).contains(typed.mealId) else { return false }
        do {
            return try await journal.commitDoseWithReceipt(typed.dose, stackCaptureId: "log:\(typed.dose.id)", commitUtcMs: typed.tapMs,
                                                           requestId: typed.dose.id).status == "COMMITTED"
        } catch is DoseStackCommitError {
            return false  // The core refuses it, and would at every run. The form asks for the reason by saving it again.
        }
    }

    /// The doses of the meals in `before` that the change took away go with them. The meals are asked for again, so it says what
    /// happened and not what was meant to. Those `typed` with the meals go when no meal is left, and never before.
    private static func takeRemoved(of before: [FoodLogEntry], change: String, isTakenBack: Bool, typed: [String], meals: WhoopStore,
                                    journal: SqliteBiohackStore) async throws -> MealRemoval? {
        guard !before.isEmpty else { return nil }
        let there = try await meals.foodLogIds(among: before.map(\.id))
        let removed = before.filter { !there.contains($0.id) }
        return try await journal.finishMealChange(change, removed: removed.isEmpty ? nil : MealSnapshot(removed), isTakenBack: isTakenBack,
                                                  typed: there.isEmpty ? typed : [])
    }

    // MARK: Undo of a log

    /// What came of `takeBack`.
    public struct TakenBack: Sendable {
        /// `done`, `notFound` when nothing of the act is there, or `changedSince`.
        public let answer: UndoAnswer
        /// The meals that went, as they were, for what is kept of them in Health.
        public let entries: [FoodLogEntry]
        /// False when the meals went and their doses could not yet. The next read finishes it.
        public let isSettled: Bool
    }

    /// Takes back what one tap saved, whole or not at all: the meals `ids`, every dose they gave, and the doses `typed` with them. Either
    /// list can be empty. How long that is offered is the phone's to say.
    ///
    /// What the user changed or deleted of the act since stands in the way, a meal or a dose, and so does a note on a dose. A dose that
    /// cannot be read does too, because that one never goes. The answer names it, and nothing is written.
    ///
    /// A shut journal cannot be asked about doses. With a typed dose nothing goes then, and it throws. Without one the meals go, and at
    /// the next read of their days the doses that the user did not touch.
    public static func takeBack(_ ids: [String], typed: [String], meals: WhoopStore, journal: SqliteBiohackStore?,
                                zone: PkZone) async throws -> TakenBack {
        try await takeBack(ids, typed: typed, meals: meals, journal: journal, zone: zone, intake: nil)
    }

    public static func takeBack(_ ids: [String], typed: [String], meals: WhoopStore, journal: SqliteBiohackStore?,
                                zone: PkZone, intake: WhoopStore.FoodIntakeKey?) async throws -> TakenBack {
        if journal == nil, !typed.isEmpty { throw BiohackStoreError.illegalState("The dose journal is not open.") }
        let logged = try await meals.foodLogEntries(ids: ids)
        if intake != nil, logged.isEmpty || logged.count != ids.count {
            return TakenBack(answer: .notFound, entries: [], isSettled: true)
        }
        // An edit keeps when the meal was logged, on both phones.
        if let edited = logged.first(where: { $0.updatedAt > $0.createdAt }) {
            return TakenBack(answer: .changedSince(kind: "meal.changed", name: edited.name, atMs: Int64(edited.updatedAt) * 1_000), entries: [],
                             isSettled: true)
        }
        if let inTheWay = try await journal?.laterChange(toDosesOfMeals: ids, typed: typed) {
            return TakenBack(answer: inTheWay, entries: [], isSettled: true)
        }
        if logged.isEmpty {
            // Doses without a meal, or what a stop left of an act whose meals had gone.
            let count = try await journal?.takeBackTyped(typed) ?? 0
            return TakenBack(answer: count > 0 ? .done : .notFound, entries: [], isSettled: true)
        }
        let gone = try await change([], ids: ids, isTakenBack: true, typed: typed, meals: meals, journal: journal, zone: zone) {
            try await meals.deleteFoodLogEntries(ids: ids, intake: intake)
        }
        await FoodLog.deletePhotos(of: gone.value, store: meals)
        return TakenBack(answer: gone.value.isEmpty ? .notFound : .done, entries: gone.value, isSettled: gone.isSettled)
    }

    // MARK: Undo of a removal

    /// Puts back the meals of a removal and the doses that went with them, as they were. The doses come back first, with a row that
    /// says the meals have to follow, so the next run finishes what a stop leaves. The answers are those of every other Undo.
    public static func putBack(_ removalId: String, meals: WhoopStore, journal: SqliteBiohackStore, zone: PkZone,
                               nowMs: Int64) async throws -> UndoAnswer {
        guard let row = try await journal.mealRows().first(where: { $0.id == removalId }) else { return .notFound }
        let food = try entries(of: row)
        // Nothing of a meal is put over another one that has its id by now.
        if let other = try await meals.foodLogEntries(ids: food.map(\.id)).first(where: { !food.contains($0) }) {
            return .changedSince(kind: "meal.changed", name: other.name, atMs: Int64(other.updatedAt) * 1_000)
        }
        let answer = try await journal.putBackDoses(ofRemoval: removalId, nowMs: nowMs)
        guard answer == .done else { return answer }
        try await putMealsBack(row, meals: meals, journal: journal)
        for day in Set(food.map(\.day)).sorted() { _ = try await settle(day, meals: meals, journal: journal, zone: zone) }
        return .done
    }

    private static func putMealsBack(_ row: MealRow, meals: WhoopStore, journal: SqliteBiohackStore) async throws {
        // It adds those that are missing and leaves the ones that are there.
        _ = try await meals.restoreFoodLogEntries(try entries(of: row))
        try await journal.deleteRecovery(row.id)
    }

    private static func entries(of row: MealRow) throws -> [FoodLogEntry] {
        try row.food.map { try JSONDecoder().decode([FoodLogEntry].self, from: Data($0.utf8)) } ?? []
    }

    // MARK: When a day is read

    /// Before `day` is read: the days whose caffeine or alcohol its page can show, and all that was left to do. Returns how many
    /// doses it added, changed or removed. It throws when the meals cannot be read, and then no dose is touched.
    public static func settle(day: PkLocalDate, meals: WhoopStore, journal: SqliteBiohackStore, zone: PkZone) async throws -> Int {
        // The caffeine of a page goes back 72 hours, and a page can draw its evening into the next day.
        let read = (-3...1).map { day.plusDays($0).description }
        return try await settle(read, meals: meals, journal: journal, zone: zone)
    }

    /// The doses that the meals of `day` give and that a logged one stands for, for the page to say. Ask it after `settle(day:)`: it reads only.
    package static func standIns(on day: PkLocalDate, meals: WhoopStore, journal: SqliteBiohackStore, zone: PkZone) async throws -> [MealDoseStandIn] {
        try await journal.standIns(try await Meals(of: day.description, meals: meals, journal: journal, zone: zone).plan(zone))
    }

    /// The same for no day in particular: what a stop, a restore or the update left. The app asks this when it starts.
    public static func settle(meals: WhoopStore, journal: SqliteBiohackStore, zone: PkZone) async throws -> Int {
        try await settle([], meals: meals, journal: journal, zone: zone)
    }

    private static func settle(_ days: [String], meals: WhoopStore, journal: SqliteBiohackStore, zone: PkZone) async throws -> Int {
        try await journal.forgetOldMealRemovals()
        var left: [String] = [], all = Set(days), count = 0
        for row in try await journal.mealRows() where row.state != .removed {
            // One that is under way in this app finishes by itself.
            if await PendingFoodWrite.shared.isActive(row.id) { continue }
            if row.state == .puttingBack {
                try await putMealsBack(row, meals: meals, journal: journal)
            } else {
                if let typed = row.toStore, try await store(typed, meals: meals, journal: journal) { count += 1 }
                _ = try await takeRemoved(of: try entries(of: row), change: row.id, isTakenBack: row.isTakenBack, typed: row.typed,
                                          meals: meals, journal: journal)
                left.append(row.id)
            }
            all.formUnion(row.days)
        }
        // Every day with a meal, while this rule has not run on this journal.
        let mealDays = try await journal.readTwinStateJson(key: MealDosePlan.stateKey) == stateJson ? []
            : try await meals.foodLogEntries(from: "0000-01-01", to: "9999-12-31").map(\.day)
        all.formUnion(mealDays)

        for day in all.sorted() { count += try await settle(day, meals: meals, journal: journal, zone: zone) }
        // A removal that Android began is a finished one now, and stays for its Undo.
        let removals = Set(try await journal.mealRows().filter { $0.state == .removed }.map(\.id))
        for id in left where !removals.contains(id) { try await journal.deleteRecovery(id) }
        if !mealDays.isEmpty {
            try await journal.writeTwinStateJson(stateJson, updatedEpochSec: 0, schemaVersion: 1, key: MealDosePlan.stateKey)
        }
        return count
    }

    /// Under `MealDosePlan.stateKey` once this rule has worked out every meal. A backup from before the rule comes without it.
    static let stateJson = #"{"rule":1}"#

    // MARK: One day

    private static func settle(_ day: String, meals: WhoopStore, journal: SqliteBiohackStore, zone: PkZone) async throws -> Int {
        var count = 0
        var now = try await Meals(of: day, meals: meals, journal: journal, zone: zone)
        while true {
            count += try await journal.settle(now.plan(zone))
            // A meal that changed since it was read: what was just written is out of date, whoever changed it.
            let after = try await Meals(of: day, meals: meals, journal: journal, zone: zone)
            if after.entries == now.entries { return count }
            now = after
        }
    }

    /// The meals filed under a day, and those that a dose taken on that day names. A meal at 01:00 can be filed under the evening
    /// before, and a meal logged abroad under a day that is another one here. So a dose is asked about by its meal and never
    /// removed because of its time.
    private struct Meals {
        let entries: [FoodLogEntry]
        let gone: Set<String>

        init(of day: String, meals: WhoopStore, journal: SqliteBiohackStore, zone: PkZone) async throws {
            var entries = try await meals.foodLogEntries(from: day, to: day)
            var missing = Set<String>()
            if let date = PkLocalDate(iso: day) {
                let named = try await journal.mealsNamedByDoses(in: date.atStartOfDay(zone)..<date.plusDays(1).atStartOfDay(zone))
                    .subtracting(entries.map(\.id))
                let others = try await meals.foodLogEntries(ids: named.sorted())
                missing = named.subtracting(try await meals.foodLogIds(among: named.sorted()))
                entries += others
            }
            self.entries = entries
            gone = missing
        }

        func plan(_ zone: PkZone) throws -> MealDosePlan {
            try MealDosePlan(meals: entries.filter { !$0.id.allSatisfy(\.isWhitespace) }.map {
                try FoodLogEntryInput(entryId: $0.id, loggedAtEpochSec: Int64($0.loggedAt), name: $0.name, brand: $0.brand, grams: $0.grams,
                                      alcoholGrams: $0.totals["alcohol_g"])
            }, gone: gone, zone: zone)
        }
    }
}

private extension MealSnapshot {
    init(_ meals: [FoodLogEntry]) {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        // Every field is text or a finite number, or the food log would not have taken the meal.
        let json = (try? encoder.encode(meals)).map { String(decoding: $0, as: UTF8.self) } ?? "[]"
        self.init(names: meals.map(\.name), loggedAtEpochSec: meals.map { Int64($0.loggedAt) }.min() ?? 0, ids: meals.map(\.id),
                  days: Set(meals.map(\.day)).sorted(), json: json)
    }
}
