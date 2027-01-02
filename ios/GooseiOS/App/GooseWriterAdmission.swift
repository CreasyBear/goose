import Foundation
import StrandCore

/// Serializes writes and lets snapshot reads share the live pools until a restore retires them.
/// Main-actor isolation also lets BLE callbacks validate a lease immediately before publishing or acknowledging.
///
/// One for each pair of stores (`GooseStoreCoordinator`). `shared` is the user's own: the strap, Apple Health, the scoring and
/// the widget go through it. Sample data has a pair and a gate of its own, so it closes nothing of the user's.
@MainActor
final class GooseWriterAdmission {
    static let shared = GooseWriterAdmission()

    enum Purpose: Sendable { case strap, scoring, healthKit, archiveImport, archiveExport, liveJournal, liveRead }
    enum Refusal: Error, Equatable { case restoring, stale, reentrant }

    @TaskLocal private static var leases: [ObjectIdentifier: UUID] = [:]
    private var activeLease: UUID?
    private var readers: Set<UUID> = []
    private var readerWaiters: [CheckedContinuation<Void, Never>] = []
    private(set) var generation: UInt64 = 0
    private var busy = false
    private var restoring = false
    private var waiters: [CheckedContinuation<Void, Never>] = []
    /// False only while a restore replaces the stores.
    var acceptsLiveWork: Bool { !restoring }

    func isCurrent(_ token: UInt64) -> Bool { token == generation && acceptsLiveWork }

    private func acquire() async {
        if busy {
            await withCheckedContinuation { waiters.append($0) }
        } else {
            busy = true
        }
    }

    private func release() {
        if waiters.isEmpty { busy = false }
        else { waiters.removeFirst().resume() }
    }

    private func checkForReentry() throws {
        if let lease = Self.leases[ObjectIdentifier(self)], lease == activeLease || readers.contains(lease) {
            throw Refusal.reentrant
        }
    }

    private func waitForReaders() async {
        if !readers.isEmpty {
            await withCheckedContinuation { readerWaiters.append($0) }
        }
    }

    private func withRead<T: Sendable>(expected: UInt64?, _ operation: (UInt64) async throws -> T) async throws -> T {
        try checkForReentry()
        guard acceptsLiveWork else { throw Refusal.restoring }
        try Task.checkCancellation()
        let token = expected ?? generation
        guard isCurrent(token) else { throw Refusal.stale }
        let lease = UUID()
        readers.insert(lease)
        defer {
            readers.remove(lease)
            if readers.isEmpty {
                let finished = readerWaiters
                readerWaiters.removeAll()
                for waiter in finished { waiter.resume() }
            }
        }
        var leases = Self.leases
        leases[ObjectIdentifier(self)] = lease
        let result = try await Self.$leases.withValue(leases) { try await operation(token) }
        try Task.checkCancellation()
        guard isCurrent(token) else { throw Refusal.stale }
        return result
    }

    private func runLeased<T: Sendable>(_ operation: () async throws -> T) async throws -> T {
        let lease = UUID()
        activeLease = lease
        defer { activeLease = nil }
        var leases = Self.leases
        leases[ObjectIdentifier(self)] = lease
        return try await Self.$leases.withValue(leases) { try await operation() }
    }

    func withWriter<T: Sendable>(_ purpose: Purpose, expected: UInt64? = nil,
                                 _ operation: (UInt64) async throws -> T) async throws -> T {
        if purpose == .liveRead { return try await withRead(expected: expected, operation) }
        try checkForReentry()
        guard acceptsLiveWork else { throw Refusal.restoring }
        let token = expected ?? generation
        await acquire()
        defer { release() }
        try Task.checkCancellation()
        guard isCurrent(token) else { throw Refusal.stale }
        return try await runLeased { try await operation(token) }
    }

    func withSendableWriter<T: Sendable>(_ purpose: Purpose, expected: UInt64? = nil,
                                         _ operation: @Sendable (UInt64) async throws -> T) async throws -> T {
        try await withWriter(purpose, expected: expected) { token in
            try await operation(token)
        }
    }

    func withRestore<T: Sendable>(expected: UInt64? = nil, _ operation: @Sendable (UInt64) async throws -> T) async throws -> T {
        try checkForReentry()
        guard acceptsLiveWork else { throw Refusal.restoring }
        if let expected, expected != generation { throw Refusal.stale }
        restoring = true
        generation += 1
        let reservation = generation
        await acquire()
        await waitForReaders()
        defer {
            restoring = false
            release()
        }
        try Task.checkCancellation()
        return try await runLeased {
            try validateRestore(reservation)
            return try await operation(reservation)
        }
    }

    func validateRestore(_ reservation: UInt64) throws {
        guard restoring, generation == reservation,
              let activeLease, Self.leases[ObjectIdentifier(self)] == activeLease else { throw Refusal.stale }
    }
}

/// Counts the commits of one pair of stores, for the pages that show them. `shared` is the user's own pair.
@MainActor
final class GooseStoreRevisions {
    static let shared = GooseStoreRevisions()
    private(set) var revision: UInt64 = 0
    private var observers: [UUID: AsyncStream<UInt64>.Continuation] = [:]

    func commits() -> AsyncStream<UInt64> {
        let id = UUID()
        let (stream, continuation) = AsyncStream<UInt64>.makeStream(bufferingPolicy: .bufferingNewest(1))
        observers[id] = continuation
        continuation.yield(revision)
        continuation.onTermination = { [weak self] _ in Task { await self?.remove(id) } }
        return stream
    }

    private func remove(_ id: UUID) { observers[id] = nil }

    func committed() {
        revision += 1
        for observer in observers.values { observer.yield(revision) }
    }
}

/// Which stored data still waits for its scores, and how the last sync of a strap ended. It holds no reading, so nothing
/// that happens to it stops a sync or a write: a note that cannot be kept is given up, and the record is stored.
///
/// One writer in the app process owns this atomically replaced App Group ledger. The extension never edits it.
/// Store revision identifies a restored database incarnation. Data revisions identify successive writes within it.
actor GooseOffloadLedger {
    static let shared = GooseOffloadLedger(file: {
        WidgetSnapshot.storeDirectory().appendingPathComponent("goose-offload-ledger.json")
    })
    static let externalInputsClockEpoch = -1

    enum OffloadState: String, Codable, Sendable { case idle, inProgress, completed, interruptedGap }
    enum Freshness: Equatable, Sendable { case unknown, peekOnly, draining, interruptedGap, drained }
    struct Key: Codable, Equatable, Sendable {
        let deviceId: String
        let clockEpoch: Int
        let storeRevision: UInt64
    }

    struct Entry: Codable, Equatable, Sendable {
        let key: Key
        var offloadState: OffloadState = .idle
        var lastDurableDataRevision: UInt64 = 0
        var lastScoredRevision: UInt64 = 0
        var pendingDataRevision: UInt64?
        var ackEnabled = false
        var ackCoverage: GooseHistoryAckCoverage?
        var session: UUID?

        var needsScore: Bool { pendingDataRevision != nil || lastDurableDataRevision > lastScoredRevision }
        var freshness: Freshness {
            switch offloadState {
            case .idle: return .unknown
            case .inProgress: return ackEnabled ? .draining : .peekOnly
            case .interruptedGap: return .interruptedGap
            case .completed:
                if !ackEnabled { return .peekOnly }
                return ackCoverage?.isComplete == true ? .drained : .interruptedGap
            }
        }

        mutating func end(terminal: Bool, coverage: GooseHistoryAckCoverage) {
            ackCoverage = coverage
            offloadState = terminal ? .completed : .interruptedGap
        }
    }

    private struct State: Codable {
        var storeRevision: UInt64 = 0
        var nextDataRevision: UInt64 = 0
        var entries: [Entry] = []
        /// An unreadable ledger was replaced by this one, and with it went the notes on what still waits for its scores.
        var lostNotes: Bool? = nil
        /// Session `GooseClock` incident timestamp (epoch ms) when an unreadable ledger was replaced (`DC-DUR-134`).
        var lastCorruptIncidentAtMs: Int64? = nil
    }

    private struct GenerationCounterRecord: Codable {
        var lastAllocatedRevision: UInt64
    }

    struct RestoreRevision: Sendable {
        let file: URL
        let priorStoreRevision: UInt64
        let intendedStoreRevision: UInt64
    }

    private let file: @Sendable () -> URL
    private let clockNowMs: @Sendable () -> Int64

    init(
        file: @escaping @Sendable () -> URL,
        clockNowMs: @escaping @Sendable () -> Int64 = { GooseClock.live().nowMs() }
    ) {
        self.file = file
        self.clockNowMs = clockNowMs
    }

    private static func generationCounterURL(for ledgerURL: URL) -> URL {
        ledgerURL.appendingPathExtension("generation")
    }

    private static func backupGenerationCounterURL(for ledgerURL: URL) -> URL {
        ledgerURL.appendingPathExtension("generation-prev")
    }

    private static func readHighestAllocatedGeneration(for ledgerURL: URL) -> UInt64 {
        var highest: UInt64 = 0
        for candidate in [generationCounterURL(for: ledgerURL), backupGenerationCounterURL(for: ledgerURL)] {
            if let data = try? Data(contentsOf: candidate),
               let record = try? JSONDecoder().decode(GenerationCounterRecord.self, from: data) {
                highest = max(highest, record.lastAllocatedRevision)
            }
        }
        return highest
    }

    private static func persistAllocatedGeneration(_ revision: UInt64, for ledgerURL: URL) throws {
        let encoded = try JSONEncoder().encode(GenerationCounterRecord(lastAllocatedRevision: revision))
        try GooseDisk.replace(generationCounterURL(for: ledgerURL), with: encoded, drivesCache: false)
        try GooseDisk.replace(backupGenerationCounterURL(for: ledgerURL), with: encoded, drivesCache: false)
    }

    // Recovery also runs synchronously before either production pool opens. Each read
    // uses the atomic on-disk image so an existing actor sees a recovered revision.
    private static func load(_ file: URL) throws -> State {
        do {
            return try JSONDecoder().decode(State.self, from: Data(contentsOf: file))
        } catch CocoaError.fileReadNoSuchFile {
            return State()
        }
    }

    /// A file that is no ledger any more is put aside, and an empty ledger takes its place. Its store revision comes from an
    /// independent durable monotonic generation file rather than wall-clock epoch seconds (`DC-DUR-134`), so corrupting the
    /// ledger repeatedly—even at a frozen instant—always invalidates every prior revision token.
    private func load() throws -> State {
        let url = file()
        do {
            let loaded = try Self.load(url)
            if loaded.storeRevision > Self.readHighestAllocatedGeneration(for: url) {
                try? Self.persistAllocatedGeneration(loaded.storeRevision, for: url)
            }
            return loaded
        } catch is DecodingError {
            let aside = url.appendingPathExtension("unreadable")
            try? FileManager.default.removeItem(at: aside)
            try? FileManager.default.copyItem(at: url, to: aside)
            let floor = Self.readHighestAllocatedGeneration(for: url)
            guard floor < UInt64.max else { throw GooseStoreError.rejected }
            let nextRevision = floor + 1
            try Self.persistAllocatedGeneration(nextRevision, for: url)
            let empty = State(
                storeRevision: nextRevision,
                lostNotes: true,
                lastCorruptIncidentAtMs: clockNowMs()
            )
            try save(empty)
            return empty
        }
    }

    /// On the disk before this returns, contents first and then the name. The block of history that comes after a note is synced
    /// whole (`WhoopStore.durableWrite`), and that takes this along: a phone that dies then has either both or the note alone.
    private func save(_ state: State) throws {
        let url = file()
        if state.storeRevision > Self.readHighestAllocatedGeneration(for: url) {
            try Self.persistAllocatedGeneration(state.storeRevision, for: url)
        }
        try GooseDisk.replace(url, with: JSONEncoder().encode(state), drivesCache: false)
    }

    private func update<T>(_ change: (inout State) throws -> T) throws -> T {
        var state = try load()
        let result = try change(&state)
        try save(state)
        return result
    }

    static func storedRevision(at file: URL) throws -> UInt64 { try load(file).storeRevision }

    func prepareRestoreRevision() throws -> RestoreRevision {
        let url = file()
        let prior = try load().storeRevision
        guard prior < UInt64.max else { throw GooseStoreError.rejected }
        return RestoreRevision(file: url, priorStoreRevision: prior, intendedStoreRevision: prior + 1)
    }

    func applyRestoreRevision(_ change: RestoreRevision, committed: Bool) throws {
        let current = try Self.storedRevision(at: change.file)
        let target = committed ? change.intendedStoreRevision : change.priorStoreRevision
        guard current != target else { return }
        let previous = committed ? change.priorStoreRevision : change.intendedStoreRevision
        guard current == previous else { throw GooseWriterAdmission.Refusal.stale }
        try update { $0.storeRevision = target }
    }

    func key(deviceId: String, clockEpoch: Int) throws -> Key {
        Key(deviceId: deviceId, clockEpoch: clockEpoch, storeRevision: try load().storeRevision)
    }

    func entry(for key: Key) throws -> Entry {
        try load().entries.first { $0.key == key } ?? Entry(key: key)
    }

    /// True until `notesAreRebuilt`: everything stored has to be looked at for scores once.
    func hasLostNotes() throws -> Bool { try load().lostNotes == true }

    func notesAreRebuilt() throws { try update { $0.lostNotes = nil } }

    func dirtyEntries() throws -> [Entry] {
        let state = try load()
        return state.entries.filter { $0.key.storeRevision == state.storeRevision && $0.needsScore }
    }

    private func changeEntry<T>(_ key: Key, _ change: (inout Entry, inout State) -> T) throws -> T {
        try update { state in
            guard key.storeRevision == state.storeRevision else { throw GooseWriterAdmission.Refusal.stale }
            let index = state.entries.firstIndex { $0.key == key }
            var entry = index.map { state.entries[$0] } ?? Entry(key: key)
            let result = change(&entry, &state)
            if let index { state.entries[index] = entry }
            else { state.entries.append(entry) }
            return result
        }
    }

    func begin(_ key: Key, session: UUID, ackEnabled: Bool) throws {
        try changeEntry(key) { entry, _ in
            entry.session = session
            entry.ackEnabled = ackEnabled
            entry.ackCoverage = nil
            entry.offloadState = .inProgress
        }
    }

    /// Only a verified terminal event can complete the matching session. A replay or lost link leaves a gap.
    func finish(_ key: Key, session: UUID, terminal: Bool, coverage: GooseHistoryAckCoverage = .init()) throws {
        try changeEntry(key) { entry, _ in
            guard entry.session == session, entry.offloadState == .inProgress else { return }
            entry.end(terminal: terminal, coverage: coverage)
        }
    }

    /// Before inserting, persist the dirty intent. A kill between the DB commit and the receipt is still dirty.
    func prepareDataWrite(_ key: Key) throws -> UInt64 {
        try changeEntry(key) { entry, state in
            state.nextDataRevision += 1
            entry.pendingDataRevision = state.nextDataRevision
            return state.nextDataRevision
        }
    }

    func dataCommitted(_ key: Key, revision: UInt64) throws {
        try changeEntry(key) { entry, _ in
            guard entry.pendingDataRevision == revision else { return }
            entry.lastDurableDataRevision = revision
            entry.pendingDataRevision = nil
        }
    }

    /// A write that is announced before it is made, so that its data is scored even when the app stops in between.
    struct Mark: Equatable, Sendable {
        let key: Key
        let revision: UInt64
    }

    /// Nil when the note could not be kept. The caller writes all the same.
    func willWrite(deviceId: String, clockEpoch: Int) -> Mark? {
        do {
            let key = try key(deviceId: deviceId, clockEpoch: clockEpoch)
            return Mark(key: key, revision: try prepareDataWrite(key))
        } catch { return nil }
    }

    /// Without this the mark stands, and the data is scored once too often.
    func didWrite(_ mark: Mark?) {
        if let mark { try? dataCommitted(mark.key, revision: mark.revision) }
    }

    /// Advance only through the input revision the caller actually scored. Newer data remains dirty.
    func scored(_ key: Key, through revision: UInt64) throws {
        try changeEntry(key) { entry, _ in
            let covered = min(revision, entry.pendingDataRevision ?? entry.lastDurableDataRevision)
            if let pending = entry.pendingDataRevision, pending <= covered { entry.pendingDataRevision = nil }
            entry.lastScoredRevision = max(entry.lastScoredRevision, min(covered, entry.lastDurableDataRevision))
        }
    }

    func advanceStoreRevision() throws {
        try update { $0.storeRevision += 1 }
    }
}
