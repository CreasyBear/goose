import Foundation
@testable import NoopCore
import StrandCore
import WhoopStore
import XCTest

/// Focused synthetic regression coverage for `CoreStorePort` write transactions after removing
/// package access to `WhoopStore.syncWriteResult` and eliminating raw SQL closures from `CoreStorePort`.
/// Exercises the public/package JSON wire and typed `CoreStorePort` boundary without importing `GRDB`
/// or calling any raw `Database` callback.
final class CoreStorePortWriteBoundaryTests: XCTestCase {

    private func withScratchDirectory<T>(_ body: (URL) async throws -> T) async throws -> T {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("noopcore-storeport-writes-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer {
            HostTimeZone.configure()
            try? FileManager.default.removeItem(at: dir)
        }
        let result: Result<T, Error>
        do { result = .success(try await body(dir)) }
        catch { result = .failure(error) }

        let store = ShadowSession.storeAndPath?.store
        _ = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
        ShadowSession.stop()
        #if !os(Android)
        ShadowSession.detachReader()
        #endif
        XCTAssertNoThrow(try store?.close())
        return try result.get()
    }

    private func wire(_ op: String, _ json: String) async throws -> [String: Any] {
        let text = await CoreCall.run("storePort." + op, json)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
    }

    func testRegistryMutationsAndPinPromotionCheckPreconditionsBeforeDemotionAndReportNoOps() async throws {
        try await withScratchDirectory { dir in
            let path = dir.appendingPathComponent("registry-boundary.sqlite").path
            XCTAssertEqual(ShadowSession.start(path: path, deviceId: "my-whoop"), 0)

            // 1. Invalid status in `upsertPairedDevice` fails validation without demoting `my-whoop`.
            let invalidStatus = try await wire("upsertPairedDevice", """
                {"row":{"id":"whoop-bad","brand":"WHOOP","model":"5.0","peripheralId":"11:22",
                "sourceKind":"ble","capabilities":"[]","status":"bogus","addedAt":10,"lastSeenAt":10}}
                """)
            XCTAssertEqual(invalidStatus["error"] as? String, "invalid")
            let stillActive = try await wire("activeDeviceId", "{}")
            XCTAssertEqual(stillActive["value"] as? String, "my-whoop")
            let missingBad = try await wire("pairedDevice", #"{"id":"whoop-bad"}"#)
            XCTAssertTrue(missingBad["value"] is NSNull)

            // 2. Valid `upsertPairedDevice` reports `changed: true` once and `changed: false` on identical replay.
            let pairPayload = """
                {"row":{"id":"whoop-second","brand":"WHOOP","model":"5.0","peripheralId":"aa:bb",
                "sourceKind":"ble","capabilities":"[]","status":"paired","addedAt":100,"lastSeenAt":100}}
                """
            let firstAdd = try await wire("upsertPairedDevice", pairPayload)
            XCTAssertEqual((firstAdd["value"] as? [String: Bool])?["changed"], true)
            let replayAdd = try await wire("upsertPairedDevice", pairPayload)
            XCTAssertEqual((replayAdd["value"] as? [String: Bool])?["changed"], false)

            // 3. Pin mismatch refuses promotion and reports the unchanged `activeDeviceId` from the same transaction;
            //    case-insensitive pin match demotes `my-whoop`, promotes `whoop-second`, and stamps `lastSeenAt`.
            let mismatched = try await wire("promotePinnedDevice", #"{"id":"whoop-second","pin":"AA:FF","now":200}"#)
            XCTAssertEqual(mismatched["promoted"] as? Bool, false)
            XCTAssertEqual(mismatched["activeDeviceId"] as? String, "my-whoop")

            let promoted = try await wire("promotePinnedDevice", #"{"id":"whoop-second","pin":"AA:BB","now":210}"#)
            XCTAssertEqual(promoted["promoted"] as? Bool, true)
            XCTAssertEqual(promoted["activeDeviceId"] as? String, "whoop-second")

            let promotedPairedReply = try await wire("pairedDevice", #"{"id":"whoop-second"}"#)
            let promotedRow = try XCTUnwrap(promotedPairedReply["value"] as? [String: Any])
            XCTAssertEqual(promotedRow["status"] as? String, "active")
            XCTAssertEqual(promotedRow["lastSeenAt"] as? Int, 210)
            let demotedPairedReply = try await wire("pairedDevice", #"{"id":"my-whoop"}"#)
            let demotedRow = try XCTUnwrap(demotedPairedReply["value"] as? [String: Any])
            XCTAssertEqual(demotedRow["status"] as? String, "paired")

            // 4. `renameDevice`, `setModel`, `touchLastSeen`, `setPeripheralId`, `bindActivePinIfEmpty`, and `archiveDevice`
            //    report exact no-op receipts on replay or older timestamps.
            for expected in [true, false] {
                let renamed = try await wire("renameDevice", #"{"id":"whoop-second","nickname":"Night Strap"}"#)
                XCTAssertEqual((renamed["value"] as? [String: Bool])?["changed"], expected)
                let modeled = try await wire("setModel", #"{"id":"whoop-second","model":"WHOOP MG"}"#)
                XCTAssertEqual((modeled["value"] as? [String: Bool])?["changed"], expected)
            }

            let staleTouch = try await wire("touchLastSeen", #"{"id":"whoop-second","now":205}"#)
            XCTAssertEqual((staleTouch["value"] as? [String: Bool])?["changed"], false)
            let newerTouch = try await wire("touchLastSeen", #"{"id":"whoop-second","now":250}"#)
            XCTAssertEqual((newerTouch["value"] as? [String: Bool])?["changed"], true)

            let clearedPin = try await wire("setPeripheralId", #"{"id":"whoop-second","peripheralId":null}"#)
            XCTAssertEqual((clearedPin["value"] as? [String: Bool])?["changed"], true)
            let firstBind = try await wire("bindActivePinIfEmpty", #"{"id":"whoop-second","pin":"CC:DD"}"#)
            XCTAssertEqual((firstBind["value"] as? [String: Bool])?["bound"], true)
            let secondBind = try await wire("bindActivePinIfEmpty", #"{"id":"whoop-second","pin":"EE:FF"}"#)
            XCTAssertEqual((secondBind["value"] as? [String: Bool])?["bound"], false)
            let afterBindReply = try await wire("pairedDevice", #"{"id":"whoop-second"}"#)
            let afterBind = try XCTUnwrap(afterBindReply["value"] as? [String: Any])
            XCTAssertEqual(afterBind["peripheralId"] as? String, "CC:DD")

            for expected in [true, false] {
                let archived = try await wire("archiveDevice", #"{"id":"my-whoop"}"#)
                XCTAssertEqual((archived["value"] as? [String: Bool])?["changed"], expected)
            }
        }
    }

    func testWorkoutAndSleepStorePortWritesProtectWearerRecordsAndDismissalTombstones() async throws {
        try await withScratchDirectory { dir in
            HostTimeZone.configure(tzId: "UTC")
            let path = dir.appendingPathComponent("wearer-protection.sqlite").path
            XCTAssertEqual(ShadowSession.start(path: path, deviceId: "my-whoop"), 0)
            let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)

            // 1. Seed manual, confirmed, and detected (`-noop`) workouts through `storePort.upsertWorkouts`.
            let seededWorkouts = try await wire("upsertWorkouts", """
                {"rows":[
                  {"deviceId":"my-whoop","startTs":1000,"endTs":1800,"sport":"run","source":"manual",
                   "notes":"Synthetic tempo notes","routePolyline":"poly-manual"},
                  {"deviceId":"my-whoop","startTs":2000,"endTs":2600,"sport":"cycle","source":"detected-confirmed",
                   "notes":"Confirmed ride"},
                  {"deviceId":"my-whoop","startTs":3000,"endTs":3600,"sport":"walk","source":"my-whoop-noop"}
                ]}
                """)
            XCTAssertEqual((seededWorkouts["value"] as? [String: Bool])?["changed"], true)

            // Conflicting non-wearer-logged rows (`health-connect`, `whoop`) must NOT overwrite `manual` or
            // `detected-confirmed` workouts, while an unaffected `swim` row in the same batch commits cleanly.
            let conflictingBatch = """
                {"rows":[
                  {"deviceId":"my-whoop","startTs":1000,"endTs":1950,"sport":"run","source":"health-connect",
                   "notes":"External overwrite","routePolyline":"poly-overwrite"},
                  {"deviceId":"my-whoop","startTs":2000,"endTs":2750,"sport":"cycle","source":"whoop",
                   "notes":"Archive overwrite"},
                  {"deviceId":"my-whoop","startTs":4000,"endTs":4500,"sport":"swim","source":"health-connect",
                   "notes":"Imported swim"}
                ]}
                """
            let firstConflict = try await wire("upsertWorkouts", conflictingBatch)
            XCTAssertEqual((firstConflict["value"] as? [String: Bool])?["changed"], true)
            let replayConflict = try await wire("upsertWorkouts", conflictingBatch)
            XCTAssertEqual((replayConflict["value"] as? [String: Bool])?["changed"], false)

            let workoutsReply = try await wire("workouts", #"{"deviceId":"my-whoop","from":0,"to":5000,"limit":10}"#)
            let workoutRows = try XCTUnwrap(workoutsReply["value"] as? [[String: Any]])
            let bySport = Dictionary(uniqueKeysWithValues: workoutRows.compactMap { row -> (String, [String: Any])? in
                guard let sport = row["sport"] as? String else { return nil }
                return (sport, row)
            })
            XCTAssertEqual(bySport["run"]?["source"] as? String, "manual")
            XCTAssertEqual(bySport["run"]?["endTs"] as? Int, 1_800)
            XCTAssertEqual(bySport["run"]?["notes"] as? String, "Synthetic tempo notes")
            XCTAssertEqual(bySport["run"]?["routePolyline"] as? String, "poly-manual")
            XCTAssertEqual(bySport["cycle"]?["source"] as? String, "detected-confirmed")
            XCTAssertEqual(bySport["cycle"]?["endTs"] as? Int, 2_600)
            XCTAssertEqual(bySport["cycle"]?["notes"] as? String, "Confirmed ride")
            XCTAssertEqual(bySport["swim"]?["source"] as? String, "health-connect")

            // 2. `dismissDetected` refuses wearer-logged workouts, durably dismisses `-noop` workouts once,
            //    reports transaction-scoped replay receipt, and suppresses overlapping non-wearer workout replays.
            let refusedManualDismiss = try await wire(
                "dismissDetected",
                #"{"deviceId":"my-whoop","startTs":1000,"sport":"run","dismissedAt":2000}"#
            )
            XCTAssertEqual(refusedManualDismiss["changed"] as? Bool, false)
            XCTAssertEqual(refusedManualDismiss["dismissed"] as? Bool, false)

            for expectedChanged in [true, false] {
                let dismissed = try await wire(
                    "dismissDetected",
                    #"{"deviceId":"my-whoop","startTs":3000,"sport":"walk","dismissedAt":3700}"#
                )
                XCTAssertEqual(dismissed["changed"] as? Bool, expectedChanged)
                XCTAssertEqual(dismissed["dismissed"] as? Bool, true)
            }

            let suppressedDetectedReplay = try await wire("upsertWorkouts", """
                {"rows":[{"deviceId":"my-whoop","startTs":3100,"endTs":3500,"sport":"walk","source":"health-connect"}]}
                """)
            XCTAssertEqual((suppressedDetectedReplay["value"] as? [String: Bool])?["changed"], false)

            let explicitManualAtDismissedWindow = try await wire("upsertWorkouts", """
                {"rows":[{"deviceId":"my-whoop","startTs":3100,"endTs":3500,"sport":"walk","source":"manual","notes":"Logged walk"}]}
                """)
            XCTAssertEqual((explicitManualAtDismissedWindow["value"] as? [String: Bool])?["changed"], true)

            // 3. Sleep writes reject `userEdited: true` with `"refused"`, preserve existing `userEdited == 1` rows,
            //    and honour `dismissedSleep` tombstones until cleared.
            let directEditedInsert = try await wire("insertSleepSession", """
                {"row":{"deviceId":"my-whoop","startTs":10000,"endTs":38800,"userEdited":true}}
                """)
            XCTAssertEqual(directEditedInsert["error"] as? String, "refused")

            let directEditedUpsert = try await wire("upsertSleepSessions", """
                {"rows":[{"deviceId":"my-whoop","startTs":10000,"endTs":38800,"userEdited":true}]}
                """)
            XCTAssertEqual(directEditedUpsert["error"] as? String, "refused")

            let insertedSleep = try await wire("insertSleepSession", """
                {"row":{"deviceId":"my-whoop","startTs":10000,"endTs":38800,"efficiency":0.84,"userEdited":false}}
                """)
            XCTAssertGreaterThan(try XCTUnwrap(insertedSleep["value"] as? Int), 0)
            let duplicateSleep = try await wire("insertSleepSession", """
                {"row":{"deviceId":"my-whoop","startTs":10000,"endTs":38800,"efficiency":0.84,"userEdited":false}}
                """)
            XCTAssertEqual(duplicateSleep["value"] as? Int, -1)

            let editedUpdate = try await wire("updateSleepSession", """
                {"row":{"deviceId":"my-whoop","startTs":10000,"endTs":39600,"efficiency":0.93,
                        "stagesJSON":"[{\\"stage\\":\\"deep\\",\\"min\\":95}]","userEdited":true}}
                """)
            XCTAssertEqual(editedUpdate["value"] as? Int, 1)

            let uneditedOverwriteAttempt = try await wire("upsertSleepSessions", """
                {"rows":[{"deviceId":"my-whoop","startTs":10000,"endTs":35000,"efficiency":0.70,"userEdited":false}]}
                """)
            XCTAssertEqual((uneditedOverwriteAttempt["value"] as? [String: Bool])?["changed"], false)

            let preservedSleepReply = try await wire("sleepSession", #"{"deviceId":"my-whoop","startTs":10000}"#)
            let preservedSleep = try XCTUnwrap(preservedSleepReply["value"] as? [String: Any])
            XCTAssertEqual(preservedSleep["userEdited"] as? Bool, true)
            XCTAssertEqual(preservedSleep["endTs"] as? Int, 39_600)
            XCTAssertEqual(preservedSleep["efficiency"] as? Double, 0.93)

            // Record a `dismissedSleep` tombstone through `CoreSleepActions` and verify `StorePort` suppression + lifecycle.
            _ = await CoreSleepActions.mutate(
                "sleep.writeDismissals",
                json: #"{"rows":[{"deviceId":"my-whoop","startTs":50000,"endTs":78800,"managementVisible":true}]}"#,
                store: store
            )

            let suppressedSleepUpsert = try await wire("upsertSleepSessions", """
                {"rows":[{"deviceId":"my-whoop","startTs":50600,"endTs":78000,"efficiency":0.88,"userEdited":false}]}
                """)
            XCTAssertEqual((suppressedSleepUpsert["value"] as? [String: Bool])?["changed"], false)
            let suppressedSleepInsert = try await wire("insertSleepSession", """
                {"row":{"deviceId":"my-whoop","startTs":50600,"endTs":78000,"efficiency":0.88,"userEdited":false}}
                """)
            XCTAssertEqual(suppressedSleepInsert["value"] as? Int, -1)

            let hiddenOnce = try await wire("hideDismissedSleepFromManagement", #"{"deviceId":"my-whoop","startTs":50000}"#)
            XCTAssertEqual(hiddenOnce["value"] as? Int, 1)
            let hiddenReplay = try await wire("hideDismissedSleepFromManagement", #"{"deviceId":"my-whoop","startTs":50000}"#)
            XCTAssertEqual(hiddenReplay["value"] as? Int, 0)

            let deletedTombstone = try await wire("deleteDismissedSleep", #"{"deviceId":"my-whoop","startTs":50000}"#)
            XCTAssertEqual((deletedTombstone["value"] as? [String: Bool])?["changed"], true)
            let deletedTombstoneReplay = try await wire("deleteDismissedSleep", #"{"deviceId":"my-whoop","startTs":50000}"#)
            XCTAssertEqual((deletedTombstoneReplay["value"] as? [String: Bool])?["changed"], false)

            let allowedAfterClear = try await wire("insertSleepSession", """
                {"row":{"deviceId":"my-whoop","startTs":50600,"endTs":78000,"efficiency":0.88,"userEdited":false}}
                """)
            XCTAssertGreaterThan(try XCTUnwrap(allowedAfterClear["value"] as? Int), 0)
        }
    }

    func testRevisionReadOnlyBatchValidationAndCancellationContractsOnCoreStorePort() async throws {
        try await withScratchDirectory { dir in
            let path = dir.appendingPathComponent("revisions-and-ro.sqlite").path
            XCTAssertEqual(ShadowSession.start(path: path, deviceId: "my-whoop"), 0)
            let rwStore = try XCTUnwrap(ShadowSession.activeStore(forPath: path))
            let day = "2026-08-18"
            let dayStart = try XCTUnwrap(CivilDate(iso: day)).utcMidnightEpochSeconds

            // 1. Non-scoring `metricSeries` upserts do NOT bump `sensorWriteSeq` (`markHostWrite`),
            //    whereas scoring `metricSeries` (`vo2max`), `setDayOwner`, and `deleteMetricSeriesPoint` do,
            //    and identical replays leave `sensorWriteSeq` unchanged.
            let seq0 = try await rwStore.sensorWriteSeq()
            let nonScoring = #"{"rows":[{"deviceId":"my-whoop","day":"2026-08-18","key":"custom_journal_tag","value":3.5}]}"#
            let firstNonScoring = try await wire("upsertMetricSeries", nonScoring)
            XCTAssertEqual((firstNonScoring["value"] as? [String: Bool])?["changed"], true)
            let seq1 = try await rwStore.sensorWriteSeq()
            XCTAssertEqual(seq1, seq0)

            let scoring = #"{"rows":[{"deviceId":"my-whoop","day":"2026-08-18","key":"vo2max","value":51.2}]}"#
            let firstScoring = try await wire("upsertMetricSeries", scoring)
            XCTAssertEqual((firstScoring["value"] as? [String: Bool])?["changed"], true)
            let seq2 = try await rwStore.sensorWriteSeq()
            XCTAssertGreaterThan(seq2, seq1)

            let replayScoring = try await wire("upsertMetricSeries", scoring)
            XCTAssertEqual((replayScoring["value"] as? [String: Bool])?["changed"], false)
            let seqAfterReplay = try await rwStore.sensorWriteSeq()
            XCTAssertEqual(seqAfterReplay, seq2)

            let ownerWrite = try await wire("setDayOwner", #"{"row":{"day":"2026-08-18","deviceId":"my-whoop","locked":true}}"#)
            XCTAssertEqual((ownerWrite["value"] as? [String: Bool])?["changed"], true)
            let seq3 = try await rwStore.sensorWriteSeq()
            XCTAssertGreaterThan(seq3, seq2)

            // 2. `upsertDailyMetrics` advances `analysisInputRevision` only when a row actually mutates, and a later
            //    invalid row in a batch rejects the entire batch with 0 committed rows and 0 revision bump.
            let revBeforeDaily = try await rwStore.analysisInputRevision(
                deviceId: "my-whoop",
                from: dayStart,
                to: dayStart + 86_399
            )
            let validDaily = #"{"rows":[{"deviceId":"my-whoop","day":"2026-08-18","restingHr":52,"recovery":78.0}]}"#
            let firstDaily = try await wire("upsertDailyMetrics", validDaily)
            XCTAssertEqual((firstDaily["value"] as? [String: Bool])?["changed"], true)
            let revAfterDaily = try await rwStore.analysisInputRevision(
                deviceId: "my-whoop",
                from: dayStart,
                to: dayStart + 86_399
            )
            XCTAssertNotEqual(revAfterDaily, revBeforeDaily)

            let replayDaily = try await wire("upsertDailyMetrics", validDaily)
            XCTAssertEqual((replayDaily["value"] as? [String: Bool])?["changed"], false)
            let revAfterDailyReplay = try await rwStore.analysisInputRevision(
                deviceId: "my-whoop",
                from: dayStart,
                to: dayStart + 86_399
            )
            XCTAssertEqual(revAfterDailyReplay, revAfterDaily)

            let invalidSecondRowBatch = """
                {"rows":[
                  {"deviceId":"my-whoop","day":"2026-08-19","restingHr":49,"recovery":84.0},
                  {"deviceId":"my-whoop","day":"2026-99-99","restingHr":50}
                ]}
                """
            let rejectedBatch = try await wire("upsertDailyMetrics", invalidSecondRowBatch)
            XCTAssertEqual(rejectedBatch["error"] as? String, "invalid")
            let daysCount = try await wire("daysCount", #"{"deviceId":"my-whoop"}"#)
            XCTAssertEqual(daysCount["value"] as? Int, 1)

            // 3. Give promotion a real transition: demote the active seed and update a pinned, paired device.
            let rwPort = CoreStorePort(store: rwStore)
            let candidate = PairedDeviceRow(
                id: "whoop-second", brand: "WHOOP", model: "5.0", nickname: nil, peripheralId: "aa:bb",
                sourceKind: "ble", capabilities: "[]", status: "paired", addedAt: 100, lastSeenAt: 100
            )
            let added = try await rwPort.upsertPairedDevice(.init(row: candidate)).get()
            XCTAssertTrue(added.value.changed)
            let before = try await rwPort.pairedDevices(.init()).get().value
            XCTAssertTrue(before.contains(candidate))
            XCTAssertEqual(before.filter { $0.status == "active" }.map(\.id), ["my-whoop"])
            let seqBeforeReadOnly = try await rwStore.sensorWriteSeq()
            let roStore = try WhoopStore.readOnly(path: path)
            defer { try? roStore.close() }
            let roPort = CoreStorePort(store: roStore)

            // A mismatched pin stops before any UPDATE, even on the read-only connection.
            let mismatch = try await roPort.promotePinnedDevice(.init(id: candidate.id, pin: "AA:FF", now: 500)).get()
            XCTAssertFalse(mismatch.promoted)
            XCTAssertEqual(mismatch.activeDeviceId, "my-whoop")
            let afterMismatch = try await rwPort.pairedDevices(.init()).get().value
            XCTAssertEqual(afterMismatch, before)

            // A case-insensitive match reaches the write and must fail without changing either row.
            let match = PromotePinnedDeviceRequest(id: candidate.id, pin: "AA:BB", now: 500)
            let roPromoteResult = await roPort.promotePinnedDevice(match)
            switch roPromoteResult {
            case .failure(.io): break
            default: XCTFail("Expected read-only promotion to fail with .io, got \(roPromoteResult)")
            }
            let afterRefusal = try await rwPort.pairedDevices(.init()).get().value
            XCTAssertEqual(afterRefusal, before)

            let roDeviceResult = await roPort.upsertDevice(
                UpsertDeviceRequest(
                    device: StoreDeviceRow(id: "ro-device", mac: nil, name: "RO", firstSeen: 1, lastSeen: 1)
                )
            )
            if case .success = roDeviceResult {
                XCTFail("Expected readOnly store to reject CoreStorePort.upsertDevice")
            }

            let roOwnerResult = await roPort.setDayOwner(
                SetDayOwnerRequest(row: StoreDayOwnershipRow(day: "2026-08-19", deviceId: "my-whoop", locked: true))
            )
            if case .success = roOwnerResult {
                XCTFail("Expected readOnly store to reject CoreStorePort.setDayOwner")
            }

            let seqAfterReadOnly = try await rwStore.sensorWriteSeq()
            XCTAssertEqual(seqAfterReadOnly, seqBeforeReadOnly)
            let roDeviceCheck = try await wire("device", #"{"id":"ro-device"}"#)
            XCTAssertTrue(roDeviceCheck["value"] is NSNull)
            let roOwnerCheck = try await wire("dayOwner", #"{"day":"2026-08-19"}"#)
            XCTAssertTrue(roOwnerCheck["value"] is NSNull)

            // The same request commits on the original writer.
            let promoted = try await rwPort.promotePinnedDevice(match).get()
            XCTAssertTrue(promoted.promoted)
            XCTAssertEqual(promoted.activeDeviceId, candidate.id)
            let afterPromotion = try await rwPort.pairedDevices(.init()).get().value
            XCTAssertEqual(afterPromotion.first { $0.id == "my-whoop" }?.status, "paired")
            let active = try XCTUnwrap(afterPromotion.first { $0.id == candidate.id })
            XCTAssertEqual(active.status, "active")
            XCTAssertEqual(active.lastSeenAt, match.now)

            // 4. Pre-cancelled tasks abort `CoreStorePort` writes cleanly with `.unavailable` and 0 mutations.
            let cancelledTask = Task { () async -> Result<UpsertDeviceReply, CoreStoreError> in
                withUnsafeCurrentTask { $0?.cancel() }
                return await rwPort.upsertDevice(
                    UpsertDeviceRequest(
                        device: StoreDeviceRow(id: "cancelled-device", mac: nil, name: "Skip", firstSeen: 1, lastSeen: 1)
                    )
                )
            }
            let cancelledResult = await cancelledTask.value
            if case .failure(let err) = cancelledResult {
                if case .unavailable = err {
                    // expected
                } else {
                    XCTFail("Expected .unavailable on cancelled CoreStorePort write, got \(err)")
                }
            } else {
                XCTFail("Expected cancelled CoreStorePort write to fail")
            }
            let cancelledDeviceCheck = try await wire("device", #"{"id":"cancelled-device"}"#)
            XCTAssertTrue(cancelledDeviceCheck["value"] is NSNull)
        }
    }
}
