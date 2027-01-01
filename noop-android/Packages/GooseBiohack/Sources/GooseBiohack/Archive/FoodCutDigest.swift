import Foundation
import GRDB

/// The "food cut" (`CoreBackup.journalFoodCut`, `CoreBackup.kt:268-300`): the SHA-256 that ties a dose journal to the food
/// log it was saved with. Restore refuses a pair whose cuts differ ("The food and dose journal come from different saves").
///
/// The ids are the `food:<id>:<segment>` refs of the `FOOD_LOG_*` doses that can be read, without the prefix and the last segment, deduplicated
/// and sorted by UTF-16 code units. Each id becomes `[id, column, value, ...]` with the `foodLogEntry` columns sorted the same
/// way and every value read the way Android's `Cursor.getString` reads it (`CursorWindow`: INTEGER `%lld`, REAL C `%g`,
/// NULL stays null). The `org.json` array text (`/` written as `\/`) is hashed as UTF-8.
public enum FoodCutDigest {
    public struct UnreadableValue: Error, CustomStringConvertible {
        public var description: String { "Unable to convert BLOB to string" }
    }

    /// `nil` when the journal holds no food-derived dose with a `food:` ref.
    public static func compute(coreDatabaseAt corePath: String, journalAt journalPath: String) throws -> String? {
        let ids = try foodIds(journalAt: journalPath)
        if ids.isEmpty { return nil }
        let core = try DatabaseQueue(path: corePath, configuration: readOnly())
        defer { try? core.close() }
        let facts: [OrgJson] = try core.read { db in
            try ids.sorted(by: String.kotlinLess).map { id in
                var entry: [OrgJson] = [.string(id)]
                if let row = try Row.fetchOne(db, sql: "SELECT * FROM foodLogEntry WHERE id = ?", arguments: [id]) {
                    for name in row.columnNames.sorted(by: String.kotlinLess) {
                        entry.append(.string(name))
                        entry.append(try cursorString(row[name] as DatabaseValue))
                    }
                }
                return .array(entry)
            }
        }
        return Sha256.hex(try OrgJson.serialize(.array(facts)))
    }

    /// The food ids the journal's food-derived doses point at.
    static func foodIds(journalAt journalPath: String) throws -> Set<String> {
        let journal = try DatabaseQueue(path: journalPath, configuration: readOnly())
        defer { try? journal.close() }
        let payloads = try journal.read { db in try Row.fetchAll(db, sql: "SELECT payload FROM dose_logs").map { SqlCell.text($0, 0) ?? "" } }
        var ids = Set<String>()
        for payload in payloads {
            // UTF-16 code units, as Kotlin `startsWith` / `substringBeforeLast` compare (not Swift's grapheme clusters).
            // One that cannot be read names no food. Its row is in the backup as it is.
            guard let dose = try? OrgJson.parseObject(payload) else { continue }
            guard dose.optString("sourceKind").utf16.starts(with: "FOOD_LOG_".utf16) else { continue }
            let ref = Array(dose.optString("externalRefId").utf16)
            guard ref.starts(with: "food:".utf16) else { continue }
            let rest = ref.dropFirst(5)
            ids.insert(String(decoding: rest.lastIndex(of: 0x3A).map { rest[..<$0] } ?? rest, as: UTF16.self))
        }
        return ids
    }

    /// Android `CursorWindow.nativeGetString`.
    static func cursorString(_ value: DatabaseValue) throws -> OrgJson {
        switch value.storage {
        case .null: return .null
        case .int64(let v): return .string(String(v))
        case .double(let d): return .string(String(format: "%g", d))
        case .string(let s): return .string(s)
        case .blob: throw UnreadableValue()
        }
    }

    private static func readOnly() -> Configuration {
        var config = Configuration()
        config.readonly = true
        return config
    }
}
