import Foundation
import GooseBiohack
@testable import NoopCore
import XCTest

final class CoreV3ReadOpsTests: XCTestCase {
    func testZeroTempCopiesOver20LiveReadsAndArchiveMemberCopiesOnce() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_reads")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let now: Int64 = 1_797_705_000

        // Create and seed via Core ops.
        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
        ])
        let dose = try DoseEvent("d_read_1", "caffeine", "Caffeine", 100, now - 3_600, 5.5, doseAmount: 100, doseUnit: .mg)
        _ = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(dose),
        ])

        // Verify 20 consecutive live read ops perform ZERO temp read-only copies.
        SqliteBiohackStore.resetTempReadOnlyCopyCount()
        NoopBakArchive.resetTempReadOnlyCopyCount()
        for _ in 0..<5 {
            let l = try await CoreV3TestSupport.call("biohack.listAllDoses", [
                "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            ])
            XCTAssertNil(l["error"])
            let p = try await CoreV3TestSupport.call("biohack.doseExportPayloads", [
                "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            ])
            XCTAssertNil(p["error"])
            let vb = try await CoreV3TestSupport.call("biohack.vialBench", [
                "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            ])
            XCTAssertNil(vb["error"])
            let bv = try await CoreV3TestSupport.call("biohack.bloodworkVault", [
                "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            ])
            XCTAssertNil(bv["error"])
        }
        XCTAssertEqual(SqliteBiohackStore.tempReadOnlyCopyCount, 0, "Live WAL reads must perform 0 scratch copies")
        XCTAssertEqual(NoopBakArchive.tempReadOnlyCopyCount, 0, "Live WAL reads must perform 0 archive copies")

        // Release store so the closed WAL file mimics an archive member, then verify NoopBakArchive makes exactly 1 copy
        // and leaves the source file byte-identical.
        await CoreV3TestSupport.release(dbPath: dbPath)
        let beforeBytes = try Data(contentsOf: URL(fileURLWithPath: dbPath))
        NoopBakArchive.resetTempReadOnlyCopyCount()
        try NoopBakArchive.validateJournal(atPath: dbPath)
        XCTAssertEqual(NoopBakArchive.tempReadOnlyCopyCount, 1, "Closed WAL archive member must copy exactly once")
        let afterBytes = try Data(contentsOf: URL(fileURLWithPath: dbPath))
        XCTAssertEqual(beforeBytes, afterBytes, "Archive validation must leave source byte-identical")
    }

    func testAllReadOpsSuccessAndRefusal() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_read_ops")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let now: Int64 = 1_797_705_000
        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
        ])
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        // 1. channelCurveForBiologicalDay
        let curve = try await CoreV3TestSupport.call("biohack.channelCurveForBiologicalDay", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "compoundId": "caffeine", "logicalDayIso": "2026-12-20", "nowEpochSec": now,
        ])
        XCTAssertNil(curve["error"])
        let curveBad = try await CoreV3TestSupport.call("biohack.channelCurveForBiologicalDay", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "compoundId": "caffeine", "logicalDayIso": "not-a-date", "nowEpochSec": now,
        ])
        XCTAssertNotNil(curveBad["error"])

        // 2. doseDetailPaged
        let dd = try await CoreV3TestSupport.call("biohack.doseDetailPaged", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "compoundId": "caffeine", "nowEpochSec": now,
        ])
        XCTAssertNil(dd["error"])
        let ddBad = try await CoreV3TestSupport.call("biohack.doseDetailPaged", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "compoundId": "caffeine", "nowEpochSec": now,
            "cursor": 10,
            "expectedFenceToken": ["storeGeneration": 1, "journalRevision": 999],
        ])
        XCTAssertNotNil(ddBad["error"])

        // 3. programHorizonDraftPreview
        let ph = try await CoreV3TestSupport.call("biohack.programHorizonDraftPreview", [
            "zone": CoreV3TestSupport.utcZone,
            "schedule": [
                "id": "s1", "compoundId": "semaglutide_sc", "startEpochSec": now - 86_400 * 7,
                "active": true, "route": "SUBCUTANEOUS", "formulation": "IMMEDIATE_RELEASE",
                "steps": [[
                    "stepIndex": 0, "amount": 0.5, "unit": "MG",
                    "intervalHours": 168.0, "durationDays": 28,
                ]],
            ],
            "fromDayIso": "2026-12-13", "toDayIso": "2026-12-27", "asOfEpochSec": now,
        ])
        XCTAssertNil(ph["error"])
        let phBad = try await CoreV3TestSupport.call("biohack.programHorizonDraftPreview", ["zone": CoreV3TestSupport.utcZone])
        XCTAssertNotNil(phBad["error"])

        // 4. siteRotation
        let sr = try await CoreV3TestSupport.call("biohack.siteRotation", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "compoundId": "semaglutide_sc", "route": "SUBCUTANEOUS", "nowEpochSec": now,
        ])
        XCTAssertNil(sr["error"])
        XCTAssertTrue(sr["isCooldownSatisfied"] == nil || sr["isCooldownSatisfied"] is NSNull,
                      "No history must return null isCooldownSatisfied")
        let srBad = try await CoreV3TestSupport.call("biohack.siteRotation", ["compoundId": 123])
        XCTAssertNotNil(srBad["error"])

        // 5. listAllDoses & doseExportPayloads refusal on stale cursor
        let badList = try await CoreV3TestSupport.call("biohack.listAllDoses", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "cursor": 1, "expectedFenceToken": ["storeGeneration": 1, "journalRevision": 999],
        ])
        XCTAssertNotNil(badList["error"])
        let badExport = try await CoreV3TestSupport.call("biohack.doseExportPayloads", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "cursor": 1, "expectedFenceToken": ["storeGeneration": 1, "journalRevision": 999],
        ])
        XCTAssertNotNil(badExport["error"])

        // 6. vialBench & bloodworkVault refusal
        let vbBad = try await CoreV3TestSupport.call("biohack.vialBench", ["nowEpochSec": "bad"])
        XCTAssertNotNil(vbBad["error"])
        let bvBad = try await CoreV3TestSupport.call("biohack.bloodworkVault", ["nowEpochSec": "bad"])
        XCTAssertNotNil(bvBad["error"])
    }
}
