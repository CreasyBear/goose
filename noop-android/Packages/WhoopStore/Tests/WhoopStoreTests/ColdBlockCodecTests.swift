import Foundation
import GRDB
import WhoopProtocol
import XCTest
@testable import WhoopStore

final class ColdBlockCodecTests: XCTestCase {

    // MARK: - 1. Bit-for-bit lossless round-trip & >5x compression on 1-hour 1 Hz data

    func testBitForBitLosslessRoundTripAndCompressionRatioOnOneHour1HzData() throws {
        let hourTs: Int64 = 1_750_003_200
        XCTAssertEqual(hourTs % 3600, 0)

        var hr: [ColdHrRow] = []
        var gravity: [ColdGravityRow] = []
        var skinTemp: [ColdSkinTempRow] = []
        var sleepState: [ColdSleepStateRow] = []
        var steps: [ColdStepRow] = []
        var rr: [ColdRrRow] = []
        hr.reserveCapacity(3600)
        gravity.reserveCapacity(3600)
        skinTemp.reserveCapacity(3600)
        sleepState.reserveCapacity(3600)
        steps.reserveCapacity(3600)
        rr.reserveCapacity(3600)

        var stepCounter: Int64 = 12_340
        for i in 0..<3600 {
            let ts = hourTs + Int64(i)
            let bpm = Int64(54 + (i / 180) % 12 + (i % 3 == 0 ? 1 : 0))
            let tsSource = (i % 500 == 0) ? "phone-receipt" : "strap-clock-raw"
            let recvMs: Int64? = (tsSource == "phone-receipt") ? (ts * 1000 + 123) : nil
            hr.append(ColdHrRow(ts: ts, bpm: bpm, synced: 0, tsSource: tsSource, recvMs: recvMs))

            // Mix f32-origin doubles, exact full-precision doubles, and -0.0 edge case.
            let gx: Double = i == 0 ? -0.0 : Double(Float(0.125 + Double(i % 7) * 0.001))
            let gy: Double = Double(Float(-0.340 + Double((i / 30) % 5) * 0.002))
            let gz: Double = i == 17 ? 0.9312345678901234 : Double(Float(0.932 - Double(i % 4) * 0.001))
            let dyn: Double? = (i % 3 == 0) ? nil : Double(Float(0.015 + Double(i % 5) * 0.002))
            gravity.append(ColdGravityRow(ts: ts, x: gx, y: gy, z: gz, synced: 0, dynAccel: dyn))

            skinTemp.append(ColdSkinTempRow(
                ts: ts,
                raw: Int64(3320 + (i / 600)),
                synced: 0,
                aux1Raw: (i % 10 == 0) ? nil : Int64(331 + (i / 1200)),
                aux2Raw: Int64(330 + (i / 1200))
            ))

            let state = Int64((i / 900) % 4)
            sleepState.append(ColdSleepStateRow(ts: ts, state: state, rawByte: Int64((state << 4) | 0x05)))

            if i % 40 == 0 { stepCounter += 1 }
            steps.append(ColdStepRow(ts: ts, counter: stepCounter, activityClass: i % 100 == 0 ? nil : 0))

            rr.append(ColdRrRow(
                ts: ts,
                rrMs: Int64(980 + ((i * 7) % 45) - 22),
                seq: 0,
                synced: 0,
                ord: Int64(i % 2),
                srcChannel: Int64(RRSourceChannel.whoop5Historical.rawValue),
                tsSuspect: i == 42 ? 1 : nil,
                transport: Int64(RRTransport.whoopHistorical.rawValue),
                tsSource: "strap-clock-raw",
                recvMs: nil
            ))
        }

        let block = ColdHourBlock(
            hourTs: hourTs,
            hr: hr,
            gravity: gravity,
            skinTemp: skinTemp,
            sleepState: sleepState,
            steps: steps,
            rr: rr
        )

        let rawCanonical = try ColdBlockCodec.packCanonical(block)
        let encoded = try ColdBlockCodec.encode(block)
        let decoded = try ColdBlockCodec.decode(encoded.payload, expectedSha256: encoded.sha256)

        XCTAssertEqual(decoded, block, "every column across all 6 tables must round-trip bit-for-bit")
        XCTAssertEqual(decoded.gravity[0].x.bitPattern, (-0.0 as Double).bitPattern, "-0.0 bit pattern preserved")
        XCTAssertEqual(decoded.gravity[17].z.bitPattern, (0.9312345678901234 as Double).bitPattern, "full 64-bit IEEE-754 double preserved")
        XCTAssertEqual(encoded.sha256.count, 64)

        // Determinism: re-encoding produces byte-identical payload & SHA-256.
        let encodedAgain = try ColdBlockCodec.encode(block)
        XCTAssertEqual(encodedAgain.payload, encoded.payload)
        XCTAssertEqual(encodedAgain.sha256, encoded.sha256)

        // Compression ratio: must achieve >5x reduction vs canonical binary (and far more vs SQLite).
        let ratio = Double(rawCanonical.count) / Double(encoded.payload.count)
        XCTAssertGreaterThan(ratio, 5.0,
                             "expected >5x zlib compression on 1h 1Hz data; got \(String(format: "%.2f", ratio))x (\(rawCanonical.count)B -> \(encoded.payload.count)B)")

        // Flip a bit in the zlib checksum while keeping the expected canonical SHA-256 unchanged.
        var corruptPayload = encoded.payload
        corruptPayload[corruptPayload.index(before: corruptPayload.endIndex)] ^= 1
        XCTAssertThrowsError(try ColdBlockCodec.decode(corruptPayload, expectedSha256: encoded.sha256)) { err in
            guard case ColdBlockCodecError.decompressionFailed = err else {
                return XCTFail("expected decompressionFailed, got \(err)")
            }
        }

        // Tamper detection: mismatched SHA-256 is rejected loudly.
        XCTAssertThrowsError(try ColdBlockCodec.decode(encoded.payload, expectedSha256: String(repeating: "0", count: 64))) { err in
            guard case ColdBlockCodecError.checksumMismatch = err else {
                return XCTFail("expected checksumMismatch, got \(err)")
            }
        }
    }

    // MARK: - 2. Transparent Reads.swift & StreamStore.swift hydration after >14d compaction

    func testTransparentReaderHydrationAcrossAllSixTablesAfterCompaction() async throws {
        let store = try await WhoopStore.inMemory()
        let dev = "whoop-cold-test"
        try await store.upsertDevice(id: dev, mac: nil, name: "WHOOP 5.0")
        try store.deviceRegistry.add(
            PairedDevice(id: dev, brand: "WHOOP", model: "WHOOP 5.0",
                         peripheralId: "AA:BB:CC:DD:EE:11", sourceKind: .historyBLE,
                         capabilities: [.hr, .hrv, .skinTemp, .sleep], status: .active,
                         addedAt: 1, lastSeenAt: 1)
        )

        let nowSec: Int64 = 1_760_000_400 // 1_760_000_400 % 3600 == 0
        let oldHour1 = Int(nowSec - 20 * 86_400) // 20 days old (compacted)
        let oldHour2 = oldHour1 + 3600           // 20 days - 1h old (compacted)
        let recentHour = Int(nowSec - 2 * 86_400) // 2 days old (stays hot!)

        func makeStreams(base: Int, seed: Int) -> Streams {
            var hr: [HRSample] = []
            var grav: [GravitySample] = []
            var temp: [SkinTempSample] = []
            var sleep: [SleepStateSample] = []
            var step: [StepSample] = []
            var rr: [RRInterval] = []
            var ppgHr: [PpgHrSample] = []

            for i in 0..<60 {
                let ts = base + i * 30
                hr.append(HRSample(ts: ts, bpm: 58 + ((seed + i) % 15)))
                grav.append(GravitySample(
                    ts: ts,
                    x: 0.1 + Double(i) * 0.001,
                    y: -0.2 - Double(i) * 0.001,
                    z: 0.97 + Double(seed) * 0.0001,
                    dynAccel: i % 2 == 0 ? 0.04 + Double(i) * 0.0005 : nil
                ))
                temp.append(SkinTempSample(
                    ts: ts,
                    raw: 3340 + i,
                    aux1Raw: i % 3 == 0 ? nil : 332 + (i % 5),
                    aux2Raw: 331 + (i % 4)
                ))
                sleep.append(SleepStateSample(
                    ts: ts,
                    state: i % 4,
                    rawByte: ((i % 4) << 4) | 0x03
                ))
                step.append(StepSample(
                    ts: ts,
                    counter: 1000 + seed * 100 + i,
                    activityClass: i % 4 == 0 ? nil : (i % 3)
                ))
                // Two beats in the same second (testing emission `ord` and equal-beat `seq` preservation!)
                rr.append(RRInterval(
                    ts: ts, rrMs: 850 + (i % 20),
                    srcChannel: .whoop5Historical, transport: .whoopHistorical
                ))
                rr.append(RRInterval(
                    ts: ts, rrMs: 820 + (i % 15),
                    srcChannel: .whoop5Historical, transport: .whoopHistorical
                ))
                // Overlapping PPG fallback on the same second + an unmeasured second (+15s)
                ppgHr.append(PpgHrSample(ts: ts, bpm: 99, conf: 0.7))
                ppgHr.append(PpgHrSample(ts: ts + 15, bpm: 61, conf: 0.85))
            }
            // Add one excluded spo2Ibi beat to confirm filter parity
            rr.append(RRInterval(ts: base + 5, rrMs: 777, srcChannel: .spo2Ibi))
            return Streams(
                hr: hr, rr: rr, skinTemp: temp, gravity: grav,
                steps: step, sleepState: sleep, ppgHr: ppgHr
            )
        }

        _ = try await store.insert(makeStreams(base: oldHour1, seed: 1), deviceId: dev, clock: .strapClockRaw)
        _ = try await store.insert(makeStreams(base: oldHour2, seed: 2), deviceId: dev, clock: .strapClockRaw)
        _ = try await store.insert(makeStreams(base: recentHour, seed: 3), deviceId: dev, clock: .strapClockRaw)

        let spanFrom = oldHour1 - 60
        let spanTo = recentHour + 3600

        // Capture exact pre-compaction reads across ALL 6 tables + derived/sibling readers.
        let beforeHr = try await store.hrSamples(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let beforeGrav = try await store.gravitySamples(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let beforeTemp = try await store.skinTempSamples(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let beforeSleep = try await store.sleepStateSamples(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let beforeSteps = try await store.stepSamples(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let beforeRr = try await store.rrIntervals(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let beforeRawRr = try await store.rawRrIntervals(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let beforeBuckets = try await store.hrBuckets(deviceId: dev, from: spanFrom, to: spanTo, bucketSeconds: 300)
        let beforeStepPage = try await store.stepSamplesPage(
            deviceId: dev, afterExclusive: oldHour1, endExclusive: oldHour2 + 120, limit: 500
        )
        let beforeStepBefore = try await store.stepSampleBefore(deviceId: dev, before: oldHour2 + 10)
        let beforePresence = try await store.streamPresence(deviceId: dev, from: oldHour1, to: oldHour1 + 3599)

        // Compact hours older than 14 days.
        let report = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)
        XCTAssertEqual(report.hoursCompacted, 2, "exactly the 2 old hours should compact; recent hour stays hot")
        XCTAssertGreaterThan(report.hotRowsDeleted, 0)
        XCTAssertGreaterThan(report.compressedBytes, 0)

        // Verify hot tables have ZERO rows in the compacted hours, while recent hot rows remain intact!
        let remainingOldHot: Int = try await store.syncRead { db in
            var total = 0
            for t in WhoopStore.coldTierHotTables {
                total += try Int.fetchOne(
                    db,
                    sql: "SELECT COUNT(*) FROM \(t) WHERE deviceId = ? AND ts < ?",
                    arguments: [dev, recentHour]
                ) ?? 0
            }
            return total
        }
        XCTAssertEqual(remainingOldHot, 0, "all compacted hot rows must be deleted atomically")

        let remainingRecentHr: Int = try await store.syncRead { db in
            try Int.fetchOne(
                db,
                sql: "SELECT COUNT(*) FROM hrSample WHERE deviceId = ? AND ts >= ?",
                arguments: [dev, recentHour]
            ) ?? 0
        }
        XCTAssertEqual(remainingRecentHr, 60, "recent <14d hot rows must never be touched")

        // Verify EVERY reader returns exact identical rows post-compaction!
        let afterHr = try await store.hrSamples(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let afterGrav = try await store.gravitySamples(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let afterTemp = try await store.skinTempSamples(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let afterSleep = try await store.sleepStateSamples(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let afterSteps = try await store.stepSamples(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let afterRr = try await store.rrIntervals(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let afterRawRr = try await store.rawRrIntervals(deviceId: dev, from: spanFrom, to: spanTo, limit: 100_000)
        let afterBuckets = try await store.hrBuckets(deviceId: dev, from: spanFrom, to: spanTo, bucketSeconds: 300)
        let afterStepPage = try await store.stepSamplesPage(
            deviceId: dev, afterExclusive: oldHour1, endExclusive: oldHour2 + 120, limit: 500
        )
        let afterStepBefore = try await store.stepSampleBefore(deviceId: dev, before: oldHour2 + 10)
        let afterPresence = try await store.streamPresence(deviceId: dev, from: oldHour1, to: oldHour1 + 3599)
        let afterHasHr = try await store.hasHrInWindow(deviceId: dev, from: oldHour1, to: oldHour1 + 10)

        XCTAssertEqual(afterHr, beforeHr)
        XCTAssertEqual(afterGrav, beforeGrav)
        XCTAssertEqual(afterTemp, beforeTemp)
        XCTAssertEqual(afterSleep, beforeSleep)
        XCTAssertEqual(afterSteps, beforeSteps)
        XCTAssertEqual(afterRr, beforeRr)
        XCTAssertEqual(afterRawRr, beforeRawRr)
        XCTAssertEqual(afterBuckets, beforeBuckets)
        XCTAssertEqual(afterStepPage, beforeStepPage)
        XCTAssertEqual(afterStepBefore, beforeStepBefore)
        XCTAssertEqual(afterPresence, beforePresence)
        XCTAssertTrue(afterHasHr)

        // Sub-hour range slicing inside a cold block returns only rows in [from, to].
        let subHr = try await store.hrSamples(deviceId: dev, from: oldHour1 + 60, to: oldHour1 + 120, limit: 100)
        XCTAssertEqual(subHr, beforeHr.filter { $0.ts >= oldHour1 + 60 && $0.ts <= oldHour1 + 120 })
    }

    // MARK: - 3. Late-arriving backfill merges into an existing coldHourBlock without data loss

    func testLateHrRetainsBothOriginsAcrossCompactionReopenAndBackup() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("cold-hr-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("live.sqlite").path
        let store = try await WhoopStore(path: path)
        let now: Int64 = 1_760_000_400
        let ts = Int(now - 30 * 86_400) + 17
        let receiveMs = Int64(ts) * 1_000 + 25

        func insert(_ store: WhoopStore, device: String, phone: Bool, bpm: Int) async throws {
            let hr = HRSample(ts: ts, bpm: bpm, recvMs: phone ? receiveMs : nil)
            _ = try await store.insert(Streams(hr: [hr]), deviceId: device, clock: phone ? .phoneReceipt : .strapClockRaw)
        }
        func assertOrigins(_ store: WhoopStore, device: String, phoneFirst: Bool) async throws {
            let rows = try await store.daoHrTimed(deviceId: device, from: ts, to: ts + 1, limit: 10)
            XCTAssertEqual(rows.map(\.alt), [0, 1])
            XCTAssertEqual(rows.map(\.bpm), phoneFirst ? [82, 61] : [61, 82])
            XCTAssertEqual(rows.map(\.tsSource), phoneFirst ? ["phone-receipt", "strap-clock-raw"] : ["strap-clock-raw", "phone-receipt"])
            XCTAssertEqual(rows.map(\.recvMs), phoneFirst ? [receiveMs, nil] : [nil, receiveMs])
            let primary = try await store.hrSamples(deviceId: device, from: ts, to: ts, limit: 10)
            XCTAssertEqual(primary.map(\.bpm), [phoneFirst ? 82 : 61])
            let differing = try await store.hrDifferingSeconds(deviceId: device, from: ts, to: ts)
            XCTAssertEqual(differing, 1)
        }

        for phoneFirst in [false, true] {
            let staged = "staged-\(phoneFirst)"
            let hot = "hot-\(phoneFirst)"
            for dev in [staged, hot] {
                try await insert(store, device: dev, phone: phoneFirst, bpm: phoneFirst ? 82 : 61)
                if dev == staged { _ = try await store.compactColdHours(nowSec: now) }
                try await insert(store, device: dev, phone: !phoneFirst, bpm: phoneFirst ? 61 : 82)
                try await assertOrigins(store, device: dev, phoneFirst: phoneFirst)
            }
            _ = try await store.compactColdHours(nowSec: now)
            // Later values from the same origin must not replace the first recorded sample.
            try await insert(store, device: staged, phone: !phoneFirst, bpm: 99)
            try await insert(store, device: staged, phone: phoneFirst, bpm: 98)
            _ = try await store.compactColdHours(nowSec: now)
            let noWork = try await store.compactColdHours(nowSec: now)
            XCTAssertEqual(noWork.hoursCompacted, 0)
        }

        let reopened = try await WhoopStore(path: path)
        let backup = dir.appendingPathComponent("backup.sqlite").path
        _ = try await reopened.writeBackupSnapshot(to: backup, pagesPerStep: 2, stepYieldMs: 1)
        let restored = try await WhoopStore(path: backup)
        for phoneFirst in [false, true] {
            for dev in ["staged-\(phoneFirst)", "hot-\(phoneFirst)"] {
                try await assertOrigins(reopened, device: dev, phoneFirst: phoneFirst)
                try await assertOrigins(restored, device: dev, phoneFirst: phoneFirst)
                try await reopened.asyncRead { db in
                    let row = try WhoopStore.hydrateEffortTraceRows(db, deviceId: dev, from: ts, to: ts)?.first
                    XCTAssertEqual(row?.hasAlt, true)
                    XCTAssertEqual(try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM hrSampleAlt WHERE deviceId = ?", arguments: [dev]), 1)
                }
            }
        }

        try await restored.deleteAllData(deviceId: "staged-false")
        let deleted = try await restored.daoHrTimed(deviceId: "staged-false", from: ts, to: ts + 1, limit: 10)
        XCTAssertEqual(deleted, [])
        try await assertOrigins(restored, device: "staged-true", phoneFirst: true)
    }

    func testLateBackfillMergesIntoExistingColdHourBlockWithoutLosingPriorRows() async throws {
        let store = try await WhoopStore.inMemory()
        let dev = "whoop-backfill"
        try await store.upsertDevice(id: dev, mac: nil, name: nil)

        let nowSec: Int64 = 1_760_000_400
        let oldHour = Int(nowSec - 30 * 86_400)

        // Initial batch: even seconds 0, 2, 4
        let initial = Streams(
            hr: [HRSample(ts: oldHour + 0, bpm: 60), HRSample(ts: oldHour + 2, bpm: 62), HRSample(ts: oldHour + 4, bpm: 64)],
            rr: [RRInterval(ts: oldHour + 0, rrMs: 900), RRInterval(ts: oldHour + 2, rrMs: 910)],
            skinTemp: [SkinTempSample(ts: oldHour + 0, raw: 3300)],
            gravity: [GravitySample(ts: oldHour + 0, x: 0.1, y: 0.2, z: 0.9)],
            steps: [StepSample(ts: oldHour + 0, counter: 100)],
            sleepState: [SleepStateSample(ts: oldHour + 0, state: 2, rawByte: 0x20)]
        )
        _ = try await store.insert(initial, deviceId: dev, clock: .strapClockRaw)

        let firstRun = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)
        XCTAssertEqual(firstRun.hoursCompacted, 1)

        // Late-arriving backfill for the SAME already-compacted hour: odd seconds 1, 3, 5
        let late = Streams(
            hr: [HRSample(ts: oldHour + 1, bpm: 61), HRSample(ts: oldHour + 3, bpm: 63), HRSample(ts: oldHour + 5, bpm: 65)],
            rr: [RRInterval(ts: oldHour + 1, rrMs: 905), RRInterval(ts: oldHour + 3, rrMs: 915)],
            skinTemp: [SkinTempSample(ts: oldHour + 1, raw: 3305)],
            gravity: [GravitySample(ts: oldHour + 1, x: 0.15, y: 0.25, z: 0.95)],
            steps: [StepSample(ts: oldHour + 1, counter: 102)],
            sleepState: [SleepStateSample(ts: oldHour + 1, state: 2, rawByte: 0x21)]
        )
        _ = try await store.insert(late, deviceId: dev, clock: .strapClockRaw)

        // Even BEFORE second compaction, mixed hot + cold reads must return the union in ts order!
        let mixedHr = try await store.hrSamples(deviceId: dev, from: oldHour, to: oldHour + 10, limit: 100)
        XCTAssertEqual(mixedHr.map(\.ts), [oldHour, oldHour + 1, oldHour + 2, oldHour + 3, oldHour + 4, oldHour + 5])
        XCTAssertEqual(mixedHr.map(\.bpm), [60, 61, 62, 63, 64, 65])

        // Second compaction merges late hot rows into the existing coldHourBlock cleanly.
        let secondRun = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)
        XCTAssertEqual(secondRun.hoursCompacted, 1)

        let finalHr = try await store.hrSamples(deviceId: dev, from: oldHour, to: oldHour + 10, limit: 100)
        XCTAssertEqual(finalHr.map(\.ts), [oldHour, oldHour + 1, oldHour + 2, oldHour + 3, oldHour + 4, oldHour + 5])
        XCTAssertEqual(finalHr.map(\.bpm), [60, 61, 62, 63, 64, 65])
        let finalRr = try await store.rrIntervals(deviceId: dev, from: oldHour, to: oldHour + 10, limit: 100)
        XCTAssertEqual(finalRr.map(\.rrMs), [900, 905, 910, 915])
        let finalTemp = try await store.skinTempSamples(deviceId: dev, from: oldHour, to: oldHour + 10, limit: 100)
        XCTAssertEqual(finalTemp.map(\.raw), [3300, 3305])
        let finalGrav = try await store.gravitySamples(deviceId: dev, from: oldHour, to: oldHour + 10, limit: 100)
        XCTAssertEqual(finalGrav.count, 2)
        let finalSteps = try await store.stepSamples(deviceId: dev, from: oldHour, to: oldHour + 10, limit: 100)
        XCTAssertEqual(finalSteps.map(\.counter), [100, 102])
        let finalSleep = try await store.sleepStateSamples(deviceId: dev, from: oldHour, to: oldHour + 10, limit: 100)
        XCTAssertEqual(finalSleep.map(\.rawByte), [0x20, 0x21])

        // Third compaction is an idempotent 0-hour no-op.
        let thirdRun = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)
        XCTAssertEqual(thirdRun, ColdCompactionReport(hoursCompacted: 0, hotRowsDeleted: 0, compressedBytes: 0))
    }

    // MARK: - 4. Bounded maxHoursPerRun per maintenance pass

    func testCompactionRespectsMaxHoursPerRunBound() async throws {
        let store = try await WhoopStore.inMemory()
        let dev = "whoop-bound"
        try await store.upsertDevice(id: dev, mac: nil, name: nil)

        let nowSec: Int64 = 1_760_000_400
        let baseHour = Int(nowSec - 25 * 86_400)
        var hr: [HRSample] = []
        for h in 0..<5 {
            hr.append(HRSample(ts: baseHour + h * 3600 + 10, bpm: 60 + h))
        }
        _ = try await store.insert(Streams(hr: hr), deviceId: dev, clock: .strapClockRaw)

        let pass1 = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 2, nowSec: nowSec)
        XCTAssertEqual(pass1.hoursCompacted, 2)
        let pass2 = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 2, nowSec: nowSec)
        XCTAssertEqual(pass2.hoursCompacted, 2)
        let pass3 = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 2, nowSec: nowSec)
        XCTAssertEqual(pass3.hoursCompacted, 1)

        let all = try await store.hrSamples(deviceId: dev, from: baseHour, to: baseHour + 5 * 3600, limit: 100)
        XCTAssertEqual(all.map(\.bpm), [60, 61, 62, 63, 64])
    }

    // MARK: - 5. Clean v92 -> v93 upgrade + auto_vacuum = INCREMENTAL + incrementalVacuum

    func testV93UpgradeFromV92AndIncrementalVacuumOnFreshFileDatabase() async throws {
        // 5a. Upgrade from v92-ts-source to v93-cold-tier-and-indexes preserves existing rows and creates indexes + coldHourBlock.
        let dbQueue = try DatabaseQueue()
        try WhoopStore.makeMigrator().migrate(dbQueue, upTo: "v92-ts-source")
        try await dbQueue.write { db in
            try db.execute(sql: "INSERT INTO device (id, name) VALUES ('d1', 'WHOOP')")
            try db.execute(sql: """
                INSERT INTO sleepSession (deviceId, startTs, endTs, userEdited)
                VALUES ('d1', 1000, 29800, 1)
                """)
            try db.execute(sql: """
                INSERT INTO rrInterval (deviceId, ts, rrMs, seq, tsSuspect, ts_source)
                VALUES ('d1', 1500, 810, 0, 1, 'strap-clock-raw')
                """)
        }
        try WhoopStore.makeMigrator().migrate(dbQueue)

        try await dbQueue.read { db in
            XCTAssertTrue(try db.tableExists("coldHourBlock"))
            let sleepIdx = Set(try db.indexes(on: "sleepSession").map(\.name))
            XCTAssertTrue(sleepIdx.contains("idx_sleepSession_device_userEdited"))
            let rrIdx = Set(try db.indexes(on: "rrInterval").map(\.name))
            XCTAssertTrue(rrIdx.contains("idx_rrInterval_device_suspect_ts"))
            let editedCount = try Int.fetchOne(
                db, sql: "SELECT COUNT(*) FROM sleepSession WHERE deviceId = 'd1' AND userEdited = 1"
            )
            XCTAssertEqual(editedCount, 1)
            let suspectCount = try Int.fetchOne(
                db, sql: "SELECT COUNT(*) FROM rrInterval WHERE deviceId = 'd1' AND tsSuspect = 1"
            )
            XCTAssertEqual(suspectCount, 1)
        }

        // 5b. Fresh file-backed WhoopStore enables PRAGMA auto_vacuum = INCREMENTAL (2) and reclaims freed pages.
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("whoop-v93-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let dbPath = dir.appendingPathComponent("fresh-v93.sqlite").path
        let store = try await WhoopStore(path: dbPath)
        let autoVacuumMode: Int = try await store.syncRead { db in
            try Int.fetchOne(db, sql: "PRAGMA auto_vacuum") ?? -1
        }
        XCTAssertEqual(autoVacuumMode, 2, "fresh WhoopStore must enable PRAGMA auto_vacuum = INCREMENTAL (2)")

        // Seed 2 hours of >14d data so deleting hot rows generates freelist pages, then compact & reclaim.
        let nowSec: Int64 = 1_760_000_400
        let oldHour = Int(nowSec - 20 * 86_400)
        var hr: [HRSample] = []
        var grav: [GravitySample] = []
        for i in 0..<3600 {
            hr.append(HRSample(ts: oldHour + i, bpm: 60 + (i % 20)))
            grav.append(GravitySample(ts: oldHour + i, x: 0.1, y: -0.2, z: 0.98))
        }
        _ = try await store.insert(Streams(hr: hr, gravity: grav), deviceId: "my-whoop", clock: .strapClockRaw)
        let report = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)
        XCTAssertEqual(report.hoursCompacted, 1)
        XCTAssertEqual(report.hotRowsDeleted, 7200)

        // Subsequent explicit incrementalVacuum(pages: 2000) succeeds cleanly even when freelist is 0.
        let extraReclaimed = try await store.incrementalVacuum(pages: 2000)
        XCTAssertGreaterThanOrEqual(extraReclaimed, 0)
        let freelistAfter: Int = try await store.syncRead { db in
            try Int.fetchOne(db, sql: "PRAGMA freelist_count") ?? -1
        }
        XCTAssertEqual(freelistAfter, 0, "incremental vacuum must leave 0 freelist pages after compacting 1 hour")

        // DeviceRegistryStore.deleteAllData clears coldHourBlock for that device too.
        try await store.deleteAllData(deviceId: "my-whoop")
        let remainingCold: Int = try await store.syncRead { db in
            try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM coldHourBlock WHERE deviceId = 'my-whoop'") ?? -1
        }
        XCTAssertEqual(remainingCold, 0)
    }

    // MARK: - 6. H1: Overlapping-hour merge on WhoopRowFold & DeviceRegistryStore.reKeyDeviceData

    func testOverlappingHourFoldAndReKeyMergeWithoutDataLoss() async throws {
        let store = try await WhoopStore.inMemory()
        let nowSec: Int64 = 1_760_000_400
        let oldHour = Int(nowSec - 20 * 86_400)

        let reg = store.deviceRegistry
        try reg.add(PairedDevice(id: "whoop-SRC", brand: "WHOOP", model: "WHOOP 5.0",
                                 peripheralId: "AA:BB:CC:DD:EE:01", sourceKind: .historyBLE,
                                 capabilities: [.hr], status: .paired, addedAt: 10, lastSeenAt: 10))

        _ = try await store.insert(
            Streams(
                hr: [HRSample(ts: oldHour + 1, bpm: 61), HRSample(ts: oldHour + 2, bpm: 99)],
                rr: [RRInterval(ts: oldHour + 2, rrMs: 820, srcChannel: .whoop5Historical, transport: .whoopHistorical)]
            ),
            deviceId: "whoop-SRC",
            clock: .strapClockRaw
        )
        _ = try await store.insert(
            Streams(
                hr: [HRSample(ts: oldHour + 2, bpm: 70), HRSample(ts: oldHour + 3, bpm: 73)],
                rr: [RRInterval(ts: oldHour + 2, rrMs: 820, srcChannel: .whoop5Realtime, transport: .whoopRealtime)]
            ),
            deviceId: "my-whoop",
            clock: .strapClockRaw
        )
        _ = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)

        while !(try store.foldWhoopStep(identityFrom: nil).done) {}

        let hr = try await store.hrSamples(deviceId: "my-whoop", from: oldHour, to: oldHour + 10, limit: 100)
        XCTAssertEqual(hr, [
            HRSample(ts: oldHour + 1, bpm: 61),
            HRSample(ts: oldHour + 2, bpm: 70),
            HRSample(ts: oldHour + 3, bpm: 73),
        ])
        let rr = try await store.rawRrIntervals(deviceId: "my-whoop", from: oldHour, to: oldHour + 10, limit: 100)
        XCTAssertEqual(rr.count, 1)
        XCTAssertEqual(rr.first?.srcChannel, .whoop5Historical)
        XCTAssertEqual(rr.first?.transport, .whoopHistorical)
    }

    // MARK: - 7. M1/M2/L1/L2/L3: Precedence, Fingerprint Stability & Bounds Hardening

    func testConflictPrecedenceFingerprintStabilityAndBoundsHardening() async throws {
        let store = try await WhoopStore.inMemory()
        let nowSec: Int64 = 1_760_000_400
        let oldHour = Int(nowSec - 20 * 86_400)

        _ = try await store.insert(
            Streams(
                hr: [HRSample(ts: oldHour + 10, bpm: 0), HRSample(ts: oldHour + 20, bpm: 62)],
                rr: [RRInterval(ts: oldHour + 20, rrMs: 840, srcChannel: .whoop5Historical, transport: .whoopHistorical)],
                gravity: [GravitySample(ts: oldHour + 20, x: 0.1, y: -0.2, z: 0.96)],
                steps: [StepSample(ts: oldHour + 20, counter: 100, activityClass: 1)],
                ppgHr: [PpgHrSample(ts: oldHour + 10, bpm: 140, conf: 0.9), PpgHrSample(ts: oldHour + 30, bpm: 66, conf: 0.85)]
            ),
            deviceId: "whoop-alias",
            clock: .strapClockRaw
        )

        let preAnalysis = try await store.analysisFingerprint()
        let preGravFp = try await store.gravityFingerprint(deviceId: "whoop-alias", from: oldHour, to: oldHour + 3599)
        let preDayFp = try await store.dayStreamFingerprint(deviceId: "whoop-alias", from: oldHour, to: oldHour + 3599)
        let preBuckets = try await store.hrBuckets(deviceId: "whoop-alias", from: oldHour, to: oldHour + 60, bucketSeconds: 60)
        let preEarliest = try await store.earliestHeartRateSampleTs()
        let preStepMins = try await store.stepMinutes(deviceId: "whoop-alias", from: oldHour, to: oldHour + 3600)

        _ = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)

        let postAnalysis = try await store.analysisFingerprint()
        let postGravFp = try await store.gravityFingerprint(deviceId: "whoop-alias", from: oldHour, to: oldHour + 3599)
        let postDayFp = try await store.dayStreamFingerprint(deviceId: "whoop-alias", from: oldHour, to: oldHour + 3599)
        let postBuckets = try await store.hrBuckets(deviceId: "whoop-alias", from: oldHour, to: oldHour + 60, bucketSeconds: 60)
        let postEarliest = try await store.earliestHeartRateSampleTs()
        let postStepMins = try await store.stepMinutes(deviceId: "whoop-alias", from: oldHour, to: oldHour + 3600)
        let isWhoop5 = try await store.isWhoop5RRSource(deviceId: "whoop-alias")

        XCTAssertEqual(postAnalysis, preAnalysis)
        XCTAssertEqual(postGravFp.count, preGravFp.count)
        XCTAssertEqual(postGravFp.maxTs, preGravFp.maxTs)
        XCTAssertEqual(postDayFp, preDayFp)
        XCTAssertEqual(postBuckets, preBuckets)
        XCTAssertEqual(postEarliest, preEarliest)
        XCTAssertEqual(postStepMins, preStepMins)
        XCTAssertTrue(isWhoop5)

        // L1: huge row count rejected cleanly.
        var bad = Data([0x4E, 0x43, 0x42, 0x31, 0x01, 0x00])
        bad.append(contentsOf: [UInt8](repeating: 0, count: 8))
        bad.append(contentsOf: [0xFF, 0xFF, 0xFF, 0x7F])
        XCTAssertThrowsError(try ColdBlockCodec.unpackCanonical(bad))
    }

    // MARK: - 8. RC-H7 Phase A3: O(1) Cold Summary Cache & L2 Diagnostic Hydration

    func testColdSummaryO1CacheAndDiagnosticHydrationParity() async throws {
        let store = try await WhoopStore.inMemory()
        let nowSec: Int64 = 1_765_000_000 - (1_765_000_000 % 3600)
        let oldHour = Int(nowSec - 20 * 86_400)

        _ = try await store.insert(
            Streams(
                hr: [HRSample(ts: oldHour + 10, bpm: 62), HRSample(ts: oldHour + 20, bpm: 64)],
                rr: [RRInterval(ts: oldHour + 15, rrMs: 830, srcChannel: .whoop5Historical, transport: .whoopHistorical)],
                gravity: [GravitySample(ts: oldHour + 10, x: 0.1, y: 0.2, z: 0.97)]
            ),
            deviceId: "whoop-cache",
            clock: .strapClockRaw
        )
        let preFirstW5 = try await store.firstLabelledWhoop5RRTimestamp(deviceId: "whoop-cache")
        let preFirstRec = try await store.firstRecordedRRTimestamp(deviceId: "whoop-cache")
        let preRawCounts = Dictionary(uniqueKeysWithValues: try await store.rawSampleCountsByDevice(from: oldHour, to: oldHour + 3599))
        let preDiagMotion = try await store.stepDiagnosticMotionCounts(deviceId: "whoop-cache", from: oldHour, to: oldHour + 3600)

        _ = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)

        let postFirstW5 = try await store.firstLabelledWhoop5RRTimestamp(deviceId: "whoop-cache")
        let postFirstRec = try await store.firstRecordedRRTimestamp(deviceId: "whoop-cache")
        let postRawCounts = Dictionary(uniqueKeysWithValues: try await store.rawSampleCountsByDevice(from: oldHour, to: oldHour + 3599))
        let postDiagMotion = try await store.stepDiagnosticMotionCounts(deviceId: "whoop-cache", from: oldHour, to: oldHour + 3600)
        XCTAssertEqual(postFirstW5, preFirstW5)
        XCTAssertEqual(postFirstRec, preFirstRec)
        XCTAssertEqual(postRawCounts, preRawCounts)
        XCTAssertEqual(postDiagMotion.gravity, preDiagMotion.gravity)
        XCTAssertEqual(postDiagMotion.aux, preDiagMotion.aux)

        WhoopStore.resetColdSummaryCacheStatsForTesting()
        let fp1 = try await store.analysisFingerprint()
        let firstStats = WhoopStore.coldSummaryCacheStats()
        XCTAssertEqual(firstStats.misses, 1)
        for _ in 0..<10 {
            let fingerprint = try await store.analysisFingerprint()
            XCTAssertEqual(fingerprint, fp1)
        }
        let afterStats = WhoopStore.coldSummaryCacheStats()
        XCTAssertEqual(afterStats.misses, 1)
        XCTAssertEqual(afterStats.blocksDecoded, firstStats.blocksDecoded)
        XCTAssertEqual(afterStats.hits, 10)
    }
}
