import Foundation
@testable import GooseBiohack
import GRDB
@testable import NoopCore
import XCTest

final class CoreV3VaultAndMigrationTests: XCTestCase {
    func testColdReadOnV5ReturnsSchemaUpgradeRequiredThenEnsureSchemaUpgrades() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_v5")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let now: Int64 = 1_797_705_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        // Create a minimal v5 SQLite file with a dose row.
        let q = try DatabaseQueue(path: dbPath)
        try await q.write { db in
            try db.execute(sql: "CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL, dose_amount REAL, dose_unit TEXT NOT NULL DEFAULT 'MG', route TEXT NOT NULL DEFAULT 'ORAL', formulation TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE', fed_state TEXT NOT NULL DEFAULT 'AUTO', schedule_id TEXT, dose_unknown INTEGER NOT NULL DEFAULT 0, note TEXT NOT NULL DEFAULT '', override_half_life_hours REAL, source_kind TEXT NOT NULL DEFAULT 'MANUAL', external_ref_id TEXT, user_modified INTEGER NOT NULL DEFAULT 0)")
            try db.execute(sql: "CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_food_suppressions (external_ref_id TEXT PRIMARY KEY, reason TEXT NOT NULL, suppressed_at INTEGER NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_intake_recovery (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_dose_captures (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "PRAGMA user_version = 5")
        }
        try q.close()

        // Cold read before ensureSchema MUST return schemaUpgradeRequired (D1).
        let readRefused = try await CoreV3TestSupport.call("biohack.listAllDoses", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
        ])
        XCTAssertTrue((readRefused["error"] as? String)?.contains("schemaUpgradeRequired") == true)

        // ensureSchema upgrades v5 -> v6 and reports foundVersion: 5, currentVersion: 6.
        let ensured = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
        ])
        XCTAssertEqual(ensured["foundVersion"] as? Int, 5)
        XCTAssertEqual(ensured["currentVersion"] as? Int, BiohackSchema.version)

        // Now reads succeed!
        let readOk = try await CoreV3TestSupport.call("biohack.listAllDoses", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
        ])
        XCTAssertNil(readOk["error"])
    }

    func testCleanReplaceTriggerFaultRollbackD4AndForeignReceiptStripT3O4() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_d4")
        defer { try? FileManager.default.removeItem(at: dir) }
        let srcPath = dir.appendingPathComponent("src.sqlite").path
        let dstPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let now: Int64 = 1_797_705_000
        defer {
            Task {
                await CoreV3TestSupport.release(dbPath: srcPath)
                await CoreV3TestSupport.release(dbPath: dstPath)
            }
        }

        // Seed source with 1 dose + 1 foreign stackReceipt row (T3-O4).
        let src = try SqliteBiohackStore(path: srcPath, zone: .utc, clock: { now }, observesSuspensionNotifications: false)
        try await src.logDose(try DoseEvent("d_src_1", "caffeine", "Caffeine", 100, now, 5.5, doseAmount: 100, doseUnit: .mg))
        try await src.saveRecovery("stackReceipt:foreign_sc", payload: #"{"stackCaptureId":"foreign_sc","status":"COMMITTED"}"#)
        try await src.saveRecovery("food_edit_keep", payload: #"{"kind":"foodEdit"}"#)
        let vaultJson = try await src.exportBackupJson(nowMs: now * 1_000)
        try src.closeAllConnections()

        // Seed destination with an existing dose.
        let dst = try SqliteBiohackStore(path: dstPath, zone: .utc, clock: { now }, observesSuspensionNotifications: false)
        try await dst.logDose(try DoseEvent("d_keep_me", "l_theanine", "L-Theanine", 200, now, 1.1, doseAmount: 200, doseUnit: .mg))
        // Install a SQLite trigger that aborts on dose insert to simulate mid-import disk/constraint fault.
        try await dst.writer.write { db in
            try db.execute(sql: """
                CREATE TRIGGER fail_import_dose BEFORE INSERT ON dose_logs
                WHEN NEW.id = 'd_src_1'
                BEGIN SELECT RAISE(ABORT, 'injected mid-import fault'); END;
                """)
        }
        // One write: a vault that fails half way leaves the journal as it was.
        do {
            _ = try await dst.importBackupJson(vaultJson)
            XCTFail("Expected trigger-injected failure")
        } catch {
            // expected
        }
        let survived = try await dst.listAllDoses()
        XCTAssertEqual(survived.map(\.id), ["d_keep_me"], "nothing of it is there")

        // Remove fault trigger and import cleanly; verify T3-O4 strips foreign stackReceipt: rows.
        try await dst.writer.write { db in
            try db.execute(sql: "DROP TRIGGER fail_import_dose")
        }
        _ = try await dst.importBackupJson(vaultJson)
        let importedDoses = try await dst.listAllDoses()
        XCTAssertEqual(Set(importedDoses.map(\.id)), ["d_src_1", "d_keep_me"], "a dose that only this phone has stays")
        // The journal as it was before each try is beside it, and the first try changed nothing.
        let kept = try SqliteBiohackStore.journalCopies(beside: dstPath).filter { $0.kind == .beforeVault }
        XCTAssertFalse(kept.isEmpty)
        let before = try SqliteBiohackStore(readOnlyPath: try XCTUnwrap(kept.first).path, zone: .utc, clock: { now })
        let doses = try await before.listAllDoses()
        XCTAssertEqual(doses.map(\.id), ["d_keep_me"])
        let offer = try await CoreV3TestSupport.call("biohack.journalCopyCheck", [
            "dbPath": dstPath, "copyPath": try XCTUnwrap(kept.first).path, "zone": ["offsetSec": 0], "nowEpochMs": now * 1_000,
        ])
        XCTAssertEqual(offer["confirm"] as? String, "Go back")
        let rawReceiptCount = try await dst.writer.read { db in
            try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM pk_intake_recovery WHERE id LIKE 'stackReceipt:%'") ?? 0
        }
        XCTAssertEqual(rawReceiptCount, 0, "T3-O4: importBackupJson must strip foreign-clock stackReceipt: rows")
        try dst.closeAllConnections()
    }

    func testClearStoreScopeCheckD12AndArchiveTooNewAndMaintenanceAndBackup() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_vault")
        defer { try? FileManager.default.removeItem(at: dir) }
        let livePath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let samplePath = dir.appendingPathComponent("sample_goose_biohack.sqlite").path
        let snapPath = dir.appendingPathComponent("snap.sqlite").path
        let now: Int64 = 1_797_705_000
        defer {
            Task {
                await CoreV3TestSupport.release(dbPath: livePath)
                await CoreV3TestSupport.release(dbPath: samplePath)
            }
        }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": livePath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
        ])
        _ = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": livePath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(
                try DoseEvent("d_live", "caffeine", "Caffeine", 100, now, 5.5, doseAmount: 100, doseUnit: .mg)),
        ])

        // D12: SAMPLE scope MUST NOT clear a LIVE database path
        let mismatch = try await CoreV3TestSupport.call("biohack.clearStore", [
            "dbPath": livePath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "storeScope": "SAMPLE",
        ])
        XCTAssertNotNil(mismatch["error"])

        // backupSnapshot (E9: checkpoints WAL before hashing)
        let bs = try await CoreV3TestSupport.call("biohack.backupSnapshot", [
            "dbPath": livePath, "destPath": snapPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
        ])
        XCTAssertEqual(bs["integrityOk"] as? Bool, true)
        XCTAssertNotNil(bs["sha256Hex"] as? String)
        let walSize = (try? FileManager.default.attributesOfItem(atPath: livePath + "-wal")[.size] as? Int64) ?? 0
        XCTAssertEqual(walSize, 0, "E9: WAL file must be truncated/empty after backupSnapshot")

        // vaultExport & vaultImport
        let exported = try await CoreV3TestSupport.call("biohack.vaultExport", [
            "dbPath": livePath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now, "nowMs": now * 1_000,
        ])
        let vaultJson = try XCTUnwrap(exported["json"] as? String)
        let impBad = try await CoreV3TestSupport.call("biohack.vaultImport", [
            "dbPath": samplePath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "vaultJson": "{tampered",
        ])
        XCTAssertNotNil(impBad["error"])
        let impOk = try await CoreV3TestSupport.call("biohack.vaultImport", [
            "dbPath": samplePath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "vaultJson": vaultJson,
        ])
        XCTAssertNil(impOk["error"])
        XCTAssertNotNil(impOk["said"] as? String)
        let offer = try await CoreV3TestSupport.call("biohack.vaultOffer", [
            "zone": CoreV3TestSupport.utcZone, "nowMs": now * 1_000, "vaultJson": vaultJson,
        ])
        XCTAssertEqual(offer["confirm"] as? String, "Add")

        // maintenance
        let maint = try await CoreV3TestSupport.call("biohack.maintenance", [
            "dbPath": samplePath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
        ])
        XCTAssertEqual(maint["quickCheckOk"] as? Bool, true)

        // clearStore succeeds when scope matches path
        let clrOk = try await CoreV3TestSupport.call("biohack.clearStore", [
            "dbPath": samplePath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": now,
            "storeScope": "SAMPLE",
        ])
        XCTAssertEqual(clrOk["ok"] as? Bool, true)

        // archiveTooNew check
        let v7Path = dir.appendingPathComponent("future_v7.sqlite").path
        let v7q = try DatabaseQueue(path: v7Path)
        try await v7q.write { db in
            try db.execute(sql: "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "PRAGMA user_version = \(BiohackSchema.version + 1)")
        }
        try v7q.close()
        do {
            try NoopBakArchive.validateJournal(atPath: v7Path)
            XCTFail("Expected archiveTooNew error")
        } catch let err as NoopBakArchive.ArchiveError {
            XCTAssertEqual(err, .tooNew(found: BiohackSchema.version + 1, supported: BiohackSchema.version))
        }
    }

    func testSchemaUpgradeDiskFullPreservesV5File() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_diskfull")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        // Build a v5 SQLite database near capacity, then prove SQLITE_FULL during migration throws typed
        // `schemaUpgradeDiskFull` and leaves `user_version = 5` untouched.
        let q = try DatabaseQueue(path: dbPath)
        try await q.write { db in
            try db.execute(sql: "CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL, dose_amount REAL, dose_unit TEXT NOT NULL DEFAULT 'MG', route TEXT NOT NULL DEFAULT 'ORAL', formulation TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE', fed_state TEXT NOT NULL DEFAULT 'AUTO', schedule_id TEXT, dose_unknown INTEGER NOT NULL DEFAULT 0, note TEXT NOT NULL DEFAULT '', override_half_life_hours REAL, source_kind TEXT NOT NULL DEFAULT 'MANUAL', external_ref_id TEXT, user_modified INTEGER NOT NULL DEFAULT 0)")
            try db.execute(sql: "CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_food_suppressions (external_ref_id TEXT PRIMARY KEY, reason TEXT NOT NULL, suppressed_at INTEGER NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_intake_recovery (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_dose_captures (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "PRAGMA user_version = 5")
        }
        let pageCount = try await q.read { db in try Int.fetchOne(db, sql: "PRAGMA page_count") ?? 1 }
        try q.close()

        // Exercise the REAL `SqliteBiohackStore.init` migration + SQLITE_FULL catch block (no hand-constructed error).
        var caughtDiskFull = false
        do {
            _ = try SqliteBiohackStore(
                path: dbPath, zone: .utc, clock: { 1_797_705_000 },
                observesSuspensionNotifications: false, countUnindexedDoses: false,
                beforeMigrate: { db in
                    try db.execute(sql: "PRAGMA max_page_count = \(pageCount)")
                }
            )
            XCTFail("Expected SqliteBiohackStore.init to throw schemaUpgradeDiskFull")
        } catch BiohackStoreError.schemaUpgradeDiskFull(let needBytes) {
            caughtDiskFull = true
            XCTAssertGreaterThanOrEqual(needBytes, 1_048_576)
        }
        XCTAssertTrue(caughtDiskFull, "Real SqliteBiohackStore catch block must map SQLITE_FULL to schemaUpgradeDiskFull")

        // Verify the untouched v5 file still reports user_version == 5.
        let checkQ = try DatabaseQueue(path: dbPath)
        let versionAfter = try await checkQ.read { db in try Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0 }
        try checkQ.close()
        XCTAssertEqual(versionAfter, 5, "Failed migration must preserve untouched v5 file")
    }

    func testAdherenceScopes7d28d90dNeverExceed90DaysSOP16() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_sop16")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowSec: Int64 = 1_797_755_400 // 2026-12-20 08:30 UTC
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
        ])
        // Daily schedule spanning 100 days prior so a 96-day query window exists.
        let startDate = try XCTUnwrap(PkLocalDate(iso: "2026-09-10"))
        let startSec = PkZone.utc.epochSec(ofLocalSeconds: startDate.epochDay * 86_400 + 8 * 3_600)
        let sched = try DoseSchedule(
            id: "sch_96d", compoundId: "caffeine", startEpochSec: startSec,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: 120)],
            route: .oral, formulation: .immediateRelease)
        _ = try await CoreV3TestSupport.call("biohack.scheduleWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "upsertSchedule", "payloadJson": try BiohackJsonCodec.encodeSchedule(sched),
        ])

        // Query a 96-day window (2026-09-16 .. 2026-12-20 inclusive = 96 days).
        let cal = try await CoreV3TestSupport.call("biohack.adherenceCalendar", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "fromDayIso": "2026-09-16", "toDayIso": "2026-12-20", "todayIso": "2026-12-20",
        ])
        XCTAssertNil(cal["error"])
        let scope7 = try XCTUnwrap(cal["scope7d"] as? [String: Any])
        let scope28 = try XCTUnwrap(cal["scope28d"] as? [String: Any])
        let scope90 = try XCTUnwrap(cal["scope90d"] as? [String: Any])
        // The dose of today, 08:00, can still be taken at 08:30, so it is in none of them (PROGRAMS-030).
        XCTAssertEqual(scope7["due"] as? Int, 6)
        XCTAssertEqual(scope28["due"] as? Int, 27)
        XCTAssertEqual(scope90["due"] as? Int, 89, "SO-P1-6: 90d scope MUST strictly bound 90 days even on a 96-day query")
        XCTAssertEqual(scope90["fromDay"] as? String, "2026-09-22")
        XCTAssertEqual(scope90["toDay"] as? String, "2026-12-20")
    }

    func testBiologicalDay0400RolloverD10() async throws {
        // A strap store that another test left open has no file any more. Its rest days cannot be read, and then nothing is compared.
        ShadowSession.detachReader()
        // 2026-12-20 02:15:00 UTC belongs to biological day 2026-12-19; 04:01:00 UTC belongs to 2026-12-20.
        let d20 = try XCTUnwrap(PkLocalDate(iso: "2026-12-20"))
        let earlySec = PkZone.utc.epochSec(ofLocalSeconds: d20.epochDay * 86_400 + 2 * 3_600 + 15 * 60)
        let afterSec = PkZone.utc.epochSec(ofLocalSeconds: d20.epochDay * 86_400 + 4 * 3_600 + 60)
        XCTAssertEqual(DoseDueSlots.logicalDay(nowSec: earlySec, zone: .utc).description, "2026-12-19")
        XCTAssertEqual(DoseDueSlots.logicalDay(nowSec: afterSec, zone: .utc).description, "2026-12-20")

        // Real D10 dose-evidence path via `biohack.doseDetail` with outcomes.
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_d10")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": afterSec,
        ])
        let dEarly = try DoseEvent("d_0215", "caffeine", "Caffeine", 100, earlySec, 5.5, doseAmount: 100, doseUnit: .mg)
        _ = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": afterSec,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(dEarly),
        ])
        let detail = try await CoreV3TestSupport.call("biohack.doseDetail", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "compoundId": "caffeine", "nowEpochSec": afterSec,
            "startDayIso": "2026-12-19", "endDayIso": "2026-12-21",
            "outcomes": [["key": "hrv", "label": "HRV", "unit": "ms", "polarity": "HIGHER_IS_FAVORABLE", "values": [80.0, 50.0, 65.0]]],
        ])
        XCTAssertNil(detail["error"])
        // Real D10 proof: the 2026-12-20 02:15 UTC dose belongs to biological day 2026-12-19, so the night that answers it is
        // the one filed under 2026-12-20 (HRV=50). Not 2026-12-19 (80), which ended before the dose, and not 2026-12-21 (65),
        // which is what the calendar date would give.
        let analysis = try XCTUnwrap(detail["analysis"] as? [String: Any])
        let tabs = try XCTUnwrap(analysis["tabs"] as? [[String: Any]])
        let hrvTab = try XCTUnwrap(tabs.first)
        XCTAssertEqual(hrvTab["nWith"] as? Int, 1)
        XCTAssertEqual(hrvTab["nWithout"] as? Int, 2)
        XCTAssertEqual(try XCTUnwrap(hrvTab["meanWith"] as? Double), 50.0, accuracy: 1e-3, "02:15 UTC dose must be answered by the 2026-12-20 night")
        XCTAssertEqual(try XCTUnwrap(hrvTab["meanWithout"] as? Double), 72.5, accuracy: 1e-3, "the nights before and after must count as without")
    }

    func testR3P11CheckpointFailureDuringReleaseRemovesClosedStoreAndRecovers() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_r4_ckpt")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowSec: Int64 = 1_797_755_400
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
        ])
        let d1 = try DoseEvent("d_r4_1", "caffeine", "Caffeine", 100, nowSec - 60, 5.5, doseAmount: 100, doseUnit: .mg)
        _ = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(d1),
        ])

        // Simulate checkpoint failing (e.g. SQLITE_FULL) while `closeAllConnections()` succeeds.
        let (released, err) = CoreBiohack.liveStoreCache.release(path: dbPath) { _ in
            throw DatabaseError(resultCode: .SQLITE_FULL, message: "simulated full disk during checkpoint")
        }
        XCTAssertFalse(released)
        XCTAssertNotNil(err, "Checkpoint error must still be surfaced")

        // R3-P1-1: Because close() succeeded, subsequent read, write, AND release MUST all succeed!
        let readAfter = try await CoreV3TestSupport.call("biohack.doseRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "getDoseById", "id": "d_r4_1",
        ])
        XCTAssertNil(readAfter["error"], "Read after checkpoint-failed release must succeed")
        XCTAssertNotNil(readAfter["payloadJson"] as? String)

        let d2 = try DoseEvent("d_r4_2", "caffeine", "Caffeine", 50, nowSec, 5.5, doseAmount: 50, doseUnit: .mg)
        let writeAfter = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(d2),
        ])
        XCTAssertNil(writeAfter["error"], "Write after checkpoint-failed release must succeed")
        XCTAssertEqual(writeAfter["ok"] as? Bool, true)

        let relAfter = try await CoreV3TestSupport.call(CoreInternalLifecycleHook.releaseStore, [
            "dbPath": dbPath,
        ])
        XCTAssertEqual(relAfter["ok"] as? Bool, true, "Subsequent release after recovery must succeed")
    }

    func testEnsureSchemaReportsUnindexedDosesForCorruptV5Row() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_unindexed_count")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowSec: Int64 = 1_766_197_800
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        let q = try DatabaseQueue(path: dbPath)
        try await q.write { db in
            try db.execute(sql: "CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL, dose_amount REAL, dose_unit TEXT NOT NULL DEFAULT 'MG', route TEXT NOT NULL DEFAULT 'ORAL', formulation TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE', fed_state TEXT NOT NULL DEFAULT 'AUTO', schedule_id TEXT, dose_unknown INTEGER NOT NULL DEFAULT 0, note TEXT NOT NULL DEFAULT '', override_half_life_hours REAL, source_kind TEXT NOT NULL DEFAULT 'MANUAL', external_ref_id TEXT, user_modified INTEGER NOT NULL DEFAULT 0)")
            try db.execute(sql: "CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_food_suppressions (external_ref_id TEXT PRIMARY KEY, reason TEXT NOT NULL, suppressed_at INTEGER NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_intake_recovery (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_dose_captures (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('corrupt_v5_1', 1766000100, '{not-json')")
            try db.execute(sql: "PRAGMA user_version = 5")
        }
        try q.close()

        let res = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
        ])
        XCTAssertNil(res["error"])
        XCTAssertEqual(res["foundVersion"] as? Int, 5)
        XCTAssertEqual(res["currentVersion"] as? Int, BiohackSchema.version)
        let unindexed = res["unindexedDoses"] as? Int ?? 0
        XCTAssertGreaterThanOrEqual(unindexed, 1, "ensureSchema must count undecodable v5 rows with compound_id IS NULL")
    }
}
