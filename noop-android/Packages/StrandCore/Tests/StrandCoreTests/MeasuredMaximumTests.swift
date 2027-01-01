import Foundation
import GRDB
import StrandAnalytics
import WhoopStore
import XCTest
@testable import StrandCore

final class MeasuredMaximumTests: XCTestCase {
    /// The formula in its place would draw zones against another maximum than the one the scores beside them use.
    func testAMeasuredMaximumThatCannotBeReadIsNotTakenForOneThatIsNotThere() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("max-hr-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("store.sqlite").path
        let store = try await WhoopStore(path: dbPath)
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])
        XCTAssertNoThrow(try CoreRead.maximumHeartRate(reader: reader), "nothing was measured yet")
        try store.close()
        do {
            let fixture: any DatabaseWriter = try DatabaseQueue(path: dbPath)
            defer { try? fixture.close() }
            try await fixture.write { db in
                try db.execute(sql: "DROP TABLE IF EXISTS coreHostState; CREATE TABLE coreHostState (key TEXT PRIMARY KEY)")
            }
        }
        let damagedStore = try WhoopStore.readOnly(path: dbPath)
        defer { try? damagedStore.close() }
        let damagedReader = StoreReader(store: damagedStore, activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])
        XCTAssertThrowsError(try CoreRead.maximumHeartRate(reader: damagedReader))
    }
}
