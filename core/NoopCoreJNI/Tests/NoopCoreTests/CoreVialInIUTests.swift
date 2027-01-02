import Foundation
import GooseBiohack
@testable import NoopCore
import XCTest

/// A vial in IU as Android mixes and reads it (K035).
final class CoreVialInIUTests: XCTestCase {
    func testAVialInIUHasAStrengthWithItsUnitAndNoMilligrams() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_vial_iu")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let now: Int64 = 1_797_705_000
        let seed = try SqliteBiohackStore(path: dbPath, zone: .utc, clock: { now }, observesSuspensionNotifications: false)
        try await seed.upsertCustomCompound(PkCompoundSpec(
            id: "hcg", name: "HCG", category: .custom, defaultRoute: .subcutaneous, defaultFormulation: .immediateRelease, unitFamily: .activity,
            defaultDose: DoseQuantity(250, .iu), model: .bateman1Comp(.init(halfLifeHours: 36, timeToPeakHours: 6, bioavailability: 0.8)),
            provenance: PkProvenance(sourceTier: .userCustom, citation: "Personal note"), qualitativeNotes: ""))
        try seed.closeAllConnections()

        func mix(_ amount: [String: Any]) async throws -> [String: Any] {
            try await CoreV3TestSupport.call("biohack.reconstituteVial", amount.merging([
                "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "compoundId": "hcg", "label": "HCG", "diluentMl": 2.0,
                "targetDoseAmount": 250.0, "targetDoseUnit": "IU", "shelfLifeDays": 28, "route": "SUBCUTANEOUS",
                "reconstitutedAtEpochSec": now - 3_600, "nowEpochSec": now,
            ]) { given, _ in given })
        }
        // An amount without its unit is no amount, and mg is not the unit of this compound.
        let bare = try await mix(["vialAmount": 5_000.0])
        XCTAssertNotNil(bare["error"])
        let inMg = try await mix(["vialMg": 5.0])
        XCTAssertNotNil(inMg["error"])

        let mixed = try await mix(["vialAmount": 5_000.0, "vialUnit": "IU"])
        XCTAssertNil(mixed["error"])
        XCTAssertNil(mixed["concentrationMgPerMl"])
        XCTAssertNil(mixed["remainingAmountMg"])
        XCTAssertEqual(mixed["u100SyringeUnits"] as? Double, 10)
        let strength = try XCTUnwrap(mixed["strength"] as? [String: Any])
        XCTAssertEqual(strength["perMl"] as? Double, 2_500)
        XCTAssertEqual(strength["unit"] as? String, "IU")

        let bench = try await CoreV3TestSupport.call("biohack.vialLots", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "compoundId": "hcg", "nowEpochSec": now,
        ])
        let supplies = try XCTUnwrap(bench["supplies"] as? [[String: Any]])
        XCTAssertEqual(supplies.count, 1)
        let supply = try XCTUnwrap(supplies.first)
        XCTAssertEqual((supply["strength"] as? [String: Any])?["unit"] as? String, "IU")
        let draw = try XCTUnwrap(supply["draw"] as? [String: Any])
        XCTAssertNil(draw["concentrationMgPerMl"])
        XCTAssertEqual((draw["strength"] as? [String: Any])?["perMl"] as? Double, 2_500)
        XCTAssertEqual(draw["units"] as? Double, 10)
        await CoreV3TestSupport.release(dbPath: dbPath)
    }

    /// Android reads the preview of a dose with its strict reader, which refuses a key it does not know. One more key on a draw
    /// from a vial in mg would stop every dose from a vial.
    func testADrawFromAVialInMilligramsHasTheKeysAndroidKnows() throws {
        let vial = try InventoryLot(id: "vial", compoundId: "bpc_157", label: "Vial A", mode: .vialReconstitution, initialAmount: 10,
                                    unitLabel: "mg", vialMg: 10, diluentMl: 2)
        let draw = try XCTUnwrap(PendingSyringeDraw(DoseQuantity(0.25, .mg), from: vial))
        let sent = try JSONSerialization.jsonObject(with: JSONEncoder().encode(SyringeDrawContract(draw))) as? [String: Any]
        XCTAssertEqual(sent.map { Set($0.keys) }, ["units", "milliliters", "concentrationMgPerMl", "lotId", "lotLabel"])
        XCTAssertEqual(sent?["concentrationMgPerMl"] as? Double, 5)
    }
}
