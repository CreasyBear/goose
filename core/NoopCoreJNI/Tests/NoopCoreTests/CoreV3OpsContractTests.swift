import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
import XCTest

final class CoreV3OpsContractTests: XCTestCase {
    private func json(_ obj: [String: Any]) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: obj), as: UTF8.self)
    }

    private func parse(_ text: String) throws -> [String: Any] {
        try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
    }

    func testPureReadClassificationExcludesAllWritesAndRestoreOps() {
        let expectedPureReads: Set<String> = [
            "goose.hardwareConsole",
            "goose.phaseLockNightCurves",
            "goose.spacetime36h",
            "goose.rrWindow",
            "biohack.channelCurveForBiologicalDay",
            "biohack.doseDetailPaged",
            "biohack.programHorizonDraftPreview",
            "biohack.programOverview",
            "biohack.siteRotation",
            "biohack.slotsFilledBy",
            "biohack.vialDraft",
            "goose.newCompoundAssumes",
            "biohack.hasPendingRecovery",
            "biohack.twinRead",
            "biohack.listAllDoses",
            "biohack.doseExportPayloads",
            "biohack.vaultExport",
            "biohack.vialBench",
            "biohack.bloodworkVault",
            "biohack.journalRevision",
            "biohack.catalogRead",
            "biohack.doseRead",
            "biohack.doseRead.window",
            "biohack.recoveryRead",
            "biohack.foodDoseSync.read",
            "biohack.noteRead",
            "biohack.scheduleRead",
            "biohack.programRead",
            "biohack.behaviourRead",
            "biohack.supplyRead",
            "biohack.trialRead",
            "biohack.metabolicRead",
            "biohack.archiveRead",
            "biohack.biomarkerRead",
        ]
        XCTAssertTrue(expectedPureReads.isSubset(of: CoreCall.pureReadOps))

        let writeAndRestoreOps: Set<String> = [
            "biohack.deleteDosesByIds",
            "biohack.mealDoses",
            "biohack.confirmScheduledStack",
            "biohack.takeDue",
            "biohack.snooze",
            "biohack.takeOverSnoozes",
            "biohack.commitDoseStack",
            "biohack.addCompound",
            "biohack.undoStackBatch",
            "biohack.reconstituteVial",
            "biohack.saveVial",
            "biohack.saveStackRecipe",
            "biohack.deleteStackRecipe",
            "biohack.replaceCustomBehaviours",
            "biohack.backupSnapshot",
            "biohack.vaultImport",
            "biohack.maintenance",
            "biohack.clearStore",
            "biohack.twinWrite",
            "biohack.catalogWrite",
            "biohack.doseWrite",
            "biohack.doseWrite.stack",
            "biohack.doseUndo",
            "biohack.doseUndo.restore",
            "biohack.recoveryWrite",
            "biohack.foodDoseSync",
            "biohack.noteWrite",
            "biohack.scheduleWrite",
            "biohack.programWrite",
            "biohack.supplyWrite",
            "biohack.trialWrite",
            "biohack.metabolicWrite",
            "biohack.archiveWrite",
            "biohack.biomarkerWrite",
        ]
        XCTAssertTrue(writeAndRestoreOps.isDisjoint(with: CoreCall.pureReadOps))
    }

    func testSaveProgramBundleForceLinksScheduleProgramId() async throws {
        let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { 1_797_791_400 })
        let program = try ProgramRecord(id: "prog_test", title: "Test Titration", kind: .titration, startDayIso: "2026-09-22")
        let orphanSchedule = try DoseSchedule(
            id: "sched_orphan", compoundId: "tirzepatide_sc", startEpochSec: 1_790_035_200,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(2.5, .mg), intervalHours: 168, durationDays: 28)],
            programId: nil)
        let res = try await store.saveProgramBundle(program, stackRecipe: nil, schedules: [orphanSchedule], trial: nil)
        XCTAssertEqual(res.schedules.first?.programId, "prog_test")
        let persisted = try await store.listSchedules()
        XCTAssertEqual(persisted.first?.programId, "prog_test")
    }

    func testConfirmScheduledStackReturnsInsertedOnlyAndEnforcesMsUndoWindow() async throws {
        let commitMs: Int64 = 1_797_791_400_000
        let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { commitMs / 1_000 })
        let d1 = try DoseEvent("d1", "caffeine", "Caffeine", 100, commitMs / 1_000, 5.5, doseAmount: 100, doseUnit: .mg,
                               scheduleId: "s1", sourceKind: .schedule, externalRefId: "sched:s1:2026-12-20")
        let d2 = try DoseEvent("d2", "l_theanine", "L-Theanine", 200, commitMs / 1_000, 1.1, doseAmount: 200, doseUnit: .mg,
                               scheduleId: "s2", sourceKind: .schedule, externalRefId: "sched:s2:2026-12-20")
        // Pre-insert d1 so batch confirm inserts ONLY d2!
        try await store.logDose(d1)
        let receipt = try await store.confirmScheduledStackWithReceipts(
            [
                ScheduledDoseConfirmation(scheduleId: "s1", slotKey: "sched:s1:2026-12-20", doseEvent: d1),
                ScheduledDoseConfirmation(scheduleId: "s2", slotKey: "sched:s2:2026-12-20", doseEvent: d2),
            ],
            commitUtcMs: commitMs, stackCaptureId: "sc1", requestId: "req1", payloadHash: "hash1", expectedGeneration: 42)
        XCTAssertEqual(receipt.insertedDoseIds, ["d2"])
        XCTAssertEqual(receipt.undoDeadlineUtcMs, commitMs + 900_000)

        // Idempotent replay with same requestId + payloadHash
        let replay = try await store.confirmScheduledStackWithReceipts([], commitUtcMs: commitMs, stackCaptureId: "sc1",
                                                                     requestId: "req1", payloadHash: "hash1", expectedGeneration: 42)
        XCTAssertEqual(replay.status, "REPLAYED")
        XCTAssertEqual(replay.insertedDoseIds, ["d2"])

        // Stale generation refused
        let stale = try await store.deleteStackForUndoMs(stackCaptureId: "sc1", operationId: "u1", nowUtcMs: commitMs + 1_000, expectedGeneration: 99)
        XCTAssertEqual(stale.status, .staleGeneration)

        // Missing receipt refused honestly
        let missing = try await store.deleteStackForUndoMs(stackCaptureId: "nope", operationId: "u2", nowUtcMs: commitMs + 1_000, expectedGeneration: nil)
        XCTAssertEqual(missing.status, .corruptOrMissingReceipt)

        // Valid inside 900_000 ms (never deletes pre-existing d1!)
        let undone = try await store.deleteStackForUndoMs(stackCaptureId: "sc1", operationId: "u3", nowUtcMs: commitMs + 899_999, expectedGeneration: 42)
        XCTAssertEqual(undone.status, .undone)
        XCTAssertEqual(undone.removedDoseIds, ["d2"])
        let d1After = try await store.getDoseById("d1")
        let d2After = try await store.getDoseById("d2")
        XCTAssertNotNil(d1After)
        XCTAssertNil(d2After)

        // Second undo returns alreadyUndone
        let again = try await store.deleteStackForUndoMs(stackCaptureId: "sc1", operationId: "u4", nowUtcMs: commitMs + 899_999, expectedGeneration: 42)
        XCTAssertEqual(again.status, .alreadyUndone)
    }

    func testDeleteDosesAtomicallyByIdsIsAllOrNothing() async throws {
        let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { 1_797_791_400 })
        let d1 = try DoseEvent("d1", "caffeine", "Caffeine", 100, 1_797_791_400, 5.5, doseAmount: 100, doseUnit: .mg)
        try await store.logDose(d1)
        do {
            _ = try await store.deleteDosesAtomicallyByIds(["d1", "missing_id"], operationId: "op1", journalOnly: false)
            XCTFail("Expected throw when one requested dose ID is missing")
        } catch {
            let survivingD1 = try await store.getDoseById("d1")
            XCTAssertNotNil(survivingD1, "d1 must survive failed atomic batch delete")
        }
    }

    func testExplicitSixSitePoolRecommendsLeftQuad() throws {
        let now: Int64 = 1_797_791_400
        func scDose(_ id: String, _ site: InjectionSite, daysAgo: Int64) throws -> DoseEvent {
            try DoseEvent(id, "bpc_157", "BPC-157", 0.25, now - daysAgo * 86_400, 4.0,
                          doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous, injectionSite: site)
        }
        let history = try [
            scDose("1", .abdomenUL, daysAgo: 4),
            scDose("2", .abdomenUR, daysAgo: 3),
            scDose("3", .abdomenLR, daysAgo: 2),
            scDose("4", .abdomenLL, daysAgo: 0),
            scDose("5", .leftQuad, daysAgo: 10),
            scDose("6", .rightQuad, daysAgo: 9),
        ]
        let pool: [InjectionSite] = [.abdomenUL, .abdomenUR, .abdomenLL, .abdomenLR, .leftQuad, .rightQuad]
        let status = InjectionSiteRotationAdvisor.rotationStatus(
            route: .subcutaneous, allowedSites: pool, history: history, nowEpochSec: now, zone: .utc)
        XCTAssertEqual(status.recommendedSite, .leftQuad)
        XCTAssertEqual(status.lastUsedSite, .abdomenLL)
        XCTAssertEqual(status.isCooldownSatisfied, true)
        XCTAssertEqual(status.daysSinceBySite["LEFT_QUAD"], 10)
    }

    func testProgramHorizonDraftPreviewExactDstSampleCounts() throws {
        let spec = PkCompoundCatalog.tirzepatideSC
        let schedule = try DoseSchedule(
            id: "s_tirz", compoundId: spec.id, startEpochSec: 1_772_874_000,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(2.5, .mg), intervalHours: 168, durationDays: 90)],
            route: .subcutaneous)
        let ordinary = try XCTUnwrap(try PkHorizonEngine.draftPreview(
            compound: spec, schedule: schedule, fromDayIso: "2026-11-22", toDayIso: "2027-02-13",
            asOfEpochSec: 1_795_305_600, zone: .fixed(offsetSec: 28_800)))
        XCTAssertEqual(ordinary.points.count, 2_017)
    }

    func testPhaseLockNightCurvesEnforcesStoreScopedFenceTokens() throws {
        let args = try json([
            "trigger": "LAST_CAF",
            "nights": [],
            "cursor": 7,
            "limit": 7,
            "storeGeneration": 1,
            "coreStoreRevision": 10,
            "journalRevision": 5,
            "foodRevision": 3,
            "expectedCompositeFence": [
                "storeGeneration": 1,
                "coreStoreRevision": 10,
                "journalRevision": 4,
                "foodRevision": 3,
            ],
        ])
        let out = try parse(try XCTUnwrap(CoreGoose.run("goose.phaseLockNightCurves", args)))
        XCTAssertTrue((out["error"] as? String)?.contains("STALE_SNAPSHOT_TOKEN") == true)
    }

    func testHardwareConsoleAndSpacetime36hLazyOps() throws {
        let hw = try parse(try XCTUnwrap(CoreGoose.run("goose.hardwareConsole", try json([
            "drainSource": "NONE",
            "bondState": "NO_DEVICE",
        ]))))
        XCTAssertEqual(hw["schemaVersion"] as? Int, 4)
        XCTAssertEqual(hw["availabilityStatus"] as? String, "OFFLINE")

        let st = try parse(try XCTUnwrap(CoreGoose.run("goose.spacetime36h", try json([
            "windowStartEpochSec": 1_797_710_400,
            "windowEndEpochSec": 1_797_796_800,
            "rawHr": [["epochSec": 1_797_710_400, "bpm": 58.0]],
        ]))))
        XCTAssertEqual(st["hrStepSec"] as? Int, 60)
        XCTAssertNotNil(st["hrBinned60s"] as? String)
    }

    func testPersistentJournalRevisionSurvivesReopenAndRejectsStalePagedCursor() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let now: Int64 = 1_797_791_400

        let writer1 = try SqliteBiohackStore(path: dbPath, zone: .utc, clock: { now }, observesSuspensionNotifications: false)
        let rev0 = try await writer1.journalRevision()
        let d1 = try DoseEvent("d1", "caffeine", "Caffeine", 100, now - 3_600, 5.5, doseAmount: 100, doseUnit: .mg)
        try await writer1.logDose(d1)
        let rev1 = try await writer1.journalRevision()
        XCTAssertGreaterThan(rev1, rev0)
        try writer1.closeAllConnections()

        // Reopen strictly read-only: revision persists without migrations or sidecars.
        let ro1 = try SqliteBiohackStore(readOnlyPath: dbPath, zone: .utc, clock: { now })
        let roRev1 = try await ro1.journalRevision()
        XCTAssertEqual(roRev1, rev1)
        try ro1.closeAllConnections()

        // Second writer increments revision durably across actor restart.
        let writer2 = try SqliteBiohackStore(path: dbPath, zone: .utc, clock: { now }, observesSuspensionNotifications: false)
        let d2 = try DoseEvent("d2", "caffeine", "Caffeine", 50, now - 1_800, 5.5, doseAmount: 50, doseUnit: .mg)
        try await writer2.logDose(d2)
        let rev2 = try await writer2.journalRevision()
        XCTAssertGreaterThan(rev2, rev1)
        try writer2.closeAllConnections()

        // Stale cursor bound to rev1 fails closed with STALE_SNAPSHOT_TOKEN.
        let staleRaw = await CoreBiohack.run("biohack.listAllDoses", try json([
            "dbPath": dbPath,
            "nowEpochSec": now,
            "cursor": 1,
            "limit": 1,
            "storeGeneration": 1,
            "expectedFenceToken": ["storeGeneration": 1, "journalRevision": rev1],
        ]))
        let stalePage = try parse(try XCTUnwrap(staleRaw))
        XCTAssertTrue((stalePage["error"] as? String)?.contains("STALE_SNAPSHOT_TOKEN") == true)
    }

    func testVialBenchAndBloodworkVaultLazyReadOps() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let now: Int64 = 1_797_791_400

        let seed = try SqliteBiohackStore(path: dbPath, zone: .utc, clock: { now }, observesSuspensionNotifications: false)
        let panel = BiomarkerPanel(
            panelId: "p1", date: "2026-12-20", labName: "Lab",
            readings: [
                BiomarkerReading(markerKey: "apob", displayName: "ApoB", value: 72.0, unit: "mg/dL", date: "2026-12-20"),
                BiomarkerReading(markerKey: "hla_b27", displayName: "HLA-B27", value: .nan, unit: "", date: "2026-12-20",
                                 valueText: "Negative", referenceText: "Negative"),
            ])
        try await seed.saveBiomarkerPanel(panel)
        try seed.closeAllConnections()

        let benchRaw = await CoreBiohack.run("biohack.vialBench", try json([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "nowEpochSec": now,
        ]))
        let bench = try parse(try XCTUnwrap(benchRaw))
        XCTAssertNotNil(bench["lots"])
        XCTAssertNotNil(bench["siteRings"])

        let vaultRaw = await CoreBiohack.run("biohack.bloodworkVault", try json([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "nowEpochSec": now,
        ]))
        let vault = try parse(try XCTUnwrap(vaultRaw))
        XCTAssertNil(vault["error"])
        XCTAssertEqual((vault["draws"] as? [[String: Any]])?.count, 2)
    }

    func testInternalReleaseHookIsExcludedFromPureReadAndAdmittedOps() {
        XCTAssertFalse(CoreCall.pureReadOps.contains(CoreInternalLifecycleHook.releaseStore))
        XCTAssertFalse(CoreV4OpName.admittedOps.contains(CoreInternalLifecycleHook.releaseStore))
    }
}
