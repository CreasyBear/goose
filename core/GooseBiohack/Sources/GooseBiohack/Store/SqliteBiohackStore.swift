import Foundation
import GRDB
import enum StrandCore.CoreAnalysis
#if canImport(Darwin)
import Darwin
#elseif canImport(Android)
import Android
#else
import Glibc
#endif

/// `goose_biohack.sqlite` `BiohackStore` (Android `SqliteBiohackStore`) on GRDB: a WAL `DatabasePool` for a file, a
/// `DatabaseQueue` for `:memory:`. Foreign keys on, schema v1–v7 on `PRAGMA user_version` (`BiohackSchema`).
///
/// Every method runs synchronously on this actor with no suspension inside, so each one is atomic with respect to the others,
/// like Kotlin's `synchronized(lock)`; the actor keeps all of it off the main actor. Another process (the widget) is
/// serialized by SQLite's own locks. On iOS, call `suspendForBackground()` when the app leaves the foreground so no file
/// lock is held while suspended (`0xdead10cc`), and `interrupt()` to cancel a running statement.
public actor SqliteBiohackStore: BiohackStore {
    public private(set) var mutationGeneration: Int64 = 0
    public nonisolated let writer: any DatabaseWriter
    /// Dose rows the v6 indexes cannot see because their stored payload does not decode (`BiohackSchema.migrate`): zero in
    /// a healthy file. Such a dose is kept as it is, and missing from site rotation and adherence.
    public nonisolated let unindexedDoseCount: Int
    /// Programs whose first day this open could not write (a full phone, or the widget holding the file). The update itself is
    /// whole: these are read as the build before this one read them, from the program's first instant, and the next open
    /// writes them. The phone says how many rather than letting a program's days shift in silence.
    public nonisolated let programsWithoutFirstDay: Int
    /// Vials that this open gave a last day, because the file is from before vials had one (`InventoryLot.clockOfMixing`). For a restored
    /// archive to say, as the restore of a vault does (`BiohackRestoreSummary.vialsWithWorkedOutLastDay`).
    public nonisolated let vialsWithWorkedOutLastDay: Int
    /// Schema `PRAGMA user_version` observed on disk before migration (equals `BiohackSchema.version` on a fresh/up-to-date DB).
    public nonisolated let foundSchemaVersion: Int
    private let dbName: String
    /// Lock-guarded mutable per-op `(zone, clock)` context so a cached persistent WAL store never freezes the
    /// first caller's timezone or timestamp (`P1-3`).
    private final class OpContext: @unchecked Sendable {
        private let lock = NSLock()
        private var _zone: PkZone?
        private var _clock: @Sendable () -> Int64
        init(zone: PkZone?, clock: @escaping @Sendable () -> Int64) {
            _zone = zone
            _clock = clock
        }
        var zone: PkZone { lock.withLock { _zone ?? .utc } }
        /// The phone's zone, nil while no caller has given one.
        var knownZone: PkZone? { lock.withLock { _zone } }
        var now: Int64 { lock.withLock { _clock() } }
        /// Whether `zone` is the first one that was given.
        func update(zone: PkZone?, clock: @escaping @Sendable () -> Int64) -> Bool {
            lock.withLock {
                let isFirst = _zone == nil && zone != nil
                _zone = zone ?? _zone
                _clock = clock
                return isFirst
            }
        }
    }

    private let opContext: OpContext
    private var zone: PkZone { opContext.zone }
    private func clock() -> Int64 { opContext.now }

    /// Refreshes the per-op timezone and clock on a cached live store (`P1-3`). A call that decides no day gives no zone, and the
    /// one from before stays.
    package nonisolated func updateOpContext(zone: PkZone?, clock: @escaping @Sendable () -> Int64) {
        if opContext.update(zone: zone, clock: clock), let zone {
            try? writer.writeWithoutTransaction { db in try Self.settleSchedules(db, phone: zone) }
        }
    }

    private let tempReadOnlyDir: URL?
    private let pauseBookId = UUID()
    /// The stored presets with no unit that the log has been told of (`hasUnit`).
    private var presetsWithoutUnit: Set<String> = []
    /// The doses that cannot be read that the log has been told of (`dose(_:in:)`).
    private var unreadableDoses: Set<String> = []
    /// The schedules that cannot be read that the log has been told of (`readableSchedules`).
    private var unreadableSchedules: Set<String> = []

    private static let tempCopyLock = NSLock()
    nonisolated(unsafe) private static var _tempReadOnlyCopyCount: Int = 0

    /// Process-wide count of scratch copies made by `init(readOnlyPath:)` for closed WAL files.
    public static var tempReadOnlyCopyCount: Int {
        tempCopyLock.withLock { _tempReadOnlyCopyCount }
    }

    package static func resetTempReadOnlyCopyCount() {
        tempCopyLock.withLock { _tempReadOnlyCopyCount = 0 }
    }

    /// True when a `pk_intake_recovery` key belongs to durable dose/stack confirm receipts (not an unfinished intake/food action).
    static func isReceiptRecoveryKey(_ id: String) -> Bool {
        id.hasPrefix("stackReceipt:") || id.hasPrefix("confirmReq:")
    }

    /// Reads `PRAGMA user_version` without running `BiohackSchema.migrate`. Returns 0 when the file does not exist.
    package static func inspectSchemaVersion(path: String) throws -> Int {
        guard !path.isEmpty, path != ":memory:", FileManager.default.fileExists(atPath: path) else { return 0 }
        var config = Configuration()
        config.readonly = true
        config.busyMode = .timeout(2)
        do {
            let dbQueue = try DatabaseQueue(path: path, configuration: config)
            defer { try? dbQueue.close() }
            return try dbQueue.read { db in try Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0 }
        } catch let error as DatabaseError
            where error.resultCode == .SQLITE_CANTOPEN && NoopBakArchive.isWalModeFile(path) {
            return try NoopBakArchive.withReadOnlyOpenable(path) { readable in
                let dbQueue = try DatabaseQueue(path: readable, configuration: config)
                defer { try? dbQueue.close() }
                return try dbQueue.read { db in try Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0 }
            }
        }
    }

    /// Opens `path` (a pool in WAL mode) or an in-memory database for `nil` / `":memory:"`, upgrades the schema and runs the
    /// open-time side effects. `zone` is the phone's, for a vial or a program of an older file whose own zone no dose tells. Throws `BiohackStoreError.unsupportedSchemaVersion` for a file newer than schema 7.
    /// Nil when the caller knows no zone. It then has to be a file of this version, and `updateOpContext` gives the zone later.
    ///
    /// An older file is copied whole before it is upgraded (`JournalFile.Look.keepCopy`), whoever opens it first, the app or the
    /// widget. Until that copy stands nothing here writes to the file: no journal mode, no checkpoint, no table and no version. If
    /// the copy cannot be made or does not read back, or the upgrade fails, this throws and the file is what it was, byte for byte.
    ///
    /// Every error thrown here has a hold (`BiohackStoreError.hold`): why the journal stays shut, and what the user can do.
    /// A restore that was cut short is finished first, and one that has put its journal in place is settled once that opened.
    ///
    /// Blocking file I/O that can wait up to `openDeadline` for another process's lock: construct the store off the main actor
    /// (`ios-metal-ble-sidestore` §2), never from `View.body` or a `@MainActor` initializer.
    public convenience init(path: String?, zone: PkZone?, clock: @escaping @Sendable () -> Int64,
                            observesSuspensionNotifications: Bool = true, countUnindexedDoses: Bool = true) throws {
        try self.init(path: path, zone: zone, clock: clock,
                      observesSuspensionNotifications: observesSuspensionNotifications,
                      countUnindexedDoses: countUnindexedDoses, beforeMigrate: nil)
    }

    internal init(path: String?, zone: PkZone?, clock: @escaping @Sendable () -> Int64,
                  observesSuspensionNotifications: Bool = true, countUnindexedDoses: Bool = true,
                  beforeMigrate: ((Database) throws -> Void)? = nil) throws {
        let deadline = ContinuousClock.now + Self.openDeadline
        let opening = OpenPhase()
        defer { opening.finish() }
        var config = Configuration()
        config.foreignKeysEnabled = true
        // The app and its widget open the same file: wait for the other process's lock instead of failing at once. While
        // the store is opening, a lock wait may only use what is left of the open's deadline (GRDB's pool open can write).
        config.busyMode = .timeout(5)
        // Writes take SQLite's write lock at BEGIN, so the busy wait applies. A DEFERRED transaction that read first and then
        // writes after the other process committed fails at once with SQLITE_BUSY (no wait can fix a stale snapshot).
        config.defaultTransactionKind = .immediate
        let disablesWalPersistence = !observesSuspensionNotifications && path != nil && path != ":memory:"
        config.prepareDatabase { db in
            if opening.isOpen { sqlite3_busy_timeout(db.sqliteConnection, Self.millisecondsLeft(until: deadline)) }
            if disablesWalPersistence {
                // Apple's system SQLite defaults SQLITE_FCNTL_PERSIST_WAL to 1, leaving zero-byte `-wal`/`-shm`
                // after close; short-lived non-resident stores (JNI ops, tests) must release them cleanly.
                var persist: Int32 = 0
                sqlite3_file_control(db.sqliteConnection, nil, SQLITE_FCNTL_PERSIST_WAL, &persist)
            }
        }
        config.observesSuspensionNotifications = observesSuspensionNotifications
        config.label = "goose_biohack"
        self.opContext = OpContext(zone: zone, clock: clock)
        self.tempReadOnlyDir = nil
        var observedVersion = BiohackSchema.version
        var unsettled = 0, datedVials = 0
        // Read from the file after the update has failed. Only then is it known that nothing of it is there.
        var updateWasTakenBack = false
        // The pool, for the failure path alone: `writer` cannot be read there, because an open that failed before it was set
        // leaves it unassigned.
        var poolToClose: (any DatabaseWriter)?
        // The read-only connection that the file is looked at over, and copied over. It ends last.
        var look: JournalFile.Look?
        do {
            if let path, path != ":memory:" {
                try JournalFile.finishRestore(path)
                look = try Self.retryingWhileBusy(until: deadline) {
                    try JournalFile.Look.at(path, observesSuspensionNotifications: observesSuspensionNotifications)
                }
                if let look, look.version > BiohackSchema.version {
                    throw BiohackStoreError.unsupportedSchemaVersion(found: look.version, supported: BiohackSchema.version)
                }
                if let look, (1..<BiohackSchema.version).contains(look.version) {
                    observedVersion = look.version
                    do {
                        try Self.update(path, seenOver: look, configuration: config, deadline: deadline, zone: zone ?? .utc,
                                        nowMs: clock() * 1_000, beforeMigrate: beforeMigrate)
                    } catch {
                        updateWasTakenBack = look.versionNow().map { $0 < BiohackSchema.version } ?? false
                        throw error
                    }
                }
                writer = try Self.retryingWhileBusy(until: deadline) { try DatabasePool(path: path, configuration: config) }
                poolToClose = writer
                dbName = URL(fileURLWithPath: path).lastPathComponent
            } else {
                writer = try DatabaseQueue(configuration: config)
                dbName = ":memory:"
            }
            let opened = writer
            unindexedDoseCount = try Self.retryingWhileBusy(until: deadline) {
                try opened.writeWithoutTransaction { db in
                    sqlite3_busy_timeout(db.sqliteConnection, Self.millisecondsLeft(until: deadline))
                    defer { sqlite3_busy_timeout(db.sqliteConnection, Self.busyTimeoutMilliseconds) }
                    // The lowest, because an older file is of this version by now.
                    observedVersion = try min(observedVersion, Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0)
                    if observedVersion == 0 || observedVersion == BiohackSchema.version { try beforeMigrate?(db) }
                    let unindexed = try BiohackSchema.migrate(db, zone: zone ?? .utc, countUnindexedDoses: countUnindexedDoses) { _ in
                        // An older file is updated above, after its copy. One that is still older here has none.
                        throw BiohackStoreError.journalNotOpened("The journal was replaced by an older one while it opened.")
                    }
                    // An older file has no last day of any vial, so each one that expires has just got its own.
                    if (1..<BiohackSchema.version).contains(observedVersion) {
                        datedVials = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM \(S.tableInventoryLots) WHERE last_day_iso IS NOT NULL") ?? 0
                    }
                    // Compounds logged before places were stored get theirs now. A failure here never keeps the store shut:
                    // `compoundPlaces()` gives the same answer from the doses, and the next dose write stores it.
                    if let places = try? Self.readCompoundPlaces(db), places.current != places.stored {
                        try? db.inTransaction(.immediate) {
                            try Self.assignCompoundPlaces(db)
                            return .commit
                        }
                    }
                    // Nor does a schedule that got no first day here: it is counted, and the next open gives it.
                    if let zone {
                        do {
                            try Self.settleSchedules(db, phone: zone)
                        } catch {
                            CoreAnalysis.PassLog.append("biohack: the first day of a program was not written: \(error)")
                        }
                        unsettled = (try? Self.unsettledScheduleCount(db, phone: zone)) ?? 0
                    }
                    // Copies past their 15 minutes go at the next open too. Nor does a failure here keep the store shut.
                    let nowMs = clock() * 1_000
                    if (try? UndoLog.hasEnded(db, nowMs: nowMs)) == true {
                        try? db.inTransaction(.immediate) {
                            try UndoLog.prune(db, nowMs: nowMs, everyDose: false)
                            return .commit
                        }
                    }
                    return unindexed
                }
            }
        } catch {
            // `look` is still there, so this is not the last connection to close and SQLite does not write the `-wal` into the file.
            (poolToClose as? DatabasePool)?.releaseMemory()
            try? poolToClose?.close()
            look?.end()
            throw BiohackStoreError.keepingShut(error, path: path, updateWasTakenBack: updateWasTakenBack)
        }
        look?.end()
        programsWithoutFirstDay = unsettled
        vialsWithWorkedOutLastDay = datedVials
        foundSchemaVersion = observedVersion
        if let path, path != ":memory:" {
            JournalFile.settleRestore(path, nowMs: clock() * 1_000)
            JournalFile.removeEndedCopies(beside: path, nowMs: clock() * 1_000)
        }
    }

    /// The whole open (probe, pool, migration), including SQLite's own lock waits, gives up after this long.
    static let openDeadline: Duration = .seconds(2)
    /// After the open, a statement waits this long for the other process's lock (`busyMode = .timeout(5)`).
    private static let busyTimeoutMilliseconds: Int32 = 5_000

    /// Whether `init` is still running, for connections GRDB creates meanwhile. Readers created later keep the 5 s wait.
    private final class OpenPhase: @unchecked Sendable {
        // @unchecked: `open` is only read and written under `lock`.
        private let lock = NSLock()
        private var open = true
        var isOpen: Bool { lock.withLock { open } }
        func finish() { lock.withLock { open = false } }
    }

    private static func millisecondsLeft(until deadline: ContinuousClock.Instant) -> Int32 {
        let left = deadline - ContinuousClock.now
        if left <= .zero { return 0 }
        return Int32(clamping: left.components.seconds * 1_000 + left.components.attoseconds / 1_000_000_000_000_000)
    }

    /// Two processes opening one file at once: switching a new file to WAL takes a lock SQLite refuses at once (no busy
    /// wait, to avoid deadlock), so the loser retries until `deadline` (monotonic time, not an attempt count). Every
    /// migration step re-checks its version, so a retry after the other process finished is a no-op.
    static func retryingWhileBusy<T>(until deadline: ContinuousClock.Instant, _ body: () throws -> T) throws -> T {
        while true {
            do {
                return try body()
            } catch let error as DatabaseError
                where (error.resultCode == .SQLITE_BUSY || error.resultCode == .SQLITE_LOCKED) && ContinuousClock.now < deadline {
                Thread.sleep(forTimeInterval: 0.02)
            }
        }
    }

    /// Brings the journal of an older Goose to this version: the one update there is, on the iPhone and on Android.
    ///
    /// Over a plain connection, in the mode the file is in, and before the pool opens it. The pool changes that mode as it opens, and
    /// makes and drops a table of its own (GRDB's `setUpWALMode`), so the pool is for a file that has its copy. The order is:
    /// 1. the journal's write lock, which writes nothing. From here on nobody else can save anything.
    /// 2. the copy, over `look`, which can only read. It is read back and checked.
    /// 3. the first write.
    /// The update is one transaction, so an error in it leaves the file byte for byte, and the copy of a journal that is still what
    /// it was goes again.
    private static func update(_ path: String, seenOver look: JournalFile.Look, configuration: Configuration,
                               deadline: ContinuousClock.Instant, zone: PkZone, nowMs: Int64,
                               beforeMigrate: ((Database) throws -> Void)?) throws {
        let older = try retryingWhileBusy(until: deadline) { try DatabaseQueue(path: path, configuration: configuration) }
        defer { try? older.close() }
        var copy: URL?
        do {
            try retryingWhileBusy(until: deadline) {
                try older.writeWithoutTransaction { db in
                    sqlite3_busy_timeout(db.sqliteConnection, millisecondsLeft(until: deadline))
                    try beforeMigrate?(db)
                    try BiohackSchema.upgrade(db, zone: zone) { version in
                        if let earlier = copy { try? FileManager.default.removeItem(at: earlier) }
                        copy = nil
                        copy = try look.keepCopy(version: version, nowMs: nowMs)
                    }
                }
            }
        } catch {
            // Not sure means keep it.
            if let copy, let now = look.versionNow(), now < BiohackSchema.version { try? FileManager.default.removeItem(at: copy) }
            throw error
        }
    }

    /// Asks SQLite to stop the statement running now (`sqlite3_interrupt`); it fails with `SQLITE_INTERRUPT`.
    package nonisolated func interrupt() { writer.interrupt() }

    /// Posts GRDB's suspend notification: stores opened with `observesSuspensionNotifications` release their locks.
    public static func suspendForBackground() { NotificationCenter.default.post(name: Database.suspendNotification, object: nil) }
    public static func resumeFromBackground() { NotificationCenter.default.post(name: Database.resumeNotification, object: nil) }

    /// Closes every pooled reader before closing the writer (`DatabasePool.close()` closes the writer first, which
    /// leaves readers holding the WAL and prevents SQLite from removing `-wal`/`-shm` on close).
    deinit {
        SchedulePauseBook.shared.removeStore(pauseBookId)
        if let tempReadOnlyDir {
            try? FileManager.default.removeItem(at: tempReadOnlyDir)
        }
    }

    public nonisolated func closeAllConnections() throws {
        SchedulePauseBook.shared.removeStore(pauseBookId)
        (writer as? DatabasePool)?.releaseMemory()
        try writer.close()
        if let tempReadOnlyDir {
            try? FileManager.default.removeItem(at: tempReadOnlyDir)
        }
    }

    public func close() throws { try closeAllConnections() }

    private func noteCommitted() { mutationGeneration += 1 }

    /// Durable monotonic mutation counter stored in SQLite header `PRAGMA application_id` (offset 68..71).
    /// Keeps `PRAGMA user_version`, all 23 table schemas, `goose_twin_state` row counts, and
    /// `pk_intake_recovery` emptiness intact while remaining transactional, WAL-visible, and readable via `SQLITE_OPEN_READONLY`.
    public func journalRevision() throws -> UInt64 {
        try writer.read { db in try Self.journalRevision(db) }
    }

    private static func journalRevision(_ db: Database) throws -> UInt64 {
        let raw = try Int32.fetchOne(db, sql: "PRAGMA application_id") ?? 0
        return UInt64(UInt32(bitPattern: raw))
    }

    private func bumpJournalRevision(_ db: Database) throws {
        let raw = try Int32.fetchOne(db, sql: "PRAGMA application_id") ?? 0
        let next = UInt32(bitPattern: raw) &+ 1
        let signed = Int32(bitPattern: next == 0 ? 1 : next)
        try db.execute(sql: "PRAGMA application_id = \(signed)")
    }

    private typealias S = BiohackSchema

    // MARK: Compound places

    public func compoundPlaces() throws -> [String: Int] {
        try writer.read { db in try Self.readCompoundPlaces(db).current }
    }

    /// The map as stored, and as it stands with the doses in the store counted. They differ only in a store no build that
    /// stores places has written to yet, so a read-only open gives the colours the next write will keep.
    private static func readCompoundPlaces(_ db: Database) throws -> (stored: [String: Int], current: [String: Int]) {
        let hasTable = try Bool.fetchOne(db, sql: "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
                                         arguments: [S.tableTwinState]) == true
        let stored = try hasTable ? GooseCompoundPlaces.decode(
            Row.fetchOne(db, sql: "SELECT payload_json FROM \(S.tableTwinState) WHERE state_key = ? LIMIT 1",
                         arguments: [GooseCompoundPlaces.stateKey]).flatMap { SqlCell.text($0, 0) }) : [:]
        let firstDoses = try Row.fetchAll(db, sql: "SELECT compound_id, MIN(takenAt) FROM \(S.tableDoses) " +
                                          "WHERE compound_id IS NOT NULL GROUP BY compound_id")
            .map { (compoundId: SqlCell.text($0, 0) ?? "", takenAtEpochSec: SqlCell.int64($0, 1)) }
        guard firstDoses.contains(where: { stored[$0.compoundId] == nil }) else { return (stored, stored) }
        // A custom compound that does not decode has no curve to draw. It must not stop a dose from being saved.
        let customs = try Row.fetchAll(db, sql: "SELECT payload FROM \(S.tableCustomCompounds) ORDER BY id")
            .compactMap { try? BiohackJsonCodec.decodeCustomCompound(SqlCell.text($0, 0) ?? "") }
        return (stored, GooseCompoundPlaces.assign(stored, firstDoses: firstDoses, customCompounds: customs))
    }

    /// Gives a place to every compound that has a stored dose, a curve and no place. Writes only if something changed.
    private static func assignCompoundPlaces(_ db: Database) throws {
        let places = try readCompoundPlaces(db)
        if places.current != places.stored { try writeCompoundPlaces(db, places.current) }
    }

    /// The row carries no time: nothing reads one, and the same places then give the same backup.
    private static func writeCompoundPlaces(_ db: Database, _ places: [String: Int]) throws {
        try BiohackSchema.ensureTwinStateTable(db)
        try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableTwinState) (state_key, schema_version, payload_json, updated_epoch_sec) " +
                       "VALUES (?, ?, ?, 0)",
                       arguments: [GooseCompoundPlaces.stateKey, GooseCompoundPlaces.schemaVersion, try GooseCompoundPlaces.encode(places)])
    }

    /// Ends every write that can store a dose or give a compound its curve, inside that write's own transaction.
    private func finishDoseWrite(_ db: Database) throws {
        try Self.assignCompoundPlaces(db)
        try endSnoozes(db)
        try bumpJournalRevision(db)
    }

    // MARK: Snoozes

    private static func snoozes(_ db: Database) throws -> [String: Int64] {
        DoseSnoozes.decode(try Row.fetchOne(db, sql: "SELECT payload_json FROM \(S.tableTwinState) WHERE state_key = ? LIMIT 1",
                                            arguments: [DoseSnoozes.stateKey]).flatMap { SqlCell.text($0, 0) })
    }

    private static func keepSnoozes(_ db: Database, _ ends: [String: Int64]) throws {
        guard !ends.isEmpty else {
            try db.execute(sql: "DELETE FROM \(S.tableTwinState) WHERE state_key = ?", arguments: [DoseSnoozes.stateKey])
            return
        }
        try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableTwinState) (state_key, schema_version, payload_json, updated_epoch_sec) " +
                       "VALUES (?, ?, ?, 0)", arguments: [DoseSnoozes.stateKey, DoseSnoozes.schemaVersion, try DoseSnoozes.encode(ends)])
    }

    /// Ends the snooze of each dose that is taken or skipped now (`DoseSnoozes`), inside the write that did it. An Undo that follows
    /// finds none. What cannot be read here never stops the dose from being stored, and the snooze then ends at its time.
    private func endSnoozes(_ db: Database) throws {
        guard let all = try? Self.snoozes(db), !all.isEmpty else { return }
        let open = all.filter { slotKey, end in
            // The last second it lasts is still in the day of the tap.
            switch try? standing(db, ofSlot: slotKey, takenAtSec: end - 1, zone: zone) {
            case .filled?, .skipped?: return false
            case .open?, .noSlot?, nil: return true
            }
        }
        if open.count != all.count { try Self.keepSnoozes(db, open) }
    }

    public func putOff(_ ends: [String: Int64], nowSec: Int64) throws -> [String: Int64] {
        let admission = IntakeCommit.widgetAdmission
        let kept = try writer.write { db -> [String: Int64] in
            try admission?.check(Self.journalRevision(db))
            // Those that are over go when another comes. One that is far ahead stays: this request may have waited, and that one is of a
            // tap that came after it. Of two for one dose the later tap counts, unless the first is from a wrong clock and holds nothing.
            let stored = try Self.snoozes(db).filter { $0.value > nowSec }, holding = DoseSnoozes.holding(stored, nowSec: nowSec)
            try Self.keepSnoozes(db, stored.merging(ends) { $1 }.merging(holding) { max($0, $1) })
            try endSnoozes(db)
            try bumpJournalRevision(db)
            return try Self.snoozes(db)
        }
        noteCommitted()
        return kept
    }

    /// Takes what was deleted out of a copy of the journal that is about to be a backup, and packs what is left into a new file.
    /// A row that is only deleted stays readable in the free pages, so the first file does not become the backup. A snooze is no
    /// record, and does not go in either. A copy of an older version, which a restore in progress can ask for, holds no copies and is
    /// left as it is.
    private static func leaveOutWhatWasDeleted(_ file: URL) throws {
        let fm = FileManager.default
        let packed = file.deletingLastPathComponent().appendingPathComponent(file.lastPathComponent + ".packed")
        defer { try? fm.removeItem(at: packed) }
        do {
            var config = Configuration()
            config.foreignKeysEnabled = true
            let copy = try DatabaseQueue(path: file.path, configuration: config)
            defer { try? copy.close() }
            guard try copy.read({ db in try Int.fetchOne(db, sql: "PRAGMA user_version") }) == BiohackSchema.version else { return }
            try copy.write { db in
                try UndoLog.leaveOutDeleted(db)
                try keepSnoozes(db, [:])
            }
            try copy.writeWithoutTransaction { db in try db.execute(sql: "VACUUM INTO ?", arguments: [packed.path]) }
        }
        try fm.removeItem(at: file)
        try fm.moveItem(at: packed, to: file)
    }

    // MARK: Undo

    /// The operation of one tap: every public function that writes what the user entered makes one, and gives it to each
    /// function that writes a row. Those take it as a parameter with no default, so none can be written past it by accident.
    /// What can no longer be undone goes first.
    private func tap(_ db: Database, id: String? = nil, _ thing: UndoOperation.Thing, _ act: UndoOperation.Act, name: String,
                     counts: [String: Int] = [:], nowSec: Int64? = nil) throws -> UndoOperation {
        let nowMs = (nowSec ?? clock()) * 1_000
        try UndoLog.prune(db, nowMs: nowMs, everyDose: true)
        return UndoOperation(id: id ?? UUID().uuidString.lowercased(), thing, act, name: name, counts: counts, nowMs: nowMs)
    }

    private func isStored(_ db: Database, _ table: UndoTable, _ id: String) throws -> Bool { try UndoLog.record(db, table, id) != nil }

    /// Use this journal's clock even when a different store supplies the strap history.
    public func undoable() throws -> [UndoableOperation] {
        try undoable(nowMs: clock() * 1_000)
    }

    public func undoable(nowMs: Int64) throws -> [UndoableOperation] {
        try writer.read { db in
            // Newest first. Of two in the same millisecond, the order they are in stays.
            (try UndoLog.list(db, nowMs: nowMs) + takes(db, nowMs: nowMs)).kotlinSortedBy { $0.madeAtMs > $1.madeAtMs }
        }
    }

    public func undo(operationId: String, nowMs: Int64) throws -> UndoAnswer {
        let admission = IntakeCommit.widgetAdmission
        let answer = try writer.write { db -> UndoAnswer in
            try admission?.check(Self.journalRevision(db))
            var answer = try UndoLog.undo(db, operationId, nowMs: nowMs) { try holder(db, of: $0, editedId: $0.id) }
            if answer == .notFound, let taken = try receipt(db, ofOperation: operationId) {
                answer = try undoTake(db, taken, nowMs: nowMs)
            }
            if answer == .done {
                _ = try readableSchedules(db)
                try finishDoseWrite(db)
            }
            return answer
        }
        if answer == .done { noteCommitted() }
        return answer
    }

    public func takeBack(doses ids: [String], nowMs: Int64) throws -> UndoAnswer {
        let answer = try writer.write { db -> UndoAnswer in
            guard let saved = try save(db, of: ids) else { return .notFound }
            let answer = try undoTake(db, saved, nowMs: nowMs)
            if answer == .done { try finishDoseWrite(db) }
            return answer
        }
        if answer == .done { noteCommitted() }
        return answer
    }

    /// The receipt of the save that stored these doses and was not undone. A dose that is there names it. One that was deleted since does
    /// not, and then it is the last receipt that names one of them.
    private func save(_ db: Database, of ids: [String]) throws -> StackConfirmReceipt? {
        for id in ids {
            guard let stack = try doseById(db, id)?.stackCaptureId, let found = try receipt(db, key: "stackReceipt:\(stack)"),
                  found.status != "UNDONE", found.insertedDoseIds.contains(id) else { continue }
            return found
        }
        return try receipts(db, ofDoses: ids).filter { $0.status != "UNDONE" }.max { $0.commitUtcMs < $1.commitUtcMs }
    }

    public func forgetUndo() throws {
        try writer.write { db in
            try db.execute(sql: "DELETE FROM \(S.tableUndo)")
            try db.execute(sql: "DELETE FROM \(S.tableRecovery) WHERE id LIKE 'stackReceipt:%' OR id LIKE 'confirmReq:%'")
            try UndoLog.stripGoneDoses(db)
            try UndoLog.eraseUnnamed(db)
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    /// The takes that can still be undone. A dose that was logged or taken keeps no copy in `pk_undo`: its receipt says what the
    /// tap stored, and its capture what it took from the vial. One whose doses are all gone since has nothing left to undo.
    private func takes(_ db: Database, nowMs: Int64) throws -> [UndoableOperation] {
        try receipts(db).filter { $0.status != "UNDONE" && $0.isUndoable(nowUtcMs: nowMs) }.compactMap { receipt in
            let doses = try receipt.insertedDoseIds.compactMap { try doseById(db, $0) }
            guard !doses.isEmpty else { return nil }
            let act: UndoOperation.Act = receipt.operationId.hasPrefix("confirm:") ? .taken : .logged
            let commitSec = PkLocalDate.floorDiv(receipt.commitUtcMs, 1_000)
            return UndoableOperation(id: receipt.operationId, kind: "\(UndoOperation.Thing.dose.rawValue).\(act.rawValue)",
                                     name: UndoOperation.loggedName(of: doses, act: act, commitSec: commitSec, zone: zone),
                                     counts: ["doses": doses.count],
                                     madeAtMs: receipt.commitUtcMs, endsAtMs: receipt.undoDeadlineUtcMs)
        }
    }

    private static let receiptsQuery = "SELECT id, payload FROM \(S.tableRecovery) WHERE id LIKE 'stackReceipt:%' ORDER BY id"

    /// Every receipt that can be read. Whoever looks for one of them asks by its key or its operation.
    private func receipts(_ db: Database) throws -> [StackConfirmReceipt] {
        try rows(db, Self.receiptsQuery) { try Self.receipt(SqlCell.text($0, 1), key: SqlCell.text($0, 0) ?? "") }
    }

    /// The receipt stored under `key`, or nil when there is none.
    private func receipt(_ db: Database, key: String) throws -> StackConfirmReceipt? {
        try Row.fetchOne(db, sql: "SELECT payload FROM \(S.tableRecovery) WHERE id = ? LIMIT 1", arguments: [key])
            .map { try Self.receipt(SqlCell.text($0, 0), key: key) }
    }

    /// A receipt that cannot be read is an error and never "no receipt": the same save sent again would then store its doses a
    /// second time, and an Undo would say that there is nothing to undo.
    private static func receipt(_ payload: String?, key: String) throws -> StackConfirmReceipt {
        do { return try JSONDecoder().decode(StackConfirmReceipt.self, from: Data((payload ?? "").utf8)) } catch {
            throw BiohackStoreError.illegalState("The receipt \(key) cannot be read: \(error)")
        }
    }

    private func receipt(_ db: Database, ofOperation id: String) throws -> StackConfirmReceipt? {
        if let found = try receipts(db).first(where: { $0.operationId == id && $0.status != "UNDONE" }) { return found }
        // It may be the one that cannot be read.
        for row in try Row.fetchAll(db, sql: Self.receiptsQuery) { _ = try Self.receipt(SqlCell.text(row, 1), key: SqlCell.text(row, 0) ?? "") }
        return nil
    }

    /// `takeBack`, in the words of every Undo.
    private func undoTake(_ db: Database, _ receipt: StackConfirmReceipt, nowMs: Int64) throws -> UndoAnswer {
        let outcome = try takeBack(db, receipt, operationId: "undo:\(receipt.stackCaptureId)", nowUtcMs: nowMs)
        switch outcome.status {
        case .undone: return .done
        case .expired: return .tooLate
        case .changedSince: return outcome.inTheWay ?? .notFound
        case .alreadyUndone, .ownershipMismatch, .staleGeneration, .corruptOrMissingReceipt: return .notFound
        }
    }

    /// What the user did since to one of the doses that a save stored.
    private func laterChange(_ db: Database, toDosesOf save: StackConfirmReceipt) throws -> UndoAnswer? {
        for id in save.insertedDoseIds { if let change = try laterChange(db, toDose: id) { return change } }
        return nil
    }

    /// What the user did to a dose since it was saved: changed it, deleted it or gave it a note. A dose that cannot be read stays whatever
    /// is undone, and an Undo is whole or not at all, so it is as much in the way.
    ///
    /// The clock is not asked, because it can be put right in between. A save writes no copy, so every copy of a dose that is there is of a
    /// later tap, but for one: a phone can use an id again. The last tap took the dose away then, and here it is, so that was before.
    /// A dose that was taken back by itself is where an Undo brings it, and in nobody's way.
    private func laterChange(_ db: Database, toDose id: String) throws -> UndoAnswer? {
        if try Self.isUnreadableDose(db, id) { return try UndoLog.answer(forDose: id, db) }
        if let change = try UndoLog.laterChange(db, .doses, id), case .changedSince(let kind, _, _) = change {
            let isOver = try isStored(db, .doses, id) ? UndoLog.wasTakenAway(db, .doses, id)
                : kind == "\(UndoOperation.Thing.dose.rawValue).\(UndoOperation.Act.takenBack.rawValue)"
            if !isOver { return change }
        }
        for note in try notes(db, doseId: id) {
            if let change = try UndoLog.laterChange(db, .notes, note.id) { return change }
        }
        return nil
    }

    // MARK: Row helpers

    private static let doseColumns = "id, takenAt, payload, dose_amount, dose_unit, route, formulation, fed_state, schedule_id, " +
        "dose_unknown, note, override_half_life_hours, source_kind, external_ref_id, user_modified, " +
        "compound_id, injection_site, program_id, lot_id, preset_id, stack_capture_id, schedule_step_index, trial_id"

    private func doseArguments(_ e: DoseEvent, payload: String? = nil) throws -> StatementArguments {
        [e.id, e.takenAtEpochSec, try payload ?? BiohackJsonCodec.encodeDose(e), e.doseAmount, e.doseUnit.rawValue, e.route.rawValue,
         e.formulation.rawValue, e.fedState.rawValue, e.scheduleId, e.doseUnknown ? 1 : 0, e.note, e.overrideHalfLifeHours,
         e.sourceKind.rawValue, e.externalRefId, e.userModified ? 1 : 0,
         e.compoundId, e.injectionSite?.rawValue, e.programId, e.lotId, e.presetId, e.stackCaptureId, e.scheduleStepIndex, e.trialId]
    }

    /// True if a row changed.
    @discardableResult
    private func insertDose(_ db: Database, _ e: DoseEvent, payload: String? = nil, _ operation: UndoOperation?) throws -> Bool {
        try UndoLog.change(db, .doses, e.id, operation) {
            try db.execute(sql: "INSERT INTO \(S.tableDoses) (\(Self.doseColumns)) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                           arguments: try doseArguments(e, payload: payload))
            return db.changesCount > 0
        }
    }

    private func updateDoseRow(_ db: Database, _ e: DoseEvent, payload: String? = nil, _ operation: UndoOperation?) throws -> Int {
        if try Self.isUnreadableDose(db, e.id) { throw DoseStackCommitError(index: 0, e, .unreadable) }
        return try UndoLog.change(db, .doses, e.id, operation) {
            var args = try doseArguments(e, payload: payload)
            args += [e.id]
            try db.execute(sql: """
                UPDATE \(S.tableDoses) SET id = ?, takenAt = ?, payload = ?, dose_amount = ?, dose_unit = ?, route = ?, formulation = ?, \
                fed_state = ?, schedule_id = ?, dose_unknown = ?, note = ?, override_half_life_hours = ?, source_kind = ?, \
                external_ref_id = ?, user_modified = ?, compound_id = ?, injection_site = ?, program_id = ?, lot_id = ?, \
                preset_id = ?, stack_capture_id = ?, schedule_step_index = ?, trial_id = ? WHERE id = ?
                """, arguments: args)
            return db.changesCount
        }
    }

    // MARK: A row that cannot be read
    //
    // It does not take the others with it. It is in no list, it stays in the file as it is, no save writes over it, nothing that is deleted
    // takes it along, and `leftOutRows` counts it. A dose has a stronger rule: it keeps its place in every list (`dose(_:in:)`).

    /// The one read of a list. An error of the file is not one of a row, and goes on.
    private func rows<T>(_ db: Database, _ sql: String, _ arguments: StatementArguments = [], _ read: (Row) throws -> T?) throws -> [T] {
        try Row.fetchAll(db, sql: sql, arguments: arguments).compactMap { row in
            do { return try read(row) } catch let error as DatabaseError { throw error } catch { return nil }
        }
    }

    private func payloads<T>(_ db: Database, _ table: String, orderBy: String, _ decode: (String) throws -> T) throws -> [T] {
        try rows(db, "SELECT payload FROM \(table) ORDER BY \(orderBy)") { try decode(SqlCell.text($0, 0) ?? "") }
    }

    /// Whether the row with this id can be read, also when there is none.
    private func isReadable(_ db: Database, _ table: UndoTable, _ id: String) throws -> Bool {
        func row(_ columns: String) throws -> Row? {
            try Row.fetchOne(db, sql: "SELECT \(columns) FROM \(table.rawValue) WHERE \(table.match)", arguments: [id])
        }
        func decoded<T>(_ decode: (String) throws -> T) throws { _ = try row("payload").map { try decode(SqlCell.text($0, 0) ?? "") } }
        do {
            switch table {
            case .compounds: try decoded(BiohackJsonCodec.decodeCustomCompound)
            case .programs: try decoded(BiohackJsonCodec.decodeProgram)
            case .trials: try decoded(BiohackJsonCodec.decodeTrial)
            case .evidence: try decoded(BiohackJsonCodec.decodeEvidence)
            case .panels: try decoded(BiohackJsonCodec.decodePanel)
            case .behaviours: try decoded(BiohackJsonCodec.decodeCustomBehaviour)
            case .days: try decoded(BiohackJsonCodec.decodeMetabolic)
            case .schedules: _ = try Self.storedSchedules(db).first { $0.id == id }?.schedule.get()
            case .halfLives: _ = try row(Self.overrideColumns).map(readOverride)
            case .lots: _ = try row(Self.lotColumns).map(readInventoryLot)
            case .counters: _ = try row(Self.inventoryColumns).map(readInventory)
            case .presets: if let there = try row(Self.presetColumns) { return try readPreset(there) != nil }
            case .recipes: _ = try row(Self.recipeColumns).map(readRecipe)
            case .notes: _ = try row(Self.noteColumns).map(readNote)
            case .doses, .captures, .marks: break // a dose has its own rule, and the user sees neither of the others
            }
            return true
        } catch let error as DatabaseError { throw error } catch { return false }
    }

    /// `UndoLog.change` for what a person saves. A row that is there and cannot be read holds what they saved before, and a save under
    /// its id would take its place: it is refused. A vault has no `operation`, and writes only what is not there (`addVault`).
    private func change<T>(_ db: Database, _ table: UndoTable, _ id: String, _ operation: UndoOperation?, _ write: () throws -> T) throws -> T {
        if operation != nil { try pkRequire(isReadable(db, table, id), Self.cannotReadWhatIsThere, forTheUser: true) }
        return try UndoLog.change(db, table, id, operation, write)
    }

    /// `UndoLog.delete`, also for what goes with something else. A row that cannot be read stays: nobody has seen what goes with it.
    @discardableResult
    private func delete(_ db: Database, _ table: UndoTable, _ id: String, _ operation: UndoOperation?) throws -> Bool {
        try isReadable(db, table, id) && UndoLog.delete(db, table, id, operation)
    }

    /// What a tap on Delete is about. Nil when there is none, and for one that cannot be read, which no page shows.
    private func toDelete(_ db: Database, _ table: UndoTable, _ id: String) throws -> UndoLog.Record? {
        try isReadable(db, table, id) ? UndoLog.record(db, table, id) : nil
    }

    private static let cannotReadWhatIsThere = "Goose cannot read what is saved here already, so it stays as it is. Nothing was changed."

    /// How many entries of the journal are in no list, because they cannot be read.
    public func leftOutRows() throws -> Int { try writer.read { db in try leftOutRows(db) } }

    private func leftOutRows(_ db: Database) throws -> Int {
        // Doses, captures and marks: see `isReadable`.
        let ids: [(UndoTable, String)] = [
            (.compounds, "id"), (.halfLives, "compound_id"), (.lots, "id"), (.counters, "compound_id"), (.presets, "id"), (.recipes, "id"),
            (.programs, "id"), (.notes, "id"), (.trials, "id"), (.evidence, "id"), (.panels, "id"), (.behaviours, "id"), (.days, "id"),
        ]
        let unread = try ids.reduce(0) { count, table in
            try count + String.fetchAll(db, sql: "SELECT \(table.1) FROM \(table.0.rawValue)").filter { try !isReadable(db, table.0, $0) }.count
        }
        let schedules = try Self.storedSchedules(db).filter { (try? $0.schedule.get()) == nil }.count
        func all(_ table: String) throws -> Int { try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM \(table)") ?? 0 }
        return try unread + schedules + all(S.tableStack) - stack(db).count + all(S.tableSailing) - sailing(db).count
    }

    /// For the rows no tap's Undo puts back: the app's own list of supplements, and `pk_intake_recovery`, which holds receipts
    /// and actions under way.
    private func upsertPayload(_ db: Database, _ table: String, _ id: String, _ payload: String) throws {
        try db.execute(sql: "INSERT OR REPLACE INTO \(table) (id, payload) VALUES (?, ?)", arguments: [id, payload])
    }

    /// The one read of stored doses. `sql` begins with `SELECT payload FROM dose_logs`; the number of each row is read with it, to
    /// find the rest of one whose payload cannot be read.
    private func doses(_ db: Database, _ sql: String, _ arguments: StatementArguments = []) throws -> [DoseEvent] {
        try Row.fetchAll(db, sql: "SELECT payload, rowid" + sql.dropFirst("SELECT payload".count), arguments: arguments)
            .map { try dose($0, in: db) }
    }

    /// A row of doses is a dose, or it is there and cannot be read (`DoseEvent.unreadable`), and then its own columns say what they
    /// still do. It is never left out: whoever lists doses has to say that it is there, and whoever asks whether a dose is stored has
    /// to hear yes, or a second one would be written beside it.
    private func dose(_ row: Row, in db: Database) throws -> DoseEvent {
        if let read = Self.readDose(SqlCell.text(row, 0)) { return read }
        let columns = "id, takenAt, compound_id, dose_amount, dose_unit, external_ref_id, source_kind, schedule_id, route, injection_site, stack_capture_id"
        guard let rest = try Row.fetchOne(db, sql: "SELECT \(columns) FROM \(S.tableDoses) WHERE rowid = ?", arguments: [SqlCell.int64(row, 1)]) else {
            throw BiohackStoreError.illegalState("A dose row went while it was read.")
        }
        let id = SqlCell.text(rest, 0) ?? "", compoundId = SqlCell.text(rest, 2) ?? "", unit = SqlCell.text(rest, 4)
        if unreadableDoses.insert(id).inserted {
            CoreAnalysis.PassLog.append("biohack: dose \(id) cannot be read. It is kept as it is, and counted as left out")
        }
        let rawRoute = SqlCell.text(rest, 8)
        let corruptRouteOrigin: DoseRouteOrigin = {
            let parsed = BiohackJsonCodec.parseRouteOrigin(rawRoute)
            // SQLite's `DEFAULT 'ORAL'` column cannot distinguish a recorded oral route from an omitted payload route.
            if case .recorded(.oral) = parsed { return .omitted }
            return parsed
        }()
        var dose = try DoseEvent(
            id, compoundId, try compoundName(db, compoundId), 0, SqlCell.int64(rest, 1), 0,
            doseUnit: unit.flatMap(DoseUnit.init(rawValue:)), route: corruptRouteOrigin.recordedRouteOrOral,
            scheduleId: SqlCell.text(rest, 7), doseUnknown: true,
            sourceKind: DoseSourceKind.fromCodeOrDefault(SqlCell.text(rest, 6) ?? "", default: .manual),
            externalRefId: SqlCell.text(rest, 5), userModified: true,
            injectionSite: SqlCell.text(rest, 9).flatMap(InjectionSite.fromCode), stackCaptureId: SqlCell.text(rest, 10),
            routeOrigin: corruptRouteOrigin)
        dose.unreadable = UnreadableDose(amount: SqlCell.isNull(rest, 3) ? nil : SqlCell.double(rest, 3), unit: unit)
        return dose
    }

    /// The dose in the payload of a row, or nil when it cannot be read. Whether it can is decided here, for every read of the store.
    static func readDose(_ payload: String?) -> DoseEvent? { try? BiohackJsonCodec.decodeDose(payload ?? "") }

    /// Whether a dose that cannot be read has the id or the slot or meal of `dose`. Nothing is written over it or beside it.
    private func isHeldByUnreadable(_ db: Database, _ dose: DoseEvent) throws -> Bool {
        if try Self.isUnreadableDose(db, dose.id) { return true }
        return try dose.externalRefId.flatMap { try doseByExternalRef(db, $0) }?.unreadable != nil
    }

    /// Whether the row of this dose is there and cannot be read. Nothing changes or deletes such a row but "Delete everything".
    static func isUnreadableDose(_ db: Database, _ id: String) throws -> Bool {
        guard let row = try Row.fetchOne(db, sql: "SELECT payload FROM \(S.tableDoses) WHERE id = ? LIMIT 1", arguments: [id]) else { return false }
        return readDose(SqlCell.text(row, 0)) == nil
    }

    private func doseById(_ db: Database, _ id: String) throws -> DoseEvent? {
        try doses(db, "SELECT payload FROM \(S.tableDoses) WHERE id = ? LIMIT 1", [id]).first
    }

    private func doseByExternalRef(_ db: Database, _ ref: String) throws -> DoseEvent? {
        if ref.isKotlinBlank { return nil }
        return try doses(db, "SELECT payload FROM \(S.tableDoses) WHERE external_ref_id = ? LIMIT 1", [ref]).first
    }

    private func rawPayload(_ db: Database, _ id: String) throws -> String? {
        try Row.fetchOne(db, sql: "SELECT payload FROM \(S.tableDoses) WHERE id = ?", arguments: [id]).flatMap { SqlCell.text($0, 0) }
    }

    private func isSuppressed(_ db: Database, _ ref: String) throws -> Bool {
        try Row.fetchOne(db, sql: "SELECT 1 FROM \(S.tableFoodSuppressions) WHERE external_ref_id = ? LIMIT 1", arguments: [ref]) != nil
    }

    private func suppress(_ db: Database, _ ref: String, _ reason: String, _ at: Int64, _ operation: UndoOperation?) throws {
        let s = try PkFoodSuppression(externalRefId: ref, reason: reason, suppressedAtEpochSec: at)
        try UndoLog.change(db, .marks, s.externalRefId, operation) {
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableFoodSuppressions) (external_ref_id, reason, suppressed_at) VALUES (?, ?, ?)",
                           arguments: [s.externalRefId, s.reason, s.suppressedAtEpochSec])
        }
    }

    private func foodSuppressions(_ db: Database) throws -> [PkFoodSuppression] {
        try rows(db, "SELECT external_ref_id, reason, suppressed_at FROM \(S.tableFoodSuppressions) ORDER BY external_ref_id ASC") {
            try PkFoodSuppression(externalRefId: SqlCell.text($0, 0) ?? "", reason: SqlCell.text($0, 1) ?? "",
                                  suppressedAtEpochSec: SqlCell.int64($0, 2))
        }
    }

    private func readNote(_ row: Row) throws -> DoseSessionNote {
        let mood = SqlCell.isNull(row, 3) ? nil : DoseNoteMood.fromCodeOrNull(SqlCell.text(row, 3))
        let intensity = SqlCell.isNull(row, 4) ? nil : SqlCell.int(row, 4).nilUnless { (1...5).contains($0) }
        let tags = (try? OrgJson.parseArray(SqlCell.text(row, 5) ?? "[]")).map(BiohackJsonCodec.tags) ?? []
        return try DoseSessionNote(id: SqlCell.text(row, 0) ?? "", doseId: SqlCell.text(row, 1) ?? "",
                                   recordedAtEpochSec: SqlCell.int64(row, 2), mood: mood, intensity: intensity, tags: tags,
                                   text: SqlCell.text(row, 6) ?? "")
    }

    private static let noteColumns = "id, dose_id, recorded_at, mood, intensity, tags_json, text"

    private func notes(_ db: Database, doseId: String?) throws -> [DoseSessionNote] {
        let filter = doseId == nil ? "" : " WHERE dose_id = ?"
        return try rows(db, "SELECT \(Self.noteColumns) FROM \(S.tableDoseNotes)\(filter) ORDER BY recorded_at ASC, id ASC",
                        doseId.map { [$0] } ?? [], readNote)
    }

    private func writeNote(_ db: Database, _ n: DoseSessionNote, _ operation: UndoOperation?) throws {
        try change(db, .notes, n.id, operation) {
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableDoseNotes) (\(Self.noteColumns)) VALUES (?, ?, ?, ?, ?, ?, ?)",
                           arguments: [n.id, n.doseId, n.recordedAtEpochSec, n.mood?.rawValue, n.intensity,
                                       try OrgJson.serialize(.array(OrgJson.strings(n.tags))), n.text])
        }
    }

    private static let presetColumns = "id, compound_id, label, mode, unit_strength_mg, vial_mg, diluent_ml, " +
        "default_count_or_dose, unit, created_at, route, formulation, reconstituted_at_epoch_sec, expires_at_epoch_sec, " +
        "concentration_mg_per_ml, active_vial_id"

    private func presets(_ db: Database, _ compoundId: String?) throws -> [PkPreset] {
        let key = compoundId.flatMap { $0.isKotlinBlank ? nil : BiohackStoreValidation.normalizeCompoundKey($0) }
        let sql = key != nil
            ? "SELECT \(Self.presetColumns) FROM \(S.tablePresets) WHERE LOWER(compound_id) = ? ORDER BY created_at ASC, id ASC"
            : "SELECT \(Self.presetColumns) FROM \(S.tablePresets) ORDER BY compound_id ASC, created_at ASC, id ASC"
        return try rows(db, sql, key.map { [$0] } ?? [], readPreset)
    }

    /// Nil for one with no unit (`hasUnit`).
    private func readPreset(_ r: Row) throws -> PkPreset? {
        guard hasUnit(preset: SqlCell.text(r, 0) ?? "", SqlCell.text(r, 8)) else { return nil }
        let routeRaw = SqlCell.isNull(r, 10) ? nil : SqlCell.text(r, 10)
        let formRaw = SqlCell.isNull(r, 11) ? nil : SqlCell.text(r, 11)
        return try PkPreset(
            id: SqlCell.text(r, 0) ?? "", compoundId: SqlCell.text(r, 1) ?? "", label: SqlCell.text(r, 2) ?? "",
            mode: PkPresetMode.fromCodeOrDefault(SqlCell.text(r, 3)),
            unitStrengthMg: SqlCell.isNull(r, 4) ? nil : SqlCell.double(r, 4),
            vialMg: SqlCell.isNull(r, 5) ? nil : SqlCell.double(r, 5),
            diluentMl: SqlCell.isNull(r, 6) ? nil : SqlCell.double(r, 6),
            defaultCountOrDose: SqlCell.double(r, 7),
            unit: try BiohackJsonCodec.parseStoredDoseUnit(SqlCell.text(r, 8)),
            createdAtEpochSec: SqlCell.int64(r, 9),
            route: routeRaw.map { Route.fromCodeOrDefault($0) },
            formulation: formRaw.map { BiohackJsonCodec.parseEnumOrDefault($0, Formulation.immediateRelease) },
            reconstitutedAtEpochSec: SqlCell.isNull(r, 12) ? nil : SqlCell.int64(r, 12),
            expiresAtEpochSec: SqlCell.isNull(r, 13) ? nil : SqlCell.int64(r, 13),
            concentrationMgPerMl: SqlCell.isNull(r, 14) ? nil : SqlCell.double(r, 14),
            activeVialId: SqlCell.isNull(r, 15) ? nil : SqlCell.text(r, 15))
    }

    /// A preset with no unit is no preset: read as mg it could be a dose a thousand times too large. Said once for each, so a
    /// list that is read often does not fill the log.
    private func hasUnit(preset id: String, _ unit: String?) -> Bool {
        if let unit, !unit.isKotlinBlank { return true }
        if presetsWithoutUnit.insert(id).inserted {
            CoreAnalysis.PassLog.append("biohack: preset \(id) has no unit, so it is left out of the presets")
        }
        return false
    }

    private static let lotColumns = "id, compound_id, preset_id, label, mode, initial_amount, remaining_amount, " +
        "low_threshold, unit_label, vial_mg, diluent_ml, reconstituted_at_sec, expires_at_sec, is_active_draw, updated_at, " +
        "closed_at_sec, last_day_iso, deleted_at_sec"

    private func readInventoryLot(_ r: Row) throws -> InventoryLot {
        try InventoryLot(
            id: SqlCell.text(r, 0) ?? "",
            compoundId: SqlCell.text(r, 1) ?? "",
            presetId: SqlCell.isNull(r, 2) ? nil : SqlCell.text(r, 2),
            label: SqlCell.text(r, 3) ?? "",
            mode: PkPresetMode.fromCodeOrDefault(SqlCell.text(r, 4)),
            initialAmount: SqlCell.double(r, 5),
            remainingAmount: SqlCell.double(r, 6),
            lowThreshold: SqlCell.double(r, 7),
            unitLabel: SqlCell.text(r, 8) ?? "",
            vialMg: SqlCell.isNull(r, 9) ? nil : SqlCell.double(r, 9),
            diluentMl: SqlCell.isNull(r, 10) ? nil : SqlCell.double(r, 10),
            reconstitutedAtEpochSec: SqlCell.isNull(r, 11) ? nil : SqlCell.int64(r, 11),
            expiresAtEpochSec: SqlCell.isNull(r, 12) ? nil : SqlCell.int64(r, 12),
            isActiveDraw: SqlCell.int(r, 13) != 0,
            updatedAtEpochSec: SqlCell.int64(r, 14),
            closedAtEpochSec: SqlCell.isNull(r, 15) ? nil : SqlCell.int64(r, 15),
            lastDayIso: SqlCell.text(r, 16).flatMap { PkLocalDate(iso: $0) == nil ? nil : $0 },
            deletedAtEpochSec: SqlCell.isNull(r, 17) ? nil : SqlCell.int64(r, 17))
    }

    private func inventoryLotById(_ db: Database, _ id: String) throws -> InventoryLot? {
        try Row.fetchOne(db, sql: "SELECT \(Self.lotColumns) FROM \(S.tableInventoryLots) WHERE id = ? LIMIT 1", arguments: [id])
            .map(readInventoryLot)
    }

    private func undeletedLot(_ db: Database, _ id: String) throws -> InventoryLot? {
        try inventoryLotById(db, id).flatMap { $0.deletedAtEpochSec == nil ? $0 : nil }
    }

    /// A compound's vials that are not deleted, by a further condition.
    private func lots(_ db: Database, compoundKey: String, where condition: String) throws -> [InventoryLot] {
        try rows(db, "SELECT \(Self.lotColumns) FROM \(S.tableInventoryLots) WHERE LOWER(compound_id) = ? " +
                 "AND deleted_at_sec IS NULL AND \(condition) ORDER BY id", [compoundKey], readInventoryLot)
    }

    /// A vial given with the moment it expires and no last day gets the day of that moment, so none is stored without the date
    /// that decides whether it has expired.
    private func upsertInventoryLotRow(_ db: Database, _ lot: InventoryLot, _ operation: UndoOperation?) throws {
        let key = BiohackStoreValidation.normalizeCompoundKey(lot.compoundId)
        let lot = lot.withLastDay(zone: zone)
        try change(db, .lots, lot.id, operation) {
            try db.execute(sql: """
                INSERT OR REPLACE INTO \(S.tableInventoryLots) (\(Self.lotColumns))
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, arguments: [lot.id, key, lot.presetId, lot.label, lot.mode.rawValue, lot.initialAmount,
                                 lot.remainingAmount.coerceAtLeast(0.0), lot.lowThreshold.coerceAtLeast(0.0),
                                 lot.unitLabel, lot.vialMg, lot.diluentMl, lot.reconstitutedAtEpochSec,
                                 lot.expiresAtEpochSec, lot.isActiveDraw ? 1 : 0, lot.updatedAtEpochSec,
                                 lot.closedAtEpochSec, lot.lastDayIso, lot.deletedAtEpochSec])
        }
    }

    /// The vial with the name it is saved under (`VialNames`), which is on record from here on, also if the save is undone. A
    /// new vial whose name another one has or had gets a number unless `refuseTakenName` is true (`saveVial`), where any
    /// user-typed colliding name is refused for both new and edited vials.
    private func withClaimedName(_ db: Database, _ lot: InventoryLot, saved: InventoryLot?,
                                 refuseTakenName: Bool = false) throws -> InventoryLot {
        let stored = try VialNames.read(db)
        let mustBeUnique = refuseTakenName || (saved != nil && saved?.label != lot.label)
        if mustBeUnique {
            let key = VialDraftEngine.nameKey(lot.label)
            if let liveConflict = try Row.fetchAll(db, sql: "SELECT id, label FROM \(S.tableInventoryLots) WHERE id != ? AND deleted_at_sec IS NULL",
                                                   arguments: [lot.id])
                .first(where: { VialDraftEngine.nameKey(SqlCell.text($0, 1) ?? "") == key }) {
                throw PkInvalidArgument(GooseFormatter.nameTaken(SqlCell.text(liveConflict, 1) ?? lot.label), forTheUser: true)
            }
            if let owner = stored.owner(of: lot.label), owner != lot.id {
                let taken = try inventoryLotById(db, owner)?.label ?? stored.names.first { $0.value == owner }?.key ?? lot.label
                throw PkInvalidArgument(GooseFormatter.nameTaken(taken), forTheUser: true)
            }
        }
        var names = stored
        let name = names.claim(lot.label, for: lot.id, compoundNames: VialNames.compoundNames(lot.compoundId, customCompounds: try customCompounds(db)))
        if names != stored { try names.write(db) }
        return lot.named(name)
    }

    /// Marks a vial deleted. An older build kept a count of the vials from the moment it mixed the last one. That count goes with
    /// the vial, or it would be read as one a person made once the compound has no vial.
    private func removeVial(_ db: Database, _ lot: InventoryLot, _ operation: UndoOperation?) throws {
        if let mixed = lot.reconstitutedAtEpochSec, let count = try storedCount(db, lot.compoundId), count.updatedAtEpochSec == mixed,
           count.unitLabel == lot.unitLabel {
            try delete(db, .counters, BiohackStoreValidation.normalizeCompoundKey(lot.compoundId), operation)
        }
        try upsertInventoryLotRow(db, lot.deleted(atEpochSec: clock()), operation)
    }

    private func customCompounds(_ db: Database) throws -> [PkCompoundSpec] {
        try payloads(db, S.tableCustomCompounds, orderBy: "id ASC", BiohackJsonCodec.decodeCustomCompound)
    }

    public func compoundName(_ id: String) throws -> String { try writer.read { db in try compoundName(db, id) } }

    private func compoundName(_ db: Database, _ compoundId: String) throws -> String {
        if let known = BiohackStoreValidation.resolveCompoundSpec(compoundId, try customCompounds(db)) { return known.name }
        // Android's own library has compounds that the core does not know. Their doses were saved with their names.
        // Straight from the rows and not through `doses`, which asks here for the name of one that cannot be read.
        return try Row.fetchAll(db, sql: "SELECT payload FROM \(S.tableDoses) WHERE LOWER(compound_id) = ? ORDER BY takenAt DESC, id DESC LIMIT 20",
                                arguments: [BiohackStoreValidation.normalizeCompoundKey(compoundId)])
            .lazy.compactMap { Self.readDose(SqlCell.text($0, 0)) }
            .compactMap { CompoundName.given($0.compoundName, id: $0.compoundId) }.first ?? CompoundName.unknown
    }

    private func loggedDoses(_ db: Database, where condition: String, _ arguments: StatementArguments) throws -> Int {
        try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM \(S.tableDoses) WHERE \(condition)", arguments: arguments) ?? 0
    }

    private static let inventoryColumns = "compound_id, unit_label, remaining_amount, low_threshold, updated_at"

    private func readInventory(_ r: Row) throws -> PkInventoryItem {
        try PkInventoryItem(compoundId: SqlCell.text(r, 0) ?? "", unitLabel: SqlCell.text(r, 1) ?? "", remainingAmount: SqlCell.double(r, 2),
                            lowThreshold: SqlCell.double(r, 3), updatedAtEpochSec: SqlCell.int64(r, 4))
    }

    /// The count on record for a compound, also one that says nothing beside its vials (`count`). One that cannot be read counts
    /// nothing, and its compound's doses are logged all the same.
    private func storedCount(_ db: Database, _ compoundId: String) throws -> PkInventoryItem? {
        try rows(db, "SELECT \(Self.inventoryColumns) FROM \(S.tableInventory) WHERE LOWER(compound_id) = ? LIMIT 1",
                 [BiohackStoreValidation.normalizeCompoundKey(compoundId)], readInventory).first
    }

    /// What a compound's open vials hold together, in the unit of the last one mixed. It is low by the alert of the vial that is
    /// low first. 0 when every vial is closed. Nil when it has none.
    private func inVials(_ db: Database, _ compoundId: String) throws -> PkInventoryItem? {
        let key = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        let vials = try lots(db, compoundKey: key, where: "1")
        let isOpen = vials.contains(where: \.isActiveDraw)
        let counted = vials.filter { $0.isActiveDraw == isOpen }
        func mixed(_ vial: InventoryLot) -> (Int64, String) { (vial.reconstitutedAtEpochSec ?? vial.updatedAtEpochSec, vial.id) }
        guard let last = counted.max(by: { mixed($0) < mixed($1) }) else { return nil }
        let open = isOpen ? counted.filter { $0.unitLabel == last.unitLabel } : []
        return try PkInventoryItem(compoundId: key, unitLabel: last.unitLabel, remainingAmount: open.reduce(0.0) { $0 + $1.remainingAmount },
                                   lowThreshold: open.map(\.lowThreshold).max() ?? 0.0,
                                   updatedAtEpochSec: counted.map(\.updatedAtEpochSec).max() ?? last.updatedAtEpochSec)
    }

    /// What is counted by hand of a compound. A compound with vials has such a count for what it has beside them, its capsules or
    /// pens. One in mg, mL or doses would be a second number for what the vials hold. Older builds kept one, and it is not read.
    private func count(_ db: Database, _ compoundId: String) throws -> PkInventoryItem? {
        guard let stored = try storedCount(db, compoundId) else { return nil }
        return try SupplyUnit(stored.unitLabel) == .pieces || inVials(db, compoundId) == nil ? stored : nil
    }

    /// What is left of a compound: its count, or what its vials hold.
    private func supply(_ db: Database, _ compoundId: String) throws -> PkInventoryItem? {
        try count(db, compoundId) ?? inVials(db, compoundId)
    }

    private func upsertInventoryRow(_ db: Database, _ item: PkInventoryItem, _ operation: UndoOperation?) throws {
        let key = BiohackStoreValidation.normalizeCompoundKey(item.compoundId)
        try change(db, .counters, key, operation) {
            try db.execute(sql: "DELETE FROM \(S.tableInventory) WHERE LOWER(compound_id) = ?", arguments: [key])
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableInventory) (\(Self.inventoryColumns)) VALUES (?, ?, ?, ?, ?)",
                           arguments: [key, item.unitLabel, item.remainingAmount.coerceAtLeast(0.0), item.lowThreshold.coerceAtLeast(0.0),
                                       item.updatedAtEpochSec])
        }
    }

    // `DoseCaptureLedger`

    private func capture(_ db: Database, _ id: String) throws -> DoseCaptureRecord? {
        try Row.fetchOne(db, sql: "SELECT payload FROM \(S.tableCaptures) WHERE id = ?", arguments: [id])
            .map { try DoseCaptureRecord.decode(SqlCell.text($0, 0) ?? "") }
    }

    private func captures(_ db: Database, compound: String?) throws -> [DoseCaptureRecord] {
        let sql = "SELECT payload FROM \(S.tableCaptures)" + (compound == nil ? " ORDER BY id" : " WHERE compound_id = ?")
        return try rows(db, sql, compound.map { [$0] } ?? []) { try DoseCaptureRecord.decode(SqlCell.text($0, 0) ?? "") }
    }

    private func putCapture(_ db: Database, _ record: DoseCaptureRecord, _ operation: UndoOperation?) throws {
        try UndoLog.change(db, .captures, record.original.id, operation) { try UndoLog.writeCapture(db, record) }
    }

    /// Proven read-only open (`SQLITE_OPEN_READONLY`) for `ORDINARY_READ`: never creates the file, never runs
    /// `BiohackSchema.migrate`, never writes `-wal` / `goose_twin_state` / UTC offsets, never falls back to memory.
    public init(readOnlyPath: String, zone: PkZone, clock: @escaping @Sendable () -> Int64) throws {
        guard !readOnlyPath.isEmpty, readOnlyPath != ":memory:",
              FileManager.default.fileExists(atPath: readOnlyPath) else {
            throw BiohackStoreError.illegalState("Read-only biohack store requires an existing SQLite file path.")
        }
        var config = Configuration()
        config.readonly = true
        config.foreignKeysEnabled = true
        config.busyMode = .timeout(5)
        config.observesSuspensionNotifications = false
        config.label = "goose_biohack_ro"
        do {
            writer = try DatabaseQueue(path: readOnlyPath, configuration: config)
            tempReadOnlyDir = nil
        } catch let error as DatabaseError
            where error.resultCode == .SQLITE_CANTOPEN && NoopBakArchive.isWalModeFile(readOnlyPath) {
            // A cleanly closed WAL database has no `-shm` sidecar; SQLITE_OPEN_READONLY refuses to create it.
            // Match `NoopBakArchive.withReadOnlyOpenable`: copy the file (+ `-wal` if present) to an isolated
            // temp dir, switch ONLY the copy to rollback mode, and open the copy read-only. The source file is
            // never opened read-write and never gains sidecars.
            let fm = FileManager.default
            let dir = fm.temporaryDirectory.appendingPathComponent("goose_ro_\(UUID().uuidString)")
            do {
                try fm.createDirectory(at: dir, withIntermediateDirectories: true)
                let copyPath = dir.appendingPathComponent("db.sqlite").path
                try fm.copyItem(atPath: readOnlyPath, toPath: copyPath)
                let walPath = readOnlyPath + "-wal"
                if fm.fileExists(atPath: walPath) {
                    try fm.copyItem(atPath: walPath, toPath: copyPath + "-wal")
                }
                let prep = try DatabaseQueue(path: copyPath)
                do {
                    try prep.writeWithoutTransaction { db in
                        _ = try String.fetchOne(db, sql: "PRAGMA journal_mode=DELETE")
                    }
                    try prep.close()
                } catch {
                    try? prep.close()
                    throw error
                }
                writer = try DatabaseQueue(path: copyPath, configuration: config)
                tempReadOnlyDir = dir
                Self.tempCopyLock.withLock { Self._tempReadOnlyCopyCount += 1 }
            } catch {
                try? fm.removeItem(at: dir)
                throw error
            }
        }
        let version = try writer.read { db in try Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0 }
        if version > BiohackSchema.version {
            if let tempReadOnlyDir { try? FileManager.default.removeItem(at: tempReadOnlyDir) }
            try? writer.close()
            throw BiohackStoreError.unsupportedSchemaVersion(found: version, supported: BiohackSchema.version)
        }
        if version < BiohackSchema.version {
            if let tempReadOnlyDir { try? FileManager.default.removeItem(at: tempReadOnlyDir) }
            try? writer.close()
            throw BiohackStoreError.schemaUpgradeRequired(found: version, supported: BiohackSchema.version)
        }
        foundSchemaVersion = version
        dbName = URL(fileURLWithPath: readOnlyPath).lastPathComponent
        unindexedDoseCount = 0
        programsWithoutFirstDay = 0
        vialsWithWorkedOutLastDay = 0
        self.opContext = OpContext(zone: zone, clock: clock)
    }

    /// Strictly read-only `EXISTS` probe on an existing file without triggering migrations or creating sidecars.
    package static func hasPendingRecoveryReadOnly(path: String) throws -> Bool {
        guard !path.isEmpty, path != ":memory:", FileManager.default.fileExists(atPath: path) else {
            return false
        }
        var config = Configuration()
        config.readonly = true
        config.busyMode = .timeout(2)
        func probe(_ target: String) throws -> Bool {
            let dbQueue = try DatabaseQueue(path: target, configuration: config)
            defer { try? dbQueue.close() }
            return try dbQueue.read { db in
                let hasTable = (try Bool.fetchOne(
                    db,
                    sql: "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
                    arguments: [BiohackSchema.tableRecovery]
                )) == true
                guard hasTable else { return false }
                let ids = try String.fetchAll(db, sql: "SELECT id FROM \(BiohackSchema.tableRecovery)")
                return ids.contains { !isReceiptRecoveryKey($0) }
            }
        }
        do {
            return try probe(path)
        } catch let error as DatabaseError
            where error.resultCode == .SQLITE_CANTOPEN && NoopBakArchive.isWalModeFile(path) {
            return try NoopBakArchive.withReadOnlyOpenable(path) { try probe($0) }
        }
    }

    /// The journal of an older Goose is refused before anything is written: its first write comes after its copy, and both are the
    /// open's (`init`). The checkpoint here would be a write.
    ///
    /// Migration-free verified checkpoint snapshot for `SCOPED_RESTORE_EXCLUSIVE`:
    /// never invokes `BiohackSchema.migrate`, checks `PRAGMA wal_checkpoint(TRUNCATE)` `(busy, log, checkpointed)`,
    /// copies with `VACUUM INTO`, verifies `PRAGMA integrity_check == "ok"`, hashes SHA-256, and replaces atomically.
    public static func backupSnapshot(fromPath: String, toPath: String) throws -> BackupSnapshotResult {
        let fm = FileManager.default
        guard !fromPath.isEmpty, fromPath != ":memory:", fm.fileExists(atPath: fromPath) else {
            return BackupSnapshotResult(created: false, destPath: toPath, sizeBytes: 0,
                                        walBusy: 0, walLogFrames: 0, walCheckpointedFrames: 0,
                                        integrityOk: false, sha256Hex: nil)
        }
        if try JournalFile.isOlder(fromPath) { throw BiohackStoreError.illegalState("The journal waits for its update; refusing backup snapshot.") }
        var srcConfig = Configuration()
        srcConfig.busyMode = .timeout(5)
        srcConfig.observesSuspensionNotifications = false
        srcConfig.label = "goose_biohack_snapshot"
        let srcQueue = try DatabaseQueue(path: fromPath, configuration: srcConfig)
        defer { try? srcQueue.close() }

        let destURL = URL(fileURLWithPath: toPath)
        let parentURL = destURL.deletingLastPathComponent()
        try fm.createDirectory(at: parentURL, withIntermediateDirectories: true)
        let tmpURL = parentURL.appendingPathComponent(".\(destURL.lastPathComponent).\(UUID().uuidString).tmp")
        defer { try? fm.removeItem(at: tmpURL) }

        var walBusy = 0
        var walLog = 0
        var walCheckpointed = 0
        try srcQueue.writeWithoutTransaction { db in
            if let row = try Row.fetchOne(db, sql: "PRAGMA wal_checkpoint(TRUNCATE)") {
                walBusy = SqlCell.int(row, 0)
                walLog = SqlCell.int(row, 1)
                walCheckpointed = SqlCell.int(row, 2)
            }
            if walBusy != 0 {
                throw BiohackStoreError.illegalState("WAL checkpoint busy (\(walBusy)); refusing backup snapshot.")
            }
            try db.execute(sql: "VACUUM INTO ?", arguments: [tmpURL.path])
        }

        try leaveOutWhatWasDeleted(tmpURL)
        let size = (try? fm.attributesOfItem(atPath: tmpURL.path)[.size] as? Int64) ?? 0
        guard size >= 16 else {
            return BackupSnapshotResult(created: false, destPath: toPath, sizeBytes: size,
                                        walBusy: walBusy, walLogFrames: walLog,
                                        walCheckpointedFrames: walCheckpointed,
                                        integrityOk: false, sha256Hex: nil)
        }

        var roConfig = Configuration()
        roConfig.readonly = true
        let checkDb = try DatabaseQueue(path: tmpURL.path, configuration: roConfig)
        let integrity = try checkDb.read { db in try String.fetchOne(db, sql: "PRAGMA integrity_check") }
        try checkDb.close()
        let ok = integrity?.lowercased() == "ok"
        guard ok else {
            return BackupSnapshotResult(created: false, destPath: toPath, sizeBytes: size,
                                        walBusy: walBusy, walLogFrames: walLog,
                                        walCheckpointedFrames: walCheckpointed,
                                        integrityOk: false, sha256Hex: nil)
        }

        let digest = try Sha256.hex(fileAtPath: tmpURL.path)
        if let fh = try? FileHandle(forReadingFrom: tmpURL) {
            try? fh.synchronize()
            try? fh.close()
        }
        if fm.fileExists(atPath: destURL.path) {
            _ = try fm.replaceItemAt(destURL, withItemAt: tmpURL)
        } else {
            try fm.moveItem(at: tmpURL, to: destURL)
        }
        return BackupSnapshotResult(created: true, destPath: toPath, sizeBytes: size,
                                    walBusy: walBusy, walLogFrames: walLog,
                                    walCheckpointedFrames: walCheckpointed,
                                    integrityOk: true, sha256Hex: digest)
    }

    /// A new dose as it is stored, or the refusal of one whose unit cannot measure its compound. The store works out what the
    /// phone cannot be asked for: the mass that mL from its vial held, and the unit of an amount that is not known yet.
    private func measured(_ db: Database, _ dose: DoseEvent, index: Int = 0) throws -> DoseEvent {
        try pkRequire(!dose.id.isKotlinBlank, Self.noRequestId)
        let customs = try customCompounds(db)
        try BiohackStoreValidation.checkUnit(dose, customCompounds: customs, index: index)
        return BiohackStoreValidation.withHeldMass(
            BiohackStoreValidation.withName(BiohackStoreValidation.withOwnUnit(dose, customCompounds: customs), customCompounds: customs),
            from: try dose.lotId.flatMap { try inventoryLotById(db, $0) })
    }

    /// Draws a dose from the vial it names, or from none, and keeps what it took. `operation` is nil for a dose under a receipt:
    /// the receipt and this capture are its copy (`takes`).
    private func captureDose(_ db: Database, _ event: DoseEvent, receiptExpiresAtEpochSec: Int64? = nil,
                             commitUtcMs: Int64? = nil, undoDeadlineUtcMs: Int64? = nil, index: Int = 0,
                             takenFromVial: Bool, _ operation: UndoOperation?) throws -> StockLotEffect {
        let compoundPresets = try presets(db, event.compoundId)
        // P1-6: a dose that names no vial NEVER debits one.
        let lot: InventoryLot? = event.sourceKind.isFoodDerived ? nil
            : try event.lotId.flatMap { try inventoryLotById(db, $0) }
        // Inside the write: a refusal here stores nothing, and undoes the doses saved with this one. A deleted vial is always
        // refused here, by its name, so nothing below draws from one.
        try VialRule.check(event, from: lot, presets: compoundPresets, index: index, takenFromVial: takenFromVial)
        // A dose from a vial takes from that vial alone. One from no vial takes from what is counted by hand, and from no vial.
        let before = event.sourceKind.isFoodDerived || event.lotId != nil ? nil : try count(db, event.compoundId)
        let record = try DoseCaptureRecord.atCapture(event, before, compoundPresets, lot: lot, stackCaptureId: event.stackCaptureId,
                                                     receiptExpiresAtEpochSec: receiptExpiresAtEpochSec,
                                                     commitUtcMs: commitUtcMs, undoDeadlineUtcMs: undoDeadlineUtcMs)
        try putCapture(db, record, operation)
        if let before, record.applied > 0.0 {
            try upsertInventoryRow(db, try before.with(remainingAmount: before.remainingAmount - record.applied), operation)
        }
        if let lot, record.lotApplied > 0.0 {
            try upsertInventoryLotRow(db, try lot.with(remainingAmount: lot.remainingAmount - record.lotApplied,
                                                       updatedAtEpochSec: clock()), operation)
        }
        let countedShort = lot.flatMap { VialRule.countedShort($0, draw: BiohackStoreValidation.computeLotDecrement(event, $0, compoundPresets)?.amount) }
        return StockLotEffect(doseId: event.id, compoundId: event.compoundId, lotId: lot?.id,
                              appliedStock: record.applied, appliedLot: record.lotApplied, lotCountedShort: countedShort)
    }

    private func invalidateStock(_ db: Database, _ id: String, _ operation: UndoOperation?) throws {
        for record in try captures(db, compound: BiohackStoreValidation.normalizeCompoundKey(id))
        where record.stockBefore != nil && !record.counterReplaced {
            var r = record
            r.counterReplaced = true
            try putCapture(db, r, operation)
        }
    }

    // MARK: Stack

    public func listStack() throws -> [StackCompound] { try writer.read(stack) }

    private func stack(_ db: Database) throws -> [StackCompound] {
        try payloads(db, S.tableStack, orderBy: "id ASC", BiohackJsonCodec.decodeStack)
    }

    public func upsertStackCompound(_ item: StackCompound) throws { try upsertStackCompounds([item]) }

    /// Saves the doses of a stack, or of several, all or none. A compound that comes twice in one stack is two doses with a row each, so all
    /// doses of a stack have to come in one call: they take the place of those that this stack had of the same compounds. The same
    /// compound in another stack keeps its own rows.
    public func upsertStackCompounds(_ items: [StackCompound]) throws {
        try writer.write { db in
            try saveStacks(db, items)
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    private func saveStacks(_ db: Database, _ items: [StackCompound]) throws {
        let stored = try stack(db)
        // Every row that is there, so that a dose never takes the place of one that cannot be read.
        var used = try Set(String.fetchAll(db, sql: "SELECT id FROM \(S.tableStack)")), left = items
        while let first = left.first {
            var free = stored.filter { $0.isSamePlace(as: first) }.map(\.row)
            for var dose in left where dose.isSamePlace(as: first) {
                let row: String
                if free.isEmpty {
                    var new = dose.id, number = 2
                    while !used.insert(new).inserted { (new, number) = ("\(dose.id)#\(number)", number + 1) }
                    row = new
                } else {
                    row = free.removeFirst()
                }
                dose.rowId = row == dose.id ? nil : row
                try upsertPayload(db, S.tableStack, row, try BiohackJsonCodec.encodeStack(dose))
            }
            for row in free { try db.execute(sql: "DELETE FROM \(S.tableStack) WHERE id = ?", arguments: [row]) }
            left.removeAll { $0.isSamePlace(as: first) }
        }
    }

    // MARK: Doses

    public func logDose(_ event: DoseEvent) throws {
        _ = try logDoseReturningChanged(event)
    }

    /// Inserts a dose if absent; returns `false` on idempotent replay of an identical dose payload (D8).
    /// `takenFromVial` is false for a page that asks about its vial and has no yes yet (`DoseRefusal.Reason.asksIfTaken`).
    package func logDoseReturningChanged(_ event: DoseEvent, takenFromVial: Bool = true) throws -> Bool {
        let stamped = stampCaptureOffsetIfMissing(event, zone)
        let inserted = try writer.write { db -> Bool in
            if let record = try capture(db, stamped.id) { try record.verifyReplay(stamped); return false }
            if let existing = try doseById(db, stamped.id) {
                try pkRequire(existing == stamped, "A different dose already uses this ID.")
                return false
            }
            let named = try underItsDay(db, stamped)
            try refuseTakenSlot(db, named)
            let dose = try measured(db, named)
            // No receipt is written here, so the tap keeps its own copy. A dose that comes from a meal has the meal's Undo.
            let operation: UndoOperation?
            if dose.sourceKind.isFoodDerived {
                operation = nil
            } else {
                let nowSec = clock()
                operation = try tap(db, .dose, .logged,
                                    name: UndoOperation.loggedName(of: [dose], act: .logged, commitSec: nowSec, zone: zone),
                                    counts: ["doses": 1], nowSec: nowSec)
            }
            try insertDose(db, dose, operation)
            _ = try captureDose(db, dose, takenFromVial: takenFromVial, operation)
            try finishDoseWrite(db)
            return true
        }
        if inserted { noteCommitted() }
        return inserted
    }

    public func originalDose(_ id: String) throws -> DoseEvent? {
        try writer.read { db in try capture(db, id).flatMap { $0.isBare ? nil : $0.original } }
    }

    public func logDoseStack(_ recipe: StackRecipe, _ events: [DoseEvent]) throws -> Bool {
        let stamped = events.map { stampCaptureOffsetIfMissing($0, zone) }
        let inserted = try writer.write { db -> Bool in
            let fresh = try prepareDoseStack(recipe: recipe, events: stamped, captured: { try capture(db, $0) }, saved: { try doseById(db, $0) },
                                             history: { try namedStacks(db) }).map { try underItsDay(db, $0) }
            guard !fresh.isEmpty else { return false }
            for (index, member) in fresh.enumerated() { try refuseTakenSlot(db, member, index: index) }
            let doses = try fresh.enumerated().map { try measured(db, $1, index: $0) }
            let nowSec = clock()
            let operation = try tap(db, .dose, .logged,
                                    name: UndoOperation.loggedName(of: doses, act: .logged, commitSec: nowSec, zone: zone),
                                    counts: ["doses": doses.count], nowSec: nowSec)
            for (index, dose) in doses.enumerated() {
                try insertDose(db, dose, operation)
                _ = try captureDose(db, dose, index: index, takenFromVial: true, operation)
            }
            try finishDoseWrite(db)
            return true
        }
        if inserted { noteCommitted() }
        return inserted
    }

    /// Every group of doses that was ever saved under a name, to give the next one of that name its version.
    private func namedStacks(_ db: Database) throws -> [DoseStack] {
        try rows(db, #"SELECT payload FROM pk_dose_captures WHERE instr(payload, '"doseStack":') > 0"#) {
            try DoseCaptureRecord.decode(SqlCell.text($0, 0) ?? "").original.stack
        }
    }

    public func updateDose(_ event: DoseEvent) throws {
        try updateDose(event, presentKeys: nil, takenFromVial: nil, knownCompounds: [])
    }

    /// Updates a dose while distinguishing omitted JSON keys (preserve) from explicitly supplied keys (clear/replace) (`P1-4`),
    /// and refusing an edit whose vial cannot give the dose (`VialRule.check`): a dose keeps a vial that has been closed or
    /// deleted since. `takenFromVial` holds the dose's id when the user said yes to "Was it taken from this vial?", and is nil from a caller
    /// that cannot ask: the edit is stored then. `knownCompounds` are those
    /// of the phone's own library, which the journal has not: without the dose's own one, no unit can be checked for it. Answers how
    /// much more the dose took now than Goose counted in the vial.
    @discardableResult
    public func updateDose(_ event: DoseEvent, presentKeys: Set<String>?, takenFromVial: Set<String>? = nil,
                           knownCompounds: [PkCompoundSpec] = []) throws -> Double? {
        let countedShort = try writer.write { db -> Double? in
            guard let existing = try doseById(db, event.id) else { throw PkInvalidArgument("This dose is no longer saved.", forTheUser: true) }
            if existing.unreadable != nil { throw DoseStackCommitError(index: 0, existing, .unreadable) }
            let customs = try customCompounds(db) + knownCompounds
            let resolved = BiohackStoreValidation.resolveUpdatedDose(existing: existing, incoming: event, presentKeys: presentKeys)
            let timed = resolved.takenAtEpochSec == existing.takenAtEpochSec ? resolved : stampCaptureOffsetIfMissing(resolved, zone)
            let merged = BiohackStoreValidation.withName(BiohackStoreValidation.withOwnUnit(timed, customCompounds: customs), customCompounds: customs)
            try BiohackStoreValidation.checkUnit(merged, editing: existing, customCompounds: customs)
            let lot = try merged.lotId.flatMap { try inventoryLotById(db, $0) }
            var effective = BiohackStoreValidation.withHeldMass(merged, editing: existing, from: lot)
            try VialRule.check(effective, from: lot, presets: try presets(db, effective.compoundId), editing: existing,
                               takenFromVial: takenFromVial?.contains(event.id) ?? true)
            if effective.externalRefId != existing.externalRefId { try refuseTakenSlot(db, effective, editedId: existing.id) }
            // A slot under an old number is found by the time of its dose. It gets its day before that time can change.
            if let ref = existing.externalRefId, ref == effective.externalRefId {
                let key = try dayKey(db, ref, atSec: DoseDueSlots.DoseEvidence(existing).moment(zone))
                if key != ref, try doseByExternalRef(db, key) == nil { effective.externalRefId = key }
            }
            let operation = try tap(db, .dose, .changed, name: UndoOperation.name(of: effective))
            let countedShort = try correctSupply(db, before: existing, after: effective, operation)
            guard let original = try rawPayload(db, event.id) else { throw BiohackStoreError.illegalState("Check failed.") }
            let payload = try correctedDosePayload(original, before: existing, after: effective)
            try storeCheck(try updateDoseRow(db, effective, payload: payload, operation) == 1)
            try finishDoseWrite(db)
            return countedShort
        }
        noteCommitted()
        return countedShort
    }

    /// Moves the dose's vial or its count by what an edit changed (`DoseCaptureRecord.corrected`). A dose with no capture is not
    /// known to have taken anything, so only a lot chosen in the edit is drawn. Answers `StockLotEffect.lotCountedShort`.
    private func correctSupply(_ db: Database, before: DoseEvent, after: DoseEvent, _ operation: UndoOperation?) throws -> Double? {
        guard !before.sourceKind.isFoodDerived, !after.sourceKind.isFoodDerived,
              DoseCaptureRecord.changesSupply(before, after) else { return nil }
        var captured = try capture(db, before.id)
        if captured == nil, after.lotId != nil, after.lotId != before.lotId {
            captured = try DoseCaptureRecord(original: before, stockBefore: nil, applied: 0.0)
        }
        guard let correction = try captured?.corrected(
            from: before, to: after, presets: try presets(db, after.compoundId),
            stored: { try storedCount(db, $0) }, count: { try count(db, $0) }, lot: { try inventoryLotById(db, $0) }) else { return nil }
        for item in correction.stock { try upsertInventoryRow(db, item, operation) }
        for lot in correction.lots { try upsertInventoryLotRow(db, lot, operation) }
        try putCapture(db, correction.record, operation)
        return correction.lotCountedShort
    }

    public func deleteDose(_ id: String) throws -> Bool {
        try deleteDoseForUndo(id, operationId: UUID().uuidString.lowercased(), journalOnly: false)
    }

    public func deleteDoseForUndo(_ id: String, operationId: String, journalOnly: Bool) throws -> Bool {
        let removed = try writer.write { db -> Bool in
            let operation = try removal(db, of: [id], operationId: operationId)
            let didRemove = try removeDose(db, id, journalOnly: journalOnly, operation)
            if didRemove { try bumpJournalRevision(db) }
            return didRemove
        }
        if removed { noteCommitted() }
        return removed
    }

    public func deleteDosesAtomicallyByIds(_ ids: [String], operationId: String, journalOnly: Bool) throws -> BatchDeleteReceipt {
        var uniqueIds: [String] = []
        var seen = Set<String>()
        for raw in ids {
            let id = raw.kotlinTrimmed
            guard !id.isEmpty, seen.insert(id).inserted else { continue }
            uniqueIds.append(id)
        }
        guard !uniqueIds.isEmpty else {
            return BatchDeleteReceipt(operationId: operationId, deletedDoseIds: [])
        }
        let deleted = try writer.write { db -> [String] in
            var missing: [String] = []
            for id in uniqueIds where try doseById(db, id) == nil {
                missing.append(id)
            }
            if !missing.isEmpty {
                throw BiohackStoreError.illegalState("Cannot delete dose batch: missing dose IDs \(missing.joined(separator: ", "))")
            }
            var removedIds: [String] = []
            let operation = try removal(db, of: uniqueIds, operationId: operationId)
            for id in uniqueIds {
                guard try removeDose(db, id, journalOnly: journalOnly, operation) else {
                    throw BiohackStoreError.illegalState("Failed deleting dose '\(id)' inside atomic batch.")
                }
                removedIds.append(id)
            }
            if !removedIds.isEmpty { try bumpJournalRevision(db) }
            return removedIds
        }
        if !deleted.isEmpty { noteCommitted() }
        return BatchDeleteReceipt(operationId: operationId, deletedDoseIds: deleted)
    }

    /// The operation of a tap that takes doses away. The phones name it themselves, and an id that begins with `undo` says that
    /// the tap was the Undo of a take. An id that is also the key of an action under way (`pk_intake_recovery`), such as a meal
    /// being removed with its doses, belongs to that action, which has an Undo of its own.
    private func removal(_ db: Database, of ids: [String], operationId: String) throws -> UndoOperation {
        let doses = try ids.compactMap { try doseById(db, $0) }
        let isPart = try Row.fetchOne(db, sql: "SELECT 1 FROM \(S.tableRecovery) WHERE id = ?", arguments: [operationId]) != nil
        return try tap(db, id: operationId, isPart ? .part : .dose, operationId.hasPrefix("undo") ? .takenBack : .deleted,
                       name: doses.isEmpty ? "" : UndoOperation.name(of: doses), counts: ["doses": doses.count])
    }

    /// Takes a dose out of the journal, and gives back what it took. Its capture keeps that it was here.
    private func removeDose(_ db: Database, _ id: String, journalOnly: Bool, _ operation: UndoOperation) throws -> Bool {
        guard let existing = try doseById(db, id) else { return false }
        if existing.unreadable != nil { throw DoseStackCommitError(index: 0, existing, .unreadable) }
        // A dose from before there were captures took nobody knows what from the count, so nothing goes back.
        let record = try capture(db, id)
        let lot = try record?.lotId.flatMap { try inventoryLotById(db, $0) }
        if !journalOnly, let credit = try record?.creditedStock(try storedCount(db, record?.stockCompoundId ?? existing.compoundId)) {
            try upsertInventoryRow(db, credit, operation)
        }
        if !journalOnly, let credit = try record?.creditedLot(lot, nowSec: clock()) { try upsertInventoryLotRow(db, credit, operation) }
        let suppression = try existing.externalRefId.flatMap { ref in
            existing.sourceKind.isFoodDerived
                ? try PkFoodSuppression(externalRefId: ref, reason: BiohackStoreConstants.suppressionReasonUserDeleted, suppressedAtEpochSec: clock())
                : nil
        }
        var retired = try record ?? DoseCaptureRecord(original: existing, stockBefore: nil, applied: 0.0)
        retired.retirement = operation.id
        retired.deletedDose = existing
        retired.deletedNotes = try notes(db, doseId: id)
        retired.deletedRaw = try rawPayload(db, id)
        retired.journalOnly = journalOnly
        retired.deletionSuppression = suppression
        retired.previousSuppression = try suppression.flatMap { owned in try foodSuppressions(db).first { $0.externalRefId == owned.externalRefId } }
        try putCapture(db, retired, operation)
        if let suppression { try suppress(db, suppression.externalRefId, suppression.reason, suppression.suppressedAtEpochSec, operation) }
        for note in retired.deletedNotes { try delete(db, .notes, note.id, operation) }
        return try delete(db, .doses, id, operation)
    }

    /// Puts back the doses `operationId` deleted, all of them, within the 15 minutes. False when it did not delete this one, or
    /// the time is over. Throws when something it changed was changed again.
    public func restoreDeletedDose(_ id: String, operationId: String) throws -> Bool {
        let answer = try writer.write { db -> UndoAnswer in
            guard try capture(db, id)?.retirement == operationId else { return .notFound }
            let answer = try UndoLog.undo(db, operationId, nowMs: clock() * 1_000) { try holder(db, of: $0, editedId: $0.id) }
            if answer == .done { try finishDoseWrite(db) }
            return answer
        }
        switch answer {
        case .done:
            noteCommitted()
            return true
        case .tooLate, .notFound: return false
        case .changedSince(let kind, let name, _):
            throw BiohackStoreError.illegalState("The dose was not put back: \(name) was changed since (\(kind)).")
        }
    }

    public func capturedStock(_ id: String) throws -> (PkInventoryItem, Double)? { try writer.read { db in try capture(db, id)?.stockEffect } }
    public func doseRetired(_ id: String) throws -> Bool { try writer.read { db in try capture(db, id)?.retirement != nil } }

    public func saveRecovery(_ id: String, payload: String) throws {
        try writer.write { db in
            try upsertPayload(db, S.tableRecovery, id, payload)
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    public func deleteRecovery(_ id: String) throws {
        let removed = try writer.write { db -> Bool in
            try db.execute(sql: "DELETE FROM \(S.tableRecovery) WHERE id = ?", arguments: [id])
            if db.changesCount > 0 { try bumpJournalRevision(db); return true }
            return false
        }
        if removed { noteCommitted() }
    }

    public func recoveries() throws -> [String: String] {
        try writer.read { db in
            var out: [String: String] = [:]
            for r in try Row.fetchAll(db, sql: "SELECT id, payload FROM \(S.tableRecovery) ORDER BY id") {
                let id = SqlCell.text(r, 0) ?? ""
                if Self.isReceiptRecoveryKey(id) { continue }
                out[id] = SqlCell.text(r, 1) ?? ""
            }
            return out
        }
    }

    /// The takes that can still be undone at `nowMs`.
    package func openReceipts(nowMs: Int64) throws -> [StackConfirmReceipt] {
        try writer.read { db in try receipts(db).filter { $0.status != "UNDONE" && $0.isUndoable(nowUtcMs: nowMs) } }
    }

    public func getDoseById(_ id: String) throws -> DoseEvent? { try writer.read { db in try doseById(db, id) } }

    public func findDoseByExternalRef(_ externalRefId: String) throws -> DoseEvent? {
        try writer.read { db in try doseByExternalRef(db, externalRefId) }
    }

    public func suppressExternalRef(_ externalRefId: String, reason: String, suppressedAtEpochSec: Int64?) throws {
        let at = suppressedAtEpochSec ?? clock()
        try writer.write { db in
            let ref = try dayKey(db, externalRefId, atSec: at)
            try suppress(db, ref, reason, at, try marking(db, ref))
            try endSnoozes(db)
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    /// A mark is the user's when it is about a slot: a skip, or the answer that a dose was not the one that was due. The rest
    /// come from the food log, and go with the meal.
    private func marking(_ db: Database, _ ref: String) throws -> UndoOperation? {
        guard let slot = Self.slot(of: ref) else { return nil }
        if ref == slot.key {
            let compound = try String.fetchOne(db, sql: "SELECT compound_id FROM \(S.tableDoseSchedules) WHERE id = ?", arguments: [slot.scheduleId])
            return try tap(db, .dose, .skipped, name: try compound.map { try compoundName(db, $0) } ?? "", counts: ["doses": 1])
        }
        let doseId = ref.dropFirst("notdue:".count).dropLast(slot.key.count + 1)
        return try tap(db, .dose, .keptApart, name: try doseById(db, String(doseId)).map(UndoOperation.name(of:)) ?? "")
    }

    /// The slot a mark is about, and its schedule: `sched:<schedule>:<day>`, alone or at the end of `notdue:<dose>:`.
    static func slot(of ref: String) -> (key: String, scheduleId: String)? {
        var key = Substring(ref)
        if ref.hasPrefix("notdue:"), let start = ref.range(of: ":sched:") { key = ref[ref.index(after: start.lowerBound)...] }
        guard key.hasPrefix("sched:"), let end = key.lastIndex(of: ":") else { return nil }
        return (String(key), String(key[..<end].dropFirst("sched:".count)))
    }

    private static let pausePrefix = "pause:"

    static func pauseMarkKey(scheduleId: String, fromDay: PkLocalDate) -> String {
        "\(pausePrefix)\(scheduleId):\(fromDay.description)"
    }

    static func pauseScheduleId(of ref: String) -> String? {
        guard ref.hasPrefix(pausePrefix) else { return nil }
        let rest = ref.dropFirst(pausePrefix.count)
        guard let end = rest.lastIndex(of: ":"), PkLocalDate(iso: String(rest[rest.index(after: end)...])) != nil else { return nil }
        let id = String(rest[..<end])
        return id.isEmpty ? nil : id
    }

    private static func parsePauseMark(_ mark: PkFoodSuppression) -> (scheduleId: String, span: SchedulePauseSpan)? {
        guard mark.externalRefId.hasPrefix(pausePrefix) else { return nil }
        let rest = mark.externalRefId.dropFirst(pausePrefix.count)
        guard let end = rest.lastIndex(of: ":"),
              let fromDay = PkLocalDate(iso: String(rest[rest.index(after: end)...])) else { return nil }
        let id = String(rest[..<end])
        guard !id.isEmpty else { return nil }
        if mark.reason == "open" {
            return (id, SchedulePauseSpan(fromDay: fromDay, untilDay: nil))
        }
        if mark.reason.hasPrefix("until:"),
           let untilDay = PkLocalDate(iso: String(mark.reason.dropFirst("until:".count))),
           untilDay > fromDay {
            return (id, SchedulePauseSpan(fromDay: fromDay, untilDay: untilDay))
        }
        return nil
    }

    private static func pauseDay(atEpochSec: Int64, explicitProgramTimestamp: Bool, zone: PkZone) -> PkLocalDate {
        if explicitProgramTimestamp && PkLocalDate.floorMod(zone.localSeconds(atEpoch: atEpochSec), 86_400) == 0 {
            return PkLocalDate(epochSec: atEpochSec, zone: zone)
        }
        return DoseDueSlots.logicalDay(nowSec: atEpochSec, zone: zone)
    }

    @discardableResult
    public func unsuppressExternalRef(_ externalRef: String, reason: String?) async throws -> Bool {
        try unsuppressSync(externalRef, reason: reason)
    }

    private func unsuppressSync(_ externalRef: String, reason: String?) throws -> Bool {
        guard !externalRef.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return false }
        let removed = try writer.write { db -> Bool in
            // A skip from before the slots had days is stored under a number.
            let marks = try foodSuppressions(db).filter { mark in
                try (reason == nil || mark.reason == reason) && (mark.externalRefId == externalRef
                    || DoseDueSlots.isNumbered(mark.externalRefId) && dayKey(db, mark.externalRefId, atSec: mark.suppressedAtEpochSec) == externalRef)
            }
            for mark in marks {
                try db.execute(sql: "DELETE FROM \(S.tableFoodSuppressions) WHERE external_ref_id = ?", arguments: [mark.externalRefId])
                // The Undo of a skip in the older way, so there is nothing left to undo.
                try UndoLog.forget(db, .marks, mark.externalRefId)
            }
            if !marks.isEmpty { try bumpJournalRevision(db) }
            return !marks.isEmpty
        }
        if removed { noteCommitted() }
        return removed
    }

    public func isExternalRefSuppressed(_ externalRefId: String) throws -> Bool { try writer.read { db in try isSuppressed(db, externalRefId) } }

    public func listFoodSuppressions() throws -> [PkFoodSuppression] { try writer.read(foodSuppressions) }

    // MARK: Doses worked out from meals

    /// The meals that doses in the journal name, for the doses taken in `span`.
    package func mealsNamedByDoses(in span: Range<Int64>) throws -> Set<String> {
        try writer.read { db in
            Set(try String.fetchAll(db, sql: "SELECT external_ref_id FROM \(S.tableDoses) WHERE takenAt >= ? AND takenAt < ? " +
                                    "AND source_kind LIKE 'FOOD_LOG_%' AND external_ref_id IS NOT NULL",
                                    arguments: [span.lowerBound, span.upperBound]).compactMap { foodSourceId($0) })
        }
    }

    /// Makes the stored doses of the meals in `plan` those that the meals give, all in one write, and says how many it added,
    /// changed or removed. When nothing differs it writes nothing, so a page can ask at every read.
    ///
    /// Three marks of the user are kept. A dose that was edited or has a note stays as it is, also when its meal is gone. One that
    /// was deleted is not made again. A dose of an imported journal stays while its meal is in no food log on this phone. The doses of
    /// a meal that is being changed or put back are left to that change until it is done (`MealRow`). When the user removes a meal,
    /// `finishMealChange` takes its doses. A dose that cannot be read is there: it stays, and its meal gives no second one.
    public func settle(_ plan: MealDosePlan) throws -> Int {
        guard try !writer.read({ db in try mealDoseChanges(db, plan) }).isEmpty else { return 0 }
        let count = try writer.write { db -> Int in
            // Asked again, because something can have been written between the read and this.
            let changes = try mealDoseChanges(db, plan)
            var doses = 0
            for change in changes {
                // The meal has the Undo, and its doses are worked out from it again, so none of these is a tap of its own.
                switch change {
                case .add(let dose): try insertDose(db, dose, nil)
                case .change(let dose): _ = try updateDoseRow(db, dose, nil)
                case .remove(let id): _ = try delete(db, .doses, id, nil)
                case .found(let mark): try db.execute(sql: "DELETE FROM \(S.tableRecovery) WHERE id = ?", arguments: [mark])
                }
                if case .found = change {} else { doses += 1 }
            }
            if !changes.isEmpty { try finishDoseWrite(db) }
            return doses
        }
        noteCommitted()
        return count
    }

    /// Whether a dose that names a meal is one the meal gave. A dose that cannot be read counts, whatever its row says of its source: a
    /// newer build can have a source that this one does not know. It is there, so the meal gives no second one beside it.
    private static func canBeOfAMeal(_ dose: DoseEvent) -> Bool { dose.sourceKind.isFoodDerived || dose.unreadable != nil }

    private enum MealDoseChange {
        case add(DoseEvent)
        case change(DoseEvent)
        case remove(String)
        /// The meal of an imported dose is in this phone's food log after all, so its mark goes.
        case found(mark: String)
    }

    /// This journal is beside other meals than it was, so each of them has to be worked out again (`MealDosePlan.stateKey`).
    func forgetMealDoses() throws {
        try writer.write { db in try forgetMealDoses(db) }
        noteCommitted()
    }

    /// Every change of a meal that this journal has as under way or as still to be undone goes. They are about the meals of its own time:
    /// the next start would finish one of them on the meals of today.
    func forgetMealChanges() throws {
        try writer.write { db in
            for row in try Row.fetchAll(db, sql: "SELECT id, payload FROM \(S.tableRecovery)") {
                let id = SqlCell.text(row, 0) ?? ""
                guard Self.isMealChange(id, SqlCell.text(row, 1) ?? "") else { continue }
                try db.execute(sql: "DELETE FROM \(S.tableRecovery) WHERE id = ?", arguments: [id])
            }
        }
    }

    /// Whether a recovery row is about a change of meals: one that is under way, or one that can still be undone.
    private static func isMealChange(_ id: String, _ payload: String) -> Bool {
        id.hasPrefix(PendingFoodWrite.prefix) || id.hasPrefix(MealRemoval.prefix)
            || ((try? OrgJson.parseObject(payload)).map(PendingFoodWrite.blocksExport) ?? false)
    }

    /// For a journal that nobody has open, and that gets other meals beside it than those its doses are of.
    public static func forgetMealDoses(inJournalAt path: String) throws {
        let journal = try DatabaseQueue(path: path)
        defer { try? journal.close() }
        try journal.write { db in
            try BiohackSchema.ensureTwinStateTable(db)
            try db.execute(sql: "DELETE FROM \(S.tableTwinState) WHERE state_key = ?", arguments: [MealDosePlan.stateKey])
        }
    }

    private func forgetMealDoses(_ db: Database) throws {
        try BiohackSchema.ensureTwinStateTable(db)
        try db.execute(sql: "DELETE FROM \(S.tableTwinState) WHERE state_key = ?", arguments: [MealDosePlan.stateKey])
    }

    /// The dose of the same compound that was logged nearest to the one a meal gives, when it is near enough to be the same.
    private func loggedDose(_ db: Database, near given: DoseEvent) throws -> DoseEvent? {
        let compound = MealDosePlan.compound(given.compoundId), near = MealDosePlan.typedNearSec
        return try doses(db, "SELECT payload FROM \(S.tableDoses) WHERE takenAt BETWEEN ? AND ? AND source_kind NOT LIKE 'FOOD_LOG_%'",
                         [given.takenAtEpochSec - near, given.takenAtEpochSec + near])
            .filter { MealDosePlan.compound($0.compoundId) == compound }
            .min { (abs($0.takenAtEpochSec - given.takenAtEpochSec), $0.id) < (abs($1.takenAtEpochSec - given.takenAtEpochSec), $1.id) }
    }

    /// The doses of the meals in `plan` that are not in the journal because one that the user logged stands for them. One that the user
    /// deleted is not among them.
    package func standIns(_ plan: MealDosePlan) throws -> [MealDoseStandIn] {
        try writer.read { db in
            try plan.doses.compactMap { given -> MealDoseStandIn? in
                guard let ref = given.externalRefId, let meal = foodSourceId(ref), plan.there.contains(meal), try !isSuppressed(db, ref),
                      try doseByExternalRef(db, ref) == nil, let logged = try loggedDose(db, near: given) else { return nil }
                return MealDoseStandIn(mealId: meal, given: given, logged: logged, zone: zone)
            }
        }
    }

    private func mealDoseChanges(_ db: Database, _ plan: MealDosePlan) throws -> [MealDoseChange] {
        let mark = BiohackStoreConstants.unresolvedFoodPrefix
        let imported = Set(try String.fetchAll(db, sql: "SELECT id FROM \(S.tableRecovery) WHERE id >= ? AND id < ?",
                                               arguments: [mark, String(mark.dropLast()) + ";"]).map { String($0.dropFirst(mark.count)) })
        let underWay = try mealRows(db).filter { $0.state != .removed }.flatMap(\.foodIds)
        let meals = plan.there.union(plan.gone).subtracting(underWay)
        var stored: [String: DoseEvent] = [:]
        for meal in meals {
            for dose in try doses(db, refPrefix: "food:\(meal):") where Self.canBeOfAMeal(dose) {
                // The id of a meal can have a colon in it, and then another meal's id can start with it.
                if let ref = dose.externalRefId, foodSourceId(ref) == meal { stored[ref] = dose }
            }
        }
        func isTheUsers(_ dose: DoseEvent) throws -> Bool {
            try !dose.sourceKind.isFoodDerived || dose.userModified || !notes(db, doseId: dose.id).isEmpty
        }
        var changes: [MealDoseChange] = imported.filter { ref in foodSourceId(ref).map(plan.there.contains) ?? false }.sorted()
            .map { .found(mark: mark + $0) }
        for given in plan.doses {
            guard let ref = given.externalRefId, let meal = foodSourceId(ref), meals.contains(meal) else { continue }
            let old = try stored.removeValue(forKey: ref) ?? doseById(db, given.id)
            if let old, try isTheUsers(old) { continue }
            if try isSuppressed(db, ref) || loggedDose(db, near: given) != nil {
                if let old { changes.append(.remove(old.id)) }
            } else if let old {
                if MealDosePlan.isSame(old, given) { continue }
                var dose = given
                dose.id = old.id
                // The same moment on the clock it was logged by.
                if old.takenAtEpochSec == given.takenAtEpochSec { dose.utcOffsetSeconds = old.utcOffsetSeconds }
                changes.append(.change(dose))
            } else {
                changes.append(.add(given))
            }
        }
        // What is left names a meal that is gone, or one that does not give this dose any more.
        for (ref, dose) in stored.sorted(by: { $0.key < $1.key }) {
            let isGone = foodSourceId(ref).map(plan.gone.contains) ?? false
            if try isGone && imported.contains(ref) || isTheUsers(dose) { continue }
            changes.append(.remove(dose.id))
        }
        return changes
    }

    // MARK: Doses that go with a meal the user removed

    public func mealRows() throws -> [MealRow] { try writer.read { db in try mealRows(db) } }

    private func mealRows(_ db: Database) throws -> [MealRow] {
        try Row.fetchAll(db, sql: "SELECT id, payload FROM \(S.tableRecovery) WHERE id LIKE 'food\\_%' ESCAPE '\\' ORDER BY id")
            .compactMap { MealRow(SqlCell.text($0, 0) ?? "", SqlCell.text($0, 1) ?? "") }
    }

    /// The removals that can still be undone at `nowMs`, the newest first.
    public func mealRemovals(nowMs: Int64) throws -> [MealRemoval] {
        try mealRows().filter { $0.state == .removed && $0.atMs <= nowMs && nowMs < $0.endsAtMs }.sorted { $0.atMs > $1.atMs }
            .map { MealRemoval(id: $0.id, sentence: $0.sentence, madeAtMs: $0.atMs, endsAtMs: $0.endsAtMs) }
    }

    /// The meals of the change `id` are written. `removed` are those the user took away with it: every dose they gave goes, also one
    /// that was edited or has a note, and is kept with its notes for Undo, in the same write. Only one that cannot be read stays.
    ///
    /// From here on the row of the change says nothing of its meals, so a second run finds nothing to take. With `isTakenBack` the
    /// log of the meals was undone: their doses go as well, those `typed` with them too, and nothing is kept.
    package func finishMealChange(_ id: String, removed: MealSnapshot?, isTakenBack: Bool = false, typed: [String] = []) throws -> MealRemoval? {
        let removal = try writer.write { db -> MealRemoval? in
            if id.hasPrefix(PendingFoodWrite.prefix),
               let payload = try String.fetchOne(db, sql: "SELECT payload FROM \(S.tableRecovery) WHERE id = ?", arguments: [id]) {
                var row = try OrgJson.parseObject(payload)
                row.remove("food")
                row.remove("typed")
                try upsertPayload(db, S.tableRecovery, id, try row.toString())
            }
            var removal: MealRemoval?
            if let removed {
                if isTakenBack {
                    try deleteDoses(db, try doses(db, ofMeals: removed.ids), nil)
                } else {
                    removal = try removeDoses(db, of: removed, change: id)
                }
            }
            try takeBackTyped(db, typed)
            try finishDoseWrite(db)
            return removal
        }
        noteCommitted()
        return removal
    }

    /// What stands in the way of taking back one act: the log of `meals`, with the doses they gave and those `typed` with them. That is
    /// a change, a deletion or a note since, because the Undo would lose it, as for a dose that was logged by itself (`takeBack`).
    ///
    /// So does a meal of the act that the user deleted since. That has an Undo of its own.
    ///
    /// One id of a typed dose is enough. The receipt of its save names every dose that was saved with it. A dose without one was not
    /// saved by such an act, and the answer is `notFound`.
    package func laterChange(toDosesOfMeals meals: [String], typed: [String]) throws -> UndoAnswer? {
        try writer.read { db -> UndoAnswer? in
            if let removal = try mealRows(db).first(where: { $0.state == .removed && !Set($0.foodIds).isDisjoint(with: meals) }) {
                return .changedSince(kind: "meal.deleted", name: GooseFormatter.listed(removal.foodNames), atMs: removal.atMs)
            }
            // A dose that was deleted is only here.
            let touched = try String.fetchAll(db, sql: "SELECT DISTINCT row_id FROM \(S.tableUndo) WHERE table_name = ?",
                                              arguments: [UndoTable.doses.rawValue])
            let given = try touched.filter { id in meals.contains { $0 == foodSourceId(id) } } + doses(db, ofMeals: meals).map(\.id)
            for id in given {
                if let change = try laterChange(db, toDose: id) { return change }
            }
            let saves = try receipts(db, ofDoses: typed)
            for save in saves where save.status != "UNDONE" {
                if let change = try laterChange(db, toDosesOf: save) { return change }
            }
            let saved = Set(saves.flatMap(\.insertedDoseIds))
            return try typed.contains { try !saved.contains($0) && doseById(db, $0) != nil } ? .notFound : nil
        }
    }

    /// Takes back doses that were typed, each with everything its save stored, and what they took from a vial goes back. Returns how
    /// many went. `laterChange` is asked before.
    @discardableResult
    package func takeBackTyped(_ typed: [String]) throws -> Int {
        let count = try writer.write { db -> Int in
            let count = try takeBackTyped(db, typed)
            if count > 0 { try finishDoseWrite(db) }
            return count
        }
        if count > 0 { noteCommitted() }
        return count
    }

    @discardableResult
    private func takeBackTyped(_ db: Database, _ typed: [String]) throws -> Int {
        var count = 0
        for save in try receipts(db, ofDoses: typed) where save.status != "UNDONE" {
            count += try takeOut(db, save, operationId: "undo:\(save.stackCaptureId)").count
        }
        return count
    }

    private func receipts(_ db: Database, ofDoses ids: [String]) throws -> [StackConfirmReceipt] {
        guard !ids.isEmpty else { return [] }
        return try receipts(db).filter { !Set($0.insertedDoseIds).isDisjoint(with: ids) }
    }

    /// The doses these meals gave, also those the user edited and those that cannot be read.
    private func doses(_ db: Database, ofMeals ids: [String]) throws -> [DoseEvent] {
        try ids.flatMap { meal in
            try doses(db, refPrefix: "food:\(meal):").filter { Self.canBeOfAMeal($0) && foodSourceId($0.externalRefId) == meal }
        }
    }

    /// One that cannot be read stays, with its notes.
    private func deleteDoses(_ db: Database, _ doses: [DoseEvent], _ operation: UndoOperation?) throws {
        for dose in doses where dose.unreadable == nil {
            for note in try notes(db, doseId: dose.id) { try delete(db, .notes, note.id, operation) }
            try delete(db, .doses, dose.id, operation)
        }
    }

    private func removeDoses(_ db: Database, of meals: MealSnapshot, change: String) throws -> MealRemoval {
        // The same id for the same change, also when Android began it: what it had taken by then is under that id.
        let id = MealRemoval.prefix + change.dropFirst(change.hasPrefix(MealRemoval.prefix) ? MealRemoval.prefix.count : PendingFoodWrite.prefix.count)
        let given = try doses(db, ofMeals: meals.ids), taken = given.filter { $0.unreadable == nil }
        let before = try mealRows(db).first { $0.id == id }?.doseIds ?? []
        let operation = try tap(db, id: id, .part, .deleted, name: UndoOperation.name(of: taken), counts: ["doses": taken.count])
        try deleteDoses(db, taken, operation)
        let removal = MealRemoval(
            id: id, sentence: MealRemoval.sentence(meals, taken, staying: given.count - taken.count, zone: zone,
                                                   today: DoseDueSlots.logicalDay(nowSec: clock(), zone: zone)),
            madeAtMs: operation.madeAtMs, endsAtMs: operation.endsAtMs)
        var row = OrgJsonObject()
        row.put("kind", "foodRemoval")
        row.put("phase", "removed")
        row.put("days", OrgJson.strings(meals.days))
        row.put("at", removal.madeAtMs)
        row.put("label", removal.sentence)
        row.put("food", try OrgJson.parseArray(meals.json))
        row.put("doses", OrgJson.strings(before + taken.map(\.id).filter { !before.contains($0) }))
        try upsertPayload(db, S.tableRecovery, id, try row.toString())
        return removal
    }

    /// The journal's half of the Undo of a removal: the doses are back as they were, with their edits and notes, and the row says
    /// that the meals have to follow. One write, so a stop leaves either all of it to do or the meals.
    package func putBackDoses(ofRemoval id: String, nowMs: Int64) throws -> UndoAnswer {
        let answer = try writer.write { db -> UndoAnswer in
            guard let row = try mealRows(db).first(where: { $0.id == id }), row.state != .changing else { return .notFound }
            if row.state == .puttingBack { return .done }
            guard row.atMs <= nowMs, nowMs < row.endsAtMs else { return .tooLate }
            // A meal that gave no dose left nothing here to put back.
            if !row.doseIds.isEmpty {
                let answer = try UndoLog.undo(db, id, nowMs: nowMs) { try holder(db, of: $0, editedId: $0.id) }
                guard answer == .done else { return answer }
            }
            guard let payload = try String.fetchOne(db, sql: "SELECT payload FROM \(S.tableRecovery) WHERE id = ?", arguments: [id]) else { return .notFound }
            var changed = try OrgJson.parseObject(payload)
            changed.put("phase", "restoring")
            try upsertPayload(db, S.tableRecovery, id, try changed.toString())
            try finishDoseWrite(db)
            return .done
        }
        if answer == .done { noteCommitted() }
        return answer
    }

    /// A removal that can no longer be undone keeps nothing of its meal.
    package func forgetOldMealRemovals() throws {
        let nowMs = clock() * 1_000
        for row in try mealRows() where row.state == .removed && row.endsAtMs <= nowMs { try deleteRecovery(row.id) }
    }

    /// Takes scheduled doses in one write, under one receipt. A dose whose slot has its dose by now is left out (`holder`): the
    /// receipt lists what was stored, and is `ALREADY_LOGGED` when that is nothing.
    public func confirmScheduledStackWithReceipts(
        _ items: [ScheduledDoseConfirmation],
        commitUtcMs: Int64,
        stackCaptureId: String? = nil,
        requestId: String? = nil,
        payloadHash: String? = nil,
        expectedGeneration: Int64? = nil
    ) throws -> StackConfirmReceipt {
        let stackCaptureId = [stackCaptureId, items.first?.doseEvent.stackCaptureId].compactMap { $0 }.first { !$0.isKotlinBlank }
            ?? "stackcap:\(UUID().uuidString.lowercased())"
        let admission = IntakeCommit.widgetAdmission
        let (receipt, isNew) = try writer.write { db -> (StackConfirmReceipt, Bool) in
            if let replay = try existingCommitReceipt(db, requestId: requestId, payloadHash: payloadHash) { return (replay, false) }
            try admission?.check(Self.journalRevision(db))
            var insertedIds: [String] = []
            var retakeIds: [String] = []
            var effects: [StockLotEffect] = []
            for (index, item) in items.enumerated() {
                var dose = stampCaptureOffsetIfMissing(item.doseEvent, zone)
                dose.scheduleId = item.scheduleId
                dose.sourceKind = .schedule
                dose.externalRefId = try dayKey(db, item.slotKey, atSec: dose.takenAtEpochSec)
                let captured = try capture(db, dose.id)
                let isRetake = captured?.isUndoneSlot(item.slotKey) == true
                guard captured == nil || isRetake, try doseById(db, dose.id) == nil, try holder(db, of: dose) == nil else { continue }
                effects.append(try saveUnderReceipt(db, dose, index: index, stackCaptureId: stackCaptureId, commitUtcMs: commitUtcMs,
                                                    takenFromVial: item.takenFromVial))
                insertedIds.append(dose.id)
                if isRetake { retakeIds.append(dose.id) }
            }
            let saved = StackConfirmReceipt(
                stackCaptureId: stackCaptureId, requestId: requestId, payloadHash: payloadHash,
                operationId: "confirm:\(stackCaptureId)", expectedGeneration: expectedGeneration,
                insertedDoseIds: insertedIds, retakeDoseIds: retakeIds, stockLotEffects: effects, commitUtcMs: commitUtcMs,
                undoDeadlineUtcMs: commitUtcMs + IntakeCommit.undoWindowMs, status: insertedIds.isEmpty ? "ALREADY_LOGGED" : "COMMITTED")
            guard !insertedIds.isEmpty else { return (saved, false) }
            try writeCommitReceipt(db, saved)
            try finishDoseWrite(db)
            return (saved, true)
        }
        if isNew { noteCommitted() }
        return receipt
    }

    // MARK: One slot, one dose

    public func standing(ofSlot slotKey: String, takenAtSec: Int64, zone: PkZone) throws -> SlotStanding {
        try writer.read { db in try standing(db, ofSlot: slotKey, takenAtSec: takenAtSec, zone: zone) }
    }

    /// `DoseDueSlots.standing` over the journal as `db` sees it now. `editedId` is a dose that is being changed: it is not
    /// evidence against itself.
    private func standing(_ db: Database, ofSlot slotKey: String, takenAtSec: Int64, zone: PkZone, editedId: String? = nil) throws -> SlotStanding {
        let active = try schedules(db).filter(\.active)
        let days = DoseDueSlots.evidenceWindow(DoseDueSlots.day(ofSlot: slotKey, takenAtSec: takenAtSec, zone: zone), zone: zone)
        var evidence: [String: DoseEvent] = [:]
        var read = try doses(db, from: days.lowerBound, through: days.upperBound - 1)
            + ScheduleProgress.titrationDoses(active, withPrefix: { try doses(db, refPrefix: $0) }, taken: { try doses(db, from: $0, through: $1) })
            + [doseByExternalRef(db, slotKey)].compactMap { $0 }
        // One under an old number can have been given a time far from its slot since.
        for schedule in active where slotKey.hasPrefix(DoseDueSlots.slotKey(scheduleId: schedule.id, dayIso: "")) {
            read += try doses(db, refPrefix: DoseDueSlots.slotKey(scheduleId: schedule.id, dayIso: DoseDueSlots.numberPrefix))
        }
        for dose in read where dose.id != editedId { evidence[dose.id] = dose }
        return DoseDueSlots.standing(
            of: slotKey, takenAtSec: takenAtSec, zone: zone, schedules: active,
            doses: evidence.values.sorted(by: doseOrder).map(DoseDueSlots.DoseEvidence.init),
            skippedSlotKeys: DoseDueSlots.skippedSlotKeys(try foodSuppressions(db), schedules: active, zone: zone))
    }

    /// The name a slot has now. A widget or a notification from before an update still sends an old number (`DoseDueSlots.slotDay`),
    /// and nothing is stored under one any more.
    private func dayKey(_ db: Database, _ ref: String, atSec: Int64) throws -> String {
        guard DoseDueSlots.isNumbered(ref) else { return ref }
        let all = try schedules(db)
        let logged = try ScheduleProgress.titrationDoses(all, withPrefix: { try doses(db, refPrefix: $0) }, taken: { try doses(db, from: $0, through: $1) })
        return DoseDueSlots.dayKey(ref, atSec: atSec, schedules: all, doses: logged.map(ScheduleDose.init), zone: zone) ?? ref
    }

    private func underItsDay(_ db: Database, _ dose: DoseEvent) throws -> DoseEvent {
        var named = dose
        named.externalRefId = try dose.externalRefId.map { try dayKey(db, $0, atSec: dose.takenAtEpochSec) }
        return named
    }

    /// The dose that already has the place `dose` is saved for, or nil when that place is free.
    ///
    /// This is how a write tells the same dose again from a second dose on purpose. A dose that names a slot is the dose that was
    /// due, and a slot takes one: when it was filled before this save, by its own dose or by the same amount logged by hand, this
    /// is that dose again. A dose that names no slot is always a dose of its own. What is saved together is judged against the
    /// journal as it was before the save and never against each other, so a due dose and one more of the same are both stored.
    ///
    /// Every write that gives a dose a slot asks this inside its transaction, so of two saves for one slot, from the app and from
    /// the widget, one is stored. A slot that was skipped or is gone is free: the user says that the dose was taken.
    private func holder(_ db: Database, of dose: DoseEvent, editedId: String? = nil) throws -> String? {
        guard let ref = dose.externalRefId, !ref.isKotlinBlank else { return nil }
        guard ref.hasPrefix(DoseDueSlots.slotPrefix) else { return try doseByExternalRef(db, ref).flatMap { $0.id == editedId ? nil : $0.id } }
        guard case .filled(let id) = try standing(db, ofSlot: ref, takenAtSec: dose.takenAtEpochSec, zone: zone, editedId: editedId) else { return nil }
        return id
    }

    /// Refuses `dose` when its slot has its dose.
    private func refuseTakenSlot(_ db: Database, _ dose: DoseEvent, index: Int = 0, editedId: String? = nil) throws {
        if try holder(db, of: dose, editedId: editedId) != nil { throw DoseStackCommitError(index: index, dose, .slotAlreadyLogged) }
    }

    // MARK: Dose notes

    public func insertDoseNote(_ note: DoseSessionNote) throws {
        try writer.write { db in
            let name = try doseById(db, note.doseId).map(UndoOperation.name(of:)) ?? ""
            try writeNote(db, note, try tap(db, .note, isStored(db, .notes, note.id) ? .changed : .added, name: name))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    public func getDoseNotes(_ doseId: String) throws -> [DoseSessionNote] { try writer.read { db in try notes(db, doseId: doseId) } }
    public func listAllDoseNotes() throws -> [DoseSessionNote] { try writer.read { db in try notes(db, doseId: nil) } }

    public func deleteDoseNote(_ noteId: String) throws -> Bool {
        let removed = try writer.write { db -> Bool in
            guard let note = try toDelete(db, .notes, noteId) else { return false }
            let name = try doseById(db, note.text("dose_id") ?? "").map(UndoOperation.name(of:)) ?? ""
            try delete(db, .notes, noteId, try tap(db, .note, .deleted, name: name))
            try bumpJournalRevision(db)
            return true
        }
        if removed { noteCommitted() }
        return removed
    }

    // MARK: Dose queries

    public func dosesForWindow(startEpochSec: Int64, endEpochSec: Int64) throws -> [DoseEvent] {
        try writer.read { db in try doses(db, from: startEpochSec, through: endEpochSec) }
    }

    private func doses(_ db: Database, from start: Int64, through end: Int64) throws -> [DoseEvent] {
        try doses(db, "SELECT payload FROM \(S.tableDoses) WHERE takenAt >= ? AND takenAt <= ? ORDER BY takenAt ASC, id ASC", [start, end])
    }

    public func dosesForWindowWithLookback(startEpochSec: Int64, endEpochSec: Int64, maxHalfLifeHours: Double) throws -> [DoseEvent] {
        try defaultDosesForWindowWithLookback(startEpochSec: startEpochSec, endEpochSec: endEpochSec, maxHalfLifeHours: maxHalfLifeHours)
    }

    public func hasDoses() throws -> Bool {
        try writer.read { db in
            try Bool.fetchOne(db, sql: "SELECT EXISTS(SELECT 1 FROM \(S.tableDoses))") ?? false
        }
    }

    public func listAllDoses() throws -> [DoseEvent] {
        try writer.read { db in try doses(db, "SELECT payload FROM \(S.tableDoses) ORDER BY takenAt ASC, id ASC") }
    }

    public func siteUses(nowEpochSec: Int64) throws -> [SiteUse] {
        let injected = Route.allCases.filter(InjectionSiteRotationAdvisor.requiresRotation).map { "'\($0.rawValue)'" }.joined(separator: ", ")
        let taken = try writer.read { db in
            try doses(db, "SELECT payload FROM \(S.tableDoses) WHERE takenAt <= ? AND (injection_site IS NOT NULL OR route IN (\(injected))) " +
                      "ORDER BY takenAt ASC, id ASC", [nowEpochSec])
        }
        return SiteUse.of(taken, zone: zone)
    }

    public func dosesWithExternalRefPrefix(_ prefix: String) throws -> [DoseEvent] {
        try writer.read { db in try doses(db, refPrefix: prefix) }
    }

    private func doses(_ db: Database, refPrefix prefix: String) throws -> [DoseEvent] {
        try pkRequire(!prefix.isEmpty, "Failed requirement.")
        // [prefix, prefix with its last UTF-16 unit + 1) on idx_doses_external_ref: every ref that starts with prefix.
        var units = Array(prefix.utf16)
        units[units.count - 1] &+= 1
        return try doses(db, "SELECT payload FROM \(S.tableDoses) WHERE external_ref_id >= ? AND external_ref_id < ? ORDER BY takenAt ASC, id ASC",
                         [prefix, String(decoding: units, as: UTF16.self)])
    }

    /// Every dose for a CSV file, as it is stored. One that cannot be read has what its own columns still say.
    public func doseExportPayloads() throws -> [String] {
        try writer.read { db in
            try Row.fetchAll(db, sql: "SELECT payload, rowid FROM \(S.tableDoses) ORDER BY takenAt ASC, id ASC").map { row in
                let stored = try dose(row, in: db)
                return try stored.unreadable == nil ? SqlCell.text(row, 0) ?? "" : BiohackJsonCodec.encodeDose(stored)
            }
        }
    }

    public func recentDoses(limit: Int) throws -> [DoseEvent] {
        let safeLimit = max(limit, 0)
        if safeLimit == 0 { return [] }
        return try writer.read { db in
            try doses(db, "SELECT payload FROM \(S.tableDoses) ORDER BY takenAt DESC, id DESC LIMIT ?", [safeLimit])
        }
    }

    // MARK: Schedules

    /// Without those that cannot be read, as every list of the journal (`rows`). What is due comes from `readableSchedules`.
    public func listSchedules() throws -> [DoseSchedule] { try writer.read(schedules) }

    /// Every schedule that can be read, on the days its user lives by (`withItsDays`).
    private func schedules(_ db: Database) throws -> [DoseSchedule] { try readableSchedules(db).schedules }

    /// The schedules that can be read, and the ids of those that cannot. A page names these, because a dose of theirs may be due.
    public func readableSchedules() throws -> (schedules: [DoseSchedule], unreadable: [String]) {
        try writer.read { db in try readableSchedules(db) }
    }

    private func readableSchedules(_ db: Database) throws -> (schedules: [DoseSchedule], unreadable: [String]) {
        var readable: [DoseSchedule] = [], unreadable: [String] = []
        for stored in try Self.storedSchedules(db) {
            if let schedule = try? stored.schedule.get() {
                readable.append(try Self.withItsDays(db, schedule, phone: opContext.knownZone))
            } else {
                if unreadableSchedules.insert(stored.id).inserted {
                    CoreAnalysis.PassLog.append("biohack: schedule \(stored.id) cannot be read. It is kept as it is, and counted as left out")
                }
                unreadable.append(stored.id)
            }
        }
        try syncPauseBook(db, schedules: readable)
        return (readable, unreadable)
    }

    /// Recorded or derived pause windows `[fromDay, untilDay)` per schedule id (`PROGRAMS-022`).
    func schedulePauseSpans() throws -> [String: [SchedulePauseSpan]] {
        try writer.read { db in
            let readable = try readableSchedules(db).schedules
            return try pauseSpans(db, for: readable)
        }
    }

    /// Store-owned adherence calendar evaluation that preserves pre-pause days of paused programs (`PROGRAMS-022`) and reports
    /// unreadable schedules together with left-out journal rows (`DROP-1`).
    package func adherenceCalendar(fromDayIso: String, toDayIso: String, nowEpochSec: Int64, zone: PkZone? = nil,
                                  only: Set<String>? = nil) throws -> AdherenceCalendarRead {
        let zone = zone ?? self.zone
        guard let from = PkLocalDate(iso: fromDayIso), let to = PkLocalDate(iso: toDayIso) else {
            throw PkInvalidArgument("fromDayIso and toDayIso must be YYYY-MM-DD")
        }
        struct CalendarReadSnapshot: Sendable {
            let schedules: [DoseSchedule]
            let unreadable: [String]
            let leftOut: Int
            let suppressions: [PkFoodSuppression]
        }
        let snapshot = try writer.read { db in
            let read = try self.readableSchedules(db)
            return CalendarReadSnapshot(schedules: read.schedules, unreadable: read.unreadable,
                                        leftOut: try self.leftOutRows(db), suppressions: try self.foodSuppressions(db))
        }
        let doses = try slotDoses(snapshot.schedules, from: from, to: to, nowSec: nowEpochSec, zone: zone)
        let skipped = DoseDueSlots.skippedSlotKeys(snapshot.suppressions, schedules: snapshot.schedules, zone: zone)
        let todayIso = DoseDueSlots.logicalDay(nowSec: nowEpochSec, zone: zone).description
        let summary = try AdherenceCalendarEvaluator.evaluate(
            schedules: snapshot.schedules, doses: doses, fromDayIso: fromDayIso, toDayIso: toDayIso,
            todayIso: todayIso, nowEpochSec: nowEpochSec, zone: zone, skippedSlotKeys: skipped, only: only)
        return AdherenceCalendarRead(summary: summary, unreadableSchedules: snapshot.unreadable, leftOutRows: snapshot.leftOut)
    }

    private func fallbackPausedFromDay(_ db: Database, for schedule: DoseSchedule,
                                       priorProgram: ProgramRecord? = nil) throws -> PkLocalDate {
        let firstDay = ScheduleProgress(schedule: schedule, zone: zone).firstDay
        let prog: ProgramRecord?
        if let priorProgram {
            prog = priorProgram
        } else if let pid = schedule.programId {
            prog = try? program(db, pid)
        } else {
            prog = nil
        }
        if let prog, !prog.active, prog.updatedAtEpochSec > prog.createdAtEpochSec {
            let pZone = (!prog.timezoneId.isKotlinBlank && prog.timezoneId != "UTC")
                ? (PkZone.identifier(prog.timezoneId) ?? zone)
                : zone
            let derived = Self.pauseDay(atEpochSec: prog.updatedAtEpochSec, explicitProgramTimestamp: true, zone: pZone)
            return max(firstDay, derived)
        }
        return firstDay
    }

    private func pauseSpans(_ db: Database, for schedules: [DoseSchedule]) throws -> [String: [SchedulePauseSpan]] {
        let marks = try foodSuppressions(db)
        var byId: [String: [SchedulePauseSpan]] = [:]
        for mark in marks {
            if let parsed = Self.parsePauseMark(mark) {
                byId[parsed.scheduleId, default: []].append(parsed.span)
            }
        }
        for id in byId.keys {
            byId[id]?.sort { $0.fromDay < $1.fromDay }
        }
        for schedule in schedules where !schedule.active && (byId[schedule.id]?.isEmpty ?? true) {
            let fromDay = try fallbackPausedFromDay(db, for: schedule)
            byId[schedule.id] = [SchedulePauseSpan(fromDay: fromDay, untilDay: nil)]
        }
        return byId
    }

    private func syncPauseBook(_ db: Database, schedules: [DoseSchedule]) throws {
        let spansBySchedule = try pauseSpans(db, for: schedules)
        var entries: [SchedulePauseBook.Key: SchedulePauseBook.Entry] = [:]
        for schedule in schedules {
            guard let spans = spansBySchedule[schedule.id], !spans.isEmpty else { continue }
            let doseIds = Set(try String.fetchAll(db, sql: "SELECT id FROM \(S.tableDoses) WHERE schedule_id = ?", arguments: [schedule.id]))
            entries[SchedulePauseBook.Key(schedule)] = SchedulePauseBook.Entry(spans: spans, doseIds: doseIds)
        }
        SchedulePauseBook.shared.setStore(pauseBookId, entries: entries)
    }

    /// A stored schedule with its first day, day one of its cycle and its minutes.
    ///
    /// Every save of this build stores the first day (`BiohackStoreValidation.dated`). So a stored schedule without one was made by a
    /// build before 23 December 2026, on this phone or in a backup of one. It has the days that build gave it, and never those of
    /// a schedule that is made now. The user has lived by them, whether they are written down yet or not.
    ///
    /// While no zone is known it is left as it is: a call that gives none decides no day, and a day read in UTC could be written back. When
    /// nobody knows where it was made, it is read on the phone's clock, as those builds did, and that is never written down
    /// (`firstDaysNotKnown`).
    private static func withItsDays(_ db: Database, _ stored: DoseSchedule, phone: PkZone?) throws -> DoseSchedule {
        guard stored.startDayIso == nil, let phone else { return stored }
        if let made = try zoneItWasMadeIn(db, stored, phone: phone) { return BiohackStoreValidation.settledAsBefore(stored, zone: made) }
        var read = BiohackStoreValidation.settledAsBefore(stored, zone: phone)
        read.isFirstDayKnown = false
        return read
    }

    public func firstDaysNotKnown() throws -> Set<String> {
        try writer.read { db in
            Set(try Self.storedSchedules(db).compactMap { stored -> String? in
                guard let schedule = try? stored.schedule.get() else { return nil }
                return try Self.withItsDays(db, schedule, phone: zone).isFirstDayKnown ? nil : stored.id
            })
        }
    }

    /// The zone in which a schedule without a first day started. It has only the moment, and which day and time that was is known only
    /// in the zone it was made in. That is the zone of its program, unless that is the UTC an older build wrote when it knew none;
    /// else the one that more than half of the doses nearest its start were logged in. Fewer than four doses say nothing, because they can
    /// all be from one trip, and a dose that cannot be read or has no time zone speaks for none. Nil when neither says. The phone's zone
    /// is no answer: the phone can be anywhere.
    ///
    /// A dose says how far from UTC its clock was. When the phone's zone was that far too, they are taken for one place, so that the
    /// doses of summer and winter count together. That can be wrong about a clock change, so the answer has to have the offset at the
    /// start that the dose nearest the start has.
    private static func zoneItWasMadeIn(_ db: Database, _ schedule: DoseSchedule, phone: PkZone) throws -> PkZone? {
        let named = try String.fetchOne(db, sql: "SELECT timezone_id FROM \(S.tablePrograms) WHERE id = ?", arguments: [schedule.programId])
        if let named, !named.isKotlinBlank, named != "UTC", let zone = PkZone.identifier(named) { return zone }
        let doses = try Row.fetchAll(db, sql: "SELECT takenAt, payload FROM \(S.tableDoses) WHERE schedule_id = ? ORDER BY ABS(takenAt - ?), id LIMIT 30",
                                     arguments: [schedule.id, schedule.startEpochSec])
        var votes: [(zone: PkZone, count: Int)] = [], nearest: Int?
        for dose in doses {
            guard let offset = readDose(SqlCell.text(dose, 1))?.clockOffsetSec else { continue }
            nearest = nearest ?? offset
            let zone = phone.offsetSec(atEpoch: SqlCell.int64(dose, 0)) == offset ? phone : .fixed(offsetSec: offset)
            if let place = votes.firstIndex(where: { $0.zone == zone }) { votes[place].count += 1 } else { votes.append((zone, 1)) }
        }
        guard votes.reduce(0, { $0 + $1.count }) >= fewestDosesForAZone, let zone = votes.first(where: { $0.count * 2 > doses.count })?.zone,
              zone.offsetSec(atEpoch: schedule.startEpochSec) == nearest else { return nil }
        return zone
    }

    private static let fewestDosesForAZone = 4

    /// Every stored schedule as it is in the file, or what is wrong with it.
    private static func storedSchedules(_ db: Database) throws -> [(id: String, schedule: Result<DoseSchedule, any Error>)] {
        var rowsBySchedule: [String: [Row]] = [:]
        for r in try Row.fetchAll(db, sql: """
            SELECT schedule_id, step_index, dose_amount, dose_unit, interval_hours, duration_days, label,
                   route, formulation, target_local_min, step_kind
            FROM \(S.tableScheduleSteps) ORDER BY schedule_id ASC, step_index ASC
            """) { rowsBySchedule[SqlCell.text(r, 0) ?? "", default: []].append(r) }
        func step(_ r: Row) throws -> TitrationStep {
            let routeRaw = SqlCell.isNull(r, 7) ? nil : SqlCell.text(r, 7)
            let formRaw = SqlCell.isNull(r, 8) ? nil : SqlCell.text(r, 8)
            let kindRaw = SqlCell.isNull(r, 10) ? nil : SqlCell.text(r, 10)
            let step = TitrationStep(
                stepIndex: SqlCell.int(r, 1),
                doseQuantity: DoseQuantity(SqlCell.double(r, 2), try BiohackJsonCodec.parseStoredDoseUnit(SqlCell.text(r, 3))),
                intervalHours: SqlCell.double(r, 4), durationDays: SqlCell.int(r, 5), label: SqlCell.text(r, 6) ?? "",
                route: routeRaw.map { Route.fromCodeOrDefault($0) },
                formulation: formRaw.map { BiohackJsonCodec.parseEnumOrDefault($0, Formulation.immediateRelease) },
                targetLocalMin: SqlCell.isNull(r, 9) ? nil : SqlCell.int(r, 9),
                stepKind: kindRaw.map { BiohackJsonCodec.parseEnumOrDefault($0, ScheduleStepKind.active) } ?? .active)
            try step.validate()  // Kotlin `TitrationStep.init` (D34 B1/B4)
            return step
        }
        return try Row.fetchAll(db, sql: "SELECT id, payload FROM \(S.tableDoseSchedules) ORDER BY id ASC").map { r -> (id: String, schedule: Result<DoseSchedule, any Error>) in
            let id = SqlCell.text(r, 0) ?? ""
            return (id, Result { () throws -> DoseSchedule in
                var decoded = try BiohackJsonCodec.decodeSchedule(SqlCell.text(r, 1) ?? "")
                if let relational = rowsBySchedule[id], !relational.isEmpty { decoded.steps = try relational.map(step) }
                return decoded
            })
        }
    }

    public func activeSchedules() throws -> [DoseSchedule] { try listSchedules().filter(\.active) }

    public func upsertSchedule(_ schedule: DoseSchedule) throws { try upsertSchedule(schedule, unsaid: []) }

    /// `unsaid` is what the form it comes from could not say (`BiohackJsonCodec.decodeScheduleFromForm`).
    public func upsertSchedule(_ schedule: DoseSchedule, unsaid: Set<ScheduleField>) throws {
        try writer.write { db in
            try pkRequire(isReadable(db, .schedules, schedule.id), Self.cannotReadWhatIsThere, forTheUser: true)
            let stored = try schedules(db).first { $0.id == schedule.id }
            let whole = BiohackStoreValidation.withUnsaid(schedule, stored: stored, unsaid: unsaid, zone: zone)
            let validated = try BiohackStoreValidation.validateSchedule(BiohackStoreValidation.dated(whole, stored: stored, zone: zone),
                                                                        customCompounds: customCompounds(db))
            try writeSchedule(db, validated, try tap(db, .program, stored == nil ? .added : .changed, name: compoundName(db, validated.compoundId)))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    /// `upsertScheduleLocked`: the schedule row plus its relational steps and any pause/resume mark transition (`PROGRAMS-022`).
    /// Days that were only worked out on this phone's clock are not written (`BiohackStoreValidation.withoutGuesses`).
    private func writeSchedule(_ db: Database, _ validated: DoseSchedule, _ operation: UndoOperation?,
                               pausedAtEpochSec: Int64? = nil, explicitProgramTimestamp: Bool = false,
                               priorProgram: ProgramRecord? = nil) throws {
        let previousActive = try Int.fetchOne(db, sql: "SELECT active FROM \(S.tableDoseSchedules) WHERE id = ? LIMIT 1",
                                              arguments: [validated.id]).map { $0 != 0 }
        var written = validated
        if !validated.isFirstDayKnown, let file = try Self.storedSchedules(db).first(where: { $0.id == validated.id })?.schedule.get(), file.startDayIso == nil {
            written = BiohackStoreValidation.withoutGuesses(validated, file: file, zone: zone)
        }
        try change(db, .schedules, validated.id, operation) { try Self.replaceSchedule(db, written) }
        try recordPauseTransition(db, previousActive: previousActive, validated: validated, operation,
                                  pausedAtEpochSec: pausedAtEpochSec, explicitProgramTimestamp: explicitProgramTimestamp,
                                  priorProgram: priorProgram)
        _ = try readableSchedules(db)
    }

    private func recordPauseTransition(_ db: Database, previousActive: Bool?, validated: DoseSchedule,
                                       _ operation: UndoOperation?, pausedAtEpochSec: Int64?,
                                       explicitProgramTimestamp: Bool, priorProgram: ProgramRecord?) throws {
        // Vault/restore writes (`operation == nil`) import `pk_food_suppressions` verbatim and must never synthesize extra rows.
        guard let operation else { return }
        let existing = try foodSuppressions(db).compactMap { mark -> (mark: PkFoodSuppression, span: SchedulePauseSpan)? in
            guard let parsed = Self.parsePauseMark(mark), parsed.scheduleId == validated.id else { return nil }
            return (mark, parsed.span)
        }
        let firstDay = ScheduleProgress(schedule: validated, zone: zone).firstDay
        let atSec = pausedAtEpochSec ?? clock()
        let transitionDay = Self.pauseDay(atEpochSec: atSec, explicitProgramTimestamp: explicitProgramTimestamp, zone: zone)

        if previousActive == nil && !validated.active {
            try suppress(db, Self.pauseMarkKey(scheduleId: validated.id, fromDay: firstDay), "open", atSec, operation)
        } else if previousActive == true && !validated.active {
            var pDay = max(firstDay, transitionDay)
            if !explicitProgramTimestamp,
               try doseByExternalRef(db, DoseDueSlots.slotKey(scheduleId: validated.id, dayIso: pDay.description)) != nil {
                pDay = pDay.plusDays(1)
            }
            for entry in existing where entry.mark.reason == "open" || entry.span.fromDay >= pDay {
                if entry.span.fromDay < pDay && entry.mark.reason == "open" {
                    pDay = entry.span.fromDay
                } else if entry.span.fromDay > pDay {
                    _ = try UndoLog.delete(db, .marks, entry.mark.externalRefId, operation)
                }
            }
            try suppress(db, Self.pauseMarkKey(scheduleId: validated.id, fromDay: pDay), "open", atSec, operation)
        } else if previousActive == false && validated.active {
            let rDay = transitionDay
            let openEntries = existing.filter { $0.mark.reason == "open" }
            if openEntries.isEmpty && existing.isEmpty {
                let legacyFrom = try fallbackPausedFromDay(db, for: validated, priorProgram: priorProgram)
                if rDay > legacyFrom {
                    try suppress(db, Self.pauseMarkKey(scheduleId: validated.id, fromDay: legacyFrom),
                                 "until:\(rDay.description)", atSec, operation)
                }
            } else {
                for entry in openEntries {
                    if rDay <= entry.span.fromDay {
                        _ = try UndoLog.delete(db, .marks, entry.mark.externalRefId, operation)
                    } else {
                        try suppress(db, entry.mark.externalRefId, "until:\(rDay.description)", atSec, operation)
                    }
                }
            }
        }
    }

    /// Programs whose first day is known and not written. Read after `settleSchedules`, so a failure there is heard. One whose first day
    /// nobody knows is no failure (`firstDaysNotKnown`).
    static func unsettledScheduleCount(_ db: Database, phone: PkZone) throws -> Int {
        try storedSchedules(db).compactMap { try? $0.schedule.get() }.filter { $0.startDayIso == nil }
            .count { try zoneItWasMadeIn(db, $0, phone: phone) != nil }
    }

    /// Writes the first day, day one of the cycle and the minutes into every schedule from before 23 December 2026, once: an update
    /// moves no day of a program that exists. What it writes is what every read says already (`withItsDays`). So when it fails, on
    /// a full phone or while the widget holds the file, no day moves, and the next open writes it.
    ///
    /// It runs at every open that knows a zone, right after the version step, also for a backup of an older build. A schedule
    /// that has its day is left alone. It adds these and changes nothing else, so it is no tap and has no Undo.
    private static func settleSchedules(_ db: Database, phone: PkZone) throws {
        // Not one that nobody knows the zone of. A guess that is stored would be read as a fact from then on.
        func unsettled() throws -> [DoseSchedule] {
            try storedSchedules(db).compactMap { try? $0.schedule.get() }.filter { $0.startDayIso == nil }.compactMap { schedule in
                try zoneItWasMadeIn(db, schedule, phone: phone).map { BiohackStoreValidation.settledAsBefore(schedule, zone: $0) }
            }
        }
        guard try !unsettled().isEmpty else { return }
        try db.inTransaction(.immediate) {
            for schedule in try unsettled() { try replaceSchedule(db, schedule) }
            return .commit
        }
    }

    /// Pauses or resumes a schedule and changes nothing else of it. A first day that nobody knows is not written by the way.
    /// Stops a schedule at `end`, and never before it started: a dose that was already taken is still of it.
    private func endSchedule(_ db: Database, _ id: String, at end: Int64, _ operation: UndoOperation?) throws {
        guard var schedule = try Self.storedSchedules(db).first(where: { $0.id == id })?.schedule.get() else { return }
        if schedule.startDayIso == nil, let made = try Self.zoneItWasMadeIn(db, schedule, phone: zone) {
            schedule = BiohackStoreValidation.settledAsBefore(schedule, zone: made)
        }
        var stopped = schedule
        stopped.endEpochSec = max(end, schedule.startEpochSec)
        /// A schedule's last day is a whole day (`PkHorizonEngine.lastDay`), so a dose later today would still fall.
        func falls(after: Int64) -> Bool {
            guard let last = PkHorizonEngine.lastDay(of: stopped, zone: zone) else { return false }
            return DoseDueSlots.times(of: stopped, from: last, to: last, zone: zone).contains { $0.atSec > after }
        }
        if falls(after: end), let endsAt = stopped.endEpochSec, endsAt - 86_400 >= stopped.startEpochSec {
            stopped.endEpochSec = endsAt - 86_400
        }
        // One that is ended before its first dose has no day to step back to, and offers nothing at all.
        if falls(after: end) { stopped.active = false }
        try writeSchedule(db, stopped, operation)
    }

    private func switchSchedule(_ db: Database, _ id: String, to active: Bool, _ operation: UndoOperation?,
                                priorProgram: ProgramRecord? = nil) throws {
        guard var schedule = try Self.storedSchedules(db).first(where: { $0.id == id })?.schedule.get() else { return }
        if schedule.startDayIso == nil, let made = try Self.zoneItWasMadeIn(db, schedule, phone: zone) {
            schedule = BiohackStoreValidation.settledAsBefore(schedule, zone: made)
        }
        schedule.active = active
        try writeSchedule(db, schedule, operation, priorProgram: priorProgram)
    }

    private static func replaceSchedule(_ db: Database, _ validated: DoseSchedule) throws {
        try db.execute(sql: """
            INSERT OR REPLACE INTO \(S.tableDoseSchedules)
            (id, compound_id, start_epoch_sec, active, route, formulation, note, payload,
             program_id, stack_recipe_id, trial_id, end_epoch_sec, cycle_on_days, cycle_off_days,
             cycle_anchor_day_iso, step_advance_mode, rotate_injection_sites)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            arguments: [validated.id, validated.compoundId, validated.startEpochSec, validated.active ? 1 : 0,
                        validated.route.rawValue, validated.formulation.rawValue, validated.note,
                        try BiohackJsonCodec.encodeSchedule(validated),
                        validated.programId, validated.stackRecipeId, validated.trialId, validated.endEpochSec,
                        validated.cycleOnDays, validated.cycleOffDays, validated.cycleAnchorDayIso,
                        validated.stepAdvanceMode.rawValue, validated.rotateInjectionSites ? 1 : 0])
        try db.execute(sql: "DELETE FROM \(S.tableScheduleSteps) WHERE schedule_id = ?", arguments: [validated.id])
        for step in BiohackJsonCodec.sortedSteps(validated.steps) {
            try db.execute(sql: """
                INSERT OR REPLACE INTO \(S.tableScheduleSteps)
                (schedule_id, step_index, dose_amount, dose_unit, interval_hours, duration_days, label,
                 route, formulation, target_local_min, step_kind)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                arguments: [validated.id, step.stepIndex, step.doseQuantity.amount, step.doseQuantity.unit.rawValue,
                            step.intervalHours, step.durationDays, step.label,
                            step.route?.rawValue, step.formulation?.rawValue, step.targetLocalMin, step.stepKind.rawValue])
        }
    }

    public func deleteSchedule(_ id: String) throws -> Bool {
        let removed = try writer.write { db -> Bool in
            guard let schedule = try toDelete(db, .schedules, id) else { return false }
            let operation = try tap(db, .program, .deleted, name: compoundName(db, schedule.text("compound_id") ?? ""),
                                    counts: ["loggedDoses": loggedDoses(db, where: "schedule_id = ?", [id])])
            try removeSchedules(db, [id], operation)
            try bumpJournalRevision(db)
            return true
        }
        if removed { noteCommitted() }
        return removed
    }

    /// Takes schedules away with their steps and the marks on their slots. A program goes with the last of its schedules: with
    /// nothing in it, it would stay in the list for good (PROGRAMS-023).
    private func removeSchedules(_ db: Database, _ ids: [String], _ operation: UndoOperation?) throws {
        var programs = Set<String>()
        for id in ids {
            if let program = try UndoLog.record(db, .schedules, id)?.text("program_id") { programs.insert(program) }
            try delete(db, .schedules, id, operation)
        }
        let marks = try String.fetchAll(db, sql: "SELECT external_ref_id FROM \(S.tableFoodSuppressions) ORDER BY external_ref_id")
        for mark in marks where Self.slot(of: mark).map({ ids.contains($0.scheduleId) }) == true
            || Self.pauseScheduleId(of: mark).map(ids.contains) == true {
            try delete(db, .marks, mark, operation)
        }
        for program in programs.sorted() {
            let isEmpty = try Row.fetchOne(db, sql: "SELECT 1 FROM \(S.tableDoseSchedules) WHERE program_id = ? LIMIT 1", arguments: [program]) == nil
            if isEmpty { try delete(db, .programs, program, operation) }
        }
        _ = try readableSchedules(db)
    }

    // MARK: Custom compounds and overrides

    public func listCustomCompounds() throws -> [PkCompoundSpec] { try writer.read(customCompounds) }

    public func addCompound(_ new: NewCompound) throws -> CompoundAdded {
        let compound = try new.spec()
        let (answer, isWritten) = try writer.write { db -> (CompoundAdded, Bool) in
            let own = try customCompounds(db), deleted = try deletedCompounds(db)
            try pkRequire(deleted[compound.id] == nil, "This compound was deleted. Add it again as a new one.", forTheUser: true)
            if let saved = own.first(where: { $0.id == compound.id }) {
                // A form that is used for a second compound must not write over its first.
                try pkRequire(saved == compound, "This form has already added \(saved.name). Open it again to add another.", forTheUser: true)
                return (.added(saved), false)
            }
            let known = own.filter { deleted[$0.id] == nil } + PkCompoundCatalog.all
            if let there = known.first(where: { $0.goes(by: compound.name) }) { return (.exists(there), false) }
            try writeCustomCompound(db, compound, try tap(db, .compound, .added, name: compound.name))
            try finishDoseWrite(db)
            return (.added(compound), true)
        }
        if isWritten { noteCommitted() }
        return answer
    }

    public func upsertCustomCompound(_ spec: PkCompoundSpec) throws {
        try writer.write { db in
            if let saved = try customCompounds(db).first(where: { $0.id == spec.id }) { try refuseAnotherKindOfUnit(db, for: saved, spec) }
            let isThere = try isStored(db, .compounds, spec.id) && !deletedCompounds(db).keys.contains(spec.id)
            try writeCustomCompound(db, spec, try tap(db, .compound, isThere ? .changed : .added, name: spec.name))
            try finishDoseWrite(db)
        }
        noteCommitted()
    }

    /// A compound's doses, programs and vials are all in its own kind of unit, and a mass is never IU. Once one of them names it,
    /// another kind would make every one of them wrong.
    private func refuseAnotherKindOfUnit(_ db: Database, for saved: PkCompoundSpec, _ changed: PkCompoundSpec) throws {
        guard saved.unitFamily != changed.unitFamily else { return }
        for table in [S.tableDoses, S.tableDoseSchedules, S.tableInventoryLots] {
            let isNamed = try Row.fetchOne(db, sql: "SELECT 1 FROM \(table) WHERE LOWER(compound_id) = ? LIMIT 1",
                                           arguments: [BiohackStoreValidation.normalizeCompoundKey(saved.id)]) != nil
            try pkRequire(!isNamed, "\(saved.name) is already used in \(saved.defaultDose.unit.symbol). "
                          + "To measure it in \(changed.defaultDose.unit.symbol), add another compound.", forTheUser: true)
        }
    }

    /// `upsertCustomCompoundLocked`. A compound that was marked deleted is there again.
    private func writeCustomCompound(_ db: Database, _ spec: PkCompoundSpec, _ operation: UndoOperation?) throws {
        let v = try BiohackStoreValidation.validateCustomCompound(spec)
        try change(db, .compounds, v.id, operation) {
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableCustomCompounds) (id, name, category, unit_family, payload) VALUES (?, ?, ?, ?, ?)",
                           arguments: [v.id, v.name, v.category.rawValue, v.unitFamily.rawValue, try BiohackJsonCodec.encodeCustomCompound(v)])
        }
    }

    /// The compounds of the user's own that are marked deleted. `listCustomCompounds` still has them, because every page that
    /// names an old dose or draws its curve reads that list. A picker leaves these out.
    public func deletedCompoundIds() throws -> Set<String> {
        try writer.read { db in Set(try deletedCompounds(db).keys) }
    }

    /// When each was deleted, by id.
    private func deletedCompounds(_ db: Database) throws -> [String: Int64] {
        let rows = try Row.fetchAll(db, sql: "SELECT id, deleted_at_sec FROM \(S.tableCustomCompounds) WHERE deleted_at_sec IS NOT NULL")
        return Dictionary(rows.map { (SqlCell.text($0, 0) ?? "", SqlCell.int64($0, 1)) }, uniquingKeysWith: { first, _ in first })
    }

    private func markCompoundDeleted(_ db: Database, _ id: String, atEpochSec: Int64, _ operation: UndoOperation?) throws {
        try UndoLog.change(db, .compounds, id, operation) {
            try db.execute(sql: "UPDATE \(S.tableCustomCompounds) SET deleted_at_sec = ? WHERE id = ?", arguments: [atEpochSec, id])
        }
    }

    /// Deletes a compound of the user's own, with its programs and its vials. In a program of several compounds only its own
    /// schedule goes. The compound and the vials are marked and not erased, so its logged doses keep their name and their curve.
    /// What nothing names is erased once it can no longer be undone.
    public func deleteCustomCompound(_ id: String) throws -> Bool {
        let removed = try writer.write { db -> Bool in
            guard let compound = try toDelete(db, .compounds, id), compound["deleted_at_sec"].isNull else { return false }
            let schedules = try Row.fetchAll(db, sql: "SELECT id, program_id FROM \(S.tableDoseSchedules) WHERE LOWER(compound_id) = LOWER(?) ORDER BY id",
                                             arguments: [id]).map { (id: SqlCell.text($0, 0) ?? "", program: SqlCell.text($0, 1)) }
            let vials = try lots(db, compoundKey: BiohackStoreValidation.normalizeCompoundKey(id), where: "1 = 1")
            let operation = try tap(db, .compound, .deleted, name: compound.text("name") ?? CompoundName.unknown, counts: [
                "programs": Set(schedules.map { $0.program ?? $0.id }).count, "vials": vials.count,
                "loggedDoses": loggedDoses(db, where: "LOWER(compound_id) = LOWER(?)", [id]),
            ])
            try removeSchedules(db, schedules.map(\.id), operation)
            for vial in vials { try removeVial(db, vial, operation) }
            try markCompoundDeleted(db, id, atEpochSec: clock(), operation)
            try bumpJournalRevision(db)
            return true
        }
        if removed { noteCommitted() }
        return removed
    }

    private static let overrideColumns = "compound_id, override_half_life_hours, note, updated_at"

    private func readOverride(_ r: Row) throws -> PkCompoundOverride {
        try PkCompoundOverride(compoundId: SqlCell.text(r, 0) ?? "", overrideHalfLifeHours: SqlCell.double(r, 1),
                               note: SqlCell.text(r, 2) ?? "", updatedAtEpochSec: SqlCell.int64(r, 3))
    }

    public func listCompoundOverrides() throws -> [PkCompoundOverride] {
        try writer.read { db in
            try rows(db, "SELECT \(Self.overrideColumns) FROM \(S.tableCompoundOverrides) ORDER BY compound_id ASC", [], readOverride)
        }
    }

    public func getCompoundOverride(_ compoundId: String) throws -> PkCompoundOverride? {
        try writer.read { db in
            try Row.fetchOne(db, sql: "SELECT \(Self.overrideColumns) FROM \(S.tableCompoundOverrides) " +
                             "WHERE LOWER(compound_id) = ? LIMIT 1", arguments: [BiohackStoreValidation.normalizeCompoundKey(compoundId)])
                .map(readOverride)
        }
    }

    public func upsertCompoundOverride(_ override: PkCompoundOverride) throws {
        let v = try BiohackStoreValidation.validateAndNormalizeOverride(override, customCompounds: try listCustomCompounds())
        try writer.write { db in
            let act: UndoOperation.Act = try isStored(db, .halfLives, v.compoundId) ? .changed : .added
            try writeOverride(db, v, try tap(db, .halfLife, act, name: compoundName(db, v.compoundId)))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    /// `upsertCompoundOverrideLocked`.
    private func writeOverride(_ db: Database, _ v: PkCompoundOverride, _ operation: UndoOperation?) throws {
        let key = BiohackStoreValidation.normalizeCompoundKey(v.compoundId)
        try change(db, .halfLives, key, operation) {
            // Remove any legacy mixed-case row before inserting the normalized lowercase key.
            try db.execute(sql: "DELETE FROM \(S.tableCompoundOverrides) WHERE LOWER(compound_id) = ?", arguments: [key])
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableCompoundOverrides) (compound_id, override_half_life_hours, note, updated_at) " +
                           "VALUES (?, ?, ?, ?)", arguments: [key, v.overrideHalfLifeHours, v.note, v.updatedAtEpochSec])
        }
    }

    /// The Undo of a changed half-life in the older way, by the phone's own copy. So it is no tap to undo, and the entry of the
    /// change goes.
    public func restoreCompoundOverride(_ id: String, applied: PkCompoundOverride?, previous: PkCompoundOverride?) throws {
        guard try getCompoundOverride(id) == applied && applied != previous else { return }
        let key = BiohackStoreValidation.normalizeCompoundKey(id)
        let restored = try previous.map { try BiohackStoreValidation.validateAndNormalizeOverride($0, customCompounds: try listCustomCompounds()) }
        try writer.write { db in
            if let restored { try writeOverride(db, restored, nil) } else { try delete(db, .halfLives, key, nil) }
            try UndoLog.forget(db, .halfLives, key)
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    public func deleteCompoundOverride(_ compoundId: String) throws -> Bool {
        let key = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        let removed = try writer.write { db -> Bool in
            guard try isStored(db, .halfLives, key) else { return false }
            try delete(db, .halfLives, key, try tap(db, .halfLife, .deleted, name: compoundName(db, key)))
            try bumpJournalRevision(db)
            return true
        }
        if removed { noteCommitted() }
        return removed
    }

    // MARK: Presets and inventory

    public func listPresets(compoundId: String?) throws -> [PkPreset] { try writer.read { db in try presets(db, compoundId) } }

    public func upsertPreset(_ preset: PkPreset) throws {
        try writer.write { db in
            try writePreset(db, preset, try tap(db, .preset, isStored(db, .presets, preset.id) ? .changed : .added, name: preset.label))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    /// `upsertPresetLocked`.
    private func writePreset(_ db: Database, _ preset: PkPreset, _ operation: UndoOperation?) throws {
        try change(db, .presets, preset.id, operation) {
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tablePresets) (\(Self.presetColumns)) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                           arguments: [preset.id, BiohackStoreValidation.normalizeCompoundKey(preset.compoundId), preset.label, preset.mode.rawValue,
                                       preset.unitStrengthMg, preset.vialMg, preset.diluentMl, preset.defaultCountOrDose, preset.unit.rawValue,
                                       preset.createdAtEpochSec, preset.route?.rawValue, preset.formulation?.rawValue,
                                       preset.reconstitutedAtEpochSec, preset.expiresAtEpochSec, preset.concentrationMgPerMl, preset.activeVialId])
        }
    }

    public func deletePreset(_ id: String) throws -> Bool {
        let removed = try writer.write { db -> Bool in
            guard let preset = try toDelete(db, .presets, id) else { return false }
            try delete(db, .presets, id, try tap(db, .preset, .deleted, name: preset.text("label") ?? ""))
            try bumpJournalRevision(db)
            return true
        }
        if removed { noteCommitted() }
        return removed
    }

    public func listInventory() throws -> [PkInventoryItem] {
        try writer.read { db in
            let compounds = try String.fetchAll(db, sql: "SELECT LOWER(compound_id) FROM \(S.tableInventory) UNION " +
                                                "SELECT LOWER(compound_id) FROM \(S.tableInventoryLots) WHERE deleted_at_sec IS NULL ORDER BY 1")
            return try compounds.compactMap { try supply(db, $0) }
        }
    }

    /// Every count on record, for a backup.
    private func storedCounts() throws -> [PkInventoryItem] {
        try writer.read { db in
            try rows(db, "SELECT \(Self.inventoryColumns) FROM \(S.tableInventory) ORDER BY compound_id ASC", [], readInventory)
        }
    }

    public func getInventory(_ compoundId: String) throws -> PkInventoryItem? { try writer.read { db in try supply(db, compoundId) } }

    public func supplyNotes() throws -> SupplyNotes {
        try writer.read { db in
            var compounds: [String: SupplyNote] = [:], vials: [String: SupplyNote] = [:]
            let notKnown = try rows(db, #"SELECT payload FROM pk_dose_captures WHERE instr(payload, '"takeNotKnown":true') > 0"#) {
                try DoseCaptureRecord.decode(SqlCell.text($0, 0) ?? "")
            }.filter { $0.retirement == nil }
            for record in notKnown {
                if let vial = record.lotBefore?.id { vials[vial] = .mayBeOff }
                // What was typed since is what there was then.
                if let counted = record.stockBefore, !record.counterReplaced, try count(db, counted.compoundId) != nil {
                    compounds[BiohackStoreValidation.normalizeCompoundKey(counted.compoundId)] = .mayBeOff
                }
            }
            // What the open vials hold together is as sure as each of them. One that cannot be read says nothing, and stops no count.
            let open = try rows(db, "SELECT \(Self.lotColumns) FROM \(S.tableInventoryLots) WHERE is_active_draw = 1 AND deleted_at_sec IS NULL", [], readInventoryLot)
            for vial in open where try vials[vial.id] != nil && count(db, vial.compoundId) == nil {
                compounds[BiohackStoreValidation.normalizeCompoundKey(vial.compoundId)] = .mayBeOff
            }
            let customs = try customCompounds(db)
            for counted in try String.fetchAll(db, sql: "SELECT compound_id FROM \(S.tableInventory)").compactMap({ try count(db, $0) }) {
                let compound = BiohackStoreValidation.resolveCompoundSpec(counted.compoundId, customs)
                if try !SupplyUnit.fits(counted.unitLabel, compound: compound, presets: presets(db, counted.compoundId)) {
                    compounds[BiohackStoreValidation.normalizeCompoundKey(counted.compoundId)] = .cannotFollow
                }
            }
            return SupplyNotes(compounds: compounds, vials: vials)
        }
    }

    /// Refuses an amount in a unit that cannot measure the compound: no dose would ever take anything off it. One that is stored so already
    /// stays and says what it is (`SupplyNote.cannotFollow`), and when it is low can still be changed. A new amount has to come in a unit
    /// that fits.
    private func checkCountUnit(_ db: Database, _ item: PkInventoryItem, stored: PkInventoryItem?) throws {
        if let stored, stored.unitLabel.kotlinTrimmed.equalsIgnoreCase(item.unitLabel.kotlinTrimmed),
           stored.remainingAmount == item.remainingAmount { return }
        guard let compound = BiohackStoreValidation.resolveCompoundSpec(item.compoundId, try customCompounds(db)),
              try !SupplyUnit.fits(item.unitLabel, compound: compound, presets: presets(db, item.compoundId)) else { return }
        let own = compound.defaultDose.unit.symbol
        throw PkInvalidArgument("\(compound.name) is measured in \(own), so a count in \(item.unitLabel.kotlinTrimmed) cannot follow its doses. "
                                + "Count it in \(own), in doses or in capsules.", forTheUser: true)
    }

    public func upsertInventory(_ item: PkInventoryItem) throws {
        try writer.write { db in
            // It would be saved and never shown.
            if SupplyUnit(item.unitLabel) != .pieces, try inVials(db, item.compoundId) != nil {
                throw PkInvalidArgument("The vials of \(try compoundName(db, item.compoundId)) say how much is left in them. " +
                                        "Only capsules, tablets or pens are counted beside them.", forTheUser: true)
            }
            let saved = try storedCount(db, item.compoundId)
            let isNew = try count(db, item.compoundId) == nil
            try checkCountUnit(db, item, stored: isNew ? nil : saved)
            let operation = try tap(db, .supply, isNew ? .added : .changed, name: compoundName(db, item.compoundId))
            if saved != item { try invalidateStock(db, item.compoundId, operation) }
            try upsertInventoryRow(db, item, operation)
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    public func deleteInventory(_ compoundId: String) throws -> Bool {
        let key = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        let removed = try writer.write { db -> Bool in
            guard try count(db, key) != nil else { return false }
            let operation = try tap(db, .supply, .deleted, name: compoundName(db, key))
            try invalidateStock(db, key, operation)
            try delete(db, .counters, key, operation)
            try bumpJournalRevision(db)
            return true
        }
        if removed { noteCommitted() }
        return removed
    }

    // MARK: Trials and evidence

    public func listTrials() throws -> [TrialRecord] {
        try writer.read { db in try payloads(db, S.tableTrials, orderBy: "updatedAt DESC", BiohackJsonCodec.decodeTrial) }
    }

    public func activeTrial() throws -> TrialRecord? { try listTrials().first { $0.state.isActiveTrial } }

    private func writeEvidence(_ db: Database, _ entry: EvidenceEntry, _ operation: UndoOperation?) throws {
        try change(db, .evidence, entry.evidenceId, operation) {
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableEvidence) (id, auditedAt, payload) VALUES (?, ?, ?)",
                           arguments: [entry.evidenceId, entry.auditedAtEpochSec, try BiohackJsonCodec.encodeEvidence(entry)])
        }
    }

    /// A new trial has its dose in a unit that can measure its compound: 2000 IU of vitamin D3 are not 2000 mg. One that is stored goes on
    /// as it is.
    private func checkTrialUnit(_ db: Database, _ trial: TrialRecord) throws {
        let plan = trial.protocolSpec
        // Without a dose there is no unit to check.
        guard plan.dose != nil, try !isStored(db, .trials, plan.trialId) else { return }
        let customs = try customCompounds(db)
        var compounds = plan.compoundIds.compactMap { BiohackStoreValidation.resolveCompoundSpec($0, customs) }
        if compounds.isEmpty {
            // The form gives the compound by its name.
            compounds = [BiohackStoreValidation.resolveCompoundSpec(plan.compound, customs)
                ?? (customs + PkCompoundCatalog.all).first { $0.goes(by: plan.compound) }].compactMap { $0 }
        }
        guard let compound = compounds.first, !compounds.contains(where: { $0.unitFamily == plan.doseUnit.family }) else { return }
        throw PkInvalidArgument("\(compound.name) is measured in \(compound.defaultDose.unit.symbol), so its dose in this experiment has to be too.",
                                forTheUser: true)
    }

    public enum TrialChange: Sendable {
        case insert(replacing: String?)
        case update
    }

    public enum TrialConflict: Error { case stale }

    /// Compare and commit under SQLite's immediate writer transaction, including across
    /// independent handles. The undo operation spans both records and any embedded evidence.
    public func commitTrial(_ trial: TrialRecord, change: TrialChange, expectedRevision: UInt64,
                            nowSec: Int64) throws -> UInt64 {
        try Task.checkCancellation()
        let revision = try writer.write { db -> UInt64 in
            func revisionInTransaction() throws -> UInt64 {
                let raw = try Int32.fetchOne(db, sql: "PRAGMA application_id") ?? 0
                return UInt64(UInt32(bitPattern: raw))
            }
            guard try revisionInTransaction() == expectedRevision else { throw TrialConflict.stale }
            let id = trial.protocolSpec.trialId
            let trials = try payloads(db, S.tableTrials, orderBy: "id ASC", BiohackJsonCodec.decodeTrial)
            let operation: UndoOperation
            switch change {
            case let .insert(expectedID):
                let evidence = try payloads(db, S.tableEvidence, orderBy: "id ASC", BiohackJsonCodec.decodeEvidence)
                let next = Nof1ProtocolEngine.nextMonotonicIdNumber(trials: trials, evidence: evidence)
                guard next > 0, id == "T-\(next)", trial.protocolSpec.hypothesisId == "H-\(next)",
                      trial.state.isActiveTrial, trial.evidence == nil,
                      try !isStored(db, .trials, id) else { throw TrialConflict.stale }
                try checkTrialUnit(db, trial)
                operation = try tap(db, .trial, .added, name: trial.protocolSpec.compound)
                // A hypothesis may be scheduled alongside a running trial. It only replaces
                // a prior row when the caller explicitly selected that row for supersession.
                if trial.state != .hypothesis || expectedID != nil {
                    let running = trials.filter {
                        $0.state.isActiveTrial && ($0.state != .hypothesis || $0.protocolSpec.trialId == expectedID)
                    }
                    guard running.count <= 1, running.first?.protocolSpec.trialId == expectedID else {
                        throw TrialConflict.stale
                    }
                    if let prior = running.first {
                        let ended = try Nof1ProtocolEngine.supersedeActiveTrial(
                            prior, nowSec: nowSec, replacedByTrialId: id)
                        try writeTrial(db, ended, operation)
                    }
                }
            case .update:
                guard let current = trials.first(where: { $0.protocolSpec.trialId == id }),
                      current.state.isActiveTrial else { throw TrialConflict.stale }
                // A bridge may supply a complete proposed record. Judge a step against the
                // stored evidence and frozen requirements before opening an undo operation.
                if let evidence = trial.evidence {
                    guard evidence.verdict == trial.state,
                          Nof1ProtocolEngine.acceptsVerdict(evidence, for: current),
                          try !isStored(db, .evidence, evidence.evidenceId) else { throw TrialConflict.stale }
                }
                if current.state != trial.state {
                    guard trial.baselineObservations == current.baselineObservations,
                          trial.activeObservations == current.activeObservations,
                          trial.washoutObservations == current.washoutObservations,
                          trial.washoutBreachCount == current.washoutBreachCount else { throw TrialConflict.stale }
                    let permitted = switch trial.state {
                    case .hypothesis: false
                    case .baselineGate: current.state == .hypothesis
                    case .activeStack: current.canAdvanceFromBaseline
                    case .washout: current.canAdvanceFromActive
                    case .verdictAudit: current.canAdvanceFromWashout
                    case .inconclusive where trial.evidence == nil: true // explicit early end
                    case .confirmed, .negative, .confounded, .inconclusive:
                        trial.evidence != nil // checked against the stored audit above
                    }
                    guard permitted else { throw TrialConflict.stale }
                }
                // Advancing a scheduled hypothesis cannot silently start a second running trial.
                if trial.state.isActiveTrial && trial.state != .hypothesis && trials.contains(where: {
                    $0.protocolSpec.trialId != id && $0.state.isActiveTrial && $0.state != .hypothesis
                }) { throw TrialConflict.stale }
                operation = try tap(db, .trial, .changed, name: trial.protocolSpec.compound)
            }
            try Task.checkCancellation()
            try writeTrial(db, trial, operation)
            try bumpJournalRevision(db)
            return try revisionInTransaction()
        }
        noteCommitted()
        return revision
    }

    public func saveTrial(_ trial: TrialRecord) throws {
        try writer.write { db in
            try checkTrialUnit(db, trial)
            let act: UndoOperation.Act = try isStored(db, .trials, trial.protocolSpec.trialId) ? .changed : .added
            try writeTrial(db, trial, try tap(db, .trial, act, name: trial.protocolSpec.compound))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    /// The plan of a trial is frozen when it is made. So a save of one that is stored writes what came of it, and never another plan:
    /// what the phone that saves does not know of the plan stays. A vault that is added brings its own.
    private func writeTrial(_ db: Database, _ trial: TrialRecord, _ operation: UndoOperation?) throws {
        var trial = trial
        if operation != nil, let stored = try payloads(db, S.tableTrials, orderBy: "id ASC", BiohackJsonCodec.decodeTrial)
            .first(where: { $0.protocolSpec.trialId == trial.protocolSpec.trialId }) {
            trial.protocolSpec = stored.protocolSpec
        }
        try change(db, .trials, trial.protocolSpec.trialId, operation) {
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableTrials) (id, updatedAt, payload) VALUES (?, ?, ?)",
                           arguments: [trial.protocolSpec.trialId, trial.transitions.last?.timestampSec ?? trial.protocolSpec.frozenAtEpochSec,
                                       try BiohackJsonCodec.encodeTrial(trial)])
        }
        // A vault brings no finding in the place of one that is here.
        if let e = trial.evidence, try operation != nil || !isStored(db, .evidence, e.evidenceId) { try writeEvidence(db, e, operation) }
    }

    public func listEvidence() throws -> [EvidenceEntry] {
        try writer.read { db in try payloads(db, S.tableEvidence, orderBy: "auditedAt DESC", BiohackJsonCodec.decodeEvidence) }
    }

    public func saveEvidence(_ entry: EvidenceEntry) throws {
        try writer.write { db in
            let act: UndoOperation.Act = try isStored(db, .evidence, entry.evidenceId) ? .changed : .added
            try writeEvidence(db, entry, try tap(db, .finding, act, name: entry.compound))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    // MARK: Metabolic, sailing, biomarkers

    public func metabolicLog(_ date: String) throws -> MetabolicDayLog? {
        try writer.read { db in
            try Row.fetchOne(db, sql: "SELECT payload FROM \(S.tableMetabolic) WHERE id = ?", arguments: [date])
                .map { try BiohackJsonCodec.decodeMetabolic(SqlCell.text($0, 0) ?? "") }
        }
    }

    public func listMetabolicLogs() throws -> [MetabolicDayLog] {
        try writer.read { db in try payloads(db, S.tableMetabolic, orderBy: "id ASC", BiohackJsonCodec.decodeMetabolic) }
    }

    public func saveMetabolicLog(_ log: MetabolicDayLog) throws {
        try writer.write { db in
            try writeDay(db, log, try tap(db, .day, isStored(db, .days, log.date) ? .changed : .added, name: log.date))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    private func writeDay(_ db: Database, _ log: MetabolicDayLog, _ operation: UndoOperation?) throws {
        try change(db, .days, log.date, operation) {
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableMetabolic) (id, payload) VALUES (?, ?)",
                           arguments: [log.date, try BiohackJsonCodec.encodeMetabolic(log)])
        }
    }

    public func listSailingSessions() throws -> [StoredSailingSession] { try writer.read(sailing) }

    private func sailing(_ db: Database) throws -> [StoredSailingSession] {
        try payloads(db, S.tableSailing, orderBy: "startedAt DESC", BiohackJsonCodec.decodeSailing)
    }

    public func saveSailingSession(_ session: StoredSailingSession) throws {
        try writer.write { db in
            try writeSailing(db, session)
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    /// Old sessions, which only a restore and the demo write. No page has a button for one, so there is no tap to undo.
    private func writeSailing(_ db: Database, _ session: StoredSailingSession) throws {
        try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableSailing) (id, startedAt, payload) VALUES (?, ?, ?)",
                       arguments: [session.report.sessionId, session.report.startedAtSec, try BiohackJsonCodec.encodeSailing(session)])
    }

    public func listBiomarkerPanels() throws -> [BiomarkerPanel] {
        try writer.read { db in try payloads(db, S.tableBiomarkers, orderBy: "panelDate ASC", BiohackJsonCodec.decodePanel) }
    }

    public func saveBiomarkerPanel(_ panel: BiomarkerPanel) throws {
        try writer.write { db in
            let act: UndoOperation.Act = try isStored(db, .panels, panel.panelId) ? .changed : .added
            try writePanel(db, panel, try tap(db, .labPanel, act, name: panel.labName))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    private func writePanel(_ db: Database, _ panel: BiomarkerPanel, _ operation: UndoOperation?) throws {
        try change(db, .panels, panel.panelId, operation) {
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableBiomarkers) (id, panelDate, payload) VALUES (?, ?, ?)",
                           arguments: [panel.panelId, panel.date, try BiohackJsonCodec.encodePanel(panel)])
        }
    }

    // MARK: Vault backup

    public func exportBackupJson(nowMs: Int64) throws -> String {
        let (stack, doses, trials, evidence, metabolic, sailing, panels, capturePayloads, rawDoses, twinStates) = try writer.read { db -> (
            [StackCompound], [DoseEvent], [TrialRecord], [EvidenceEntry], [MetabolicDayLog], [StoredSailingSession],
            [BiomarkerPanel], [OrgJsonObject], [String: String], [TwinStateRecord]
        ) in
            let stored = try self.doses(db, "SELECT payload FROM \(S.tableDoses) ORDER BY takenAt ASC, id ASC")
            let readable = stored.filter { $0.unreadable == nil }
            let twins: [TwinStateRecord]
            if (try Bool.fetchOne(db, sql: "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arguments: [S.tableTwinState])) == true {
                twins = try Row.fetchAll(db, sql: """
                    SELECT state_key, schema_version, payload_json, updated_epoch_sec
                    FROM \(S.tableTwinState) ORDER BY state_key ASC
                    """).compactMap { row in
                    guard let key = SqlCell.text(row, 0), let payload = SqlCell.text(row, 2) else { return nil }
                    return TwinStateRecord(stateKey: key, schemaVersion: max(1, SqlCell.int(row, 1)),
                                           payloadJson: payload, updatedEpochSec: SqlCell.int64(row, 3))
                }
            } else {
                twins = []
            }
            return (try self.stack(db),
                    readable,
                    try payloads(db, S.tableTrials, orderBy: "id ASC", BiohackJsonCodec.decodeTrial),
                    try payloads(db, S.tableEvidence, orderBy: "id ASC", BiohackJsonCodec.decodeEvidence),
                    try payloads(db, S.tableMetabolic, orderBy: "id ASC", BiohackJsonCodec.decodeMetabolic),
                    try payloads(db, S.tableSailing, orderBy: "id ASC", BiohackJsonCodec.decodeSailing),
                    try payloads(db, S.tableBiomarkers, orderBy: "panelDate ASC, id ASC", BiohackJsonCodec.decodePanel),
                    // Of a dose that was deleted a backup holds the id, and that it was deleted. No copy goes in at all.
                    try captures(db, compound: nil).map { record in
                        try (record.retirement == nil ? record : record.bare { try rawPayload(db, $0) != nil }).json()
                    },
                    Dictionary(try Row.fetchAll(db, sql: "SELECT id, payload FROM \(S.tableDoses)").map { (SqlCell.text($0, 0) ?? "", SqlCell.text($0, 1) ?? "") },
                               uniquingKeysWith: { first, _ in first }),
                    // An older build that read a vault with the first two rows stored them as they came. They are made anew. The third
                    // says that the doses of the meals are worked out on this phone, which is not so on the one that reads the vault. The
                    // fourth is no record.
                    try twins.filter { ![Self.deletedCompoundsKey, Self.unreadableDosesKey, MealDosePlan.stateKey, DoseSnoozes.stateKey].contains($0.stateKey) }
                        + Self.vaultRow(ofUnreadable: stored.filter { $0.unreadable != nil }.compactMap { try UndoLog.record(db, .doses, $0.id)?.cells }))
        }
        // A deleted vial or compound goes in, marked, when a logged dose names it. Nothing else that was deleted does.
        let (lots, customs, marks) = try writer.read { db -> ([InventoryLot], [PkCompoundSpec], [String: Int64]) in
            let gone = try Set(UndoLog.unnamed(db, .lots) + UndoLog.unnamed(db, .compounds))
            return (try rows(db, "SELECT \(Self.lotColumns) FROM \(S.tableInventoryLots)", [], readInventoryLot).filter { !gone.contains($0.id) },
                    try customCompounds(db).filter { !gone.contains($0.id) },
                    try deletedCompounds(db).filter { !gone.contains($0.key) })
        }
        // As the file has them. Whoever reads the backup gives a schedule without a first day the same days as this phone does.
        let schedules = try writer.read { db in try Self.storedSchedules(db).compactMap { try? $0.schedule.get() } }
        return try BiohackVaultCodec.exportVaultJson(
            nowMs: nowMs, stack: stack, doses: doses, protocols: trials, evidenceLedger: evidence, metabolicLogs: metabolic,
            sailingSessions: sailing, biomarkerPanels: panels, schedules: schedules, customCompounds: customs,
            compoundOverrides: try listCompoundOverrides(), doseNotes: try listAllDoseNotes(), foodSuppressions: try listFoodSuppressions(),
            presets: try listPresets(compoundId: nil), inventory: try storedCounts(), capturePayloads: capturePayloads,
            rawDoses: rawDoses, recoveries: try recoveries().filter { !$0.key.hasPrefix(MealRemoval.prefix) }, twinStates: twinStates + Self.vaultRow(ofDeletedCompounds: marks),
            stackRecipes: try listStackRecipes(activeOnly: false),
            programs: try writer.read { db in try storedPrograms(db) },
            inventoryLots: lots,
            customBehaviours: try listCustomBehaviours(activeOnly: false))
    }

    /// The vault with what is said of it. It is read back whole first, so a file that Goose could not add again is never handed over.
    public func exportVault(nowMs: Int64) throws -> VaultExport {
        try VaultExport(json: exportBackupJson(nowMs: nowMs), leftOut: leftOutRows())
    }

    /// The row of the vault's `twinStates` that says which compounds in it are marked deleted. The vault keeps version 6, whose
    /// compounds have no place for the mark, and an older build passes a row it does not know. It is never a row of the store.
    static let deletedCompoundsKey = "deleted_compounds"

    /// `marks` is when each compound was deleted, by id.
    static func vaultRow(ofDeletedCompounds marks: [String: Int64]) throws -> [TwinStateRecord] {
        guard !marks.isEmpty else { return [] }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return [TwinStateRecord(stateKey: deletedCompoundsKey, schemaVersion: 1,
                                payloadJson: String(decoding: try encoder.encode(marks), as: UTF8.self), updatedEpochSec: 0)]
    }

    /// The row of the vault's `twinStates` that holds the doses that cannot be read, each with every column of its row as it is
    /// (`UndoLog.Record`). The vault's own list of doses has no place for one, and an older build passes a row it does not know. It is
    /// never a row of the store.
    static let unreadableDosesKey = "unreadable_doses"

    static func vaultRow(ofUnreadable rows: [[String: String]]) throws -> [TwinStateRecord] {
        guard !rows.isEmpty else { return [] }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return [TwinStateRecord(stateKey: unreadableDosesKey, schemaVersion: 1, payloadJson: String(decoding: try encoder.encode(rows), as: UTF8.self),
                                updatedEpochSec: 0)]
    }

    static func unreadableDoses(in twinStates: [TwinStateRecord]) -> [[String: String]] {
        guard let row = twinStates.last(where: { $0.stateKey == unreadableDosesKey }) else { return [] }
        return (try? JSONDecoder().decode([[String: String]].self, from: Data(row.payloadJson.utf8))) ?? []
    }

    static func deletedCompounds(in vault: ParsedBiohackVault) -> [String: Int64] {
        guard let row = vault.twinStates.last(where: { $0.stateKey == deletedCompoundsKey }) else { return [:] }
        return (try? JSONDecoder().decode([String: Int64].self, from: Data(row.payloadJson.utf8))) ?? [:]
    }

    /// The vault of a file, parsed and verified with its SHA-256 before anything touches SQLite, so a tampered file never
    /// changes a row. Presets with no unit are left out of it and counted: read as mg they would be made-up doses.
    static func vault(_ json: String) throws -> (vault: ParsedBiohackVault, summary: BiohackRestoreSummary) {
        var parsed = try BiohackVaultCodec.parseAndVerifyVaultJson(json)
        let raw = try OrgJson.parseObject(json).optJSONObject("payload")?.optJSONArray("presets") ?? []
        let hasUnit = try raw.indices.map { BiohackJsonCodec.presetHasUnit(try raw.getJSONObject($0)) }
        parsed.presets = zip(parsed.presets, hasUnit).filter { $0.1 }.map { $0.0 }
        var summary = parsed.summary
        summary.presetsWithoutUnitCount = hasUnit.filter { !$0 }.count
        summary.unreadableDoseCount = unreadableDoses(in: parsed.twinStates).count
        if summary.presetsWithoutUnitCount > 0 {
            CoreAnalysis.PassLog.append("biohack: \(summary.presetsWithoutUnitCount) presets of a backup have no unit and were left out")
        }
        return (parsed, summary)
    }

    /// Adds a vault to the journal, in one write. It adds what this phone does not have, and changes nothing that is here: what was logged,
    /// changed or deleted since the vault was made stays so, a row that cannot be read stays, and every Undo still works. What stayed is
    /// counted, for the page to say (`BiohackRestoreSummary.said`). The same vault again adds nothing.
    ///
    /// The journal as it was is kept for 30 days first.
    public func importBackupJson(_ json: String) throws -> BiohackRestoreSummary {
        var (parsed, summary) = try Self.vault(json)
        let undated = Set(parsed.inventoryLots.filter { $0.lastDayIso == nil && $0.expiresAtEpochSec != nil }.map(\.id))
        _ = parsed.datingVials(phone: zone)
        try writer.write { db in
            try keepCopyBeforeVault()
            try addVault(db, parsed, undated: undated, &summary)
        }
        noteCommitted()
        return summary
    }

    /// Inside the write, before it changes anything (`JournalFile.Look.keepCopy`). A journal in memory has no file to keep.
    private func keepCopyBeforeVault() throws {
        do {
            guard let look = try JournalFile.Look.at(writer.path, observesSuspensionNotifications: false, mends: false) else { return }
            defer { look.end() }
            _ = try look.keepCopy(.beforeVault, version: look.version, nowMs: clock() * 1_000)
        } catch {
            CoreAnalysis.PassLog.append("biohack: no copy before the vault: \(error)")
            throw PkInvalidArgument("Goose keeps a copy of your dose journal before it adds a vault, and could not write one. Nothing was "
                                    + "changed. Free some space on this phone, then try again.", forTheUser: true)
        }
    }

    private static func vialNames(of vault: ParsedBiohackVault) -> VialNames {
        VialNames(json: vault.twinStates.last { $0.stateKey == VialNames.stateKey }?.payloadJson)
    }

    /// `undated` are the vials whose last day was worked out.
    private func addVault(_ db: Database, _ vault: ParsedBiohackVault, undated: Set<String>, _ summary: inout BiohackRestoreSummary) throws {
        /// One kind of entry: writes those that this phone has not, and answers their ids. `here` is what it can read of its own.
        @discardableResult
        func add<T: Equatable>(_ items: [T], beside here: [T], _ table: UndoTable, id: (T) -> String, _ write: (T) throws -> Void) throws -> Set<String> {
            let own = Dictionary(here.map { (id($0), $0) }, uniquingKeysWith: { first, _ in first })
            var added = Set<String>()
            for item in items {
                let key = id(item)
                if try !isStored(db, table, key) {
                    try write(item)
                    added.insert(key)
                } else if !added.contains(key), own[key] != item {
                    summary.stayed += 1
                }
            }
            summary.addedOthers += added.count
            return added
        }
        let names = try VialNames.read(db).adding(Self.vialNames(of: vault))  // the vials on the phone keep theirs

        // What a dose names comes before the doses, so that each knows whether its vial and its count came with it.
        let compounds = try add(vault.customCompounds, beside: customCompounds(db), .compounds, id: \.id) { try writeCustomCompound(db, $0, nil) }
        for (id, at) in Self.deletedCompounds(in: vault) where compounds.contains(id) { try markCompoundDeleted(db, id, atEpochSec: at, nil) }
        let vials = try add(vault.inventoryLots, beside: rows(db, "SELECT \(Self.lotColumns) FROM \(S.tableInventoryLots)", [], readInventoryLot),
                            .lots, id: \.id) { try upsertInventoryLotRow(db, $0, nil) }
        summary.vialsWithWorkedOutLastDay = vials.intersection(undated).count
        // A file from before version 7 can hold two vials of one name.
        try BiohackSchema.fillVialDates(db, zone: zone)
        try VialNames.settle(db, from: names)
        let counts = try add(vault.inventory, beside: rows(db, "SELECT \(Self.inventoryColumns) FROM \(S.tableInventory)", [], readInventory),
                             .counters, id: { BiohackStoreValidation.normalizeCompoundKey($0.compoundId) }) { try upsertInventoryRow(db, $0, nil) }

        // A slot that was skipped, or a meal's dose that was deleted, is not marked so where this phone has the dose.
        let marks = try vault.foodSuppressions.filter { try doseByExternalRef(db, $0.externalRefId) == nil }
        try add(marks, beside: foodSuppressions(db), .marks, id: \.externalRefId) { try suppress(db, $0.externalRefId, $0.reason, $0.suppressedAtEpochSec, nil) }
        try addDoses(db, vault, vials: vials, counts: counts, &summary)
        let itsNotes = try vault.doseNotes.filter { try doseById(db, $0.doseId) != nil }
        try add(itsNotes, beside: notes(db, doseId: nil), .notes, id: \.id) { try writeNote(db, $0, nil) }

        // A program is one entry with its schedules: one that the user took out of it on this phone does not come back into it.
        let ownPrograms = try Set(String.fetchAll(db, sql: "SELECT id FROM \(S.tablePrograms)"))
        let schedules = try vault.schedules.filter { schedule in
            try !(schedule.programId.map(ownPrograms.contains) ?? false) || isStored(db, .schedules, schedule.id)
        }
        summary.stayed += vault.schedules.count - schedules.count
        let customs = try customCompounds(db)
        let ownSchedules = try Self.storedSchedules(db).compactMap {
            try? BiohackStoreValidation.validateSchedule($0.schedule.get(), customCompounds: customs)
        }
        try add(vault.stackRecipes, beside: rows(db, "SELECT \(Self.recipeColumns) FROM \(S.tableStackRecipes)", [], readRecipe), .recipes, id: \.id) {
            try writeStackRecipe(db, $0, nil)
        }
        try add(vault.programs, beside: storedPrograms(db), .programs, id: \.id) { try writeProgram(db, $0, nil) }
        try add(schedules, beside: ownSchedules, .schedules, id: \.id) { try writeSchedule(db, $0, nil) }
        let own = try stack(db), news = vault.stack.filter { item in !own.contains { $0.isSamePlace(as: item) } }
        summary.stayed += vault.stack.filter { item in
            own.contains { $0.isSamePlace(as: item) } && !own.contains { $0.isSamePlace(as: item) && $0.isSameDose(as: item) }
        }.count
        try saveStacks(db, news)
        summary.addedOthers += news.count

        try add(vault.compoundOverrides, beside: rows(db, "SELECT \(Self.overrideColumns) FROM \(S.tableCompoundOverrides)", [], readOverride),
                .halfLives, id: { BiohackStoreValidation.normalizeCompoundKey($0.compoundId) }) { try writeOverride(db, $0, nil) }
        try add(vault.presets, beside: presets(db, nil), .presets, id: \.id) { try writePreset(db, $0, nil) }
        let findings = try payloads(db, S.tableEvidence, orderBy: "id", BiohackJsonCodec.decodeEvidence)
        try add(vault.evidenceLedger, beside: findings, .evidence, id: \.evidenceId) { try writeEvidence(db, $0, nil) }
        try add(vault.protocols, beside: payloads(db, S.tableTrials, orderBy: "id", BiohackJsonCodec.decodeTrial), .trials, id: \.protocolSpec.trialId) {
            try writeTrial(db, $0, nil)
        }
        try add(vault.metabolicLogs, beside: payloads(db, S.tableMetabolic, orderBy: "id", BiohackJsonCodec.decodeMetabolic), .days, id: \.date) {
            try writeDay(db, $0, nil)
        }
        try add(vault.biomarkerPanels, beside: payloads(db, S.tableBiomarkers, orderBy: "id", BiohackJsonCodec.decodePanel), .panels, id: \.panelId) {
            try writePanel(db, $0, nil)
        }
        try add(vault.customBehaviours, beside: payloads(db, S.tableCustomBehaviours, orderBy: "id", BiohackJsonCodec.decodeCustomBehaviour),
                .behaviours, id: \.id) { try writeCustomBehaviour(db, $0, nil) }
        let sessions = try Set(String.fetchAll(db, sql: "SELECT id FROM \(S.tableSailing)"))
        for session in vault.sailingSessions where !sessions.contains(session.report.sessionId) {
            try writeSailing(db, session)
            summary.addedOthers += 1
        }

        // Receipts and changes of a meal that were under way are about the phone that made the file, and its meals.
        for (id, payload) in vault.recoveries where !Self.isReceiptRecoveryKey(id) && !Self.isMealChange(id, payload) {
            try db.execute(sql: "INSERT OR IGNORE INTO \(S.tableRecovery) (id, payload) VALUES (?, ?)", arguments: [id, payload])
        }
        try addTwinStates(db, vault.twinStates)
        try forgetMealDoses(db)
        try finishDoseWrite(db)
    }

    /// The doses of a vault that this phone does not have. One that is here stays as it is, and so does one that the user deleted here:
    /// of that one the phone keeps the id.
    private func addDoses(_ db: Database, _ vault: ParsedBiohackVault, vials: Set<String>, counts: Set<String>,
                          _ summary: inout BiohackRestoreSummary) throws {
        var added = Set<String>()
        for row in Self.unreadableDoses(in: vault.twinStates) {
            guard let id = UndoLog.Record(cells: row).text("id"), try !isStored(db, .doses, id) else { continue }
            if try isStored(db, .captures, id) { summary.deletedHere += 1; continue }
            try UndoLog.addDose(db, row)
            added.insert(id)
        }
        for event in vault.doses {
            if try isHeldByUnreadable(db, event) { summary.dosesKeptUnread += 1; continue }
            if let here = try doseById(db, event.id) {
                if here != event { summary.stayed += 1 }
                continue
            }
            if try isStored(db, .captures, event.id) { summary.deletedHere += 1; continue }
            // Its slot or its meal has another dose here.
            if let ref = event.externalRefId, try doseByExternalRef(db, ref) != nil { summary.stayed += 1; continue }
            try protectImportedSource(event) { try upsertPayload(db, S.tableRecovery, $0, $1) }
            try insertDose(db, event, payload: vault.rawDoses[event.id], nil)
            added.insert(event.id)
        }
        summary.addedDoses = added.count
        for record in vault.captures {
            let id = record.original.id
            if added.contains(id) {
                // The number of a vial or a count that was here already says nothing of this dose.
                let otherVial = try record.lotBefore.map { try !vials.contains($0.id) && isStored(db, .lots, $0.id) } ?? false
                let otherCount = try record.stockBefore.map { stock in
                    let key = BiohackStoreValidation.normalizeCompoundKey(stock.compoundId)
                    return try !counts.contains(key) && isStored(db, .counters, key)
                } ?? false
                try putCapture(db, try record.beside(otherVial: otherVial, otherCount: otherCount), nil)
            } else if record.retirement != nil, try !isStored(db, .captures, id), try !isStored(db, .doses, id) {
                try putCapture(db, record, nil)
            }
        }
        // The mark of a deleted dose keeps its stack while another dose of it is there. Without that the next vault is refused.
        for stack in Set(vault.doses.filter { added.contains($0.id) }.compactMap(\.stack)) {
            for id in stack.memberIds where try !isStored(db, .doses, id) {
                guard let mark = try capture(db, id), mark.isBare, mark.original.stack == nil else { continue }
                try putCapture(db, try DoseCaptureRecord.mark(ofDeleted: id, stack: stack), nil)
            }
        }
    }

    /// The rows of `goose_twin_state` that a vault brings. The compounds that are deleted and the doses that cannot be read are done
    /// before, and what is about the phone that made the file is left out.
    private func addTwinStates(_ db: Database, _ states: [TwinStateRecord]) throws {
        guard !states.isEmpty else { return }
        try BiohackSchema.ensureTwinStateTable(db)
        let ruled = [GooseCompoundPlaces.stateKey, VialNames.stateKey, Self.deletedCompoundsKey, Self.unreadableDosesKey, MealDosePlan.stateKey,
                     DoseSnoozes.stateKey]
        for twin in states where !ruled.contains(twin.stateKey) {
            let here = try String.fetchOne(db, sql: "SELECT payload_json FROM \(S.tableTwinState) WHERE state_key = ?", arguments: [twin.stateKey])
            // The goose that has grown further. A new phone has made itself a young one by the time the vault comes.
            let isGrown = twin.stateKey == BiohackStoreConstants.twinStateSingletonKey
                && (GooseTwinStateJsonCodec.decodeOrNull(twin.payloadJson)?.lifetimeXp ?? 0) > (here.flatMap(GooseTwinStateJsonCodec.decodeOrNull)?.lifetimeXp ?? .max)
            guard here == nil || isGrown else { continue }
            try db.execute(sql: """
                INSERT OR REPLACE INTO \(S.tableTwinState) (state_key, schema_version, payload_json, updated_epoch_sec)
                VALUES (?, ?, ?, ?)
                """, arguments: [twin.stateKey, max(twin.schemaVersion, 1), twin.payloadJson, twin.updatedEpochSec])
        }
        if let twin = states.last(where: { $0.stateKey == GooseCompoundPlaces.stateKey }) {
            let places = GooseCompoundPlaces.merged(file: GooseCompoundPlaces.decode(twin.payloadJson), phone: try Self.readCompoundPlaces(db).stored)
            try Self.writeCompoundPlaces(db, places)
        }
    }

    // MARK: Maintenance and snapshot

    /// `SqliteMaintenance.run`: `PRAGMA optimize`, incremental vacuum when `auto_vacuum = INCREMENTAL`, WAL checkpoint,
    /// `quick_check`, and the main + `-wal` + `-shm` size. Each step's failure is reported, never thrown.
    public func runMaintenance() throws -> DbMaintenanceResult {
        writer.writeWithoutTransaction { db in
            let optimized = (try? db.execute(sql: "PRAGMA optimize")) != nil
            if let autoVacuum = try? Int.fetchOne(db, sql: "PRAGMA auto_vacuum"), autoVacuum == 2,
               let freelist = try? Int64.fetchOne(db, sql: "PRAGMA freelist_count"), freelist > 0 {
                _ = try? Row.fetchAll(db, sql: "PRAGMA incremental_vacuum(\(Self.reclaimMaxPages))")
            }
            let walOk = (try? Row.fetchOne(db, sql: "PRAGMA wal_checkpoint(TRUNCATE)")) != nil
            let quickOk: Bool, quickMsg: String
            do {
                let messages = try Row.fetchAll(db, sql: "PRAGMA quick_check").map { SqlCell.text($0, 0) ?? "" }
                quickOk = messages.count == 1 && messages[0].lowercased() == "ok"
                quickMsg = messages.isEmpty ? "empty quick_check" : messages.joined(separator: "; ")
            } catch {
                quickOk = false
                quickMsg = "\(error)"
            }
            return DbMaintenanceResult(dbName: dbName, quickCheckOk: quickOk, quickCheckMessage: quickMsg, walCheckpointed: walOk,
                                       optimized: optimized, sizeBytes: Self.fileBytes(writer.path))
        }
    }

    /// `StorageLifecycleConstants.DEFAULT_RECLAIM_MAX_PAGES`.
    static let reclaimMaxPages = 4_096

    static func fileBytes(_ path: String) -> Int64 {
        if path.isEmpty || path == ":memory:" || path.hasPrefix("file:") { return 0 }
        return [path, path + "-wal", path + "-shm"].reduce(0) { sum, p in
            sum + ((try? FileManager.default.attributesOfItem(atPath: p)[.size] as? Int64) ?? 0)
        }
    }

    /// `VACUUM INTO` a standalone, transactionally consistent copy (SQLite >= 3.27 on every iOS 17 / Android 11+ device).
    /// `false` when the store has no non-empty file.
    public func snapshotTo(_ path: String) throws -> Bool {
        let fm = FileManager.default
        guard Self.fileBytes(writer.path) > 0, fm.fileExists(atPath: writer.path) else { return false }
        let destURL = URL(fileURLWithPath: path)
        let parentURL = destURL.deletingLastPathComponent()
        try fm.createDirectory(at: parentURL, withIntermediateDirectories: true)
        let tmpURL = parentURL.appendingPathComponent(".\(destURL.lastPathComponent).\(UUID().uuidString).tmp")
        defer { try? fm.removeItem(at: tmpURL) }
        try writer.writeWithoutTransaction { db in try db.execute(sql: "VACUUM INTO ?", arguments: [tmpURL.path]) }
        try Self.leaveOutWhatWasDeleted(tmpURL)
        let size = (try? fm.attributesOfItem(atPath: tmpURL.path)[.size] as? Int64) ?? 0
        guard size >= 16 else { return false }
        var roConfig = Configuration()
        roConfig.readonly = true
        let checkDb = try DatabaseQueue(path: tmpURL.path, configuration: roConfig)
        let integrity = try checkDb.read { db in try String.fetchOne(db, sql: "PRAGMA integrity_check") }
        try? checkDb.close()
        guard integrity?.lowercased() == "ok" else { return false }
        if fm.fileExists(atPath: destURL.path) {
            _ = try fm.replaceItemAt(destURL, withItemAt: tmpURL)
        } else {
            try fm.moveItem(at: tmpURL, to: destURL)
        }
        return true
    }

    // MARK: Twin state

    public func readTwinStateJson(key: String) throws -> String? {
        if key.isKotlinBlank { return nil }
        return try writer.read { db in
            // An old journal can be without the table. That is known by looking for it, and never by a read that failed.
            guard try Row.fetchOne(db, sql: "SELECT 1 FROM sqlite_master WHERE name = ?", arguments: [S.tableTwinState]) != nil else { return nil }
            return try Row.fetchOne(db, sql: "SELECT payload_json FROM \(S.tableTwinState) WHERE state_key = ? LIMIT 1", arguments: [key])
                .flatMap { SqlCell.text($0, 0) }
        }
    }

    public func writeTwinStateJson(_ payloadJson: String, updatedEpochSec: Int64, schemaVersion: Int, key: String) throws {
        try pkRequire(!key.isKotlinBlank, "twin state_key must not be blank")
        try writer.write { db in
            try BiohackSchema.ensureTwinStateTable(db)
            // The goose itself. A phone that took one it cannot read for none would save a new one over it.
            if key == BiohackStoreConstants.twinStateSingletonKey,
               let there = try String.fetchOne(db, sql: "SELECT payload_json FROM \(S.tableTwinState) WHERE state_key = ?", arguments: [key]) {
                try pkRequire(GooseTwinStateJsonCodec.decodeOrNull(there) != nil, Self.cannotReadWhatIsThere, forTheUser: true)
            }
            try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableTwinState) (state_key, schema_version, payload_json, updated_epoch_sec) " +
                           "VALUES (?, ?, ?, ?)", arguments: [key, max(schemaVersion, 1), payloadJson, updatedEpochSec])
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    // MARK: Schema v6 — Stack Recipes, Programs, Inventory Lots, Reconstitution, Batch Undo & Custom Behaviours

    private static let recipeColumns = "id, name, signature, timing_label, default_hour_min, route_defaults_json, items_json, active, " +
        "pinned, created_at, updated_at"

    public func listStackRecipes(activeOnly: Bool) throws -> [StackRecipeRecord] {
        try writer.read { db in
            try rows(db, "SELECT \(Self.recipeColumns) FROM \(S.tableStackRecipes)\(activeOnly ? " WHERE active = 1" : "") " +
                     "ORDER BY pinned DESC, updated_at DESC, id ASC", [], readRecipe)
        }
    }

    private func readRecipe(_ r: Row) throws -> StackRecipeRecord {
        let routeDefaultsObj = (try? OrgJson.parseObject(SqlCell.text(r, 5) ?? "{}")) ?? OrgJsonObject()
        var routeDefaults: [String: String] = [:]
        for k in routeDefaultsObj.keys { routeDefaults[k] = routeDefaultsObj.optString(k, "") }
        let itemsArr = try OrgJson.parseArray(SqlCell.text(r, 6) ?? "[]")
        return try StackRecipeRecord(
            id: SqlCell.text(r, 0) ?? "",
            name: SqlCell.text(r, 1) ?? "",
            signature: SqlCell.text(r, 2),
            timingLabel: SqlCell.text(r, 3) ?? "",
            defaultHourMin: SqlCell.isNull(r, 4) ? nil : SqlCell.int(r, 4),
            routeDefaults: routeDefaults,
            items: try BiohackJsonCodec.decodeStackRecipeItems(itemsArr),
            active: SqlCell.int(r, 7) != 0,
            pinned: SqlCell.int(r, 8) != 0,
            createdAtEpochSec: SqlCell.int64(r, 9),
            updatedAtEpochSec: SqlCell.int64(r, 10))
    }

    /// A recipe as a form writes it: its name and its items. Everything the form does not send stays as it is stored (when it was made,
    /// its label, its place on top, its default hour), and the signature is made here. A recipe that is not there yet is added. One
    /// operation, so one Undo. False when nothing changed.
    @discardableResult
    package func saveRecipe(id: String, name: String, items: [StackRecipeItem], nowEpochSec: Int64) throws -> Bool {
        let written = try writer.write { db -> Bool in
            try pkRequire(isReadable(db, .recipes, id), Self.cannotReadWhatIsThere, forTheUser: true)
            let stored = try Row.fetchOne(db, sql: "SELECT \(Self.recipeColumns) FROM \(S.tableStackRecipes) WHERE id = ? LIMIT 1",
                                          arguments: [id]).map(readRecipe)
            let recipe = try StackRecipeRecord(
                id: id, name: name, signature: nil, timingLabel: stored?.timingLabel ?? "", defaultHourMin: stored?.defaultHourMin,
                routeDefaults: stored?.routeDefaults ?? [:], items: items, active: stored?.active ?? true, pinned: stored?.pinned ?? false,
                createdAtEpochSec: stored?.createdAtEpochSec ?? nowEpochSec, updatedAtEpochSec: nowEpochSec)
            if let stored {
                var compared = recipe
                compared.updatedAtEpochSec = stored.updatedAtEpochSec
                if stored == compared { return false }
            }
            try writeStackRecipe(db, recipe, try tap(db, .recipe, stored != nil ? .changed : .added, name: recipe.name))
            try bumpJournalRevision(db)
            return true
        }
        if written { noteCommitted() }
        return written
    }

    public func saveStackRecipe(_ recipe: StackRecipeRecord) throws {
        try writer.write { db in
            try writeStackRecipe(db, recipe, try tap(db, .recipe, isStored(db, .recipes, recipe.id) ? .changed : .added, name: recipe.name))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    private func writeStackRecipe(_ db: Database, _ recipe: StackRecipeRecord, _ operation: UndoOperation?) throws {
        var rd = OrgJsonObject()
        for (k, v) in recipe.routeDefaults.sorted(by: { $0.key < $1.key }) { rd.put(k, v) }
        let itemsArr = OrgJson.array(try BiohackJsonCodec.encodeStackRecipeItems(recipe.items))
        let routes = try rd.toString(), items = try OrgJson.serialize(itemsArr)
        try change(db, .recipes, recipe.id, operation) {
            try db.execute(sql: """
                INSERT OR REPLACE INTO \(S.tableStackRecipes)
                (\(Self.recipeColumns))
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, arguments: [recipe.id, recipe.name, recipe.signature, recipe.timingLabel, recipe.defaultHourMin, routes, items,
                                 recipe.active ? 1 : 0, recipe.pinned ? 1 : 0, recipe.createdAtEpochSec, recipe.updatedAtEpochSec])
        }
    }

    public func deleteStackRecipe(_ id: String) throws -> Bool {
        let removed = try writer.write { db -> Bool in
            guard let recipe = try toDelete(db, .recipes, id) else { return false }
            try delete(db, .recipes, id, try tap(db, .recipe, .deleted, name: recipe.text("name") ?? ""))
            try bumpJournalRevision(db)
            return true
        }
        if removed { noteCommitted() }
        return removed
    }

    public func listPrograms(activeOnly: Bool) throws -> [ProgramRecord] {
        try writer.read { db in try Self.withTheirCycles(db, storedPrograms(db, activeOnly: activeOnly)) }
    }

    /// Every program that can be read, as it is in the file.
    private func storedPrograms(_ db: Database, activeOnly: Bool = false) throws -> [ProgramRecord] {
        let sql = activeOnly
            ? "SELECT payload FROM \(S.tablePrograms) WHERE active = 1 ORDER BY start_day_iso ASC, id ASC"
            : "SELECT payload FROM \(S.tablePrograms) ORDER BY start_day_iso ASC, id ASC"
        return try rows(db, sql) { try BiohackJsonCodec.decodeProgram(SqlCell.text($0, 0) ?? "") }
    }

    public func getProgram(_ id: String) throws -> ProgramRecord? {
        try writer.read { db in try Self.withTheirCycles(db, [program(db, id)].compactMap { $0 }).first }
    }

    /// Programs with the cycle that their doses are on now (`ProgramCycle`). When no dose is on one, the program is as its row says.
    private static func withTheirCycles(_ db: Database, _ programs: [ProgramRecord]) throws -> [ProgramRecord] {
        let doses = try Row.fetchAll(db, sql: "SELECT program_id, cycle_on_days, cycle_off_days FROM \(S.tableDoseSchedules) WHERE program_id IS NOT NULL")
        let cycles = Dictionary(grouping: doses) { SqlCell.text($0, 0) ?? "" }.mapValues { rows in
            ProgramCycle(of: rows.map { row -> (on: Int?, off: Int?) in
                (on: SqlCell.isNull(row, 1) ? nil : SqlCell.int(row, 1), off: SqlCell.isNull(row, 2) ? nil : SqlCell.int(row, 2))
            })
        }
        return programs.map { program in
            guard let cycle = cycles[program.id], cycle != .noCycle else { return program }
            return program.with(cycle)
        }
    }

    private func program(_ db: Database, _ id: String) throws -> ProgramRecord? {
        try Row.fetchOne(db, sql: "SELECT payload FROM \(S.tablePrograms) WHERE id = ? LIMIT 1", arguments: [id])
            .map { try BiohackJsonCodec.decodeProgram(SqlCell.text($0, 0) ?? "") }
    }

    public func saveProgram(_ program: ProgramRecord) throws {
        try writer.write { db in
            try writeProgram(db, program, try tap(db, .program, isStored(db, .programs, program.id) ? .changed : .added, name: program.title))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    private func writeProgram(_ db: Database, _ p: ProgramRecord, _ operation: UndoOperation?) throws {
        try change(db, .programs, p.id, operation) {
            try db.execute(sql: """
                INSERT OR REPLACE INTO \(S.tablePrograms)
                (id, title, program_kind, stack_recipe_id, trial_id, start_day_iso, end_day_iso, cycle_on_days, cycle_off_days, timezone_id, active, payload, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, arguments: [p.id, p.title, p.kind.rawValue, p.stackRecipeId, p.trialId, p.startDayIso, p.endDayIso,
                                 p.cycleOnDays, p.cycleOffDays, p.timezoneId, p.active ? 1 : 0,
                                 try BiohackJsonCodec.encodeProgram(p), p.createdAtEpochSec, p.updatedAtEpochSec])
        }
    }

    /// Deletes a program with its schedules, their steps and the marks on their slots. Every logged dose stays.
    public func deleteProgram(_ id: String) throws -> Bool {
        let removed = try writer.write { db -> Bool in
            guard let program = try toDelete(db, .programs, id) else { return false }
            let logged = try loggedDoses(db, where: "program_id = ? OR schedule_id IN (SELECT id FROM \(S.tableDoseSchedules) WHERE program_id = ?)", [id, id])
            let operation = try tap(db, .program, .deleted, name: program.text("title") ?? "", counts: ["loggedDoses": logged])
            try removeSchedules(db, try String.fetchAll(db, sql: "SELECT id FROM \(S.tableDoseSchedules) WHERE program_id = ? ORDER BY id",
                                                        arguments: [id]), operation)
            try delete(db, .programs, id, operation)  // one that had no schedule
            try bumpJournalRevision(db)
            return true
        }
        if removed { noteCommitted() }
        return removed
    }

    public func listInventoryLots(compoundId: String?, activeOnly: Bool) throws -> [InventoryLot] {
        try writer.read { db in
            var clauses = ["deleted_at_sec IS NULL"]
            var args: [DatabaseValueConvertible?] = []
            if let cid = compoundId, !cid.isKotlinBlank {
                clauses.append("LOWER(compound_id) = ?")
                args.append(BiohackStoreValidation.normalizeCompoundKey(cid))
            }
            if activeOnly { clauses.append("is_active_draw = 1") }
            let whereSql = "WHERE " + clauses.joined(separator: " AND ")
            return try rows(db, "SELECT \(Self.lotColumns) FROM \(S.tableInventoryLots) \(whereSql) ORDER BY is_active_draw DESC, updated_at DESC, id ASC",
                            StatementArguments(args), readInventoryLot)
        }
    }

    /// Also finds a vial that was deleted (`InventoryLot.deletedAtEpochSec`), for a dose that names it.
    public func getInventoryLot(_ id: String) throws -> InventoryLot? {
        try writer.read { db in try inventoryLotById(db, id) }
    }

    public func saveInventoryLot(_ lot: InventoryLot) throws {
        try writer.write { db in
            let saved = try inventoryLotById(db, lot.id)
            let named = try withClaimedName(db, lot, saved: saved)
            let operation = try tap(db, .vial, saved == nil ? .added : .changed, name: named.label)
            try upsertInventoryLotRow(db, named, operation)
            if let saved, saved.remainingAmount != named.remainingAmount { try countedAnew(db, vial: lot.id, operation) }
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    /// Someone looked at the vial and typed what is left. Whatever the doses before that took, this is what there is
    /// (`SupplyNote.mayBeOff`). The count of a compound has `invalidateStock`.
    private func countedAnew(_ db: Database, vial id: String, _ operation: UndoOperation?) throws {
        let takes = try rows(db, "SELECT payload FROM \(S.tableCaptures) WHERE lot_id = ?", [id]) {
            try DoseCaptureRecord.decode(SqlCell.text($0, 0) ?? "")
        }
        for var record in takes where record.takeNotKnown && record.retirement == nil {
            record.takeNotKnown = false
            try putCapture(db, record, operation)
        }
    }

    /// Deletes a vial: it is offered nowhere, and the doses drawn from it still name it and its strength. One that no dose names
    /// is erased once it can no longer be undone.
    public func deleteInventoryLot(_ id: String) throws -> Bool {
        let removed = try writer.write { db -> Bool in
            guard let lot = try undeletedLot(db, id) else { return false }
            let operation = try tap(db, .vial, .deleted, name: lot.label, counts: ["loggedDoses": loggedDoses(db, where: "lot_id = ?", [id])])
            try removeVial(db, lot, operation)
            try bumpJournalRevision(db)
            return true
        }
        if removed { noteCommitted() }
        return removed
    }

    public func reconstituteAndActivateVial(_ input: ReconstituteVialInput) throws -> ReconstitutedVialResult {
        // Both in mg or both in IU (`ReconstituteVialInput`). A vial in IU has no mg anywhere: not in its preset either.
        let vial = input.amount, dose = DoseQuantity(input.targetDoseAmount, input.targetDoseUnit)
        let math = try PkReconstitutionMath.mix(vial, diluentMl: input.diluentMl, dose: dose)
        let vialMg = vial.family == .mass ? vial.amount : nil
        let key = BiohackStoreValidation.normalizeCompoundKey(input.compoundId)
        let token = String(UUID().uuidString.prefix(8)).lowercased()
        let lotId = "lot:\(key):\(input.reconstitutedAtEpochSec):\(token)"
        let presetId = "preset:\(key):\(input.reconstitutedAtEpochSec):\(token)"
        // The same time on the clock, that many days on. On a weekend that the clocks change that is not as many times 24 hours, and the pages
        // read a day from this moment.
        let expiresAt = zone.epochSec(ofLocalSeconds: zone.localSeconds(atEpoch: input.reconstitutedAtEpochSec) + Int64(input.shelfLifeDays) * 86_400)
        let threshold = min(vial.amount, Double(input.lowThresholdDoses) * dose.toCanonical())

        let preset = try PkPreset(
            id: presetId, compoundId: key, label: input.label, mode: .vialReconstitution,
            unitStrengthMg: dose.family == .mass ? dose.toCanonical() : nil, vialMg: vialMg, diluentMl: input.diluentMl,
            defaultCountOrDose: input.targetDoseAmount, unit: input.targetDoseUnit,
            createdAtEpochSec: input.reconstitutedAtEpochSec, route: input.route, formulation: input.formulation,
            reconstitutedAtEpochSec: input.reconstitutedAtEpochSec, expiresAtEpochSec: expiresAt,
            concentrationMgPerMl: math.strength.mgPerMl, activeVialId: lotId)
        let unnamed = try InventoryLot(
            id: lotId, compoundId: key, presetId: presetId, label: input.label, mode: .vialReconstitution,
            initialAmount: vial.amount, remainingAmount: vial.amount, lowThreshold: threshold,
            unitLabel: vial.unit.symbol, vialMg: vialMg, diluentMl: input.diluentMl,
            reconstitutedAtEpochSec: input.reconstitutedAtEpochSec, expiresAtEpochSec: expiresAt,
            isActiveDraw: true, updatedAtEpochSec: input.reconstitutedAtEpochSec).withLastDay(zone: zone)

        let (lot, aggregate) = try writer.write { db -> (InventoryLot, PkInventoryItem) in
            // No dose of its compound could ever be drawn from it. A compound nobody has described is taken at its word.
            if let compound = BiohackStoreValidation.resolveCompoundSpec(key, try customCompounds(db)), compound.unitFamily != .volume,
               compound.unitFamily != vial.family {
                throw PkInvalidArgument("\(compound.name) is measured in \(compound.unitFamily.canonicalUnit.symbol), so its vial has to be too.", forTheUser: true)
            }
            let lot = try withClaimedName(db, unnamed, saved: nil)
            // One tap: the new vial, the ones it closes and its preset. What is left is read from the vials.
            let operation = try tap(db, .vial, .added, name: lot.label)
            if input.deactivatePreviousLots {
                for open in try lots(db, compoundKey: key, where: "is_active_draw = 1") {
                    try upsertInventoryLotRow(db, open.closed(atEpochSec: input.reconstitutedAtEpochSec), operation)
                }
            }
            try writePreset(db, preset, operation)
            try upsertInventoryLotRow(db, lot, operation)
            try bumpJournalRevision(db)
            guard let left = try inVials(db, key) else { throw BiohackStoreError.illegalState("The new vial was not saved.") }
            return (lot, left)
        }
        noteCommitted()
        return ReconstitutedVialResult(preset: preset, lot: lot, aggregateInventory: aggregate, math: math)
    }

    public func nextVialName() throws -> String { try writer.read { db in try VialNames.read(db).nextName } }

    /// What the core says about a vial that is being typed: its name, what is left, its strength, the dose it draws and from where,
    /// the draw, the doses left, its last day, the vial to compare it with and what to ask before it is saved
    /// (`VialDraftEngine.answer`). It writes nothing, and no page works any of it out for itself.
    public func vialDraft(_ draft: VialDraft, nowEpochSec: Int64, zone: PkZone? = nil) throws -> VialDraftAnswer {
        let zone = zone ?? self.zone
        struct VialDraftSnapshot: Sendable {
            let presets: [PkPreset]
            let schedules: [DoseSchedule]
            let unreadableCount: Int
            let leftOut: Int
            let customs: [PkCompoundSpec]
            let nextName: String
            let takenNames: [String: String]
            let lots: [InventoryLot]
        }
        let snapshot = try writer.read { db in
            let read = try self.readableSchedules(db)
            let names = try VialNames.read(db)
            let lots = try self.rows(db, "SELECT \(Self.lotColumns) FROM \(S.tableInventoryLots) WHERE deleted_at_sec IS NULL " +
                                     "ORDER BY is_active_draw DESC, updated_at DESC, id ASC", [], self.readInventoryLot)
            return VialDraftSnapshot(presets: try self.presets(db, nil), schedules: read.schedules,
                                     unreadableCount: read.unreadable.count, leftOut: try self.leftOutRows(db),
                                     customs: try self.customCompounds(db), nextName: names.nextName,
                                     takenNames: names.names, lots: lots)
        }
        return try VialDraftEngine.answer(draft, lots: snapshot.lots, presets: snapshot.presets, schedules: snapshot.schedules,
                                          history: try supplyHistory(snapshot.schedules, nowEpochSec: nowEpochSec, zone: zone),
                                          compounds: snapshot.customs, nextName: snapshot.nextName, nowEpochSec: nowEpochSec,
                                          zone: zone, takenNames: snapshot.takenNames,
                                          unreadableScheduleCount: snapshot.unreadableCount, leftOutRows: snapshot.leftOut)
    }

    /// Writes the vial of `draft` and the dose it draws, in one operation, so one Undo takes back both. A new vial is added, a saved
    /// one is corrected: its amount, what is left, its water, its dose, the day it was mixed, how long it is good for and its name. A
    /// vial with no water is kept: it is mixed later by saving it again.
    ///
    /// It refuses what cannot be true: no compound, no amount, an amount under what was already drawn, a name another vial has, a unit
    /// that cannot measure the compound. The answer is the vial as it is stored.
    @discardableResult
    public func saveVial(_ draft: VialDraft, nowEpochSec: Int64, zone: PkZone? = nil,
                         confirmation: VialConfirmation? = nil) throws -> InventoryLot {
        let zone = zone ?? self.zone
        let answer = try vialDraft(draft, nowEpochSec: nowEpochSec, zone: zone)
        guard let compoundId = answer.compoundId else { throw PkInvalidArgument("Choose the compound of this vial.", forTheUser: true) }
        guard let amount = answer.amount, amount > 0 else { throw PkInvalidArgument("Enter what the full vial holds.", forTheUser: true) }
        if let least = answer.leastAmount { throw PkInvalidArgument(GooseFormatter.alreadyDrawn(least, unit: answer.unit), forTheUser: true) }
        if let taken = answer.nameTakenBy { throw PkInvalidArgument(GooseFormatter.nameTaken(taken), forTheUser: true) }
        let key = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        let left = min(answer.left ?? amount, amount)
        let isMixed = answer.strengthPerMl != nil
        let mixedDay = isMixed ? answer.mixedDayIso.flatMap(PkLocalDate.init(iso:)) : nil
        let lastDay = isMixed ? answer.lastDayIso.flatMap(PkLocalDate.init(iso:)) : nil
        let held = DoseQuantity(amount, answer.unit)
        let typedName = draft.name?.kotlinTrimmed.nilWhenBlank

        let lot = try writer.write { db -> InventoryLot in
            try confirmation?.check(answer, revision: Self.journalRevision(db))
            if let compound = BiohackStoreValidation.resolveCompoundSpec(key, try customCompounds(db)), compound.unitFamily != .volume,
               compound.unitFamily != held.family {
                throw PkInvalidArgument("\(compound.name) is measured in \(compound.unitFamily.canonicalUnit.symbol), so its vial has to be too.",
                                        forTheUser: true)
            }
            let saved = try draft.vialId.flatMap { try inventoryLotById(db, $0) }
            if let saved, let savedUnit = DoseUnit(code: saved.unitLabel), savedUnit.family != held.family {
                throw PkInvalidArgument("\(saved.label) is measured in \(savedUnit.symbol), so its vial has to stay in \(savedUnit.family.canonicalUnit.symbol).",
                                        forTheUser: true)
            }
            let mixedAt: Int64? = mixedDay.map { day in
                if let savedMixed = saved?.reconstitutedAtEpochSec,
                   DoseDueSlots.logicalDay(nowSec: savedMixed, zone: zone) == day {
                    return savedMixed
                }
                return DoseDueSlots.logicalDayWindow(day, zone: zone).start
            }
            let stamp = mixedAt ?? nowEpochSec
            let token = String(UUID().uuidString.prefix(8)).lowercased()
            let lotId = saved?.id ?? "lot:\(key):\(stamp):\(token)"
            let presetId = saved?.presetId ?? "preset:\(key):\(stamp):\(token)"
            let allPresets = try presets(db, nil)
            let savedPreset = saved.flatMap { VialRule.ownPreset(of: $0, in: allPresets).first }
            let dose = answer.dose ?? savedPreset.map { DoseQuantity($0.defaultCountOrDose, $0.unit) }
            let diluentMl = isMixed ? (draft.diluentMl ?? saved?.diluentMl).flatMap { $0.isFinite && $0 > 0 ? $0 : nil } : nil
            let threshold = dose.flatMap { d -> Double? in
                guard d.family == held.family else { return nil }
                return min(amount, (d.toCanonical() / answer.unit.toCanonicalFactor) * 3)
            } ?? 0
            let chosenName = try typedName ?? saved?.label ?? VialNames.read(db).nextName
            let unnamed = try InventoryLot(
                id: lotId, compoundId: key, presetId: presetId, label: chosenName, mode: saved?.mode ?? .vialReconstitution,
                initialAmount: amount, remainingAmount: left,
                lowThreshold: threshold,
                unitLabel: answer.unit.symbol, vialMg: held.family == .mass ? held.toCanonical() : nil,
                diluentMl: diluentMl,
                reconstitutedAtEpochSec: mixedAt,
                expiresAtEpochSec: lastDay.map { DoseDueSlots.logicalDayWindow($0, zone: zone).end - 1 },
                isActiveDraw: saved?.isActiveDraw ?? true, updatedAtEpochSec: nowEpochSec,
                closedAtEpochSec: saved?.closedAtEpochSec, lastDayIso: lastDay?.description)
            let lot = try withClaimedName(db, unnamed, saved: saved, refuseTakenName: typedName != nil)
            // One tap: the vial and the dose it draws, under one operation, so one Undo takes back both.
            let operation = try tap(db, .vial, saved == nil ? .added : .changed, name: lot.label)
            if let dose {
                try writePreset(db, try PkPreset(
                    id: presetId, compoundId: key, label: lot.label, mode: .vialReconstitution,
                    unitStrengthMg: dose.family == .mass ? dose.toCanonical() : nil,
                    vialMg: lot.vialMg, diluentMl: lot.diluentMl, defaultCountOrDose: dose.amount, unit: dose.unit,
                    createdAtEpochSec: savedPreset?.createdAtEpochSec ?? stamp,
                    reconstitutedAtEpochSec: mixedAt, expiresAtEpochSec: lot.expiresAtEpochSec,
                    concentrationMgPerMl: lot.strength?.mgPerMl, activeVialId: lotId), operation)
            }
            try upsertInventoryLotRow(db, lot, operation)
            // Someone looked at the vial and typed what is left, so what the doses before it took is settled.
            if draft.leftByHand != nil || saved?.remainingAmount != lot.remainingAmount || saved?.unitLabel != lot.unitLabel {
                try countedAnew(db, vial: lot.id, operation)
            }
            try bumpJournalRevision(db)
            return lot
        }
        noteCommitted()
        return lot
    }

    public func deleteStackForUndoMs(stackCaptureId: String, operationId: String, nowUtcMs: Int64,
                                     expectedGeneration: Int64? = nil) throws -> UndoOutcome {
        guard !stackCaptureId.isKotlinBlank else {
            return UndoOutcome(status: .corruptOrMissingReceipt)
        }
        let outcome = try writer.write { db -> UndoOutcome in
            let rawReceipt = try Row.fetchOne(db, sql: "SELECT payload FROM \(S.tableRecovery) WHERE id = ? LIMIT 1",
                                              arguments: ["stackReceipt:\(stackCaptureId)"]).flatMap { SqlCell.text($0, 0) }

            let capRows = try Row.fetchAll(
                db,
                sql: "SELECT id, payload FROM \(S.tableCaptures) WHERE stack_capture_id = ?",
                arguments: [stackCaptureId]
            ).map { (SqlCell.text($0, 0) ?? "", SqlCell.text($0, 1) ?? "") }

            if let rawReceipt {
                guard let receipt = try? JSONDecoder().decode(StackConfirmReceipt.self, from: Data(rawReceipt.utf8)) else {
                    return UndoOutcome(status: .corruptOrMissingReceipt)
                }
                if let expectedGeneration, let pinned = receipt.expectedGeneration, expectedGeneration != pinned {
                    return UndoOutcome(status: .staleGeneration)
                }
                return try takeBack(db, receipt, operationId: operationId, nowUtcMs: nowUtcMs)
            }

            // Conservative fallback for legacy capture rows written before `stackReceipt:*` existed:
            // require an explicit `commitUtcMs`; second-only legacy rows missing original commitUtcMs return CORRUPT_OR_MISSING_RECEIPT.
            guard !capRows.isEmpty else {
                return UndoOutcome(status: .corruptOrMissingReceipt)
            }
            var records: [DoseCaptureRecord] = []
            for (_, payload) in capRows {
                guard let rec = try? DoseCaptureRecord.decode(payload),
                      let commitMs = rec.commitUtcMs else {
                    return UndoOutcome(status: .corruptOrMissingReceipt)
                }
                let deadlineMs = rec.undoDeadlineUtcMs ?? (commitMs + IntakeCommit.undoWindowMs)
                let age = nowUtcMs - commitMs
                if age < 0 || nowUtcMs >= deadlineMs || age >= IntakeCommit.undoWindowMs {
                    return UndoOutcome(status: .expired)
                }
                if let change = try laterChange(db, toDose: rec.original.id) { return UndoOutcome(status: .changedSince, inTheWay: change) }
                records.append(rec)
            }
            var deletedIds: [String] = []
            let operation = try takeBackOperation(db, of: records.map(\.original.id), operationId: operationId)
            for rec in records.sorted(by: { $0.original.id < $1.original.id }) {
                if try removeDose(db, rec.original.id, journalOnly: false, operation) { deletedIds.append(rec.original.id) }
            }
            if !deletedIds.isEmpty { try bumpJournalRevision(db) }
            return UndoOutcome(status: deletedIds.isEmpty ? .alreadyUndone : .undone,
                               removedCount: deletedIds.count, removedDoseIds: deletedIds)
        }
        if outcome.removedCount > 0 { noteCommitted() }
        return outcome
    }

    private func takeBackOperation(_ db: Database, of ids: [String], operationId: String) throws -> UndoOperation {
        let doses = try ids.compactMap { try doseById(db, $0) }
        return try tap(db, id: operationId, .dose, .takenBack, name: doses.isEmpty ? "" : UndoOperation.name(of: doses),
                       counts: ["doses": doses.count])
    }

    /// Removes every dose of a receipt inside its window, gives back what they took, and marks the receipt, or changes nothing. **Every Undo
    /// of a save of doses goes through here:** the notice, the list of what can be undone, Today and the widgets, on both phones. It takes
    /// back that one save. What the user did to one of its doses since is another act, which this would lose, so it stands in the way.
    private func takeBack(_ db: Database, _ receipt: StackConfirmReceipt, operationId: String, nowUtcMs: Int64) throws -> UndoOutcome {
        if receipt.status == "UNDONE" { return UndoOutcome(status: .alreadyUndone) }
        guard receipt.isUndoable(nowUtcMs: nowUtcMs) else { return UndoOutcome(status: .expired) }
        let ownerIds = receipt.insertedDoseIds
        guard !ownerIds.isEmpty else { return UndoOutcome(status: .corruptOrMissingReceipt) }
        let there = try ownerIds.compactMap { try doseById(db, $0) }, areGone = try ownerIds.allSatisfy { id in
            try there.contains { $0.id == id } || capture(db, id)?.retirement != nil
        }
        // Nothing of it is left to take back, whoever took it away.
        if there.isEmpty { return UndoOutcome(status: areGone ? .alreadyUndone : .ownershipMismatch) }
        if let change = try laterChange(db, toDosesOf: receipt) { return UndoOutcome(status: .changedSince, inTheWay: change) }
        guard areGone, there.allSatisfy({ $0.stackCaptureId == receipt.stackCaptureId }) else { return UndoOutcome(status: .ownershipMismatch) }
        let deletedIds = try takeOut(db, receipt, operationId: operationId)
        try bumpJournalRevision(db)
        return UndoOutcome(status: .undone, removedCount: deletedIds.count, removedDoseIds: deletedIds)
    }

    /// The doses of a receipt that are still there go, with what they took, and the receipt says so. Returns their ids. Whoever undoes
    /// asks first whether one of them cannot be read. What a stop left is finished here without asking, so such a one is passed
    /// over: an error would come back at every read of a day.
    private func takeOut(_ db: Database, _ receipt: StackConfirmReceipt, operationId: String) throws -> [String] {
        let live = try receipt.insertedDoseIds.filter { id in
            guard let dose = try doseById(db, id), dose.unreadable == nil else { return false }
            return dose.stackCaptureId == receipt.stackCaptureId
        }.sorted()
        let operation = try takeBackOperation(db, of: live, operationId: operationId)
        for id in live { _ = try removeDose(db, id, journalOnly: false, operation) }
        try writeReceipt(db, receipt.with(status: "UNDONE"), key: "stackReceipt:\(receipt.stackCaptureId)")
        return live
    }

    public func saveProgramBundle(_ draft: ProgramDraft) throws -> ProgramBundleSaveResult {
        try draft.check()
        let saved = try writer.write { db -> ProgramBundleSaveResult in
            let customs = try customCompounds(db), all = try schedules(db), stored = try program(db, draft.programId)
            let named = Set(draft.schedules.map(\.id)), removed = Set(draft.removedScheduleIds)
            for schedule in all where named.contains(schedule.id) || removed.contains(schedule.id) {
                // A dose from before programs belongs to none, and can join this one.
                let isOurs = schedule.programId == draft.programId || (schedule.programId == nil && named.contains(schedule.id))
                guard isOurs else { throw PkInvalidArgument("The \(try compoundName(db, schedule.compoundId)) dose belongs to another program.", forTheUser: true) }
            }
            let before = all.filter { $0.programId == draft.programId }
            let doses = try draft.schedules.map { given -> DoseSchedule in
                let was = all.first { $0.id == given.id }
                var dose = BiohackStoreValidation.dated(
                    BiohackStoreValidation.withUnsaid(given, stored: was, unsaid: draft.unsaid[given.id] ?? [], zone: zone), stored: was, zone: zone)
                dose.programId = draft.programId
                dose.active = draft.active ?? was?.active ?? given.active
                if dose.stackRecipeId == nil { dose.stackRecipeId = draft.stackRecipe?.id ?? stored?.stackRecipeId }
                if dose.trialId == nil { dose.trialId = draft.trial?.protocolSpec.trialId ?? stored?.trialId }
                return try BiohackStoreValidation.validateSchedule(dose, customCompounds: customs)
            }
            // Pausing or resuming here is of the whole program. Otherwise the doses that the form does not know are left alone.
            var others = before.filter { !named.contains($0.id) && !removed.contains($0.id) }
            let switched = draft.active == stored?.active ? nil : draft.active
            if let switched { for index in others.indices { others[index].active = switched } }
            try pkRequire(!doses.isEmpty || !others.isEmpty, "A program needs at least one dose. To take the last one out, delete the program.", forTheUser: true)
            let row = try ProgramRecord(draft, of: doses + others, stored: stored, before: before, zone: zone, nowSec: clock()) {
                try compoundName(db, $0)
            }
            let operation = try tap(db, .program, stored == nil ? .added : .changed, name: row.title)
            if let recipe = draft.stackRecipe { try writeStackRecipe(db, recipe, operation) }
            try writeProgram(db, row, operation)
            for schedule in doses { try writeSchedule(db, schedule, operation, priorProgram: stored) }
            if let switched { for other in others { try switchSchedule(db, other.id, to: switched, operation, priorProgram: stored) } }
            try removeSchedules(db, before.map(\.id).filter(removed.contains), operation)
            // A trial that is there has gone on since its form opened, so it is not written back.
            if let trial = draft.trial, try !isStored(db, .trials, trial.protocolSpec.trialId) {
                try checkTrialUnit(db, trial)
                try writeTrial(db, trial, operation)
            }
            try bumpJournalRevision(db)
            return ProgramBundleSaveResult(program: row, stackRecipe: draft.stackRecipe, schedules: doses, trial: draft.trial,
                                           untouched: others.map(\.id))
        }
        noteCommitted()
        return saved
    }

    public func setProgramActive(_ id: String, _ active: Bool) throws -> Bool {
        let isThere = try writer.write { db -> Bool in
            let stored = try program(db, id)
            let doses = try schedules(db).filter { $0.programId == id || ($0.id == id && $0.programId == nil) }
            guard let name = try stored?.title ?? doses.first.map({ try compoundName(db, $0.compoundId) }) else { return false }
            let operation = try tap(db, .program, .changed, name: name)
            if var row = stored, row.active != active {
                (row.active, row.updatedAtEpochSec) = (active, clock())
                try writeProgram(db, row, operation)
            }
            for dose in doses where dose.active != active { try switchSchedule(db, dose.id, to: active, operation, priorProgram: stored) }
            try bumpJournalRevision(db)
            return true
        }
        if isThere { noteCommitted() }
        return isThere
    }

    public func endProgram(_ id: String, nowEpochSec: Int64, zone asked: PkZone? = nil) throws -> Bool {
        let here = asked ?? self.zone
        let isThere = try writer.write { db -> Bool in
            let stored = try program(db, id)
            let doses = try schedules(db).filter { $0.programId == id || ($0.id == id && $0.programId == nil) }
            guard let name = try stored?.title ?? doses.first.map({ try compoundName(db, $0.compoundId) }) else { return false }
            let operation = try tap(db, .program, .changed, name: name)
            // The day it ended on, and never a day before it began: a row that says otherwise cannot be read back.
            let today = DoseDueSlots.logicalDay(nowSec: nowEpochSec, zone: here)
            if var row = stored {
                let ends = max(today, PkLocalDate(iso: row.startDayIso) ?? today).description
                if row.endDayIso != ends {
                    (row.endDayIso, row.updatedAtEpochSec) = (ends, clock())
                    try writeProgram(db, row, operation)
                }
            }
            for schedule in doses where (schedule.endEpochSec ?? Int64.max) > nowEpochSec {
                try endSchedule(db, schedule.id, at: nowEpochSec, operation)
            }
            try bumpJournalRevision(db)
            return true
        }
        if isThere { noteCommitted() }
        return isThere
    }

    public func saveProgramBundle(_ program: ProgramRecord, stackRecipe: StackRecipeRecord?, schedules: [DoseSchedule],
                                  trial: TrialRecord?) throws -> ProgramBundleSaveResult {
        try saveProgramBundle(program, stackRecipe: stackRecipe, schedules: schedules, trial: trial, unsaid: [:])
    }

    /// With a program's own row that the caller made. It goes once both phones send a `ProgramDraft`.
    public func saveProgramBundle(_ program: ProgramRecord, stackRecipe: StackRecipeRecord?, schedules given: [DoseSchedule],
                                  trial: TrialRecord?, unsaid: [String: Set<ScheduleField>]) throws -> ProgramBundleSaveResult {
        let saved = try writer.write { db -> [DoseSchedule] in
            let customs = try customCompounds(db), all = try schedules(db), stored = try self.program(db, program.id)
            let linked = try given.map { schedule -> DoseSchedule in
                let was = all.first { $0.id == schedule.id }
                var copy = BiohackStoreValidation.dated(
                    BiohackStoreValidation.withUnsaid(schedule, stored: was, unsaid: unsaid[schedule.id] ?? [], zone: zone), stored: was, zone: zone)
                copy.programId = program.id
                if copy.stackRecipeId == nil { copy.stackRecipeId = stackRecipe?.id ?? program.stackRecipeId }
                if copy.trialId == nil { copy.trialId = trial?.protocolSpec.trialId ?? program.trialId }
                return try BiohackStoreValidation.validateSchedule(copy, customCompounds: customs)
            }
            let operation = try tap(db, .program, isStored(db, .programs, program.id) ? .changed : .added, name: program.title)
            if let stackRecipe { try writeStackRecipe(db, stackRecipe, operation) }
            try writeProgram(db, program, operation)
            let explicitPausedAt = !program.active && program.updatedAtEpochSec > 0 ? program.updatedAtEpochSec : nil
            for schedule in linked {
                try writeSchedule(db, schedule, operation, pausedAtEpochSec: explicitPausedAt,
                                  explicitProgramTimestamp: explicitPausedAt != nil, priorProgram: stored)
            }
            if let trial {
                try checkTrialUnit(db, trial)
                try writeTrial(db, trial, operation)
            }
            try bumpJournalRevision(db)
            return linked
        }
        noteCommitted()
        return ProgramBundleSaveResult(program: program, stackRecipe: stackRecipe, schedules: saved, trial: trial)
    }

    public func listCustomBehaviours(activeOnly: Bool) throws -> [CustomBehaviourRecord] {
        try writer.read { db in
            let sql = activeOnly
                ? "SELECT payload FROM \(S.tableCustomBehaviours) WHERE active = 1 ORDER BY created_at ASC, id ASC"
                : "SELECT payload FROM \(S.tableCustomBehaviours) ORDER BY created_at ASC, id ASC"
            return try rows(db, sql) { try BiohackJsonCodec.decodeCustomBehaviour(SqlCell.text($0, 0) ?? "") }
        }
    }

    public func saveCustomBehaviour(_ item: CustomBehaviourRecord) throws {
        try writer.write { db in
            try writeCustomBehaviour(db, item, try tap(db, .behaviours, isStored(db, .behaviours, item.id) ? .changed : .added, name: item.title))
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    private func writeCustomBehaviour(_ db: Database, _ b: CustomBehaviourRecord, _ operation: UndoOperation?) throws {
        try change(db, .behaviours, b.id, operation) {
            try db.execute(sql: """
                INSERT OR REPLACE INTO \(S.tableCustomBehaviours)
                (id, title, prompt, answer_kind, linked_confounder, active, payload, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, arguments: [b.id, b.title, b.prompt, b.answerKind.rawValue, b.linkedConfounder?.rawValue,
                                 b.active ? 1 : 0, try BiohackJsonCodec.encodeCustomBehaviour(b),
                                 b.createdAtEpochSec, b.updatedAtEpochSec])
        }
    }

    public func deleteCustomBehaviour(_ id: String) throws -> Bool {
        let removed = try writer.write { db -> Bool in
            guard let behaviour = try toDelete(db, .behaviours, id) else { return false }
            try delete(db, .behaviours, id, try tap(db, .behaviours, .deleted, name: behaviour.text("title") ?? ""))
            try bumpJournalRevision(db)
            return true
        }
        if removed { noteCommitted() }
        return removed
    }

    public func replaceCustomBehaviours(_ items: [CustomBehaviourRecord]) throws -> Int {
        try writer.write { db in
            let operation = try tap(db, .behaviours, .changed, name: "")
            let kept = Set(items.map(\.id))
            for id in try String.fetchAll(db, sql: "SELECT id FROM \(S.tableCustomBehaviours) ORDER BY id") where !kept.contains(id) {
                try delete(db, .behaviours, id, operation)
            }
            for item in items { try writeCustomBehaviour(db, item, operation) }
            try bumpJournalRevision(db)
        }
        noteCommitted()
        return items.count
    }

    public func hasPendingRecovery() throws -> Bool {
        try writer.read { db in
            let hasTable = (try Bool.fetchOne(
                db,
                sql: "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
                arguments: [S.tableRecovery]
            )) == true
            guard hasTable else { return false }
            let ids = try String.fetchAll(db, sql: "SELECT id FROM \(S.tableRecovery)")
            return ids.contains { !Self.isReceiptRecoveryKey($0) }
        }
    }

    /// Runs `PRAGMA wal_checkpoint(TRUNCATE)` on the live writer so the main file is flushed with an empty `-wal`.
    @discardableResult
    package func checkpointWalTruncate() throws -> (busy: Int, logFrames: Int, checkpointedFrames: Int) {
        var walBusy = 0
        var walLog = 0
        var walCheckpointed = 0
        try writer.writeWithoutTransaction { db in
            if let row = try Row.fetchOne(db, sql: "PRAGMA wal_checkpoint(TRUNCATE)") {
                walBusy = SqlCell.int(row, 0)
                walLog = SqlCell.int(row, 1)
                walCheckpointed = SqlCell.int(row, 2)
            }
        }
        return (walBusy, walLog, walCheckpointed)
    }

    public func backupSnapshot(to path: String) throws -> BackupSnapshotResult {
        let (busy, _, _) = try checkpointWalTruncate()
        if busy != 0 {
            throw BiohackStoreError.illegalState("WAL checkpoint busy (\(busy)); refusing backup snapshot.")
        }
        return try Self.backupSnapshot(fromPath: writer.path, toPath: path)
    }

    /// Read both indexes and the current owner in one SQLite snapshot. A replayable
    /// request alone says nothing about whether this operation can still be undone.
    public func pendingWidgetTake(requestId: String, card: String, generation: Int64, nowMs: Int64) throws -> IntakeUndoReceipt? {
        try writer.read { db in
            guard let saved = try receipt(db, key: "confirmReq:\(requestId)"), saved.status == "COMMITTED",
                  saved.requestId == requestId, saved.payloadHash == card, saved.expectedGeneration == generation,
                  saved.operationId == "confirm:\(saved.stackCaptureId)",
                  try receipt(db, key: "stackReceipt:\(saved.stackCaptureId)") == saved,
                  saved.insertedDoseIds.count == 1, let id = saved.insertedDoseIds.first,
                  let record = try capture(db, id), record.retirement == nil, !record.isBare,
                  record.original.stackCaptureId == saved.stackCaptureId,
                  try doseById(db, id)?.stackCaptureId == saved.stackCaptureId,
                  try laterChange(db, toDose: id) == nil,
                  let slot = record.original.externalRefId, let schedule = record.original.scheduleId,
                  let effect = saved.stockLotEffects.first(where: { $0.doseId == id }) else { return nil }
            let answer = IntakeUndoReceipt(doseId: id, slotKey: slot, scheduleId: schedule, compoundId: record.original.compoundId,
                compoundName: record.original.compoundName, creditedStock: effect.appliedStock, committedAtMs: saved.commitUtcMs,
                lotCountedShort: effect.lotCountedShort, widgetRequestId: requestId)
            guard answer.isUndoable(nowMs: nowMs), saved.commitUtcMs <= Int64.max - IntakeCommit.undoWindowMs,
                  answer.undoClosesAtMs == saved.undoDeadlineUtcMs else { return nil }
            return answer
        }
    }

    /// Checks `confirmReq:<requestId>` idempotency before running lot-size blockers so retries of the last dose
    /// in a depleted vial return `REPLAYED` / `UNDONE` instead of `lotTooSmall`.
    public func existingCommitReceipt(requestId: String, payloadHash: String?) throws -> StackConfirmReceipt? {
        try writer.read { db in try existingCommitReceipt(db, requestId: requestId, payloadHash: payloadHash) }
    }

    private func existingCommitReceipt(_ db: Database, requestId: String?, payloadHash: String?) throws -> StackConfirmReceipt? {
        guard let requestId, !requestId.isKotlinBlank, let existing = try receipt(db, key: "confirmReq:\(requestId)") else { return nil }
        if let payloadHash, let prevHash = existing.payloadHash, payloadHash != prevHash {
            throw BiohackStoreError.draftHashMismatch
        }
        let live = try receipt(db, key: "stackReceipt:\(existing.stackCaptureId)")
        let allRetired = try existing.insertedDoseIds.allSatisfy { try capture(db, $0)?.retirement != nil }
        return existing.with(status: live?.status == "UNDONE" || allRetired ? "UNDONE" : "REPLAYED")
    }

    /// Stores one dose and its receipt in one transaction. `takenFromVial` holds the dose's id when the user said yes to "Was it taken
    /// from this vial?" (`VialRule.check`), and is nil from a caller that cannot ask: the dose is stored then. When the slot it is for has its dose by now, nothing is stored: the receipt says
    /// `ALREADY_LOGGED` and names that dose.
    ///
    /// `requestId` is made once, when the form opens, and is the same for every tap on its button. A tap that arrives a second
    /// time gets the first receipt, and nothing is stored. A new id is a new dose.
    public func commitDoseWithReceipt(
        _ event: DoseEvent,
        stackCaptureId: String,
        commitUtcMs: Int64,
        requestId: String,
        payloadHash: String? = nil,
        takenFromVial: Set<String>? = nil
    ) throws -> StackConfirmReceipt {
        try pkRequire(!requestId.isKotlinBlank, Self.noRequestId)
        let given = stampCaptureOffsetIfMissing(event, zone)
        func receipt(_ status: String, _ doseId: String, _ effects: [StockLotEffect]) -> StackConfirmReceipt {
            StackConfirmReceipt(stackCaptureId: stackCaptureId, requestId: requestId, payloadHash: payloadHash,
                                operationId: "commit:\(stackCaptureId)", insertedDoseIds: [doseId], stockLotEffects: effects,
                                commitUtcMs: commitUtcMs, undoDeadlineUtcMs: commitUtcMs + IntakeCommit.undoWindowMs, status: status)
        }
        let (answer, isNew) = try writer.write { db -> (StackConfirmReceipt, Bool) in
            if let replay = try existingCommitReceipt(db, requestId: requestId, payloadHash: payloadHash) { return (replay, false) }
            let dose = try underItsDay(db, given)
            if let filledBy = try holder(db, of: dose) { return (receipt("ALREADY_LOGGED", filledBy, []), false) }
            if try doseById(db, dose.id) != nil { throw DoseStackCommitError(index: 0, dose, .alreadySaved) }
            let effect = try saveUnderReceipt(db, dose, index: 0, stackCaptureId: stackCaptureId, commitUtcMs: commitUtcMs,
                                              takenFromVial: takenFromVial?.contains(dose.id) ?? true)
            let saved = receipt("COMMITTED", dose.id, [effect])
            try writeCommitReceipt(db, saved)
            try finishDoseWrite(db)
            return (saved, true)
        }
        if isNew { noteCommitted() }
        return answer
    }

    /// Commits every dose of a stack or none of them, under one receipt, so one Undo (`deleteStackForUndoMs`) removes them
    /// all and refills their vials. Doses that share a vial are checked together against what is left in it. A refusal is a
    /// `DoseStackCommitError` naming the dose. `requestId` is that of `commitDoseWithReceipt`: one for the whole save.
    ///
    /// `recipe` is stored with them, and has an Undo of its own: taking back the doses does not take back a recipe the user named.
    ///
    /// `groups` names the group a dose is of, by the dose's id. One save can hold several, and doses of none beside them.
    /// `ownIds` are the doses whose id the form made from what they are, such as a check-in's coffee of 08:00. Such a dose that is
    /// stored already, or that the user took away, is the same one again: it is left as it is, and the receipt does not name it.
    /// When nothing else is left to store the receipt is `ALREADY_LOGGED`.
    public func commitDoseStackWithReceipt(
        _ events: [DoseEvent],
        stackCaptureId: String,
        commitUtcMs: Int64,
        requestId: String,
        payloadHash: String? = nil,
        takenFromVial: Set<String>? = nil,
        recipe: StackRecipeRecord? = nil,
        groups: [String: StackRecipe] = [:],
        ownIds: Set<String> = []
    ) throws -> StackConfirmReceipt {
        try pkRequire(!requestId.isKotlinBlank, Self.noRequestId)
        try pkRequire(!stackCaptureId.isKotlinBlank, "A stack needs an id to be undone by.")
        try pkRequire(!events.isEmpty && Set(events.map(\.id)).count == events.count, "A stack needs at least one dose, each with its own id.")
        let given = events.map { stampCaptureOffsetIfMissing($0, zone) }
        let (receipt, isNew) = try writer.write { db -> (StackConfirmReceipt, Bool) in
            if let replay = try existingCommitReceipt(db, requestId: requestId, payloadHash: payloadHash) { return (replay, false) }
            let fresh = try given.filter { dose in try !ownIds.contains(dose.id) || (doseById(db, dose.id) == nil && capture(db, dose.id) == nil) }
            let doses = try inTheirGroups(db, fresh.map { try underItsDay(db, $0) }, groups)
            // A refusal names the dose by its place in what was sent.
            let places = Dictionary(uniqueKeysWithValues: given.enumerated().map { ($1.id, $0) })
            // Each slot is asked about before the first dose is stored (`holder`).
            var slots = Set<String>()
            for dose in doses {
                let index = places[dose.id] ?? 0
                if try doseById(db, dose.id) != nil { throw DoseStackCommitError(index: index, dose, .alreadySaved) }
                try refuseTakenSlot(db, dose, index: index)
                if let ref = dose.externalRefId, !slots.insert(ref).inserted { throw DoseStackCommitError(index: index, dose, .slotAlreadyLogged) }
            }
            let effects = try doses.map { dose in
                try saveUnderReceipt(db, dose, index: places[dose.id] ?? 0, stackCaptureId: stackCaptureId, commitUtcMs: commitUtcMs,
                                     takenFromVial: takenFromVial?.contains(dose.id) ?? true)
            }
            let saved = StackConfirmReceipt(
                stackCaptureId: stackCaptureId, requestId: requestId, payloadHash: payloadHash,
                operationId: "commit:\(stackCaptureId)", insertedDoseIds: doses.map(\.id), stockLotEffects: effects,
                commitUtcMs: commitUtcMs, undoDeadlineUtcMs: commitUtcMs + IntakeCommit.undoWindowMs,
                status: doses.isEmpty ? "ALREADY_LOGGED" : "COMMITTED")
            guard !doses.isEmpty else { return (saved, false) }
            try writeCommitReceipt(db, saved)
            if let recipe {
                try writeStackRecipe(db, recipe, try tap(db, .recipe, isStored(db, .recipes, recipe.id) ? .changed : .added, name: recipe.name))
            }
            try finishDoseWrite(db)
            return (saved, true)
        }
        if isNew { noteCommitted() }
        return receipt
    }

    /// `doses` with the group each is saved in (`DoseEvent.stack`).
    private func inTheirGroups(_ db: Database, _ doses: [DoseEvent], _ groups: [String: StackRecipe]) throws -> [DoseEvent] {
        var out = doses, seen = Set<StackRecipe>()
        for recipe in doses.compactMap({ groups[$0.id] }) where seen.insert(recipe).inserted {
            let members = doses.filter { groups[$0.id] == recipe }
            try pkRequire(members.allSatisfy { $0.externalRefId == nil }, "A dose that was due is in no group of its own making.")
            let stacked = try prepareDoseStack(recipe: recipe, events: members, captured: { _ in nil }, saved: { try doseById(db, $0) },
                                               history: { try namedStacks(db) })
            for dose in stacked { if let place = out.firstIndex(where: { $0.id == dose.id }) { out[place] = dose } }
        }
        return out
    }

    private static let noRequestId = "A dose is saved under the id that its form made when it opened."

    /// Stores one dose, and what it takes from its vial. The receipt that follows is its copy for Undo, so the rows keep none.
    /// Whatever stops it says which dose it was.
    private func saveUnderReceipt(_ db: Database, _ dose: DoseEvent, index: Int, stackCaptureId: String, commitUtcMs: Int64,
                                  takenFromVial: Bool) throws -> StockLotEffect {
        let deadline = commitUtcMs + IntakeCommit.undoWindowMs
        do {
            var stored = try measured(db, dose, index: index)
            stored.stackCaptureId = stackCaptureId
            try insertDose(db, stored, nil)
            let effect = try captureDose(db, stored, receiptExpiresAtEpochSec: PkLocalDate.floorDiv(deadline, 1_000), commitUtcMs: commitUtcMs,
                                         undoDeadlineUtcMs: deadline, index: index, takenFromVial: takenFromVial, nil)
            try storeCheck(try doseById(db, stored.id) == stored, "It did not read back as saved.")
            return effect
        } catch let refusal as DoseStackCommitError {
            throw refusal
        } catch {
            throw DoseStackCommitError(index: index, compoundName: dose.compoundName, error)
        }
    }

    /// The receipt under both of its keys: the stack's, which Undo reads, and the request's, which a retry reads.
    private func writeCommitReceipt(_ db: Database, _ receipt: StackConfirmReceipt) throws {
        try writeReceipt(db, receipt, key: "stackReceipt:\(receipt.stackCaptureId)")
        if let requestId = receipt.requestId, !requestId.isKotlinBlank { try writeReceipt(db, receipt, key: "confirmReq:\(requestId)") }
    }

    private func writeReceipt(_ db: Database, _ receipt: StackConfirmReceipt, key: String) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        try upsertPayload(db, S.tableRecovery, key, String(decoding: try encoder.encode(receipt), as: UTF8.self))
    }

    /// "Delete everything". The copies kept from before an upgrade hold the same records, so they go first: if one cannot be
    /// deleted, nothing is, and the user is not told that all of it is gone.
    public func clearAll() throws {
        if writer.path != ":memory:" { try JournalFile.removeAllBeside(writer.path) }
        try writer.write { db in
            try clearAllLocked(db)
            try bumpJournalRevision(db)
        }
        noteCommitted()
    }

    private func clearAllLocked(_ db: Database) throws {
        SchedulePauseBook.shared.removeStore(pauseBookId)
        try BiohackSchema.ensureTwinStateTable(db)
        for table in [S.tableUndo, S.tableCaptures, S.tableRecovery, S.tableStack, S.tableDoseNotes, S.tableDoses, S.tableFoodSuppressions,
                      S.tableScheduleSteps, S.tableDoseSchedules, S.tableCustomCompounds, S.tableCompoundOverrides, S.tablePresets,
                      S.tableInventory, S.tableInventoryLots, S.tableStackRecipes, S.tablePrograms, S.tableCustomBehaviours,
                      S.tableTrials, S.tableEvidence, S.tableMetabolic, S.tableSailing, S.tableBiomarkers,
                      S.tableTwinState] {
            try db.execute(sql: "DELETE FROM \(table)")
        }
    }
}

extension VialNames {
    private typealias S = BiohackSchema

    /// The names on record. When the record is there and cannot be read, the vials that are there say which names are taken, so that
    /// the next save never gives one of theirs away.
    static func read(_ db: Database) throws -> VialNames {
        guard let row = try Row.fetchOne(db, sql: "SELECT payload_json FROM \(S.tableTwinState) WHERE state_key = ? LIMIT 1",
                                         arguments: [stateKey]) else { return VialNames() }
        if let names = SqlCell.text(row, 0).flatMap(VialNames.init(readable:)) { return names }
        return VialNames(of: try Row.fetchAll(db, sql: "SELECT id, label FROM \(S.tableInventoryLots) ORDER BY id").map {
            (id: SqlCell.text($0, 0) ?? "", label: SqlCell.text($0, 1) ?? "")
        })
    }

    /// The row carries no time, as the one for places does not: the same names then give the same backup.
    func write(_ db: Database) throws {
        try db.execute(sql: "INSERT OR REPLACE INTO \(S.tableTwinState) (state_key, schema_version, payload_json, updated_epoch_sec) " +
                       "VALUES (?, ?, ?, 0)", arguments: [Self.stateKey, Self.schemaVersion, try json()])
    }

    /// Claims the name of every stored vial that has none on record yet: the vials of an older file, and those of a backup.
    /// The user's own names go first, so no letter is given that one of them already has. Then the vials that Goose had named
    /// get letters, in the order they were added. Only a name changes, and only where `claim` gives another one.
    static func settle(_ db: Database, from start: VialNames? = nil) throws {
        let stored = try read(db)
        var names = start ?? stored
        let customs = try Row.fetchAll(db, sql: "SELECT payload FROM \(S.tableCustomCompounds) ORDER BY id")
            .compactMap { try? BiohackJsonCodec.decodeCustomCompound(SqlCell.text($0, 0) ?? "") }
        let vials = try Row.fetchAll(db, sql: "SELECT id, compound_id, label FROM \(S.tableInventoryLots) " +
                                     "ORDER BY COALESCE(reconstituted_at_sec, updated_at), id")
            .map { row -> (id: String, label: String, compoundNames: Set<String>) in
                (SqlCell.text(row, 0) ?? "", SqlCell.text(row, 2) ?? "",
                 compoundNames(SqlCell.text(row, 1) ?? "", customCompounds: customs))
            }
        let own = vials.filter { !isMadeByGoose($0.label, compoundNames: $0.compoundNames) }
        let goose = vials.filter { isMadeByGoose($0.label, compoundNames: $0.compoundNames) }
        for vial in own + goose {
            let name = names.claim(vial.label, for: vial.id, compoundNames: vial.compoundNames)
            if name != vial.label {
                try db.execute(sql: "UPDATE \(S.tableInventoryLots) SET label = ? WHERE id = ?", arguments: [name, vial.id])
            }
        }
        if names != stored { try names.write(db) }
    }
}
