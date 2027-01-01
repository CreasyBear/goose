import Foundation
import GooseAppState
import GRDB
@testable import NoopCore
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

final class NightRefProjectionTests: XCTestCase {
    private let day = "2025-02-04"
    private let owner = "active-noop"
    private let imported = "my-whoop"

    private func session(_ start: Int, _ end: Int, stage: String, owner: String,
                         edited: Bool = false) -> CachedSleepSession {
        CachedSleepSession(startTs: start, endTs: end, efficiency: 0.86, restingHr: 54, avgHrv: 52,
            stagesJSON: #"[{"start":\#(start),"end":\#(end),"stage":"\#(stage)"}]"#,
            userEdited: edited, deviceId: owner)
    }

    private struct Mutation: Encodable {
        let action: String
        let nightRef: NightRef
        var newStartTs: Int? = nil
        var newEndTs: Int? = nil
    }

    private struct Result: Decodable {
        let changed: Bool
        let count: Int
        let deleted: [CachedSleepSession]?
    }

    private func mutate(_ request: Mutation, store: WhoopStore) async throws -> Result {
        let wire = await CoreWrite.run("write.sleepMutation", json: CoreRead.json(request), store: store)
        return try JSONDecoder().decode(Result.self, from: Data(wire.utf8))
    }

    func testMixedNightUsesOneReferenceAndLeavesOverlappingImportIntact() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("mixed.sqlite").path, deviceId: "active"), 0)
        let reader = try XCTUnwrap(ShadowSession.reader)
        let store = reader.store
        let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 6 * 3600
        let bare = session(start + 1800, start + 3600, stage: "asleep", owner: imported)
        let strap = session(start, start + 5400, stage: "light", owner: owner)
        _ = try await store.upsertSleepSessions([bare], deviceId: imported)
        _ = try await store.upsertSleepSessions([strap], deviceId: owner)

        let nights = await CoreRead.nights(from: start, to: strap.endTs, reader: reader)
        let ref = try XCTUnwrap(nights.first?.nightRef)
        XCTAssertEqual(ref, NightRef(ownerId: owner, startTs: start, endTs: start + 5400,
                                     originKind: "computedFromStrap", logicalDay: day,
                                     groupStartTs: start, groupEndTs: start + 5400))
        let summary = await CoreRead.day(day, reader: reader)
        let provenance = await CoreRead.sleepProvenance(day, reader: reader)
        let epochs = try await CoreRead.sleepEpochs(day: day, reader: reader)
        XCTAssertEqual(summary?.nightRef, ref)
        XCTAssertEqual(summary?.sleepMinutes, 90)
        XCTAssertEqual(provenance.nightRef, ref)
        XCTAssertEqual(epochs.nightRef, ref)
        XCTAssertEqual(epochs.nights.map(\.n), [180])

        let bareRef = NightRef(ownerId: imported, startTs: bare.startTs, endTs: bare.endTs,
                               originKind: "healthImport", logicalDay: day,
                               groupStartTs: bare.startTs, groupEndTs: bare.endTs)
        let explicit = #"{"day":"\#(day)","nightRef":\#(CoreRead.json(bareRef))}"#
        let epochWire = await CoreCall.run("read.sleepEpochs", explicit)
        let addressed = try JSONDecoder().decode(CoreRead.SleepEpochsResponse.self, from: Data(epochWire.utf8))
        XCTAssertEqual(addressed.nightRef, bareRef)
        XCTAssertEqual(addressed.nights.map(\.n), [60])
        let provenanceWire = await CoreCall.run("read.sleepProvenance", explicit)
        let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(provenanceWire.utf8)) as? [String: Any])
        XCTAssertEqual(fields["state"] as? String, "imported")
        XCTAssertEqual(fields["startTs"] as? Int, bare.startTs)
        let refData = try JSONSerialization.data(withJSONObject: XCTUnwrap(fields["nightRef"]))
        XCTAssertEqual(try JSONDecoder().decode(NightRef.self, from: refData), bareRef)
        let malformed = await CoreCall.run("read.sleepEpochs", #"{"day":"\#(day)","nightRef":{}}"#)
        XCTAssertTrue(malformed.contains("invalid nightRef"))

        let old = SleepNightProvenance(day: day, state: .stored, startTs: start, endTs: start + 3600,
                                       fragments: 1, detectorStartTs: start + 30)
        _ = try await store.upsertMetricSeries(SleepProvenanceKeys.encode(old, signature: 1), deviceId: owner)
        let refreshed = await CoreRead.sleepProvenance(day, nightRef: ref, reader: reader)
        XCTAssertEqual(refreshed.state, .stale)
        XCTAssertEqual(refreshed.nightRef, ref)
        XCTAssertEqual(refreshed.provenance.endTs, strap.endTs)
        XCTAssertNil(refreshed.provenance.detectorStartTs, "do not attach metrics from another span")

        let deletion = try await mutate(Mutation(action: "deleteByRef", nightRef: ref), store: store)
        XCTAssertTrue(deletion.changed)
        XCTAssertEqual(deletion.count, 1)
        XCTAssertEqual(deletion.deleted, [strap])
        let stillStored = try await store.sleepSessions(deviceId: imported, from: start, to: strap.endTs, limit: 10)
        XCTAssertEqual(stillStored, [bare])
        let computedLeft = try await store.sleepSessions(deviceId: owner, from: start, to: strap.endTs, limit: 10)
        XCTAssertTrue(computedLeft.isEmpty)
        let owners = try await store.withSleepUndoRead { [owner, imported] ctx in
            try ctx.storedSleepDismissals(whoopScopeIds: [owner, imported])
                .filter { $0.start == start && $0.end == strap.endTs }
                .map(\.id)
        }
        XCTAssertEqual(owners, [owner], "deleting one detected night writes one owner-scoped tombstone")
        let fallback = await CoreRead.day(day, reader: reader)
        XCTAssertEqual(fallback?.nightRef, bareRef, "an overlapping owner tombstone does not hide the surviving import")
    }

    func testTamperedOwnerAndSpanNeverFallBack() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "active", registeredWhoopIds: [])
        let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 6 * 3600
        let row = session(start, start + 5400, stage: "light", owner: owner)
        _ = try await store.upsertSleepSessions([row], deviceId: owner)
        for (requestedOwner, end) in [("missing-noop", row.endTs), (owner, row.endTs + 60)] {
            let wrong = NightRef(ownerId: requestedOwner, startTs: start, endTs: end, originKind: "computedFromStrap",
                                 logicalDay: day, groupStartTs: start, groupEndTs: end)
            let deletion = try await mutate(Mutation(action: "deleteByRef", nightRef: wrong), store: store)
            XCTAssertEqual(deletion.count, 0)
            XCTAssertFalse(deletion.changed)
            let edit = try await mutate(Mutation(action: "editByRef", nightRef: wrong,
                newStartTs: start + 300, newEndTs: end - 300), store: store)
            XCTAssertEqual(edit.count, 0)
            XCTAssertFalse(edit.changed)
            let read = try await CoreRead.sleepEpochs(day: day, nightRef: wrong, reader: reader)
            XCTAssertNil(read.nightRef)
            XCTAssertTrue(read.nights.isEmpty)
            let provenance = await CoreRead.sleepProvenance(day, nightRef: wrong, reader: reader)
            XCTAssertNil(provenance.nightRef)
            XCTAssertEqual(provenance.state, .none)
        }
        let stored = try await store.sleepSessions(deviceId: owner, from: start, to: row.endTs, limit: 10)
        XCTAssertEqual(stored, [row])
        let tombstones = try await store.withSleepUndoRead { [owner, imported] ctx in
            try ctx.storedSleepDismissals(whoopScopeIds: [owner, imported, "active", "missing-noop"]).count
        }
        XCTAssertEqual(tombstones, 0)
    }

    func testSplitEditAndStaleDeleteNeverTouchOtherOwnersOrNaps() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "active", registeredWhoopIds: [])
        let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 3600
        let a = session(start, start + 2700, stage: "light", owner: owner)
        let b = session(start + 3900, start + 6600, stage: "deep", owner: owner)
        let nap = session(start + 2850, start + 3450, stage: "asleep", owner: owner, edited: true)
        let bare = session(start, start + 1800, stage: "asleep", owner: imported)
        _ = try await store.upsertSleepSessions([bare], deviceId: imported)
        _ = try await store.upsertSleepSessions([a, nap, b], deviceId: owner)
        let before = await CoreRead.nights(from: start, to: b.endTs, reader: reader)
        let ref = try XCTUnwrap(before.first?.nightRef)
        let epochs = try await CoreRead.sleepEpochs(day: day, nightRef: ref, reader: reader)
        XCTAssertEqual(epochs.nights.map(\.startTs), [a.startTs, b.startTs])
        let end = b.endTs - 300
        let edit = try await mutate(Mutation(action: "editByRef", nightRef: ref,
            newStartTs: start + 300, newEndTs: end), store: store)
        XCTAssertTrue(edit.changed)
        XCTAssertEqual(edit.count, 2)
        let stale = try await mutate(Mutation(action: "deleteByRef", nightRef: ref), store: store)
        XCTAssertFalse(stale.changed)
        XCTAssertEqual(stale.count, 0)
        let after = await CoreRead.nights(from: start, to: b.endTs, reader: reader)
        let editedRef = try XCTUnwrap(after.first?.nightRef)
        XCTAssertEqual(editedRef.startTs, start + 300)
        XCTAssertEqual(editedRef.endTs, end)
        let deletion = try await mutate(Mutation(action: "deleteByRef", nightRef: editedRef), store: store)
        XCTAssertEqual(deletion.deleted?.map(\.startTs), [a.startTs, b.startTs])
        let canonical = try await store.sleepSessions(deviceId: imported, from: start, to: b.endTs, limit: 10)
        XCTAssertEqual(canonical, [bare])
        let remaining = try await store.sleepSessions(deviceId: owner, from: start, to: b.endTs, limit: 10)
        XCTAssertEqual(remaining, [nap])
        let naps = await CoreRead.naps(from: start, to: b.endTs, reader: reader)
        XCTAssertEqual(naps.map { $0.nightRef?.ownerId }, [owner])
        let napRef = try XCTUnwrap(naps.first?.nightRef)
        let napDeletion = try await mutate(Mutation(action: "deleteByRef", nightRef: napRef), store: store)
        XCTAssertTrue(napDeletion.changed)
        XCTAssertEqual(napDeletion.deleted, [nap])
        let tombstones = try await store.withSleepUndoRead { [owner, imported] ctx in
            try ctx.storedSleepDismissals(whoopScopeIds: [owner, imported, "active"]).count
        }
        XCTAssertEqual(tombstones, 2, "each edited fragment stays deleted, and the nap added by hand leaves no marker")
    }

    func testRegisteredWhoopStrapDeleteByRefLeavesCanonicalHealthImportFallbackVisible() async throws {
        let store = try await WhoopStore.inMemory()
        let strap = "whoop-1234"
        let computedOwner = DeviceOrigin.computedId(for: strap)
        let registry = store.deviceRegistry
        try registry.add(PairedDevice(id: strap, brand: "Whoop", model: "WHOOP 5.0", sourceKind: .liveBLE,
                                      capabilities: [.sleep], status: .archived, addedAt: 1, lastSeenAt: 2))
        let reader = StoreReader(store: store, activeDeviceId: imported, registeredWhoopIds: [strap])
        let wake = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 7 * 3600
        let start = wake - 8 * 3600
        let strapNight = session(start, wake, stage: "light", owner: computedOwner)
        let importNight = session(start + 3600, start + 9000, stage: "asleep", owner: imported)
        _ = try await store.upsertSleepSessions([strapNight], deviceId: computedOwner)
        _ = try await store.upsertSleepSessions([importNight], deviceId: imported)

        let before = try await CoreRead.sleepEpochs(day: day, reader: reader)
        let strapRef = try XCTUnwrap(before.nightRef)
        XCTAssertEqual(strapRef.ownerId, computedOwner)
        XCTAssertEqual(strapRef.originKind, "computedFromStrap")

        let deleted = try await mutate(Mutation(action: "deleteByRef", nightRef: strapRef), store: store)
        XCTAssertTrue(deleted.changed)
        XCTAssertEqual(deleted.count, 1)

        let addressed = try await CoreRead.sleepEpochs(day: day, nightRef: strapRef, reader: reader)
        XCTAssertNil(addressed.nightRef)
        XCTAssertTrue(addressed.nights.isEmpty)

        let fallbackEpochs = try await CoreRead.sleepEpochs(day: day, reader: reader)
        XCTAssertEqual(fallbackEpochs.nightRef?.ownerId, imported)
        XCTAssertEqual(fallbackEpochs.nightRef?.originKind, "healthImport")

        let fallbackSummary = await CoreRead.day(day, reader: reader)
        XCTAssertEqual(fallbackSummary?.nightRef?.ownerId, imported)
        let fallbackNights = await CoreRead.nights(from: start, to: wake, reader: reader)
        XCTAssertEqual(fallbackNights.map { $0.nightRef?.ownerId }, [imported])
        let fallbackProv = await CoreRead.sleepProvenance(day, reader: reader)
        XCTAssertEqual(fallbackProv.nightRef?.ownerId, imported)
    }

    func testReadStrainTargetMatchesRecoveryBandsAndReturnsNullWhenUnscored() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("strain-target.sqlite").path, deviceId: imported), 0)
        let reader = try XCTUnwrap(ShadowSession.reader)
        let store = reader.store

        let unscoredWire = await CoreCall.run("read.strainTarget", #"{"day":"2026-12-18"}"#)
        XCTAssertEqual(unscoredWire, "null")

        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: "2026-12-19", totalSleepMin: 360, efficiency: 0.85, deepMin: 60, remMin: 80,
                        lightMin: 220, disturbances: nil, restingHr: 55, avgHrv: 60, recovery: 22, strain: 10, exerciseCount: nil),
            DailyMetric(day: "2026-12-20", totalSleepMin: 400, efficiency: 0.88, deepMin: 70, remMin: 90,
                        lightMin: 240, disturbances: nil, restingHr: 54, avgHrv: 66, recovery: 50, strain: 10, exerciseCount: nil),
            DailyMetric(day: "2026-12-21", totalSleepMin: 450, efficiency: 0.90, deepMin: 85, remMin: 105,
                        lightMin: 260, disturbances: nil, restingHr: 52, avgHrv: 78, recovery: 82, strain: 10, exerciseCount: nil),
        ], deviceId: imported)

        let low = try JSONDecoder().decode(StrainTarget.self, from: Data(await CoreCall.run("read.strainTarget", #"{"day":"2026-12-19"}"#).utf8))
        let mid = try JSONDecoder().decode(StrainTarget.self, from: Data(await CoreCall.run("read.strainTarget", #"{"day":"2026-12-20"}"#).utf8))
        let high = try JSONDecoder().decode(StrainTarget.self, from: Data(await CoreCall.run("read.strainTarget", #"{"day":"2026-12-21"}"#).utf8))
        XCTAssertEqual(low, StrainTarget(recovery: 22))
        XCTAssertEqual([low.low, low.high], [0, 10])
        XCTAssertEqual([mid.low, mid.high], [10, 14])
        XCTAssertEqual([high.low, high.high], [14, 18])
    }

    func testWorkoutEffortIgnoresLegacyStandardHrRowsRecordedWithoutSkinContact() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "active", registeredWhoopIds: [])
        let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 10 * 3600
        let mid = start + 600
        let end = start + 1200

        let offWristHr = (start..<mid).map { HRSample(ts: $0, bpm: 170, recvMs: Int64($0) * 1_000) }
        let offEvent = WhoopEvent(ts: start, kind: StandardHRMapping.contactEventKind,
                                  payload: ["contact": .string(StandardHRContact.supportedNotDetected.rawValue)])
        _ = try await store.insert(Streams(hr: offWristHr, events: [offEvent]), deviceId: "active", clock: .phoneReceipt)

        let offOnly = try await CoreRead.workoutEffortChecked(
            start: start, end: mid, source: "manual", deviceId: "active", sport: "Running",
            hrMaxOverride: 190, age: 30, restingHr: 52, reader: reader)
        XCTAssertEqual(offOnly?.effort.samplesTotal, 0,
                       "legacy phone-receipt HR recorded under supported_not_detected must not enter effortTrace")
        XCTAssertNil(offOnly?.effort.value)

        let onWristHr = (mid..<end).map { HRSample(ts: $0, bpm: 165, recvMs: Int64($0) * 1_000) }
        let onEvent = WhoopEvent(ts: mid, kind: StandardHRMapping.contactEventKind,
                                 payload: ["contact": .string(StandardHRContact.supportedDetected.rawValue)])
        _ = try await store.insert(Streams(hr: onWristHr, events: [onEvent]), deviceId: "active", clock: .phoneReceipt)

        let combined = try await CoreRead.workoutEffortChecked(
            start: start, end: end, source: "manual", deviceId: "active", sport: "Running",
            hrMaxOverride: 190, age: 30, restingHr: 52, reader: reader)
        let onOnly = try await CoreRead.workoutEffortChecked(
            start: mid, end: end, source: "manual", deviceId: "active", sport: "Running",
            hrMaxOverride: 190, age: 30, restingHr: 52, reader: reader)
        let onValue = try XCTUnwrap(onOnly?.effort.value)
        let combinedValue = try XCTUnwrap(combined?.effort.value)
        XCTAssertGreaterThan(onValue, 0)
        XCTAssertEqual(combined?.effort.samplesTotal, onOnly?.effort.samplesTotal)
        XCTAssertEqual(combinedValue, onValue, accuracy: 1e-6)
    }

    func testNightMeasurementSeriesMarksDaysBeingWorkedOut() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: imported, registeredWhoopIds: [])
        let waitingDay = "2026-12-21"
        let dayStart = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: waitingDay))
        let now = Date(timeIntervalSince1970: Double(dayStart + 2 * 86_400))

        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: waitingDay, totalSleepMin: 420, efficiency: 0.90, deepMin: 80, remMin: 100,
                        lightMin: 240, disturbances: nil, restingHr: 53, avgHrv: 72, recovery: 74, strain: 30, exerciseCount: nil)
        ], deviceId: imported)
        let rawHr = (0..<DailyAnalysis.minHrSamples).map { HRSample(ts: dayStart + 3600 + $0 * 10, bpm: 58) }
        _ = try await store.insert(Streams(hr: rawHr), deviceId: imported, clock: .imported)

        let sleepPoints = try await CoreRead.seriesChecked(.sleepMinutes, from: waitingDay, to: waitingDay, reader: reader, now: now)
        let hrvPoints = try await CoreRead.seriesChecked(.hrv, from: waitingDay, to: waitingDay, reader: reader, now: now)
        XCTAssertEqual(sleepPoints.first?.isBeingWorkedOut, true)
        XCTAssertEqual(hrvPoints.first?.isBeingWorkedOut, true)
    }

    func testTotalsOnlyImportedNightIsNotOverriddenByUneditedHrOnlyFallback() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: imported, registeredWhoopIds: [])
        let computedId = imported + "-noop"
        let sat = "2026-12-19"
        let sun = "2026-12-20"
        let mon = "2026-12-21"
        let satStart = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: sat))
        let monStart = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: mon))
        let now = Date(timeIntervalSince1970: Double(satStart + 4 * 86_400))

        // Case 1 (D10 existing already-scored store): Sat 19 Dec has totals-only imported 379m / 79% under "my-whoop"
        // and an unedited HR-only morning fallback 146m / 44% under "my-whoop-noop".
        // Case 2 (HR-only without import): Sun 20 Dec has only an HR-only night 310m / 68% under "my-whoop-noop".
        // Case 4 (Dismissed imported night): Mon 21 Dec has imported totals + an active "my-whoop" dismissal, so
        // the surviving HR-only fallback 280m / 62% is not suppressed.
        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: sat, totalSleepMin: 379, efficiency: 0.89, deepMin: 77, remMin: 90,
                        lightMin: 212, disturbances: nil, restingHr: 54, avgHrv: 76, recovery: 67, strain: 53, exerciseCount: nil),
            DailyMetric(day: mon, totalSleepMin: 410, efficiency: 0.88, deepMin: 80, remMin: 95,
                        lightMin: 235, disturbances: nil, restingHr: 55, avgHrv: 70, recovery: 65, strain: 40, exerciseCount: nil),
        ], deviceId: imported)
        _ = try await store.upsertMetricSeries([
            MetricPoint(day: sat, key: "sleep_performance", value: 79),
            MetricPoint(day: mon, key: "sleep_performance", value: 84),
        ], deviceId: imported)
        try await store.withSleepUndoWrite { [imported] ctx in
            _ = try ctx.insertDismissedSleepBatch([
                (deviceId: imported, startTs: monStart + 3600, endTs: monStart + 7 * 3600, managementVisible: true),
            ])
        }

        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: sat, totalSleepMin: 146, efficiency: 1.0, deepMin: 0, remMin: 0,
                        lightMin: 146, disturbances: nil, restingHr: nil, avgHrv: nil, recovery: nil, strain: 53,
                        exerciseCount: nil, sleepHrOnly: true),
            DailyMetric(day: sun, totalSleepMin: 310, efficiency: 0.92, deepMin: 0, remMin: 0,
                        lightMin: 310, disturbances: nil, restingHr: 56, avgHrv: nil, recovery: nil, strain: 20,
                        exerciseCount: nil, sleepHrOnly: true),
            DailyMetric(day: mon, totalSleepMin: 280, efficiency: 0.91, deepMin: 0, remMin: 0,
                        lightMin: 280, disturbances: nil, restingHr: 56, avgHrv: nil, recovery: nil, strain: 25,
                        exerciseCount: nil, sleepHrOnly: true),
        ], deviceId: computedId)
        _ = try await store.upsertMetricSeries([
            MetricPoint(day: sat, key: "sleep_performance", value: 44),
            MetricPoint(day: sun, key: "sleep_performance", value: 68),
            MetricPoint(day: mon, key: "sleep_performance", value: 62),
        ], deviceId: computedId)
        let morningHrOnly = session(satStart + 8 * 3600 + 20 * 60, satStart + 10 * 3600 + 46 * 60,
                                    stage: "light", owner: computedId)
        _ = try await store.upsertSleepSessions([morningHrOnly], deviceId: computedId)

        let sleepSeries = try await CoreRead.seriesChecked(.sleepMinutes, from: sat, to: mon, reader: reader, now: now)
        let restSeries = try await CoreRead.seriesChecked(.rest, from: sat, to: mon, reader: reader, now: now)
        let satDay = try await CoreRead.dayChecked(sat, reader: reader, now: now)
        let satNight = try await CoreRead.night(of: sat, reader: reader)
        let satFigures = try await CoreRead.nightFigures(of: sat, night: satNight, reader: reader)
        let dashSources = try await reader.dashboardDailySources(from: sat, to: mon)
        let computedSatRow = dashSources.first { $0.id == computedId }?.rows.first { $0.day == sat }

        XCTAssertEqual(sleepSeries.first { $0.day == sat }?.value, 379)
        XCTAssertEqual(sleepSeries.first { $0.day == sat }?.source, .imported)
        XCTAssertEqual(restSeries.first { $0.day == sat }?.value, 79)
        XCTAssertEqual(restSeries.first { $0.day == sat }?.source, .imported)
        XCTAssertEqual(satDay?.sleepMinutes, 379)
        XCTAssertEqual(satDay?.rest, 79)
        XCTAssertNil(satNight, "totals-only imported night must not surface unedited HR-only morning session")
        XCTAssertEqual(satFigures?.asleepMinutes, 379)
        XCTAssertEqual(satFigures?.hasHours, false)
        XCTAssertNil(computedSatRow?.totalSleepMin, "dashboardDailySources clears only superseded HR-only sleep fields")
        XCTAssertEqual(computedSatRow?.strain, 53, "non-sleep fields on computed row remain untouched")

        // Legitimate HR-only night without an import remains intact.
        XCTAssertEqual(sleepSeries.first { $0.day == sun }?.value, 310)
        XCTAssertEqual(restSeries.first { $0.day == sun }?.value, 68)
        XCTAssertEqual(restSeries.first { $0.day == sun }?.source, .strap)

        // Dismissed imported night does not suppress surviving HR-only fallback.
        XCTAssertEqual(restSeries.first { $0.day == mon }?.value, 62)
        XCTAssertEqual(restSeries.first { $0.day == mon }?.source, .strap)

        // Case 3 (User-edited night on Sat 19 Dec): user-edited computed session overrides totals-only import.
        let editedSession = session(satStart + 3600, satStart + 6 * 3600, stage: "light", owner: computedId, edited: true)
        _ = try await store.upsertSleepSessions([editedSession], deviceId: computedId)
        let editedRest = try await CoreRead.seriesChecked(.rest, from: sat, to: sat, reader: reader, now: now)
        XCTAssertEqual(editedRest.first?.value, 44)
        XCTAssertEqual(editedRest.first?.source, .strap)
    }
}
