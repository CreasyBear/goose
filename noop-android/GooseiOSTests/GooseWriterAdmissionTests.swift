import GooseAppState
import WhoopStore
import Foundation
import Testing
@testable import GooseiOS

@Suite(.serialized)
struct GooseWriterAdmissionTests {
    enum CommitFailure: Error { case injected }

    @Test func failedCommitPreservesDirtyDebtInMemoryAndOnDisk() async throws {
        let scratch = try GooseBackupExportTests.Scratch()
        let target = try GooseBackupExportTests.Scratch()
        try await GooseImportServiceTests.seed(scratch, id: "old")
        try await GooseImportServiceTests.seed(target, id: "new")
        let paths = Self.paths(scratch)
        let prepared = Self.paths(target)
        let ledgerFile = scratch.root.appendingPathComponent("revision.json")
        let ledger = GooseOffloadLedger { ledgerFile }
        let key = try await ledger.key(deviceId: "strap", clockEpoch: 1)
        let dirty = try await ledger.prepareDataWrite(key)
        try await ledger.dataCommitted(key, revision: dirty)
        let coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle {
            try await WhoopStore(path: scratch.corePath)
        }, openBiohack: { try scratch.journal() }, offloadLedger: ledger)
        _ = try await GooseImportServiceTests.pair(coordinator)
        await #expect(throws: CommitFailure.injected) {
            try await coordinator.quiesceAndReopenForRestore(lockDirectory: scratch.root,
                rollback: { try GooseArchiveRestore.recover(paths) },
                commit: { throw CommitFailure.injected }) {
                    try GooseArchiveRestore.swap(prepared, into: paths) {}
                }
        }
        let oldPair = try await GooseImportServiceTests.pair(coordinator)
        #expect(oldPair.0 == ["old"])
        #expect(oldPair.1 == ["old"])
        #expect(try await ledger.dirtyEntries().map(\.key) == [key])
        let fresh = GooseOffloadLedger { ledgerFile }
        #expect(try await fresh.dirtyEntries().map(\.key) == [key])
        try await fresh.scored(key, through: dirty)
        #expect(try await fresh.dirtyEntries().isEmpty)
    }

    @Test func separateWidgetDescriptorCannotOpenDuringRestore() async throws {
        let s = try GooseBackupExportTests.Scratch()
        let exclusive = try GooseStoreFileLock(directory: s.root, exclusive: true)
        #expect(throws: (any Error).self) { try GooseStoreFileLock(directory: s.root, exclusive: false) }
        withExtendedLifetime(exclusive) {}
    }

    private static func paths(_ s: GooseBackupExportTests.Scratch) -> GooseArchiveRestore.Paths {
        GooseArchiveRestore.Paths(core: URL(fileURLWithPath: s.corePath), journal: URL(fileURLWithPath: s.journalPath))
    }

    enum StopAfter: CaseIterable { case core, pair, revision, committed }

    @Test(arguments: StopAfter.allCases)
    func recoveryKeepsDebtWithThePairItBelongsTo(_ phase: StopAfter) async throws {
        let old = try GooseBackupExportTests.Scratch()
        let new = try GooseBackupExportTests.Scratch()
        try await GooseImportServiceTests.seed(old, id: "old")
        try await GooseImportServiceTests.seed(new, id: "new")
        let ledgerFile = old.root.appendingPathComponent("revision.json")
        let ledger = GooseOffloadLedger { ledgerFile }
        let key = try await ledger.key(deviceId: "strap", clockEpoch: 1)
        _ = try await ledger.prepareDataWrite(key)
        let revision = try await ledger.prepareRestoreRevision()
        let paths = Self.paths(old)
        do {
            let lock = try GooseStoreFileLock(directory: old.root, exclusive: true)
            defer { withExtendedLifetime(lock) {} }
            if phase == .core {
                #expect(throws: GooseImportServiceTests.RestoreFault.afterCore) {
                    try GooseArchiveRestore.swap(Self.paths(new), into: paths, revision: revision) {
                        throw GooseImportServiceTests.RestoreFault.afterCore
                    }
                }
            } else {
                try GooseArchiveRestore.swap(Self.paths(new), into: paths, revision: revision) {}
            }
            if phase == .revision || phase == .committed {
                try await ledger.applyRestoreRevision(revision, committed: true)
                #expect(try await ledger.dirtyEntries().isEmpty)
            }
            if phase == .committed { try GooseArchiveRestore.commit(paths) }
        }
        if phase != .committed {
            #expect(throws: (any Error).self) { try GooseStoreFileLock(directory: old.root, exclusive: false) }
        }
        GooseArchiveRestore.takenBackWasRead()
        try GooseArchiveRestore.recoverBeforeOpen(paths)
        #expect(GooseArchiveRestore.wasTakenBack() == (phase != .committed))
        GooseArchiveRestore.takenBackWasRead()
        let result = try await GooseImportServiceTests.pair(GooseImportServiceTests.coordinator(old))
        let committed = phase == .committed
        let ids = committed ? ["new"] : ["old"]
        #expect(result.0 == ids)
        #expect(result.1 == ids)
        let fresh = GooseOffloadLedger { ledgerFile }
        let debt = committed ? [] : [key]
        #expect(try await ledger.dirtyEntries().map(\.key) == debt)
        #expect(try await fresh.dirtyEntries().map(\.key) == debt)
        let reopenedKey = try await fresh.key(deviceId: "strap", clockEpoch: 1)
        #expect(reopenedKey.storeRevision == (committed ? revision.intendedStoreRevision : revision.priorStoreRevision))
        _ = try GooseStoreFileLock(directory: old.root, exclusive: false)
    }

    @Test func admittedAccessRecoversAfterASinglePreSwapCloseError() async throws {
        let scratch = try GooseBackupExportTests.Scratch()
        try await GooseImportServiceTests.seed(scratch, id: "old")
        let fault = scratch.root.appendingPathComponent("fail-once")
        try Data().write(to: fault)
        let coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle {
            try await WhoopStore(path: scratch.corePath)
        }, openBiohack: { try scratch.journal() }, offloadLedger: GooseOffloadLedger {
            scratch.root.appendingPathComponent("revision.json")
        }, closeBiohack: { store in
            if FileManager.default.fileExists(atPath: fault.path) {
                try FileManager.default.removeItem(at: fault)
                throw CommitFailure.injected
            }
            try await store.close()
        })
        _ = try await GooseImportServiceTests.pair(coordinator)
        await #expect(throws: CommitFailure.injected) {
            try await coordinator.quiesceAndReopenForRestore {
                Issue.record("A pool close failure must prevent swap")
            }
        }
        let reopened = try await GooseImportServiceTests.pair(coordinator)
        #expect(reopened.0 == ["old"])
        #expect(reopened.1 == ["old"])
    }

    /// The sample's pair is written to and thrown away while a save of the user's is under way. The save lands, and only the user's
    /// pages hear of it (SHELL-004, SHELL-009).
    @MainActor @Test func aSecondPairOfStoresStopsNothingInTheFirst() async throws {
        let mine = try GooseBackupExportTests.Scratch(), theirs = try GooseBackupExportTests.Scratch()
        let coordinator = GooseImportServiceTests.coordinator(mine)
        let revisions = GooseStoreRevisions()
        let sample = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: theirs.corePath) }, openBiohack: { try theirs.journal() },
            offloadLedger: GooseOffloadLedger { theirs.root.appendingPathComponent("revision.json") },
            admission: GooseWriterAdmission(), revisions: revisions)
        let entered = AsyncStream<Void>.makeStream(), resume = AsyncStream<Void>.makeStream()
        defer { resume.continuation.finish() }
        let write = Task {
            try await coordinator.withJournal(.liveJournal) { journal, generation in
                entered.continuation.yield(())
                for await _ in resume.stream { break }
                let dose = try GooseBackupExportTests.dose("mine", "caffeine", 50, .mg, at: 1_793_694_600)
                try await journal.logDose(dose)
                await coordinator.onStoreCommitted(generation: generation)
                return dose.id
            }
        }
        var inside = entered.stream.makeAsyncIterator()
        try #require(await inside.next() != nil)

        let dose = GooseDoseRecord(id: "theirs", compoundId: "caffeine", amount: 50, unit: .mg, takenAtEpochSec: 1_793_694_600)
        #expect(try await sample.log(dose) == "theirs")
        #expect(revisions.revision == 1)
        try await sample.closeForGood()
        await #expect(throws: GooseWriterAdmission.Refusal.restoring) { try await sample.log(dose) }

        resume.continuation.yield(())
        #expect(try await write.value == "mine")
        #expect(try await GooseImportServiceTests.pair(coordinator).1 == ["mine"])
        #expect(revisions.revision == 1)
    }

    @MainActor @Test(arguments: [false, true])
    func aRestoreAskedForBeforePersistenceRefusesTheDoseOrMeal(food: Bool) async throws {
        let scratch = try GooseBackupExportTests.Scratch()
        let openerReached = AsyncStream<Void>.makeStream()
        let resume = DispatchSemaphore(value: 0)
        let pause: @Sendable () throws -> Void = {
            guard case .enqueued = openerReached.continuation.yield(()) else { return }
            openerReached.continuation.finish()
            guard resume.wait(timeout: .now() + 5) == .success else { throw CommitFailure.injected }
        }
        let admission = GooseWriterAdmission()
        let coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle {
            if food { try pause() }
            return try await WhoopStore(path: scratch.corePath)
        }, openBiohack: {
            if !food { try pause() }
            return try scratch.journal()
        }, admission: admission, revisions: GooseStoreRevisions())
        let write = Task {
            defer { openerReached.continuation.finish() }
            let instant: Int64 = 1_793_694_600
            if food {
                let meal = GooseFoodEntry(id: "race", loggedAtEpochSec: instant, name: "Meal", kcal: 50,
                                          proteinG: 0, carbsG: 0, fatG: 0)
                try await coordinator.logFood(meal)
            } else {
                let dose = GooseDoseRecord(id: "race", compoundId: "caffeine", amount: 50, unit: .mg, takenAtEpochSec: instant)
                _ = try await coordinator.log(dose)
            }
        }
        var opened = openerReached.stream.makeAsyncIterator()
        try #require(await opened.next() != nil)
        let restore = Task { try await admission.withRestore { _ in } }
        while admission.acceptsLiveWork { await Task.yield() }
        resume.signal()
        await #expect(throws: GooseWriterAdmission.Refusal.stale) { try await write.value }
        try await restore.value
        let counts = try await coordinator.withBothStores { core, journal, _ in
            (try await core.foodLogEntries(from: "0001-01-01", to: "9999-12-31").count,
             try await journal.listAllDoses().count)
        }
        #expect(counts.0 == 0)
        #expect(counts.1 == 0)
    }
}
