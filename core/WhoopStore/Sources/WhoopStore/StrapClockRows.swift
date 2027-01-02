import Foundation
import GRDB
import WhoopProtocol

/// How the answers of a strap's clock (`StrapTimes`) stand in the table for cursors: a row with their number, and one row for each.
package enum StrapClockRows {
    /// More than this are never kept: `StrapTimes` has 32 clocks, and two answers of each.
    package static let most = 64

    package static func count(_ deviceId: String) -> String { "\(WhoopStore.strapClockCursor)s:\(deviceId)" }
    package static func answer(_ deviceId: String, _ place: Int) -> String { "\(WhoopStore.strapClockCursor):\(deviceId):\(place)" }

    package static func value(of one: StrapTimes.Reading) -> Int {
        Int(truncatingIfNeeded: UInt64(one.device) << 32 | UInt64(one.wall))
    }

    package static func reading(_ value: Int) -> StrapTimes.Reading {
        let bits = UInt64(bitPattern: Int64(value))
        return StrapTimes.Reading(device: Int(bits >> 32), wall: Int(bits & 0xFFFF_FFFF))
    }

    /// The strap has another id from now on, and what it said about its clock goes along, in the transaction that moves its rows. A new
    /// strap says its old time before anybody has read its serial, and never again.
    static func move(_ db: Database, from: String, to: String) throws {
        func row(_ name: String) throws -> Int? {
            try Int.fetchOne(db, sql: "SELECT value FROM cursors WHERE name = ?", arguments: [name])
        }
        func readings(_ id: String) throws -> [StrapTimes.Reading] {
            try (0..<min(max(row(count(id)) ?? 0, 0), most)).compactMap { try row(answer(id, $0)).map(reading) }
        }
        func write(_ name: String, _ value: Int) throws {
            try db.execute(sql: "INSERT OR REPLACE INTO cursors (name, value) VALUES (?, ?)", arguments: [name, value])
        }
        guard from != to, try row(count(from)) != nil else { return }
        let all = StrapTimes(try readings(from) + readings(to)).readings
        for (place, one) in all.enumerated() { try write(answer(to, place), value(of: one)) }
        try write(count(to), all.count)
        for name in [count(from)] + (0..<most).map({ answer(from, $0) }) {
            try db.execute(sql: "DELETE FROM cursors WHERE name = ?", arguments: [name])
        }
    }
}
