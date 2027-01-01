import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import StrandAnalytics
import StrandCore
import WhoopStore

extension GooseClock.Snapshot {
    var calendarDate: PkLocalDate { PkLocalDate(epochSec: epochSeconds, zone: .timeZone(zone)) }
    var logicalDate: PkLocalDate { DoseDueSlots.logicalDay(nowSec: epochSeconds, zone: .timeZone(zone)) }
    var calendar: Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar
    }
}

/// What a delete of a meal did.
struct GooseMealDeletion: Sendable {
    var found: Bool
    var removal: MealRemoval?
    /// Said when the meal is gone and nothing can bring its doses back.
    var noUndo: String?
}

/// An Undo the core refused because something newer is in the way, in the core's words.
struct GooseNotUndone: LocalizedError {
    let words: String
    var errorDescription: String? { words }
}

/// The one place Goose touches its databases, off the main actor (`ios-metal-ble-sidestore` §2). One of these holds one pair of
/// stores: the user's, which is `goose_biohack.sqlite` in the App Group store directory and the shared strap pool, or the
/// sample person's, on files of their own (`GooseSampleSession`). Both go through the same functions, and neither knows which
/// it is.
actor GooseStoreCoordinator {
    static let biohackFileName = WidgetSnapshot.biohackFileName

    private var biohack: SqliteBiohackStore?
    /// Exact container that backed `biohack` when it was opened, so write-intent persistence and post-write marker
    /// reconciliation always target and inspect that same store.
    private var openedJournalContainer: ResolvedJournalContainer?
    private var inLiveWrite = false
    private var liveWriteMutatedJournal = false
    /// Why the dose journal does not open. Every read and save hears the same until `openJournal` asks the file again.
    private var journalShut: JournalShutReason?
    /// A restore has the journal's file in hand, and nothing may open it.
    private var journalIsMoving = false
    private var storesQuiesced = false
    private var preSwapCloseFailed = false
    private var uncertainRestoreReconciler: (@Sendable () async throws -> Void)?
    private var uncertainCommitNotice: (@MainActor @Sendable () -> Void)?
    private var poolRecovery: Task<Void, any Error>?
    var historicalNightsCache: (at: Date, zone: TimeZone, generation: UInt64, revision: UInt64, nights: [PhaseLockNight])?
    private var retiringBiohack: SqliteBiohackStore?
    private weak var preRestoreBiohack: SqliteBiohackStore?
    private let whoopOverride: GooseWhoopStoreHandle?
    private var whoopHandle: GooseWhoopStoreHandle { whoopOverride ?? .shared }
    private let openBiohack: @Sendable () throws -> (store: SqliteBiohackStore, container: ResolvedJournalContainer?)
    private let closeBiohack: @Sendable (SqliteBiohackStore) async throws -> Void
    private let offloadLedger: GooseOffloadLedger
    private let ownAdmission: GooseWriterAdmission?
    private let ownRevisions: GooseStoreRevisions?
    /// The clock the journal was opened with. Every write is stamped by it, and what can still be undone is asked by it.
    nonisolated let sessionClock: GooseClock
    nonisolated let defaultJournal: Bool
    nonisolated let containerEnvironment: JournalContainerEnvironment?
    nonisolated let rrOutput = GooseRROutputSession()
    nonisolated func clock() -> Date { sessionClock.commitInstant() }
    /// The wake time the user of these stores chose, for the bedtime they plan. Nil for the sample person and in a test.
    nonisolated let chosenWakeMinute: @Sendable () -> Int?
    /// The sleep target percentage the user chose on the live planner (defaults to `UserDefaults.standard`).
    nonisolated let chosenSleepTarget: @Sendable () -> SleepTarget
    private var serial = 0
    /// Names these two stores, on every page that was read from them (`GooseSnapshotBundle.storesId`). Any actor may read it: it is
    /// set before anyone holds the coordinator and never changes, so there is nothing here for the actor to guard.
    nonisolated let id = UUID()

    /// The gate of these two stores, and the count of their commits. The user's are the shared ones.
    @MainActor var admission: GooseWriterAdmission { ownAdmission ?? .shared }
    @MainActor var revisions: GooseStoreRevisions { ownRevisions ?? .shared }

    init(whoopHandle: GooseWhoopStoreHandle? = nil,
         openBiohack: (@Sendable () throws -> SqliteBiohackStore)? = nil,
         offloadLedger: GooseOffloadLedger = .shared,
         admission: GooseWriterAdmission? = nil, revisions: GooseStoreRevisions? = nil,
         clock: (@Sendable () -> Date)? = nil, sessionClock: GooseClock = .live(),
         chosenWakeMinute: @escaping @Sendable () -> Int? = { nil },
         chosenSleepTarget: @escaping @Sendable () -> SleepTarget = { SleepTarget.chosen() },
         closeBiohack: @escaping @Sendable (SqliteBiohackStore) async throws -> Void = { try $0.close() }) {
        defaultJournal = openBiohack == nil
        containerEnvironment = openBiohack == nil ? .live : nil
        self.whoopOverride = whoopHandle
        let time = clock.map {
            GooseClock(now: $0, zone: { GooseClock.defaultHostZone(at: $0) }, source: .fixed, sessionRevision: 0, mode: .live)
        } ?? sessionClock
        self.sessionClock = time
        if let customOpen = openBiohack {
            self.openBiohack = { (try customOpen(), nil) }
        } else {
            self.openBiohack = { try GooseStoreCoordinator.openDefaultBiohack(clock: time) }
        }
        self.offloadLedger = offloadLedger
        ownAdmission = admission
        ownRevisions = revisions
        self.chosenWakeMinute = chosenWakeMinute
        self.chosenSleepTarget = chosenSleepTarget
        self.closeBiohack = closeBiohack
    }

    /// Test-injectable container coordinator exercising the live 5-case private/App-Group container state machine on isolated
    /// scratch directories without touching real Application Support or global widget sessions.
    init(containerEnvironment: JournalContainerEnvironment,
         whoopHandle: GooseWhoopStoreHandle? = nil,
         offloadLedger: GooseOffloadLedger = .shared,
         admission: GooseWriterAdmission? = nil, revisions: GooseStoreRevisions? = nil,
         clock: (@Sendable () -> Date)? = nil, sessionClock: GooseClock = .live(),
         chosenWakeMinute: @escaping @Sendable () -> Int? = { nil },
         chosenSleepTarget: @escaping @Sendable () -> SleepTarget = { SleepTarget.chosen() },
         closeBiohack: @escaping @Sendable (SqliteBiohackStore) async throws -> Void = { try $0.close() }) {
        defaultJournal = false
        self.containerEnvironment = containerEnvironment
        self.whoopOverride = whoopHandle
        let time = clock.map {
            GooseClock(now: $0, zone: { GooseClock.defaultHostZone(at: $0) }, source: .fixed, sessionRevision: 0, mode: .live)
        } ?? sessionClock
        self.sessionClock = time
        self.openBiohack = {
            try GooseStoreCoordinator.openContainerBiohack(in: containerEnvironment, recoverArchives: false, clock: time)
        }
        self.offloadLedger = offloadLedger
        ownAdmission = admission
        ownRevisions = revisions
        self.chosenWakeMinute = chosenWakeMinute
        self.chosenSleepTarget = chosenSleepTarget
        self.closeBiohack = closeBiohack
    }

    /// Why nobody's store refuses: there is nothing behind it to open.
    struct NobodysStore: Error, CustomStringConvertible {
        public var description: String { "there is no store to open" }
    }

    /// The store of a golden-fixture launch, and of the moment in which sample data opens: it opens nothing, and refuses rather
    /// than quietly opening a database if a screen ever asks it for one. The ordinary launch store is an `@autoclosure` that
    /// is not evaluated at all on a fixture launch, so neither path reaches the file system.
    nonisolated static var inert: GooseStoreCoordinator {
        GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle(open: { throw NobodysStore() }),
                              openBiohack: { throw NobodysStore() })
    }

    enum StoreReadStatus: Equatable, Sendable {
        case available(hasData: Bool)
        case lockedOrUnavailable(String)
        case journalShut(JournalHold)
        case empty
    }

    /// The strap's store: nights, scores, workouts and meals. It goes on while the dose journal does not open.
    func withStrapStore<T: Sendable>(_ purpose: GooseWriterAdmission.Purpose = .liveRead,
                                     _ body: @Sendable (WhoopStore, UInt64) async throws -> T) async throws -> T {
        try await admitted(purpose) { generation in
            let whoop = try await self.requireStrapStore()
            try await self.validateWrite(generation)
            return try await body(whoop, generation)
        }
    }

    /// The dose journal: doses, schedules, vials, presets and trials.
    func withJournal<T: Sendable>(_ purpose: GooseWriterAdmission.Purpose = .liveRead,
                                  _ body: @Sendable (SqliteBiohackStore, UInt64) async throws -> T) async throws -> T {
        try await admitted(purpose) { generation in
            let journal = try await self.requireBiohackStore()
            try await self.validateWrite(generation)
            if Self.purposeMayMutateJournal(purpose) {
                return try await self.performGuardedJournalMutation {
                    try await body(journal, generation)
                }
            }
            return try await body(journal, generation)
        }
    }

    /// Only for what is made of the two together: while either does not open, this does not run.
    func withBothStores<T: Sendable>(_ purpose: GooseWriterAdmission.Purpose = .liveRead,
                                     _ body: @Sendable (WhoopStore, SqliteBiohackStore, UInt64) async throws -> T) async throws -> T {
        try await admitted(purpose) { generation in
            let whoop = try await self.requireStrapStore()
            let journal = try await self.requireBiohackStore()
            try await self.validateWrite(generation)
            if Self.purposeMayMutateJournal(purpose) {
                return try await self.performGuardedJournalMutation {
                    try await body(whoop, journal, generation)
                }
            }
            return try await body(whoop, journal, generation)
        }
    }

    private nonisolated static func purposeMayMutateJournal(_ purpose: GooseWriterAdmission.Purpose) -> Bool {
        switch purpose {
        case .liveJournal, .archiveImport: true
        case .liveRead, .archiveExport, .strap, .scoring, .healthKit: false
        }
    }

    private func admitted<T: Sendable>(_ purpose: GooseWriterAdmission.Purpose,
                                       _ body: @Sendable (UInt64) async throws -> T) async throws -> T {
        try await admission.withSendableWriter(purpose) { generation in
            try await self.resumeAfterPreSwapCloseFailure()
            let result = try await body(generation)
            switch purpose {
            case .liveRead, .archiveExport:
                guard await self.admission.isCurrent(generation) else { throw GooseWriterAdmission.Refusal.stale }
            case .strap, .scoring, .healthKit, .archiveImport, .liveJournal:
                break
            }
            return result
        }
    }

    func storeCommits() async -> AsyncStream<UInt64> { await revisions.commits() }

    func onStoreCommitted(generation: UInt64) async {
        await MainActor.run {
            guard self.admission.isCurrent(generation) else { return }
            self.revisions.committed()
        }
    }

    func markExternalAnalysisDirty(whoop: WhoopStore) async throws {
        let reader = try GooseLiveInputs.reader(whoop)
        let key = try await offloadLedger.key(deviceId: reader.activeDeviceId,
                                              clockEpoch: GooseOffloadLedger.externalInputsClockEpoch)
        let revision = try await offloadLedger.prepareDataWrite(key)
        try await offloadLedger.dataCommitted(key, revision: revision)
    }

    /// Hold admission and, for an archive restore, the widget lock until both stores are verified and published.
    func quiesceAndReopenForRestore<T: Sendable>(
        lockDirectory: URL? = nil,
        rollback: (@Sendable () async throws -> Void)? = nil,
        commit: (@Sendable () throws -> Void)? = nil,
        _ body: @Sendable () async throws -> T
    ) async throws -> T {
        let outcome = try await quiesceAndReopenForRestore(
            lockDirectory: lockDirectory,
            decideRecovery: {
                guard let rollback else { return .noRestoreStaged }
                do {
                    try await rollback()
                    return .rolledBackConfirmed
                } catch {
                    return .uncertainCommit
                }
            },
            reconcileUncertain: lockDirectory.map { dir in
                {
                    try GooseArchiveRestore.reconcileUncertainDirectory(dir)
                }
            },
            commit: { try commit?() },
            body
        )
        return outcome.value
    }

    /// Typed restore boundary returning both `body`'s value and `commit`'s token without `@Sendable` captured-var mutation,
    /// reversing `offloadLedger` only after confirmed store rollback and blocking reopen on uncertain commits.
    func quiesceAndReopenForRestore<T: Sendable, C: Sendable>(
        expectedWriter: UInt64? = nil,
        lockDirectory: URL? = nil,
        decideRecovery: @escaping @Sendable () async throws -> GooseArchiveRestore.RecoveryDecision,
        reconcileUncertain: (@Sendable () async throws -> Void)? = nil,
        commit: @escaping @Sendable () throws -> C,
        settle: @escaping @Sendable (C) throws -> Void = { _ in },
        onReplacement: @escaping @MainActor @Sendable () -> Void = {},
        _ body: @Sendable () async throws -> T
    ) async throws -> (value: T, committed: C) {
        // A thrown error before commit leaves the session untouched. Once committed,
        // even a failed settings projection must retire the previous session exactly once.
        typealias Failure = GooseArchiveRestore.Failure
        let outcome: Result<(value: T, committed: C), Failure> = try await admission.withRestore(expected: expectedWriter) { reservation in
            let lock = try lockDirectory.map { try GooseStoreFileLock(directory: $0, exclusive: true) }
            defer { withExtendedLifetime(lock) {} }
            let widget = GooseWidgetSession.replacing(in: lockDirectory)
            let reopened: (value: T, committed: C)
            do {
                reopened = try await GooseArchiveRestore.$recoveringInsideRestore.withValue(lock != nil) {
                    try await self.restoreStores(
                        reservation: reservation,
                        lockDirectory: lockDirectory,
                        decideRecovery: decideRecovery,
                        reconcileUncertain: reconcileUncertain,
                        onReplacement: onReplacement,
                        commit: commit,
                        body
                    )
                }
            } catch Failure.committedUnfinished {
                widget?.prefs.retireReceipts()
                await onReplacement()
                return .failure(.committedUnfinished)
            }
            widget?.prefs.retireReceipts()
            do {
                // Still under the same exclusive lock. Never acquire it recursively.
                try settle(reopened.committed)
            } catch {
                await onReplacement()
                if let failure = error as? Failure, failure.afterCommit { return .failure(failure) }
                return .failure(.committedUnfinished)
            }
            await onReplacement()
            // A failed publication leaves the disabled marker intact for presence retry.
            try? widget?.resumeIfPaused()
            return .success(reopened)
        }
        await revisions.committed()
        return try outcome.get()
    }

    /// Closes both stores for good, once what is being read or written has ended. Nothing opens them again after this: every
    /// later call is refused. For stores that are thrown away.
    func closeForGood() async throws {
        try await admission.withRestore { _ in try await self.closePoolsForRestore() }
    }

    private func restoreStores<T: Sendable, C: Sendable>(
        reservation: UInt64,
        lockDirectory: URL?,
        decideRecovery: @escaping @Sendable () async throws -> GooseArchiveRestore.RecoveryDecision,
        reconcileUncertain: (@Sendable () async throws -> Void)?,
        onReplacement: @escaping @MainActor @Sendable () -> Void,
        commit: @escaping @Sendable () throws -> C,
        _ body: @Sendable () async throws -> T
    ) async throws -> (value: T, committed: C) {
        try await admission.validateRestore(reservation)
        if let pendingUncertain = uncertainRestoreReconciler {
            try await resolveUncertainRestore(pendingUncertain)
        }
        // A previous operation awaiting sidecars must not be mistaken for this
        // operation’s commit if swap refuses to overwrite it.
        if let lockDirectory, !GooseStoreFileLock.restoreSettled(in: lockDirectory) {
            throw GooseArchiveRestore.Failure.pending
        }
        let revision = try await offloadLedger.prepareRestoreRevision()
        let widget = GooseWidgetSession.replacing(in: lockDirectory)
        let previous = widget?.prefs.liveGeneration
        try widget?.invalidate(live: false)
        do {
            try await closePoolsForRestore()
        } catch {
            preSwapCloseFailed = true
            throw error
        }
        preSwapCloseFailed = false
        var revisionAttempted = false

        do {
            let result = try await GooseArchiveRestore.$restoreRevision.withValue(revision) { try await body() }
            try Task.checkCancellation()
            let committed = try await reopenPair {
                try Task.checkCancellation()
                try await admission.validateRestore(reservation)
                revisionAttempted = true
                try await self.offloadLedger.applyRestoreRevision(revision, committed: true)
                try Task.checkCancellation()
                try await admission.validateRestore(reservation)
                return try commit()
            }
            return (result, committed)
        } catch {
            let failure = error
            if let closeFailure = failure as? RestoreCloseFailure { throw closeFailure.cause }
            let decision = (try? await decideRecovery()) ?? .uncertainCommit
            switch decision {
            case .rolledBackConfirmed, .noRestoreStaged:
                if revisionAttempted {
                    try await offloadLedger.applyRestoreRevision(revision, committed: false)
                }
                let holdsWidgetLock = GooseArchiveRestore.recoveringInsideRestore
                let reopen = Task.detached {
                    try await GooseArchiveRestore.$recoveringInsideRestore.withValue(holdsWidgetLock) {
                        try await self.reopenPair {}
                    }
                }
                try await reopen.value
                if let previous { try? widget?.restoreAfterRollback(previous) }
                throw failure

            case .committedConfirmed:
                // Commit and ledger revision are already durable and agreed; do not reverse offloadLedger.
                let holdsWidgetLock = GooseArchiveRestore.recoveringInsideRestore
                let reopen = Task.detached {
                    try await GooseArchiveRestore.$recoveringInsideRestore.withValue(holdsWidgetLock) {
                        try await self.reopenPair {}
                    }
                }
                do { try await reopen.value } catch { preSwapCloseFailed = true }
                throw GooseArchiveRestore.Failure.committedUnfinished

            case .uncertainCommit:
                // Uncertain commit or unconfirmed rollback: keep marker on disk, do NOT reverse offloadLedger,
                // and block reopening (`storesQuiesced = true`) until live pair and ledger revision agree.
                let ledger = offloadLedger
                let capturedRevision = revision
                let hadAttemptedRevision = revisionAttempted
                let storeRevisions = await self.revisions
                uncertainCommitNotice = {
                    widget?.prefs.retireReceipts()
                    onReplacement()
                    storeRevisions.committed()
                }
                uncertainRestoreReconciler = { [weak self] in
                    do {
                        if let reconcileUncertain {
                            try await reconcileUncertain()
                        } else if let lockDirectory {
                            try GooseArchiveRestore.reconcileUncertainDirectory(lockDirectory)
                        } else {
                            throw GooseArchiveRestore.Failure.pending
                        }
                    } catch let confirmed as GooseArchiveRestore.Failure where confirmed.afterCommit {
                        await self?.publishReconciledCommit()
                        throw confirmed
                    }
                    let diskRevision = try GooseOffloadLedger.storedRevision(at: capturedRevision.file)
                    if diskRevision == capturedRevision.priorStoreRevision {
                        if hadAttemptedRevision {
                            try await ledger.applyRestoreRevision(capturedRevision, committed: false)
                        }
                    } else if diskRevision == capturedRevision.intendedStoreRevision {
                        await self?.publishReconciledCommit()
                    } else {
                        throw GooseArchiveRestore.Failure.pending
                    }
                }
                throw failure
            }
        }
    }

    private func closePoolsForRestore() async throws {
        storesQuiesced = true
        if let biohack {
            preRestoreBiohack = biohack
            retiringBiohack = biohack
            self.biohack = nil
            self.openedJournalContainer = nil
        }
        var closeError: Error?
        do { try await whoopHandle.quiesceForRestore() } catch { closeError = error }
        do {
            if let retiringBiohack {
                try await closeBiohack(retiringBiohack)
                self.retiringBiohack = nil
            }
        } catch { if closeError == nil { closeError = error } }
        if let closeError { throw closeError }
    }

    private func publishReconciledCommit() async {
        let notify = uncertainCommitNotice
        uncertainCommitNotice = nil
        await notify?()
    }

    private func resolveUncertainRestore(_ reconcile: @Sendable () async throws -> Void) async throws {
        try await reconcile()
        // Retrying an open after successful reconciliation must not publish a second commit.
        uncertainRestoreReconciler = nil
        uncertainCommitNotice = nil
        preSwapCloseFailed = true
        try await reopenPair {}
        preSwapCloseFailed = false
    }

    /// After a pre-swap failure or an uncertain commit, reconcile on-disk recovery state before reopening pools.
    private func resumeAfterPreSwapCloseFailure() async throws {
        if let pendingUncertain = uncertainRestoreReconciler {
            if let poolRecovery { return try await poolRecovery.value }
            let recovery = Task {
                try await resolveUncertainRestore(pendingUncertain)
            }
            poolRecovery = recovery
            defer { poolRecovery = nil }
            try await recovery.value
            return
        }
        guard preSwapCloseFailed else { return }
        if let poolRecovery { return try await poolRecovery.value }
        let recovery = Task {
            try await closePoolsForRestore()
            try await reopenPair {}
            preSwapCloseFailed = false
        }
        poolRecovery = recovery
        defer { poolRecovery = nil }
        try await recovery.value
    }

    @discardableResult
    private func reopenPair<C>(beforePublish: () async throws -> C) async throws -> C {
        let opened = try openBiohack()
        let journal = opened.store
        guard journal !== preRestoreBiohack else { throw GooseWriterAdmission.Refusal.stale }
        var strap: WhoopStore?
        let committed: C
        do {
            _ = try await journal.listSchedules()
            strap = try await whoopHandle.openQuiescedReplacement()
            committed = try await beforePublish()
        } catch {
            // Finish closing both handles before rollback can replace either file.
            var closeFailure: Error?
            do { try strap?.close() } catch { closeFailure = error }
            do { try await journal.close() } catch { if closeFailure == nil { closeFailure = error } }
            if let closeFailure {
                retiringBiohack = journal
                await whoopHandle.retainFailedReplacement(strap)
                throw RestoreCloseFailure(cause: closeFailure)
            }
            throw error
        }
        guard let strap else { throw GooseStoreError.unavailable }
        await whoopHandle.publishReplacement(strap)
        preRestoreBiohack = nil
        biohack = journal
        openedJournalContainer = opened.container
        journalShut = nil
        storesQuiesced = false
        return committed
    }

    struct RestoreCloseFailure: Error {
        let cause: Error
    }

    func resolvedDataPresence() async -> StoreReadStatus {
        do {
            return try await withBothStores { whoop, biohack, _ in
                async let doses = biohack.listAllDoses()
                async let schedules = biohack.listSchedules()
                async let food = whoop.foodLogEntries(from: "0001-01-01", to: "9999-12-31")
                async let metrics = whoop.dailyMetrics(deviceId: GooseStrapLink.canonicalDeviceId,
                                                       from: "0001-01-01", to: "9999-12-31")
                async let storage = whoop.storageStats()
                let (doseRows, scheduleRows, foodRows, metricRows, counts) = try await (doses, schedules, food, metrics, storage)
                return doseRows.isEmpty && scheduleRows.isEmpty && foodRows.isEmpty && metricRows.isEmpty
                    && counts.decodedRows == 0 && counts.rawBatches == 0 ? .empty : .available(hasData: true)
            }
        } catch {
            return .lockedOrUnavailable(error.localizedDescription)
        }
    }

    // MARK: Background

    /// `scenePhase == .background`: stores opened with `observesSuspensionNotifications` give up their file locks, so a
    /// suspended app never holds a lock in the shared container (the `dead10cc` termination). Nonisolated: it only posts a notification.
    nonisolated static func suspendForBackground() { SqliteBiohackStore.suspendForBackground() }
    nonisolated static func resumeFromBackground() { SqliteBiohackStore.resumeFromBackground() }

    // MARK: Days

    /// The zone every day is counted in: the phone's, for the user's data and for the sample alike.
    nonisolated static var timeZone: TimeZone { .autoupdatingCurrent }

    /// Today, from 04:00 to 04:00 (Android `LogicalDay.kt`). `mode` is not read: the entry forms still pass one.
    nonisolated static func today(_: GooseDataMode = .live, now: Date = GooseClock.live().commitInstant(), in zone: TimeZone? = nil) -> PkLocalDate {
        DoseDueSlots.logicalDay(nowSec: Int64(now.timeIntervalSince1970), zone: .timeZone(zone ?? timeZone))
    }

    /// The calendar day the present bundle is built for: its aggregation and every present-day write stay on it. `mode` is not
    /// read: the entry forms still pass one.
    nonisolated static func calendarDay(_: GooseDataMode = .live, now: Date = GooseClock.live().commitInstant(), in zone: TimeZone? = nil) -> PkLocalDate {
        PkLocalDate(epochSec: Int64(now.timeIntervalSince1970), zone: .timeZone(zone ?? timeZone))
    }

    /// The last second of `day` in `timeZone`: one before 04:00 the next morning, where the app's day ends, so what was
    /// logged after midnight stays on its day once that day is past (TODAY-069). A DST day is 23 or 25 hours long.
    nonisolated static func lastSecond(of day: PkLocalDate, _ timeZone: TimeZone) -> Int64 {
        DoseDueSlots.logicalDayWindow(day, zone: .timeZone(timeZone)).end - 1
    }

    // MARK: Outside the app

    /// Rebuilds the dose widget's snapshot from these stores (names hidden unless the owner opted in) and says whether it
    /// changed, so the caller reloads WidgetKit only then. It says so too when the stores could not be read: what the widget shows may be
    /// out of date, and drawn again it reads for itself. `GooseSnapshotStore.publishDoseWidget` asks the user's stores alone.
    func publishDoseWidget(_ prefs: GooseDosePrefs, nowMs: Int64? = nil, sample: GooseClock.Snapshot? = nil) async -> Bool {
        let time = sample ?? sessionClock.snapshot()
        let stamp = nowMs ?? time.epochMillis
        return (try? await admission.withSendableWriter(.liveRead) { generation in
            guard prefs.externalGeneration != nil else { return false }
            try await self.resumeAfterPreSwapCloseFailure()
            let next: GooseDoseWidgetSnapshot
            do {
                let store = try await self.requireBiohackStore()
                let openedContainer = await self.openedJournalContainer
                let isAppGroup = openedContainer?.kind == .appGroup
                let privateDir = isAppGroup ? self.containerEnvironment?.privateDirectory() : nil
                let groupId = isAppGroup ? openedContainer?.groupId : nil
                next = try await GooseWidgetActionRunner.build(
                    store: store,
                    prefs: prefs,
                    nowMs: stamp,
                    timeZone: time.zone,
                    privateDirectory: privateDir,
                    groupId: groupId
                )
            } catch {
                guard let shut = Self.widgetShutError(for: error),
                      let offersNothing = GooseDoseWidgetSnapshot(shut: shut, hideCompoundNames: prefs.hideCompoundNames)
                else { throw error }
                next = offersNothing
            }
            return await MainActor.run {
                guard self.admission.isCurrent(generation), !Task.isCancelled else { return false }
                return prefs.save(next)
            }
        }) ?? true
    }

    /// The Dose Live Activity's payload from the live store (names and schedule ids redacted like the widget's): the latest
    /// dose of the last `GooseDoseLiveActivityBuilder.maxHorizonSec` with the doses before it that are still in the body, and the next due
    /// window.
    /// `.payload(nil)` when nothing is on board, and while the journal is shut, when its button would store nothing.
    /// `.unavailable` when the store cannot be read just now, which is not the same thing (a running activity stays until the
    /// store answers).
    func liveActivityPayload(_ prefs: GooseDosePrefs, nowSec: Int64? = nil, sample: GooseClock.Snapshot? = nil) async -> GooseLiveActivityRead {
        let time = sample ?? sessionClock.snapshot()
        return (try? await admission.withSendableWriter(.liveRead) { generation in
            guard let issued = prefs.externalGeneration else { return .unavailable }
            try await self.resumeAfterPreSwapCloseFailure()
            let payload = await self.readLiveActivityPayload(prefs, nowSec: nowSec ?? time.epochSeconds, zone: time.zone)
            guard await self.admission.isCurrent(generation), issued == prefs.externalGeneration else { return .unavailable }
            if case .payload(let card) = payload, prefs.hideCompoundNames {
                return .payload(card?.presented(hidden: true, isStale: false))
            }
            return payload
        }) ?? .unavailable
    }

    private func readLiveActivityPayload(_ prefs: GooseDosePrefs, nowSec: Int64, zone: TimeZone) async -> GooseLiveActivityRead {
        let store: SqliteBiohackStore
        do { store = try requireBiohackStore() } catch { return journalShut == nil ? .unavailable : .payload(nil) }
        // What cannot be read makes the whole card unread: the built-in half-lives in place of the user's own would be another curve.
        guard let generation = prefs.externalGeneration, let revision = try? await store.journalRevision(),
              let recent = try? await store.dosesForWindow(startEpochSec: nowSec - GooseDoseLiveActivityBuilder.maxHorizonSec,
                                                           endEpochSec: nowSec),
              let places = try? await store.compoundPlaces(), let specs = try? await DoseDueSlots.specs(store) else { return .unavailable }
        // The doses before those can still be in the body: a weekly one is, from many weeks back.
        let halfLives = recent.flatMap { dose in
            [dose.overrideHalfLifeHours, specs.first { $0.id.lowercased() == dose.compoundId.lowercased() }?.halfLifeHours].compactMap { $0 }
        }
        guard let events = try? await store.dosesForWindowWithLookback(
            startEpochSec: nowSec - GooseDoseLiveActivityBuilder.maxHorizonSec, endEpochSec: nowSec, maxHalfLifeHours: max(24, halfLives.max() ?? 24))
        else { return .unavailable }
        guard let doses = try? events.map({ try $0.toPkDoseInput() }),
              let projection = try? await GooseWidgetActionRunner.projection(
                store: store, prefs: prefs, nowMs: nowSec * 1_000, timeZone: zone),
              projection.sourceRevision == revision, projection.generation == generation,
              (try? await store.journalRevision()) == revision, prefs.externalGeneration == generation,
              projection.hidden == prefs.hideCompoundNames, !Task.isCancelled else { return .unavailable }
        return .payload(GooseDoseLiveActivityBuilder.build(
            doses: doses,
            spec: { id in specs.first { $0.id.lowercased() == id.lowercased() } }, nowSec: nowSec, due: projection.state,
            hideCompoundNames: projection.hidden, token: prefs.scheduleToken, card: { _ in projection.takeCard ?? "" },
            compoundPlaces: places, notice: prefs.notice(nowMs: nowSec * 1_000)?.notice, generation: generation))
    }

    // MARK: Stores

    private nonisolated static func openDefaultBiohack(clock: GooseClock) throws -> (store: SqliteBiohackStore, container: ResolvedJournalContainer?) {
        try openContainerBiohack(in: .live, recoverArchives: true, clock: clock)
    }

    private nonisolated static func openContainerBiohack(
        in environment: JournalContainerEnvironment,
        recoverArchives: Bool,
        clock: GooseClock
    ) throws -> (store: SqliteBiohackStore, container: ResolvedJournalContainer?) {
        if recoverArchives {
            try GooseArchiveRestore.recoverDefaultStores()
        }
        let resolved = try JournalContainerResolver.resolve(in: environment)
        let store = try SqliteBiohackStore(path: resolved.journalURL.path, zone: .timeZone(.autoupdatingCurrent),
                                           clock: { clock.snapshot().epochSeconds },
                                           observesSuspensionNotifications: recoverArchives)
        do {
            try JournalContainerResolver.reconcileMarkerAfterOpen(for: resolved, store: store, in: environment)
        } catch {
            try? store.writer.close()
            throw error
        }
        return (store, resolved)
    }

    private func requireBiohackStore() throws -> SqliteBiohackStore {
        guard !storesQuiesced else { throw GooseWriterAdmission.Refusal.restoring }
        if let journalShut { throw journalShut.rawError }
        let store: SqliteBiohackStore
        if let existing = biohack {
            store = existing
        } else {
            guard !journalIsMoving else { throw BiohackStoreError.journalInUse }
            do {
                let opened = try openBiohack()
                biohack = opened.store
                openedJournalContainer = opened.container
                store = opened.store
            } catch {
                throw keepShut(error).rawError
            }
        }
        if inLiveWrite && !liveWriteMutatedJournal {
            try persistJournalWriteIntent()
            liveWriteMutatedJournal = true
        }
        return store
    }

    /// Persists the durable write-intent marker for the currently opened journal BEFORE allowing any mutation.
    /// Any read/write/consistency error holds the journal shut and throws before SQLite is mutated.
    private func persistJournalWriteIntent() throws {
        guard let environment = containerEnvironment,
              let resolved = openedJournalContainer else { return }
        do {
            try JournalContainerResolver.persistWriteIntent(for: resolved, in: environment)
        } catch {
            throw keepShut(error, path: resolved.journalURL.path).rawError
        }
    }

    /// Reconciles the container marker AFTER inspecting the exact opened store (`openedJournalContainer`).
    /// Never swallows probe or marker write errors.
    private func reconcileJournalMarkerAfterMutation() throws {
        guard let environment = containerEnvironment,
              let resolved = openedJournalContainer else { return }
        do {
            try JournalContainerResolver.reconcileMarkerAfterWrite(for: resolved, store: biohack, in: environment)
        } catch {
            throw keepShut(error, path: resolved.journalURL.path).rawError
        }
    }

    /// Centralized mutation gate wrapping every journal write (`withJournal`, `withBothStores`, `settleMealDoses`).
    /// Ensures durable write-intent is persisted BEFORE commit and reconciled from the same store AFTER commit.
    func performGuardedJournalMutation<T: Sendable>(_ body: @Sendable () async throws -> T) async throws -> T {
        do {
            try persistJournalWriteIntent()
        } catch {
            if journalShut != nil { try? await closeJournal() }
            throw error
        }
        let result: T
        do {
            result = try await body()
        } catch {
            do {
                try reconcileJournalMarkerAfterMutation()
            } catch {
                if journalShut != nil { try? await closeJournal() }
            }
            throw error
        }
        do {
            try reconcileJournalMarkerAfterMutation()
        } catch {
            if journalShut != nil { try? await closeJournal() }
            throw error
        }
        return result
    }

    /// Opens the journal, and asks the file again when it did not open before. Nothing else does. Throws an error
    /// that carries its `JournalHold`.
    func openJournal() async throws {
        try await admitted(.liveRead) { _ in try await self.askTheFileAgain() }
    }

    private func askTheFileAgain() async throws {
        if !journalIsMoving {
            if journalShut != nil {
                try? await closeJournal()
            }
            journalShut = nil
        }
        _ = try requireBiohackStore()
    }

    /// Keeps why the journal is shut. One that is only in use opens by itself, so that is said and not kept.
    func keepShut(_ error: any Error, path: String? = nil) -> JournalShutReason {
        if let reason = error as? JournalShutReason {
            if case .core(let core) = reason, core == .journalInUse { return reason }
            journalShut = reason
            return reason
        }
        if let container = error as? JournalContainerHold {
            CoreAnalysis.PassLog.append("biohack: container safety held journal shut: \(container)")
            let reason = JournalShutReason.container(container)
            journalShut = reason
            return reason
        }
        let shut = BiohackStoreError.keepingShut(error, path: path)
        let reason = JournalShutReason.core(shut)
        if shut != .journalInUse { journalShut = reason }
        return reason
    }

    /// What the card says now.
    var shutOrOpen: JournalOutcome { journalShut?.hold.map(JournalOutcome.stillShut) ?? .opened }

    /// `body` runs while nobody has the journal open and nobody can open it. One that is open is closed first, once every read and write
    /// that is under way has ended. `body` then reads nothing of the app's stores: they are all held off.
    func whileNothingOpensTheJournal<T: Sendable>(in directory: URL, expectedWriter: UInt64,
        onReplacement: @escaping @MainActor @Sendable () -> Void, _ body: @Sendable () async throws -> T) async throws -> T {
        guard !journalIsMoving else { throw BiohackStoreError.journalInUse }
        journalIsMoving = true
        defer { journalIsMoving = false }
        let widget = GooseWidgetSession.replacement ?? (defaultJournal
            ? GooseWidgetSession.replacing(in: WidgetSnapshot.sharedContainer()) : nil)
        return try await admission.withRestore(expected: expectedWriter) { _ in
            let lock = try await Self.widgetHeldOff(from: directory)
            defer { withExtendedLifetime(lock) {} }
            try await self.closeJournal()
            let previous = widget?.prefs.liveGeneration
            try widget?.invalidate(live: false)
            do {
                let restored = try await GooseArchiveRestore.$recoveringInsideRestore.withValue(true) { try await body() }
                widget?.prefs.retireReceipts()
                await onReplacement()
                try? widget?.resumeIfPaused()
                return restored
            } catch {
                if let previous { try? widget?.restoreAfterRollback(previous) }
                throw error
            }
        }
    }

    private func closeJournal() async throws {
        guard let open = biohack else {
            openedJournalContainer = nil
            return
        }
        let previousContainer = openedJournalContainer
        biohack = nil
        openedJournalContainer = nil
        do { try await closeBiohack(open) } catch {
            biohack = open
            openedJournalContainer = previousContainer
            throw error
        }
    }

    private func requireStrapStore() async throws -> WhoopStore {
        guard !storesQuiesced else { throw GooseWriterAdmission.Refusal.restoring }
        if let whoopOverride { return try await whoopOverride.store() }
        return try await GooseWhoopStoreHandle.shared.store()
    }

    /// `redraws: false` for a write that no page shows: it does not have the pages built again.
    private func liveWrite<T: Sendable>(
        redraws: Bool = true,
        _ operation: @Sendable (isolated GooseStoreCoordinator, UInt64) async throws -> T
    ) async throws -> T {
        try await admission.withSendableWriter(.liveJournal) { generation in
            try await self.resumeAfterPreSwapCloseFailure()
            return try await self.runLiveWrite(redraws: redraws, generation: generation, operation)
        }
    }

    private func runLiveWrite<T: Sendable>(
        redraws: Bool,
        generation: UInt64,
        _ operation: @Sendable (isolated GooseStoreCoordinator, UInt64) async throws -> T
    ) async throws -> T {
        inLiveWrite = true
        liveWriteMutatedJournal = false
        defer {
            inLiveWrite = false
            liveWriteMutatedJournal = false
        }
        do {
            let result = try await operation(self, generation)
            if liveWriteMutatedJournal {
                do {
                    try reconcileJournalMarkerAfterMutation()
                } catch {
                    if journalShut != nil { try? await closeJournal() }
                    throw error
                }
            }
            if redraws { await onStoreCommitted(generation: generation) }
            return result
        } catch {
            if liveWriteMutatedJournal {
                do {
                    try reconcileJournalMarkerAfterMutation()
                } catch {
                    if journalShut != nil { try? await closeJournal() }
                }
            } else if journalShut != nil {
                try? await closeJournal()
            }
            throw error
        }
    }

    private nonisolated func validateWrite(_ generation: UInt64) async throws {
        try Task.checkCancellation()
        guard await admission.isCurrent(generation) else { throw GooseWriterAdmission.Refusal.stale }
    }

    private func checkRevision(_ expected: UInt64?, in journal: SqliteBiohackStore) async throws {
        guard let expected else { return }
        let actual = try await journal.journalRevision()
        guard expected == actual else { throw GooseCore.ScheduleEditorError.staleRevision(expected: expected, actual: actual) }
    }

    // MARK: Writes

    private nonisolated func clockMs() -> Int64 { Int64((clock().timeIntervalSince1970 * 1_000).rounded(.down)) }

    private func nextId(_ prefix: String, atMs: Int64) -> String {
        serial += 1
        return "\(prefix)-\(atMs)-\(serial)"
    }

    /// Takes `slots` in one write with one Undo. The core stores each as the schedule has it now, at `atMs`, and draws from the
    /// vial in `vials` (by schedule id) and from no other: the ones the card showed (`IntakeCommit.takeDue`). `shown` is what the
    /// card said of each dose, by slot key: when the schedule says another by now, the core stores nothing, the page says why and is
    /// read again, and the dose is still due on it. Nothing stands in for what a card showed, so it has no default. `takenFromVial`
    /// has the slot keys of which the user said yes to "Was it taken from this vial?". Returns the doses it stored.
    func takeDue(_ slots: [GooseDueCheckIn], vials: [String: IntakeLotDecision] = [:], shown: [String: ShownDose],
                 takenFromVial: Set<String>? = nil, atMs: Int64) async throws -> GooseTaken {
        let result: IntakeGroupCommitResult = try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            do {
                return try await IntakeCommit.takeDue(slotKeys: slots.map(\.slotKey), shown: shown, lotDecisions: vials,
                                                        takenFromVial: takenFromVial, store: store, nowMs: atMs, zone: .timeZone(owner.sessionClock.snapshot().zone))
            } catch let error as DoseStackCommitError where error.refusal?.reason == .expiredLot {
                // It ran out between the card being drawn and the tap. Nothing was stored.
                guard let id = error.refusal?.lotId, let label = error.refusal?.lotLabel else { throw GooseTakeError.vialExpired("Its vial") }
                throw GooseTakeError.vialExpired(GooseVialBench.name(id, label, among: try await store.listInventoryLots(compoundId: nil, activeOnly: true)))
            } catch let error as DoseStackCommitError where error.refusal?.reason == .noCompound {
                throw GooseTakeError.unknownCompound(error.refusal?.compoundId ?? "")
            }
        }
        switch result {
        case .committed(let group): return GooseTaken(doseIds: group.itemReceipts.map(\.doseId), group: group)
        case .alreadyLogged: throw GooseTakeError.alreadyTaken
        case .notTakeable: throw GooseTakeError.notDue
        }
    }

    /// Takes back everything one `takeDue` stored, as `takeBack` does.
    func undoTaken(_ taken: GooseTaken, nowMs: Int64) async throws -> Bool { try await takeBack(taken.doseIds, nowMs: nowMs) }

    /// Takes back the save that stored these doses, whole and vials included. False when its 15 minutes are over or nothing of it is
    /// there. When the user did something to one of them since, nothing goes, and `GooseNotUndone` says what that was.
    private func takeBack(_ doseIds: [String], nowMs: Int64) async throws -> Bool {
        let answer = try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            return try await store.takeBack(doses: doseIds, nowMs: nowMs)
        }
        return try Self.isUndone(answer)
    }

    /// Whether an Undo did what it was asked. It throws the words for something newer in the way.
    private static func isUndone(_ answer: UndoAnswer) throws -> Bool {
        switch answer {
        case .done: return true
        case .tooLate, .notFound: return false
        case .changedSince(_, let name, let atMs):
            throw GooseNotUndone(words: GooseFormatter.notUndone(name, moment: atMs / 1_000, zone: .timeZone(timeZone)))
        }
    }

    /// A logged dose (Quick Log, or the caffeine a meal carried). `past`: the explicit past-day time it was entered for,
    /// checked again here against the phone's zone at the moment of the write, so a zone change in between refuses the
    /// write instead of storing it on another day. The record's id is the request id its form made, so the same save sent
    /// again is stored once. None is made here: the core refuses a dose without one. `takenFromVial` is the user's yes to "Was it
    /// taken from this vial?", which a refusal asks (`DoseRefusal.asksIfTaken`).
    func log(_ record: GooseDoseRecord, past: GoosePastInstant? = nil, takenFromVial: Bool? = nil) async throws -> String {
        let time = sessionClock.snapshot(), tapMs = time.epochMillis
        if let past { try Self.verify(past, epochSec: record.takenAtEpochSec, zone: time.zone) }
        let event = try Self.event(record, sourceKind: .manual)
        try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            let receipt = try await store.commitDoseWithReceipt(
                event, stackCaptureId: "log:\(event.id)", commitUtcMs: tapMs,
                requestId: event.id, payloadHash: nil, takenFromVial: takenFromVial.map { $0 ? [event.id] : [] })
            _ = try Self.storedDoseId(receipt, of: event)
        }
        return record.id
    }

    /// The dose a receipt says is in the journal for this save. A receipt that says the tap stored nothing is a refusal,
    /// never a save.
    private static func storedDoseId(_ receipt: StackConfirmReceipt, of event: DoseEvent) throws -> String {
        // The same tap again, after its dose was removed.
        if receipt.status == "UNDONE" { throw GooseStoreError.removedSince }
        guard let doseId = receipt.insertedDoseIds.first else { throw GooseStoreError.readFailed("Saved dose could not be read back.") }
        // The slot had a dose already: nothing was stored, and that dose must not be taken for this one and undone.
        if receipt.status == "ALREADY_LOGGED", doseId != event.id {
            throw PendingDoseBlockedError(refusals: [DoseRefusal(.slotAlreadyLogged, compoundId: event.compoundId, compoundName: event.compoundName)])
        }
        return doseId
    }

    /// Undo of a logged dose, and with it of the slot confirmation it carried (`takeBack`).
    func undo(doseId: String) async throws -> Bool { try await takeBack([doseId], nowMs: clockMs()) }

    /// Undo of a saved stack (`takeBack`).
    func undoStack(doseIds: [String]) async throws -> Bool { try await takeBack(doseIds, nowMs: clockMs()) }

    /// Skips a scheduled slot, stored as a `"slot_skipped"` suppression. False when it was skipped already.
    func skip(_ slot: GooseDueCheckIn) async throws -> Bool {
        try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            if try await store.isExternalRefSuppressed(slot.slotKey) { return false }
            try await store.suppressExternalRef(slot.slotKey, reason: BiohackStoreConstants.suppressionReasonSlotSkipped, suppressedAtEpochSec: nil)
            return true
        }
    }

    /// Restores a previously skipped slot.
    func undoSkip(slotKey: String) async throws -> Bool {
        try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            return try await store.unsuppressExternalRef(slotKey, reason: BiohackStoreConstants.suppressionReasonSlotSkipped)
        }
    }

    /// Stores a program whole, in one write (`saveProgramBundle`): the core keeps what the form does not show, and the same
    /// draft again changes nothing. `records` and `mode` are not read: the schedule editor still passes them.
    func saveProgram(_ draft: ProgramDraft, records _: [GooseScheduleRecord] = [], mode _: GooseDataMode = .live, expectedRevision: UInt64? = nil) async throws {
        try await liveWrite { owner, generation in
            let journal = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            try await owner.checkRevision(expectedRevision, in: journal)
            _ = try await journal.saveProgramBundle(draft)
        }
    }

    /// Ends the program `record` belongs to, or the one schedule when it belongs to none (`BiohackStore.endProgram`): no dose of it
    /// after now, everything it has done kept, and one Undo for the whole end. Throws `notFound` when the journal holds neither.
    func endProgram(of record: GooseScheduleRecord) async throws {
        try await liveWrite { owner, generation in
            let journal = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            let time = owner.sessionClock.snapshot()
            guard try await journal.endProgram(record.programId ?? record.id, nowEpochSec: time.epochSeconds, zone: .timeZone(time.zone)) else {
                throw GooseCore.ScheduleEditorError.notFound
            }
        }
    }

    /// Deletes the program `record` belongs to, with every schedule of it, or the one schedule when it belongs to none. Doses
    /// already logged stay; they are history. Throws `notFound` when the journal holds no such schedule. `mode` and
    /// `sampleBase` are not read: the schedule editor still passes them.
    func deleteProgram(of record: GooseScheduleRecord, mode _: GooseDataMode = .live,
                       sampleBase _: [GooseScheduleRecord] = [], expectedRevision: UInt64? = nil) async throws {
        try await liveWrite { owner, generation in
            let journal = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            try await owner.checkRevision(expectedRevision, in: journal)
            if let program = record.programId, try await journal.deleteProgram(program) { return }
            guard try await journal.deleteSchedule(record.id) else { throw GooseCore.ScheduleEditorError.notFound }
        }
    }

    /// A meal on the `04:00` logical day (`DoseDueSlots.logicalDay`) of its own timestamp in the phone's zone, never a
    /// cached snapshot's or the selected day's.
    /// `past`: the explicit past-day time it was entered for; the row's `day` is that explicit day, checked against the
    /// phone's zone at the moment of the write. `createdAt` stays the real time of the write.
    ///
    /// The dose typed on its form (`typedDose`) is one save with it: a stop in between loses neither. When the dose is refused the meal is
    /// saved all the same, and `log` of that dose gives the reason. After a save `log` finds it by its id and stores nothing twice.
    @discardableResult
    func commitFoodMeal(draftId: String? = nil, _ entry: GooseFoodEntry, past: GoosePastInstant? = nil) async throws -> (mealId: String, typedDoseId: String?, settled: Bool) {
        var entry = entry
        let time = sessionClock.snapshot()
        if let past { try Self.verify(past, epochSec: entry.loggedAtEpochSec, zone: time.zone) }
        let trimmedDraft = draftId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if entry.id.isEmpty {
            entry.id = trimmedDraft.isEmpty ? nextId("food", atMs: time.epochMillis) : trimmedDraft
        }
        var totals: FoodNutrientValues = ["energy_kcal": entry.kcal, "protein_g": entry.proteinG, "carbs_g": entry.carbsG,
                                          "fat_g": entry.fatG]
        if let fiber = entry.fiberG, fiber > 0 { totals["fiber_g"] = fiber }
        if let alcohol = entry.alcoholG, alcohol > 0 { totals["alcohol_g"] = alcohol }
        var typed: TypedMealDose?
        if var dose = entry.typedDose {
            if dose.id.isEmpty { dose.id = "\(entry.id)-dose" }
            if let past { try Self.verify(past, epochSec: dose.takenAtEpochSec, zone: time.zone) }
            typed = TypedMealDose(try Self.event(dose, sourceKind: .manual), mealId: entry.id, tapMs: time.epochMillis)
        }
        let now = Int(time.epochSeconds)
        let row = FoodLogEntry(
            id: entry.id, loggedAt: Int(entry.loggedAtEpochSec),
            day: past?.day.description ?? Self.today(now: Date(timeIntervalSince1970: TimeInterval(entry.loggedAtEpochSec)), in: time.zone).description,
            foodId: nil, name: entry.name, brand: entry.brand, grams: entry.grams,
            per100g: nil, totals: totals, origin: .quick, createdAt: now, updatedAt: now)
        let change = try await liveWrite { [typed] owner, generation in
            let store = try await owner.requireStrapStore()
            // The meal is saved also while the journal is shut; its doses are then made at the next read.
            let journal = try? owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            return try await Self.changeMeals([row.day], ids: [row.id], typed: typed, meals: store, journal: journal, zone: time.zone) {
                guard try await store.saveFoodLogEntries([row]) else { throw GooseStoreError.rejected }
            }
        }
        var committedDoseId: String?
        if let typed {
            let found = try? await withJournal(.liveRead) { journal, _ in
                try await journal.getDoseById(typed.dose.id) != nil
            }
            if found == true {
                committedDoseId = typed.dose.id
            }
        }
        return (mealId: entry.id, typedDoseId: committedDoseId, settled: change.isSettled)
    }

    @discardableResult
    func logFood(_ entry: GooseFoodEntry, past: GoosePastInstant? = nil) async throws -> String {
        try await commitFoodMeal(draftId: entry.id.isEmpty ? nil : entry.id, entry, past: past).mealId
    }

    /// Whether removing a meal now can be taken back: not while the journal is shut.
    func mealDeleteHasUndo() -> Bool { (try? requireBiohackStore()) != nil }

    /// The doses a meal gave go with it. `removal` is what Undo puts back; there is none while the journal is shut, which
    /// `noUndo` then says.
    func deleteFoodMeal(id: String) async throws -> GooseMealDeletion {
        try await liveWrite { owner, generation in
            let store = try await owner.requireStrapStore()
            let journal = try? owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            let meal = try await store.foodLogEntries(ids: [id]).first
            let time = owner.sessionClock.snapshot()
            let change = try await Self.changeMeals([], ids: [id], meals: store, journal: journal, zone: time.zone) {
                try await !store.deleteFoodLogEntries(ids: [id]).isEmpty
            }
            var noUndo: String?
            if journal == nil, change.value, let meal {
                noUndo = GooseFormatter.deletedMealJournalShut(meal.name, moment: Int64(meal.loggedAt),
                                                               zone: .timeZone(time.zone), today: time.logicalDate)
            }
            return GooseMealDeletion(found: change.value, removal: change.removal, noUndo: noUndo)
        }
    }

    /// The Undo of a meal that was just logged: the meal, every dose it gave and the dose `typed` with it go together, or
    /// nothing does (`MealDoses.takeBack`). That is not a removal, so nothing offers the meal again. `typed` is empty for a
    /// meal logged alone. False when nothing of it is there.
    func takeBackMeal(id: String, typed: String) async throws -> Bool {
        try await liveWrite { owner, generation in
            let meals = try await owner.requireStrapStore()
            // A meal goes also while the journal is shut. With a typed dose nothing can, and the journal says why.
            var journal = try? owner.requireBiohackStore()
            if !typed.isEmpty { journal = try owner.requireBiohackStore() }
            try await owner.validateWrite(generation)
            let answer = try await MealDoses.takeBack([id], typed: typed.isEmpty ? [] : [typed], meals: meals, journal: journal,
                                                      zone: .timeZone(owner.sessionClock.snapshot().zone)).answer
            return try Self.isUndone(answer)
        }
    }

    /// Puts back a removed meal and the doses that went with it, as they were (`MealDoses.putBack`).
    func putBackMeal(_ removalId: String) async throws {
        try await liveWrite { owner, generation in
            let meals = try await owner.requireStrapStore()
            let journal = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            let time = owner.sessionClock.snapshot()
            let answer = try await MealDoses.putBack(removalId, meals: meals, journal: journal, zone: .timeZone(time.zone),
                                                     nowMs: time.epochMillis)
            guard try Self.isUndone(answer) else { throw GooseStoreError.notFound }
        }
    }

    /// The doses that meals give, for what a stop, a restore or the update left (`MealDoses.settle`), at the start. It
    /// writes under a read's lease, as the widget's snapshot does: it keeps no save waiting, and a restore still waits
    /// for it. A failure is logged and leaves each day as it was.
    func settleMealDosesAtStart() async {
        do {
            try await withBothStores { whoop, journal, generation in
                let meals = try await whoop.foodLogEntries(from: "0001-01-01", to: "9999-12-31")
                guard !meals.isEmpty else { return }
                let zone = PkZone.timeZone(self.sessionClock.snapshot().zone)
                let settled = try await self.performGuardedJournalMutation {
                    try await MealDoses.settle(meals: whoop, journal: journal, zone: zone)
                }
                if settled > 0 {
                    await self.onStoreCommitted(generation: generation)  // no page asked for these, so they read again
                }
            }
        } catch {
            CoreAnalysis.PassLog.append("meals: their doses were not worked out: \(error)")
        }
    }

    /// The same right before `day` is read, inside that read.
    nonisolated static func settleMealDoses(day: PkLocalDate, meals: WhoopStore, journal: SqliteBiohackStore,
                                             zone: TimeZone = .autoupdatingCurrent) async {
        do {
            _ = try await MealDoses.settle(day: day, meals: meals, journal: journal, zone: .timeZone(zone))
        } catch {
            CoreAnalysis.PassLog.append("meals: their doses were not worked out: \(error)")
        }
    }

    /// The removed meals whose Undo is still open. It is asked once, at the start, when a store can be busy or still locked, so it goes on
    /// asking for as long as such an Undo can last. Without that the meal and its doses could not come back.
    func openMealRemovals() async -> [MealRemoval] {
        let until = sessionClock.monotonicInstant().advanced(by: .milliseconds(IntakeCommit.undoWindowMs))
        while true {
            do {
                return try await withBothStores { _, journal, _ in try await journal.mealRemovals(nowMs: self.clockMs()) }
            } catch {
                CoreAnalysis.PassLog.append("meals: the removed ones were not read: \(error)")
                guard sessionClock.monotonicInstant() < until, (try? await Task.sleep(for: .seconds(15))) != nil else { return [] }
            }
        }
    }

    /// One write of meals with the doses it takes with it (`MealDoses.change`), the only way a meal is written.
    private nonisolated static func changeMeals<Value: Sendable>(
        _ days: [String], ids: [String], typed: TypedMealDose? = nil, meals: WhoopStore, journal: SqliteBiohackStore?, zone: TimeZone,
        _ write: @escaping @Sendable () async throws -> Value
    ) async throws -> MealDoses.Change<Value> {
        try await MealDoses.change(days, ids: ids, typed: typed, meals: meals, journal: journal, zone: .timeZone(zone), write)
    }

    @discardableResult
    func editFoodMeal(_ entry: GooseFoodEntry, expectedRevision: Int64? = nil) async throws -> (previousVersion: Int64, updatedVersion: Int64) {
        var typed: FoodNutrientValues = ["energy_kcal": entry.kcal, "protein_g": entry.proteinG, "carbs_g": entry.carbsG,
                                         "fat_g": entry.fatG]
        if let fiber = entry.fiberG { typed["fiber_g"] = fiber }
        if let alcohol = entry.alcoholG { typed["alcohol_g"] = alcohol }
        return try await liveWrite { [typed] owner, generation in
            let store = try await owner.requireStrapStore()
            let journal = try? owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            guard let stored = try await store.foodLogEntry(id: entry.id) else { throw GooseStoreError.mealGone }
            let previousVersion = Int64(stored.updatedAt)
            if let expectedRevision, expectedRevision > 0, previousVersion != expectedRevision {
                throw PkInvalidArgument("This meal was changed since it was opened. Reload and try again.", forTheUser: true)
            }
            let time = owner.sessionClock.snapshot()
            let row = FoodLog.retyped(stored, name: entry.name, typed: typed, now: time.instant)
            _ = try await Self.changeMeals([stored.day, row.day], ids: [entry.id], meals: store, journal: journal, zone: time.zone) {
                guard try await store.saveFoodLogEntries([row]) else { throw GooseStoreError.rejected }
            }
            return (previousVersion: previousVersion, updatedVersion: Int64(row.updatedAt))
        }
    }

    func updateFoodMeal(_ entry: GooseFoodEntry) async throws {
        _ = try await editFoodMeal(entry, expectedRevision: nil)
    }

    /// `takenFromVial` is the user's yes to "Was it taken from this vial?", as in `log`.
    func updateDose(_ record: GooseDoseRecord, note: String? = nil, presentKeys: Set<String>? = nil,
                    takenFromVial: Bool? = nil) async throws {
        let event = try Self.event(record, sourceKind: .manual, utcOffsetSeconds: record.utcOffsetSeconds, note: note ?? "")
        try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            try await store.updateDose(event, presentKeys: presentKeys, takenFromVial: takenFromVial.map { $0 ? [event.id] : [] })
        }
    }

    func deleteDose(id: String) async throws -> Bool {
        try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            return try await store.deleteDose(id)
        }
    }

    /// Deletes a dose with a durable undo receipt (`deleteDoseForUndo` / `restoreDeletedDose`).
    func deleteDoseForUndo(id: String, operationId: String) async throws -> Bool {
        try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            return try await store.deleteDoseForUndo(id, operationId: operationId, journalOnly: false)
        }
    }

    /// Restores a dose deleted via `deleteDoseForUndo`.
    func restoreDeletedDose(id: String, operationId: String) async throws -> Bool {
        try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            return try await store.restoreDeletedDose(id, operationId: operationId)
        }
    }

    // MARK: Undo, by the core's own list

    /// What can still be undone, newest first: one entry for each tap, the same after a restart, from both stores. A journal that does not
    /// open holds back nothing of the strap's store.
    func undoable() async throws -> [UndoableOperation] {
        let time = sessionClock.snapshot(), nowMs = time.epochMillis, zone = PkZone.timeZone(time.zone)
        let nights: [UndoableOperation]
        do {
            nights = try await withStrapStore { whoop, _ in
                try await CanBeUndone.list(strap: whoop, journal: nil, zone: zone, nowMs: nowMs)
            }
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            try Task.checkCancellation()
            let doses = try await withJournal { journal, _ in try await journal.undoable(nowMs: nowMs) }
            guard !doses.isEmpty else { throw error }
            return CanBeUndone.newestFirst(doses)
        }
        try Task.checkCancellation()
        do {
            let doses = try await withJournal { journal, _ in try await journal.undoable(nowMs: nowMs) }
            return CanBeUndone.newestFirst(doses + nights)
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            try Task.checkCancellation()
            guard !nights.isEmpty else { throw error }
            return nights
        }
    }

    /// Puts back everything that one tap changed, or nothing. It throws when nothing was put back: `GooseNotUndone` has the
    /// words for something newer in the way.
    func undo(operationId: String) async throws {
        try await liveWrite { owner, generation in
            let answer: UndoAnswer
            if CanBeUndone.isOfTheStrap(operationId) {
                let whoop = try await owner.requireStrapStore()
                try await owner.validateWrite(generation)
                let time = owner.sessionClock.snapshot()
                let undone = try await CanBeUndone.undo(operationId, strap: whoop, zone: .timeZone(time.zone), nowMs: time.epochMillis)
                answer = undone.answer
                if case .done = answer, let day = undone.day {
                    await owner.rescoreAfterMutation(whoop, day: day)
                }
            } else {
                let journal = try owner.requireBiohackStore()
                try await owner.validateWrite(generation)
                answer = try await journal.undo(operationId: operationId, nowMs: owner.clockMs())
            }
            guard try Self.isUndone(answer) else { throw GooseStoreError.undoIsOver }
        }
    }

    /// Commits an immutable `PendingDoseCommit`. The store asks whether its vial can give it (`VialRule`), with the user's yes that
    /// the draft holds, and read-back is verified so display-vs-save divergence is structurally impossible.
    func commitPendingDose(_ commit: PendingDoseCommit,
                           past: GoosePastInstant? = nil) async throws -> (doseId: String, sentence: String) {
        let time = sessionClock.snapshot(), tapMs = time.epochMillis
        let event = try commit.event(tapMs: tapMs)
        if let past { try Self.verify(past, epochSec: event.takenAtEpochSec, zone: time.zone) }
        let doseId = try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            let receipt = try await store.commitDoseWithReceipt(
                event, stackCaptureId: "commit:\(commit.draft.requestId)", commitUtcMs: tapMs,
                requestId: commit.draft.requestId, payloadHash: commit.draftHash,
                takenFromVial: commit.draft.takenFromVial ? [event.id] : [])
            return try Self.storedDoseId(receipt, of: event)
        }
        return (doseId, commit.sentence())
    }

    /// How every program stands (`BiohackStore.programOverview`): the one answer the Programs page, a program's own page and the
    /// program form read. It writes nothing.
    func programOverview() async throws -> [ProgramOverview] {
        try await withJournal { journal, _ in
            let time = self.sessionClock.snapshot()
            return try await journal.programOverview(nowEpochSec: time.epochSeconds, zone: .timeZone(time.zone))
        }
    }

    /// What the core says about a vial that is being typed (`BiohackStore.vialDraft`). It writes nothing.
    func vialDraft(_ draft: VialDraft) async throws -> VialDraftAnswer {
        try await withJournal { journal, _ in
            let time = self.sessionClock.snapshot()
            return try await journal.vialDraft(draft, nowEpochSec: time.epochSeconds, zone: .timeZone(time.zone))
        }
    }

    /// The vial and the dose it draws, in one write with one Undo (`BiohackStore.saveVial`).
    @discardableResult
    func saveVial(_ draft: VialDraft, expectedRevision: UInt64? = nil,
                  confirmation: VialConfirmation? = nil) async throws -> InventoryLot {
        try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            try await owner.checkRevision(expectedRevision ?? confirmation?.revision, in: store)
            let time = owner.sessionClock.snapshot()
            return try await store.saveVial(draft, nowEpochSec: time.epochSeconds, zone: .timeZone(time.zone),
                                            confirmation: confirmation)
        }
    }

    func reconstituteVial(_ input: ReconstituteVialInput) async throws -> ReconstitutedVialResult {
        try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            return try await store.reconstituteAndActivateVial(input)
        }
    }

    /// Commits a staged stack whole or not at all, with the recipe it may also store, in one write. Returns the stored doses.
    func commitPendingStack(_ commits: [PendingDoseCommit], stackName: String?,
                            past: GoosePastInstant? = nil) async throws -> (results: [(doseId: String, sentence: String)], taken: GooseTaken?) {
        guard !commits.isEmpty else { return ([], nil) }
        let time = sessionClock.snapshot(), tapMs = time.epochMillis
        let events = try commits.map { commit -> (PendingDoseCommit, DoseEvent) in
            let event = try commit.event(tapMs: tapMs)
            if let past { try Self.verify(past, epochSec: event.takenAtEpochSec, zone: time.zone) }
            return (commit, event)
        }
        let trimmedName = stackName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let stackId = "stack:\(nextId("sc", atMs: tapMs))"
        return try await liveWrite { owner, generation -> (results: [(doseId: String, sentence: String)], taken: GooseTaken?) in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            var recipe: StackRecipeRecord?
            if !trimmedName.isEmpty {
                let recipeId = await owner.nextId("r", atMs: tapMs)
                recipe = try StackRecipeRecord(id: "sr-\(recipeId)", name: trimmedName, of: events.map(\.1), savedAtSec: tapMs / 1_000)
            }
            // Every dose and the recipe, or none of it, under one receipt; a refusal names the dose (`DoseStackCommitError`).
            let receipt = try await store.commitDoseStackWithReceipt(
                events.map(\.1), stackCaptureId: stackId, commitUtcMs: tapMs,
                requestId: commits.map(\.draft.requestId).joined(separator: "+"), payloadHash: commits.map(\.draftHash).joined(separator: "+"),
                takenFromVial: Set(events.compactMap { $0.0.draft.takenFromVial ? $0.1.id : nil }), recipe: recipe)
            // The answer to a tap that arrives again after its doses were removed: nothing is stored.
            if receipt.status == "UNDONE" { throw GooseStoreError.removedSince }
            let stored = Dictionary(events.map { ($0.1.id, $0.0.sentence()) }, uniquingKeysWith: { first, _ in first })
            let results = receipt.insertedDoseIds.map { (doseId: $0, sentence: stored[$0] ?? "") }
            // The same receipt a due stack gets, so both are undone the same way.
            let taken = GooseTaken(doseIds: receipt.insertedDoseIds, group: IntakeGroupUndoReceipt(
                stackCaptureId: receipt.stackCaptureId, groupId: receipt.stackCaptureId, groupTitle: trimmedName,
                dayIso: time.logicalDate.description,
                itemReceipts: [], committedAtMs: receipt.commitUtcMs))
            return (results, taken)
        }
    }

    func applyJournalBehaviour(_ change: BehaviourCheckInFieldChange, dayIso: String) async throws {
        switch change {
        case .bool(let question, let answeredYes):
            let trimmed = question.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { throw GooseStoreError.rejected }
            try await liveWrite { owner, generation in
                let store = try await owner.requireStrapStore()
                try await owner.validateWrite(generation)
                if let answeredYes {
                    let kept = try await store.upsertJournal([JournalEntry(day: dayIso, question: trimmed, answeredYes: answeredYes, notes: nil)],
                                                             deviceId: JournalRead.nativeSource)
                    if let answer = kept.first, let number = answer.numericValue {
                        throw PkInvalidArgument(GooseFormatter.numberStays(trimmed, at: number), forTheUser: true)
                    }
                } else {
                    // A page shows yes or no and clears no more than that. A number or a note it does not show is not taken along unasked.
                    let there = try await store.journalEntries(deviceId: JournalRead.nativeSource, from: dayIso, to: dayIso)
                        .first { JournalEntry.normalizedQuestion($0.question) == JournalEntry.normalizedQuestion(trimmed) }
                    if let number = there?.numericValue {
                        throw PkInvalidArgument(GooseFormatter.numberStays(trimmed, at: number), forTheUser: true)
                    }
                    if let note = there?.notes?.trimmingCharacters(in: .whitespacesAndNewlines), !note.isEmpty {
                        throw PkInvalidArgument("\(trimmed) has a note, so the answer stays", forTheUser: true)
                    }
                    try await store.deleteJournal(deviceId: JournalRead.nativeSource, day: dayIso, question: there?.question ?? trimmed, nowMs: owner.clockMs())
                }
            }

        case .numeric(let question, let value):
            let trimmed = question.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { throw GooseStoreError.rejected }
            if let value, !value.isFinite {
                throw PkInvalidArgument("Invalid number for \(trimmed)", forTheUser: true)
            }
            try await liveWrite { owner, generation in
                let store = try await owner.requireStrapStore()
                try await owner.validateWrite(generation)
                let there = try await store.journalEntries(deviceId: JournalRead.nativeSource, from: dayIso, to: dayIso)
                    .first { JournalEntry.normalizedQuestion($0.question) == JournalEntry.normalizedQuestion(trimmed) }
                let targetQuestion = there?.question ?? trimmed
                if let value {
                    _ = try await store.upsertJournal(
                        [JournalEntry(day: dayIso, question: targetQuestion, answeredYes: value > 0, notes: nil, numericValue: value)],
                        deviceId: JournalRead.nativeSource,
                        replacesNumber: true
                    )
                } else if let existing = there,
                          let note = existing.notes?.trimmingCharacters(in: .whitespacesAndNewlines),
                          !note.isEmpty {
                    _ = try await store.upsertJournal(
                        [JournalEntry(day: dayIso, question: existing.question, answeredYes: existing.answeredYes, notes: note, numericValue: nil)],
                        deviceId: JournalRead.nativeSource,
                        replacesNumber: true
                    )
                } else {
                    try await store.deleteJournal(deviceId: JournalRead.nativeSource, day: dayIso, question: targetQuestion, nowMs: owner.clockMs())
                }
            }

        case .dayNote(let text):
            try await liveWrite { owner, generation in
                let store = try await owner.requireStrapStore()
                try await owner.validateWrite(generation)
                _ = try await JournalCatalog.setDailyNote(in: store, dayIso: dayIso, text: text, nowMs: owner.clockMs())
            }

        case .addCustom(let record):
            let trimmed = record.title.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { throw GooseStoreError.rejected }
            try await liveWrite { owner, generation in
                let biohack = try owner.requireBiohackStore()
                try await owner.validateWrite(generation)
                let existing = try await biohack.listCustomBehaviours(activeOnly: false)
                let next = existing.filter {
                    $0.id != record.id && $0.title.caseInsensitiveCompare(record.title) != .orderedSame
                } + [record]
                _ = try await biohack.replaceCustomBehaviours(next)
            }
        }
    }

    func setJournalAnswer(dayIso: String, question: String, answeredYes: Bool?) async throws {
        try await applyJournalBehaviour(.bool(question: question, answeredYes: answeredYes), dayIso: dayIso)
    }

    /// Adds a compound the wearer made. The core makes its id, and never writes it over one that is there (`addCompound`).
    func addCompound(_ new: NewCompound) async throws -> CompoundAdded {
        try await liveWrite { owner, generation in
            let store = try owner.requireBiohackStore()
            try await owner.validateWrite(generation)
            return try await store.addCompound(new)
        }
    }

    @discardableResult
    func saveFoodRecipe(mealId: String, entryIds: [String]? = nil, expectedRevision: Int64? = nil) async throws -> String {
        try await liveWrite { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            let selected = entryIds ?? [mealId]
            let entries = try await store.foodLogEntries(ids: selected)
            guard entries.count == selected.count, let stored = entries.first(where: { $0.id == mealId }),
                  entries.allSatisfy({ $0.day == stored.day }) else { throw GooseStoreError.mealGone }
            if let expectedRevision, expectedRevision > 0, Int64(stored.updatedAt) != expectedRevision {
                throw PkInvalidArgument("This meal was changed since it was opened. Reload and try again.", forTheUser: true)
            }
            let now = owner.clock(), stamp = Int(now.timeIntervalSince1970)
            var recipeId = "recipe-\(stamp)-\(UUID().uuidString.prefix(6).lowercased())"
            if recipeId == stored.id {
                recipeId = "recipe-\(stamp)-\(UUID().uuidString.lowercased())"
            }
            guard let recipe = FoodLog.recipe(name: stored.name, from: entries, servings: 1, id: recipeId, now: now),
                  try await store.saveFoodRecipe(recipe) else { throw GooseStoreError.rejected }
            return recipe.id
        }
    }

    func saveFoodRecipe(from entry: GooseFoodEntry) async throws {
        _ = try await saveFoodRecipe(mealId: entry.id, expectedRevision: nil)
    }

    // MARK: Nights, naps and workouts

    /// Adds a nap by the core's one door. It throws the core's reason when the nap was not saved.
    func logNap(startTs: Int, endTs: Int) async throws {
        try await liveWrite { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            try await CoreSleepActions.addNap(strapId: try GooseLiveInputs.reader(store).activeDeviceId, start: startTs, end: endTs,
                                              store: store, now: Int(owner.clock().timeIntervalSince1970))
            await owner.rescoreAfterMutation(store, day: StoreReader.sleepEndDayKey(endTs))
        }
    }

    func readSleepEditor(_ ref: NightRef, draft: SleepEditIntent, zone: String) async throws -> (SleepEditorRead, UInt64) {
        try await withStrapStore { store, generation in
            let editor = SleepEditor(store: store, now: Int(self.clock().timeIntervalSince1970), zoneIdentifier: zone)
            return (try await editor.sleepEditor(ref, draft: draft), generation)
        }
    }

    func commitSleep(_ ref: NightRef, intent: SleepEditIntent, zone: String, expected: UInt64,
                     actionId: String) async throws -> UndoableOperation {
        try await liveWrite { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            let time = owner.sessionClock.snapshot()
            guard time.zone.identifier == zone else { throw SleepWriteRefusal.sleepChanged }
            let editor = SleepEditor(store: store, now: Int(time.epochSeconds), zoneIdentifier: zone)
            let result = try await editor.commitSleepEdit(ref, intent: intent, expectedGeneration: Int64(bitPattern: expected),
                                                         actualGeneration: Int64(bitPattern: generation), actionId: actionId)
            await owner.rescoreAfterMutation(store, day: ref.logicalDay)
            if case .times(_, let end, _) = intent {
                let day = StoreReader.sleepEndDayKey(end)
                if day != ref.logicalDay { await owner.rescoreAfterMutation(store, day: day) }
            }
            return UndoableOperation(id: result.undoId, kind: result.kind, name: result.name, counts: [:],
                                     madeAtMs: result.madeAtMs, endsAtMs: result.endsAtMs, day: ref.logicalDay)
        }
    }

    /// Sets the stages of the night the page showed. A page that showed none names none.
    func editSleepStages(night: NightRef?, stages: [StageSegment]) async throws {
        guard let night else { throw SleepWriteRefusal.sleepChanged }
        try await liveWrite { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            try await CoreSleepActions.editStages(night, stages: stages, store: store, now: Int(owner.clock().timeIntervalSince1970))
            await owner.rescoreAfterMutation(store, day: night.logicalDay)
        }
    }

    /// Puts back the times and stages from before the first edit.
    func undoSleepEdit(night: NightRef?) async throws {
        guard let night else { throw SleepWriteRefusal.sleepChanged }
        try await liveWrite { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            try await CoreSleepActions.undoEdit(night, store: store, now: Int(owner.clock().timeIntervalSince1970))
            await owner.rescoreAfterMutation(store, day: night.logicalDay)
        }
    }

    // What a delete below answers is its entry in `undoable`: it has the name for the notice, and its id brings all of it back (`undo`).

    /// Deletes a night or a nap, all its parts.
    func deleteNight(_ night: NightRef) async throws -> UndoableOperation {
        try await deleteFromTheStrapStore(or: SleepWriteRefusal.sleepChanged) {
            try await CoreSleepActions.deleteNight(night, store: $0, nowMs: $1)
        }
    }

    /// Deletes a workout with what was recorded and said of it. `key` names the strap that its row stands under.
    /// A replay of a committed delete can succeed with no remaining Undo.
    func deleteWorkout(_ key: WorkoutKey, actionId: String = UUID().uuidString) async throws -> UndoableOperation? {
        try await liveWrite(redraws: false) { owner, generation in
            let store = try await owner.requireStrapStore()
            let revision = try CoreWrite.workoutDeleteRevision(store: store, actionId: actionId)
            try await owner.validateWrite(generation)
            let time = owner.sessionClock.snapshot()
            let deletion = try await CoreWrite.deleteWorkout(key, store: store, nowMs: time.epochMillis,
                                                             actionId: actionId, source: time.mode, expectedRevision: revision)
            if !deletion.replayed {
                if let day = deletion.tap.day { await owner.rescoreAfterMutation(store, day: day) }
                await owner.onStoreCommitted(generation: generation)
            }
            guard deletion.undoAvailable else { return nil }
            return CanBeUndone.operation(deletion.tap, zone: .timeZone(time.zone), nowMs: time.epochMillis)
        }
    }

    /// Deletes an ECG recording with its trace. A delete that was confirmed stays one, also when the phone dies now.
    func deleteRecording(id: String) async throws -> UndoableOperation {
        try await deleteFromTheStrapStore(or: GooseStoreError.notFound) {
            let tap = try await $0.deleteEcgReading(id: id, nowMs: $1)
            try await $0.forceToDisk()
            return tap
        }
    }

    /// Deletes a food that the user made. Meals logged from it stay.
    func deleteOwnFood(id: String) async throws -> UndoableOperation {
        try await deleteFromTheStrapStore(or: GooseStoreError.notFound) { try await $0.deleteCustomFood(id: id, nowMs: $1) }
    }

    private func deleteFromTheStrapStore(or gone: any Error,
                                         _ delete: @Sendable (WhoopStore, Int64) async throws -> UndoTap?) async throws -> UndoableOperation {
        try await liveWrite { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            let time = owner.sessionClock.snapshot(), nowMs = time.epochMillis
            guard let tap = try await delete(store, nowMs) else { throw gone }
            if let day = tap.day {
                await owner.rescoreAfterMutation(store, day: day)
            }
            return CanBeUndone.operation(tap, zone: .timeZone(time.zone), nowMs: nowMs)
        }
    }

    /// Re-scores the window covering `day` inside the admitted write lease before `onStoreCommitted` / `onRefresh`
    /// fire, so Today, Sleep, and Strain read updated `dailyMetric` figures immediately after an edit, delete, or undo.
    private func rescoreAfterMutation(_ store: WhoopStore, day: String) async {
        guard !day.isEmpty, let reader = try? GooseLiveInputs.reader(store) else { return }
        let anchorDay = sessionClock.snapshot().civilDayKey
        var minimumDays = 21
        if let target = PkLocalDate(iso: day), let anchor = PkLocalDate(iso: anchorDay), anchor.epochDay >= target.epochDay {
            minimumDays = min(365, max(minimumDays, Int(anchor.epochDay - target.epochDay) + 1))
        }
        _ = await CoreAnalysis.rescoreAfterEdit(store: store, deviceId: reader.activeDeviceId, day: day,
                                                days: minimumDays, registeredWhoopIds: reader.registeredWhoopIds)
    }

    /// On covers `dayIso` and every day after it; off ends it now. For a day that is over (`pastDay`) both change that one
    /// day alone. A day inside a longer rest period cannot be taken out of it, and the refusal says so. `mode` is not read:
    /// `GooseAppModel.setRestMode` still passes one.
    func setRestMode(enabled: Bool, dayIso: String, pastDay: Bool = false, mode _: GooseDataMode = .live) async throws {
        try await liveWrite { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            // The strap the reads and the scoring use, under its token: the store refuses a window under a raw device id.
            guard let device = SleepOverrideDevice(try GooseLiveInputs.reader(store).activeDeviceId) else { throw GooseStoreError.unavailable }
            if pastDay {
                let covering = try JournalRead.restWindows(store: store, owner: device).first { Self.covers($0, dayIso) }
                if enabled, covering != nil { return }
                if !enabled {
                    guard let covering else { return }
                    guard covering.startDay == dayIso, covering.endDay == dayIso else { throw GooseRestModeError.insideLongerPeriod }
                    _ = try await store.removeRestModeWindow(owner: device, dayIso: dayIso)
                    return
                }
            }
            let record = enabled
                ? SleepOverrideDevice.RestWindow(deviceToken: device.token, startDay: dayIso, endDay: pastDay ? dayIso : nil)
                : nil
            try JournalRead.updateRestWindow(store: store, owner: device, record: record, now: owner.clock())
        }
    }

    /// Whether Rest Mode is on at `now` for the active strap. A window already closed stays stored as history and is off.
    nonisolated static func isRestModeOn(_ store: WhoopStore, now: Date) throws -> Bool {
        guard let device = SleepOverrideDevice(try GooseLiveInputs.reader(store).activeDeviceId),
              let window = try JournalRead.latestRestWindow(store: store, owner: device, now: now) else { return false }
        if let expires = window.expiresAtEpochMs { return Int(now.timeIntervalSince1970 * 1_000) < expires }
        return window.endDay.map { StoreReader.localDayKey(now) <= $0 } ?? true
    }

    /// Whether any rest period covers `dayIso`: what the switch shows on a day that is over.
    nonisolated static func isRestDay(_ store: WhoopStore, dayIso: String) throws -> Bool {
        guard let device = SleepOverrideDevice(try GooseLiveInputs.reader(store).activeDeviceId) else { return false }
        return try JournalRead.restWindows(store: store, owner: device).contains { covers($0, dayIso) }
    }

    private nonisolated static func covers(_ window: SleepOverrideDevice.RestWindow, _ dayIso: String) -> Bool {
        window.startDay <= dayIso && (window.endDay.map { dayIso <= $0 } ?? true)
    }

    /// Saves a typed workout by the core's one door, which checks its times and values in the same transaction. It names the
    /// row it wrote. With `replacing` it changes that one, under the strap it was recorded with: a value that is not given stays as
    /// it was, and what was recorded of it goes along to a new start or sport. `undoId` is the id of its Undo from then on.
    func logWorkout(_ typed: CoreWrite.TypedWorkout, keepOverlap: Bool, replacing old: WorkoutKey? = nil,
                    past: GoosePastInstant? = nil, undoId: String = UndoTap.newId()) async throws -> WorkoutKey {
        return try await liveWrite { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            let time = owner.sessionClock.snapshot()
            if let past { try Self.verify(past, epochSec: Int64(typed.start), zone: time.zone) }
            let key = try await CoreWrite.saveWorkout(typed, deviceId: try old?.deviceId ?? GooseLiveInputs.reader(store).activeDeviceId,
                                                      replacing: old, keepOverlap: keepOverlap, store: store,
                                                      now: Int(time.epochSeconds), undoId: undoId)
            if let day = [old?.startTs, key.startTs].compactMap({ $0 }).map({ StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval($0)), timeZone: time.zone) }).min() {
                await owner.rescoreAfterMutation(store, day: day)
            }
            return key
        }
    }

    // MARK: The running workout

    /// Keeps the running workout, so that it is there after a restart. No page reads it from the store while it runs, so
    /// nothing is drawn again.
    func saveRunningWorkout(_ workout: WorkoutRecordingTimeline) async throws {
        try await liveWrite(redraws: false) { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            try await CoreWrite.saveRunningWorkout(workout, store: store)
        }
    }

    /// The core's five zones for a workout that begins at `start` (`CoreRead.heartRateZones(forWorkoutFrom:)`), or nil
    /// while a resting or a maximum heart rate is missing.
    func workoutZones(from start: Int) async throws -> HRZoneSet? {
        try await withStrapStore { whoop, _ in
            try await CoreRead.heartRateZones(forWorkoutFrom: start, reader: GooseLiveInputs.reader(whoop))
        }
    }

    /// The first beat of the core's zone 4, from the answer "Time in zones" counts in: the zones of the day a running
    /// workout began on, else of `day`. Nil when the core gives no zones, and no number of the phone's own stands in.
    nonisolated static func zone4Bpm(_ whoop: WhoopStore, reader: StoreReader, day: String) async -> Int? {
        let start = (try? await CoreWrite.runningWorkout(store: whoop))?.startUnixSeconds
        let zones: HRZoneSet?
        if let start {
            zones = try? await CoreRead.heartRateZones(forWorkoutFrom: Int(start), reader: reader)
        } else {
            zones = try? await CoreRead.heartRateZones(for: day, reader: reader)
        }
        return zones?.zones.first { $0.number == 4 }?.firstBpm
    }

    func runningWorkout() async throws -> WorkoutRecordingTimeline? {
        try await withStrapStore { whoop, _ in try await CoreWrite.runningWorkout(store: whoop) }
    }

    func discardRunningWorkout() async throws {
        try await liveWrite(redraws: false) { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            try await CoreWrite.discardRunningWorkout(store: store)
        }
    }

    /// Ends the running workout at `end`. Nil when none is running any more, so a second Finish changes nothing.
    func finishRunningWorkout(at end: Date, keepShort: Bool) async throws -> WorkoutKey? {
        try await liveWrite { owner, generation in
            let store = try await owner.requireStrapStore()
            try await owner.validateWrite(generation)
            let reader = try GooseLiveInputs.reader(store)
            let key = try await CoreWrite.finishWorkout(store: store, deviceId: reader.activeDeviceId, at: end.timeIntervalSince1970,
                                                        body: try await CoreRead.workoutBody(at: end, reader: reader), keepShort: keepShort)
            if let key {
                await owner.rescoreAfterMutation(store, day: StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval(key.startTs))))
            }
            return key
        }
    }

    /// A past-day write lands only at the instant it was resolved to, on its civil day and offset in the phone's zone now.
    nonisolated static func verify(_ past: GoosePastInstant, epochSec: Int64, zone: TimeZone = .current) throws {
        let at = Date(timeIntervalSince1970: TimeInterval(epochSec))
        guard epochSec == past.epochSec, zone.identifier == past.zoneId, zone.secondsFromGMT(for: at) == past.offsetSec,
              PkLocalDate(epochSec: epochSec, zone: .timeZone(zone)) == past.day else { throw GooseStoreError.zoneChanged }
    }

    /// `utcOffsetSeconds`: only for a write that bypasses `logDose`'s stamp (`take`); `nil` leaves it to the store.
    private static func event(_ r: GooseDoseRecord, sourceKind: DoseSourceKind,
                              utcOffsetSeconds: Int? = nil, note: String = "") throws -> DoseEvent {
        let spec = PkCompoundCatalog.findByIdOrAlias(r.compoundId)
        let quantity = DoseQuantity(r.amount, r.unit)
        let unknown = (r.doseUnknown ?? false) || r.journalQuantity != nil
        let origin: DoseRouteOrigin = if let route = r.route {
            .recorded(route)
        } else if r.routeUnrecorded == true {
            .omitted
        } else {
            .recorded(spec?.defaultRoute ?? .oral)
        }
        return try DoseEvent(r.id, spec?.id ?? r.compoundId, spec?.name ?? r.compoundId,
                             (unknown || quantity.family != .mass) ? 0 : quantity.toCanonical(),
                             r.takenAtEpochSec, spec?.halfLifeHours ?? 0,
                             doseAmount: unknown ? 0 : r.amount, doseUnit: r.unit,
                             route: origin.recordedRoute ?? .oral,
                             formulation: r.formulation ?? spec?.defaultFormulation ?? .immediateRelease,
                             fedState: r.fedState ?? .auto, scheduleId: r.scheduleId,
                             doseUnknown: unknown, note: note,
                             overrideHalfLifeHours: r.overrideHalfLifeHours,
                             sourceKind: sourceKind, externalRefId: r.externalRefId,
                             journalQuantity: unknown ? r.journalQuantity : nil,
                             utcOffsetSeconds: utcOffsetSeconds,
                             injectionSite: r.injectionSite, programId: r.programId,
                             lotId: r.lotId, presetId: r.presetId,
                             stackCaptureId: r.stackCaptureId,
                             scheduleStepIndex: r.scheduleStepIndex, trialId: r.trialId,
                             routeOrigin: origin)
    }

    // MARK: Vault

    struct VaultResult: Sendable, Equatable {
        let fileName: String
        /// The core's words (`VaultExport.said`).
        let said: String
    }

    /// Writes the vault, which the core has read back whole. Fails closed, never crashes.
    func exportVault() async throws -> VaultResult {
        try await admission.withSendableWriter(.archiveExport) { _ in
            try await self.resumeAfterPreSwapCloseFailure()
            return try await self.exportLiveVault()
        }
    }

    nonisolated static func vaultExportDirectory() throws -> URL {
        var dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("goose-vault-exports", isDirectory: true)
        try FileManager.default.createDirectory(
            at: dir,
            withIntermediateDirectories: true,
            attributes: [.protectionKey: FileProtectionType.complete]
        )
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? dir.setResourceValues(values)
        return dir
    }

    private func exportLiveVault() async throws -> VaultResult {
        let store = try requireBiohackStore()
        let nowMs = clockMs()
        let vault = try await store.exportVault(nowMs: nowMs)
        let fm = FileManager.default
        let dir = try Self.vaultExportDirectory()
        for existing in (try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
        where existing.lastPathComponent.hasPrefix("goose-vault-") && existing.pathExtension == "json" {
            try? fm.removeItem(at: existing)
        }
        if let docs = try? fm.url(for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: false) {
            for legacy in (try? fm.contentsOfDirectory(at: docs, includingPropertiesForKeys: nil)) ?? []
            where legacy.lastPathComponent.hasPrefix("goose-vault-") && legacy.pathExtension == "json" {
                try? fm.removeItem(at: legacy)
            }
        }
        let name = "goose-vault-\(nowMs).json"
        var target = dir.appendingPathComponent(name)
        try Data(vault.json.utf8).write(to: target, options: [.atomic, .completeFileProtection])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? target.setResourceValues(values)
        return VaultResult(fileName: name, said: vault.said)
    }
}

/// What one tap on Take stored, for its one Undo.
struct GooseTaken: Sendable, Equatable {
    let doseIds: [String]
    /// The core's receipt.
    let group: IntakeGroupUndoReceipt
}

enum GooseTakeError: LocalizedError, Equatable {
    case alreadyTaken, notDue, unknownCompound(String), vialExpired(String)

    var errorDescription: String? {
        switch self {
        case .alreadyTaken: "It is already logged."
        case .notDue: "It is no longer due."
        case .vialExpired(let vial): "\(vial) has expired."
        case .unknownCompound(let id): "\(GooseSnapshotStore.compoundName(id)) is not in your compounds, so its dose cannot be logged from here."
        }
    }
}

enum GooseStoreError: Error, Equatable, LocalizedError {
    /// The store could not open (App Group refused, phone locked before first unlock, newer schema).
    case unavailable
    case readFailed(String)
    /// The store refused the record as invalid (an out-of-range value).
    case rejected
    /// Undo found no such dose to remove.
    case notFound
    /// The meal to change was deleted since the page was read.
    case mealGone
    /// The 15 minutes are over, or it was undone already.
    case undoIsOver
    /// A past-day entry no longer names the same day and time in the phone's zone (the zone changed before the write).
    case zoneChanged
    /// The launch has no store that keeps a running workout: a golden fixture.
    case notInSample
    /// The same save arrived again after what it stored was removed, so nothing was stored.
    case removedSince

    var errorDescription: String? {
        switch self {
        case .unavailable: "The store is not available right now."
        case .readFailed(let reason): "The store could not be read. \(reason)"
        case .rejected: "The values are out of range."
        case .notFound: "That dose is no longer in the store."
        case .mealGone: "That meal is no longer in the store."
        case .undoIsOver: "That can no longer be undone."
        case .zoneChanged: "The time zone changed, so that day and time now mean a different moment."
        case .notInSample: "Sample data does not keep this."
        case .removedSince: "This was saved before and then removed, so nothing was stored now. Open the form again to log it."
        }
    }
}
