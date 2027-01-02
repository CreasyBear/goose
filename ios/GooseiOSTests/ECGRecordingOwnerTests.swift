import Foundation
import GooseScreens
import WhoopProtocol
import WhoopStore
import XCTest
@testable import GooseiOS

@MainActor
final class ECGRecordingOwnerTests: XCTestCase {
    private typealias Owner = MGECGRecordingOwner

    /// No central, delegate, connected store or user defaults. The stop marker lives in a fresh directory.
    @MainActor
    private final class Rig {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        var peripheral = UUID()
        var now: TimeInterval = 0
        var source = true
        var connected = true
        var variant = Whoop5Variant.mg
        var proven = true
        var matched = true
        var generation = 1
        var lease: Owner.Lease? = .init(device: "mg", writer: 1)
        var writes: [Owner.Command] = []
        var refuse: Int?
        var store: WhoopStore?
        var saves = 0
        var flushed = false

        init() throws {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        }

        deinit { try? FileManager.default.removeItem(at: directory) }

        func makeOwner() -> Owner {
            let owner = Owner(
                link: {
                    guard self.connected else { return nil }
                    return .init(peripheral: self.peripheral, generation: self.generation, variant: self.variant,
                                 encrypted: true, proven: self.proven)
                },
                lease: { self.lease },
                linkedDeviceMatches: { self.matched },
                write: { step in
                    self.writes.append(step)
                    return self.refuse == self.writes.count ? nil : UInt8(self.writes.count)
                },
                save: { _, row, packets in
                    self.saves += 1
                    guard let store = self.store else { throw CocoaError(.fileWriteUnknown) }
                    try await store.saveEcgReading(row, packets: packets)
                    try await store.forceToDisk()
                    self.flushed = true
                },
                now: { self.now },
                marker: { self.directory.appendingPathComponent($0.uuidString) }
            )
            owner.reconcile()
            return owner
        }

        func start(_ owner: Owner, id: UUID, retryOf first: UUID? = nil) throws -> Owner.Stream {
            owner.approve(id: id, retryOf: first, whileCurrent: { self.source })
            return try owner.start(id: id)
        }

        // Same response layout as EcgCommandAcknowledgementTests. The notification and echoed
        // request sequences differ. Only the latter identifies the command.
        func ack(_ owner: Owner, _ number: Int, status: UInt8 = 1) {
            guard writes.indices.contains(number - 1) else { return XCTFail("Missing ECG write \(number)") }
            owner.receive(puffinCommandFrame(cmd: writes[number - 1].opcode, seq: 22,
                                            payload: [UInt8(number), status, 1], type: 36))
        }

        func started(_ owner: Owner, after offset: Int = 0) {
            ack(owner, offset + 1)
            ack(owner, offset + 2)
            ack(owner, offset + 4)
            let start = Array(writes.dropFirst(offset))
            XCTAssertEqual(start, EcgControlPlan.startWithoutWristChange)
            XCTAssertEqual(start.map(\.opcode), [139, 125, 20, 124])
        }

        func stopped(_ owner: Owner) {
            XCTAssertEqual(Array(writes.suffix(3)), EcgControlPlan.cleanup)
            for number in (writes.count - 2)...writes.count { ack(owner, number) }
            now += 10
            owner.tick()
        }
    }

    // Whoop5EcgTests.r17Inner with two signed microvolt samples, wrapped by the product framer.
    private func frame(_ sequence: UInt8, progress: UInt8, flags: UInt8 = 10, type: UInt8 = 43,
                       result: UInt8 = 1, sample: UInt8? = 1) -> [UInt8] {
        var payload: [UInt8] = [
            sequence, 0, 0, 0, 0, 241, 83, 101, 0, 64, 2, flags, result, 1, progress, 0,
            61, 63, 44, 3, 17, sample == nil ? 0 : 2, 0
        ]
        if let sample { payload += [sample, 0, 254, 255] }
        return puffinCommandFrame(cmd: 0, seq: 17, payload: payload, type: type)
    }

    private func offer(_ rig: Rig, _ owner: Owner) async throws -> UUID {
        let firstID = UUID()
        let first = try rig.start(owner, id: firstID)
        rig.started(owner)
        owner.receive(frame(1, progress: 42, result: 6))
        owner.receive(frame(2, progress: 100, result: 6))
        XCTAssertTrue(owner.blocksTransfer)
        XCTAssertFalse(owner.canRetry(after: firstID))
        rig.stopped(owner)
        var events: [GooseScreens.ECGRead.Capture] = []
        for try await event in first { events.append(event) }
        XCTAssertEqual(events, [.waiting, .recording(seconds: 0, bpm: 63), .retryAvailable])
        XCTAssertTrue(owner.canRetry(after: firstID))
        XCTAssertEqual(rig.saves, 0)
        XCTAssertEqual(owner.capability, .ready)
        XCTAssertEqual(rig.writes.count, 7)
        return firstID
    }

    func testApprovedInconclusiveRetrySavesOnlyItsOwnTraceOnceAfterStop() async throws {
        let rig = try Rig()
        let store = try await WhoopStore.inMemory()
        rig.store = store
        let owner = rig.makeOwner()
        let firstID = try await offer(rig, owner)
        let before = try await store.ecgReadings()
        XCTAssertTrue(before.isEmpty)
        let retryID = UUID()
        XCTAssertThrowsError(try owner.start(id: retryID))
        let retry = try rig.start(owner, id: retryID, retryOf: firstID)
        owner.cancel(id: firstID)
        rig.ack(owner, 1)
        rig.started(owner, after: 7)
        owner.receive(frame(2, progress: 100, result: 6))
        owner.receive(frame(8, progress: 42, result: 6, sample: 11))
        owner.receive(frame(2, progress: 100, result: 6))
        XCTAssertEqual(rig.writes.count, 11)
        owner.receive(frame(9, progress: 100, result: 6, sample: 12))
        owner.receive(frame(9, progress: 100, result: 6, sample: 12))
        XCTAssertTrue(owner.blocksTransfer)
        rig.stopped(owner)
        var events: [GooseScreens.ECGRead.Capture] = []
        for try await event in retry { events.append(event) }
        XCTAssertEqual(events, [.waiting, .recording(seconds: 0, bpm: 63), .saved])
        XCTAssertEqual(rig.writes.count, 14)
        XCTAssertFalse(owner.blocksTransfer)
        XCTAssertFalse(owner.canRetry(after: retryID))
        XCTAssertThrowsError(try rig.start(owner, id: UUID(), retryOf: firstID))
        XCTAssertEqual(rig.writes.count, 14)
        XCTAssertEqual(rig.saves, 1)
        XCTAssertTrue(rig.flushed)
        let rows = try await store.ecgReadings()
        XCTAssertEqual(rows.map(\.id), [retryID.uuidString])
        XCTAssertEqual(rows.map(\.resultCode), [6])
        XCTAssertEqual(rows.map(\.status), ["inconclusive"])
        XCTAssertEqual(rows.map(\.category), ["inconclusive"])
        XCTAssertEqual(rows.map(\.sampleCount), [4])
        let packets = try await store.ecgReadingPackets(id: retryID.uuidString)
        XCTAssertEqual(packets.map(\.sequence), [8, 9])
        XCTAssertEqual(packets.map(\.samples), [[11, -2], [12, -2]])
    }

    func testUnrelatedStartGetsItsOwnFirstAttemptEvenWithAnOutstandingOffer() async throws {
        let rig = try Rig()
        let owner = rig.makeOwner()
        let first = try await offer(rig, owner)
        let next = UUID()
        let fresh = try rig.start(owner, id: next)
        rig.started(owner, after: 7)
        owner.receive(frame(7, progress: 35, result: 6))
        owner.receive(frame(8, progress: 100, result: 6))
        rig.stopped(owner)
        var last: GooseScreens.ECGRead.Capture?
        for try await event in fresh { last = event }
        XCTAssertEqual(last, .retryAvailable)
        XCTAssertFalse(owner.canRetry(after: first))
        XCTAssertTrue(owner.canRetry(after: next))
        owner.cancel(id: next)
        XCTAssertFalse(owner.canRetry(after: next))
        XCTAssertEqual(rig.saves, 0)
    }

    func testRetryRequiresOriginalScopeAndNewIdentityAtApprovalAndDispatch() async throws {
        enum Change: CaseIterable { case close, sourceEnding, generation, peripheral, device, writer, reusedID, wrongID, staleSource, refused }
        for change in Change.allCases {
            let rig = try Rig()
            let owner = rig.makeOwner()
            let first = try await offer(rig, owner)
            let next = change == .reusedID ? first : UUID()
            switch change {
            case .close: owner.cancel(id: first)
            case .sourceEnding: owner.sourceEnding()
            case .generation: rig.generation += 1
            case .peripheral: rig.peripheral = UUID()
            case .device: rig.lease = .init(device: "other", writer: 1)
            case .writer: rig.lease = .init(device: "mg", writer: 2)
            case .reusedID, .wrongID, .staleSource, .refused: break
            }
            owner.reconcile()
            owner.approve(id: next, retryOf: change == .wrongID ? UUID() : first) { change != .refused }
            if change == .staleSource { rig.source = false }
            XCTAssertThrowsError(try owner.start(id: next), "\(change)")
            XCTAssertFalse(owner.canRetry(after: first))
            XCTAssertEqual(rig.writes.count, 7)
            XCTAssertEqual(rig.saves, 0)
        }
    }

    func testCancellationDuringCleanupAndUnconfirmedStopCannotGrantRetry() async throws {
        for cancel in [false, true] {
            let rig = try Rig()
            let owner = rig.makeOwner()
            let id = UUID()
            let stream = try rig.start(owner, id: id)
            rig.started(owner)
            owner.receive(frame(1, progress: 42, result: 6))
            owner.receive(frame(2, progress: 100, result: 6))
            if cancel {
                owner.cancel(id: id)
                rig.stopped(owner)
            } else {
                rig.ack(owner, 5, status: 0)
                XCTAssertTrue(owner.blocksTransfer)
                rig.generation += 1
                owner.reconcile()
                rig.stopped(owner)
            }
            var last: GooseScreens.ECGRead.Capture?
            for try await event in stream {
                XCTAssertNotEqual(event, .retryAvailable)
                XCTAssertNotEqual(event, .saved)
                last = event
            }
            if !cancel { XCTAssertEqual(last, .failed("Clasp stop unconfirmed. Reconnect the strap before recording again.")) }
            XCTAssertEqual(owner.capability, .ready)
            XCTAssertThrowsError(try rig.start(owner, id: UUID(), retryOf: id))
            XCTAssertEqual(rig.saves, 0)
        }
    }

    func testEmptyFirstWindowAndSourceChangeDuringQuietPeriodNeverOfferRetry() async throws {
        for empty in [true, false] {
            let rig = try Rig()
            let owner = rig.makeOwner()
            let id = UUID()
            let stream = try rig.start(owner, id: id)
            rig.started(owner)
            owner.receive(frame(1, progress: 42, result: 6, sample: empty ? nil : 7))
            owner.receive(frame(2, progress: 100, result: 6, sample: nil))
            for number in 5...7 { rig.ack(owner, number) }
            if !empty {
                rig.source = false
                owner.reconcile()
                rig.source = true
            }
            rig.now += 10
            owner.tick()
            var failed = false
            for try await event in stream {
                if case .failed = event { failed = true }
                XCTAssertNotEqual(event, .retryAvailable)
            }
            XCTAssertTrue(failed)
            XCTAssertFalse(owner.canRetry(after: id))
            XCTAssertFalse(owner.blocksTransfer)
            XCTAssertEqual(rig.saves, 0)
        }
    }

    func testEmptyUnreadableTimedOutAndRefusedSaveCannotOfferAnotherRetry() async throws {
        enum End: CaseIterable { case empty, unreadable, timeout, refusedSave, cancelled }
        for end in End.allCases {
            let rig = try Rig()
            let owner = rig.makeOwner()
            let first = try await offer(rig, owner)
            let id = UUID()
            let retry = try rig.start(owner, id: id, retryOf: first)
            rig.started(owner, after: 7)
            owner.receive(frame(5, progress: 42, result: 6, sample: end == .empty ? nil : 7))
            switch end {
            case .empty: owner.receive(frame(6, progress: 100, result: 6, sample: nil))
            case .unreadable: owner.receive(frame(6, progress: 100, result: 2))
            case .timeout: rig.now += 46; owner.tick()
            case .refusedSave: owner.receive(frame(6, progress: 100, result: 6))
            case .cancelled: owner.cancel(id: id); owner.receive(frame(6, progress: 100, result: 6))
            }
            rig.stopped(owner)
            var failed = false
            for try await event in retry {
                if case .failed = event { failed = true }
                XCTAssertNotEqual(event, .saved)
                XCTAssertNotEqual(event, .retryAvailable)
            }
            if end != .cancelled { XCTAssertTrue(failed, "\(end)") }
            XCTAssertEqual(rig.saves, end == .refusedSave ? 1 : 0)
            XCTAssertFalse(rig.flushed)
            XCTAssertFalse(owner.blocksTransfer)
            XCTAssertFalse(owner.canRetry(after: first))
            XCTAssertFalse(owner.canRetry(after: id))
            XCTAssertEqual(rig.writes.count, 14)
        }
    }

    func testRequiresFreshConsentMGProvenBondSourceAndLeaseAtDispatch() throws {
        let rig = try Rig()
        let owner = rig.makeOwner()
        let id = UUID()
        XCTAssertEqual(owner.capability, .ready)
        XCTAssertThrowsError(try owner.start(id: id))
        for variant in [Whoop5Variant.fiveZero, .unknown] {
            rig.variant = variant
            XCTAssertThrowsError(try rig.start(owner, id: id))
        }
        rig.variant = .mg
        rig.proven = false
        XCTAssertThrowsError(try rig.start(owner, id: id))
        rig.proven = true
        rig.matched = false
        XCTAssertThrowsError(try rig.start(owner, id: id))
        rig.matched = true
        owner.approve(id: id, whileCurrent: { rig.source })
        rig.source = false
        XCTAssertThrowsError(try owner.start(id: id))
        rig.source = true
        owner.approve(id: id, whileCurrent: { rig.source })
        rig.lease = nil
        XCTAssertThrowsError(try owner.start(id: id))
        rig.lease = .init(device: "mg", writer: 2)
        XCTAssertThrowsError(try owner.start(id: id))
        owner.approve(id: id, whileCurrent: { rig.source })
        rig.generation += 1
        XCTAssertThrowsError(try owner.start(id: id))
        XCTAssertTrue(rig.writes.isEmpty)
    }

    func testDismissalBeforeStartAndWhileWaitingCannotRearmFromLateAck() throws {
        let rig = try Rig()
        let owner = rig.makeOwner()
        let id = UUID()
        owner.approve(id: id, whileCurrent: { rig.source })
        owner.cancel(id: id)
        XCTAssertThrowsError(try owner.start(id: id))
        let stream = try rig.start(owner, id: id)
        defer { withExtendedLifetime(stream) {} }
        owner.cancel(id: UUID())
        XCTAssertEqual(rig.writes.map(\.opcode), [139])
        owner.cancel(id: id)
        owner.cancel(id: id)
        rig.ack(owner, 1)
        XCTAssertEqual(rig.writes.map(\.opcode), [139, 124, 125, 139])
        rig.stopped(owner)
        XCTAssertEqual(owner.capability, .ready)
        XCTAssertEqual(rig.saves, 0)
    }

    func testOldCancellationCannotStopNextRecordingAndMissingOffAckKeepsLease() throws {
        let rig = try Rig()
        let owner = rig.makeOwner()
        let old = UUID()
        let first = try rig.start(owner, id: old)
        owner.cancel(id: old)
        rig.stopped(owner)
        let next = UUID()
        let second = try rig.start(owner, id: next)
        defer { withExtendedLifetime((first, second)) {} }
        owner.cancel(id: old)
        XCTAssertEqual(rig.writes.count, 5)
        rig.ack(owner, 5)
        rig.ack(owner, 6)
        rig.ack(owner, 8)
        owner.receive(frame(1, progress: 42))
        owner.cancel(id: next)
        rig.ack(owner, 9)
        rig.ack(owner, 11)
        rig.now += 10
        owner.tick()
        XCTAssertTrue(owner.blocksTransfer)
        XCTAssertThrowsError(try rig.start(owner, id: UUID()))
        XCTAssertEqual(rig.saves, 0)
    }

    func testSourceChangeWhileRecordingRequiresQuietAfterLastR17() throws {
        let rig = try Rig()
        let owner = rig.makeOwner()
        let stream = try rig.start(owner, id: UUID())
        defer { withExtendedLifetime(stream) {} }
        rig.started(owner)
        owner.receive(frame(1, progress: 42))
        rig.source = false
        owner.receive(frame(2, progress: 100))
        XCTAssertEqual(Array(rig.writes.suffix(3)), EcgControlPlan.cleanup)
        for number in 5...7 { rig.ack(owner, number) }
        rig.now = 9
        owner.receive(frame(3, progress: 100))
        rig.now = 10
        owner.tick()
        XCTAssertTrue(owner.blocksTransfer)
        rig.now = 19
        owner.tick()
        XCTAssertFalse(owner.blocksTransfer)
        XCTAssertEqual(rig.saves, 0)
    }

    func testRefusedPartialStartAttemptsAllOffAndReconnectOnlyRetriesCleanup() throws {
        let rig = try Rig()
        rig.refuse = 2
        let first = rig.makeOwner()
        let stream = try rig.start(first, id: UUID())
        defer { withExtendedLifetime(stream) {} }
        rig.ack(first, 1)
        XCTAssertEqual(rig.writes.map(\.opcode), [139, 125, 124, 125, 139])
        rig.ack(first, 3, status: 0)
        XCTAssertTrue(first.blocksTransfer)
        rig.connected = false
        first.reconcile()
        rig.generation += 1
        rig.connected = true
        let original = rig.peripheral
        rig.peripheral = UUID()
        XCTAssertFalse(rig.makeOwner().blocksTransfer)
        XCTAssertEqual(rig.writes.count, 5)
        rig.peripheral = original
        let resumed = rig.makeOwner()
        XCTAssertTrue(resumed.blocksTransfer)
        XCTAssertEqual(rig.writes.count, 8)
        rig.stopped(resumed)
        XCTAssertEqual(resumed.capability, .ready)
        XCTAssertFalse(rig.makeOwner().blocksTransfer)
    }

    func testCannotStartWithoutDurableStopMarker() throws {
        let rig = try Rig()
        let owner = rig.makeOwner()
        try FileManager.default.removeItem(at: rig.directory)
        XCTAssertThrowsError(try rig.start(owner, id: UUID()))
        XCTAssertTrue(rig.writes.isEmpty)
        XCTAssertFalse(owner.blocksTransfer)
    }

    func testStaleSequenceAndTimeoutNeverOpenReading() throws {
        let rig = try Rig()
        let owner = rig.makeOwner()
        let stream = try rig.start(owner, id: UUID())
        defer { withExtendedLifetime(stream) {} }
        owner.receive(puffinCommandFrame(cmd: 139, seq: 1, payload: [22, 1, 1], type: 36))
        owner.receive(frame(1, progress: 42))
        owner.receive(frame(2, progress: 100))
        XCTAssertEqual(rig.writes.count, 1)
        rig.now = 4
        owner.tick()
        rig.stopped(owner)
        XCTAssertEqual(rig.saves, 0)
        XCTAssertEqual(owner.capability, .ready)
    }

    func testSavedRequiresTerminalStoreAndStopProofWithGapPreserved() async throws {
        let rig = try Rig()
        let store = try await WhoopStore.inMemory()
        rig.store = store
        let owner = rig.makeOwner()
        let id = UUID()
        let stream = try rig.start(owner, id: id)
        rig.started(owner)
        owner.receive(frame(4, progress: 42, type: Whoop5Ecg.storedRecordType))
        var corrupt = frame(5, progress: 42)
        corrupt[12] ^= 1
        owner.receive(corrupt)
        owner.receive(frame(7, progress: 42))
        owner.receive(frame(9, progress: 100))
        owner.receive(frame(9, progress: 100))
        rig.stopped(owner)
        var events: [GooseScreens.ECGRead.Capture] = []
        for try await event in stream {
            if event == .saved { XCTAssertTrue(rig.flushed) }
            events.append(event)
        }
        XCTAssertEqual(events, [.waiting, .recording(seconds: 0, bpm: 63), .saved])
        XCTAssertEqual(rig.saves, 1)
        let rows = try await store.ecgReadings()
        let packets = try await store.ecgReadingPackets(id: id.uuidString)
        XCTAssertEqual(rows.map(\.averageHr), [61])
        XCTAssertEqual(rows.map(\.missingSegments), [1])
        XCTAssertEqual(packets.map(\.sequence), [7, 8, 9])
        XCTAssertEqual(packets.map(\.samples), [[1, -2], [], [1, -2]])
        XCTAssertNil(packets.first(where: \.isPlaceholder)?.strapSeconds)
    }

    func testRestartAndStoreFailureNeverPublishSaved() async throws {
        let rig = try Rig()
        let owner = rig.makeOwner()
        let stream = try rig.start(owner, id: UUID())
        rig.started(owner)
        owner.receive(frame(1, progress: 42))
        owner.receive(frame(2, progress: 43, flags: 8))
        XCTAssertEqual(Array(rig.writes.suffix(2)), EcgControlPlan.restart)
        rig.ack(owner, 6)
        owner.receive(frame(3, progress: 44))
        owner.receive(frame(4, progress: 100))
        rig.stopped(owner)
        var failed = false
        for try await event in stream {
            XCTAssertNotEqual(event, .saved)
            if case .failed = event { failed = true }
        }
        XCTAssertTrue(failed)
        XCTAssertEqual(rig.saves, 1)
    }
}
