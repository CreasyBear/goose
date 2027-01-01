import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// Shared helpers for the `BiohackStore` tests: throwaway directories, a fixed zone and clock, schema dumps.

let storeZone = PkZone.fixed(offsetSec: 36_000)
let fixedClock: @Sendable () -> Int64 = { 1_765_000_000 }

/// A fresh directory under the system temporary directory, removed by `cleanup`.
struct ScratchDir {
    let url: URL
    init() throws {
        url = FileManager.default.temporaryDirectory.appendingPathComponent("goose-biohack-store-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    }
    func path(_ name: String) -> String { url.appendingPathComponent(name).path }
    func cleanup() { try? FileManager.default.removeItem(at: url) }
}

func withScratch<T>(_ body: (ScratchDir) async throws -> T) async throws -> T {
    let dir = try ScratchDir()
    defer { dir.cleanup() }
    return try await body(dir)
}

func makeDose(_ id: String, _ compound: String = "caffeine", mg: Double = 100, at: Int64 = 1_760_000_000, unit: DoseUnit = .mg,
              source: DoseSourceKind = .manual, ref: String? = nil, offset: Int? = 36_000) throws -> DoseEvent {
    try DoseEvent(id, compound, compound.capitalized, mg, at, 5.0, doseUnit: unit, sourceKind: source, externalRefId: ref,
                  utcOffsetSeconds: offset)
}

/// `sqlite_master` (minus `android_metadata` and SQLite internals) plus `table_info` / `index_list` / `foreign_key_list`
/// of every table, one line each, in a stable order: two databases with the same dump have the same schema.
@Sendable func schemaDump(_ db: Database) throws -> [String] {
    var out: [String] = []
    let objects = try Row.fetchAll(db, sql: """
        SELECT type, name, tbl_name, sql FROM sqlite_master
        WHERE name NOT LIKE 'sqlite_stat%' AND tbl_name <> 'android_metadata' ORDER BY type, name
        """)
    for o in objects {
        out.append("master|\(o["type"] as String)|\(o["name"] as String)|\(o["tbl_name"] as String)|\((o["sql"] as String?) ?? "NULL")")
    }
    for o in objects where (o["type"] as String) == "table" {
        let t: String = o["name"]
        for c in try Row.fetchAll(db, sql: "PRAGMA table_info(\(t))") {
            out.append("col|\(t)|\(c["cid"] as Int)|\(c["name"] as String)|\(c["type"] as String)|\(c["notnull"] as Int)|"
                       + "\((c["dflt_value"] as String?) ?? "NULL")|\(c["pk"] as Int)")
        }
        for i in try Row.fetchAll(db, sql: "PRAGMA index_list(\(t))") {
            out.append("idx|\(t)|\(i["name"] as String)|\(i["unique"] as Int)|\(i["origin"] as String)|\(i["partial"] as Int)")
        }
        for f in try Row.fetchAll(db, sql: "PRAGMA foreign_key_list(\(t))") {
            out.append("fk|\(t)|\(f["table"] as String)|\(f["from"] as String)|\(f["to"] as String)|\(f["on_delete"] as String)")
        }
    }
    return out.sorted()
}

func columns(_ db: Database, _ table: String) throws -> [String] {
    try Row.fetchAll(db, sql: "PRAGMA table_info(\(table))").map {
        "\($0["name"] as String) \($0["type"] as String) \($0["notnull"] as Int) \(($0["dflt_value"] as String?) ?? "NULL") \($0["pk"] as Int)"
    }
}

/// Runs each labelled single-value query inside GRDB and returns the first column as text (`nil` for NULL / no row), so
/// the caller asserts outside GRDB's queue, where Swift Testing knows the current test.
func scalars(_ writer: any DatabaseWriter, _ queries: KeyValuePairs<String, String>) async throws -> [String: String?] {
    let list = queries.map { ($0.key, $0.value) }
    return try await writer.read { db in
        var out: [String: String?] = [:]
        for (label, sql) in list { out[label] = try Row.fetchOne(db, sql: sql).flatMap { SqlCell.text($0, 0) } }
        return out
    }
}

/// True when `body` fails with a SQLite error (a constraint), for use inside a GRDB closure.
func refusesWithDatabaseError(_ body: () throws -> Void) -> Bool {
    do { try body(); return false } catch is DatabaseError { return true } catch { return false }
}
