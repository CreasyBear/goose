import Foundation
import Observation
import StrandAnalytics
import StrandCore
import WhoopStore

/// Whether the core scores with the body that is entered now.
enum GooseCoreBody: Equatable, Sendable {
    /// It has it, or nothing is entered.
    case has
    /// Not yet. `why` when it did not take it, in words for the page. Nil while it was only not asked, or has not answered.
    case notYet(why: String?)
}

@MainActor
@Observable
final class GooseAnalysisRunner {
    private(set) var isScoring = false
    private(set) var progress: Double?
    /// Why the last pass did not get to its end. Nil after one that did, also when there was nothing to score.
    private(set) var lastError: String?
    /// The body that the core has said it holds, and why it did not take the last one.
    private var taken: BodyDetails?
    private var bodyProblem: String?
    private let store: GooseStoreCoordinator
    private let ledger: GooseOffloadLedger
    private let days: Int
    /// The strap's own records that no row was made of. Nil for the stores of a sample and of a test: the archives are the user's.
    private let archives: RawHistoryArchives?
    /// Whose body it scores with: what was entered on the pages that show these stores.
    private let body: @MainActor () -> BodyDetails
    private var task: Task<Void, Never>?
    private var requested = false
    /// How many times a scoring pass was asked for, accepted or not: what the wiring tests count.
    @ObservationIgnored private(set) var requestCount = 0
    var onScoreCommitted: (@MainActor () -> Void)?

    init(store: GooseStoreCoordinator, ledger: GooseOffloadLedger = .shared, days: Int = 21, archives: RawHistoryArchives? = nil,
         body: @escaping @MainActor () -> BodyDetails = { GooseBody.entered() }) {
        self.store = store
        self.ledger = ledger
        self.days = days
        self.archives = archives
        self.body = body
    }

    func request() {
        requestCount += 1
        guard store.admission.acceptsLiveWork else { return }
        requested = true
        guard task == nil else { return }
        task = Task {
            defer { task = nil; isScoring = false; progress = nil }
            var rebuildOwed = false
            repeat {
                requested = false
                rebuildOwed = false
                do {
                    try await saveBody()
                    try await dateWhatWaits()
                    try await scoreDirtyEntries()
                    rebuildOwed = try await rebuildSlice()
                    lastError = nil
                }
                catch is GooseWriterAdmission.Refusal {}
                catch { lastError = error.localizedDescription }
            } while (requested || rebuildOwed) && store.admission.acceptsLiveWork
        }
    }

    func settle() async { await task?.value }

    /// The body of whoever these stores belong to, as it is entered now.
    var entered: BodyDetails { body() }

    /// Asked of what is entered now, so a page that has just saved a detail hears "not yet" until the core has that one. A page reads
    /// it beside the settings it shows. The next pass asks the core again (`GooseSourcesController.requestDirtyScores`).
    var coreBody: GooseCoreBody {
        let entered = self.entered
        return entered == BodyDetails() || entered == taken ? .has : .notYet(why: bodyProblem)
    }

    /// Before any pass: the core scores with the body the wearer entered, or with none. A change asks for a scoring first and is
    /// saved after, so a stop in between scores once too often and never leaves days on the old body.
    private func saveBody() async throws {
        let entered = self.entered
        guard entered != BodyDetails() else { return }
        let saved: UInt64?
        do {
            saved = try await store.withStrapStore(.scoring) { [store] whoop, generation -> UInt64? in
                guard let details = try GooseBody.unsaved(in: whoop, entered: entered) else { return nil }
                try await store.markExternalAnalysisDirty(whoop: whoop)
                try CoreAnalysis.saveBodyDetailsChecked(details, to: whoop)
                return generation
            }
        } catch {
            // A restore that holds the gate has refused nothing: the pass after it asks again.
            bodyProblem = error is GooseWriterAdmission.Refusal ? nil
                : GooseJournalController.reason(error, otherwise: GooseRecordWords.notTaken)
            throw error
        }
        (taken, bodyProblem) = (entered, nil)
        if let saved { await store.onStoreCommitted(generation: saved) }
    }

    /// After a change of its rules the core works the stored scores out again in pieces, one slice with each pass. While some
    /// are owed, and the app is open, another pass goes on with it, with or without new data. True while another slice is
    /// worth asking for: one that got no further is not asked for again at once.
    private func rebuildSlice() async throws -> Bool {
        let slice = try await store.withStrapStore(.scoring) { [days, store] whoop, generation -> Slice? in
            let before = try await CoreAnalysis.historyRebuild(in: whoop)
            guard before.state != .none else { return nil }
            let reader = try GooseLiveInputs.reader(whoop)
            guard await store.admission.isCurrent(generation) else { throw GooseWriterAdmission.Refusal.stale }
            var settings: CoreAnalysis.Settings = Self.restored("core.analysis.lastSettings", whoop) ?? .standard
            (settings.afterOffload, settings.backstop, settings.rawMutation) = (false, true, false)
            let outcome = await CoreAnalysis.runWithOutcome(
                store: whoop, deviceId: reader.activeDeviceId, profile: CoreAnalysis.loadLastProfile(from: whoop),
                settings: settings, days: days, registeredWhoopIds: reader.registeredWhoopIds)
            let after = try await CoreAnalysis.historyRebuild(in: whoop)
            return Slice(generation: generation, goesOn: outcome.rebuildOwed && after.fraction > before.fraction)
        }
        guard let slice else { return false }
        await store.onStoreCommitted(generation: slice.generation)
        if store.admission.isCurrent(slice.generation) { onScoreCommitted?() }
        return slice.goesOn
    }

    private struct Slice: Sendable {
        let generation: UInt64
        let goesOn: Bool
    }

    /// Gives the records without a day the one that they have by now, from what the strap has said about its clock since (strap-21).
    /// Right before the scores, so such a night is in them. It reads no file when nothing new is known.
    private func dateWhatWaits() async throws {
        guard let archives else { return }
        do {
            _ = try await store.withStrapStore(.scoring) { [store] whoop, generation -> Bool in
                let straps = try whoop.deviceRegistry.all().filter(SourceIdentity.isWhoop).map(\.id)
                let active = try GooseLiveInputs.reader(whoop).activeDeviceId
                guard await store.admission.isCurrent(generation) else { throw GooseWriterAdmission.Refusal.stale }
                let dated = try await archives.dateWhatWaits(into: whoop, whoops: straps, active: active)
                if dated.failed > 0 {
                    CoreAnalysis.PassLog.append("strap: the records without a day of \(dated.failed) strap(s) could not be read again")
                }
                // Of now, of before the app last ended, or of an archive that an updated app read again. The scores are those of the
                // active strap, and all of the user's straps are in them.
                guard try await RawHistoryArchives.unscored(in: whoop) != nil else { return false }
                try await store.markExternalAnalysisDirty(whoop: whoop)
                return true
            }
        } catch let refusal as GooseWriterAdmission.Refusal {
            throw refusal
        } catch {
            // The other nights are scored all the same, and the next pass looks again.
            CoreAnalysis.PassLog.append("strap: the records without a day could not be looked through: \(error)")
        }
    }

    private func scoreDirtyEntries() async throws {
        if try await ledger.hasLostNotes() {
            _ = try await store.withStrapStore(.scoring) { [store] whoop, _ in
                try await store.markExternalAnalysisDirty(whoop: whoop)
                return true
            }
            try await ledger.notesAreRebuilt()
        }
        let dirty = try await ledger.dirtyEntries()
        guard !dirty.isEmpty else { return }
        isScoring = true
        progress = 0
        let devices = Dictionary(grouping: dirty, by: \.key.deviceId)
        for (index, deviceId) in devices.keys.sorted().enumerated() {
            let receipt = try await store.withStrapStore(.scoring) { [ledger, days, store] whoop, generation -> UInt64? in
                let entries = try await ledger.dirtyEntries().filter { $0.key.deviceId == deviceId }
                guard !entries.isEmpty else { return nil }
                let reader = try GooseLiveInputs.reader(whoop)
                guard await store.admission.isCurrent(generation) else { throw GooseWriterAdmission.Refusal.stale }
                _ = CoreAnalysis.PassLog.drain()
                // Rows that can be older than the days that a pass looks at. The core keeps the note until it is told that they are scored.
                let noted = try await RawHistoryArchives.unscored(in: whoop)
                let unscored = deviceId == reader.activeDeviceId ? noted : nil
                let completion = await Self.score(whoop, deviceId: deviceId, days: days, registered: reader.registeredWhoopIds,
                                                  everyChangedDay: unscored != nil)
                let passLog = CoreAnalysis.PassLog.drain()
                let externalOnly = entries.allSatisfy { $0.key.clockEpoch == GooseOffloadLedger.externalInputsClockEpoch }
                let emptyWindowScanOnly = completion == .incomplete
                    && externalOnly
                    && passLog.contains { $0.hasPrefix("re-score: scanned ") }
                    && !passLog.contains {
                        $0.contains("score inputs unavailable")
                            || $0.contains("score persistence failed")
                            || $0.contains("persistence failed")
                    }
                guard completion != .incomplete || emptyWindowScanOnly else { throw ScoringError.noCommit }
                let hasScored = completion == .scored(namespace: deviceId + "-noop")
                guard hasScored || externalOnly else {
                    throw ScoringError.noCommit
                }
                guard await store.admission.isCurrent(generation) else { throw GooseWriterAdmission.Refusal.stale }
                if let unscored, completion != .incomplete { try await RawHistoryArchives.areScored(unscored, in: whoop) }
                for entry in entries where hasScored || entry.key.clockEpoch == GooseOffloadLedger.externalInputsClockEpoch {
                    let current = try await ledger.entry(for: entry.key)
                    guard current.lastDurableDataRevision == entry.lastDurableDataRevision,
                          current.pendingDataRevision == entry.pendingDataRevision,
                          current.lastScoredRevision == entry.lastScoredRevision else { throw GooseWriterAdmission.Refusal.stale }
                    let revision = entry.pendingDataRevision ?? entry.lastDurableDataRevision
                    if entry.pendingDataRevision != nil {
                        try await ledger.dataCommitted(entry.key, revision: revision)
                    }
                    try await ledger.scored(entry.key, through: revision)
                }
                return generation
            }
            if let receipt {
                await store.onStoreCommitted(generation: receipt)
                if store.admission.isCurrent(receipt) { onScoreCommitted?() }
            }
            progress = Double(index + 1) / Double(devices.count)
        }
    }

    private enum ScoringError: LocalizedError {
        case noCommit
        var errorDescription: String? { "Analysis did not commit scores. The data remains queued for scoring." }
    }

    private nonisolated static func score(_ store: WhoopStore, deviceId: String, days: Int,
                                          registered: [String],
                                          everyChangedDay: Bool) async -> CoreAnalysis.PassOutcome.Completion {
        let profile = CoreAnalysis.loadLastProfile(from: store)
        var settings: CoreAnalysis.Settings = restored("core.analysis.lastSettings", store) ?? .standard
        settings.afterOffload = false
        settings.backstop = false
        settings.rawMutation = false
        // Every day whose raw data has changed, however long ago (`reanalyzeHistoryReusingUnchangedDays`). The others keep their scores.
        if everyChangedDay { settings.historyRescore = true }
        let result = await CoreAnalysis.runWithOutcome(store: store, deviceId: deviceId, profile: profile, settings: settings,
                                                       days: days, registeredWhoopIds: registered)
        return result.completion
    }

    private nonisolated static func restored<T: Decodable>(_ key: String, _ store: WhoopStore) -> T? {
        guard let text = store.coreHostStateString(forKey: key) else { return nil }
        return try? JSONDecoder().decode(T.self, from: Data(text.utf8))
    }
}
