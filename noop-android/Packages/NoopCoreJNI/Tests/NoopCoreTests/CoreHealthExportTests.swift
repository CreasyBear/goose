import XCTest
import WhoopStore
@testable import NoopCore

/// RC-H4.1a: verifies `CoreHealthExport` (`hc|` namespace isolation, seconds `versionFloor`,
/// plan/commit/invalidate lifecycle, and `CoreCall` RPC wiring) over `WhoopStore.healthExportVersion`.
final class CoreHealthExportTests: XCTestCase {

    func testPlanCommitInvalidateAndSecondsFloor() async throws {
        let store = try await WhoopStore.inMemory()
        let floorSec = 1_795_000_000

        // 1. Initial plan reserves seconds-scale revision and needsSave = true.
        let p1 = try await CoreHealthExport.plan(
            store: store,
            items: [(id: "noop-hrv-2026-11-28", fingerprint: "fp-a")],
            versionFloor: floorSec
        )
        XCTAssertEqual(p1.count, 1)
        XCTAssertEqual(p1[0].id, "noop-hrv-2026-11-28")
        XCTAssertEqual(p1[0].revision, floorSec)
        XCTAssertTrue(p1[0].needsSave)

        // 2. Uncommitted retry keeps the same revision and still needsSave = true.
        let retry = try await CoreHealthExport.plan(
            store: store,
            items: [(id: "noop-hrv-2026-11-28", fingerprint: "fp-a")],
            versionFloor: floorSec + 60
        )
        XCTAssertEqual(retry[0].revision, floorSec)
        XCTAssertTrue(retry[0].needsSave)

        // 3. Commit marks payload clean; subsequent plan returns needsSave = false.
        try await CoreHealthExport.commit(store: store, versions: [(id: "noop-hrv-2026-11-28", revision: floorSec)])
        let clean = try await CoreHealthExport.plan(
            store: store,
            items: [(id: "noop-hrv-2026-11-28", fingerprint: "fp-a")],
            versionFloor: floorSec + 120
        )
        XCTAssertEqual(clean[0].revision, floorSec)
        XCTAssertFalse(clean[0].needsSave)

        // 4. Changed fingerprint bumps revision strictly above prior and sets needsSave = true.
        let changed = try await CoreHealthExport.plan(
            store: store,
            items: [(id: "noop-hrv-2026-11-28", fingerprint: "fp-b")],
            versionFloor: floorSec
        )
        XCTAssertEqual(changed[0].revision, floorSec + 1)
        XCTAssertTrue(changed[0].needsSave)

        // 5. Commit + invalidate forces re-save on identical fingerprint with higher revision.
        try await CoreHealthExport.commit(store: store, versions: [(id: "noop-hrv-2026-11-28", revision: changed[0].revision)])
        try await CoreHealthExport.invalidate(store: store, ids: ["noop-hrv-2026-11-28"])
        let afterInv = try await CoreHealthExport.plan(
            store: store,
            items: [(id: "noop-hrv-2026-11-28", fingerprint: "fp-b")],
            versionFloor: floorSec
        )
        XCTAssertEqual(afterInv[0].revision, floorSec + 2)
        XCTAssertTrue(afterInv[0].needsSave)
    }

    func testHealthConnectPrefixIsolatesFromAppleHealthKeys() async throws {
        let store = try await WhoopStore.inMemory()
        let key = "noop-sleep-1795000000"

        // Apple HealthKit writes unprefixed key at millisecond scale.
        let hk = try await store.planHealthExports([(id: key, fingerprint: "hk-fp")], versionFloor: 1_795_000_000_000)
        try await store.commitHealthExports(hk)

        // Android HC uses `hc|` prefix in seconds scale — completely isolated.
        let hc = try await CoreHealthExport.plan(
            store: store,
            items: [(id: key, fingerprint: "hc-fp")],
            versionFloor: 1_795_000_000
        )
        XCTAssertEqual(hc[0].id, key)
        XCTAssertEqual(hc[0].revision, 1_795_000_000)
        XCTAssertTrue(hc[0].needsSave)

        // Invalidating Android HC key must NOT disturb the unprefixed Apple key.
        try await CoreHealthExport.invalidate(store: store, ids: [key])
        let hkAfter = try await store.planHealthExports([(id: key, fingerprint: "hk-fp")], versionFloor: 1_795_000_000_000)
        XCTAssertFalse(hkAfter[0].needsSave, "hc| invalidation must not affect unprefixed Apple Health key")
    }
}
