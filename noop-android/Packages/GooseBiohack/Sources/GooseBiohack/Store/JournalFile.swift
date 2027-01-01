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

// The dose journal as a file: the journals kept beside it, and the ways out when it does not open (`JournalHold`). Nothing here
// deletes a journal that did not open, or writes over it. It is moved aside, and kept for 30 days from when one opens again.
//
// A restore is a folder beside the journal. Everything is made ready in it first. Giving the folder its last name decides the
// restore, and from then on each step is read off the files that are there, so any later open finishes it, however often it is
// cut short:
//
//     .goose-journal-restore.unpacking/   a backup being checked. Nothing is decided, and the next check throws it away
//     .goose-journal-restore.checked/     a whole, checked journal of this version, waiting for the user's yes
//     .goose-journal-restore/             decided
//         <journal>                       still to be put in place. While it is here, what stands in its place is the one it replaces
//         shut/  back/                    the one it replaces, moved here with its sidecars: it did not open, or the user went back
//                                         from it to an earlier one (`JournalCopy.Kind`)
//         shut-<ms>/  back-<ms>/          the same, once a journal has opened again at <ms>
//         kept/                           the copy that the backup's own update kept, when the backup was older
//
// Going back to a journal that Goose kept is such a restore too. It is a copy of the kept one that is made ready.

public enum JournalFile {
    /// SQLite's files beside a journal that can hold records of it. `-shm` holds none and is made again.
    private static let sidecars = ["-wal", "-journal"]
    /// How long a journal is kept beside the one in use. The first start after that deletes it.
    static let keptForMs: Int64 = 30 * 86_400_000

    /// Where everything of one journal lies.
    fileprivate struct Places {
        let journal: URL
        var name: String { journal.lastPathComponent }
        var folder: URL { journal.deletingLastPathComponent() }
        /// The folder the strap's store uses for its own copies too (`WhoopStore.createPreMigrationSnapshot`). The journal's are
        /// told apart by its file name.
        var copies: URL { folder.appendingPathComponent(".goose-pre-migration", isDirectory: true) }
        var unpacking: URL { restore(".unpacking") }
        var checked: URL { restore(".checked") }
        var decided: URL { restore("") }

        init(_ path: String) { journal = URL(fileURLWithPath: path) }

        /// `goose_biohack.sqlite-pre-v`, and the same for the other kinds.
        func start(of kind: JournalCopy.Kind) -> String { "\(name)-\(kind.rawValue)-v" }
        func copy(_ kind: JournalCopy.Kind, version: Int, _ madeAtMs: Int64) -> URL {
            copies.appendingPathComponent("\(start(of: kind))\(version)-\(madeAtMs).sqlite")
        }

        private func restore(_ state: String) -> URL { folder.appendingPathComponent(".goose-journal-restore" + state, isDirectory: true) }
    }

    // MARK: Save the journal file

    /// The files as they are on the phone. Nothing is opened, so this works for any file and changes none. The journal at `path` is the
    /// first of them, or there are none. It throws when something of that journal is there and cannot be looked at. Earlier ones that cannot
    /// be looked at do not hold it back: the list says that they are not in it.
    public static func toSave(_ path: String) throws -> JournalFilesToSave {
        func whole(_ journal: String) throws -> [String] {
            try ([""] + sidecars).map { journal + $0 }.filter { try (sizeIfThere($0) ?? 0) > 0 }
        }
        let its = try whole(path)
        guard its.first == path else { return JournalFilesToSave(paths: [], earlier: .nothing, isLost: !its.isEmpty) }
        let earlier = try? SqliteBiohackStore.journalCopies(beside: path).filter { !$0.didNotOpen }.flatMap { try whole($0.path) }
        return JournalFilesToSave(paths: its + (earlier ?? []), earlier: earlier.map { $0.isEmpty ? .nothing : .listed } ?? .notReadable)
    }

    // MARK: Restore a backup

    /// Unpacks the journal of a backup, checks it as every restore does (`NoopBakArchive.validate`), and brings it to this
    /// version by the ordinary open, which keeps its copy first. The journal on the phone is not touched. What comes back is what
    /// the user has to agree to. Throws a `JournalRestoreRefusal`.
    public static func checkBackup(_ archive: String, for path: String, zone: PkZone, nowMs: Int64) async throws -> JournalRestoreOffer {
        let places = Places(path), fm = FileManager.default
        do {
            try discardChecked(path)
            try fm.createDirectory(at: places.unpacking, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            let unpacked = places.unpacking.appendingPathComponent("backup", isDirectory: true)
            let ready = places.unpacking.appendingPathComponent("ready", isDirectory: true)
            guard size(URL(fileURLWithPath: archive)) > 0 else { throw CocoaError(.fileReadUnknown) }  // the phone could not copy it here
            guard NoopBakArchive.isZip(archive) else { throw JournalRestoreRefusal.notABackup }
            do {
                guard try NoopBakArchive.validate(archiveAt: archive, into: unpacked.path, allowOversize: true) else {
                    throw JournalRestoreRefusal.noJournal
                }
            } catch let error as NoopBakArchive.ArchiveError where isOutOfSpace(error, near: path) {
                throw JournalRestoreRefusal.noSpace  // it says "incomplete" when the phone ran full while it unpacked
            }
            let journal = unpacked.appendingPathComponent(NoopBakArchive.restoredExtrasName)
                .appendingPathComponent(NoopBakArchive.journalEntry)
            if try NoopBakArchive.hasUnfinishedFoodWrite(journalAt: journal.path) { throw JournalRestoreRefusal.unfinishedMeal }
            let exportedAtMs = NoopBakArchive.optionalMetadata(unpacked.appendingPathComponent(NoopBakArchive.manifestEntry))?
                .optLong("exportedAt")
            let madeAtMs = exportedAtMs.flatMap { $0 > 0 ? $0 : nil }
            try fm.createDirectory(at: ready, withIntermediateDirectories: false, attributes: [.posixPermissions: 0o700])
            let candidate = ready.appendingPathComponent(places.name)
            try fm.moveItem(at: journal, to: candidate)
            try fm.removeItem(at: unpacked)  // the strap's store is in it, and can be large

            try await openWhole(candidate, zone: zone, nowMs: nowMs) { _ in }
            let ownCopies = Places(candidate.path).copies
            if fm.fileExists(atPath: ownCopies.path) { try fm.moveItem(at: ownCopies, to: ready.appendingPathComponent("kept")) }
            try setChecked(ready, Checked(madeAtMs: madeAtMs, replaces: .didNotOpen), in: places)
            return JournalRestoreOffer(madeAtMs: madeAtMs, zone: zone, nowMs: nowMs)
        } catch {
            let why = refusal(for: error, near: path)  // before the room that the backup took is free again
            try? fm.removeItem(at: places.unpacking)
            CoreAnalysis.PassLog.append("biohack: a backup was not restored: \(error)")
            throw why
        }
    }

    /// The twin of `checkBackup` for a journal that Goose kept beside the one in use: `copy` is its path in
    /// `SqliteBiohackStore.journalCopies`. A copy of it is made ready, so the kept one stays as it is, and so does the journal in use.
    public static func checkCopy(_ copy: String, for path: String, zone: PkZone, nowMs: Int64) async throws -> JournalRestoreOffer {
        let places = Places(path), fm = FileManager.default
        do {
            try discardChecked(path)
            guard let kept = try SqliteBiohackStore.journalCopies(beside: path).first(where: { $0.path == copy }) else {
                throw JournalRestoreRefusal.keptGone
            }
            let ready = places.unpacking.appendingPathComponent("ready", isDirectory: true)
            try fm.createDirectory(at: ready, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            let candidate = ready.appendingPathComponent(places.name)
            for suffix in sidecars + [""] where try sizeIfThere(kept.path + suffix) != nil {
                try fm.copyItem(atPath: kept.path + suffix, toPath: candidate.path + suffix)
            }
            let itsDoses = try await openWhole(candidate, zone: zone, nowMs: nowMs) { store in
                try await store.forgetMealChanges()
                return try await store.listAllDoses()
            }
            // Its own update kept a copy, and that one is on the phone already.
            let ownCopies = Places(candidate.path).copies
            if fm.fileExists(atPath: ownCopies.path) { try fm.removeItem(at: ownCopies) }
            try setChecked(ready, Checked(madeAtMs: kept.madeAtMs, replaces: .beforeGoingBack), in: places)
            return JournalRestoreOffer(goingBackTo: kept, dosesSince: await doses(in: path, notIn: itsDoses, zone: zone), zone: zone, nowMs: nowMs)
        } catch {
            let why = refusal(for: error, near: path).ofKept
            try? fm.removeItem(at: places.unpacking)
            CoreAnalysis.PassLog.append("biohack: a kept journal was not made ready: \(error)")
            throw why
        }
    }

    /// How many doses that the user logged are in the journal at `path` and not, or not the same, in `earlier`. Nil when that one cannot be
    /// read. The doses that meals give are not the journal's to lose.
    private static func doses(in path: String, notIn earlier: [DoseEvent], zone: PkZone) async -> Int? {
        // An older file has no zone with its doses, and its update gives them the phone's of now.
        func bare(_ dose: DoseEvent) -> DoseEvent {
            var dose = dose
            dose.utcOffsetSeconds = nil
            return dose
        }
        guard let store = try? SqliteBiohackStore(readOnlyPath: path, zone: zone, clock: { 0 }) else { return nil }
        let now = try? await store.listAllDoses()
        try? await store.close()
        let earlier = Set(earlier.map(bare))
        return now?.filter { !$0.sourceKind.isFoodDerived && !earlier.contains(bare($0)) }.count
    }

    /// The last step of both checks: what is in `ready` waits for the user's yes.
    private static func setChecked(_ ready: URL, _ checked: Checked, in places: Places) throws {
        let candidate = ready.appendingPathComponent(places.name)
        try JSONEncoder().encode(checked).write(to: ready.appendingPathComponent(Checked.file))
        try protect(candidate, like: places.journal)
        for file in [candidate, ready] { try flushToDisk(file) }
        try FileManager.default.moveItem(at: ready, to: places.checked)
        try? FileManager.default.removeItem(at: places.unpacking)
    }

    /// The user said no, or chose another backup.
    public static func discardChecked(_ path: String) throws {
        let places = Places(path)
        for left in [places.unpacking, places.checked] where FileManager.default.fileExists(atPath: left.path) {
            try FileManager.default.removeItem(at: left)
        }
    }

    /// Puts the journal that `checkBackup` or `checkCopy` made ready in the place of the one there, and opens it once. Nothing may have
    /// the journal open, and it does not matter whether the file in its place can be read. That one is kept for 30 days.
    ///
    /// Before the restore is decided this throws a `JournalRestoreRefusal` and the journal on the phone is as it was. After that
    /// it can only throw why the restored journal does not open, which has a hold like every open.
    ///
    /// The meals on the phone stay, and the doses that they give are worked out from them again (`MealDoses`). So the restored journal
    /// loses the mark that all of them are: it was made beside other meals. `mealDays`, where the caller knows it, is every day with a
    /// meal in the food log. Those days, and those of the doses in the journal that a meal gave, are left in it as a meal change that is
    /// not finished. The phone finishes that at its next start, as it finishes any (`PendingFoodWrite`).
    public static func restoreChecked(_ path: String, mealDays: [String]?, zone: PkZone, nowMs: Int64) async throws -> JournalRestoreDone {
        let places = Places(path), fm = FileManager.default
        let candidate = places.checked.appendingPathComponent(places.name)
        guard fm.fileExists(atPath: candidate.path) else { throw JournalRestoreRefusal.chooseAgain }
        let checked = Checked.read(in: places.checked)
        do {
            try await openWhole(candidate, zone: zone, nowMs: nowMs) { store in
                try await store.forgetMealDoses()
                if let mealDays { try await leaveMealDays(mealDays, in: store, zone: zone) }
            }
            try flushToDisk(candidate)
            try locked(places) {
                try putInPlace(places)  // an earlier one that was cut short
                try decide(places, nowMs: nowMs)
            }
        } catch {
            CoreAnalysis.PassLog.append("biohack: a checked backup was not put in place: \(error)")
            // Once the journal has left this folder the restore is decided. The open below then finishes it, or says why it cannot.
            if fm.fileExists(atPath: candidate.path) {
                let why = refusal(for: error, near: path)
                throw checked?.replaces == .beforeGoingBack ? why.ofKept : why
            }
        }
        do {
            // This open finishes the restore, and settles it when it succeeds.
            let store = try SqliteBiohackStore(path: path, zone: zone, clock: { PkLocalDate.floorDiv(nowMs, 1_000) },
                                               observesSuspensionNotifications: false)
            try await readThrough(store) { _ in }
        } catch {
            throw BiohackStoreError.keepingShut(error, path: path)
        }
        return JournalRestoreDone(madeAtMs: checked?.madeAtMs, wentBack: checked?.replaces == .beforeGoingBack, zone: zone, nowMs: nowMs)
    }

    /// Finishes a restore that was decided. Every open of the journal calls it before it looks at the file.
    static func finishRestore(_ path: String) throws {
        let places = Places(path)
        guard FileManager.default.fileExists(atPath: places.decided.path) else { return }
        try locked(places) { try putInPlace(places) }
    }

    /// A journal has opened, so the one that a restore moved aside goes to the kept ones, and its 30 days begin. A failure
    /// here never keeps the journal shut: the next open does the rest.
    static func settleRestore(_ path: String, nowMs: Int64) {
        let places = Places(path)
        guard FileManager.default.fileExists(atPath: places.decided.path) else { return }
        do { try locked(places) { try settle(places, nowMs: nowMs) } } catch {
            CoreAnalysis.PassLog.append("biohack: the journal that was replaced is not with the kept ones yet: \(error)")
        }
    }

    /// The decision is one rename. Before it nothing of the phone's journal has changed, after it the backup's takes its place.
    private static func decide(_ places: Places, nowMs: Int64) throws {
        let fm = FileManager.default
        if fm.fileExists(atPath: places.decided.path) {
            // The journal of an earlier restore did not open. What that one moved aside keeps a folder of its own.
            try closeReplaced(places, nowMs: nowMs)
            // What the next one replaces has to be known before it is there.
            let checked = places.decided.appendingPathComponent(Checked.file), next = places.checked.appendingPathComponent(Checked.file)
            if fm.fileExists(atPath: checked.path) { try fm.removeItem(at: checked) }
            if fm.fileExists(atPath: next.path) { try fm.moveItem(at: next, to: checked) }
            try fm.moveItem(at: places.checked.appendingPathComponent(places.name), to: places.decided.appendingPathComponent(places.name))
            try fm.removeItem(at: places.checked)
        } else {
            try fm.moveItem(at: places.checked, to: places.decided)
        }
        try flushToDisk(places.decided)
        try flushToDisk(places.folder)
    }

    /// While the next journal is in the folder, whatever stands in its place is the one it replaces. Each file is moved once, and
    /// never onto another.
    private static func putInPlace(_ places: Places) throws {
        let fm = FileManager.default
        let next = places.decided.appendingPathComponent(places.name)
        guard fm.fileExists(atPath: next.path) else { return }
        let kind = Checked.read(in: places.decided)?.replaces ?? .didNotOpen
        let replaced = places.decided.appendingPathComponent(kind.rawValue, isDirectory: true)
        try fm.createDirectory(at: replaced, withIntermediateDirectories: true)
        for suffix in sidecars + [""] where try sizeIfThere(places.journal.path + suffix) != nil {
            try fm.moveItem(atPath: places.journal.path + suffix, toPath: replaced.appendingPathComponent(places.name + suffix).path)
        }
        let index = places.journal.path + "-shm"
        if fm.fileExists(atPath: index) { try fm.removeItem(atPath: index) }
        try flushToDisk(replaced)
        try flushToDisk(places.folder)
        try fm.moveItem(at: next, to: places.journal)
        try flushToDisk(places.folder)
    }

    private static func settle(_ places: Places, nowMs: Int64) throws {
        let fm = FileManager.default
        guard !fm.fileExists(atPath: places.decided.appendingPathComponent(places.name).path) else { return }
        try closeReplaced(places, nowMs: nowMs)
        try fm.createDirectory(at: places.copies, withIntermediateDirectories: true)
        for folder in try fm.contentsOfDirectory(atPath: places.decided.path) {
            let from = places.decided.appendingPathComponent(folder, isDirectory: true)
            if let kind = replaceable.first(where: { folder.hasPrefix("\($0.rawValue)-") }), let ms = Int64(folder.dropFirst(kind.rawValue.count + 1)) {
                let kept = places.copy(kind, version: version(of: from.appendingPathComponent(places.name)), ms).path
                // The journal itself last, so one that is listed has all that belongs to it.
                for suffix in sidecars + [""] where try sizeIfThere(from.appendingPathComponent(places.name + suffix).path) != nil {
                    try fm.moveItem(atPath: from.appendingPathComponent(places.name + suffix).path, toPath: kept + suffix)
                    leaveOutOfDeviceBackup(URL(fileURLWithPath: kept + suffix))
                }
            } else if folder == "kept" {
                for name in try fm.contentsOfDirectory(atPath: from.path) {
                    let kept = places.copies.appendingPathComponent(name)
                    if !fm.fileExists(atPath: kept.path) { try fm.moveItem(at: from.appendingPathComponent(name), to: kept) }
                    leaveOutOfDeviceBackup(kept)
                }
            }
        }
        try flushToDisk(places.copies)
        try fm.removeItem(at: places.decided)
        try flushToDisk(places.folder)
    }

    /// What a restore can replace. Each has a folder of its own while the restore is under way.
    private static let replaceable: [JournalCopy.Kind] = [.didNotOpen, .beforeGoingBack]

    /// Gives what was moved aside its time, in one rename, so a second run goes on with the same one.
    private static func closeReplaced(_ places: Places, nowMs: Int64) throws {
        let fm = FileManager.default
        for kind in replaceable {
            let replaced = places.decided.appendingPathComponent(kind.rawValue, isDirectory: true)
            guard fm.fileExists(atPath: replaced.path) else { continue }
            let taken = try fm.contentsOfDirectory(atPath: places.decided.path)
                + (fm.fileExists(atPath: places.copies.path) ? try fm.contentsOfDirectory(atPath: places.copies.path) : [])
            var ms = nowMs
            while taken.contains(where: { $0.hasSuffix("-\(ms)") || $0.hasSuffix("-\(ms).sqlite") }) { ms += 1 }
            try fm.moveItem(at: replaced, to: places.decided.appendingPathComponent("\(kind.rawValue)-\(ms)", isDirectory: true))
        }
    }

    /// The days whose doses from meals have to be worked out again, as the row that the phone's own meal changes leave.
    private static func leaveMealDays(_ mealDays: [String], in store: SqliteBiohackStore, zone: PkZone) async throws {
        let ofDoses = try await store.listAllDoses().filter(\.sourceKind.isFoodDerived)
            .map { PkLocalDate(epochSec: $0.takenAtEpochSec, zone: zone).description }
        let days = Set(mealDays + ofDoses).sorted()
        guard !days.isEmpty else { return }
        var row = OrgJsonObject()
        row.put("kind", "foodSync")
        row.put("days", OrgJson.strings(days))
        try await store.saveRecovery(PendingFoodWrite.prefix + "restore", payload: try row.toString())
    }

    /// What is known of the journal that was checked, kept with it between the question and the answer, and until it is in place.
    private struct Checked: Codable {
        static let file = "backup.json"
        let madeAtMs: Int64?
        /// What the journal is that it takes the place of. Nil in a file from before this was written: that one did not open.
        let replaces: JournalCopy.Kind?

        static func read(in folder: URL) -> Checked? {
            try? JSONDecoder().decode(Checked.self, from: Data(contentsOf: folder.appendingPathComponent(file)))
        }
    }

    /// Opens a journal that is not in use yet, reads it, runs `work`, and leaves it as one file with nothing beside it.
    private static func openWhole<T>(_ file: URL, zone: PkZone, nowMs: Int64,
                                     _ work: (SqliteBiohackStore) async throws -> T) async throws -> T {
        let store = try SqliteBiohackStore(path: file.path, zone: zone, clock: { PkLocalDate.floorDiv(nowMs, 1_000) },
                                           observesSuspensionNotifications: false)
        let answer = try await readThrough(store, work)
        let queue = try DatabaseQueue(path: file.path)
        do {
            try await queue.writeWithoutTransaction { db in
                _ = try Row.fetchOne(db, sql: "PRAGMA wal_checkpoint(TRUNCATE)")
                _ = try String.fetchOne(db, sql: "PRAGMA journal_mode=DELETE")
            }
            try queue.close()
        } catch {
            try? queue.close()
            throw error
        }
        for suffix in ["-wal", "-shm"] where FileManager.default.fileExists(atPath: file.path + suffix) {
            guard try suffix == "-shm" || sizeIfThere(file.path + suffix) == 0 else { throw JournalRestoreRefusal.notReadable }
            try FileManager.default.removeItem(atPath: file.path + suffix)
        }
        return answer
    }

    /// Reads every dose and schedule once, so a file that opens but cannot be read is found here, and closes the store. A row that
    /// cannot be read is no reason to refuse the file: it is listed as one, and stays in it.
    private static func readThrough<T>(_ store: SqliteBiohackStore, _ work: (SqliteBiohackStore) async throws -> T) async throws -> T {
        let answer: T
        do {
            _ = try await store.listAllDoses()
            _ = try await store.readableSchedules()
            answer = try await work(store)
        } catch {
            try? await store.close()
            throw error
        }
        try await store.close()
        return answer
    }

    private static func refusal(for error: any Error, near path: String) -> JournalRestoreRefusal {
        if let refusal = error as? JournalRestoreRefusal { return refusal }
        if isOutOfSpace(error, near: path) { return .noSpace }
        switch error {
        case NoopBakArchive.ArchiveError.tooNew, BiohackStoreError.unsupportedSchemaVersion: return .newerGoose
        case NoopBakArchive.ArchiveError.oversize: return .tooLarge
        case NoopBakArchive.ArchiveError.failed, BiohackStoreError.journalDamaged: return .damaged
        case BiohackStoreError.schemaUpgradeDiskFull, BiohackStoreError.journalNoSpace: return .noSpace
        case let sqlite as DatabaseError where [.SQLITE_CORRUPT, .SQLITE_NOTADB].contains(sqlite.resultCode): return .damaged
        default: return .notReadable
        }
    }

    // MARK: The journals kept beside the one in use

    /// A negative answer lets background work open the journal. Only a successful read
    /// or a confirmed missing file can give that answer. Leave recovery to the ordinary open.
    package static func isOlder(_ path: String) throws -> Bool {
        guard let look = try Look.at(path, observesSuspensionNotifications: false, mends: false) else {
            // fileExists also returns false when it cannot inspect the path.
            guard try sizeIfThere(path) == nil else {
                throw BiohackStoreError.journalNotOpened("Could not confirm the journal's age.")
            }
            return false
        }
        defer { look.end() }
        return (1..<BiohackSchema.version).contains(look.version)
    }

    /// One connection to a journal that is there already, and it can only read. It is open from before anything looks at the file
    /// until the open is over, whichever way that ends. The version is read over it, and the copy from before an update is made
    /// over it.
    ///
    /// So an open that fails leaves the file byte for byte. This connection writes nothing to it and never checkpoints. And while
    /// it is there no other one is the last to close, which is when SQLite would write a `-wal` into the file.
    final class Look {
        /// `PRAGMA user_version` as it was found. 0 for a file with nothing in it.
        let version: Int
        private let path: String
        private let journal: DatabaseQueue

        /// Nil when there is no file. Only an open `mends` what a write left half done.
        static func at(_ path: String, observesSuspensionNotifications: Bool, mends: Bool = true) throws -> Look? {
            guard FileManager.default.fileExists(atPath: path) else { return nil }
            func look() throws -> Look { try Look(path, observesSuspensionNotifications: observesSuspensionNotifications) }
            do {
                return try look()
            } catch let error as DatabaseError where error.resultCode == .SQLITE_CANTOPEN && NoopBakArchive.isWalModeFile(path) {
                // Apple's SQLite reads a file in WAL mode only when a `-wal` is beside it. An empty one says the same as none, and
                // SQLite makes one itself whenever it opens to write. One that came meanwhile is left as it is.
                try? Data().write(to: URL(fileURLWithPath: path + "-wal"), options: .withoutOverwriting)
                return try look()
            } catch let error as DatabaseError where mends && error.extendedResultCode == .SQLITE_READONLY_ROLLBACK {
                // The phone died inside a write of the app, and half of it is in the file. SQLite takes that back before anyone can
                // read, and needs a connection that can write for it. The file is then what it was before that write.
                let mend = try DatabaseQueue(path: path)
                defer { try? mend.close() }
                _ = try mend.read { try Int.fetchOne($0, sql: "PRAGMA user_version") }
                return try look()
            }
        }

        private init(_ path: String, observesSuspensionNotifications: Bool) throws {
            var readOnly = Configuration()
            readOnly.readonly = true
            readOnly.busyMode = .timeout(2)
            readOnly.observesSuspensionNotifications = observesSuspensionNotifications
            readOnly.label = "goose_biohack_look"
            journal = try DatabaseQueue(path: path, configuration: readOnly)
            version = try journal.read { try Int.fetchOne($0, sql: "PRAGMA user_version") ?? 0 }
            self.path = path
        }

        /// The version now. Nil when the file cannot be read any more.
        func versionNow() -> Int? { try? journal.read { try Int.fetchOne($0, sql: "PRAGMA user_version") ?? 0 } }

        func end() { try? journal.close() }

        /// Writes the journal whole to a new file and reads that back. The caller holds the journal's write lock over another
        /// connection and has written nothing yet, so the file does not change meanwhile. The file gets its name last: one that has
        /// a name is whole.
        func keepCopy(_ kind: JournalCopy.Kind = .beforeUpdate, version: Int, nowMs: Int64) throws -> URL {
            let fm = FileManager.default, places = Places(path)
            let prefix = places.start(of: kind)
            do {
                try fm.createDirectory(at: places.copies, withIntermediateDirectories: true)
                for name in try fm.contentsOfDirectory(atPath: places.copies.path) where name.hasPrefix(prefix) && name.hasSuffix(".tmp") {
                    try fm.removeItem(at: places.copies.appendingPathComponent(name))  // a copy that was cut short
                }
                var madeAtMs = nowMs
                func place() -> URL { places.copy(kind, version: version, madeAtMs) }
                while fm.fileExists(atPath: place().path) { madeAtMs += 1 }
                let copy = place(), unfinished = places.copies.appendingPathComponent(copy.lastPathComponent + ".tmp")
                defer { try? fm.removeItem(at: unfinished) }

                // Not in a transaction: SQLite does not `VACUUM` inside one.
                let rows = try journal.writeWithoutTransaction { db -> [String: Int] in
                    try db.execute(sql: "VACUUM INTO ?", arguments: [unfinished.path])
                    return try rowCounts(db)
                }

                var readOnly = Configuration()
                readOnly.readonly = true
                let written = try DatabaseQueue(path: unfinished.path, configuration: readOnly)
                defer { try? written.close() }
                let isWhole = try written.read { db in
                    try String.fetchAll(db, sql: "PRAGMA integrity_check") == ["ok"]
                        && Int.fetchOne(db, sql: "PRAGMA user_version") == version && rowCounts(db) == rows
                }
                guard isWhole else { throw BiohackStoreError.journalCopyFailed("The copy did not read back whole.") }

                try protect(unfinished, like: places.journal)
                try flushToDisk(unfinished)
                try fm.moveItem(at: unfinished, to: copy)
                try flushToDisk(places.copies)
                leaveOutOfDeviceBackup(copy)
                return copy
            } catch let error as BiohackStoreError {
                throw error
            } catch let error as DatabaseError
                where [.SQLITE_BUSY, .SQLITE_LOCKED, .SQLITE_CORRUPT, .SQLITE_NOTADB].contains(error.resultCode) {
                throw error  // the open tries again while the file is busy, and says so when it is damaged
            } catch {
                throw isOutOfSpace(error, near: path) ? BiohackStoreError.schemaUpgradeDiskFull(needBytes: bytesForUpdate(path))
                    : BiohackStoreError.journalCopyFailed("\(error)")
            }
        }
    }

    private static func rowCounts(_ db: Database) throws -> [String: Int] {
        var counts: [String: Int] = [:]
        for table in try String.fetchAll(db, sql: "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'") {
            counts[table] = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM \(table.quotedDatabaseIdentifier)")
        }
        return counts
    }

    /// One that cannot be deleted now is deleted at a later start. It never keeps the journal shut. A backup that was checked and
    /// never answered goes too, after a day: another part of Goose may be at it now.
    static func removeEndedCopies(beside path: String, nowMs: Int64) {
        let places = Places(path), fm = FileManager.default
        for left in [places.unpacking, places.checked] {
            guard let made = try? fm.attributesOfItem(atPath: left.path)[.modificationDate] as? Date,
                  Int64(made.timeIntervalSince1970 * 1_000) + 86_400_000 <= nowMs else { continue }
            try? fm.removeItem(at: left)
        }
        for copy in (try? SqliteBiohackStore.journalCopies(beside: path)) ?? [] where copy.endsAtMs <= nowMs {
            try? remove(copy)
        }
    }

    /// For "Delete everything". All of these hold the same records as the journal.
    static func removeAllBeside(_ path: String) throws {
        for copy in try SqliteBiohackStore.journalCopies(beside: path) { try remove(copy) }
        try discardChecked(path)
        let decided = Places(path).decided
        if FileManager.default.fileExists(atPath: decided.path) { try FileManager.default.removeItem(at: decided) }
    }

    /// The journal first: without it nothing lists the sidecars, and without them it would be another journal.
    private static func remove(_ copy: JournalCopy) throws {
        for suffix in [""] + sidecars where FileManager.default.fileExists(atPath: copy.path + suffix) {
            try FileManager.default.removeItem(atPath: copy.path + suffix)
        }
    }

    // MARK: Files

    /// The update needs the file once more for its copy, and about as much again for its own writes.
    static func bytesForUpdate(_ path: String) -> Int64 { max(1_048_576, size(URL(fileURLWithPath: path)) * 3) }

    /// Whether `error` came from a full phone. Not every layer says so, so one that failed with no room left counts too.
    static func isOutOfSpace(_ error: any Error, near path: String?) -> Bool {
        if let sqlite = error as? DatabaseError {
            if sqlite.resultCode == .SQLITE_FULL { return true }
            guard [.SQLITE_CANTOPEN, .SQLITE_IOERR].contains(sqlite.resultCode) else { return false }
        }
        if (error as? CocoaError)?.code == .fileWriteOutOfSpace || (error as? POSIXError)?.code == .ENOSPC { return true }
        guard let path, path != ":memory:" else { return false }
        let folder = URL(fileURLWithPath: path).deletingLastPathComponent().path
        let free = (try? FileManager.default.attributesOfFileSystem(forPath: folder)[.systemFreeSize] as? NSNumber)?.int64Value
        return free.map { $0 < 1_048_576 } ?? false
    }

    /// Nil for a file that is not there. One that is there and cannot be looked at throws, because it may hold records.
    private static func sizeIfThere(_ path: String) throws -> Int64? {
        var found = stat()
        guard lstat(path, &found) == 0 else {
            guard errno == ENOENT else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
            return nil
        }
        return Int64(found.st_size)
    }

    /// For a sum about room only: 0 for a file that cannot be looked at.
    private static func size(_ file: URL) -> Int64 {
        (try? FileManager.default.attributesOfItem(atPath: file.path)[.size] as? NSNumber)?.int64Value ?? 0
    }

    /// `PRAGMA user_version` read from the file's own header, without opening it. 0 when it has none.
    private static func version(of file: URL) -> Int {
        guard NoopBakArchive.headerVersions(file.path) != nil, let handle = FileHandle(forReadingAtPath: file.path) else { return 0 }
        defer { try? handle.close() }
        guard let head = try? handle.read(upToCount: 64), head.count == 64 else { return 0 }
        return [UInt8](head)[60..<64].reduce(0) { $0 << 8 | Int($1) }
    }

    /// Health records: a journal made here is as closed to others as the one in use is.
    private static func protect(_ file: URL, like journal: URL) throws {
        guard let journalAttributes = try? FileManager.default.attributesOfItem(atPath: journal.path) else { return }
        var attributes: [FileAttributeKey: Any] = [:]
        attributes[.posixPermissions] = journalAttributes[.posixPermissions]
        #if os(iOS)
        attributes[.protectionKey] = journalAttributes[.protectionKey]
        #endif
        try FileManager.default.setAttributes(attributes, ofItemAtPath: file.path)
    }

    private static func leaveOutOfDeviceBackup(_ file: URL) {
        #if canImport(Darwin)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var excluded = file
        try? excluded.setResourceValues(values)
        #endif
    }

    /// Has the disk take a file, or the names in a folder, before the step that relies on it.
    private static func flushToDisk(_ file: URL) throws {
        let descriptor = open(file.path, O_RDONLY)
        guard descriptor >= 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
        defer { _ = close(descriptor) }
        guard fsync(descriptor) == 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
    }

    private static let inThisProcess = NSLock()

    /// One restore step at a time: within this process, and on the iPhone between the app and its widget.
    private static func locked(_ places: Places, _ body: () throws -> Void) throws {
        inThisProcess.lock()
        defer { inThisProcess.unlock() }
        #if canImport(Darwin)
        let descriptor = open(places.decided.path + ".lock", O_RDWR | O_CREAT | O_CLOEXEC, 0o600)
        guard descriptor >= 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
        defer { _ = close(descriptor) }
        guard flock(descriptor, LOCK_EX) == 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
        #endif
        try body()
    }
}

extension SqliteBiohackStore {
    /// The journals kept beside the one at `path`, newest first: `goose_biohack.sqlite-pre-v6-<ms>.sqlite` from before an update,
    /// `-old-v7-` from before a vault, `-shut-v7-` for one that did not open, and `-back-v7-` for one that the user went back from. Any
    /// file so named is one, and ends like the rest.
    public static func journalCopies(beside path: String) throws -> [JournalCopy] {
        let places = JournalFile.Places(path)
        guard FileManager.default.fileExists(atPath: places.copies.path) else { return [] }
        return try FileManager.default.contentsOfDirectory(atPath: places.copies.path).compactMap { name -> JournalCopy? in
            guard let kind = JournalCopy.Kind.allCases.first(where: { name.hasPrefix(places.start(of: $0)) }), name.hasSuffix(".sqlite")
            else { return nil }
            let parts = name.dropFirst(places.start(of: kind).count).dropLast(".sqlite".count).split(separator: "-")
            guard parts.count == 2, let version = Int(parts[0]), let madeAtMs = Int64(parts[1]) else { return nil }
            return JournalCopy(path: places.copies.appendingPathComponent(name).path, kind: kind, version: version,
                               madeAtMs: madeAtMs, endsAtMs: madeAtMs &+ JournalFile.keptForMs)
        }.sorted { $0.madeAtMs > $1.madeAtMs }
    }
}
