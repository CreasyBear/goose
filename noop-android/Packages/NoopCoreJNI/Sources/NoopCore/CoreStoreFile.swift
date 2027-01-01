import Foundation
import GRDB
import StrandCore
import WhoopStore

/// The Android app's only reads of the live core store `noop-core.sqlite` (Kotlin `CoreStoreFile`). The core keeps that file
/// open in its own SQLite for the whole session, and two SQLite libraries must never have one file open at once (file locks
/// are per process, so neither sees the other's), so Android's SQLite never opens it: every read is one call here, on a
/// short-lived connection of the core's own SQLite, which sees the session's connections and their locks. The path is the
/// caller's, so the calls also work before a session starts (restore recovery at app start).
enum CoreStoreFile {
    private struct Failure: Error, CustomStringConvertible { let description: String }

    /// `{"path", "dest"}`: a consistent copy of the store at `dest` (SQLite's online backup, through the store's WAL), for
    /// the app to open: a file nobody else has open. `dest` must not exist.
    static func snapshot(_ args: [String: Any]) -> String {
        guard let path = args["path"] as? String, !path.isEmpty,
              let dest = args["dest"] as? String, !dest.isEmpty else { return #"{"error":"invalid"}"# }
        guard isCoreStore(path) else { return #"{"error":"notTheCoreStore"}"# }
        // The copy goes to a new file: never over one that exists (the dose journal among them).
        guard !FileManager.default.fileExists(atPath: dest) else { return #"{"error":"destinationExists"}"# }
        do {
            try BackupArchive.snapshotLiveDatabase(from: URL(fileURLWithPath: path), to: URL(fileURLWithPath: dest))
            return #"{"ok":true}"#
        } catch {
            return encode(["error": "snapshot", "detail": String(describing: error)])
        }
    }

    /// `{"path"}`: `PRAGMA integrity_check(1)` of the store, the check Android's `isDatabaseIntegrityOk` runs.
    /// `{"ok": true}`, or `{"ok": false, "integrity": <SQLite's complaint or the open error>}`. `cannotOpen` is true only when the
    /// file itself is why nothing of it can be read. A complaint about a store that opens is not that. `notRead` is true when the look
    /// itself failed, as on a busy or failing disk: nobody can say of the file then.
    static func verify(_ args: [String: Any]) -> String {
        guard let path = args["path"] as? String, !path.isEmpty else { return #"{"error":"invalid"}"# }
        guard isCoreStore(path) else { return #"{"error":"notTheCoreStore"}"# }
        do {
            let rows = try read(path) { db in try String.fetchAll(db, sql: "PRAGMA integrity_check(1)") }
            let ok = rows.count == 1 && rows[0].lowercased() == "ok"
            return encode(["ok": ok, "integrity": rows.first ?? "no answer"])
        } catch {
            let code = (error as? DatabaseError)?.resultCode
            let isTheFile = code == .SQLITE_NOTADB || code == .SQLITE_CORRUPT
            return encode(["ok": false, "integrity": String(describing: error), "cannotOpen": isTheFile, "notRead": !isTheFile])
        }
    }

    /// `{"path", "ids"}`: each `foodLogEntry` row named in `ids`, as `{"id", "columns": [[name, text or null], …]}`, or
    /// `{"id"}` alone when there is no such row. Each value is the text Android's `Cursor.getString` gives for it
    /// ([cursorText]), so the backup's food cut (`gooseJournalFoodSha256`) hashes the same bytes as before.
    static func foodRows(_ args: [String: Any]) -> String {
        guard let path = args["path"] as? String, !path.isEmpty, let ids = args["ids"] as? [String] else {
            return #"{"error":"invalid"}"#
        }
        guard isCoreStore(path) else { return #"{"error":"notTheCoreStore"}"# }
        do {
            let rows = try read(path) { db -> [[String: Any]] in
                try ids.map { id -> [String: Any] in
                    guard let row = try GRDB.Row.fetchOne(db, sql: "SELECT * FROM foodLogEntry WHERE id = ?", arguments: [id]) else {
                        return ["id": id]
                    }
                    var columns: [[Any]] = []
                    for (name, value) in row {
                        let text = try cursorText(value)
                        columns.append([name, text.map { $0 as Any } ?? NSNull()])
                    }
                    return ["id": id, "columns": columns]
                }
            }
            return encode(["rows": rows])
        } catch {
            return encode(["error": "foodRows", "detail": String(describing: error)])
        }
    }

    /// These calls open only the core's own store: the file the session has open, or, before a session starts, a file named
    /// as the app names it (`files/core/noop-core.sqlite`). Any other path is refused, so they can never open the app's dose
    /// journal (which only Android's SQLite may have open outside a `biohack.*` op) or any other database.
    static func isCoreStore(_ path: String) -> Bool {
        let given = URL(fileURLWithPath: path).standardizedFileURL
        if let live = ShadowSession.storeAndPath?.path, !live.isEmpty,
           URL(fileURLWithPath: live).standardizedFileURL.path == given.path { return true }
        return given.lastPathComponent == "noop-core.sqlite"
    }

    /// What Android's `CursorWindow` returns from `getString` for a value: an integer in decimal (`%lld`), a real as C's
    /// `%g`, text as it is, null as null. A blob has no text there (Android throws), so it fails here too.
    static func cursorText(_ value: DatabaseValue) throws -> String? {
        switch value.storage {
        case .null: return nil
        case .int64(let i): return String(i)
        case .double(let d): return String(format: "%g", d)
        case .string(let s): return s
        case .blob: throw Failure(description: "Unable to convert BLOB to string")
        }
    }

    /// One short-lived connection of the core's SQLite on `path`: read-only first; read-write only when a WAL file has no
    /// `-shm` yet and read-only cannot build it (as `DatabaseIntegrity.quickCheckFailure` does). Closed before returning.
    private static func read<T>(_ path: String, _ body: (Database) throws -> T) throws -> T {
        guard FileManager.default.fileExists(atPath: path) else { throw Failure(description: "no database file at that path") }
        do {
            return try open(path, readonly: true, body)
        } catch {
            return try open(path, readonly: false, body)
        }
    }

    private static func open<T>(_ path: String, readonly: Bool, _ body: (Database) throws -> T) throws -> T {
        var config = GRDB.Configuration()
        config.readonly = readonly
        // Wait out a busy lock as the session's own store does (`WhoopStore`'s `busyMode = .timeout(5)`): a transient
        // SQLITE_BUSY must not fail a verify and send a good restore into its rollback.
        config.busyMode = .timeout(5)
        let queue = try GRDB.DatabaseQueue(path: path, configuration: config)
        defer { try? queue.close() }
        return try queue.read(body)
    }

    private static func encode(_ object: [String: Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: object),
              let text = String(data: data, encoding: .utf8) else { return #"{"error":"encode"}"# }
        return text
    }
}
