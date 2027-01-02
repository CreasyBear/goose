import XCTest
@testable import WhoopProtocol

final class BleHeuristicsTests: XCTestCase {
    func testMarginalRadioDetectorTripsOnlyOnConsecutiveQuickTimeouts() {
        var detector = MarginalRadioDetector(tripThreshold: 2, quickTimeoutWindow: 20)
        XCTAssertFalse(detector.connectionEnded(wasArmed: true, secondsSinceArm: 5, timedOut: true))
        XCTAssertFalse(detector.tripped)
        XCTAssertTrue(detector.connectionEnded(wasArmed: true, secondsSinceArm: 19, timedOut: true))
        XCTAssertTrue(detector.tripped)
        // Freshly tripped returns true only once
        XCTAssertFalse(detector.connectionEnded(wasArmed: true, secondsSinceArm: 2, timedOut: true))

        detector.reset()
        XCTAssertFalse(detector.tripped)
        XCTAssertEqual(detector.consecutiveArmTimeouts, 0)

        // Slow timeout breaks streak
        XCTAssertFalse(detector.connectionEnded(wasArmed: true, secondsSinceArm: 4, timedOut: true))
        XCTAssertFalse(detector.connectionEnded(wasArmed: true, secondsSinceArm: 25, timedOut: true))
        XCTAssertEqual(detector.consecutiveArmTimeouts, 0)
    }

    func testPostBondTimeoutLoopDetector() {
        var detector = PostBondTimeoutLoopDetector(tripThreshold: 2, quickTimeoutWindow: 8)
        XCTAssertFalse(detector.connectionEnded(wasBonded: false, secondsSinceBond: 1, timedOut: true))
        XCTAssertFalse(detector.connectionEnded(wasBonded: true, secondsSinceBond: 1.5, timedOut: true))
        XCTAssertTrue(detector.connectionEnded(wasBonded: true, secondsSinceBond: 8, timedOut: true))
        XCTAssertTrue(detector.tripped)

        detector.reset()
        XCTAssertFalse(detector.tripped)
        XCTAssertEqual(detector.consecutiveBondTimeouts, 0)
    }

    func testBondRefusalGiveUpAndOpaqueId() {
        var giveUp = BondRefusalGiveUp(giveUpThreshold: 5)
        for _ in 0..<4 {
            XCTAssertFalse(giveUp.recordRefusal())
        }
        XCTAssertTrue(giveUp.recordRefusal())
        XCTAssertTrue(giveUp.gaveUp)
        XCTAssertFalse(giveUp.recordRefusal())

        giveUp.reset()
        XCTAssertFalse(giveUp.gaveUp)
        XCTAssertTrue(giveUp.recordRefusal(threshold: 1))

        XCTAssertEqual(BondRefusalGiveUp.opaqueId(fromLocalUUID: "A1B2C3D4-E5F6-0000-0000-000000000000"), "a1b2c3d4")
        XCTAssertTrue(BondRefusalGiveUp.epitaphLine(refusals: 5, opaqueId: "a1b2c3d4").contains("5x in a row"))
        XCTAssertFalse(BondRefusalGiveUp.pausedHint().isEmpty)
        XCTAssertFalse(BondRefusalGiveUp.helloSuppressedEpitaph(refusals: 2, opaqueId: "a1b2c3d4").isEmpty)
        XCTAssertFalse(BondRefusalGiveUp.helloSuppressedHint().isEmpty)
        XCTAssertFalse(BondRefusalGiveUp.pausedHintHandshakeUnanswered().isEmpty)
    }

    func testEmptySyncTracker() {
        var tracker = EmptySyncTracker(threshold: 3)
        XCTAssertFalse(tracker.recordCompletedSync(bankedSensorRecords: false, consoleOnly: true))
        XCTAssertFalse(tracker.recordCompletedSync(bankedSensorRecords: false, consoleOnly: true))
        XCTAssertTrue(tracker.recordCompletedSync(bankedSensorRecords: false, consoleOnly: true))
        // Banking resets streak
        XCTAssertFalse(tracker.recordCompletedSync(bankedSensorRecords: true, consoleOnly: false))
        XCTAssertEqual(tracker.consecutiveEmptySyncs, 0)
    }

    func testWhoop5EmptyOffloadTracker() {
        var tracker = Whoop5EmptyOffloadTracker(quietThreshold: 2)
        XCTAssertFalse(tracker.recordOffload(bankedRecords: false))
        XCTAssertTrue(tracker.recordOffload(bankedRecords: false))
        XCTAssertTrue(tracker.historyEmpty)
        // Only fires true on threshold crossing
        XCTAssertFalse(tracker.recordOffload(bankedRecords: false))
        // Banking clears flag
        XCTAssertFalse(tracker.recordOffload(bankedRecords: true))
        XCTAssertFalse(tracker.historyEmpty)
        tracker.reset()
        XCTAssertEqual(tracker.consecutiveEmpty, 0)
    }

    func testBackfillContinuation() {
        XCTAssertTrue(BackfillContinuation.derivesClockCorrelation(.whoop4))
        XCTAssertFalse(BackfillContinuation.derivesClockCorrelation(.whoop5))

        let now = 1_700_000_000
        XCTAssertFalse(BackfillContinuation.isFutureDatedNewest(nil, wallNowUnix: now))
        XCTAssertFalse(BackfillContinuation.isFutureDatedNewest(now + 3600, wallNowUnix: now))
        XCTAssertTrue(BackfillContinuation.isFutureDatedNewest(now + 49 * 3600, wallNowUnix: now))

        // Normal backlog continues
        XCTAssertTrue(BackfillContinuation.shouldAutoContinue(
            stillConnected: true,
            strapNewestTs: now,
            ourFrontierTs: now - 1000,
            wallNowUnix: now,
            persistedSensorRows: true,
            lastTrimAdvanced: true,
            consecutiveCount: 0
        ))

        // Future-dated newest stops auto-continue even when rows persisted
        XCTAssertFalse(BackfillContinuation.shouldAutoContinue(
            stillConnected: true,
            strapNewestTs: now + 72 * 3600,
            ourFrontierTs: now - 1000,
            wallNowUnix: now,
            persistedSensorRows: true,
            lastTrimAdvanced: true,
            consecutiveCount: 0
        ))

        // Zero persisted sensor rows stops auto-continue
        XCTAssertFalse(BackfillContinuation.shouldAutoContinue(
            stillConnected: true,
            strapNewestTs: now,
            ourFrontierTs: now - 1000,
            wallNowUnix: now,
            persistedSensorRows: false,
            lastTrimAdvanced: true,
            consecutiveCount: 0
        ))

        // HISTORY_COMPLETE stops auto-continue even when rows persisted, trim advanced, and backlog gap looks open
        XCTAssertFalse(BackfillContinuation.shouldAutoContinue(
            stillConnected: true,
            strapNewestTs: now,
            ourFrontierTs: now - 1000,
            wallNowUnix: now,
            persistedSensorRows: true,
            lastTrimAdvanced: true,
            consecutiveCount: 0,
            historyComplete: true
        ))
    }

    func testDataRangeReadPointerExtraction() {
        func le32(_ v: UInt32) -> [UInt8] {
            [UInt8(v & 0xFF), UInt8((v >> 8) & 0xFF), UInt8((v >> 16) & 0xFF), UInt8((v >> 24) & 0xFF)]
        }
        // Strict WHOOP 5 GET_DATA_RANGE(34) SUCCESS(1) revision-1 frame:
        // 8-byte header + [0x24, seq, 34, respSeq, 1] (5 bytes -> cmdOff = 10, bodyStart = 13)
        // + 65-byte rev-1 body (body[0] = 1, W @ body+9 = 22, U @ body+13 = 26, T @ body+21 = 34)
        // + 4-byte CRC32 trailer = 82 bytes total (or 84 bytes with 2 zero pad bytes).
        var frame = [UInt8](repeating: 0, count: 82)
        frame[8] = 0x24                                   // COMMAND_RESPONSE
        frame[10] = 34                                    // GET_DATA_RANGE
        frame[12] = 1                                     // SUCCESS(1)
        frame[13] = 1                                     // revision == 1
        frame.replaceSubrange(22..<26, with: le32(800))   // write pointer W
        frame.replaceSubrange(26..<30, with: le32(575))   // read/trim pointer U
        frame.replaceSubrange(34..<38, with: le32(4096))  // capacity T
        XCTAssertEqual(DataRange.readPointer(from: frame, cmdOff: 10), 575)
        XCTAssertEqual(DataRange.externalTrimRange(from: frame, cmdOff: 10),
                       ExternalTrimRange(readPointer: 575, writePointer: 800, capacity: 4096))
        XCTAssertEqual(DataRange.pagesBehind(from: frame, cmdOff: 10), 225)

        // 67-byte body with 2 trailing zero pad bytes (84 total bytes) is also accepted.
        var padded67 = Array(frame.prefix(78)) + [0x00, 0x00] + [0, 0, 0, 0]
        XCTAssertEqual(DataRange.externalTrimRange(from: padded67, cmdOff: 10),
                       ExternalTrimRange(readPointer: 575, writePointer: 800, capacity: 4096))
        // Non-zero trailing pad bytes must be rejected.
        padded67[78] = 0x01
        XCTAssertNil(DataRange.externalTrimRange(from: padded67, cmdOff: 10))

        // Failed (result=0) and PENDING (result=2) replies must NOT yield an ExternalTrimRange.
        var failed = frame; failed[12] = 0
        XCTAssertNil(DataRange.externalTrimRange(from: failed, cmdOff: 10))
        var pending = frame; pending[12] = 2
        XCTAssertNil(DataRange.externalTrimRange(from: pending, cmdOff: 10))

        // Wrong packet type or opcode must be rejected.
        var wrongType = frame; wrongType[8] = 0x25
        XCTAssertNil(DataRange.externalTrimRange(from: wrongType, cmdOff: 10))
        var wrongOp = frame; wrongOp[10] = 35
        XCTAssertNil(DataRange.externalTrimRange(from: wrongOp, cmdOff: 10))

        // Legacy 27-byte revision-0 frame (44 total bytes) and unknown revision (rev 0 or 2) MUST be rejected.
        var shortRev0 = Array(frame.prefix(40)) + [0, 0, 0, 0]
        shortRev0[13] = 0
        XCTAssertNil(DataRange.externalTrimRange(from: shortRev0, cmdOff: 10))
        var shortRev1 = Array(frame.prefix(40)) + [0, 0, 0, 0]
        shortRev1[13] = 1
        XCTAssertNil(DataRange.externalTrimRange(from: shortRev1, cmdOff: 10))
        var rev0Full = frame; rev0Full[13] = 0
        XCTAssertNil(DataRange.externalTrimRange(from: rev0Full, cmdOff: 10))
        var rev2Full = frame; rev2Full[13] = 2
        XCTAssertNil(DataRange.externalTrimRange(from: rev2Full, cmdOff: 10))

        // All-zero body after revision byte must be rejected.
        var zeroBody = [UInt8](repeating: 0, count: 82)
        zeroBody[8] = 0x24; zeroBody[10] = 34; zeroBody[12] = 1; zeroBody[13] = 1
        XCTAssertNil(DataRange.externalTrimRange(from: zeroBody, cmdOff: 10))

        // Short frame where T word overlaps the 4-byte CRC32 trailer (frame.count = 40, payloadLimit = 36 < 38) -> nil.
        let crcOverlap = Array(frame.prefix(40))
        XCTAssertNil(DataRange.externalTrimRange(from: crcOverlap, cmdOff: 10))

        // Implausible capacity (0) returns nil.
        frame.replaceSubrange(34..<38, with: le32(0))
        XCTAssertNil(DataRange.readPointer(from: frame, cmdOff: 10))

        // Wrap-safe circular ring proof:
        // 1. Codex wrap counterexample: cap=1024, read=1000, write=20, held=4, incoming=8.
        //    backlog = 44, dist(1000, 4) = 28 < 44 -> held=4 is STILL inside active backlog -> false!
        let wrapped = ExternalTrimRange(readPointer: 1000, writePointer: 20, capacity: 1024)!
        XCTAssertEqual(wrapped.backlog, 44)
        XCTAssertFalse(wrapped.provesExternallyTrimmed(heldTrim: 4, incomingTrim: 8))
        //    If held=990 (outside [1000, 20), dist=1014 >= 44) and incoming=8 (dist=32 <= 44) -> true!
        XCTAssertTrue(wrapped.provesExternallyTrimmed(heldTrim: 990, incomingTrim: 8))

        // 2. Genuine external trim (non-wrapped): cap=1024, read=635, write=700, held=630, incoming=640 -> true!
        let linear = ExternalTrimRange(readPointer: 635, writePointer: 700, capacity: 1024)!
        XCTAssertTrue(linear.provesExternallyTrimmed(heldTrim: 630, incomingTrim: 640))
        //    Held inside [635, 700) (e.g. held=635) -> false!
        XCTAssertFalse(linear.provesExternallyTrimmed(heldTrim: 635, incomingTrim: 640))
        //    Incoming outside [635, 700] (e.g. incoming=750) -> false!
        XCTAssertFalse(linear.provesExternallyTrimmed(heldTrim: 630, incomingTrim: 750))
    }

    func testContinuousHrvSchedule() {
        XCTAssertTrue(ContinuousHrvSchedule.windowContains(23 * 60, startMin: 22 * 60, endMin: 7 * 60))
        XCTAssertTrue(ContinuousHrvSchedule.windowContains(6 * 60 + 59, startMin: 22 * 60, endMin: 7 * 60))
        XCTAssertFalse(ContinuousHrvSchedule.windowContains(7 * 60, startMin: 22 * 60, endMin: 7 * 60))
        XCTAssertFalse(ContinuousHrvSchedule.windowContains(12 * 60, startMin: 22 * 60, endMin: 7 * 60))

        XCTAssertFalse(ContinuousHrvSchedule.streamWanted(continuousHrv: false, overnightOnly: false, minuteOfDay: 0, startMin: 1320, endMin: 420))
        XCTAssertTrue(ContinuousHrvSchedule.streamWanted(continuousHrv: true, overnightOnly: false, minuteOfDay: 12 * 60, startMin: 1320, endMin: 420))
        XCTAssertFalse(ContinuousHrvSchedule.streamWanted(continuousHrv: true, overnightOnly: true, minuteOfDay: 12 * 60, startMin: 1320, endMin: 420))
        XCTAssertTrue(ContinuousHrvSchedule.streamWanted(continuousHrv: true, overnightOnly: true, minuteOfDay: 23 * 60, startMin: 1320, endMin: 420))
    }
}
