import Foundation

/// Marks the interval between a native Food mutation and its journal reconciliation, surviving process death through a
/// `pk_intake_recovery` row (Android `PendingFoodWrite`). A row that is not active was left by a stop, and `MealDoses` finishes it.
package actor PendingFoodWrite {
    package static let prefix = "food_sync_"
    /// The one the app holds: what is under way is under way for all of it.
    package static let shared = PendingFoodWrite()
    private var active: Set<String> = []

    package init() {}

    /// `food` is the meals as they are before the write (`MealSnapshot.json`). One of them that is not there after it was removed by
    /// the user, and that is how a run after a stop knows it from a meal that is gone for another reason. With `isTakenBack` the
    /// write is the Undo of their log, and nothing is kept of them. `typed` are the doses that were typed with them and go too.
    /// `toStore` is a dose that this write saves with its meal.
    package func begin(_ store: some BiohackStore, days: [String], food: String? = nil, isTakenBack: Bool = false, typed: [String] = [],
                      toStore: TypedMealDose? = nil, source: String? = nil) async throws -> String {
        let id = Self.prefix + UUID().uuidString.lowercased()
        var row = OrgJsonObject()
        row.put("kind", "foodSync")
        var distinct: [String] = []
        for d in days where !distinct.contains(d) { distinct.append(d) }
        row.put("days", OrgJson.strings(distinct))
        row.put("source", source.map(OrgJson.string))  // Android `put(name, null)` drops the key
        row.put("food", try food.map { OrgJson.array(try OrgJson.parseArray($0)) })
        if isTakenBack { row.put("takenBack", true) }
        if !typed.isEmpty { row.put("typed", OrgJson.strings(typed)) }
        if let toStore {
            row.put("dose", try BiohackJsonCodec.encodeDoseObject(toStore.dose))
            row.put("meal", toStore.mealId)
            row.put("at", toStore.tapMs)
        }
        active.insert(id)
        do {
            try await store.saveRecovery(id, payload: try row.toString())
        } catch {
            active.remove(id)
            throw error
        }
        return id
    }

    package func release(_ id: String) { active.remove(id) }

    package func isActive(_ id: String) -> Bool { active.contains(id) }

    package func track<T: Sendable>(_ store: some BiohackStore, days: [String], source: String? = nil,
                                   write: @Sendable () async throws -> T) async throws -> T {
        let id = try await begin(store, days: days, source: source)
        defer { active.remove(id) }
        let result = try await write()
        try await store.deleteRecovery(id)
        return result
    }

    /// An interrupted edit can move a meal across days: reconcile the destination before pruning the old day.
    func acknowledgeReconciledDay(_ store: some BiohackStore, id: String, payload: String, day: String) async throws {
        if isActive(id) { return }
        var row = try OrgJson.parseObject(payload)
        if try row.getString("kind") != "foodSync" { return }
        var days = try row.getJSONArray("days")
        if try days.getString(0) != day { return }
        if try await store.recoveries()[id] != payload { return }
        if days.count == 1 {
            try await store.deleteRecovery(id)
        } else {
            days.removeFirst()
            row.put("days", days)
            try await store.saveRecovery(id, payload: try row.toString())
        }
    }

    /// Whether a recovery row must hold back a backup export.
    static func blocksExport(_ record: OrgJsonObject) -> Bool {
        switch record.optString("kind") {
        case "foodSync": return true
        // An explicit false acknowledges a refused write or a later authoritative reconciliation.
        case "foodEdit": return record.optBoolean("undoing") && record.opt("reverted") != .bool(false)
        case "foodRemoval": return record.optString("phase") != "removed"
        case "captureUndo": return (record.optJSONArray("food")?.count ?? 0) > 0
        default: return false
        }
    }
}
