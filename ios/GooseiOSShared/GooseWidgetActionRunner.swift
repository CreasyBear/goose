import Foundation
import GooseBiohack
import GooseAppState
import GooseCore
import Darwin
import struct StrandCore.GooseClock

/// The work behind the dose widget's buttons and timeline, shared by the widget's AppIntents and the app, and free of
/// WidgetKit so it runs under unit tests. An actor, so every SQLite open and write happens off the main actor; each
/// action opens `goose_biohack.sqlite` in the App Group container (suspension notifications on), persists durable write
/// intent before mutating, acts, reconciles `UNUserNotificationCenter` directly via `GooseNotificationReconciler` (even
/// when the host app is terminated), republishes the widget snapshot, posts `GooseDarwinSync`, and lets the store go
/// before it returns, so the widget process holds no file lock once the intent finishes (`0xdead10cc`).
actor GooseWidgetActionRunner {
    private enum ReminderAction: Sendable { case take, snooze, undo }

    private enum CommitState: Sendable {
        case notCommitted
        case committed(postCommitSyncNotice: GooseTakeNotice)
        case uncertain(verificationNotice: GooseTakeNotice)
    }

    private struct CommandOutcome<T: Sendable>: Sendable {
        let value: T
        let state: CommitState
    }

    /// nil when this signature has no App Group container (free Apple ID, extension provisioning refused): every action
    /// is then a no-op and the widget says "Open Goose to finish setup".
    private let storeDirectory: URL?
    private let prefs: GooseDosePrefs?
    private let timeZone: TimeZone
    private let nowMs: @Sendable () -> Int64
    private let notify: @Sendable () -> Void
    private let notificationCenter: any GooseNotificationCenter
    private let privateDirectory: URL?
    private let groupId: String?

    init(storeDirectory: URL?, prefs: GooseDosePrefs?, timeZone: TimeZone = .autoupdatingCurrent,
         nowMs: @escaping @Sendable () -> Int64 = { GooseClock.live().snapshot().epochMillis },
         notify: @escaping @Sendable () -> Void = { GooseDarwinSync.post() },
         notificationCenter: any GooseNotificationCenter = SystemNotificationCenter(),
         privateDirectory: URL? = nil,
         groupId: String? = nil) {
        self.notify = notify
        self.storeDirectory = storeDirectory
        self.prefs = prefs.map { GooseDosePrefs(defaults: $0.defaults, directory: storeDirectory) }
        self.timeZone = timeZone
        self.nowMs = nowMs
        self.notificationCenter = notificationCenter
        self.privateDirectory = privateDirectory
        self.groupId = groupId
    }

    /// The widget process's runner: the App Group container and defaults, or neither.
    static func appGroup() -> GooseWidgetActionRunner {
        guard let directory = WidgetSnapshot.sharedContainer(), let defaults = UserDefaults(suiteName: WidgetSnapshot.suiteName)
        else { return GooseWidgetActionRunner(storeDirectory: nil, prefs: nil) }
        let clock = GooseClock.live()
        let isExtension = Bundle.main.bundleURL.pathExtension == "appex"
        return GooseWidgetActionRunner(
            storeDirectory: directory,
            prefs: GooseDosePrefs(defaults: defaults),
            timeZone: clock.snapshot().zone,
            nowMs: { clock.snapshot().epochMillis },
            notificationCenter: SystemNotificationCenter(),
            privateDirectory: isExtension ? nil : WidgetSnapshot.privateStoreDirectory(),
            groupId: isExtension ? nil : WidgetSnapshot.suiteName
        )
    }

    var isAvailable: Bool { storeDirectory != nil && prefs != nil }

    /// Why the last tap on Take or Undo did nothing.
    var notice: GooseTakeNotice? {
        guard let prefs, prefs.externalGeneration != nil else { return nil }
        return prefs.notice(nowMs: nowMs())?.notice
    }

    private static func request(store: SqliteBiohackStore, prefs: GooseDosePrefs, nowMs: Int64, timeZone: TimeZone) -> WidgetRequest {
        WidgetRequest(store: store, nowMs: nowMs, timeZone: timeZone, hidden: prefs.hideCompoundNames,
                      liveGeneration: { prefs.externalGeneration }, token: { prefs.scheduleToken($0) },
                      beforeTake: { try prefs.stageTake($0, card: $1, generation: $2) })
    }

    static func projection(store: SqliteBiohackStore, prefs: GooseDosePrefs, nowMs: Int64,
                           timeZone: TimeZone, commandHeld: Bool = false) async throws -> WidgetProjection {
        guard let directory = prefs.directory, prefs.externalGeneration != nil else { throw POSIXError(.EACCES) }
        let descriptor = try commandLock(directory, alreadyHeld: commandHeld)
        defer { if descriptor >= 0 { close(descriptor) } }
        prefs.enforcePrivacy()
        try await prefs.recoverTake(in: store, nowMs: nowMs)
        prefs.pruneExpiredReceipt(nowMs: nowMs)
        return try await GooseCore.widget(request(store: store, prefs: prefs, nowMs: nowMs, timeZone: timeZone))
    }

    /// Both Log and Take reach this path. Only a committed request can replace the
    /// Undo reference. Replay can recover a missing publication after process death.
    func take(scheduleId handle: String, dayIso: String, card: String?) async -> IntakeCommitResult? {
        let answer = await act(onFailure: .notRead) { store, prefs -> CommandOutcome<WidgetCommandReceipt> in
            let now = self.nowMs()
            do {
                let request = Self.request(store: store, prefs: prefs, nowMs: now, timeZone: self.timeZone)
                let result = try await GooseCore.applyWidget(WidgetCommand(request, action: .take(schedule: handle, day: dayIso, card: card)))
                guard let generation = prefs.externalGeneration else {
                    return CommandOutcome(value: .stale, state: .notCommitted)
                }
                switch result {
                case .take(.committed(let receipt), let replayed):
                    if !replayed {
                        prefs.saveReceipt(prefs.outward(receipt))
                    } else if prefs.storedReceipt == nil, let id = receipt.widgetRequestId, let card,
                              let active = try? await store.pendingWidgetTake(requestId: id, card: card, generation: generation, nowMs: now),
                              prefs.externalGeneration == generation, prefs.storedReceipt == nil {
                        prefs.saveReceipt(prefs.outward(active))
                    }
                    prefs.say(nil, atMs: now)
                    _ = await self.reconcileNotifications(
                        store: store,
                        prefs: prefs,
                        generation: generation,
                        nowMs: now,
                        action: .take
                    )
                    return CommandOutcome(value: result, state: .committed(postCommitSyncNotice: .savedNeedsSync))
                case .take(.alreadyLogged, _):
                    prefs.say(.alreadyLogged, atMs: now)
                    return CommandOutcome(value: result, state: .notCommitted)
                case .take(.notTakeable, _):
                    prefs.say(.notDue, atMs: now)
                    return CommandOutcome(value: result, state: .notCommitted)
                default:
                    prefs.say(.outOfDate, atMs: now)
                    return CommandOutcome(value: result, state: .notCommitted)
                }
            } catch {
                if let refusal = DoseRefusal(error) {
                    prefs.say(refusal.reason == .draftHashMismatch ? .outOfDate : .refused, atMs: now)
                    return CommandOutcome(value: .stale, state: .notCommitted)
                }
                // Uncertain Take error: if a keyed request was staged before commit, resolve against SQLite first
                // so a committed dose is NEVER reported as "Nothing was logged".
                if let generation = prefs.externalGeneration, prefs.hasPendingTake(for: generation) {
                    do {
                        if let recovered = try await prefs.resolvePendingTake(in: store, nowMs: now) {
                            prefs.say(nil, atMs: now)
                            _ = await self.reconcileNotifications(
                                store: store,
                                prefs: prefs,
                                generation: generation,
                                nowMs: now,
                                action: .take
                            )
                            return CommandOutcome(
                                value: .take(.committed(recovered), replayed: true),
                                state: .committed(postCommitSyncNotice: .savedNeedsSync)
                            )
                        }
                        // Confirmed absent in SQLite: fall through to honest pre-commit failure.
                    } catch {
                        // Cannot confirm whether the staged Take committed: keep pending marker & staged receipt on disk.
                        prefs.say(.takeVerificationNeeded, atMs: now)
                        return CommandOutcome(value: .stale, state: .uncertain(verificationNotice: .takeVerificationNeeded))
                    }
                }
                throw error
            }
        }
        if case .take(let result, _)? = answer { return result }
        return nil
    }

    /// The journal did not open or could not be read, so there is no new card. The last one says so.
    private func sayOnLastCard(_ notice: GooseTakeNotice, generation: Int64, atMs now: Int64) {
        guard let prefs, prefs.externalGeneration == generation else { return }
        prefs.say(notice, atMs: now)
        guard var last = prefs.held(nowSec: now / 1_000, zone: .timeZone(timeZone)), last.shut == nil else { return }
        last.notice = prefs.notice(nowMs: now)
        prefs.save(last.readOnly)
    }

    func snooze(slot: String?) async -> Bool {
        let tapped = nowMs()
        let answer = await act(onFailure: .snoozeNotRead) { store, prefs -> CommandOutcome<Bool> in
            guard let generation = prefs.externalGeneration else {
                return CommandOutcome(value: false, state: .notCommitted)
            }
            let request = Self.request(store: store, prefs: prefs, nowMs: self.nowMs(), timeZone: self.timeZone)
            do {
                let result = try await GooseCore.applyWidget(WidgetCommand(request, action: .snooze(slot: slot, tappedAtMs: tapped)))
                if case .snoozed = result {
                    prefs.say(nil, atMs: tapped)
                    _ = await self.reconcileNotifications(
                        store: store,
                        prefs: prefs,
                        generation: generation,
                        nowMs: tapped,
                        action: .snooze
                    )
                    return CommandOutcome(value: true, state: .committed(postCommitSyncNotice: .snoozedNeedsSync))
                }
            } catch BiohackStoreError.draftHashMismatch { /* stale offer */ }
            prefs.say(.notSnoozed, atMs: tapped)
            return CommandOutcome(value: false, state: .notCommitted)
        }
        return answer ?? false
    }

    /// Decode only after admission. Older receipt JSON has no request id. Core
    /// resolves its exact single-dose operation before authorising any reversal.
    func undo(receiptPayload: String) async -> UndoAnswer? {
        let answer = await act(onFailure: .undoNotRead) { store, prefs -> CommandOutcome<WidgetCommandReceipt> in
            let now = self.nowMs()
            guard let generation = prefs.externalGeneration else {
                return CommandOutcome(value: .stale, state: .notCommitted)
            }
            guard let shown = try? JSONDecoder().decode(IntakeUndoReceipt.self, from: Data(receiptPayload.utf8)) else {
                prefs.say(.changedSince, atMs: now)
                return CommandOutcome(value: .stale, state: .notCommitted)
            }
            let request = Self.request(store: store, prefs: prefs, nowMs: now, timeZone: self.timeZone)
            let result = try await GooseCore.applyWidget(WidgetCommand(request, action: .undo(shown: shown, current: prefs.storedReceipt)))
            guard case .undo(let answer) = result else {
                prefs.say(.changedSince, atMs: now)
                return CommandOutcome(value: result, state: .notCommitted)
            }
            if now >= shown.committedAtMs { prefs.clearReceipt(matching: shown) }
            switch answer {
            case .done:
                prefs.say(nil, atMs: now)
                _ = await self.reconcileNotifications(
                    store: store,
                    prefs: prefs,
                    generation: generation,
                    nowMs: now,
                    action: .undo
                )
                return CommandOutcome(value: result, state: .committed(postCommitSyncNotice: .undoneNeedsSync))
            case .notFound:
                prefs.say(nil, atMs: now)
                return CommandOutcome(value: result, state: .notCommitted)
            case .tooLate:
                prefs.say(.undoIsOver, atMs: now)
                return CommandOutcome(value: result, state: .notCommitted)
            case .changedSince:
                prefs.say(.changedSince, atMs: now)
                return CommandOutcome(value: result, state: .notCommitted)
            }
        }
        if case .undo(let result)? = answer { return result }
        return nil
    }

    /// The timeline's read: resolves the snapshot from the store now. When the journal does not open it says so, and offers
    /// nothing. When it is only in use, or a read fails, it is the last published one. nil only when there is no App Group (or
    /// nothing was ever published and the store is unreadable).
    func snapshot() async -> GooseDoseWidgetSnapshot? {
        guard let directory = storeDirectory, let prefs, prefs.externalGeneration != nil else { return nil }
        do {
            return try await withStore(directory) { store in
                let next = try await Self.build(
                    store: store,
                    prefs: prefs,
                    nowMs: nowMs(),
                    timeZone: timeZone,
                    privateDirectory: privateDirectory,
                    groupId: groupId
                )
                prefs.save(next)
                guard next.generation == prefs.externalGeneration, next.hideCompoundNames || !prefs.hideCompoundNames else { return nil }
                return next
            }
        } catch {
            guard prefs.externalGeneration != nil else { return nil }
            guard let shut = (error as? BiohackStoreError)
                .flatMap({ GooseDoseWidgetSnapshot(shut: $0, hideCompoundNames: prefs.hideCompoundNames) }) else {
                return prefs.held(nowSec: nowMs() / 1_000, zone: .timeZone(timeZone))?.readOnly
            }
            prefs.save(shut)
            return shut
        }
    }

    /// Resolves the due state over `store` and builds the widget snapshot with the shared prefs (names, receipt), clearing an Undo
    /// receipt whose window has closed.
    static func build(store: SqliteBiohackStore, prefs: GooseDosePrefs, nowMs: Int64, timeZone: TimeZone,
                      commandHeld: Bool = false, privateDirectory: URL? = nil, groupId: String? = nil) async throws -> GooseDoseWidgetSnapshot {
        let nowSec = nowMs / 1_000, zone = PkZone.timeZone(timeZone)
        guard let generation = prefs.externalGeneration, let directory = prefs.directory else { throw BiohackStoreError.draftHashMismatch }
        let descriptor = try commandLock(directory, alreadyHeld: commandHeld)
        defer { if descriptor >= 0 { close(descriptor) } }
        if !prefs.oldSnoozes.isEmpty {
            let admission = IntakeCommit.WidgetAdmission(revision: try await store.journalRevision(), generation: generation,
                                                          isCurrent: { prefs.externalGeneration == generation })
            try await IntakeCommit.$widgetAdmission.withValue(admission) {
                try await handOverOldSnoozes(
                    prefs,
                    to: store,
                    directory: directory,
                    generation: generation,
                    nowMs: nowMs,
                    zone: zone,
                    privateDirectory: privateDirectory,
                    groupId: groupId
                )
            }
        }
        let read = try await projection(store: store, prefs: prefs, nowMs: nowMs, timeZone: timeZone, commandHeld: true)
        guard prefs.externalGeneration == generation else { throw BiohackStoreError.draftHashMismatch }
        return GooseDoseWidgetSnapshot(projection: read, receipt: prefs.receipt(nowMs: nowMs),
                                       nowSec: nowSec, token: prefs.scheduleToken, notice: prefs.notice(nowMs: nowMs))
    }

    /// The builds before kept the snoozes in the settings, by the token of a slot and before that of a schedule. Each goes to the journal once.
    /// Only the due list says which dose a token stands for, so one of a dose that is not in it stays here until its time.
    /// Any SQLite write is wrapped in the same durable pre-write intent marker as explicit widget commands; if persisting
    /// pre-write intent fails, migration is skipped rather than writing to SQLite unguarded.
    private static func handOverOldSnoozes(
        _ prefs: GooseDosePrefs,
        to store: SqliteBiohackStore,
        directory: URL,
        generation: Int64,
        nowMs: Int64,
        zone: PkZone,
        privateDirectory: URL?,
        groupId: String?
    ) async throws {
        let nowSec = nowMs / 1_000
        let old = prefs.oldSnoozes
        guard !old.isEmpty else { return }
        var ends: [String: Int64] = [:], found = Set<String>()
        for dose in try await DoseDueSlots.widgetState(store: store, nowSec: nowSec, zone: zone).due {
            for token in [prefs.scheduleToken(dose.scheduleId), prefs.slotToken(dose.slotKey)] {
                guard let end = old[token] else { continue }
                ends[dose.slotKey] = end
                found.insert(token)
            }
        }
        if !ends.isEmpty {
            do {
                try JournalContainerMarker.writeWidgetIntent(
                    .init(generation: generation, recordedAtMs: nowMs, committed: false),
                    in: directory
                )
                if let privateDirectory, let groupId {
                    try JournalContainerMarker.persistAppGroupWriteIntent(groupId: groupId, in: privateDirectory)
                }
            } catch {
                // Skip migrating legacy snoozes if durable write-intent cannot be recorded first.
                return
            }
            let kept = try await DoseSnoozes.takeOver(ends, store: store, nowSec: nowSec, zone: zone)
            if kept != ends.count { found.removeAll() }
            prefs.oldSnoozes = old.filter { $0.value > nowSec && !found.contains($0.key) }
            do {
                try JournalContainerMarker.writeWidgetIntent(
                    .init(generation: generation, recordedAtMs: nowMs, committed: true),
                    in: directory
                )
                if let privateDirectory, let groupId {
                    let hasDoses = try await store.hasDoses()
                    let hasSchedules = !(try await store.readableSchedules().schedules.isEmpty)
                    try JournalContainerMarker.reconcileAppGroupMarker(
                        groupId: groupId,
                        populated: hasDoses || hasSchedules,
                        in: privateDirectory
                    )
                }
            } catch {
                // Retain pending write intent on disk for host recovery without breaking snapshot build.
            }
            return
        }
        prefs.oldSnoozes = old.filter { $0.value > nowSec && !found.contains($0.key) }
    }

    private func reconcileNotifications(
        store: SqliteBiohackStore,
        prefs: GooseDosePrefs,
        generation: Int64,
        nowMs: Int64,
        action: ReminderAction
    ) async -> GooseNotificationReconcileOutcome {
        let outcome = await GooseNotificationReconciler.reconcileFromStore(
            store,
            defaults: GooseSendableDefaults(prefs.defaults),
            nowSec: nowMs / 1_000,
            zone: .timeZone(timeZone),
            center: notificationCenter,
            isCurrent: { prefs.externalGeneration == generation }
        )
        switch outcome {
        case .notAuthorized:
            prefs.say(action == .snooze ? .snoozeReminderUnavailable : .reminderUnavailable, atMs: nowMs)
        case .readFailed, .scheduleFailed:
            prefs.say(action == .snooze ? .snoozeReminderFailed : .reminderFailed, atMs: nowMs)
        case .reconciled, .disabled, .cancelledOrStale:
            break
        }
        return outcome
    }

    /// Open, persist durable write-intent, act, isolate post-commit marker finalization & snapshot publication from the
    /// committed SQLite result, release locks, then post Darwin ping.
    private func act<T: Sendable>(
        onFailure: GooseTakeNotice,
        _ body: (SqliteBiohackStore, GooseDosePrefs) async throws -> CommandOutcome<T>
    ) async -> T? {
        guard let directory = storeDirectory, let prefs, prefs.externalGeneration != nil else { return nil }
        do {
            let outcome = try await withStore(directory, onFailure: onFailure) { store -> CommandOutcome<T> in
                guard let generation = prefs.externalGeneration else { throw BiohackStoreError.draftHashMismatch }
                // Persist durable write intent BEFORE granting any widget journal mutation.
                try JournalContainerMarker.writeWidgetIntent(
                    .init(generation: generation, recordedAtMs: nowMs(), committed: false),
                    in: directory
                )
                if let privateDirectory, let groupId {
                    try JournalContainerMarker.persistAppGroupWriteIntent(groupId: groupId, in: privateDirectory)
                }
                prefs.enforcePrivacy()
                try await prefs.recoverTake(in: store, nowMs: nowMs())

                // Execute the SQLite command. Once `outcome` returns, post-commit marker finalization and snapshot
                // publication are strictly isolated so a committed dose is NEVER reported as "Nothing was logged".
                let outcome = try await body(store, prefs)

                switch outcome.state {
                case .committed(let syncNotice):
                    do {
                        try JournalContainerMarker.writeWidgetIntent(
                            .init(generation: generation, recordedAtMs: nowMs(), committed: true),
                            in: directory
                        )
                        if let privateDirectory, let groupId {
                            let hasDoses = try await store.hasDoses()
                            let hasSchedules = !(try await store.readableSchedules().schedules.isEmpty)
                            try JournalContainerMarker.reconcileAppGroupMarker(
                                groupId: groupId,
                                populated: hasDoses || hasSchedules,
                                in: privateDirectory
                            )
                        }
                    } catch {
                        // Keep writeIntentPending / committed == false on disk for host recovery, preserve Undo,
                        // and publish honest saved feedback unless a reminder notice is already set.
                        let now = nowMs()
                        if prefs.notice(nowMs: now) == nil {
                            prefs.say(syncNotice, atMs: now)
                        }
                    }
                case .notCommitted:
                    do {
                        try JournalContainerMarker.writeWidgetIntent(
                            .init(generation: generation, recordedAtMs: nowMs(), committed: true),
                            in: directory
                        )
                        if let privateDirectory, let groupId {
                            let hasDoses = try await store.hasDoses()
                            let hasSchedules = !(try await store.readableSchedules().schedules.isEmpty)
                            try JournalContainerMarker.reconcileAppGroupMarker(
                                groupId: groupId,
                                populated: hasDoses || hasSchedules,
                                in: privateDirectory
                            )
                        }
                    } catch {
                        // Keep pending intent on disk for host recovery without overwriting the command's own notice.
                    }
                case .uncertain(let verificationNotice):
                    // Leave pending write intent and staged take on disk for host recovery; never say "Nothing was logged".
                    prefs.say(verificationNotice, atMs: nowMs())
                }

                guard prefs.externalGeneration != nil else { return outcome }
                let now = nowMs()
                let next = try? await Self.build(
                    store: store,
                    prefs: prefs,
                    nowMs: now,
                    timeZone: timeZone,
                    commandHeld: true,
                    privateDirectory: privateDirectory,
                    groupId: groupId
                )
                if let next {
                    prefs.save(next)
                } else if case .committed = outcome.state,
                          var last = prefs.held(nowSec: now / 1_000, zone: .timeZone(timeZone)), last.shut == nil {
                    last.notice = prefs.notice(nowMs: now)
                    prefs.save(last)
                } else if case .uncertain = outcome.state,
                          var last = prefs.held(nowSec: now / 1_000, zone: .timeZone(timeZone)), last.shut == nil {
                    last.notice = prefs.notice(nowMs: now)
                    prefs.save(last.readOnly)
                } else {
                    prefs.save(GooseDoseWidgetSnapshot(outOfDate: prefs.hideCompoundNames))
                }
                return outcome
            }
            notify()
            return outcome.value
        } catch {
            return nil
        }
    }

    private static func commandLock(_ directory: URL, alreadyHeld: Bool = false) throws -> Int32 {
        if alreadyHeld { return -1 }
        let fd = open(directory.appendingPathComponent(".goose-widget.lock").path, O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0o600)
        guard fd >= 0 else { throw POSIXError(.EIO) }
        guard flock(fd, LOCK_EX | LOCK_NB) == 0 else {
            close(fd)
            throw POSIXError(.EBUSY)
        }
        return fd
    }

    private func withStore<T: Sendable>(_ directory: URL, onFailure: GooseTakeNotice? = nil,
                                        _ operation: (SqliteBiohackStore) async throws -> T) async throws -> T {
        // The restore lock is shared. Serialize intent writers separately so two
        // processes cannot replace each other’s published receipt after commit.
        var descriptor: Int32 = -1
        defer { if descriptor >= 0 { close(descriptor) } }
        guard let generation = prefs?.externalGeneration else { throw POSIXError(.EACCES) }
        let lock: GooseStoreFileLock
        do {
            lock = try GooseStoreFileLock(directory: directory, exclusive: false)
            if onFailure != nil { descriptor = try Self.commandLock(directory) }
        } catch { throw BiohackStoreError.keepingShut(error) }
        defer { withExtendedLifetime(lock) {} }
        guard prefs?.externalGeneration == generation else { throw POSIXError(.EACCES) }
        guard FileManager.default.fileExists(atPath: directory.appendingPathComponent(WidgetSnapshot.biohackFileName).path)
        else { throw POSIXError(.ENOENT) }
        // Publish a failed command only while both locks still protect the admitted card.
        // A missing journal, a native hold or a session change cannot rewrite cached content.
        var completed = false
        defer {
            if !completed, let onFailure { sayOnLastCard(onFailure, generation: generation, atMs: nowMs()) }
        }
        let store: SqliteBiohackStore
        do { store = try openStore(directory) }
        catch { throw BiohackStoreError.keepingShut(error) }
        let result: T
        do { result = try await operation(store) }
        catch {
            try? await store.close()
            throw error
        }
        completed = true
        if onFailure != nil {
            try? await store.close()
        } else {
            try await store.close()
        }
        return result
    }

    private func openStore(_ directory: URL) throws -> SqliteBiohackStore {
        let tz = timeZone, now = nowMs
        return try SqliteBiohackStore(path: directory.appendingPathComponent(WidgetSnapshot.biohackFileName).path, zone: .timeZone(tz),
                                      clock: { now() / 1_000 }, observesSuspensionNotifications: true)
    }
}
