import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// A dose journal that stays shut always has a way out, and its file is always kept. Made-up journals in the real store.

private let nowMs = fixedClock() * 1_000
/// Stands in every made-up cause. No word of it may reach the user.
private let codeWord = "codeword"

private struct Unnamed: Error, CustomStringConvertible { var description: String { codeWord } }

/// What keeps a made-up journal shut, how that comes about, and what the user is then offered.
enum ShutCause: String, CaseIterable {
    case newerGoose, damaged, phoneFull, noCopy, failedStep, unnamed

    var ways: [JournalHold.Way] {
        switch self {
        case .newerGoose: [.restoreBackup, .saveFile]
        case .phoneFull: [.tryAgain, .saveFile]
        case .damaged, .noCopy, .failedStep, .unnamed: [.tryAgain, .restoreBackup, .saveFile]
        }
    }

    /// Only these are known not to have changed the journal.
    var isKnownUnchanged: Bool { ![.damaged, .unnamed].contains(self) }

    /// `inWalMode` is how the file was left by a Goose that used it so. Without it the file is as Android's own SQLite left it.
    func make(_ path: String, inWalMode: Bool = false) throws {
        if self == .damaged { return try Data(repeating: 0x41, count: 4_096).write(to: URL(fileURLWithPath: path)) }
        // A journal of this version. An older one is updated first, and an update that fails is known to be taken back (`failedStep`).
        if self == .unnamed { return try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock).closeAllConnections() }
        try makeLegacyFile(path, version: 4)
        let file = try DatabaseQueue(path: path)
        try file.writeWithoutTransaction { db in
            if self == .newerGoose { try db.execute(sql: "PRAGMA user_version = \(BiohackSchema.version + 1)") }
            if self == .failedStep {
                try db.execute(sql: "CREATE TRIGGER \(codeWord) BEFORE UPDATE ON dose_logs BEGIN SELECT RAISE(ABORT, '\(codeWord)'); END")
            }
            if inWalMode { try db.execute(sql: "PRAGMA journal_mode = WAL") }
        }
        try file.close()
        if self == .noCopy {  // a file stands where the folder of the copies has to be
            try Data(codeWord.utf8).write(to: URL(fileURLWithPath: path).deletingLastPathComponent().appendingPathComponent(".goose-pre-migration"))
        }
    }

    func open(_ path: String) throws -> SqliteBiohackStore {
        try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock, beforeMigrate: { db in
            if self == .phoneFull {
                let pages = try Int.fetchOne(db, sql: "PRAGMA page_count") ?? 1
                try db.execute(sql: "PRAGMA max_page_count = \(pages)")
            }
            if self == .unnamed { throw Unnamed() }
        })
    }
}

/// Every row of every table, and the version.
private func records(_ path: String) throws -> [String] {
    let file = try DatabaseQueue(path: path)
    defer { try? file.close() }
    return try file.read { db in
        var out = ["\(try Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0)"]
        for table in try String.fetchAll(db, sql: "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name") {
            out += try Row.fetchAll(db, sql: "SELECT * FROM \(table.quotedDatabaseIdentifier)").map { "\(table) \($0)" }.sorted()
        }
        return out
    }
}

@Test(arguments: ShutCause.allCases, [false, true])
func everyReasonAJournalStaysShutHasAWayOutAndClaimsNoMoreThanIsKnown(_ cause: ShutCause, inWalMode: Bool) async throws {
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite"), file = URL(fileURLWithPath: path)
        try cause.make(path, inWalMode: inWalMode)
        let before = cause == .damaged ? [] : try records(path)
        if inWalMode { for beside in ["-wal", "-shm"] { try? FileManager.default.removeItem(atPath: path + beside) } }
        let bytes = try Data(contentsOf: file)
        // Two tries: what the first one leaves beside the file must not get into it with the second.
        for _ in 0..<2 {
            #expect(throws: (any Error).self) { try cause.open(path) }
            #expect(try Data(contentsOf: file) == bytes)
        }
        var thrown: (any Error)?
        do { try await cause.open(path).close() } catch { thrown = error }

        let hold = try #require((thrown as? BiohackStoreError)?.hold)
        #expect(hold.choices.map(\.way) == cause.ways)
        let words = [hold.page, hold.title, hold.message, hold.outsideTitle, hold.outsideMessage] + hold.choices.map(\.label)
        #expect(!words.contains(""))
        #expect(!words.joined(separator: " ").localizedCaseInsensitiveContains(codeWord))
        #expect((thrown as? any LocalizedError)?.errorDescription == hold.message)

        #expect(hold.message.contains("Nothing in the journal has changed") == cause.isKnownUnchanged)
        if cause.isKnownUnchanged { #expect(try records(path) == before) }
        #expect(try JournalFile.toSave(path).paths.first == path)
        // The folder of the earlier ones cannot be read. That holds back no journal, and is said.
        try? FileManager.default.removeItem(atPath: dir.path(".goose-pre-migration"))
        try Data("no folder".utf8).write(to: URL(fileURLWithPath: dir.path(".goose-pre-migration")))
        let alone = try JournalFile.toSave(path)
        #expect(alone.paths.first == path && alone.message.contains("so they are not in it"))
    }
}

// MARK: A restore

/// A phone whose journal is damaged, and a real backup with one dose in it.
private struct Phone {
    static let name = "goose_biohack.sqlite"
    let folder: URL
    let backup: String
    let shut = Data(repeating: 0x41, count: 4_096)
    let sidecar = Data("a made-up sidecar".utf8)
    var journal: String { at(Self.name).path }

    init(_ dir: ScratchDir) async throws {
        folder = dir.url.appendingPathComponent("phone", isDirectory: true)
        backup = dir.path("made-up.noopbak")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let made = dir.path("made-up.sqlite")
        try await makeWalModeJournal(made)
        _ = try await makeAndroidShapedArchive(journal: made, in: dir.url, to: backup)
        try shut.write(to: at(Self.name))
        try sidecar.write(to: at(Self.name + "-wal"))
    }

    func at(_ name: String) -> URL { folder.appendingPathComponent(name) }
    func open() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: journal, zone: storeZone, clock: fixedClock) }

    /// The shut journal is kept once, byte for byte, with what belongs to it, for 30 days.
    func expectTheShutJournalIsKept() throws {
        let kept = try SqliteBiohackStore.journalCopies(beside: journal).filter(\.didNotOpen)
        #expect(kept.count == 1)
        let copy = try #require(kept.first)
        #expect(try Data(contentsOf: URL(fileURLWithPath: copy.path)) == shut)
        #expect(try Data(contentsOf: URL(fileURLWithPath: copy.path + "-wal")) == sidecar)
        #expect(copy.endsAtMs == copy.madeAtMs + 30 * 86_400_000)
        #expect(!FileManager.default.fileExists(atPath: at(".goose-journal-restore").path))
    }
}

/// The moves that a restore makes, in order, as the head of `JournalFile.swift` names them. The phone can die after any of them.
private let moves: [(from: String, to: String)] = {
    let name = Phone.name, decided = ".goose-journal-restore", kept = ".goose-pre-migration/\(name)-shut-v0-\(nowMs).sqlite"
    return [
        ("\(decided).checked", decided),
        ("\(name)-wal", "\(decided)/shut/\(name)-wal"),
        (name, "\(decided)/shut/\(name)"),
        ("\(decided)/\(name)", name),
        ("\(decided)/shut", "\(decided)/shut-\(nowMs)"),
        ("\(decided)/shut-\(nowMs)/\(name)-wal", "\(kept)-wal"),
        ("\(decided)/shut-\(nowMs)/\(name)", kept),
    ]
}()

@Test(arguments: 0...moves.count)
func aRestoreCutShortAtAnyMoveIsAllOfItOrNoneOfIt(_ stop: Int) async throws {
    try await withScratch { dir in
        let phone = try await Phone(dir), fm = FileManager.default
        _ = try await JournalFile.checkBackup(phone.backup, for: phone.journal, zone: storeZone, nowMs: nowMs)
        for move in moves.prefix(stop) {
            try fm.createDirectory(at: phone.at(move.to).deletingLastPathComponent(), withIntermediateDirectories: true)
            try fm.moveItem(at: phone.at(move.from), to: phone.at(move.to))
        }
        guard stop > 0 else {
            // The user has not said yes, so the shut journal stands where it stood.
            #expect(throws: BiohackStoreError.self) { try phone.open() }
            #expect(try Data(contentsOf: URL(fileURLWithPath: phone.journal)) == phone.shut)
            return
        }
        for _ in 0..<2 {  // the next open finishes it, and the one after finds nothing left to do
            let store = try phone.open()
            #expect(try await store.listAllDoses().map(\.id) == ["wal-dose"])
            try await store.close()
            try phone.expectTheShutJournalIsKept()
        }
    }
}

@Test func aRestoreNeedsNoOpenJournalAndLeavesTheDaysWithMealsToBeWorkedOut() async throws {
    try await withScratch { dir in
        let phone = try await Phone(dir)
        #expect(try JournalFile.toSave(phone.journal).paths == [phone.journal, phone.journal + "-wal"])
        _ = try await JournalFile.checkBackup(phone.backup, for: phone.journal, zone: storeZone, nowMs: nowMs)
        _ = try await JournalFile.restoreChecked(phone.journal, mealDays: ["2025-12-02", "2025-12-01"], zone: storeZone, nowMs: nowMs)
        try phone.expectTheShutJournalIsKept()
        // The Backup page tells it from a copy that an update made: it can hold what is nowhere else.
        let kept = KeptJournals(try SqliteBiohackStore.journalCopies(beside: phone.journal).filter(\.didNotOpen), zone: storeZone, nowMs: nowMs)
        #expect(kept.rows.map(\.title) == ["Journal that did not open"])
        #expect(kept.rows.map(\.message) == ["A backup took its place on Sat 6 Dec, 15:46. It can hold doses that are not in the backup. "
            + "Kept until Mon 5 Jan."])
        let store = try phone.open()
        #expect(try await store.listAllDoses().map(\.id) == ["wal-dose"])
        #expect(try await store.recoveries().values.sorted() == [#"{"kind":"foodSync","days":["2025-12-01","2025-12-02"]}"#])
        try await store.close()
        // A second yes has no backup to put in place, and changes nothing.
        await #expect(throws: JournalRestoreRefusal.chooseAgain) {
            _ = try await JournalFile.restoreChecked(phone.journal, mealDays: nil, zone: storeZone, nowMs: nowMs)
        }
        try phone.expectTheShutJournalIsKept()
    }
}

/// A file that is there and cannot be looked at may hold records, so there is no list without it. One that is not there is no such file.
@Test func aJournalThatCannotBeLookedAtGivesNoList() async throws {
    try await withScratch { dir in
        let folder = dir.url.appendingPathComponent("locked", isDirectory: true), fm = FileManager.default
        try fm.createDirectory(at: folder, withIntermediateDirectories: true)
        let path = folder.appendingPathComponent("goose_biohack.sqlite").path
        #expect(try JournalFile.toSave(path).message == "There is no dose journal on this phone yet.")
        try Data("records".utf8).write(to: URL(fileURLWithPath: path + "-wal"))
        #expect(try JournalFile.toSave(path).message == "Goose cannot find the file of your dose journal.")
        try fm.setAttributes([.posixPermissions: 0], ofItemAtPath: folder.path)
        defer { try? fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: folder.path) }
        #expect(throws: POSIXError.self) { try JournalFile.toSave(path) }
    }
}

/// What was logged and changed since the vault was made stays, and the journal as it was is kept beside it.
@Test func aVaultJoinsTheJournalAndTheJournalAsItWasIsKept() async throws {
    try await withScratch { dir in
        let path = dir.path("j.sqlite")
        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        try await store.logDose(try makeDose("before", mg: 100))
        try await store.logDose(try makeDose("not here", mg: 100))
        let vault = try await store.exportVault(nowMs: nowMs)
        #expect(vault.said == "Vault saved, with 2 doses.")
        try await store.updateDose(try makeDose("before", mg: 50))
        try await store.writer.write { db in
            for table in ["dose_logs", "pk_dose_captures"] { try db.execute(sql: "DELETE FROM \(table) WHERE id = 'not here'") }
        }
        try await store.logDose(try makeDose("since"))

        let offer = try VaultOffer(vault.json, zone: storeZone, nowMs: nowMs)
        #expect(offer.message.contains("with 2 doses. Goose adds what is not on this phone. Everything that is here stays as it is"))
        #expect(try await store.importBackupJson(vault.json).said == "Vault added: 1 dose. 1 entry is different on this phone and stays as it is")
        #expect(try await Set(store.listAllDoses().map(\.id)) == ["before", "not here", "since"])
        #expect(try await store.getDoseById("before")?.doseMg == 50)

        let copies = try SqliteBiohackStore.journalCopies(beside: path)
        #expect(copies.map(\.kind) == [.beforeVault])
        #expect(KeptJournals(copies, zone: storeZone, nowMs: nowMs).rows.map(\.title) == ["Journal from before a vault"])
        let kept = try SqliteBiohackStore(readOnlyPath: try #require(copies.first).path, zone: storeZone, clock: fixedClock)
        #expect(try await Set(kept.listAllDoses().map(\.id)) == ["before", "since"])
    }
}

/// Back to a kept journal, and back again. Nothing that is replaced is lost, and no change of a meal from then is finished now.
@Test func goingBackToAKeptJournalKeepsTheOneInUse() async throws {
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite"), later = nowMs + 3_600_000
        func open() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock) }
        func doses() async throws -> Set<String> {
            let store = try open()
            let ids = try await Set(store.listAllDoses().map(\.id))
            try await store.close()
            return ids
        }
        var store = try open()
        try await store.logDose(try makeDose("early"))
        _ = try await PendingFoodWrite().begin(store, days: ["2025-12-02"], food: "[]")
        _ = try await store.importBackupJson(try await store.exportVault(nowMs: nowMs).json)  // which keeps the journal first
        try await store.logDose(try makeDose("since"))
        let kept = try #require(try SqliteBiohackStore.journalCopies(beside: path).first)
        let bytes = try Data(contentsOf: URL(fileURLWithPath: kept.path))

        let offer = try await JournalFile.checkCopy(kept.path, for: path, zone: storeZone, nowMs: later)
        #expect(offer.confirm == "Go back" && offer.message.contains(" 1 dose logged or changed since then is not in it"))
        #expect(try await Set(store.listAllDoses().map(\.id)) == ["early", "since"])
        try await store.close()
        let done = try await JournalFile.restoreChecked(path, mealDays: nil, zone: storeZone, nowMs: later)
        #expect(done.title == "Earlier journal is back" && done.message.contains("The journal you went back from stays"))
        #expect(try await doses() == ["early"])
        store = try open()
        #expect(try await store.recoveries().isEmpty)
        try await store.close()
        #expect(try Data(contentsOf: URL(fileURLWithPath: kept.path)) == bytes)

        let copies = try SqliteBiohackStore.journalCopies(beside: path)
        #expect(copies.map(\.kind) == [.beforeGoingBack, .beforeVault])
        let page = KeptJournals(copies, beside: path, leftOut: 1, zone: storeZone, nowMs: later)
        #expect(page.rows.map(\.goBack) == [nil, "Go back", "Go back"] && page.rows[1].title == "Journal you went back from")

        // And back to that one. The phone dies right after the user's yes, so the next open does the rest.
        _ = try await JournalFile.checkCopy(copies[0].path, for: path, zone: storeZone, nowMs: later)
        try FileManager.default.moveItem(atPath: dir.path(".goose-journal-restore.checked"), toPath: dir.path(".goose-journal-restore"))
        #expect(try await doses() == ["early", "since"])
        #expect(try SqliteBiohackStore.journalCopies(beside: path).map(\.kind) == [.beforeGoingBack, .beforeGoingBack, .beforeVault])

        await #expect(throws: JournalRestoreRefusal.keptGone) {
            _ = try await JournalFile.checkCopy(dir.path("photo.sqlite"), for: path, zone: storeZone, nowMs: later)
        }
    }
}

/// While the app restores, its widget cannot have the lock over the stores. That is no reason to say that the journal does not open.
@Test(arguments: [EWOULDBLOCK, EBUSY]) func aLockThatARestoreHoldsIsNoShutJournal(code: Int32) throws {
    let error = POSIXError(try #require(POSIXErrorCode(rawValue: code)))
    #expect(BiohackStoreError.keepingShut(error) == .journalInUse)
}

/// A backup can come before the update. It writes nothing to the journal, also when a stop left records beside it in a `-wal`.
@Test func aBackupLeavesAnOlderJournalAlone() async throws {
    try await withScratch { dir in
        let made = dir.path("made-up.sqlite"), path = dir.path("goose_biohack.sqlite"), backup = dir.path("backup.sqlite")
        try makeLegacyFile(made, version: 4)
        let file = try DatabaseQueue(path: made)
        try await file.writeWithoutTransaction { db in
            _ = try String.fetchOne(db, sql: "PRAGMA journal_mode = WAL")
            try db.execute(sql: "CREATE TABLE made_up (x); INSERT INTO made_up VALUES (1)")
        }
        for suffix in ["", "-wal"] { try FileManager.default.copyItem(atPath: made + suffix, toPath: path + suffix) }
        try file.close()
        func bytes() throws -> [Data] { try ["", "-wal"].map { try Data(contentsOf: URL(fileURLWithPath: path + $0)) } }
        let before = try bytes()
        #expect(!before[1].isEmpty)

        #expect(try JournalFile.isOlder(path))
        #expect(throws: BiohackStoreError.self) { try SqliteBiohackStore.backupSnapshot(fromPath: path, toPath: backup) }
        #expect(try bytes() == before)
        #expect(!FileManager.default.fileExists(atPath: backup))

        // The open updates it, and then a backup may have it.
        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        #expect(try !JournalFile.isOlder(path))
        #expect(try SqliteBiohackStore.backupSnapshot(fromPath: path, toPath: backup).created)
        try await store.close()

        // Only the absent file has a definite negative answer.
        try ShutCause.damaged.make(made)
        #expect(throws: DatabaseError.self) { try JournalFile.isOlder(made) }
        #expect(throws: POSIXError.self) { try JournalFile.isOlder(made + "/inaccessible.sqlite") }
        #expect(try !JournalFile.isOlder(dir.path("none.sqlite")))
    }
}

/// The meals on the phone stay, and the restored journal was beside others. So each meal is worked out again, also where the phone
/// does not name the days.
@Test func aRestoredJournalForgetsThatEveryMealWasWorkedOut() async throws {
    try await withScratch { dir in
        let phone = try await Phone(dir)
        _ = try await JournalFile.checkBackup(phone.backup, for: phone.journal, zone: storeZone, nowMs: nowMs)
        let ready = try DatabaseQueue(path: phone.at(".goose-journal-restore.checked").appendingPathComponent(Phone.name).path)
        try await ready.write { db in
            try BiohackSchema.ensureTwinStateTable(db)
            try db.execute(sql: "INSERT INTO goose_twin_state (state_key, schema_version, payload_json, updated_epoch_sec) VALUES (?, 1, '{\"rule\":1}', 0)",
                           arguments: [MealDosePlan.stateKey])
        }
        try ready.close()
        _ = try await JournalFile.restoreChecked(phone.journal, mealDays: nil, zone: storeZone, nowMs: nowMs)
        let store = try phone.open()
        #expect(try await store.listAllDoses().map(\.id) == ["wal-dose"])
        #expect(try await store.readTwinStateJson(key: MealDosePlan.stateKey) == nil)
        #expect(try await store.recoveries().isEmpty)
        try await store.close()
    }
}

@Test func aBackupThatCannotBeRestoredLeavesThePhoneAsItWas() async throws {
    try await withScratch { dir in
        let phone = try await Phone(dir)
        let newer = dir.path("newer.sqlite"), fromNewer = dir.path("newer.noopbak")
        try await makeWalModeJournal(newer)
        let file = try DatabaseQueue(path: newer)
        try await file.writeWithoutTransaction { db in
            _ = try String.fetchOne(db, sql: "PRAGMA journal_mode = DELETE")
            try db.execute(sql: "PRAGMA user_version = \(BiohackSchema.version + 1)")
        }
        try file.close()
        let other = dir.url.appendingPathComponent("other", isDirectory: true)
        try FileManager.default.createDirectory(at: other, withIntermediateDirectories: true)
        _ = try await makeAndroidShapedArchive(journal: newer, in: other, to: fromNewer)
        let cutShort = dir.path("cut-short.noopbak"), whole = try Data(contentsOf: URL(fileURLWithPath: phone.backup))
        try whole.prefix(whole.count / 2).write(to: URL(fileURLWithPath: cutShort))
        let noBackup = dir.path("photo.noopbak")
        try Data("not a backup".utf8).write(to: URL(fileURLWithPath: noBackup))

        for (backup, why) in [(fromNewer, JournalRestoreRefusal.newerGoose), (cutShort, .damaged), (noBackup, .notABackup)] {
            await #expect(throws: why) {
                _ = try await JournalFile.checkBackup(backup, for: phone.journal, zone: storeZone, nowMs: nowMs)
            }
            #expect(try FileManager.default.contentsOfDirectory(atPath: phone.folder.path).sorted() == [Phone.name, Phone.name + "-wal"])
            #expect(try Data(contentsOf: URL(fileURLWithPath: phone.journal)) == phone.shut)
        }
    }
}
