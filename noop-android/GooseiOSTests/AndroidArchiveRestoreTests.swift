import Foundation
import GooseBiohack
import StrandCore
import Testing
import WhoopStore
@testable import GooseiOS

/// An archive made the way the Android app makes one, whose dose journal member is in WAL mode with no `-wal` or `-shm`:
/// the iPhone restore must stage it (`GooseArchiveRestore.prepare`) and its read-only checks must read it. Synthetic data only.
@Suite(.serialized)
struct AndroidArchiveRestoreTests {
    /// The SQLite header's write and read versions (bytes 18 and 19): 2 is WAL mode.
    private static func isWalMode(_ path: String) throws -> Bool {
        let handle = try FileHandle(forReadingFrom: URL(fileURLWithPath: path))
        defer { try? handle.close() }
        let head = [UInt8](try handle.read(upToCount: 20) ?? Data())
        return head.count == 20 && (head[18] == 2 || head[19] == 2)
    }

    @Test func anAndroidArchiveWhoseJournalIsInWalModeRestores() async throws {
        let s = try GooseBackupExportTests.Scratch()
        let fm = FileManager.default

        // A synthetic WAL-mode journal: written through the store (a WAL pool), checkpointed, then left without sidecars.
        let source = s.root.appendingPathComponent("android-journal", isDirectory: true)
        try fm.createDirectory(at: source, withIntermediateDirectories: true)
        let journalPath = source.appendingPathComponent(NoopBakArchive.journalEntry).path
        let store = try SqliteBiohackStore(path: journalPath, zone: .utc, clock: { 1_796_083_200 }, observesSuspensionNotifications: false)
        try await store.logDose(try GooseBackupExportTests.dose("android-wal", "caffeine", 50, .mg, at: 1_793_694_600))
        try await store.writer.writeWithoutTransaction { db in try db.execute(sql: "PRAGMA wal_checkpoint(TRUNCATE)") }
        try await store.close()
        for suffix in ["-wal", "-shm"] { try? fm.removeItem(atPath: journalPath + suffix) }
        #expect(try Self.isWalMode(journalPath))

        // Packed as Android packs it: StrandCore `CoreBackup.export` (platform "android"), the journal and its prefs sidecar
        // as extra files, the journal digest in the host settings.
        let digest = try Sha256.hex(fileAtPath: journalPath)
        let prefs = source.appendingPathComponent(NoopBakArchive.prefsEntry)
        try Data(try #require(GooseBackupPrefsCodec.encode([:], journalDigest: digest)).utf8).write(to: prefs)
        let archive = s.root.appendingPathComponent("android.noopbak")
        let exported = try await GooseBackupExportTests.withCore(s.corePath) { core in
            await CoreBackup.export(store: core, dbPath: s.corePath, to: archive.path,
                                    scratch: s.root.appendingPathComponent("android-scratch").path,
                                    appVersion: "test", appBuild: "1",
                                    hostSettings: Data(#"{"gooseDoseJournalSha256":"\#(digest)"}"#.utf8),
                                    extraFiles: [NoopBakArchive.journalEntry: URL(fileURLWithPath: journalPath),
                                                 NoopBakArchive.prefsEntry: prefs],
                                    platform: "android")
        }
        #expect(exported == .done)

        let scratch = s.root.appendingPathComponent("restore-scratch", isDirectory: true)
        try fm.createDirectory(at: scratch, withIntermediateDirectories: true)
        let prepared = try await GooseArchiveRestore.prepare(archive, in: scratch)

        // The staged journal is sealed standalone and reads as a store holding the archived dose.
        #expect(try NoopBakArchive.hasUnfinishedFoodWrite(journalAt: prepared.journal.path) == false)
        #expect(try !Self.isWalMode(prepared.journal.path))
        let restored = try SqliteBiohackStore(path: prepared.journal.path, zone: .utc, clock: { 0 },
                                              observesSuspensionNotifications: false)
        let dose = try await restored.getDoseById("android-wal")
        try await restored.close()
        #expect(dose?.compoundId == "caffeine")
    }

    /// An archive from an older exporter that copied both stores after a checkpoint: the core member and the journal member
    /// are both in WAL mode with no sidecars, and the whole restore stages them. It does not pin the core's read-only open
    /// (`daebea2aa`): `BackupArchive.restore`'s quick check retries read-write and Apple's persistent WAL leaves a `-wal` and a
    /// `-shm` beside the staged core, after which a read-only open works anyway. That open is pinned on its own below
    /// (`theRestoredCoresReadOnlyOpenReadsAWalModeCoreWithNoSidecars`).
    @Test func anArchiveWhoseCoreAndJournalAreBothInWalModeRestores() async throws {
        let s = try GooseBackupExportTests.Scratch()
        let fm = FileManager.default
        let source = s.root.appendingPathComponent("wal-members", isDirectory: true)
        try fm.createDirectory(at: source, withIntermediateDirectories: true)

        let journalPath = source.appendingPathComponent(NoopBakArchive.journalEntry).path
        let store = try SqliteBiohackStore(path: journalPath, zone: .utc, clock: { 1_796_083_200 }, observesSuspensionNotifications: false)
        try await store.logDose(try GooseBackupExportTests.dose("both-wal", "caffeine", 50, .mg, at: 1_793_694_600))
        try await store.writer.writeWithoutTransaction { db in try db.execute(sql: "PRAGMA wal_checkpoint(TRUNCATE)") }
        try await store.close()
        // The core as the live store leaves it (a WAL pool), closed and checkpointed, without its sidecars.
        let corePath = source.appendingPathComponent("core.sqlite").path
        try await GooseBackupExportTests.withCore(corePath) { core in try await core.checkpointWAL() }
        for path in [journalPath, corePath] {
            for suffix in ["-wal", "-shm"] { try? fm.removeItem(atPath: path + suffix) }
            #expect(try Self.isWalMode(path))
        }

        let extras = s.root.appendingPathComponent("wal-extras", isDirectory: true)
        try fm.createDirectory(at: extras, withIntermediateDirectories: true)
        try fm.copyItem(atPath: journalPath, toPath: extras.appendingPathComponent(NoopBakArchive.journalEntry).path)
        let digest = try Sha256.hex(fileAtPath: journalPath)
        try Data(try #require(GooseBackupPrefsCodec.encode([:], journalDigest: digest)).utf8)
            .write(to: extras.appendingPathComponent(NoopBakArchive.prefsEntry))
        let archive = s.root.appendingPathComponent("wal-members.noopbak")
        try NoopBakArchive.writeArchive(coreDatabasePath: corePath, extrasDirectory: extras.path,
                                        manifestJSON: BackupArchive.manifestJSON(appVersion: "test", appBuild: "1", platform: "android"),
                                        settingsJSON: nil, to: archive.path, scratchDirectory: s.root.path)

        let scratch = s.root.appendingPathComponent("restore-scratch", isDirectory: true)
        try fm.createDirectory(at: scratch, withIntermediateDirectories: true)
        let prepared = try await GooseArchiveRestore.prepare(archive, in: scratch)
        #expect(try !Self.isWalMode(prepared.core.path))
        let restored = try SqliteBiohackStore(path: prepared.journal.path, zone: .utc, clock: { 0 },
                                              observesSuspensionNotifications: false)
        let dose = try await restored.getDoseById("both-wal")
        try await restored.close()

        #expect(dose?.compoundId == "caffeine")
    }

    /// A core as an Android exporter before 13 Dec wrote it: the SQLite backup API (`WhoopStore.writeBackupSnapshot`) copies
    /// page 1 of the live WAL store as it is, so the member's header is 2/2, and it travels with no `-wal` and no `-shm`.
    private static func makeBackupApiCore(at path: String, from live: String, meals: [FoodLogEntry] = []) async throws {
        try await GooseBackupExportTests.withCore(live) { core in
            if !meals.isEmpty { #expect(try await core.saveFoodLogEntries(meals)) }
            _ = try await core.writeBackupSnapshot(to: path)
        }
        for suffix in ["-wal", "-shm"] { try? FileManager.default.removeItem(atPath: path + suffix) }
    }

    /// The restore's read-only open of the restored core (`WhoopStore.readOnly`, `daebea2aa`), on the file as it reaches it
    /// with no sidecars. Without `rollbackModeInPlace` this throws `DatabaseError` 14: Apple's SQLite refuses a read-only
    /// open of a WAL-mode file whose `-wal` and `-shm` are missing and does not create them (`DatabaseIntegrity`, #18). In the
    /// whole restore a read-write quick check runs first and leaves them, which is why this is tested here on its own.
    @Test func theRestoredCoresReadOnlyOpenReadsAWalModeCoreWithNoSidecars() async throws {
        let s = try GooseBackupExportTests.Scratch()
        let fm = FileManager.default
        let staged = s.root.appendingPathComponent("restore", isDirectory: true)
        try fm.createDirectory(at: staged, withIntermediateDirectories: true)
        let core = staged.appendingPathComponent(NoopBakArchive.coreEntry)
        try await Self.makeBackupApiCore(at: core.path, from: s.root.appendingPathComponent("live-core.sqlite").path)
        #expect(NoopBakArchive.headerVersions(core.path) == [2, 2])
        #expect(!fm.fileExists(atPath: core.path + "-wal") && !fm.fileExists(atPath: core.path + "-shm"))

        let applied = try GooseArchiveRestore.restoredCoreMigrations(at: core)
        #expect(!applied.isEmpty)
        #expect(NoopBakArchive.headerVersions(core.path) == [1, 1])
    }

    /// The owner's archive as the review reconstructs it: a backup-API core (header 2/2, no sidecars) and a journal holding a
    /// food-derived dose with its meal in the core, so `validate`'s food cut really opens the core. On `7f11b908e` the food
    /// cut's read-only open of that core threw `DatabaseError` 14; now the whole restore stages it.
    @Test func anArchiveWithABackupApiCoreAndFoodDerivedDosesRestores() async throws {
        let s = try GooseBackupExportTests.Scratch()
        let fm = FileManager.default
        let source = s.root.appendingPathComponent("owner-shape", isDirectory: true)
        try fm.createDirectory(at: source, withIntermediateDirectories: true)
        let mealAt: Int64 = 1_793_694_600
        let meal = GooseBackupExportTests.meal("meal-x", at: mealAt, day: "2026-11-03", kcal: 310, created: 1_793_700_000)

        // The journal as the Kotlin exporter writes it (VACUUM INTO, rollback mode), holding the meal's caffeine.
        let live = source.appendingPathComponent("live-journal.sqlite").path
        let store = try SqliteBiohackStore(path: live, zone: .utc, clock: { 1_796_083_200 }, observesSuspensionNotifications: false)
        try await store.logDose(try GooseBackupExportTests.dose("food:meal-x:caffeine", "caffeine", 60, .mg, at: mealAt,
                                                                source: .foodLogEstimated, ref: "food:meal-x:caffeine"))
        let journal = source.appendingPathComponent(NoopBakArchive.journalEntry).path
        #expect(try await store.snapshotTo(journal))
        try await store.close()

        // The core: the meal, then a backup-API snapshot. The food cut is computed while the live store is open.
        let liveCore = source.appendingPathComponent("live-core.sqlite").path
        let corePath = source.appendingPathComponent("core-member.sqlite").path
        let cut = try await GooseBackupExportTests.withCore(liveCore) { core -> String? in
            #expect(try await core.saveFoodLogEntries([meal]))
            _ = try await core.writeBackupSnapshot(to: corePath)
            return try FoodCutDigest.compute(coreDatabaseAt: liveCore, journalAt: journal)
        }
        for suffix in ["-wal", "-shm"] { try? fm.removeItem(atPath: corePath + suffix) }
        #expect(cut != nil)
        #expect(NoopBakArchive.headerVersions(corePath) == [2, 2])

        let extras = source.appendingPathComponent("extras", isDirectory: true)
        try fm.createDirectory(at: extras, withIntermediateDirectories: true)
        try fm.copyItem(atPath: journal, toPath: extras.appendingPathComponent(NoopBakArchive.journalEntry).path)
        let digest = try Sha256.hex(fileAtPath: journal)
        try Data(try #require(GooseBackupPrefsCodec.encode([:], journalDigest: digest, foodCut: cut)).utf8)
            .write(to: extras.appendingPathComponent(NoopBakArchive.prefsEntry))
        let archive = s.root.appendingPathComponent("owner-shape.noopbak")
        try NoopBakArchive.writeArchive(coreDatabasePath: corePath, extrasDirectory: extras.path,
                                        manifestJSON: BackupArchive.manifestJSON(appVersion: "test", appBuild: "1", platform: "android"),
                                        settingsJSON: nil, to: archive.path, scratchDirectory: s.root.path)

        let scratch = s.root.appendingPathComponent("restore-scratch", isDirectory: true)
        try fm.createDirectory(at: scratch, withIntermediateDirectories: true)
        let failures = GooseImportFailure.Recorder()
        let prepared = try await GooseArchiveRestore.prepare(archive, in: scratch, failures: failures)
        #expect(failures.recorded == nil)
        let restored = try SqliteBiohackStore(path: prepared.journal.path, zone: .utc, clock: { 0 },
                                              observesSuspensionNotifications: false)
        let dose = try await restored.findDoseByExternalRef("food:meal-x:caffeine")
        try await restored.close()
        #expect(dose?.sourceKind == .foodLogEstimated)
        let meals = try await GooseBackupExportTests.withCore(prepared.core.path) { core in
            try await core.foodLogEntries(from: "2026-11-03", to: "2026-11-03").map(\.id)
        }
        #expect(meals == ["meal-x"])
    }
}
