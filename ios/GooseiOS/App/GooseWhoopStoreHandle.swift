import Foundation
import StrandCore
import WhoopStore

/// The one WhoopStore pool this process opens. failed opens can be retried after first unlock.
actor GooseWhoopStoreHandle {
    static let shared = GooseWhoopStoreHandle(open: {
        try GooseArchiveRestore.recoverDefaultStores()
        let store = try await WhoopStore(path: StorePaths.defaultDatabasePath())
        await ZoneHistory.follow(in: store)
        return store
    })

    private var cached: WhoopStore?
    private var opening: Task<WhoopStore, Error>?
    private var quiesced = false
    private enum Retirement {
        case checkpoint(WhoopStore)
        case close(WhoopStore)
    }
    private var retiringStrap: Retirement?
    private weak var preRestoreStore: WhoopStore?
    private var quiescing: Task<Void, Error>?
    private var generation: UInt64 = 0
    private let open: @Sendable () async throws -> WhoopStore
    private let checkpoint: @Sendable (WhoopStore) async throws -> Void
    private let closeRegistry: @Sendable (WhoopStore) throws -> Void

    init(checkpoint: @escaping @Sendable (WhoopStore) async throws -> Void = { try await $0.checkpointWAL() },
         closeRegistry: @escaping @Sendable (WhoopStore) throws -> Void = { try $0.close() },
         open: @escaping @Sendable () async throws -> WhoopStore) {
        self.open = open
        self.checkpoint = checkpoint
        self.closeRegistry = closeRegistry
    }

    func store() async throws -> WhoopStore {
        guard !quiesced else { throw GooseWriterAdmission.Refusal.restoring }
        if let cached { return cached }
        let token = generation
        if let opening {
            let store = try await opening.value
            guard generation == token else { throw GooseWriterAdmission.Refusal.stale }
            return store
        }
        let task = Task(operation: open)
        opening = task
        defer { if generation == token { opening = nil } }
        let opened = try await task.value
        guard generation == token else { throw GooseWriterAdmission.Refusal.stale }
        cached = opened
        return opened
    }

    /// The phone's zone has changed (`ZoneHistory.follow`).
    func followZone() async {
        if let store = try? await store() { await ZoneHistory.follow(in: store) }
    }

    func quiesceForRestore() async throws {
        while let inFlight = quiescing {
            _ = try? await inFlight.value
        }
        let task = Task { try await self.runQuiesceTask() }
        quiescing = task
        try await task.value
    }

    private func runQuiesceTask() async throws {
        defer { quiescing = nil }
        try await performQuiesceForRestore()
    }

    private func performQuiesceForRestore() async throws {
        quiesced = true
        generation += 1
        let current = cached
        let pending = opening
        opening = nil
        cached = nil
        if retiringStrap == nil {
            let store: WhoopStore?
            if let current { store = current }
            else { store = try? await pending?.value }
            if let store {
                preRestoreStore = store
                retiringStrap = .checkpoint(store)
            }
        }
        if case .checkpoint(let store) = retiringStrap {
            try await checkpoint(store)
            retiringStrap = .close(store)
        }
        if case .close(let store) = retiringStrap {
            try closeRegistry(store)
            retiringStrap = nil
        }
    }

    /// Prepare the replacement while ordinary readers still see a closed gate.
    func openQuiescedReplacement() async throws -> WhoopStore {
        guard quiesced, retiringStrap == nil else { throw GooseWriterAdmission.Refusal.stale }
        let opened = try await open()
        guard opened !== preRestoreStore else { throw GooseWriterAdmission.Refusal.stale }
        do { _ = try await opened.tableNames() }
        catch {
            do { try closeRegistry(opened) }
            catch {
                retiringStrap = .close(opened)
                throw GooseStoreCoordinator.RestoreCloseFailure(cause: error)
            }
            throw error
        }
        return opened
    }

    func retainFailedReplacement(_ store: WhoopStore?) {
        if let store { retiringStrap = .close(store) }
    }

    /// Publish only after the coordinator has verified the other half of the replacement pair.
    func publishReplacement(_ store: WhoopStore) {
        preRestoreStore = nil
        cached = store
        quiesced = false
    }
}
