import Foundation
import GRDB

/// Persistent key-value storage for core analysis host bookkeeping (measured HRmax, stager signature,
/// energy history version, and analysis watermarks) inside `noop-core.sqlite`.
///
/// Created lazily on first write so existing migration counts and read-only store opens remain untouched.
extension WhoopStore {
    private static let coreHostStateTableSQL = """
        CREATE TABLE IF NOT EXISTS coreHostState (
            key TEXT PRIMARY KEY NOT NULL,
            value TEXT NOT NULL
        )
        """

    static func makeHostState(_ db: Database) throws { try db.execute(sql: coreHostStateTableSQL) }

    // Existing windows predate the independent marker. Adopt their opaque owners on writable open.
    static func adoptRestModeMarkers(_ db: Database) throws {
        guard try db.tableExists("coreHostState") else { return }
        let prefix = SleepOverrideDevice.restPrefix
        try db.execute(sql: """
            INSERT OR IGNORE INTO hostInputOwnership(key)
            SELECT DISTINCT ? || token FROM (
                SELECT CAST(substr(CAST(key AS BLOB), ?, 64) AS TEXT) AS token FROM coreHostState
                WHERE substr(CAST(key AS BLOB), 1, ?) = ? AND substr(CAST(key AS BLOB), ?, 1) = X'3A'
            ) WHERE length(token) = 64 AND token NOT GLOB '*[^0-9a-f]*'
            """, arguments: [SleepOverrideDevice.markerPrefix, prefix.utf8.count + 1, prefix.utf8.count,
                             Data(prefix.utf8), prefix.utf8.count + 65])
    }

    public nonisolated func coreHostStateAll() -> [String: String] {
        guard (try? checkAdmissible()) != nil else { return [:] }
        return (try? dbWriter.read { db in
            guard try db.tableExists("coreHostState") else { return [:] }
            var out: [String: String] = [:]
            let rows = try Row.fetchAll(db, sql: "SELECT key, value FROM coreHostState")
            for row in rows {
                if let k: String = row["key"], let v: String = row["value"] {
                    out[k] = v
                }
            }
            return out
        }) ?? [:]
    }

    package static func get(db: Database, key: String) throws -> String? {
        guard try db.tableExists("coreHostState") else { return nil }
        return try String.fetchOne(db, sql: "SELECT value FROM coreHostState WHERE key = ?", arguments: [key])
    }

    package static func set(db: Database, key: String, value: String) throws {
        try makeHostState(db)
        try db.execute(sql: """
            INSERT INTO coreHostState (key, value) VALUES (?, ?)
            ON CONFLICT(key) DO UPDATE SET value = excluded.value
            """, arguments: [key, value])
    }

    package static func delete(db: Database, key: String) throws -> Int {
        guard try db.tableExists("coreHostState") else { return 0 }
        try db.execute(sql: "DELETE FROM coreHostState WHERE key = ?", arguments: [key])
        return db.changesCount
    }

    public nonisolated func getThrowing(_ key: String) throws -> String? {
        try checkAdmissible()
        return try dbWriter.read { try Self.get(db: $0, key: key) }
    }

    public nonisolated func setThrowing(_ key: String, value: String) throws {
        try checkAdmissible()
        try dbWriter.write { try Self.set(db: $0, key: key, value: value) }
    }

    public nonisolated func deleteThrowing(_ key: String) throws -> Int {
        try checkAdmissible()
        return try dbWriter.write { try Self.delete(db: $0, key: key) }
    }

    public nonisolated func coreHostStateString(forKey key: String) -> String? {
        try? getThrowing(key)
    }

    public nonisolated func setCoreHostState(_ value: String?, forKey key: String) {
        if let value { try? setThrowing(key, value: value) }
        else { _ = try? deleteThrowing(key) }
    }

    public nonisolated func coreHostStateDouble(forKey key: String) -> Double? {
        coreHostStateString(forKey: key).flatMap(Double.init)
    }

    public nonisolated func setCoreHostStateDouble(_ value: Double?, forKey key: String) {
        setCoreHostState(value.map { String($0) }, forKey: key)
    }
}

/// The privacy boundary shared by action storage and device deletion.
public struct SleepOverrideDevice: Sendable {
    public enum Kind: String, CaseIterable, Sendable { case wakeConfirm, splitMerge, restMode }

    public struct RestWindow: Codable, Sendable {
        public let version: Int
        public var deviceToken: String
        public let startDay: String
        public var endDay: String?
        public var activatedAtEpochMs: Int?
        public var expiresAtEpochMs: Int?
        public init(deviceToken: String, startDay: String, endDay: String?) {
            self.version = 1
            self.deviceToken = deviceToken
            self.startDay = startDay
            self.endDay = endDay
        }
    }

    /// One cancelled reactivation can reveal the previous closed interval. The pair inherits
    /// the row's owner and civil day, and is never part of the public RestWindow payload.
    struct StoredRestWindow: Codable {
        var window: RestWindow
        private let priorClosedMs: [Int]?
        private enum CodingKeys: String, CodingKey { case priorClosedMs }

        init(_ window: RestWindow, replacing previous: StoredRestWindow? = nil) {
            self.window = window
            guard let previous, window.endDay == nil, let activation = window.activatedAtEpochMs,
                  previous.window.startDay == window.startDay, previous.window.deviceToken == window.deviceToken,
                  let prior = previous.window.endDay == nil ? previous.preceding : previous.window,
                  prior.endDay == window.startDay, let start = prior.activatedAtEpochMs,
                  let end = prior.expiresAtEpochMs, end <= activation else {
                priorClosedMs = nil
                return
            }
            priorClosedMs = [start, end]
        }

        var preceding: RestWindow? {
            guard let pair = priorClosedMs else { return nil }
            var prior = RestWindow(deviceToken: window.deviceToken, startDay: window.startDay, endDay: window.startDay)
            prior.activatedAtEpochMs = pair[0]
            prior.expiresAtEpochMs = pair[1]
            return prior
        }

        init(from decoder: Decoder) throws {
            window = try RestWindow(from: decoder)
            let fields = try decoder.container(keyedBy: CodingKeys.self)
            priorClosedMs = try fields.decodeIfPresent([Int].self, forKey: .priorClosedMs)
            if let pair = priorClosedMs {
                guard window.endDay == nil, let activation = window.activatedAtEpochMs,
                      pair.count == 2, pair[0] < pair[1], pair[1] <= activation else { throw PolicyError.corruptRestWindow }
            }
        }

        func encode(to encoder: Encoder) throws {
            try window.encode(to: encoder)
            var fields = encoder.container(keyedBy: CodingKeys.self)
            try fields.encodeIfPresent(priorClosedMs, forKey: .priorClosedMs)
        }

        func encoded() throws -> String {
            let data = try JSONEncoder().encode(self)
            guard data.count <= 512 else { throw PolicyError.corruptRestWindow }
            return String(decoding: data, as: UTF8.self)
        }
    }

    public struct StoredWake: Codable, Equatable, Sendable {
        public let version: Int
        public fileprivate(set) var deviceToken: String
        public let nightDate: String
        public let startTs, confirmedEndEpochMs, confirmedAtEpochMs: Int

        public init(deviceToken: String, nightDate: String, startTs: Int, confirmedEndEpochMs: Int, confirmedAtEpochMs: Int) {
            version = 1
            self.deviceToken = deviceToken
            self.nightDate = nightDate
            self.startTs = startTs
            self.confirmedEndEpochMs = confirmedEndEpochMs
            self.confirmedAtEpochMs = confirmedAtEpochMs
        }
    }

    public struct StoredSplit: Codable, Equatable, Sendable {
        public let version: Int
        public fileprivate(set) var deviceToken: String
        public let nightDate: String
        public let starts: [Int]
        public let createdAtEpochMs: Int

        public init(deviceToken: String, nightDate: String, starts: [Int], createdAtEpochMs: Int) {
            version = 1
            self.deviceToken = deviceToken
            self.nightDate = nightDate
            self.starts = starts
            self.createdAtEpochMs = createdAtEpochMs
        }
    }

    public enum PolicyError: Error, Equatable, Sendable { case corruptRestWindow, corruptSleepOverride }

    package func restWindows(in db: Database) throws -> [RestWindow] {
        try storedRestWindows(in: db).map(\.window)
    }

    func storedRestWindows(in db: Database) throws -> [StoredRestWindow] {
        let rows = try rows(in: db, kind: .restMode)
        if rows.isEmpty, try Bool.fetchOne(db, sql: "SELECT EXISTS(SELECT 1 FROM hostInputOwnership WHERE key = ?)",
                                           arguments: [restModeMarker]) == true {
            throw PolicyError.corruptRestWindow
        }
        return try rows.map(restWindow(from:))
    }

    package func refreshRestModeMarker(in db: Database) throws {
        let prefix = Data(prefix(.restMode).utf8)
        if try db.tableExists("coreHostState"), try Bool.fetchOne(db, sql: """
            SELECT EXISTS(SELECT 1 FROM coreHostState WHERE substr(CAST(key AS BLOB), 1, ?) = ?)
            """, arguments: [prefix.count, prefix]) == true {
            try db.execute(sql: "INSERT OR IGNORE INTO hostInputOwnership(key) VALUES (?)", arguments: [restModeMarker])
        } else {
            try db.execute(sql: "DELETE FROM hostInputOwnership WHERE key = ?", arguments: [restModeMarker])
        }
    }

    func rows(in db: Database, kind: Kind) throws -> [Row] {
        guard try db.tableExists("coreHostState") else { return [] }
        let prefix = Data(prefix(kind).utf8)
        return try Row.fetchAll(db, sql: """
            SELECT rowid, typeof(key) AS keyType, typeof(value) AS valType,
                   CAST(key AS BLOB) AS keyBlob, CAST(value AS BLOB) AS valBlob
            FROM coreHostState WHERE substr(CAST(key AS BLOB), 1, ?) = ?
            """, arguments: [prefix.count, prefix])
    }

    private func requireTextStorage(_ row: Row) throws {
        guard (row["keyType"] as String) == "text", (row["valType"] as String) == "text"
        else { throw PolicyError.corruptRestWindow }
    }

    private func restWindow(from row: Row) throws -> StoredRestWindow {
        try requireTextStorage(row)
        let stored = try decodeStoredRestWindow(row["valBlob"])
        guard (row["keyBlob"] as Data) == Data((prefix(.restMode) + stored.window.startDay).utf8)
        else { throw PolicyError.corruptRestWindow }
        return stored
    }

    private static func validCivilDay(_ day: String) -> Bool {
        let parts = day.split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 3, parts[0].count == 4, parts[1].count == 2, parts[2].count == 2,
              day.utf8.allSatisfy({ $0 == 45 || (48...57).contains($0) }),
              let year = Int(parts[0]), year > 0, let month = Int(parts[1]), let date = Int(parts[2]),
              (1...12).contains(month) else { return false }
        let leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
        let days = [31, leap ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31]
        return (1...days[month - 1]).contains(date)
    }

    public func decodeRestWindow(_ data: Data) throws -> RestWindow {
        let stored = try decodeStoredRestWindow(data)
        guard stored.preceding == nil else { throw PolicyError.corruptRestWindow }
        return stored.window
    }

    func decodeStoredRestWindow(_ data: Data) throws -> StoredRestWindow {
        guard data.count <= 512 else { throw PolicyError.corruptRestWindow }
        do {
            let stored = try StoredOverrideJSON.decode(StoredRestWindow.self, data: data, kind: .restMode)
            let w = stored.window
            guard w.deviceToken == token,
                  Self.validCivilDay(w.startDay),
                  w.endDay.map({ Self.validCivilDay($0) && $0 >= w.startDay }) ?? true,
                  w.expiresAtEpochMs.map({ expiry in
                      w.activatedAtEpochMs.map { expiry > $0 } == true
                  }) ?? true,
                  w.activatedAtEpochMs == nil || (w.endDay == nil) == (w.expiresAtEpochMs == nil)
            else { throw PolicyError.corruptRestWindow }
            return stored
        } catch { throw PolicyError.corruptRestWindow }
    }

    public func decodeWake(_ data: Data, nightDate: String) throws -> StoredWake? {
        let wake = try StoredOverrideJSON.decode(StoredWake.self, data: data, kind: .wakeConfirm)
        return wake.deviceToken == token && wake.nightDate == nightDate ? wake : nil
    }

    public func decodeSplit(_ data: Data, nightDate: String) throws -> StoredSplit? {
        let split = try StoredOverrideJSON.decode(StoredSplit.self, data: data, kind: .splitMerge)
        guard split.deviceToken == token, split.nightDate == nightDate,
              (2...64).contains(split.starts.count), Set(split.starts).count == split.starts.count else { return nil }
        return split
    }

    enum SourceSleepDecision: Equatable, Sendable {
        case discard
        case wake(day: String, record: StoredWake)
        case split(day: String, record: StoredSplit)
    }

    func reboundRestWindow(_ row: Row, to destination: SleepOverrideDevice?) throws -> (key: String, value: String)? {
        var stored = try restWindow(from: row)
        guard let destination else { return nil }
        stored.window.deviceToken = destination.token
        return (destination.prefix(.restMode) + stored.window.startDay, try stored.encoded())
    }

    func decodeSourceSleepDecision(_ row: Row, kind: Kind) throws -> SourceSleepDecision {
        precondition(kind == .wakeConfirm || kind == .splitMerge)
        try requireTextStorage(row)
        let prefixBytes = Data(prefix(kind).utf8)
        guard let day = String(data: (row["keyBlob"] as Data).dropFirst(prefixBytes.count), encoding: .utf8),
              day.utf8.count == 10,
              day.utf8.enumerated().allSatisfy({ offset, byte in
                  offset == 4 || offset == 7 ? byte == 45 : (48...57).contains(byte)
              }) else {
            return .discard
        }
        let data: Data = row["valBlob"]
        if kind == .wakeConfirm {
            guard let wake = try decodeWake(data, nightDate: day), Self.validCivilDay(day) else { return .discard }
            return .wake(day: day, record: wake)
        } else {
            guard let split = try decodeSplit(data, nightDate: day), Self.validCivilDay(day) else { return .discard }
            return .split(day: day, record: split)
        }
    }

    func existingWake(in db: Database, nightDate: String) throws -> StoredWake? {
        guard try db.tableExists("coreHostState") else { return nil }
        let keyBlob = Data((prefix(.wakeConfirm) + nightDate).utf8)
        guard let row = try Row.fetchOne(
            db,
            sql: """
                SELECT typeof(key) AS keyType, typeof(value) AS valType, CAST(value AS BLOB) AS valBlob
                FROM coreHostState WHERE CAST(key AS BLOB) = ?
                """,
            arguments: [keyBlob]
        ) else {
            return nil
        }
        try requireTextStorage(row)
        guard let wake = try decodeWake(row["valBlob"], nightDate: nightDate) else {
            throw PolicyError.corruptSleepOverride
        }
        return wake
    }

    func existingSplit(in db: Database, nightDate: String) throws -> StoredSplit? {
        guard try db.tableExists("coreHostState") else { return nil }
        let keyBlob = Data((prefix(.splitMerge) + nightDate).utf8)
        guard let row = try Row.fetchOne(
            db,
            sql: """
                SELECT typeof(key) AS keyType, typeof(value) AS valType, CAST(value AS BLOB) AS valBlob
                FROM coreHostState WHERE CAST(key AS BLOB) = ?
                """,
            arguments: [keyBlob]
        ) else {
            return nil
        }
        try requireTextStorage(row)
        guard let split = try decodeSplit(row["valBlob"], nightDate: nightDate) else {
            throw PolicyError.corruptSleepOverride
        }
        return split
    }

    func rebindWake(_ wake: StoredWake, to destination: SleepOverrideDevice) throws -> (key: String, value: String) {
        var copy = wake
        copy.deviceToken = destination.token
        let encoded = try JSONEncoder().encode(copy)
        return (destination.prefix(.wakeConfirm) + wake.nightDate, String(decoding: encoded, as: UTF8.self))
    }

    func rebindSplit(_ split: StoredSplit, to destination: SleepOverrideDevice) throws -> (key: String, value: String) {
        var copy = split
        copy.deviceToken = destination.token
        let encoded = try JSONEncoder().encode(copy)
        return (destination.prefix(.splitMerge) + split.nightDate, String(decoding: encoded, as: UTF8.self))
    }

    public let token: String

    public static func isValid(_ id: String) -> Bool {
        (1...256).contains(id.utf8.count)
            && !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && !id.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) }
    }

    public init?(_ id: String) {
        guard Self.isValid(id) else { return nil }
        token = Self.sha256Hex(id)
    }

    public var restModeMarker: String { Self.markerPrefix + token }
    static let markerPrefix = "goose.restMode.initialized.v1:"
    static let restPrefix = "goose.restMode.v1:"

    public func prefix(_ kind: Kind) -> String {
        kind == .restMode ? "\(Self.restPrefix)\(token):" : "goose.sleep.\(kind.rawValue).v1:\(token):"
    }

    // FIPS 180-4, from ChargeModelHash. WhoopStore sits below StrandAnalytics.

    private static let k: [UInt32] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    ]

    private static func sha256Hex(_ text: String) -> String {
        var bytes = Array(text.utf8)
        let bitLen = UInt64(bytes.count) &* 8
        bytes.append(0x80)
        while bytes.count % 64 != 56 {
            bytes.append(0x00)
        }
        for shift in stride(from: 56, through: 0, by: -8) {
            bytes.append(UInt8((bitLen >> shift) & 0xff))
        }

        var h0: UInt32 = 0x6a09e667
        var h1: UInt32 = 0xbb67ae85
        var h2: UInt32 = 0x3c6ef372
        var h3: UInt32 = 0xa54ff53a
        var h4: UInt32 = 0x510e527f
        var h5: UInt32 = 0x9b05688c
        var h6: UInt32 = 0x1f83d9ab
        var h7: UInt32 = 0x5be0cd19

        @inline(__always) func rotr(_ x: UInt32, _ n: UInt32) -> UInt32 {
            (x >> n) | (x << (32 - n))
        }

        var w = [UInt32](repeating: 0, count: 64)
        for chunkStart in stride(from: 0, to: bytes.count, by: 64) {
            for i in 0..<16 {
                let j = chunkStart + i * 4
                w[i] = (UInt32(bytes[j]) << 24) | (UInt32(bytes[j + 1]) << 16)
                    | (UInt32(bytes[j + 2]) << 8) | UInt32(bytes[j + 3])
            }
            for i in 16..<64 {
                let s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3)
                let s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10)
                w[i] = w[i - 16] &+ s0 &+ w[i - 7] &+ s1
            }

            var a = h0, b = h1, c = h2, d = h3, e = h4, f = h5, g = h6, h = h7
            for i in 0..<64 {
                let s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)
                let ch = (e & f) ^ ((~e) & g)
                let temp1 = h &+ s1 &+ ch &+ k[i] &+ w[i]
                let s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)
                let maj = (a & b) ^ (a & c) ^ (b & c)
                let temp2 = s0 &+ maj

                h = g
                g = f
                f = e
                e = d &+ temp1
                d = c
                c = b
                b = a
                a = temp1 &+ temp2
            }

            h0 = h0 &+ a
            h1 = h1 &+ b
            h2 = h2 &+ c
            h3 = h3 &+ d
            h4 = h4 &+ e
            h5 = h5 &+ f
            h6 = h6 &+ g
            h7 = h7 &+ h
        }

        let digest = [h0, h1, h2, h3, h4, h5, h6, h7]
        let hexChars: [Character] = Array("0123456789abcdef")
        var out = String()
        out.reserveCapacity(64)
        for word in digest {
            for shift in stride(from: 28, through: 0, by: -4) {
                out.append(hexChars[Int((word >> shift) & 0xf)])
            }
        }
        return out
    }
}

// Validate the bounded object before Codable folds duplicate names or accepts trailing commas.
private struct StoredOverrideJSON {
    private let bytes: [UInt8]
    private var index = 0
    private let kind: SleepOverrideDevice.Kind
    private let invalid: SleepOverrideDevice.PolicyError

    static func decode<T: Decodable>(_ type: T.Type, data: Data, kind: SleepOverrideDevice.Kind) throws -> T {
        let invalid: SleepOverrideDevice.PolicyError = kind == .restMode ? .corruptRestWindow : .corruptSleepOverride
        guard let raw = String(data: data, encoding: .utf8) else { throw invalid }
        var object = Self(bytes: Array(raw.utf8), kind: kind, invalid: invalid)
        do {
            try object.validate()
            return try JSONDecoder().decode(type, from: data)
        } catch { throw invalid }
    }

    private var next: UInt8? { index < bytes.count ? bytes[index] : nil }

    private mutating func take(_ ascii: Unicode.Scalar) -> Bool {
        guard next == UInt8(ascii: ascii) else { return false }
        index += 1
        return true
    }

    private mutating func whitespace() {
        while let b = next, b == 32 || b == 9 || b == 10 || b == 13 { index += 1 }
    }

    private mutating func hexCodeUnit() throws -> UInt16 {
        var unit: UInt16 = 0
        for _ in 0..<4 {
            guard let b = next else { throw invalid }
            let digit: UInt8
            switch b {
            case 48...57: digit = b - 48
            case 65...70: digit = b - 65 + 10
            case 97...102: digit = b - 97 + 10
            default: throw invalid
            }
            unit = (unit << 4) | UInt16(digit)
            index += 1
        }
        return unit
    }

    private mutating func string() throws -> Range<Int> {
        let start = index
        guard take("\"") else { throw invalid }
        while let b = next {
            index += 1
            if b == 0x22 { return start..<index }
            guard b >= 0x20 else { throw invalid }
            if b == 0x5c {
                guard let escape = next else { throw invalid }
                index += 1
                switch escape {
                case 0x22, 0x5c, 0x2f, 0x62, 0x66, 0x6e, 0x72, 0x74: break
                case 0x75:
                    let unit = try hexCodeUnit()
                    if (0xD800...0xDBFF).contains(unit) {
                        guard take("\\"), take("u"), (0xDC00...0xDFFF).contains(try hexCodeUnit()) else { throw invalid }
                    } else if (0xDC00...0xDFFF).contains(unit) {
                        throw invalid
                    }
                default: throw invalid
                }
            }
        }
        throw invalid
    }

    private mutating func digits() throws {
        let start = index
        while let b = next, (48...57).contains(b) { index += 1 }
        guard index > start else { throw invalid }
    }

    private mutating func number() throws {
        _ = take("-")
        if !take("0") { try digits() }
        if take(".") { try digits() }
        if take("E") || take("e") {
            if !take("+") { _ = take("-") }
            try digits()
        }
    }

    private mutating func value(depth: Int) throws {
        guard depth <= 128, let b = next else { throw invalid }
        switch b {
        case UInt8(ascii: "{"): try object(depth: depth)
        case UInt8(ascii: "["): try array(depth: depth)
        case UInt8(ascii: "\""): _ = try string()
        case 45, 48...57: try number()
        case 116, 102, 110:
            let word = b == 116 ? "true" : (b == 102 ? "false" : "null")
            guard bytes[index...].starts(with: word.utf8) else { throw invalid }
            index += word.utf8.count
        default: throw invalid
        }
    }

    private mutating func array(depth: Int, integerBounds: ClosedRange<Int64>? = nil) throws {
        guard take("[") else { throw invalid }
        whitespace()
        if take("]") { return }
        repeat {
            whitespace()
            if let integerBounds { try integer(in: integerBounds) }
            else { try value(depth: depth + 1) }
            whitespace()
        } while take(",")
        guard take("]") else { throw invalid }
    }

    // Consume exactly one unsigned decimal integer. The enclosing object/array requires a separator
    // or closing delimiter next, so a decimal point or exponent cannot be rounded by Codable.
    private mutating func integer(in bounds: ClosedRange<Int64>) throws {
        let start = index
        if !take("0") { try digits() }
        guard let n = Int64(String(decoding: bytes[start..<index], as: UTF8.self)), bounds.contains(n) else { throw invalid }
    }

    private mutating func field(_ key: Data) throws {
        switch (kind, String(decoding: key, as: UTF8.self)) {
        case (_, "version"): try integer(in: 1...1)
        case (.wakeConfirm, "startTs"): try integer(in: 0...253402300799)
        case (.splitMerge, "starts"): try array(depth: 1, integerBounds: 0...253402300799)
        case (.restMode, "priorClosedMs"): try array(depth: 1, integerBounds: 1...253402300799999)
        case (.wakeConfirm, "confirmedEndEpochMs"), (.wakeConfirm, "confirmedAtEpochMs"),
             (.splitMerge, "createdAtEpochMs"), (.restMode, "activatedAtEpochMs"),
             (.restMode, "expiresAtEpochMs"), (.restMode, "endEpochMs"):
            try integer(in: 1...253402300799999)
        default: try value(depth: 1)
        }
    }

    private mutating func object(depth: Int) throws {
        guard take("{") else { throw invalid }
        whitespace()
        if take("}") { return }
        var names = Set<Data>()
        repeat {
            whitespace()
            let literal = try string()
            let keyBytes = bytes[literal].dropFirst().dropLast()
            let key: Data
            if keyBytes.contains(0x5c) {
                let decoded = try JSONDecoder().decode(String.self, from: Data(bytes[literal]))
                key = Data(decoded.utf8)
            } else {
                key = Data(keyBytes)
            }
            guard names.insert(key).inserted else { throw invalid }
            whitespace()
            guard take(":") else { throw invalid }
            whitespace()
            if depth == 0 { try field(key) }
            else { try value(depth: depth + 1) }
            whitespace()
        } while take(",")
        guard take("}") else { throw invalid }
    }

    mutating func validate() throws {
        whitespace()
        try object(depth: 0)
        whitespace()
        guard next == nil else { throw invalid }
    }
}
