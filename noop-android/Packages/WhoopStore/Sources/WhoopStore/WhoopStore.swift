import Foundation
import GRDB
import WhoopProtocol
#if canImport(Darwin)
import Darwin
#elseif canImport(Android)
import Android
#else
import Glibc
#endif

/// OpenWhoop persistence library — decoded streams are durable; raw frames are a
/// transient, compressed, prunable outbox. Built on GRDB/SQLite.
public enum WhoopStoreInfo {
    /// The store schema-version marker, bumped per migration. Surfaced in the backup manifest (#1410) so an
    /// export records the platform's schema version (a platform-scoped indicator — Android reports its Room
    /// version independently; the two numbering schemes are not expected to match).
    public static let schemaVersion = 97
}

/// Typed store failure contract at the `WhoopStore` adapter boundary (`DC-DUR-069`, `DC-DUR-070`).
/// Preserves the underlying diagnostic cause while distinguishing unavailability, lock contention,
/// space exhaustion, snapshot/migration failures, schema incompatibility, corruption, bad arguments, and I/O.
public enum CoreStoreError: Error, Sendable, Equatable, CustomStringConvertible {
    case unavailable(String)
    case busy(String)
    case insufficientSpace(String)
    case snapshotFailed(String)
    case migrationFailed(String)
    case incompatible(String)
    case corrupt(String)
    case invalidArgument(String)
    case io(String)

    public var cause: String {
        switch self {
        case .unavailable(let detail),
             .busy(let detail),
             .insufficientSpace(let detail),
             .snapshotFailed(let detail),
             .migrationFailed(let detail),
             .incompatible(let detail),
             .corrupt(let detail),
             .invalidArgument(let detail),
             .io(let detail):
            return detail
        }
    }

    public var wireCode: String {
        switch self {
        case .unavailable: return "unavailable"
        case .busy: return "busy"
        case .insufficientSpace: return "insufficientSpace"
        case .snapshotFailed: return "snapshotFailed"
        case .migrationFailed: return "migrationFailed"
        case .incompatible: return "incompatible"
        case .corrupt: return "corrupt"
        case .invalidArgument: return "invalidArgument"
        case .io: return "io"
        }
    }

    public var description: String {
        "\(wireCode): \(cause)"
    }

    public static func classify(_ error: any Error) -> CoreStoreError {
        if let typed = error as? CoreStoreError {
            return typed
        }
        if let gate = error as? WhoopStore.MigrationGateError {
            switch gate {
            case .postMigrationCheckFailed(let issues):
                return .migrationFailed("Post-migration quick_check failed: \(issues.joined(separator: ", "))")
            }
        }
        if error is DecodingError {
            return .corrupt(String(describing: error))
        }
        if let dbError = error as? DatabaseError {
            let detail = String(describing: dbError)
            switch dbError.resultCode {
            case .SQLITE_BUSY, .SQLITE_LOCKED:
                return .busy(detail)
            case .SQLITE_FULL:
                return .insufficientSpace(detail)
            case .SQLITE_CORRUPT, .SQLITE_NOTADB, .SQLITE_FORMAT:
                return .corrupt(detail)
            case .SQLITE_SCHEMA, .SQLITE_MISMATCH:
                return .incompatible(detail)
            case .SQLITE_MISUSE, .SQLITE_RANGE, .SQLITE_CONSTRAINT:
                return .invalidArgument(detail)
            case .SQLITE_CANTOPEN:
                return .unavailable(detail)
            case .SQLITE_IOERR, .SQLITE_PERM, .SQLITE_READONLY, .SQLITE_AUTH:
                return .io(detail)
            default:
                let lower = (dbError.message ?? "").lowercased()
                if lower.contains("no such table") || lower.contains("no such column") {
                    return .incompatible(detail)
                }
                if lower.contains("database is locked") || lower.contains("busy") {
                    return .busy(detail)
                }
                if lower.contains("malformed") || lower.contains("not a database") || lower.contains("corrupt") {
                    return .corrupt(detail)
                }
                return .io(detail)
            }
        }
        let nsError = error as NSError
        let detail = String(describing: error)
        if nsError.domain == NSPOSIXErrorDomain {
            switch Int32(nsError.code) {
            case ENOSPC:
                return .insufficientSpace(detail)
            case EBUSY, EAGAIN:
                return .busy(detail)
            case ENOENT:
                return .unavailable(detail)
            case EINVAL:
                return .invalidArgument(detail)
            default:
                return .io(detail)
            }
        }
        if nsError.domain == NSCocoaErrorDomain {
            switch nsError.code {
            case NSFileWriteOutOfSpaceError:
                return .insufficientSpace(detail)
            case NSFileNoSuchFileError, NSFileReadNoSuchFileError:
                return .unavailable(detail)
            default:
                return .io(detail)
            }
        }
        return .io(detail)
    }

    public static func classifyOpenFailure(_ error: any Error) -> CoreStoreError {
        if let typed = error as? CoreStoreError {
            return typed
        }
        if error is WhoopStore.MigrationGateError {
            return classify(error)
        }
        if error is DatabaseError || (error as NSError).domain == NSPOSIXErrorDomain || (error as NSError).domain == NSCocoaErrorDomain {
            return classify(error)
        }
        return .migrationFailed(String(describing: error))
    }
}

public typealias _WhoopStoreCoreStoreError = CoreStoreError

private final class WriterHealthState: @unchecked Sendable {
    private let lock = NSLock()
    private var isolatedReason: String?
    private var maintenanceFailure: CoreStoreError?
    private var pendingCheckpoint = false
    private var checkpointRetryScheduled = false
    private var resetHook: (@Sendable (Database) throws -> Void)?

    func checkAdmissible() throws {
        try lock.withLock {
            if let reason = isolatedReason {
                throw CoreStoreError.unavailable("Writer connection isolated after maintenance failure: \(reason)")
            }
        }
    }

    func isolateAfterResetFailure(_ error: any Error) {
        let detail = "Failed to restore synchronous/fullfsync PRAGMAs: \(error)"
        lock.withLock {
            isolatedReason = detail
            maintenanceFailure = .io(detail)
        }
    }

    func clearMaintenanceFailureIfHealthy() {
        lock.withLock {
            if isolatedReason == nil {
                maintenanceFailure = nil
            }
        }
    }

    var isIsolated: Bool {
        lock.withLock { isolatedReason != nil }
    }

    var lastMaintenanceFailure: CoreStoreError? {
        lock.withLock { maintenanceFailure }
    }

    var hasPendingCheckpoint: Bool {
        lock.withLock { pendingCheckpoint }
    }

    func markCheckpointCompleted() {
        lock.withLock { pendingCheckpoint = false }
    }

    /// Marks WAL checkpoint debt and returns true when a new background retry should be scheduled.
    func markCheckpointDeferred(requestRetry: Bool) -> Bool {
        lock.withLock {
            pendingCheckpoint = true
            guard requestRetry, !checkpointRetryScheduled, isolatedReason == nil else { return false }
            checkpointRetryScheduled = true
            return true
        }
    }

    func finishCheckpointRetrySchedule() {
        lock.withLock { checkpointRetryScheduled = false }
    }

    func setDurableResetHookForTesting(_ hook: (@Sendable (Database) throws -> Void)?) {
        lock.withLock { resetHook = hook }
    }

    func runResetHookIfPresent(_ db: Database) throws {
        let hook = lock.withLock { resetHook }
        try hook?(db)
    }
}

/// Serializes `DatabasePool` creation + migration so two concurrent opens of the SAME file can never
/// run their GRDB migrators at once (#261).
///
/// `WhoopStore(path:)` is opened from more than one place on the same file — the BLEManager's backfill
/// store and the app's MetricsRepository (see the `init(path:)` note). On the first launch after an
/// update that adds a migration, a cold *background* relaunch (iOS CoreBluetooth state restoration) can
/// fire both opens at once. Each `DatabaseMigrator` reads "migration N unapplied", both apply it, and
/// the loser's bookkeeping `INSERT` collides: `UNIQUE constraint failed: grdb_migrations.identifier`
/// (SQLITE_CONSTRAINT). That open throws — on iOS the backfill sees "store not ready" and the offload
/// is deferred to the next tick. It self-heals once one migrator commits, but the failed open is a
/// real, user-visible sync stall.
///
/// `openAndMigrate` is actor-isolated and fully synchronous (no `await` inside), so the actor's serial
/// executor runs exactly one open+migrate to completion before starting the next — closing the race at
/// the source, for every opener present and future, not just the two we know about. Opens are
/// launch-time-rare and a fully-migrated DB migrates nothing, so the serial gate costs nothing in
/// practice. Each caller still gets its OWN pool; only the open+migrate step is serialized.
private actor StoreOpenGate {
    static let shared = StoreOpenGate()

    func openAndMigrate(
        path: String, configuration config: Configuration, preMigrationSnapshotDirectory: String?
    ) throws -> DatabasePool {
        // Self-heal a foreign DB left in place by a bad cross-platform restore (#222): an Android
        // (Room) backup that slipped past the import guard replaces our file with one that has our
        // data tables but NO `grdb_migrations` bookkeeping. The migrator then thinks nothing is
        // applied, re-runs v1, and crashes with `table "device" already exists` on every open — the
        // store never bootstraps. Quarantine such a file BEFORE opening so we start fresh instead of
        // looping forever. (A normal GRDB backup carries grdb_migrations and is left untouched.)
        WhoopStore.quarantineIncompatibleDatabase(at: path)
        let pool: DatabasePool
        do {
            pool = try DatabasePool(path: path, configuration: config)
        } catch {
            throw CoreStoreError.classify(error)
        }
        do {
            try WhoopStore.migrateOnOpen(pool, at: path, snapshotDirectory: preMigrationSnapshotDirectory)
            return pool
        } catch {
            try? pool.close()
            if let typed = error as? CoreStoreError {
                throw typed
            }
            throw CoreStoreError.migrationFailed("Migration failed opening store at \(path): \(error)")
        }
    }
}

/// WhoopStore is an `actor`: its public API is `async`, and all GRDB work runs on the
/// actor's serial executor rather than the caller's (the main actor).
///
/// The connection is a GRDB `DatabasePool` (WAL): reads (`.read`) run CONCURRENTLY with the
/// backfill's bulk writes (`.write`) instead of serializing behind them (#755). A `DatabaseQueue`
/// funnels every read AND write through one serial executor, so the dashboard's ~40-55 reads
/// queued behind a multi-thousand-row import and froze Today for seconds. A Pool keeps a single
/// writer (writes still serialize, exactly as before, so every read-modify-write inside one
/// `.write` stays atomic) but serves reads from WAL snapshots in parallel (committed data only,
/// never a partial write). The actor still moves the synchronous-blocking GRDB calls off the
/// caller's (main) thread; what changed is read/write CONCURRENCY at the SQLite layer, not the
/// data or the query results.
public actor WhoopStore {
    public typealias CoreStoreError = _WhoopStoreCoreStoreError

    public enum WALCheckpointOutcome: Sendable, Equatable {
        case checkpointed(logFrames: Int, checkpointedFrames: Int)
        case noWAL
        case deferredBusy(busy: Int, logFrames: Int, checkpointedFrames: Int)
    }

    var stepDataRevision = StepDataRevisionIndex()
    let revisionInstanceToken = UUID().uuidString
    let dbWriter: any DatabaseWriter
    private let writerHealth = WriterHealthState()
    /// Single trusted clock (epoch milliseconds) governing open-time Undo pruning, receipt creation, listing, and expiry.
    /// Defaults to wall-clock `UndoTap.nowMs` for all live stores; overridden only by trusted Sample/test store openers.
    public nonisolated let clockNowMs: @Sendable () -> Int64

    /// On-disk path of the underlying SQLite database (`":memory:"` for in-memory stores).
    public nonisolated var databasePath: String { dbWriter.path }

    /// Deterministically closes the underlying SQLite writer/reader pool without requiring raw GRDB access.
    public nonisolated func close() throws {
        try dbWriter.close()
    }

    /// Synchronous device-registry facade bound to this store's writer and writer-isolation admission gate.
    public nonisolated var deviceRegistry: DeviceRegistryStore {
        DeviceRegistryStore(store: self)
    }

    @inline(__always)
    nonisolated func checkAdmissible() throws {
        try writerHealth.checkAdmissible()
    }

    private init(
        dbWriter: any DatabaseWriter,
        clockNowMs: @escaping @Sendable () -> Int64 = { UndoTap.nowMs }
    ) throws {
        self.dbWriter = dbWriter
        self.clockNowMs = clockNowMs
        try UpstreamMigrationBridge.adopt(dbWriter)
        try WhoopStore.makeMigrator().migrate(dbWriter)
    }

    /// Store an already-open, already-migrated writer WITHOUT re-running the migrator: the
    /// `StoreOpenGate` (below) opened the pool and migrated it under the process-wide open lock, so
    /// re-migrating here would be a redundant (and, if it raced a sibling opener, failing) second run.
    /// (#261)
    private init(
        preMigrated dbWriter: any DatabaseWriter,
        clockNowMs: @escaping @Sendable () -> Int64 = { UndoTap.nowMs }
    ) {
        self.dbWriter = dbWriter
        self.clockNowMs = clockNowMs
    }

    /// Open an existing, compatible store for offline inspection. Does not adopt, migrate,
    /// checkpoint, or tune the database. SQLite rejects writes on the underlying read-only connection.
    /// Keep a copied database's WAL/SHM siblings alongside it; immutable mode would hide WAL data.
    /// Unlike the normal initializer, a missing file fails instead of creating an empty store.
    public static func readOnly(
        path: String,
        clockNowMs: @escaping @Sendable () -> Int64 = { UndoTap.nowMs }
    ) throws -> WhoopStore {
        var configuration = Configuration()
        configuration.readonly = true
        return WhoopStore(
            preMigrated: try DatabaseQueue(path: path, configuration: configuration),
            clockNowMs: clockNowMs
        )
    }

    /// Open (creating if needed) a database at `path` and run migrations.
    /// Uses a `DatabasePool`, which enables WAL automatically, plus a 5-second busy timeout so two
    /// handles to the same file (BLEManager + MetricsRepository) don't deadlock on write contention.
    ///
    /// Open + migrate runs through `StoreOpenGate` so two concurrent openers of the SAME file never
    /// run their GRDB migrators at once (#261) — see that actor's note for the failure it prevents.
    public init(
        path: String,
        preMigrationSnapshotDirectory: String? = nil,
        clockNowMs: @escaping @Sendable () -> Int64 = { UndoTap.nowMs },
        pruneUndoOnOpen: Bool = true
    ) async throws {
        try Task.checkCancellation()
        if path == ":memory:" {
            try self.init(dbWriter: DatabaseQueue(), clockNowMs: clockNowMs)
            return
        }
        var config = Configuration()
        config.prepareDatabase { db in
            // Enable INCREMENTAL auto_vacuum on newly created (0-page) databases BEFORE tables/WAL
            // initialize page 1, so freed pages after cold-tier compaction or retention sweeps can
            // be reclaimed in bounded steps via `PRAGMA incremental_vacuum(N)` without full-DB
            // rewrites. On existing databases or read-only connections this is skipped cleanly.
            if !db.configuration.readonly,
               (try? Int.fetchOne(db, sql: "PRAGMA page_count")) == 0 {
                try db.execute(sql: "PRAGMA auto_vacuum = INCREMENTAL")
            }
            // `DatabasePool` puts the database in WAL mode itself (reads run as concurrent snapshots
            // alongside the single writer, #755), so there is no explicit `PRAGMA journal_mode = WAL`.
            // Bulk-write/read tuning. NORMAL is the recommended pairing with WAL: a phone that dies can lose
            // the last transactions. That is acceptable for everything whose source still has it. It is not
            // for a block of history the strap is about to free, which is why that one commits through
            // `durableWrite`. Bigger page cache + mmap + in-memory temp tables speed the
            // multi-thousand-row import/backfill writes.
            try db.execute(sql: Self.everydaySync)
            #if os(Android)
            try db.execute(sql: "PRAGMA cache_size = -4000")       // ~4 MB page cache per connection
            try db.execute(sql: "PRAGMA mmap_size = 16777216")     // 16 MB mmap cap to avoid Android LMK RSS bloat
            // 1000-page scheduling threshold only; active WAL readers can pin the log beyond this size.
            try db.execute(sql: "PRAGMA wal_autocheckpoint = 1000")
            #else
            try db.execute(sql: "PRAGMA cache_size = -16000")     // ~16 MB page cache
            try db.execute(sql: "PRAGMA mmap_size = 268435456")   // 256 MB memory-mapped I/O
            #endif
            try db.execute(sql: "PRAGMA temp_store = MEMORY")
        }
        config.busyMode = .timeout(5)
        // The write lock is taken at BEGIN, so the wait above applies. A transaction that reads first and then writes, after another
        // connection to the file has committed, fails at once otherwise, and opening a store does that several times.
        config.defaultTransactionKind = .immediate
        // Five simultaneous SQLite scans were faster on small stores, but on a multi-GB phone database
        // they saturated CPU and storage while SwiftUI missed frames. Two readers retain WAL overlap and
        // leave capacity for the UI instead of letting background presentation work flood the device.
        config.maximumReaderCount = 2
        let pool = try await StoreOpenGate.shared.openAndMigrate(
            path: path, configuration: config, preMigrationSnapshotDirectory: preMigrationSnapshotDirectory
        )
        let openNowMs = pruneUndoOnOpen ? clockNowMs() : nil
        try await pool.write { db in
            try Self.adoptRestModeMarkers(db)
            if let openNowMs {
                try UndoCopies.prune(db, nowMs: openNowMs)
            }
        }
        self.init(preMigrated: pool, clockNowMs: clockNowMs)
        // Temporary migration/read handles must never prune using the wrong session clock.
        if pruneUndoOnOpen { try await resumeStreamPruning() }
    }

    /// Move aside a database file that has our data tables but no GRDB migration bookkeeping — the
    /// signature of a foreign (Android/Room) DB dropped over ours by a bad restore (#222). Opening it
    /// would make the migrator re-run v1 and throw `table "device" already exists` forever. Moving it
    /// to a `.incompatible-<ts>` sidecar lets the next open create a clean store. A valid GRDB DB
    /// (has `grdb_migrations`) and a fresh/empty file are both left untouched. Best-effort + silent.
    static func quarantineIncompatibleDatabase(at path: String) {
        let fm = FileManager.default
        guard fm.fileExists(atPath: path) else { return }
        let names: Set<String>
        do {
            // Read-only probe of sqlite_master; a raw queue does NOT run migrations.
            let probe = try DatabaseQueue(path: path)
            names = try probe.read { db in
                try Set(String.fetchAll(db, sql: "SELECT name FROM sqlite_master WHERE type = 'table'"))
            }
        } catch {
            return // unreadable/locked → let the real open + migrator deal with it
        }
        let isForeign = !names.contains("grdb_migrations")
            && (names.contains("device") || names.contains("hrSample"))
        guard isForeign else { return }
        let stamp = ISO8601DateFormatter().string(from: Date()).replacingOccurrences(of: ":", with: "")
        let quarantine = "\(path).incompatible-\(stamp)"
        try? fm.removeItem(atPath: quarantine)
        do { try fm.moveItem(atPath: path, toPath: quarantine) } catch { return }
        // Drop the now-orphaned WAL/SHM sidecars so the fresh DB starts clean.
        for suffix in ["-wal", "-shm"] { try? fm.removeItem(atPath: path + suffix) }
    }

    /// An in-memory store (migrations applied). For tests.
    ///
    /// Backed by a `DatabaseQueue`, not a `DatabasePool`: GRDB has no in-memory `DatabasePool`
    /// (a Pool needs a real file so its reader connections can open WAL snapshots of it). A
    /// `DatabaseQueue` is also a `DatabaseWriter`, so this is API-identical; only the concurrency
    /// differs, which an in-memory test store doesn't exercise. The production `init(path:)` path
    /// is the one that gets the Pool (#755). Tests that need real read/write concurrency open a
    /// file-backed Pool directly.
    public static func inMemory(
        clockNowMs: @escaping @Sendable () -> Int64 = { UndoTap.nowMs }
    ) async throws -> WhoopStore {
        try WhoopStore(dbWriter: try DatabaseQueue(), clockNowMs: clockNowMs)
    }

    // MARK: - Synchronous GRDB helpers
    // GRDB 6 marks its sync read/write overloads @_disfavoredOverload so that in an async
    // context Swift would otherwise pick the async overloads. These thin wrappers are
    // regular (non-async) functions, so overload resolution always selects the synchronous
    // GRDB API — which then blocks on the actor's serial executor (off main thread).

    public nonisolated var isWriterIsolated: Bool { writerHealth.isIsolated }
    public nonisolated var lastMaintenanceFailure: CoreStoreError? { writerHealth.lastMaintenanceFailure }
    public nonisolated var hasPendingWALCheckpoint: Bool { writerHealth.hasPendingCheckpoint }

    package nonisolated func setDurableResetHookForTesting(_ hook: (@Sendable (Database) throws -> Void)?) {
        writerHealth.setDurableResetHookForTesting(hook)
    }

    @inline(__always)
    func syncRead<T>(_ block: (Database) throws -> T) throws -> T {
        try writerHealth.checkAdmissible()
        return try dbWriter.read(block)
    }

    @inline(__always)
    func syncWrite<T>(_ block: (Database) throws -> T) throws -> T {
        try writerHealth.checkAdmissible()
        return try dbWriter.write(block)
    }

    /// The same, and with `durably` as `durableWrite` does it.
    func syncWrite<T>(durably: Bool, _ block: (Database) throws -> T) throws -> T {
        try durably ? durableWrite(block) : syncWrite(block)
    }

    /// Typed write boundary mapping admission and transaction/commit errors to `CoreStoreError` (`DC-DUR-070`)
    /// without wrapping a throwing transaction body in a `.commit` success value.
    func syncWriteResult<T>(
        durably: Bool = false,
        _ block: (Database) throws -> T
    ) throws -> Result<T, CoreStoreError> {
        try Task.checkCancellation()
        do {
            let value = try syncWrite(durably: durably, block)
            return .success(value)
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            if Task.isCancelled { throw CancellationError() }
            return .failure(CoreStoreError.classify(error))
        }
    }

    /// How this store syncs its commits. One text for opening it and for going back after `durableWrite`.
    static let everydaySync = "PRAGMA synchronous = NORMAL"

    /// A commit that a phone which dies in the next instant cannot lose, nor any commit before it. In WAL mode
    /// `synchronous = FULL` syncs the whole log at the end of the commit. `fullfsync` makes Apple's systems
    /// empty the drive's own cache too, which their plain sync does not; elsewhere it does nothing.
    ///
    /// `block` has to change a row: SQLite syncs nothing for a commit that changed nothing.
    ///
    /// Restores `synchronous = NORMAL` and `fullfsync = OFF` explicitly after commit or rollback (`DC-DUR-724`).
    /// If PRAGMA restoration fails, the writer connection is isolated from subsequent writes and the maintenance
    /// failure is recorded while preserving the original transaction outcome (no duplicate mutation or false rollback).
    func durableWrite<T>(_ block: (Database) throws -> T) throws -> T {
        try writerHealth.checkAdmissible()
        var txOutcome: Result<T, any Error>!
        try dbWriter.writeWithoutTransaction { db in
            try db.execute(sql: "PRAGMA fullfsync = ON; PRAGMA synchronous = FULL")
            do {
                var committedValue: T!
                try db.inTransaction(.immediate) {
                    committedValue = try block(db)
                    return .commit
                }
                txOutcome = .success(committedValue)
            } catch {
                txOutcome = .failure(error)
            }

            do {
                if db.isInsideTransaction {
                    try? db.rollback()
                }
                try db.execute(sql: Self.everydaySync)
                try db.execute(sql: "PRAGMA fullfsync = OFF")
                try writerHealth.runResetHookIfPresent(db)
                writerHealth.clearMaintenanceFailureIfHealthy()
            } catch {
                writerHealth.isolateAfterResetFailure(error)
            }
        }
        return try txOutcome.get()
    }

    /// The READ counterpart that does NOT hold the actor. Use this for every read; `syncRead` remains for
    /// the few reads still nested inside a write.
    ///
    /// WHY: `syncRead` blocks the actor's serial executor for the whole query, so — despite the
    /// `DatabasePool` — no two reads in this app ever overlap, and a read also waits behind every other
    /// read. That is not a theoretical cost. Measured on a 1.7 GB store: the six `workouts()` reads behind
    /// one `workoutRows()` call took **0.15 s** when they ran first and **35.6 s** when three callers
    /// competed — identical queries, 237× apart, all of it queueing. Eight HR-window queries took 79 s.
    ///
    /// `nonisolated` + GRDB's async `read` fixes both halves: the call never touches the actor's executor,
    /// and GRDB serves it from its own reader pool as a WAL snapshot, so reads genuinely run in parallel
    /// with each other and with the writer. Nothing here mutates actor state — `dbWriter` is a `let` and
    /// GRDB's `DatabaseWriter` is Sendable and manages its own concurrency.
    ///
    /// Ordering: actor isolation used to impose an incidental order between a write and a following read.
    /// Within one task `await` still guarantees it; across tasks there was never a guarantee. Reads see
    /// committed data only, never a partial write.
    ///
    @inline(__always)
    nonisolated func asyncRead<T: Sendable>(_ block: @escaping @Sendable (Database) throws -> T) async throws -> T {
        try writerHealth.checkAdmissible()
        return try await dbWriter.read(block)
    }

    /// Adapter read boundary mapping store/SQLite/decode errors to `CoreStoreError` while rethrowing
    /// task cancellation (`DC-DUR-069`).
    package nonisolated func asyncReadResult<T: Sendable>(
        _ block: @escaping @Sendable (Database) throws -> T
    ) async throws -> Result<T, CoreStoreError> {
        try Task.checkCancellation()
        do {
            try writerHealth.checkAdmissible()
            let value = try await dbWriter.read { db in
                try Task.checkCancellation()
                return try block(db)
            }
            try Task.checkCancellation()
            return .success(value)
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            if Task.isCancelled { throw CancellationError() }
            return .failure(CoreStoreError.classify(error))
        }
    }

    // MARK: - Maintenance

    /// Fully checkpoint the WAL into the main database file and truncate the -wal file.
    /// Verifies SQLite's `(busy, log, checkpointed)` counters (`DC-DUR-027`). Throws `CoreStoreError.busy`
    /// and schedules a retry outside the writer when an active reader pins the WAL, or throws on missing
    /// status row / physical SQLite failure so file-level callers never copy an uncheckpointed database.
    public func checkpointWAL() async throws {
        let outcome = try await checkpointWALStatus(scheduleRetryOnBusy: true)
        if case let .deferredBusy(busy, logFrames, checkpointedFrames) = outcome {
            throw CoreStoreError.busy(
                "WAL checkpoint deferred while reader active (busy=\(busy), log=\(logFrames), checkpointed=\(checkpointedFrames))"
            )
        }
    }

    /// Runs `PRAGMA wal_checkpoint(TRUNCATE)` and classifies `(busy, log, checkpointed)` into
    /// `.checkpointed`, `.noWAL`, or `.deferredBusy` (`DC-DUR-027`). Reschedules outside the writer
    /// when a reader pins the WAL.
    public func checkpointWALStatus(scheduleRetryOnBusy: Bool = true) async throws -> WALCheckpointOutcome {
        try checkpointAndResume(scheduleRetryOnBusy: scheduleRetryOnBusy)
    }

    func checkpointAndResume(scheduleRetryOnBusy: Bool = true, drain: Bool = true) throws -> WALCheckpointOutcome {
        var outcome = try checkpointWALImpl()
        switch outcome {
        case .deferredBusy: break
        case .checkpointed, .noWAL:
            if drain, try drainStreamDebtAfterCheckpoint() {
                // A successful sweep writes new WAL frames. Include them in the checkpoint receipt.
                outcome = try checkpointWALImpl()
            }
        }
        switch outcome {
        case .checkpointed, .noWAL:
            writerHealth.markCheckpointCompleted()
        case .deferredBusy:
            if writerHealth.markCheckpointDeferred(requestRetry: scheduleRetryOnBusy) {
                scheduleDeferredCheckpointRetry()
            } else {
                _ = writerHealth.markCheckpointDeferred(requestRetry: false)
            }
        }
        return outcome
    }

    private func scheduleDeferredCheckpointRetry() {
        Task.detached { [weak self] in
            guard let self else { return }
            defer { self.writerHealth.finishCheckpointRetrySchedule() }
            for delayMs in [25, 75, 150, 300] {
                if Task.isCancelled { return }
                try? await Task.sleep(nanoseconds: UInt64(delayMs) * 1_000_000)
                guard self.hasPendingWALCheckpoint, !self.isWriterIsolated else { return }
                if let outcome = try? await self.checkpointWALStatus(scheduleRetryOnBusy: false) {
                    switch outcome {
                    case .checkpointed, .noWAL:
                        return
                    case .deferredBusy:
                        continue
                    }
                } else {
                    return
                }
            }
        }
    }

    /// #1410: append one app-level event (e.g. `APP_VERSION_CHANGED`) onto the event table. Idempotent on
    /// the `(deviceId, ts, kind)` primary key. Twin of Android `WhoopRepository.recordEvent`.
    public func recordEvent(deviceId: String, ts: Int, kind: String, payloadJSON: String) async throws {
        try syncWrite { db in
            try db.execute(sql: """
                INSERT INTO event (deviceId, ts, kind, payloadJSON) VALUES (?, ?, ?, ?)
                ON CONFLICT(deviceId, ts, kind) DO NOTHING
                """, arguments: [deviceId, ts, kind, payloadJSON])
        }
    }

    /// Non-async so GRDB's synchronous `writeWithoutTransaction` overload is chosen (mirrors the
    /// syncRead/syncWrite pattern). Runs on the actor's executor, off the main thread.
    func checkpointWALImpl(
        fetchRow: ((Database) throws -> Row?)? = nil
    ) throws -> WALCheckpointOutcome {
        try writerHealth.checkAdmissible()
        return try dbWriter.writeWithoutTransaction { db in
            let row = try fetchRow?(db) ?? Row.fetchOne(db, sql: "PRAGMA wal_checkpoint(TRUNCATE)")
            guard let row, row.count >= 3,
                  let busy: Int = row[0],
                  let logFrames: Int = row[1],
                  let checkpointedFrames: Int = row[2] else {
                throw CoreStoreError.io("PRAGMA wal_checkpoint(TRUNCATE) returned no valid 3-column status row")
            }
            if busy == 0 && logFrames == -1 && checkpointedFrames == -1 {
                return .noWAL
            }
            guard busy >= 0, logFrames >= 0, checkpointedFrames >= 0, checkpointedFrames <= logFrames else {
                throw CoreStoreError.io(
                    "PRAGMA wal_checkpoint(TRUNCATE) returned invalid counters (busy=\(busy), log=\(logFrames), checkpointed=\(checkpointedFrames))"
                )
            }
            if busy == 0 && checkpointedFrames == logFrames {
                return .checkpointed(logFrames: logFrames, checkpointedFrames: checkpointedFrames)
            }
            return .deferredBusy(busy: busy, logFrames: logFrames, checkpointedFrames: checkpointedFrames)
        }
    }

    /// Reclaim up to `pages` freelist pages via `PRAGMA incremental_vacuum(N)` when the database
    /// is configured with `auto_vacuum = INCREMENTAL` (mode 2). Safe no-op on legacy `auto_vacuum = NONE`
    /// databases or when no freelist pages exist. Returns the number of freelist pages reclaimed.
    @discardableResult
    public func incrementalVacuum(pages: Int = 2000) async throws -> Int {
        try incrementalVacuumImpl(pages: pages)
    }

    func incrementalVacuumImpl(pages: Int = 2000) throws -> Int {
        try writerHealth.checkAdmissible()
        let capped = max(1, pages)
        return try dbWriter.writeWithoutTransaction { db in
            let mode = try Int.fetchOne(db, sql: "PRAGMA auto_vacuum") ?? 0
            guard mode == 2 else { return 0 }
            let before = try Int.fetchOne(db, sql: "PRAGMA freelist_count") ?? 0
            guard before > 0 else { return 0 }
            try db.execute(sql: "PRAGMA incremental_vacuum(\(capped))")
            let after = try Int.fetchOne(db, sql: "PRAGMA freelist_count") ?? 0
            return max(0, before - after)
        }
    }

    /// Permanently delete every recorded sample/derived row for one device across all `deviceId`-keyed
    /// tables (16+ `DELETE FROM <table> WHERE deviceId = ?` in one GRDB transaction). Wraps the
    /// synchronous `DeviceRegistryStore.deleteAllData` so the heavy multi-table write runs on the actor's
    /// own serial executor, OFF the main thread. The "Delete all of this device's data" and "Remove
    /// Apple Health data" actions previously ran this same store write synchronously on the main actor and
    /// froze the UI on a large dataset. The `pairedDevice` registry row is left intact (archiving/removing
    /// it is a separate op). Async entry point; the actual write is on `deleteAllDataImpl`.
    public func deleteAllData(deviceId: String) async throws {
        try deleteAllDataImpl(deviceId: deviceId)
    }

    /// Non-async so the synchronous `DeviceRegistryStore.deleteAllData` (a blocking GRDB write) is called
    /// directly (mirrors the syncRead/syncWrite pattern). Runs on the actor's executor, off the main
    /// thread. Builds the synchronous registry wrapper over the same GRDB writer the store owns.
    private func deleteAllDataImpl(deviceId: String) throws {
        try DeviceRegistryStore(store: self).deleteAllData(deviceId: deviceId)
    }

    /// The id that `deviceId` has now: another one once the strap got the id of its serial, or its entry was merged into another.
    public func idNow(of deviceId: String) async throws -> String {
        try syncRead { db in try DeviceRegistryStore.idNow(db, of: deviceId, newest: nil) } ?? deviceId
    }

    /// Moves one device's recordings and computed rows onto another id; see `DeviceRegistryStore.reKeyDeviceData`.
    public func reKeyDeviceData(from: String, to: String) async throws {
        try DeviceRegistryStore(store: self).reKeyDeviceData(from: from, to: to)
    }

    /// Total on-disk size of the database — the main file plus its `-wal`/`-shm` siblings — in bytes.
    /// Drives the iOS Storage diagnostics screen (#590). `nil` for an in-memory store (no path). Runs
    /// on the actor's executor, off the main thread. Note (#755): under the `DatabasePool` the `-wal`
    /// component can stay non-zero while a reader connection holds an open snapshot, so a `checkpointWAL`
    /// may not fully truncate it; this total stays correct (it always includes the sidecars) but can
    /// read a little higher than the old single-connection `DatabaseQueue` did right after a checkpoint.
    public func databaseFileSizeBytes() async -> Int64? {
        let base = dbWriter.path
        guard base != ":memory:", !base.isEmpty else { return nil }
        let fm = FileManager.default
        var total: Int64 = 0
        var found = false
        for suffix in ["", "-wal", "-shm"] {
            let path = base + suffix
            if let size = (try? fm.attributesOfItem(atPath: path))?[.size] as? NSNumber {
                total += size.int64Value
                found = true
            }
        }
        return found ? total : nil
    }

    // MARK: - Introspection (used by tests)

    public func tableNames() async throws -> Set<String> {
        try syncRead { db in
            try Set(String.fetchAll(db,
                sql: "SELECT name FROM sqlite_master WHERE type = 'table'"))
        }
    }

    public func primaryKeyColumns(_ table: String) async throws -> [String] {
        try syncRead { db in
            try db.primaryKey(table).columns
        }
    }

    public func columnNamesForTest(table: String) async throws -> [String] {
        try syncRead { db in
            try db.columns(in: table).map(\.name)
        }
    }

    /// True when `column` is NULLABLE and carries NO SQL DEFAULT; nil when the column does not exist.
    /// Migration tests use this to prove an added column is genuinely additive: a NOT NULL or a DEFAULT
    /// would turn "the strap never reported this" into a fabricated value that reads identically to a
    /// real one.
    public func columnIsNullableWithoutDefaultForTest(table: String, column: String) async throws -> Bool? {
        try syncRead { db in
            guard let c = try db.columns(in: table).first(where: { $0.name == column }) else { return nil }
            return !c.isNotNull && c.defaultValueSQL == nil
        }
    }

    public func indexNamesForTest(table: String) async throws -> Set<String> {
        try syncRead { db in
            try Set(db.indexes(on: table).map(\.name))
        }
    }
}

/// Compact process-local cache witness keyed by owner and UTC day. Cycle windows move with `now`, so
/// using their exact end timestamp as a cache key would invalidate an otherwise unchanged active cycle
/// every second. Keeping revisions per UTC day makes the signature stable until a row in that day lands.
/// Its process-lifetime size is proportional to owners × UTC days that receive new step rows.
struct StepDataRevisionIndex {
    private static let utcDaySeconds = 86_400
    private var nextRevision = 0
    private var byOwnerDay: [OwnerDay: Int] = [:]

    private struct OwnerDay: Hashable {
        let owner: String
        let day: Int
    }

    mutating func record(deviceId: String, insertedTimestamps: [Int]) {
        guard !insertedTimestamps.isEmpty else { return }
        nextRevision += 1
        for timestamp in insertedTimestamps {
            byOwnerDay[OwnerDay(owner: deviceId, day: timestamp.floorDividing(by: Self.utcDaySeconds))]
                = nextRevision
        }
    }

    func signature(deviceId: String, from: Int, to: Int) -> String {
        guard to > from else { return "" }
        let first = from.floorDividing(by: Self.utcDaySeconds)
        let last = (to - 1).floorDividing(by: Self.utcDaySeconds)
        return (first...last).map { day in
            "\(day):\(byOwnerDay[OwnerDay(owner: deviceId, day: day), default: 0])"
        }.joined(separator: ",")
    }
}

private extension Int {
    func floorDividing(by divisor: Int) -> Int {
        let quotient = self / divisor
        let remainder = self % divisor
        return remainder < 0 ? quotient - 1 : quotient
    }
}
