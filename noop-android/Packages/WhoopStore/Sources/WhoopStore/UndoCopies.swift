import Foundation
import GRDB

// What a tap of the user changed in this store, kept so that Undo can put it back for 15 minutes, also after the app was closed. The
// dose journal has the same (`UndoLog`). `undoCopy` holds one row for each record that a tap changed: the whole record as it was, and as
// the tap left it. Both are written in the transaction of the change, so either both are there or neither.
//
// The table is made by the first tap and by no migration: nothing in it is older than 15 minutes, a backup leaves it out, and a build that
// does not know it opens the store as before.

/// One tap, as the functions that write rows are given it. Nil there is said out loud: it is a write that no tap asked for, by an import,
/// the strap or a scoring pass, and nothing of it can be undone.
public struct UndoTap: Codable, Equatable, Sendable {
    public enum Thing: String, Codable, Sendable { case workout, night, nap, recording, answer, food }
    public enum Act: String, Codable, Sendable { case added, changed, deleted }

    /// THE time that an Undo stands, in this store and in the dose journal (`IntakeCommit.undoWindowMs`).
    public static let windowMs: Int64 = 15 * 60_000
    /// Begins the id of every tap on this store. Those of the journal begin with something else.
    public static let prefix = "strap:"

    public let id: String
    public let thing: Thing
    public let act: Act
    /// The sport, the question or the food, as it is stored. Empty for what is named by its time alone.
    public let name: String
    /// When the thing began.
    public let moment: Int?
    /// The day that it counts for, and that has to be scored again.
    public let day: String?
    public let madeAtMs: Int64

    /// `id` is given by a caller that has to know it. A tap that changed nothing keeps no copies, and then no list has its id.
    public init(_ thing: Thing, _ act: Act, id: String = UndoTap.newId(), name: String = "", moment: Int? = nil, day: String? = nil,
                nowMs: Int64) {
        self.id = id; self.thing = thing; self.act = act; self.name = name
        self.moment = moment; self.day = day; madeAtMs = nowMs
    }

    public static func newId() -> String { prefix + UUID().uuidString.lowercased() }
    public static var nowMs: Int64 { Int64(Date().timeIntervalSince1970 * 1_000) }

    /// `workout.deleted`
    public var kind: String { "\(thing.rawValue).\(act.rawValue)" }
    public var endsAtMs: Int64 { madeAtMs + Self.windowMs }
    public func isOpen(at nowMs: Int64) -> Bool { madeAtMs <= nowMs && nowMs < endsAtMs }
}

/// Rows of one table that a tap can change, named before it does.
package struct UndoRows {
    let table: String
    let condition: String
    let arguments: StatementArguments

    package init(_ table: String, where condition: String, _ arguments: StatementArguments) {
        self.table = table; self.condition = condition; self.arguments = arguments
    }
}

public enum UndoCopies {
    /// Every column of a row, with its type in front of the value, so that a number comes back with every digit.
    package typealias Cells = [String: String]

    /// One row that a tap changed.
    package struct Copy: Equatable, Sendable {
        package let table: String
        /// The columns that name it.
        package let key: Cells
        package let before: Cells?
        package let after: Cells?
        /// A figure that Goose worked out from what the tap changed. It is kept to be put back, and is in the way of nothing.
        package let isFigure: Bool

        package init(table: String, key: Cells, before: Cells?, after: Cells?, isFigure: Bool) {
            self.table = table
            self.key = key
            self.before = before
            self.after = after
            self.isFigure = isFigure
        }
    }

    /// All that one tap changed.
    package struct Kept: Sendable {
        package let tap: UndoTap
        package let copies: [Copy]
        /// The last of its places in the table. A later tap has a higher one.
        let last: Int64
    }

    public enum Answer: Equatable, Sendable {
        case done(UndoTap)
        case tooLate
        /// Nothing has this id: never made, undone already, or its copies went when its time was over.
        case notFound
        /// Nothing was put back, because this was done since, at `atMs`. It has to go first.
        case changedSince(UndoTap, atMs: Int64)
    }

    private static let table = "undoCopy"

    /// What belongs to a row comes after it, so putting back goes down the list and taking away goes up.
    private static let order = ["coreHostState", "workout", "workoutRecording", "workoutElevation", "workoutEnergySource",
                                "workoutHeartRateFill", "trainingSessionRating", "activitySuggestionAnswer", "dismissedWorkout",
                                "sleepSession", "dismissedSleep", "dailyMetric", "metricSeries",
                                "ecgReading", "ecgReadingPacket", "journal", "foodCustom"]

    /// The tables in which only the user changes a row, with the columns that Goose fills in by itself. A row of these that is not as the
    /// tap left it, without a later tap that says so, was changed by an older way in, and is not written over.
    private static let changedByTheUserOnly: [String: Set<String>] = [
        "workout": ["energyKcal", "avgHr", "maxHr", "strain", "zonesJSON", "routePolyline"],
        "trainingSessionRating": [], "journal": [], "foodCustom": [],
    ]

    // MARK: Keep

    /// Makes one change, and keeps `rows` as they were before it and as they are after it. With them it keeps `figures` as they were. A
    /// change that changes nothing leaves nothing to undo.
    package static func change<T>(_ db: Database, _ tap: UndoTap?, _ rows: [UndoRows], figures: [UndoRows] = [],
                                  _ write: () throws -> T) throws -> T {
        try changeWithCopies(db, tap, rows, figures: figures) { _ in try write() }
    }

    /// Same atomic transaction as `change`, while allowing `write` to append field-scoped `Copy` records for changes decided inside the
    /// transaction (such as imported sleep summary columns cleared only after proving no sibling sleep session survives).
    package static func changeWithCopies<T>(_ db: Database, _ tap: UndoTap?, _ rows: [UndoRows], figures: [UndoRows] = [],
                                            _ write: ((Copy) -> Void) throws -> T) throws -> T {
        guard let tap else { return try write { _ in } }
        let before = try read(db, rows), worked = try read(db, figures)
        var dynamicCopies: [Copy] = []
        let result = try write { dynamicCopies.append($0) }
        let after = try read(db, rows)
        var copies = Set(before.keys).union(after.keys).filter { before[$0] != after[$0] }
            .map { Copy(table: $0.table, key: $0.key, before: before[$0], after: after[$0], isFigure: false) }
        copies += dynamicCopies
        guard !copies.isEmpty else { return result }
        copies += worked.map { Copy(table: $0.key.table, key: $0.key.key, before: $0.value, after: nil, isFigure: true) }
        try db.execute(sql: """
            CREATE TABLE IF NOT EXISTS \(table) (
                tapId TEXT NOT NULL, tap TEXT NOT NULL, tableName TEXT NOT NULL, rowKey TEXT NOT NULL,
                before TEXT, after TEXT, isFigure INTEGER NOT NULL, madeAtMs INTEGER NOT NULL, endsAtMs INTEGER NOT NULL,
                PRIMARY KEY (tapId, tableName, rowKey))
            """)
        try prune(db, nowMs: tap.madeAtMs)
        let said = try json(tap)
        for copy in copies {
            try db.execute(sql: """
                INSERT INTO \(table) (tapId, tap, tableName, rowKey, before, after, isFigure, madeAtMs, endsAtMs)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, arguments: [tap.id, said, copy.table, try json(copy.key), try copy.before.map(json), try copy.after.map(json),
                                 copy.isFigure, tap.madeAtMs, tap.endsAtMs])
        }
        return result
    }

    // MARK: List

    /// What can still be undone, the newest first.
    package static func list(_ db: Database, nowMs: Int64) throws -> [UndoTap] {
        guard try db.tableExists(table) else { return [] }
        return try String.fetchAll(db, sql: """
            SELECT tap FROM \(table) WHERE madeAtMs <= ? AND endsAtMs > ? GROUP BY tapId ORDER BY MAX(rowid) DESC
            """, arguments: [nowMs, nowMs]).map { try tap($0) }
    }

    /// Whether the row with this key was taken away by a tap that can still be undone.
    package static func isHeld(_ db: Database, _ name: String, _ key: [String: DatabaseValue], nowMs: Int64) throws -> Bool {
        guard try db.tableExists(table) else { return false }
        return try Bool.fetchOne(db, sql: """
            SELECT EXISTS (SELECT 1 FROM \(table) WHERE tableName = ? AND rowKey = ? AND after IS NULL AND isFigure = 0 AND endsAtMs > ?)
            """, arguments: [name, try json(key.mapValues(text)), nowMs]) == true
    }

    /// The taps that took this row away.
    package static func whoTookAway(_ db: Database, _ name: String, _ key: Cells) throws -> [Kept] {
        guard try db.tableExists(table) else { return [] }
        return try String.fetchAll(db, sql: """
            SELECT tapId FROM \(table) WHERE tableName = ? AND rowKey = ? AND after IS NULL AND isFigure = 0 ORDER BY rowid
            """, arguments: [name, try json(key)]).compactMap { try kept(db, $0) }
    }

    package static func kept(_ db: Database, _ id: String) throws -> Kept? {
        guard try db.tableExists(table) else { return nil }
        let rows = try Row.fetchAll(db, sql: "SELECT *, rowid AS place FROM \(table) WHERE tapId = ? ORDER BY rowid", arguments: [id])
        guard let first = rows.first else { return nil }
        let copies = try rows.map { row in
            Copy(table: row["tableName"], key: try cells(row["rowKey"]), before: try (row["before"] as String?).map(cells),
                 after: try (row["after"] as String?).map(cells), isFigure: row["isFigure"])
        }
        return Kept(tap: try tap(first["tap"]), copies: copies, last: rows.map { $0["place"] as Int64 }.max() ?? 0)
    }

    // MARK: Put back

    /// What stands in the way of an Undo: a later tap on one of its rows, or a row that somebody changed and left no copy of.
    package static func inTheWay(_ db: Database, of kept: Kept, nowMs: Int64) throws -> Answer? {
        for copy in kept.copies where !copy.isFigure {
            if let later = try laterTap(db, copy.table, copy.key, than: kept) { return .changedSince(later, atMs: later.madeAtMs) }
            if copy.table == "dailyMetric" {
                guard let expectedAfter = copy.after,
                      let now = try row(db, copy.table, copy.key) else {
                    return .changedSince(kept.tap, atMs: nowMs)
                }
                for (column, expectedCell) in expectedAfter where (now[column] ?? "n") != expectedCell {
                    return .changedSince(kept.tap, atMs: nowMs)
                }
                continue
            }
            if copy.table == "metricSeries" {
                let now = try row(db, copy.table, copy.key)
                if now != copy.after {
                    return .changedSince(kept.tap, atMs: nowMs)
                }
                continue
            }
            guard let filledIn = changedByTheUserOnly[copy.table] else { continue }
            let now = try row(db, copy.table, copy.key)
            if now?.filter({ !filledIn.contains($0.key) }) != copy.after?.filter({ !filledIn.contains($0.key) }) {
                return .changedSince(kept.tap, atMs: nowMs)
            }
        }
        return nil
    }

    /// The last tap that changed this row after `kept` did.
    package static func laterTap(_ db: Database, _ name: String, _ key: Cells, than kept: Kept) throws -> UndoTap? {
        try String.fetchOne(db, sql: """
            SELECT tap FROM \(table) WHERE tableName = ? AND rowKey = ? AND isFigure = 0 AND rowid > ? ORDER BY rowid DESC LIMIT 1
            """, arguments: [name, try json(key), kept.last]).map { try tap($0) }
    }

    /// The key of a row, for `laterTap`.
    package static func key(_ columns: [String: DatabaseValue]) -> Cells { columns.mapValues(text) }

    /// Puts back every row that the tap changed. What is in the way was asked before. The figures are for whoever knows them.
    package static func putBack(_ db: Database, _ kept: Kept) throws {
        let copies = kept.copies.filter { !$0.isFigure }
            .sorted { (order.firstIndex(of: $0.table) ?? order.count) < (order.firstIndex(of: $1.table) ?? order.count) }
        for copy in copies.reversed() where copy.before == nil {
            let (condition, arguments) = matching(copy.key)
            try db.execute(sql: "DELETE FROM \(copy.table) WHERE \(condition)", arguments: arguments)
        }
        for copy in copies { if let before = copy.before { try put(db, copy.table, copy.key, before) } }
        for copy in copies where copy.table == "ecgReading" && copy.after == nil {
            if let id = String.fromDatabaseValue(value(copy.key["id"] ?? "n")) { try WhoopStore.noteEcgPutBack(db, id) }
        }
    }

    /// Writes a row as it was kept. An update where the row is there: replacing it would take away what belongs to it.
    package static func put(_ db: Database, _ name: String, _ key: Cells, _ row: Cells) throws {
        let columns = row.keys.sorted(), values = columns.map { value(row[$0] ?? "n") }
        let quoted = columns.map(\.quotedDatabaseIdentifier)
        let (condition, arguments) = matching(key)
        try db.execute(sql: "UPDATE \(name) SET \(quoted.map { "\($0) = ?" }.joined(separator: ", ")) WHERE \(condition)",
                       arguments: StatementArguments(values) + arguments)
        guard db.changesCount == 0 else { return }
        try db.execute(sql: "INSERT INTO \(name) (\(quoted.joined(separator: ", "))) VALUES (\(quoted.map { _ in "?" }.joined(separator: ", ")))",
                       arguments: StatementArguments(values))
    }

    /// A row as it is now.
    package static func row(_ db: Database, _ name: String, _ key: Cells) throws -> Cells? {
        guard try db.tableExists(name) else { return nil }
        let (condition, arguments) = matching(key)
        return try Row.fetchOne(db, sql: "SELECT * FROM \(name) WHERE \(condition)", arguments: arguments).map(cells)
    }

    // MARK: Forget

    /// Nothing of this tap can be undone any more.
    package static func forget(_ db: Database, _ id: String) throws {
        guard try db.tableExists(table) else { return }
        try db.execute(sql: "DELETE FROM \(table) WHERE tapId = ?", arguments: [id])
    }

    /// Only a store-wide wipe may discard independent taps.
    static func forgetAll(_ db: Database) throws {
        guard try db.tableExists(table) else { return }
        try db.execute(sql: "DELETE FROM \(table)")
    }

    /// A device erase withdraws a tap as a unit, including its figures and any children without their own
    /// device column (for example ECG packets). A deleted row can exist only in the before image.
    static func forgetDevice(_ db: Database, deviceId: String, hostIDs: [String]) throws {
        guard try db.tableExists(table) else { return }
        let owner = text(deviceId.databaseValue)
        let scopes = hostIDs.compactMap(SleepOverrideDevice.init)
        let prefixes = scopes.flatMap { scope in SleepOverrideDevice.Kind.allCases.map { scope.prefix($0) } }
        func references(_ fields: Cells, in name: String) -> Bool {
            // Match SQLite's binary identities, never a substring of a note, payload or neighbouring id.
            for column in ["deviceId", "workoutDeviceId", "sourceId"] {
                if let id = fields[column], id.utf8.elementsEqual(owner.utf8) { return true }
            }
            guard name == "coreHostState" || name == "hostInputOwnership",
                  let encoded = fields["key"], let key = String.fromDatabaseValue(value(encoded)) else { return false }
            if prefixes.contains(where: { key.utf8.starts(with: $0.utf8) }) ||
                scopes.contains(where: { key == $0.restModeMarker }) { return true }
            // Device ids may themselves contain colons. The final component is the session start.
            guard let split = key.lastIndex(of: ":") else { return false }
            return hostIDs.contains { key[..<split].utf8.elementsEqual((DeviceRegistryStore.editBase + $0).utf8) }
        }

        var invalid = Set<String>()
        let rows = try Row.fetchCursor(db, sql: "SELECT tapId, tableName, rowKey, before, after FROM \(table)")
        while let row = try rows.next() {
            let id: String = row["tapId"], name: String = row["tableName"]
            guard !invalid.contains(id) else { continue }
            let key = try cells(row["rowKey"])
            if references(key, in: name) {
                invalid.insert(id)
                continue
            }
            for column in ["before", "after"] {
                if let image = row[column] as String?, references(try cells(image), in: name) {
                    invalid.insert(id)
                    break
                }
            }
            // A score can stand under a different strap. Match the same days the erase removes even
            // when the copy predates the current provenance or contains only selected columns.
            if name == "dailyMetric", let device = key["deviceId"], let day = key["day"],
               try Int.fetchOne(db, sql: """
                   SELECT 1 FROM scoreInputProvenance WHERE deviceId = ? AND day = ?
                       AND sourceId = ? AND key IN ('recovery', 'strain') LIMIT 1
                   """, arguments: [value(device), value(day), deviceId]) != nil {
                invalid.insert(id)
            }
        }
        for id in invalid { try forget(db, id) }
    }

    /// Re-points Undo copies referencing `from` onto `to` in place (preserving `rowid` tap ordering) when all
    /// non-figure target keys on `to` agree with the post-move store state; forgets only taps whose target keys
    /// collided on `to`, leaving unrelated sources' Undo taps completely untouched.
    static func rekeyOrForgetDevice(_ db: Database, from: String, to: String) throws {
        guard from != to, try db.tableExists(table) else { return }
        let editFrom = "tsleep.editBase.v1:\(from):"
        let editTo = "tsleep.editBase.v1:\(to):"
        let srcToken = SleepOverrideDevice(from)?.token
        let dstToken = SleepOverrideDevice(to)?.token

        func referencesSource(_ c: Cells?) -> Bool {
            guard let c else { return false }
            if c["deviceId"] == "t\(from)" || c["workoutDeviceId"] == "t\(from)" { return true }
            if let k = c["key"] {
                if k.hasPrefix(editFrom) { return true }
                if let srcToken, k.hasPrefix("tgoose.sleep."), k.contains(":\(srcToken):") { return true }
            }
            return false
        }

        func rekey(_ c: Cells) -> Cells {
            var out = c
            if out["deviceId"] == "t\(from)" { out["deviceId"] = "t\(to)" }
            if out["workoutDeviceId"] == "t\(from)" { out["workoutDeviceId"] = "t\(to)" }
            if let k = out["key"] {
                if k.hasPrefix(editFrom) {
                    out["key"] = editTo + String(k.dropFirst(editFrom.count))
                } else if let srcToken, let dstToken, k.hasPrefix("tgoose.sleep."), k.contains(":\(srcToken):") {
                    out["key"] = k.replacingOccurrences(of: ":\(srcToken):", with: ":\(dstToken):")
                    if let v = out["value"] {
                        out["value"] = v.replacingOccurrences(
                            of: "\"deviceToken\":\"\(srcToken)\"",
                            with: "\"deviceToken\":\"\(dstToken)\""
                        )
                    }
                }
            }
            return out
        }

        let allRows = try Row.fetchAll(db, sql: "SELECT *, rowid AS place FROM \(table) ORDER BY rowid")
        var rowsByTap: [String: [Row]] = [:]
        var tapOrder: [String] = []
        for r in allRows {
            let tid: String = r["tapId"]
            if rowsByTap[tid] == nil { tapOrder.append(tid) }
            rowsByTap[tid, default: []].append(r)
        }

        // A later delete leaves no live workout to compare an earlier edit with. Walk backwards, keeping
        // the exact row the next accepted tap would restore. Never bridge a rejected tap or a missing link.
        let workoutTables: Set<String> = ["workout", "workoutRecording", "workoutElevation",
                                          "workoutEnergySource", "workoutHeartRateFill"]
        var restored: [Place: Cells] = [:]
        var refused: Set<Place> = []
        for tid in tapOrder.reversed() {
            guard let tapRows = rowsByTap[tid] else { continue }
            var decoded: [(place: Int64, tableName: String, isFigure: Bool, key: Cells, before: Cells?, after: Cells?, touchesFrom: Bool)] = []
            var tapTouchesFrom = false
            for r in tapRows {
                let k = try cells(r["rowKey"] as String)
                let b = try (r["before"] as String?).map(cells)
                let a = try (r["after"] as String?).map(cells)
                let hit = referencesSource(k) || referencesSource(b) || referencesSource(a)
                if hit { tapTouchesFrom = true }
                decoded.append((r["place"], r["tableName"], r["isFigure"], k, b, a, hit))
            }
            guard tapTouchesFrom else { continue }

            var updates: [(place: Int64, keyJSON: String, beforeJSON: String?, afterJSON: String?)] = []
            var prior: [(Place, Cells?)] = []
            var seenKeys = Set<String>()
            var canRekey = true
            for item in decoded {
                let newKey = item.touchesFrom ? rekey(item.key) : item.key
                let newBefore = item.before.map { item.touchesFrom ? rekey($0) : $0 }
                let newAfter = item.after.map { item.touchesFrom ? rekey($0) : $0 }
                let keyJSON = try json(newKey)
                let composite = "\(item.tableName)\u{0}\(keyJSON)"
                if !seenKeys.insert(composite).inserted {
                    canRekey = false
                    break
                }
                if !item.isFigure && item.touchesFrom {
                    let current = try row(db, item.tableName, newKey)
                    if workoutTables.contains(item.tableName) {
                        let place = Place(table: item.tableName, key: newKey)
                        guard !refused.contains(place) else {
                            canRekey = false
                            break
                        }
                        if current == nil {
                            guard restored[place] == newAfter else {
                                canRekey = false
                                break
                            }
                            prior.append((place, newBefore))
                        } else if newAfter == nil {
                            canRekey = false
                            break
                        }
                    } else if (current == nil) != (newAfter == nil) {
                        canRekey = false
                        break
                    }
                }
                if item.touchesFrom {
                    updates.append((
                        place: item.place,
                        keyJSON: keyJSON,
                        beforeJSON: try newBefore.map(json),
                        afterJSON: try newAfter.map(json)
                    ))
                }
            }

            if canRekey {
                for (place, before) in prior { restored[place] = before }
                for u in updates {
                    try db.execute(
                        sql: "UPDATE \(table) SET rowKey = ?, before = ?, after = ? WHERE rowid = ?",
                        arguments: [u.keyJSON, u.beforeJSON, u.afterJSON, u.place]
                    )
                }
            } else {
                for item in decoded where item.touchesFrom && !item.isFigure && workoutTables.contains(item.tableName) {
                    refused.insert(Place(table: item.tableName, key: rekey(item.key)))
                }
                try forget(db, tid)
            }
        }
    }

    /// Takes away the copies whose time is over, and those of a clock that was ahead: no list has them.
    static func prune(_ db: Database, nowMs: Int64) throws {
        guard try db.tableExists(table) else { return }
        try db.execute(sql: "DELETE FROM \(table) WHERE endsAtMs <= ? OR madeAtMs > ?", arguments: [nowMs, nowMs + UndoTap.windowMs])
    }

    /// Takes the copies out of a backup, a file of its own: what was deleted is in no backup. Its bytes go too.
    static func leaveOut(_ copy: DatabaseQueue) throws {
        guard try copy.read({ try $0.tableExists(table) }) else { return }
        try copy.writeWithoutTransaction { db in try db.execute(sql: "PRAGMA secure_delete = ON; DROP TABLE \(table)") }
    }

    // MARK: Rows

    private struct Place: Hashable { let table: String, key: Cells }

    private static func read(_ db: Database, _ rows: [UndoRows]) throws -> [Place: Cells] {
        var found: [Place: Cells] = [:]
        for some in rows where try db.tableExists(some.table) {
            let key = try db.primaryKey(some.table).columns
            for row in try Row.fetchAll(db, sql: "SELECT * FROM \(some.table) WHERE \(some.condition)", arguments: some.arguments) {
                let all = cells(row)
                found[Place(table: some.table, key: all.filter { key.contains($0.key) })] = all
            }
        }
        return found
    }

    private static func matching(_ key: Cells) -> (condition: String, arguments: StatementArguments) {
        let columns = key.keys.sorted()
        return (columns.map { "\($0.quotedDatabaseIdentifier) IS ?" }.joined(separator: " AND "),
                StatementArguments(columns.map { value(key[$0] ?? "n") }))
    }

    package static func cells(_ row: Row) -> Cells {
        var out: Cells = [:]
        for (column, value) in row { out[column] = text(value) }
        return out
    }

    private static func cells(_ text: String) throws -> Cells { try JSONDecoder().decode(Cells.self, from: Data(text.utf8)) }
    private static func tap(_ text: String) throws -> UndoTap { try JSONDecoder().decode(UndoTap.self, from: Data(text.utf8)) }

    private static func json<T: Encodable>(_ value: T) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        return String(decoding: try encoder.encode(value), as: UTF8.self)
    }

    /// The letter says the type: 3 and 3.0 are two values.
    private static func text(_ value: DatabaseValue) -> String {
        switch value.storage {
        case .null: "n"
        case .int64(let number): "i\(number)"
        case .double(let number): "r\(number)"
        case .string(let string): "t\(string)"
        case .blob(let data): "b\(data.base64EncodedString())"
        }
    }

    package static func value(_ text: String) -> DatabaseValue {
        let rest = String(text.dropFirst())
        switch text.first {
        case "i": return Int64(rest)?.databaseValue ?? .null
        case "r": return Double(rest)?.databaseValue ?? .null
        case "t": return rest.databaseValue
        case "b": return Data(base64Encoded: rest)?.databaseValue ?? .null
        default: return .null
        }
    }
}
