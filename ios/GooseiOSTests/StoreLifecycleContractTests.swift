import Foundation
import GooseAppState
import GooseBiohack
import SQLite3
import StrandCore
import Testing
import WhoopProtocol
import WhoopStore
@testable import GooseiOS

struct StoreLifecycleContractTests {
    /// The ledger holds no reading. A file that is no ledger any more must not hold back a write or a sync.
    @Test func aSpoiledLedgerStopsNothing() async throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { for url in [file, file.appendingPathExtension("unreadable")] { try? FileManager.default.removeItem(at: url) } }
        try Data("half a fi".utf8).write(to: file)
        let ledger = GooseOffloadLedger { file }
        let mark = await ledger.willWrite(deviceId: "strap", clockEpoch: 0)
        await ledger.didWrite(mark)
        let waiting = try await ledger.dirtyEntries()
        #expect(mark != nil && waiting.count == 1)
        // Its place is under a file, so nothing can be written there at all: no note, and no error either.
        let nowhere = GooseOffloadLedger { file.appendingPathComponent("ledger.json") }
        #expect(await nowhere.willWrite(deviceId: "strap", clockEpoch: 0) == nil)
    }

    @Test func interruptedOffloadAndDirtyScoreSurviveReopen() async throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: file) }
        let ledger = GooseOffloadLedger { file }
        let key = try await ledger.key(deviceId: "strap", clockEpoch: 12)
        let session = UUID()
        try await ledger.begin(key, session: session, ackEnabled: false)
        let revision = try await ledger.prepareDataWrite(key)
        try await ledger.dataCommitted(key, revision: revision)
        // The process can be killed before the link callback gets a chance to persist the interruption.
        let reopened = GooseOffloadLedger { file }
        #expect(try await reopened.entry(for: key).offloadState == .inProgress)
        try await reopened.finish(key, session: session, terminal: false)
        let afterDisconnect = GooseOffloadLedger { file }
        let interrupted = try await afterDisconnect.entry(for: key)
        #expect(interrupted.offloadState == .interruptedGap)
        #expect(interrupted.lastDurableDataRevision == revision)
        #expect(interrupted.lastScoredRevision == 0)
        #expect(interrupted.needsScore)
        try await afterDisconnect.finish(key, session: session, terminal: true)
        #expect(try await afterDisconnect.entry(for: key).offloadState == .interruptedGap)
        let resumed = UUID()
        try await afterDisconnect.begin(key, session: resumed, ackEnabled: false)
        try await afterDisconnect.finish(key, session: resumed, terminal: true)
        #expect(try await afterDisconnect.entry(for: key).freshness == .peekOnly)
        let unresolvedWrite = try await afterDisconnect.prepareDataWrite(key)
        try await afterDisconnect.scored(key, through: revision)
        #expect(try await afterDisconnect.entry(for: key).needsScore)
        #expect(try await afterDisconnect.entry(for: key).pendingDataRevision == unresolvedWrite)
    }

    @Test func storeOpenAndReadFailuresDoNotLookEmpty() async throws {
        let locked = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { throw CocoaError(.fileReadNoPermission) },
                                           openBiohack: { try SqliteBiohackStore(path: nil, zone: .utc, clock: { 0 }) })
        guard case .lockedOrUnavailable = await locked.resolvedDataPresence() else {
            Issue.record("An unreadable store looked empty")
            return
        }
        let scratchDir = FileManager.default.temporaryDirectory.appendingPathComponent("lifecycle-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: scratchDir, withIntermediateDirectories: true)
        let opened = try await WhoopStore(path: scratchDir.appendingPathComponent("whoop.sqlite").path)
        defer {
            try? opened.close()
            try? FileManager.default.removeItem(at: scratchDir)
        }
        let empty = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { opened },
                                          openBiohack: { try SqliteBiohackStore(path: nil, zone: .utc, clock: { 0 }) })
        #expect(await empty.resolvedDataPresence() == .empty)
        do {
            var db: OpaquePointer?
            let openRc = sqlite3_open_v2(opened.databasePath, &db, SQLITE_OPEN_READWRITE, nil)
            defer { if let db { _ = sqlite3_close_v2(db) } }
            guard openRc == SQLITE_OK, let db else { throw GooseStoreError.unavailable }
            _ = sqlite3_busy_timeout(db, 5_000)
            guard sqlite3_exec(db, "DROP TABLE foodLogEntry;", nil, nil, nil) == SQLITE_OK else {
                throw GooseStoreError.rejected
            }
        }
        guard case .lockedOrUnavailable = await empty.resolvedDataPresence() else {
            Issue.record("A failed query looked empty")
            return
        }
    }

    @MainActor @Test func aRestoreInvalidatesAnAlreadyAdmittedGeneration() async throws {
        let admission = GooseWriterAdmission()
        let token = try await admission.withWriter(.scoring) { $0 }
        try await admission.withRestore { _ in }
        #expect(!admission.isCurrent(token) && admission.acceptsLiveWork)
        await #expect(throws: GooseWriterAdmission.Refusal.stale) {
            try await admission.withWriter(.scoring, expected: token) { _ in Issue.record("A prior session wrote") }
        }
    }

    @MainActor @Test func freshLaunchDoesNotBootstrapBluetooth() {
        #expect(!GooseAppDelegate.shouldBootstrap(restorationIDs: nil, hasPairedStrap: false))
        #expect(!GooseAppDelegate.shouldBootstrap(restorationIDs: ["foreign.central"], hasPairedStrap: false))
        #expect(GooseAppDelegate.shouldBootstrap(restorationIDs: [BLEManager.restoreID], hasPairedStrap: false))
        #expect(GooseAppDelegate.shouldBootstrap(restorationIDs: nil, hasPairedStrap: true))
    }

    @Test func todayAndWidgetUseTheSameSlotDespiteAnUnlinkedUsual() async throws {
        let now: Int64 = 1_800_014_400
        let zone = PkZone.utc
        let store = try SqliteBiohackStore(path: nil, zone: zone, clock: { now })
        let schedule = try DoseSchedule(id: "coffee", compoundId: "caffeine", startEpochSec: now - 7 * 86_400,
                                        steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(50, .mg),
                                                              intervalHours: 168, durationDays: 365)])
        try await store.upsertSchedule(schedule)
        let usual = try DoseEvent("usual", "caffeine", "Caffeine", 100, now, 5, sourceKind: .manual)
        try await store.logDose(usual)
        let widget = try await DoseDueSlots.resolve(store: store, nowSec: now, zone: .timeZone(.gmt))
        let day = DoseDueSlots.logicalDay(nowSec: now, zone: zone)
        let today = GooseScheduleSlots.pending(day: day, zone: zone, schedules: [GooseScheduleRecord(schedule)],
                                              doses: [GooseLiveInputs.dose(usual)])
        let widgetSlot = try #require(widget.takeable)
        let todaySlot = try #require(today.first)
        #expect(widgetSlot.slotKey == todaySlot.slotKey)
        #expect(widgetSlot.quantity.amount == 50 && todaySlot.doseAmount == 50)
        #expect(widgetSlot.sameCompoundTakenTodayMg == 100 && todaySlot.sameCompoundTakenTodayMg == 100)
    }
}


private actor RepairSignal {
    private var fired = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func wait() async {
        if !fired { await withCheckedContinuation { waiters.append($0) } }
    }

    func fire() {
        fired = true
        for waiter in waiters { waiter.resume() }
        waiters.removeAll()
    }
}

private final class RepairStorePair: @unchecked Sendable {
    private let lock = NSLock()
    private let directory: URL
    private var opensStorage = 0

    init(directory: URL) { self.directory = directory }
    var biohackOpens: Int { lock.withLock { opensStorage } }

    func swap() throws {
        for kind in ["biohack", "whoop"] {
            let original = directory.appendingPathComponent("\(kind)-original.sqlite")
            let restored = directory.appendingPathComponent("\(kind)-restored.sqlite")
            try FileManager.default.moveItem(at: original, to: directory.appendingPathComponent("\(kind)-backup.sqlite"))
            try FileManager.default.moveItem(at: restored, to: original)
        }
    }

    func openBiohack() throws -> SqliteBiohackStore {
        lock.withLock { opensStorage += 1 }
        return try biohack("original")
    }

    func openWhoop() async throws -> WhoopStore {
        try await whoop("original")
    }

    private func biohack(_ version: String) throws -> SqliteBiohackStore {
        try SqliteBiohackStore(path: directory.appendingPathComponent("biohack-\(version).sqlite").path, zone: .utc, clock: { 0 })
    }

    private func whoop(_ version: String) async throws -> WhoopStore {
        try await WhoopStore(path: directory.appendingPathComponent("whoop-\(version).sqlite").path)
    }

    func seed() async throws {
        for version in ["original", "restored"] {
            let doses = try biohack(version)
            try await doses.logDose(DoseEvent(version, "caffeine", "Caffeine", 50, 1, 5))
            try await doses.close()
            let strap = try await whoop(version)
            try await strap.upsertDevice(id: "probe", mac: nil, name: version)
            try await strap.checkpointWAL()
            try strap.close()
        }
    }
}


private enum RetireFault: String, Error, CaseIterable, Sendable {
    case checkpoint, registryClose, biohackClose
}

private final class FailRetirementOnce: @unchecked Sendable {
    private let lock = NSLock()
    private var remaining: RetireFault?

    init(_ stage: RetireFault) { remaining = stage }

    func check(_ stage: RetireFault) throws {
        try lock.withLock {
            if remaining == stage {
                remaining = nil
                throw stage
            }
        }
    }
}

extension StoreLifecycleContractTests {
    @Test(arguments: RetireFault.allCases)
    fileprivate func restoreRetryClosesRetiringPoolsBeforeSwap(failure: RetireFault) async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let pair = RepairStorePair(directory: directory)
        try await pair.seed()
        let fault = FailRetirementOnce(failure)
        let handle = GooseWhoopStoreHandle(checkpoint: {
            try fault.check(.checkpoint)
            try await $0.checkpointWAL()
        }, closeRegistry: {
            try fault.check(.registryClose)
            try $0.close()
        }, open: { try await pair.openWhoop() })
        let ledger = GooseOffloadLedger { directory.appendingPathComponent("ledger.json") }
        let coordinator = GooseStoreCoordinator(whoopHandle: handle, openBiohack: { try pair.openBiohack() },
                                                offloadLedger: ledger, closeBiohack: {
            try fault.check(.biohackClose)
            try await $0.close()
        })
        let (oldStrap, oldBiohack) = try await coordinator.withBothStores { whoop, biohack, _ in (whoop, biohack) }
        await #expect(throws: failure) {
            try await coordinator.quiesceAndReopenForRestore {
                Issue.record("Swap started despite a close failure")
            }
        }
        // The fault fired before the real close. The retained reference must still read its old file.
        if failure == .biohackClose {
            #expect(try await oldBiohack.listAllDoses().map(\.id) == ["original"])
        } else {
            #expect(try await oldStrap.deviceRowForTest(id: "probe")?.name == "original")
        }
        await #expect(throws: GooseWriterAdmission.Refusal.restoring) { try await handle.store() }
        try await coordinator.quiesceAndReopenForRestore {
            // These are file-backed GRDB pools. A read on either closed pool throws even while
            // this test retains its strong reference. Check before any file is moved.
            await #expect(throws: (any Error).self) { try await oldStrap.tableNames() }
            await #expect(throws: (any Error).self) { try await oldBiohack.listAllDoses() }
            try pair.swap()
        }
        let names = try await coordinator.withBothStores { whoop, biohack, _ in
            (try await whoop.deviceRowForTest(id: "probe")?.name, try await biohack.listAllDoses().map(\.id))
        }
        #expect(names.0 == "restored")
        #expect(names.1 == ["restored"])
    }
}

extension StoreLifecycleContractTests {
    @Test func noPageCanOpenTheJournalDuringARestore() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let pair = RepairStorePair(directory: directory)
        try await pair.seed()
        let handle = GooseWhoopStoreHandle { try await pair.openWhoop() }
        let coordinator = GooseStoreCoordinator(whoopHandle: handle, openBiohack: { try pair.openBiohack() },
                                                offloadLedger: GooseOffloadLedger { directory.appendingPathComponent("ledger.json") })
        let before = try await coordinator.withBothStores { whoop, doses, _ in
            let ids = try await doses.listAllDoses().map(\.id)
            let strap = try await whoop.deviceRowForTest(id: "probe")
            #expect(ids == ["original"])
            #expect(strap?.name == "original")
            return (whoop, doses)
        }
        let paused = RepairSignal()
        let resume = RepairSignal()
        let restore = Task {
            try await coordinator.quiesceAndReopenForRestore {
                await paused.fire()
                await resume.wait()
                try pair.swap()
            }
        }
        await paused.wait()
        do {
            _ = try await coordinator.liveBundle(timeZone: .gmt)
            Issue.record("A page was read during the swap")
        } catch {
            #expect(error as? GooseWriterAdmission.Refusal == .restoring)
        }
        await #expect(throws: GooseWriterAdmission.Refusal.restoring) { try await handle.store() }
        #expect(pair.biohackOpens == 1)
        await resume.fire()
        try await restore.value
        let after = try await coordinator.withBothStores { whoop, doses, _ in
            let ids = try await doses.listAllDoses().map(\.id)
            let strap = try await whoop.deviceRowForTest(id: "probe")
            #expect(ids == ["restored"])
            #expect(strap?.name == "restored")
            return (whoop, doses)
        }
        #expect(after.0 !== before.0)
        #expect(after.1 !== before.1)
        #expect(pair.biohackOpens == 2)
    }

    @MainActor @Test(arguments: [false, true])
    func nestedAdmissionReturnsWhileTheOuterLeaseIsHeld(restoring: Bool) async throws {
        let admission = GooseWriterAdmission()
        let inner = try await admission.withWriter(.liveRead) { _ in
            let result = AsyncStream<String>.makeStream()
            let nested = Task {
                do {
                    if restoring { try await admission.withRestore { _ in } }
                    else { try await admission.withWriter(.liveRead) { _ in } }
                    result.continuation.yield("admitted")
                } catch {
                    result.continuation.yield(String(describing: error))
                }
            }
            let timeout = Task {
                try? await Task.sleep(for: .milliseconds(200))
                result.continuation.yield("timed out")
            }
            var values = result.stream.makeAsyncIterator()
            let first = await values.next()
            timeout.cancel()
            return (nested, first)
        }
        await inner.0.value
        #expect(inner.1 == "reentrant")
    }

    enum AckDisposition: String, Sendable { case refused, pending, failed, confirmed }

    @MainActor @Test(arguments: [
        ([], AckDisposition.confirmed),
        ([0], .confirmed),
        ([0, 8], .confirmed),
        ([8], .refused),
        ([8], .pending),
        ([8], .failed),
        ([8], .confirmed),
    ] as [([Int], AckDisposition)])
    func onlyCompleteAcknowledgedCoverageAdvancesSync(endWidths: [Int], disposition: AckDisposition) async throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: file) }
        let ledger = GooseOffloadLedger { file }
        let key = try await ledger.key(deviceId: "strap", clockEpoch: 0)
        let session = UUID()
        let store = try await WhoopStore.inMemory()
        var ackAttempts = 0
        var coverage = GooseHistoryAckCoverage()
        var writes = GooseCommandWriteReceipts()
        let backfiller = Backfiller(store: store, deviceId: "strap", ackTrim: { _, _ in
            ackAttempts += 1
            if disposition != .refused {
                // A preceding ordinary command must never count as a history write.
                writes.enqueue()
                writes.enqueue(historySession: session)
                coverage.queuedAcknowledgement()
            }
        })
        try await ledger.begin(key, session: session, ackEnabled: true)
        backfiller.begin(family: .whoop5)
        let token: [UInt8] = [0x18, 0xD2, 0, 0, 0x89, 0xab, 0xcd, 0xef]
        for width in endWidths {
            let end = Self.puffinHistoryMetadata(kind: 2, token: Array(token.prefix(width)))
            _ = coverage.observe(end, parsed: parseFrame(end, family: .whoop5), family: .whoop5)
            await backfiller.ingest(end)
        }
        #expect(ackAttempts == (endWidths == [8] ? 1 : 0))
        #expect(!backfiller.persistStalled)
        #expect(writes.complete() == nil)
        if disposition == .confirmed || disposition == .failed, writes.complete() == session {
            coverage.completedAcknowledgement(success: disposition == .confirmed)
        }

        let complete = Self.puffinHistoryMetadata(kind: 3)
        let terminal = coverage.observe(complete, parsed: parseFrame(complete, family: .whoop5), family: .whoop5)
        await backfiller.ingest(complete)
        #expect(terminal == .complete)
        try await ledger.finish(key, session: session, terminal: terminal == .complete, coverage: coverage)

        let reopened = GooseOffloadLedger { file }
        let entry = try await reopened.entry(for: key)
        let drained = (endWidths.isEmpty || endWidths == [8]) && disposition == .confirmed
        #expect(entry.ackCoverage?.endsSeen == endWidths.count)
        #expect(entry.ackCoverage?.sawShortEnd == endWidths.contains(0))
        #expect(entry.freshness == (drained ? .drained : .interruptedGap))
    }

    private static func puffinHistoryMetadata(kind: UInt8, token: [UInt8] = []) -> [UInt8] {
        func littleEndian(_ value: UInt32) -> [UInt8] {
            (0..<4).map { UInt8(truncatingIfNeeded: value >> ($0 * 8)) }
        }
        let inner = [UInt8(49), 0, kind] + littleEndian(1_760_000_000) + Array(repeating: UInt8(0), count: 6) + token
        let prefix: [UInt8] = [0xAA, 1, UInt8(inner.count + 4), 0, 1, 0]
        let crc = crc16Modbus(prefix)
        return prefix + [UInt8(truncatingIfNeeded: crc), UInt8(crc >> 8)] + inner + littleEndian(crc32(inner))
    }

}
