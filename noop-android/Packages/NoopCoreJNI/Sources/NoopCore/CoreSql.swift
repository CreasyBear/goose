import Foundation
import GRDB
import StrandCore
import WhoopStore

/// Fork (DX23876), Android without Room (`docs/fork/android/CORE-ONLY-PLAN.md`): the Android app's data access,
/// answered by the core's own store. Room and GRDB share the table and column names of every table both carry
/// (`schema_oracle.json`), so the queries Android's DAO always ran run unchanged here, through the store's own
/// connection: a second SQLite library opening the same file in one process would lose its locks to the first.
///
/// Values cross as JSON: integers, doubles, text, null, and blobs as `{"b64": …}`.
enum CoreSql {
    struct Statement {
        let sql: String
        let values: [DatabaseValue]
        let arguments: StatementArguments
    }

    enum WriteImpact: Equatable {
        case none
        case inputDays(deviceId: String, timestamps: [Int])
        case deviceWide
    }

    private enum Token: Equatable {
        case word(String)        // bare identifier or keyword (original casing)
        case quoted(String)      // quoted identifier (`...`, "...", [...])
        case string(String)      // single-quoted SQL string literal ('...')
        case number(String)      // integer/decimal literal
        case placeholder         // ?
        case lparen              // (
        case rparen              // )
        case comma               // ,
        case dot                 // .
        case semicolon           // ;
        case minus               // -
        case other               // any other punctuation/operator
    }

    /// Non-scoring tables whose mutations never change DailyAnalysis inputs.
    private static let nonScoringTables: Set<String> = [
        "battery", "device", "paireddevice", "livesession", "journal", "labmarker",
        "cursors", "cursor", "settings", "kv", "corehoststate", "goalpreferencestate",
        "ppgwaveformsample", "ecgwaveformsample", "ecgreading", "ecgreadingpacket",
        "healthexportchange", "healthexportversion", "rawbatch",
        "musclerecoveryfeedback", "activitycandidate", "activitysuggestionanswer",
        "scoreinputprovenance",
        "liftexercise", "liftprogram", "liftprogramitem", "liftsession", "liftset",
    ]

    /// `metricSeries` keys that can feed scoring/Healthspan/RhythmAge/baselines.
    private static let scoringMetricSeriesKeys: Set<String> = [
        "vo2max", "weight", "body_fat", "body_fat_pct", "lean_mass", "lean_mass_kg", "stress",
        "rhr", "resting_hr", "rhr_primary_session", "hrv",
        "sleep_total_min", "sleep_performance", "sleep_need_min", "sleep_consistency",
        "steps", "active_kcal", "basal_kcal",
        "spo2", "resp_rate", "skin_temp",
        "workout_peak_hr", "rhythm_age_hours",
    ]

    /// Raw sensor tables keyed by `(deviceId, ts)` whose single-row inserts can stamp exact UTC days
    /// via `WhoopStore.markAnalysisInputsChanged` instead of invalidating all devices globally.
    private static let perDayTimestampTables: Set<String> = [
        "hrsample", "hrsamplealt", "rrinterval", "gravitysample", "stepsample",
        "respsample", "skintempsample", "spo2sample", "sleepstatesample",
        "v18auxsample", "event", "ppghrsample",
    ]

    /// Calendar-day tables keyed by `(deviceId, day)` (`YYYY-MM-DD`) whose single-row inserts can
    /// stamp the affected UTC days for that device without invalidating other devices' 60-day caches.
    private static let perDayCalendarTables: Set<String> = [
        "appledaily", "dailymetric",
    ]

    /// The rows `sql` returns, as `{"columns": [...], "rows": [[...], ...]}`.
    static func query(_ args: [String: Any]) async -> String {
        guard let writer = ShadowSession.storeAndPath?.0.registryWriter else { return #"{"error":"noStore"}"# }
        guard let statement = statement(args) else { return #"{"error":"invalid"}"# }
        do {
            let result = try await writer.read { db -> [String: Any] in
                let cursor = try Row.fetchCursor(db, sql: statement.sql, arguments: statement.arguments)
                var columns: [String]?
                var rows: [[Any]] = []
                while let row = try cursor.next() {
                    if columns == nil { columns = Array(row.columnNames) }
                    rows.append(row.databaseValues.map(json))
                }
                return ["columns": columns ?? [], "rows": rows]
            }
            return encode(result)
        } catch {
            return encode(["error": "sql", "detail": String(describing: error)])
        }
    }

    /// Runs every statement in one write transaction; `{"changes": [...], "rowids": [...]}` per statement, or an
    /// error, in which case nothing was written.
    static func exec(_ args: [String: Any]) async -> String {
        guard let writer = ShadowSession.storeAndPath?.0.registryWriter else { return #"{"error":"noStore"}"# }
        let raw = args["statements"] as? [[String: Any]] ?? []
        let statements = raw.compactMap(statement)
        guard !statements.isEmpty, statements.count == raw.count else { return #"{"error":"invalid"}"# }
        do {
            let (result, touchedColdHourBlock) = try await writer.write { db -> ([String: Any], Bool) in
                var changes: [Int] = [], rowids: [Int64] = []
                var inputTimestampsByDevice: [String: Set<Int>] = [:]
                var needsDeviceWideInvalidation = false
                var touchedCold = false
                for statement in statements {
                    try db.execute(sql: statement.sql, arguments: statement.arguments)
                    let changed = db.changesCount
                    changes.append(changed)
                    // Room's insert answer: the new row's id, or -1 when the conflict clause kept the old row.
                    rowids.append(changed > 0 ? db.lastInsertedRowID : -1)
                    if changed > 0 && statement.sql.lowercased().contains("coldhourblock") {
                        touchedCold = true
                    }
                    if changed > 0 && !needsDeviceWideInvalidation {
                        switch writeImpact(of: statement) {
                        case .none:
                            break
                        case .inputDays(let deviceId, let timestamps):
                            inputTimestampsByDevice[deviceId, default: []].formUnion(timestamps)
                        case .deviceWide:
                            needsDeviceWideInvalidation = true
                        }
                    }
                }
                // Only invalidate analysis caches when a scoring-relevant table actually changed:
                // non-scoring tables (battery, device, journal, etc.) never bump analysisDeviceRevision,
                // and timestamped/day-keyed inserts stamp only the affected device + UTC day(s).
                if needsDeviceWideInvalidation {
                    try WhoopStore.markHostWrite(db)
                } else if !inputTimestampsByDevice.isEmpty {
                    for (deviceId, timestamps) in inputTimestampsByDevice {
                        try WhoopStore.markAnalysisInputsChanged(db, deviceId: deviceId, timestamps: timestamps)
                    }
                }
                return (["changes": changes, "rowids": rowids], touchedCold)
            }
            if touchedColdHourBlock {
                WhoopStore.invalidateColdSummaryCache()
            }
            return encode(result)
        } catch {
            return encode(["error": "sql", "detail": String(describing: error)])
        }
    }

    static func writeImpact(of statement: Statement) -> WriteImpact {
        let tokens = tokenize(statement.sql)
        guard !tokens.isEmpty else { return .deviceWide }

        // Conservative fallback if multiple statements appear in one SQL string.
        if let semi = tokens.firstIndex(of: .semicolon), semi < tokens.count - 1 {
            return .deviceWide
        }

        var idx = 0
        guard case .word(let firstWord) = tokens[idx] else { return .deviceWide }
        let verb = firstWord.uppercased()
        idx += 1

        var isInsertOrReplace = false
        switch verb {
        case "INSERT":
            isInsertOrReplace = true
            if idx + 1 < tokens.count,
               case .word(let orWord) = tokens[idx], orWord.uppercased() == "OR",
               case .word(let conflict) = tokens[idx + 1],
               ["ABORT", "FAIL", "IGNORE", "REPLACE", "ROLLBACK"].contains(conflict.uppercased()) {
                idx += 2
            }
            guard idx < tokens.count, case .word(let intoWord) = tokens[idx], intoWord.uppercased() == "INTO" else {
                return .deviceWide
            }
            idx += 1
        case "REPLACE":
            isInsertOrReplace = true
            guard idx < tokens.count, case .word(let intoWord) = tokens[idx], intoWord.uppercased() == "INTO" else {
                return .deviceWide
            }
            idx += 1
        case "UPDATE":
            if idx + 1 < tokens.count,
               case .word(let orWord) = tokens[idx], orWord.uppercased() == "OR",
               case .word(let conflict) = tokens[idx + 1],
               ["ABORT", "FAIL", "IGNORE", "REPLACE", "ROLLBACK"].contains(conflict.uppercased()) {
                idx += 2
            }
        case "DELETE":
            guard idx < tokens.count, case .word(let fromWord) = tokens[idx], fromWord.uppercased() == "FROM" else {
                return .deviceWide
            }
            idx += 1
        default:
            return .deviceWide
        }

        guard let (rawTable, nextIdx) = parseTableName(tokens: tokens, start: idx) else {
            return .deviceWide
        }
        let table = rawTable.lowercased()

        if nonScoringTables.contains(table) || table.hasPrefix("food") || table.hasPrefix("coach") {
            return .none
        }

        if table == "metricseries" {
            if isInsertOrReplace,
               let colValues = extractInsertColumnValues(tokens: tokens, start: nextIdx, values: statement.values),
               let key = stringValue(colValues["key"]) {
                return scoringMetricSeriesKeys.contains(key.lowercased()) ? .deviceWide : .none
            }
            return .deviceWide
        }

        if perDayTimestampTables.contains(table) {
            if isInsertOrReplace,
               let colValues = extractInsertColumnValues(tokens: tokens, start: nextIdx, values: statement.values),
               let deviceId = stringValue(colValues["deviceid"]), !deviceId.isEmpty,
               let ts = intValue(colValues["ts"]) {
                return .inputDays(deviceId: deviceId, timestamps: [ts])
            }
            return .deviceWide
        }

        if perDayCalendarTables.contains(table) {
            if isInsertOrReplace,
               let colValues = extractInsertColumnValues(tokens: tokens, start: nextIdx, values: statement.values),
               let deviceId = stringValue(colValues["deviceid"]), !deviceId.isEmpty,
               let day = stringValue(colValues["day"]),
               let utcMid = HostTimeZone.utcMidnightEpoch(forDayKey: day) {
                return .inputDays(deviceId: deviceId, timestamps: [utcMid - 86_400, utcMid, utcMid + 86_400])
            }
            return .deviceWide
        }

        // Known scoring tables (sleepSession, workout, dayOwnership, dismissedSleep, dismissedWorkout,
        // appleStepHour) and any unrecognized table conservatively invalidate device-wide.
        return .deviceWide
    }

    private static func parseIdentifier(_ token: Token) -> String? {
        switch token {
        case .word(let s), .quoted(let s): return s
        default: return nil
        }
    }

    private static func parseTableName(tokens: [Token], start: Int) -> (String, Int)? {
        guard start < tokens.count, let first = parseIdentifier(tokens[start]) else { return nil }
        if start + 2 < tokens.count, tokens[start + 1] == .dot, let second = parseIdentifier(tokens[start + 2]) {
            return (second, start + 3)
        }
        return (first, start + 1)
    }

    private static func extractInsertColumnValues(
        tokens: [Token],
        start: Int,
        values: [DatabaseValue]
    ) -> [String: DatabaseValue]? {
        var idx = start
        guard idx < tokens.count, tokens[idx] == .lparen else { return nil }
        idx += 1

        var columns: [String] = []
        while idx < tokens.count {
            guard let col = parseIdentifier(tokens[idx]) else { return nil }
            columns.append(col.lowercased())
            idx += 1
            guard idx < tokens.count else { return nil }
            if tokens[idx] == .comma {
                idx += 1
            } else if tokens[idx] == .rparen {
                idx += 1
                break
            } else {
                return nil
            }
        }
        guard !columns.isEmpty, idx < tokens.count, case .word(let clauseWord) = tokens[idx] else { return nil }
        let clause = clauseWord.uppercased()
        idx += 1

        var paramIdx = 0
        func parseSingleValue(at i: inout Int) -> DatabaseValue? {
            guard i < tokens.count else { return nil }
            switch tokens[i] {
            case .placeholder:
                guard paramIdx < values.count else { return nil }
                let v = values[paramIdx]
                paramIdx += 1
                i += 1
                return v
            case .string(let s):
                i += 1
                return s.databaseValue
            case .number(let n):
                i += 1
                if let intVal = Int64(n) { return intVal.databaseValue }
                if let dblVal = Double(n) { return dblVal.databaseValue }
                return nil
            case .minus:
                guard i + 1 < tokens.count, case .number(let n) = tokens[i + 1] else { return nil }
                i += 2
                if let intVal = Int64("-" + n) { return intVal.databaseValue }
                if let dblVal = Double("-" + n) { return dblVal.databaseValue }
                return nil
            case .word(let w) where w.uppercased() == "NULL":
                i += 1
                return .null
            default:
                return nil
            }
        }

        var map: [String: DatabaseValue] = [:]
        if clause == "VALUES" {
            guard idx < tokens.count, tokens[idx] == .lparen else { return nil }
            idx += 1
            for colIndex in 0..<columns.count {
                guard let val = parseSingleValue(at: &idx) else { return nil }
                map[columns[colIndex]] = val
                guard idx < tokens.count else { return nil }
                if colIndex < columns.count - 1 {
                    guard tokens[idx] == .comma else { return nil }
                    idx += 1
                } else {
                    guard tokens[idx] == .rparen else { return nil }
                    idx += 1
                }
            }
            // Reject multi-row VALUES (...), (...) conservatively.
            if idx < tokens.count, tokens[idx] == .comma { return nil }
            return map
        } else if clause == "SELECT" {
            for colIndex in 0..<columns.count {
                guard let val = parseSingleValue(at: &idx) else { return nil }
                map[columns[colIndex]] = val
                if colIndex < columns.count - 1 {
                    guard idx < tokens.count, tokens[idx] == .comma else { return nil }
                    idx += 1
                }
            }
            if idx < tokens.count {
                switch tokens[idx] {
                case .semicolon: break
                case .word(let w) where ["WHERE", "FROM", "ON"].contains(w.uppercased()): break
                default: return nil
                }
            }
            return map
        }
        return nil
    }

    private static func stringValue(_ dbv: DatabaseValue?) -> String? {
        guard let dbv else { return nil }
        if case .string(let s) = dbv.storage { return s }
        return nil
    }

    private static func intValue(_ dbv: DatabaseValue?) -> Int? {
        guard let dbv else { return nil }
        switch dbv.storage {
        case .int64(let i): return Int(i)
        case .double(let d): return Int(exactly: d)
        default: return nil
        }
    }

    private static func tokenize(_ sql: String) -> [Token] {
        let chars = Array(sql.unicodeScalars)
        let n = chars.count
        var i = 0
        var tokens: [Token] = []

        while i < n {
            let c = chars[i]
            if c == " " || c == "\t" || c == "\n" || c == "\r" {
                i += 1
                continue
            }
            // Line comment: -- ... \n
            if c == "-", i + 1 < n, chars[i + 1] == "-" {
                i += 2
                while i < n && chars[i] != "\n" { i += 1 }
                continue
            }
            // Block comment: /* ... */
            if c == "/", i + 1 < n, chars[i + 1] == "*" {
                i += 2
                while i + 1 < n && !(chars[i] == "*" && chars[i + 1] == "/") { i += 1 }
                i = min(n, i + 2)
                continue
            }
            // Quoted identifier or string literal
            if c == "'" || c == "\"" || c == "`" {
                let quote = c
                i += 1
                var out = ""
                while i < n {
                    if chars[i] == quote {
                        if i + 1 < n && chars[i + 1] == quote {
                            out.unicodeScalars.append(quote)
                            i += 2
                            continue
                        }
                        i += 1
                        break
                    }
                    out.unicodeScalars.append(chars[i])
                    i += 1
                }
                tokens.append(quote == "'" ? .string(out) : .quoted(out))
                continue
            }
            if c == "[" {
                i += 1
                var out = ""
                while i < n && chars[i] != "]" {
                    out.unicodeScalars.append(chars[i])
                    i += 1
                }
                if i < n { i += 1 }
                tokens.append(.quoted(out))
                continue
            }
            switch c {
            case "?": tokens.append(.placeholder); i += 1; continue
            case "(": tokens.append(.lparen); i += 1; continue
            case ")": tokens.append(.rparen); i += 1; continue
            case ",": tokens.append(.comma); i += 1; continue
            case ".": tokens.append(.dot); i += 1; continue
            case ";": tokens.append(.semicolon); i += 1; continue
            case "-": tokens.append(.minus); i += 1; continue
            default: break
            }
            if c >= "0" && c <= "9" {
                var out = ""
                while i < n && ((chars[i] >= "0" && chars[i] <= "9") || chars[i] == ".") {
                    out.unicodeScalars.append(chars[i])
                    i += 1
                }
                tokens.append(.number(out))
                continue
            }
            if (c >= "a" && c <= "z") || (c >= "A" && c <= "Z") || c == "_" {
                var out = ""
                while i < n && ((chars[i] >= "a" && chars[i] <= "z")
                                || (chars[i] >= "A" && chars[i] <= "Z")
                                || (chars[i] >= "0" && chars[i] <= "9")
                                || chars[i] == "_") {
                    out.unicodeScalars.append(chars[i])
                    i += 1
                }
                tokens.append(.word(out))
                continue
            }
            tokens.append(.other)
            i += 1
        }
        return tokens
    }

    static func statement(_ args: [String: Any]) -> Statement? {
        guard let sql = args["sql"] as? String, !sql.isEmpty else { return nil }
        let values = (args["args"] as? [Any] ?? []).map(databaseValue)
        return Statement(sql: sql, values: values, arguments: StatementArguments(values))
    }

    static func databaseValue(_ value: Any) -> DatabaseValue {
        switch value {
        case is NSNull: return .null
        case let b as Bool: return (b ? 1 : 0).databaseValue
        case let n as NSNumber:
            // A whole number crosses as an integer: a REAL column stores it as a real all the same (its affinity
            // converts), and an INTEGER column must not receive 3.0.
            let d = n.doubleValue
            if d.rounded() == d, abs(d) < 9_007_199_254_740_992 { return n.int64Value.databaseValue }
            return d.databaseValue
        case let s as String: return s.databaseValue
        case let d as [String: Any]:
            if let b64 = d["b64"] as? String, let data = Data(base64Encoded: b64) { return data.databaseValue }
            return .null
        default: return .null
        }
    }

    static func json(_ value: DatabaseValue) -> Any {
        switch value.storage {
        case .null: return NSNull()
        case .int64(let i): return i
        case .double(let d): return d.isFinite ? d : NSNull()
        case .string(let s): return s
        case .blob(let data): return ["b64": data.base64EncodedString()]
        }
    }

    private static func encode(_ object: [String: Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: object),
              let text = String(data: data, encoding: .utf8) else { return #"{"error":"encode"}"# }
        return text
    }
}
