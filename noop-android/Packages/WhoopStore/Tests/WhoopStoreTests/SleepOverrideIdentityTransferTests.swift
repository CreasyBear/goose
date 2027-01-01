import Foundation
import GRDB
import WhoopProtocol
import XCTest
@testable import WhoopStore

/// Focused synthetic regression coverage for `DeviceRegistryStore` sleep override transfer across
/// `adoptVerifiedSerial`, `adoptSerialIdentity`, and `reKeyDeviceData`:
/// - pre-mutation `sleepSession` equivalence verification across physical and `-noop` namespaces,
/// - missing-source non-substitution,
/// - exact payload and timestamp preservation on rebind and store reopen,
/// - identical vs conflicting destination `StoredWake` and `StoredSplit` decisions,
/// - atomic refusal before `pairedDevice` ownership, `device.idGiven.v1:` aliases, Rest Mode markers,
///   or `UndoCopies` change, and
/// - corrupt destination/source override rollback (`SleepOverrideDevice.PolicyError`).
final class SleepOverrideIdentityTransferTests: XCTestCase {

    private func withScratchDirectory<T>(_ body: (URL) async throws -> T) async throws -> T {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("whoopstore-sleep-transfer-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        return try await body(dir)
    }

    private func encodeWake(
        owner: SleepOverrideDevice,
        nightDate: String,
        startTs: Int,
        confirmedEndEpochMs: Int,
        confirmedAtEpochMs: Int
    ) throws -> (key: String, value: String) {
        let wake = SleepOverrideDevice.StoredWake(
            deviceToken: owner.token,
            nightDate: nightDate,
            startTs: startTs,
            confirmedEndEpochMs: confirmedEndEpochMs,
            confirmedAtEpochMs: confirmedAtEpochMs
        )
        return (
            owner.prefix(.wakeConfirm) + nightDate,
            String(decoding: try JSONEncoder().encode(wake), as: UTF8.self)
        )
    }

    private func encodeSplit(
        owner: SleepOverrideDevice,
        nightDate: String,
        starts: [Int],
        createdAtEpochMs: Int
    ) throws -> (key: String, value: String) {
        let split = SleepOverrideDevice.StoredSplit(
            deviceToken: owner.token,
            nightDate: nightDate,
            starts: starts,
            createdAtEpochMs: createdAtEpochMs
        )
        return (
            owner.prefix(.splitMerge) + nightDate,
            String(decoding: try JSONEncoder().encode(split), as: UTF8.self)
        )
    }

    func testAdoptionAndRekeyRefuseDifferingSleepAndDistinctOverridesBeforeOwnershipAliasesOrUndoChangeAndPreserveOnEquivalence() async throws {
        try await withScratchDirectory { dir in
            let nowMs: Int64 = 1_760_000_000_000
            let path = dir.appendingPathComponent("sleep-identity-merge.sqlite").path
            let store = try await WhoopStore(path: path, clockNowMs: { nowMs })
            let registry = store.deviceRegistry
            let provisional = "whoop-prov-sleep-7"
            let serial = "whoop-MGB7777777"
            let provComputed = provisional + DeviceRegistryStore.computedSuffix
            let serialComputed = serial + DeviceRegistryStore.computedSuffix
            let nightDate = "2026-09-14"

            try registry.add(PairedDevice(
                id: serial, brand: "WHOOP", model: "WHOOP 5.0", nickname: "Saved Strap",
                peripheralId: "OLD-BLE-PIN", sourceKind: .liveBLE, capabilities: [.hr],
                status: .archived, addedAt: 100, lastSeenAt: 200
            ))
            try registry.add(PairedDevice(
                id: provisional, brand: "WHOOP", model: "WHOOP 5.0", nickname: "Live Strap",
                peripheralId: "NEW-BLE-PIN", sourceKind: .liveBLE, capabilities: [.hr],
                status: .active, addedAt: 300, lastSeenAt: 400
            ))
            try registry.setActive(provisional)

            // Seed open Undo taps on both `noop-journal` and `provisional` to prove refusals never clear or rekey Undo.
            _ = try await store.upsertJournal(
                [JournalEntry(day: nightDate, question: "Hydration?", answeredYes: true, notes: "Electrolytes")],
                deviceId: "noop-journal"
            )
            let deletedHydrationUndo = try await store.deleteJournal(
                deviceId: "noop-journal", day: nightDate, question: "Hydration?", nowMs: nowMs
            )
            let unrelatedUndo = try XCTUnwrap(deletedHydrationUndo)
            _ = try await store.upsertWorkouts([
                WorkoutRow(
                    startTs: 2_000, endTs: 3_200, sport: "Stretching", source: "manual",
                    durationS: 1_200, energyKcal: 90, avgHr: nil, maxHr: nil,
                    strain: nil, distanceM: nil, zonesJSON: nil, notes: "Undo probe", steps: nil
                ),
            ], deviceId: provisional)
            let provisionalUndo = UndoTap(
                .workout, .deleted, id: "undo-prov-stretch", name: "Stretching",
                moment: 2_000, day: nightDate, nowMs: nowMs
            )
            _ = try await store.syncWrite { db in
                try WhoopStore.deleteWorkout(
                    db,
                    WorkoutKey(deviceId: provisional, startTs: 2_000, sport: "Stretching"),
                    provisionalUndo
                )
            }

            // Seed a Rest Mode window + marker on `provisional` to verify Rest Mode stays untouched on refusal and moves on success.
            let provOwner = try XCTUnwrap(SleepOverrideDevice(provisional))
            let serialOwner = try XCTUnwrap(SleepOverrideDevice(serial))
            let provComputedOwner = try XCTUnwrap(SleepOverrideDevice(provComputed))
            let serialComputedOwner = try XCTUnwrap(SleepOverrideDevice(serialComputed))

            var restWindow = SleepOverrideDevice.RestWindow(deviceToken: provOwner.token, startDay: nightDate, endDay: nil)
            restWindow.activatedAtEpochMs = 1_760_000_000_000
            try store.setThrowing(
                provOwner.prefix(.restMode) + nightDate,
                value: String(decoding: try JSONEncoder().encode(restWindow), as: UTF8.self)
            )
            try await store.syncWrite { db in try provOwner.refreshRestModeMarker(in: db) }

            // Seed split + wake decisions on `provisional-noop` (`[10_000, 14_000]` and `[15_000, 22_000]`).
            let partA = CachedSleepSession(
                startTs: 10_000, endTs: 14_000, efficiency: 0.91, restingHr: 51, avgHrv: 64,
                stagesJSON: #"{"light":45,"deep":20}"#
            )
            let partB = CachedSleepSession(
                startTs: 15_000, endTs: 22_000, efficiency: 0.93, restingHr: 50, avgHrv: 68,
                stagesJSON: #"{"deep":35,"light":60,"rem":20}"#
            )
            _ = try await store.upsertSleepSessions([partA, partB], deviceId: provComputed)

            let confirmedEndMs = 22_000_000
            let confirmedAtMs = 1_760_000_123_456
            let splitCreatedAtMs = 1_760_000_111_222
            let srcWake = try encodeWake(
                owner: provComputedOwner, nightDate: nightDate,
                startTs: 15_000, confirmedEndEpochMs: confirmedEndMs, confirmedAtEpochMs: confirmedAtMs
            )
            let srcSplit = try encodeSplit(
                owner: provComputedOwner, nightDate: nightDate,
                starts: [10_000, 15_000], createdAtEpochMs: splitCreatedAtMs
            )
            try store.setThrowing(srcWake.key, value: srcWake.value)
            try store.setThrowing(srcSplit.key, value: srcSplit.value)

            func assertAtomicRollback() async throws {
                do {
                    _ = try await registry.adoptVerifiedSerial(
                        from: provisional, to: serial, peripheralId: "NEW-BLE-PIN"
                    )
                    XCTFail("Expected refusal during adoptVerifiedSerial")
                } catch let error as DeviceRegistryStore.SerialAdoptionError {
                    XCTAssertEqual(error, .conflictingUserEntries)
                }
                do {
                    _ = try registry.adoptSerialIdentity(from: provisional, to: serial)
                    XCTFail("Expected refusal during adoptSerialIdentity")
                } catch let error as DeviceRegistryStore.SerialAdoptionError {
                    XCTAssertEqual(error, .conflictingUserEntries)
                }
                do {
                    try registry.reKeyDeviceData(from: provisional, to: serial)
                    XCTFail("Expected refusal during reKeyDeviceData")
                } catch let error as DeviceRegistryStore.SerialAdoptionError {
                    XCTAssertEqual(error, .conflictingUserEntries)
                }

                // Verify zero mutation of pairing ownership, aliases, Rest Mode markers, source overrides, or Undo copies.
                XCTAssertEqual(try registry.activeDeviceId(), provisional)
                let serialPairing = try XCTUnwrap(try registry.all().first { $0.id == serial })
                XCTAssertEqual(serialPairing.status, .archived)
                XCTAssertEqual(serialPairing.peripheralId, "OLD-BLE-PIN")
                XCTAssertNil(try store.getThrowing("device.idGiven.v1:\(provisional)"))
                XCTAssertEqual(try store.getThrowing(srcWake.key), srcWake.value)
                XCTAssertEqual(try store.getThrowing(srcSplit.key), srcSplit.value)
                XCTAssertNotNil(try store.getThrowing(provOwner.prefix(.restMode) + nightDate))
                XCTAssertNil(try store.getThrowing(serialOwner.prefix(.restMode) + nightDate))
                let hasProvMarker = try await store.syncRead { db in
                    try Bool.fetchOne(db, sql: "SELECT EXISTS(SELECT 1 FROM hostInputOwnership WHERE key = ?)",
                                      arguments: [provOwner.restModeMarker]) ?? false
                }
                let hasSerialMarker = try await store.syncRead { db in
                    try Bool.fetchOne(db, sql: "SELECT EXISTS(SELECT 1 FROM hostInputOwnership WHERE key = ?)",
                                      arguments: [serialOwner.restModeMarker]) ?? false
                }
                XCTAssertTrue(hasProvMarker)
                XCTAssertFalse(hasSerialMarker)
                let openTaps = try await store.syncRead { db in try UndoCopies.list(db, nowMs: nowMs) }
                XCTAssertEqual(Set(openTaps.map(\.id)), [unrelatedUndo.id, provisionalUndo.id])
            }

            // Refusal 1: Differing `sleepSession` on `serial-noop` at `startTs = 15_000` (different `endTs`).
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(
                    startTs: 15_000, endTs: 23_400, efficiency: 0.88, restingHr: 50, avgHrv: 68,
                    stagesJSON: #"{"deep":35,"light":60,"rem":20}"#
                ),
            ], deviceId: serialComputed)
            try await assertAtomicRollback()

            // Refusal 2: Differing `sleepSession` at split member `startTs = 10_000` (same `endTs`, differing `stagesJSON`),
            // while `15_000` is aligned with equivalent reordered JSON keys.
            _ = try await store.deleteSleepSession(deviceId: serialComputed, startTs: 15_000)
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(
                    startTs: 10_000, endTs: 14_000, efficiency: 0.91, restingHr: 51, avgHrv: 64,
                    stagesJSON: #"{"light":30,"deep":35}"#
                ),
                CachedSleepSession(
                    startTs: 15_000, endTs: 22_000, efficiency: 0.93, restingHr: 50, avgHrv: 68,
                    stagesJSON: #"{"rem":20,"light":60,"deep":35}"#
                ),
            ], deviceId: serialComputed)
            try await assertAtomicRollback()

            // Align `10_000` on `serial-noop` to equivalent session (leaving only `15_000` occupied on `serial-noop` so
            // `10_000` moves and `15_000` matches equivalently).
            _ = try await store.deleteSleepSession(deviceId: serialComputed, startTs: 10_000)

            // Refusal 3: Conflicting destination `StoredWake` (different `confirmedEndEpochMs` on the same `startTs`).
            let conflictingDstWake = try encodeWake(
                owner: serialComputedOwner, nightDate: nightDate,
                startTs: 15_000, confirmedEndEpochMs: confirmedEndMs - 60_000, confirmedAtEpochMs: confirmedAtMs + 50
            )
            try store.setThrowing(conflictingDstWake.key, value: conflictingDstWake.value)
            try await assertAtomicRollback()
            _ = try store.deleteThrowing(conflictingDstWake.key)

            // Refusal 4: Conflicting destination `StoredSplit` (different `starts` on the same `nightDate`).
            let conflictingDstSplit = try encodeSplit(
                owner: serialComputedOwner, nightDate: nightDate,
                starts: [10_000, 15_000, 24_000], createdAtEpochMs: splitCreatedAtMs + 50
            )
            try store.setThrowing(conflictingDstSplit.key, value: conflictingDstSplit.value)
            try await assertAtomicRollback()

            // Refusal 5: Unrepresentable computed destination (252-byte target ID is valid on its own, but
            // `target252 + "-noop"` is 257 bytes > 256-byte `SleepOverrideDevice` limit). Must refuse atomically
            // across adoption and rekey without moving physical `provisional` rows, changing ownership/aliases,
            // deleting `provisional-noop` decisions, or touching Undo copies.
            let target252 = String(repeating: "z", count: 252)
            XCTAssertNotNil(SleepOverrideDevice(target252))
            XCTAssertNil(SleepOverrideDevice(target252 + DeviceRegistryStore.computedSuffix))
            do {
                _ = try await registry.adoptVerifiedSerial(
                    from: provisional, to: target252, peripheralId: "NEW-BLE-PIN"
                )
                XCTFail("Expected refusal when computed destination cannot represent live sleep decisions")
            } catch let error as DeviceRegistryStore.SerialAdoptionError {
                XCTAssertEqual(error, .conflictingUserEntries)
            }
            do {
                _ = try registry.adoptSerialIdentity(from: provisional, to: target252)
                XCTFail("Expected refusal during adoptSerialIdentity to 252-byte target")
            } catch let error as DeviceRegistryStore.SerialAdoptionError {
                XCTAssertEqual(error, .conflictingUserEntries)
            }
            do {
                try registry.reKeyDeviceData(from: provisional, to: target252)
                XCTFail("Expected refusal during reKeyDeviceData to 252-byte target")
            } catch let error as DeviceRegistryStore.SerialAdoptionError {
                XCTAssertEqual(error, .conflictingUserEntries)
            }
            XCTAssertEqual(try registry.activeDeviceId(), provisional)
            XCTAssertNil(try store.getThrowing("device.idGiven.v1:\(provisional)"))
            XCTAssertEqual(try store.getThrowing(srcWake.key), srcWake.value)
            XCTAssertEqual(try store.getThrowing(srcSplit.key), srcSplit.value)
            let tapsAfter252Refusal = try await store.syncRead { db in try UndoCopies.list(db, nowMs: nowMs) }
            XCTAssertEqual(Set(tapsAfter252Refusal.map(\.id)), [unrelatedUndo.id, provisionalUndo.id])

            // Control: An unrelated source (or a source whose `-noop` override references a missing sleep session)
            // still transfers cleanly onto a 252-byte target without false refusal.
            let orphanSource = "whoop-orphan-252"
            let orphanComputedOwner = try XCTUnwrap(SleepOverrideDevice(orphanSource + DeviceRegistryStore.computedSuffix))
            let orphanWake = try encodeWake(
                owner: orphanComputedOwner, nightDate: nightDate,
                startTs: 99_000, confirmedEndEpochMs: 105_000_000, confirmedAtEpochMs: confirmedAtMs
            )
            try store.setThrowing(orphanWake.key, value: orphanWake.value)
            _ = try await store.insert(Streams(hr: [HRSample(ts: 4_000, bpm: 61)]), deviceId: orphanSource, clock: .strapClockRaw)
            try registry.reKeyDeviceData(from: orphanSource, to: target252)
            XCTAssertNil(try store.getThrowing(orphanWake.key))
            let movedUnrelatedHr = try await store.hrSamples(deviceId: target252, from: 0, to: 10_000, limit: 10)
            XCTAssertEqual(movedUnrelatedHr.map(\.bpm), [61])

            // Refusal 6: Corrupt destination override payload throws `PolicyError.corruptSleepOverride` and rolls back.
            try store.setThrowing(conflictingDstSplit.key, value: "{corrupt-destination-override")
            do {
                _ = try await registry.adoptVerifiedSerial(
                    from: provisional, to: serial, peripheralId: "NEW-BLE-PIN"
                )
                XCTFail("Expected PolicyError.corruptSleepOverride on corrupt destination override")
            } catch let error as SleepOverrideDevice.PolicyError {
                XCTAssertEqual(error, .corruptSleepOverride)
            }
            XCTAssertEqual(try registry.activeDeviceId(), provisional)
            _ = try store.deleteThrowing(conflictingDstSplit.key)

            // Success: No destination override decision exists and colliding `15_000` is equivalent (even with reordered
            // JSON keys) while `10_000` moves onto `serial-noop`. Adoption succeeds and preserves exact timestamps.
            let adopted = try await registry.adoptVerifiedSerial(
                from: provisional, to: serial, peripheralId: "NEW-BLE-PIN"
            )
            XCTAssertTrue(adopted)
            try store.close()

            // Reopen a fresh WhoopStore on disk to prove durable persistence across restart.
            let reopened = try await WhoopStore(path: path, clockNowMs: { nowMs })
            defer { try? reopened.close() }

            XCTAssertEqual(try reopened.deviceRegistry.activeDeviceId(), serial)
            XCTAssertEqual(try reopened.getThrowing("device.idGiven.v1:\(provisional)"), serial)
            XCTAssertNil(try reopened.getThrowing(srcWake.key))
            XCTAssertNil(try reopened.getThrowing(srcSplit.key))

            let dstWakeRaw = try XCTUnwrap(try reopened.getThrowing(serialComputedOwner.prefix(.wakeConfirm) + nightDate))
            let decodedWake = try XCTUnwrap(try serialComputedOwner.decodeWake(Data(dstWakeRaw.utf8), nightDate: nightDate))
            XCTAssertEqual(decodedWake.deviceToken, serialComputedOwner.token)
            XCTAssertEqual(decodedWake.nightDate, nightDate)
            XCTAssertEqual(decodedWake.startTs, 15_000)
            XCTAssertEqual(decodedWake.confirmedEndEpochMs, confirmedEndMs)
            XCTAssertEqual(decodedWake.confirmedAtEpochMs, confirmedAtMs)

            let dstSplitRaw = try XCTUnwrap(try reopened.getThrowing(serialComputedOwner.prefix(.splitMerge) + nightDate))
            let decodedSplit = try XCTUnwrap(try serialComputedOwner.decodeSplit(Data(dstSplitRaw.utf8), nightDate: nightDate))
            XCTAssertEqual(decodedSplit.deviceToken, serialComputedOwner.token)
            XCTAssertEqual(decodedSplit.nightDate, nightDate)
            XCTAssertEqual(decodedSplit.starts, [10_000, 15_000])
            XCTAssertEqual(decodedSplit.createdAtEpochMs, splitCreatedAtMs)

            // Rest Mode window + marker moved to `serial`, and Undo taps survived (rekeyed onto `serial` + `noop-journal`).
            let movedRestWindows = try await reopened.syncRead { db in try serialOwner.restWindows(in: db) }
            XCTAssertEqual(movedRestWindows.map(\.startDay), [nightDate])
            let survivingTaps = try await reopened.syncRead { db in try UndoCopies.list(db, nowMs: nowMs) }
            XCTAssertEqual(Set(survivingTaps.map(\.id)), [unrelatedUndo.id, provisionalUndo.id])
        }
    }
}
