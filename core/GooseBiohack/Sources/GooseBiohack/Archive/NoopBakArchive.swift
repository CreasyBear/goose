import Foundation
import GRDB
import StrandCore
import WhoopStore
import ZIPFoundation

/// The dose-journal half of a `.noopbak` (Android `DoseArchive.kt` + `CoreBackup.kt`, R6 §1.3): verify the real ZIP members
/// before anything is replaced, and build the sidecars an export carries.
///
/// Members are picked by basename (an archive made inside a folder still restores), a basename present twice is refused, and
/// every member streams through a size cap. When the archive advertises a journal digest, the journal must match it, the
/// prefs sidecar must carry it, and the food cut must match the core database in the same archive. `noop_link_ledger.db` and
/// `defaults.plist` are carried through byte for byte, never interpreted.
public enum NoopBakArchive {
    public static let coreEntry = BackupArchive.entryName
    public static let journalEntry = BiohackSchema.defaultDatabaseName
    public static let prefsEntry = GooseBackupPrefsCodec.entryName
    public static let manifestEntry = "manifest.json"
    public static let settingsEntry = "settings.json"
    public static let linkLedgerEntry = "noop_link_ledger.db"
    public static let defaultsEntry = "defaults.plist"
    public static let bloodworkAttachmentPrefix = "attachments/bloodwork/"
    public static let restoredBloodworkName = "bloodwork"

    /// Where `validate` unpacks the sidecars and the settings, under the folder it is given.
    public static let restoredExtrasName = "restored-extras"
    public static let restoredSettingsName = "restored-settings.json"

    static let metadataLimit: Int64 = 1_048_576
    static let prefsLimit: Int64 = 8_388_608
    static let defaultsLimit: Int64 = 8_388_608
    static let journalLimit: Int64 = 134_217_728
    static let linkLedgerLimit: Int64 = 134_217_728
    static let bloodworkLimit: Int64 = 67_108_864
    static let coreLimit: Int64 = 5_368_709_120

    public enum ArchiveError: Error, Equatable, CustomStringConvertible {
        /// A member is larger than its cap (`DoseArchive.Oversize`); the host may ask and retry with `allowOversize`.
        case oversize(String)
        /// The staged dose journal has a newer `user_version` than this build supports.
        case tooNew(found: Int, supported: Int)
        case failed(String)

        public var description: String {
            switch self {
            case .oversize(let entry): "\(entry) is larger than a backup member may be."
            case .tooNew(let found, let supported):
                "This backup is from a newer version of Goose (journal schema v\(found), supported v\(supported))."
            case .failed(let why): why
            }
        }
    }

    // MARK: Verify (`DoseArchive.validate`)

    /// Verifies the archive at `archivePath` and extracts what a restore needs into `directory`: `manifest.json`,
    /// `restored-settings.json`, and under `restored-extras/` the journal, `goose_prefs.json`, `defaults.plist` and
    /// `noop_link_ledger.db`. Returns `false` for a plain SQLite backup or an archive with no journal and no digest claim
    /// (the core-only restore path). `expectedDigest` is the digest an export just recorded for its own archive.
    ///
    /// `onFailure` gets the step that failed (`StepFailure`, technical fields only) before the error is thrown; the error is
    /// the same with or without it.
    @discardableResult
    public static func validate(archiveAt archivePath: String, into directory: String, allowOversize: Bool,
                                expectedDigest: String? = nil, requireCompletePair: Bool = false,
                                onFailure: ((StepFailure) -> Void)? = nil) throws -> Bool {
        let tracker = StepTracker()
        do {
            return try validateMembers(archiveAt: archivePath, into: directory, allowOversize: allowOversize,
                                       expectedDigest: expectedDigest, requireCompletePair: requireCompletePair, tracker: tracker)
        } catch {
            onFailure?(StepFailure(step: tracker.step, member: tracker.member, error: tracker.cause ?? error,
                                   headers: tracker.headers))
            throw error
        }
    }

    private static func validateMembers(archiveAt archivePath: String, into directory: String, allowOversize: Bool,
                                        expectedDigest: String?, requireCompletePair: Bool, tracker: StepTracker) throws -> Bool {
        guard isZip(archivePath) else {
            if expectedDigest != nil { throw ArchiveError.failed("The backup is incomplete.") }
            return false
        }
        let fm = FileManager.default
        let dir = URL(fileURLWithPath: directory, isDirectory: true)
        let extras = dir.appendingPathComponent(restoredExtrasName, isDirectory: true)
        try fm.createDirectory(at: extras, withIntermediateDirectories: true)
        let archive: Archive
        do { archive = try Archive(url: URL(fileURLWithPath: archivePath), accessMode: .read) } catch {
            throw ArchiveError.failed("The backup could not be read.")
        }
        let relevant: Set<String> = [settingsEntry, manifestEntry, coreEntry, journalEntry, prefsEntry, linkLedgerEntry, defaultsEntry]
        var members: [String: [Entry]] = [:]
        var bloodworkMembers: [String: [Entry]] = [:]
        // Always validate the ZIP central directory / EOCD so corrupt archives fail closed even on
        // Android/legacy core-only fallback (#P1-4).
        let entries = try checkedEntries(in: archive, at: URL(fileURLWithPath: archivePath))
        for entry in entries where entry.type != .directory {
            let attachmentName = bloodworkAttachmentName(entry.path)
            if requireCompletePair, entry.type != .file || (!relevant.contains(entry.path) && attachmentName == nil) {
                throw ArchiveError.failed("Unsupported backup member.")
            }
            if let attachmentName {
                bloodworkMembers[attachmentName, default: []].append(entry)
                continue
            }
            let name = basename(entry.path)
            if relevant.contains(name) { members[name, default: []].append(entry) }
        }
        if members.values.contains(where: { $0.count != 1 }) || bloodworkMembers.values.contains(where: { $0.count != 1 }) {
            throw ArchiveError.failed("Duplicate backup member.")
        }

        func extractEntry(_ entry: Entry, label: String, to dest: URL, limit: Int64) throws -> URL {
            let declared = Int64(clamping: entry.uncompressedSize)
            if declared < 0 || declared > limit { throw ArchiveError.oversize(label) }
            try fm.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
            if fm.fileExists(atPath: dest.path) { try fm.removeItem(at: dest) }
            guard fm.createFile(atPath: dest.path, contents: nil), let out = FileHandle(forWritingAtPath: dest.path) else {
                throw ArchiveError.failed("The backup could not be unpacked.")
            }
            var size: Int64 = 0
            do {
                defer { try? out.close() }
                let crc = try archive.extract(entry, skipCRC32: false) { data in
                    size += Int64(data.count)
                    if size > limit || size > declared { throw ArchiveError.oversize(label) }
                    try out.write(contentsOf: data)
                }
                guard crc == entry.checksum else { throw ArchiveError.failed("Invalid backup checksum.") }
                try out.synchronize()
            } catch let error as ArchiveError {
                throw error
            } catch {
                throw ArchiveError.failed("Incomplete backup member.")
            }
            if size != declared { throw ArchiveError.failed("Incomplete backup member.") }
            return dest
        }
        func extract(_ name: String, to dest: URL, limit: Int64) throws -> URL? {
            guard let entry = members[name]?.first else { return nil }
            tracker.at(.unzip, name)
            return try extractEntry(entry, label: name, to: dest, limit: limit)
        }
        func metadata(_ name: String, to dest: URL, limit: Int64 = metadataLimit) throws -> OrgJsonObject? {
            guard let file = try extract(name, to: dest, limit: limit) else { return nil }
            let object = optionalMetadata(file)
            if requireCompletePair, object == nil { throw ArchiveError.failed("Invalid backup metadata.") }
            return object
        }

        let manifest = try metadata(manifestEntry, to: dir.appendingPathComponent(manifestEntry))
        let settings = try metadata(settingsEntry, to: dir.appendingPathComponent(restoredSettingsName))
        let meta = try metadata(prefsEntry, to: extras.appendingPathComponent(prefsEntry), limit: prefsLimit)
        if !bloodworkMembers.isEmpty {
            let bloodworkDir = extras.appendingPathComponent(restoredBloodworkName, isDirectory: true)
            for name in bloodworkMembers.keys.sorted() {
                tracker.at(.unzip, nil)  // an attachment's name is the person's own file name: never reported
                if let entry = bloodworkMembers[name]?.first {
                    _ = try extractEntry(entry, label: entry.path,
                                         to: bloodworkDir.appendingPathComponent(name),
                                         limit: allowOversize ? .max : bloodworkLimit)
                }
            }
        }
        let key = GooseBackupPrefsCodec.journalDigestKey
        let claimed = [expectedDigest, manifest?.optString(key).nilIfKotlinBlank, settings?.optString(key).nilIfKotlinBlank,
                       meta?.optString(key).nilIfKotlinBlank].compactMap { $0 }
        if requireCompletePair {
            tracker.at(.pairCheck, manifestEntry)
            guard let version = manifest?.optInt("schemaVersion"), version == WhoopStoreInfo.schemaVersion,
                  let platform = manifest?.optString("platform"), ["ios", "apple", "android"].contains(platform),
                  let digest = meta?.optString(key).nilIfKotlinBlank, manifest?.optString(key) == digest else {
                throw ArchiveError.failed("This backup does not contain a supported pair of stores.")
            }
        }
        if members[journalEntry] == nil && claimed.isEmpty { return false }
        tracker.at(.unzip, journalEntry)
        guard let journal = try extract(journalEntry, to: extras.appendingPathComponent(journalEntry), limit: journalLimit) else {
            throw ArchiveError.failed("Missing dose journal.")
        }
        tracker.headers[journalEntry] = headerVersions(journal.path)
        tracker.at(.validateJournal, journalEntry)
        if let problem = journalProblem(atPath: journal.path) {
            tracker.cause = problem
            if let archiveErr = problem as? ArchiveError, case .tooNew = archiveErr {
                throw archiveErr
            }
            throw ArchiveError.failed("The dose journal could not be read.")
        }
        if !claimed.isEmpty {
            tracker.at(.journalDigest, journalEntry)
            let digest = try Sha256.hex(fileAtPath: journal.path)
            if claimed.contains(where: { $0 != digest }) || meta?.optString(key) != digest {
                throw ArchiveError.failed("Dose journal differs from its saved copy.")
            }
            tracker.at(.unzip, coreEntry)
            guard let core = try extract(coreEntry, to: dir.appendingPathComponent(coreEntry), limit: allowOversize ? .max : coreLimit) else {
                throw ArchiveError.failed("Missing core database.")
            }
            defer { if !requireCompletePair { try? fm.removeItem(at: core) } }
            tracker.headers[coreEntry] = headerVersions(core.path)
            // The journal's food ids first, then the core's rows for them: a failure names the member it was reading.
            tracker.at(.foodCutJournal, journalEntry)
            let ids = try withReadOnlyOpenable(journal.path) { try FoodCutDigest.foodIds(journalAt: $0) }
            tracker.at(.foodCutCore, coreEntry)
            var cut: String?
            if !ids.isEmpty {
                cut = try withReadOnlyOpenable(journal.path) { journalPath in
                    try withReadOnlyOpenable(core.path) { corePath in
                        try FoodCutDigest.compute(coreDatabaseAt: corePath, journalAt: journalPath)
                    }
                }
            }
            tracker.at(.foodCutCompare, prefsEntry)
            if cut != meta?.optString(GooseBackupPrefsCodec.foodCutKey).nilIfKotlinBlank {
                throw ArchiveError.failed("The food and dose journal come from different saves.")
            }
        }
        let defaults = try extract(defaultsEntry, to: extras.appendingPathComponent(defaultsEntry), limit: defaultsLimit)
        let ledger = try extract(linkLedgerEntry, to: extras.appendingPathComponent(linkLedgerEntry), limit: linkLedgerLimit)
        if requireCompletePair {
            tracker.at(.pairCheck, defaultsEntry)
            if let defaults {
                let value = try PropertyListSerialization.propertyList(from: Data(contentsOf: defaults), format: nil)
                guard value is [String: Any] else { throw ArchiveError.failed("Invalid backup preferences.") }
            }
            tracker.at(.pairCheck, linkLedgerEntry)
            if let ledger, DatabaseIntegrity.quickCheckFailure(atPath: ledger.path) != nil {
                throw ArchiveError.failed("Invalid backup link ledger.")
            }
        }
        return true
    }

    /// `CoreBackup.validateJournal`: schema 1–6, `integrity_check` ok, and the dose table readable. A WAL-mode journal is
    /// checked on a rollback-mode copy (`withReadOnlyOpenable`).
    package static func validateJournal(atPath path: String) throws {
        if let problem = journalProblem(atPath: path) {
            if let archiveErr = problem as? ArchiveError, case .tooNew = archiveErr {
                throw archiveErr
            }
            throw ArchiveError.failed("The dose journal could not be read.")
        }
    }

    /// `nil` when the journal passes `validateJournal`; otherwise what stopped it: `ArchiveError.tooNew`, SQLite's error, or the refusal.
    static func journalProblem(atPath path: String) -> (any Error)? {
        do {
            let outcome: (version: Int, integrityOk: Bool) = try withReadOnlyOpenable(path) { readable in
                var config = Configuration()
                config.readonly = true
                let db = try DatabaseQueue(path: readable, configuration: config)
                defer { try? db.close() }
                return try db.read { db in
                    let version = try Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0
                    if version > BiohackSchema.version {
                        return (version, false)
                    }
                    let integrity = try String.fetchOne(db, sql: "PRAGMA integrity_check")
                    _ = try Row.fetchAll(db, sql: "SELECT id, takenAt, payload FROM dose_logs LIMIT 0")
                    return (version, integrity?.lowercased() == "ok")
                }
            }
            if outcome.version > BiohackSchema.version {
                return ArchiveError.tooNew(found: outcome.version, supported: BiohackSchema.version)
            }
            let ok = (1...BiohackSchema.version).contains(outcome.version) && outcome.integrityOk
            return ok ? nil : ArchiveError.failed("The dose journal could not be read.")
        } catch {
            return error
        }
    }

    // MARK: Failure report (technical fields only)

    /// A restore step, by the fixed name the iPhone's `GooseImportFailure` line uses.
    public enum RestoreStep: String, Sendable, CaseIterable {
        case unzip
        case prepare
        case validateJournal = "validate-journal"
        /// The journal's SHA-256 differs from the digest the archive claims (a refusal, not SQLite's: `rc=-`).
        case journalDigest = "journal-digest"
        case foodCutJournal = "food-cut-journal"
        case foodCutCore = "food-cut-core"
        /// The food cut of the pair differs from the one the archive saved ("different saves"; a refusal, `rc=-`).
        case foodCutCompare = "food-cut-compare"
        /// A complete-pair check (manifest, preferences, link ledger) refused the archive.
        case pairCheck = "pair-check"
        case unfinishedFoodWrite = "unfinished-food-write"
        case install
    }

    /// Where a restore failed, in technical fields only: the step, the member's fixed file name, SQLite's result and
    /// extended result codes (nil when the failure was not SQLite's), and header bytes 18 and 19 of each staged SQLite member
    /// read so far. Never a row, a value, a path or an error message.
    public struct StepFailure: Sendable, Equatable {
        public var step: RestoreStep
        public var member: String?
        public var resultCode: Int32?
        public var extendedResultCode: Int32?
        public var headers: [String: [UInt8]]

        public init(step: RestoreStep, member: String?, error: (any Error)?, headers: [String: [UInt8]] = [:]) {
            self.step = step
            self.member = member
            let sqlite = error as? DatabaseError
            resultCode = sqlite?.resultCode.rawValue
            extendedResultCode = sqlite?.extendedResultCode.rawValue
            self.headers = headers
        }
    }

    /// The step `validate` is in, for `StepFailure`. Used on one thread, inside one `validate` call.
    private final class StepTracker {
        var step = RestoreStep.unzip
        var member: String?
        var headers: [String: [UInt8]] = [:]
        /// SQLite's error behind a refusal that replaced it (`journalProblem`).
        var cause: (any Error)?

        func at(_ step: RestoreStep, _ member: String?) {
            self.step = step
            self.member = member
            cause = nil
        }
    }

    /// Header bytes 18 and 19 of an SQLite file (write and read version: 1 rollback journal, 2 WAL); `nil` for a missing,
    /// short or non-SQLite file.
    public static func headerVersions(_ path: String) -> [UInt8]? {
        guard let handle = FileHandle(forReadingAtPath: path) else { return nil }
        defer { try? handle.close() }
        guard let head = try? handle.read(upToCount: 20), head.count == 20 else { return nil }
        let bytes = [UInt8](head)
        guard bytes.starts(with: Array("SQLite format 3".utf8)) else { return nil }
        return [bytes[18], bytes[19]]
    }

    /// `DoseArchive.optionalMetadata`: a JSON object, or `nil` when the file is missing or not JSON.
    static func optionalMetadata(_ url: URL) -> OrgJsonObject? {
        guard let data = FileManager.default.contents(atPath: url.path) else { return nil }
        return try? OrgJson.parseObject(String(decoding: data, as: UTF8.self))
    }

    // MARK: Export sidecars (`CoreBackup.stageExportSidecars`)

    /// Stages what an export adds next to the core database into `extrasDirectory`: a `VACUUM INTO` snapshot of the journal,
    /// `goose_prefs.json` (whitelisted prefs, the journal digest and the food cut against `coreDatabasePath`), and an
    /// untouched copy of the link-ledger file when the host has one. Returns the journal digest, or `nil` with no journal.
    public static func stageExportSidecars(journal: SqliteBiohackStore, coreDatabasePath: String, prefs: [String: any Sendable],
                                           linkLedgerPath: String?, into extrasDirectory: String) async throws -> String? {
        let snapshot = extrasDirectory + ".journal-snapshot"
        defer { try? FileManager.default.removeItem(atPath: snapshot) }
        let image: String? = try await journal.snapshotTo(snapshot) ? snapshot : nil
        return try stageExportSidecars(journalImage: image, coreDatabasePath: coreDatabasePath, prefs: prefs,
                                       linkLedgerPath: linkLedgerPath, into: extrasDirectory)
    }

    /// The same from a journal image that already exists (a snapshot, or a restored journal carried through unchanged, so
    /// its `gooseDoseJournalSha256` survives the round trip).
    public static func stageExportSidecars(journalImage: String?, coreDatabasePath: String, prefs: [String: any Sendable],
                                           linkLedgerPath: String?, into extrasDirectory: String) throws -> String? {
        let fm = FileManager.default
        let extras = URL(fileURLWithPath: extrasDirectory, isDirectory: true)
        try? fm.removeItem(at: extras)
        try fm.createDirectory(at: extras, withIntermediateDirectories: true)
        var journalDigest: String?
        var foodCut: String?
        if let journalImage, fm.fileExists(atPath: journalImage) {
            let staged = extras.appendingPathComponent(journalEntry)
            try fm.copyItem(at: URL(fileURLWithPath: journalImage), to: staged)
            journalDigest = try Sha256.hex(fileAtPath: staged.path)
            foodCut = try withReadOnlyOpenable(staged.path) { try FoodCutDigest.compute(coreDatabaseAt: coreDatabasePath, journalAt: $0) }
        }
        if let json = GooseBackupPrefsCodec.encode(prefs, journalDigest: journalDigest, foodCut: foodCut) {
            try Data(json.utf8).write(to: extras.appendingPathComponent(prefsEntry), options: .atomic)
        }
        if let linkLedgerPath, fm.fileExists(atPath: linkLedgerPath) {
            try fm.copyItem(at: URL(fileURLWithPath: linkLedgerPath), to: extras.appendingPathComponent(linkLedgerEntry))
        }
        return journalDigest
    }

    /// Writes the archive: the core database plus every staged sidecar (StrandCore `BackupArchive.writeVerified`, the same
    /// writer the core export uses).
    public static func writeArchive(coreDatabasePath: String, extrasDirectory: String, manifestJSON: Data, settingsJSON: Data?,
                                    to destination: String, scratchDirectory: String,
                                    bloodworkAttachments: [String: URL] = [:]) throws {
        let fm = FileManager.default
        let extras = URL(fileURLWithPath: extrasDirectory, isDirectory: true)
        var files: [String: URL] = [:]
        for name in (try? fm.contentsOfDirectory(atPath: extras.path)) ?? [] where !name.hasPrefix(".") {
            let child = extras.appendingPathComponent(name)
            var isDir: ObjCBool = false
            if fm.fileExists(atPath: child.path, isDirectory: &isDir), isDir.boolValue {
                if name == restoredBloodworkName {
                    for attachment in (try? fm.contentsOfDirectory(atPath: child.path)) ?? [] where !attachment.hasPrefix(".") {
                        let safe = basename(attachment)
                        if !safe.isEmpty, safe != ".", safe != ".." {
                            files[bloodworkAttachmentPrefix + safe] = child.appendingPathComponent(attachment)
                        }
                    }
                }
            } else {
                files[name] = child
            }
        }
        for (rawName, fileURL) in bloodworkAttachments {
            let safe = basename(rawName)
            if !safe.isEmpty, safe != ".", safe != ".." {
                files[bloodworkAttachmentPrefix + safe] = fileURL
            }
        }
        try BackupArchive.writeVerified(dbURL: URL(fileURLWithPath: coreDatabasePath), to: URL(fileURLWithPath: destination),
                                        settingsJSON: settingsJSON, manifestJSON: manifestJSON, extraFiles: files,
                                        scratchRoot: URL(fileURLWithPath: scratchDirectory, isDirectory: true))
    }

    /// `CoreBackup.hasUnfinishedFoodWrite` (`CoreBackup.kt:257-265`), read-only on a staged journal image: schema 5 or
    /// later holding a `pk_intake_recovery` row whose id starts with `food_sync_` or whose payload still blocks an export
    /// (`PendingFoodWrite.blocksExport`). Such an export would carry a meal change half done, so the host refuses it.
    /// A WAL-mode journal (an archive member) is read from a rollback-mode copy (`withReadOnlyOpenable`).
    public static func hasUnfinishedFoodWrite(journalAt path: String) throws -> Bool {
        try read(journalAt: path) { db -> Bool in
            guard (try Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0) >= 5 else { return false }
            for row in try Row.fetchAll(db, sql: "SELECT id, payload FROM \(BiohackSchema.tableRecovery)") {
                let id: String = row[0]
                let payload: String = row[1]
                if id.hasPrefix(PendingFoodWrite.prefix) { return true }
                if PendingFoodWrite.blocksExport(try OrgJson.parseObject(payload)) { return true }
            }
            return false
        }
    }

    /// Whether the user has entered anything in the journal at `path`, a copy that nobody writes to. A phone that is used with a strap alone
    /// has a journal without entries, and a restore of its backup leaves the journal of this phone, as it does when the backup has none.
    /// The doses that meals give are not entries: they follow the meals. A row that cannot be read is one.
    public static func hasEntries(journalAt path: String) throws -> Bool {
        try read(journalAt: path) { db -> Bool in
            for table in BiohackSchema.tablesOfTheUser where try db.tableExists(table) {
                let entries = try BiohackSchema.tableColumns(db, table).contains("source_kind")
                    ? "\(table) WHERE source_kind NOT LIKE 'FOOD_LOG_%' OR user_modified <> 0" : table
                if try Row.fetchOne(db, sql: "SELECT 1 FROM \(entries) LIMIT 1") != nil { return true }
            }
            return false
        }
    }

    /// Why a restore of the backup at `path` leaves the doses of this phone: what the backup says of itself, or that it has no journal, or
    /// none with an entry. Nil when its doses take their place, and when nobody can tell. The restore says then what is wrong with the
    /// file. `scratch` is a folder of the caller's.
    public static func dosesLeftOut(ofArchiveAt path: String, scratch: URL) -> String? {
        do {
            let archive = try Archive(url: URL(fileURLWithPath: path), accessMode: .read)
            func member(_ name: String, limit: Int64) throws -> URL? {
                guard let entry = archive.first(where: { $0.type == .file && basename($0.path) == name }) else { return nil }
                guard Int64(clamping: entry.uncompressedSize) <= limit else { throw ArchiveError.oversize(name) }
                let file = scratch.appendingPathComponent("look-\(name)")
                _ = try archive.extract(entry, to: file)  // this one compares the checksum
                return file
            }
            if let journal = try member(journalEntry, limit: journalLimit) {
                return try hasEntries(journalAt: journal.path) ? nil : GooseFormatter.noJournalInIt
            }
            let meta = try member(prefsEntry, limit: prefsLimit).flatMap(optionalMetadata)
            return meta?.optString(GooseBackupPrefsCodec.journalLeftOutKey).nilIfKotlinBlank ?? GooseFormatter.noJournalInIt
        } catch {
            return nil
        }
    }

    private static func read<T>(journalAt path: String, _ look: (Database) throws -> T) throws -> T {
        try withReadOnlyOpenable(path) { readable -> T in
            var config = Configuration()
            config.readonly = true
            let db = try DatabaseQueue(path: readable, configuration: config)
            defer { try? db.close() }
            return try db.read(look)
        }
    }

    // MARK: Read-only checks of a WAL-mode file

    /// Whether the SQLite header of the file at `path` says WAL mode (bytes 18 and 19, the write and read versions, are 2).
    /// A read-only connection to such a file must open its `-wal` and `-shm`, creating them when they are missing; where it
    /// cannot, the open fails with SQLITE_CANTOPEN although the file is sound.
    public static func isWalModeFile(_ path: String) -> Bool { headerVersions(path)?.contains(2) ?? false }

    private static let tempCopyLock = NSLock()
    nonisolated(unsafe) private static var _tempReadOnlyCopyCount: Int = 0

    /// Number of scratch rollback-mode copies made by `withReadOnlyOpenable` (archive members only, never live reads).
    public static var tempReadOnlyCopyCount: Int {
        tempCopyLock.withLock { _tempReadOnlyCopyCount }
    }

    package static func resetTempReadOnlyCopyCount() {
        tempCopyLock.withLock { _tempReadOnlyCopyCount = 0 }
    }

    /// Runs `body` with a path a read-only connection can open. A rollback-mode file is passed through untouched. For a
    /// WAL-mode file, `body` gets a scratch copy beside it (with its `-wal`, if any), switched to rollback mode by a
    /// read-write connection, and the copy and its sidecars are deleted afterwards. The file at `path` is never opened, so
    /// its bytes (and the digest an archive claims for them) do not change and no sidecar appears next to it.
    static func withReadOnlyOpenable<T>(_ path: String, _ body: (String) throws -> T) throws -> T {
        guard isWalModeFile(path) else { return try body(path) }
        tempCopyLock.withLock { _tempReadOnlyCopyCount += 1 }
        let fm = FileManager.default
        let copy = path + ".readable-" + UUID().uuidString
        defer { for suffix in ["", "-wal", "-shm", "-journal"] { try? fm.removeItem(atPath: copy + suffix) } }
        try fm.copyItem(atPath: path, toPath: copy)
        if fm.fileExists(atPath: path + "-wal") { try fm.copyItem(atPath: path + "-wal", toPath: copy + "-wal") }
        let queue = try DatabaseQueue(path: copy)
        do {
            try queue.writeWithoutTransaction { db in _ = try String.fetchOne(db, sql: "PRAGMA journal_mode=DELETE") }
            try queue.close()
        } catch {
            try? queue.close()
            throw error
        }
        return try body(copy)
    }

    // MARK: Helpers

    /// ZIPFoundation's iterator ends on a malformed central or local header. Compare its count to the end record
    /// so an unreadable final member cannot turn a corrupt bundle into a partial import.
    public static func checkedEntries(in archive: Archive, at url: URL) throws -> [Entry] {
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        let end = try file.seekToEnd()
        let length = min(end, 65_557)
        try file.seek(toOffset: end - length)
        let tail = [UInt8](try file.read(upToCount: Int(length)) ?? Data())
        func littleEndian(_ bytes: [UInt8], _ start: Int, _ count: Int) -> UInt64 {
            (0..<count).reduce(0) { $0 | (UInt64(bytes[start + $1]) << ($1 * 8)) }
        }
        let invalid = ArchiveError.failed("Incomplete ZIP directory.")
        guard tail.count >= 22,
              let offset = (0...(tail.count - 22)).reversed().first(where: {
                  littleEndian(tail, $0, 4) == 0x06054b50 &&
                  $0 + 22 + Int(littleEndian(tail, $0 + 20, 2)) == tail.count
              }),
              littleEndian(tail, offset + 4, 4) == 0,
              littleEndian(tail, offset + 8, 2) == littleEndian(tail, offset + 10, 2) else { throw invalid }
        var count = littleEndian(tail, offset + 10, 2)
        let endRecord = end - length + UInt64(offset)
        if endRecord >= 20 {
            try file.seek(toOffset: endRecord - 20)
            let locator = [UInt8](try file.read(upToCount: 20) ?? Data())
            if locator.count == 20, littleEndian(locator, 0, 4) == 0x07064b50 {
                let zip64 = littleEndian(locator, 8, 8)
                guard zip64 <= endRecord - 20, endRecord - 20 - zip64 >= 56 else { throw invalid }
                try file.seek(toOffset: zip64)
                let record = [UInt8](try file.read(upToCount: 56) ?? Data())
                guard record.count == 56, littleEndian(record, 0, 4) == 0x06064b50,
                      littleEndian(record, 16, 8) == 0,
                      littleEndian(record, 24, 8) == littleEndian(record, 32, 8) else { throw invalid }
                count = littleEndian(record, 32, 8)
            }
        }
        guard count <= 10_000 else { throw invalid }
        let entries = Array(archive.prefix(Int(count) + 1))
        guard entries.count == Int(count) else { throw invalid }
        return entries
    }

    static func isZip(_ path: String) -> Bool {
        guard let handle = FileHandle(forReadingAtPath: path) else { return false }
        defer { try? handle.close() }
        guard let head = try? handle.read(upToCount: 2), head.count == 2 else { return false }
        return head[head.startIndex] == 0x50 && head[head.startIndex + 1] == 0x4B
    }

    private static func basename(_ path: String) -> String {
        path.split(separator: "/", omittingEmptySubsequences: false).last.map(String.init) ?? path
    }

    private static func bloodworkAttachmentName(_ entryPath: String) -> String? {
        guard entryPath.hasPrefix(bloodworkAttachmentPrefix) else { return nil }
        let rest = String(entryPath.dropFirst(bloodworkAttachmentPrefix.count))
        guard !rest.isEmpty, !rest.contains("/"), rest != ".", rest != ".." else { return nil }
        return rest
    }
}
