import Foundation
import GooseBiohack
import SQLite3
import Testing
import WhoopStore
import ZIPFoundation
@testable import GooseiOS

/// The `.noopbak` export (`GooseBackupExport`): what the archive carries, read back with plain SQLite (independent of both
/// stores) after `NoopBakArchive.validate` unpacks it, and what is left on disk on every exit. Synthetic stores in a
/// scratch directory per test; the model tests use the test host's own live stores and leave no staged copy behind.
@Suite(.serialized)
struct GooseBackupExportTests {
    static let ny = TimeZone(identifier: "America/New_York")!
    static let mealAt: Int64 = 1_793_694_600  // 2026-11-03 03:30 EST: before the 04:00 logical roll, civil day 2026-11-03

    /// A scratch directory holding a journal, a strap store and the staging root; removed whatever the test does.
    final class Scratch: @unchecked Sendable {
        let root: URL
        let staging: URL
        var journalPath: String { root.appendingPathComponent("goose_biohack.sqlite").path }
        var corePath: String { root.appendingPathComponent("whoop.sqlite").path }

        init() throws {
            root = FileManager.default.temporaryDirectory.appendingPathComponent("goose-backup-test-\(UUID().uuidString)")
            staging = root.appendingPathComponent("staging", isDirectory: true)
            try FileManager.default.createDirectory(at: staging, withIntermediateDirectories: true)
        }

        deinit { try? FileManager.default.removeItem(at: root) }

        func journal() throws -> SqliteBiohackStore {
            try SqliteBiohackStore(path: journalPath, zone: .timeZone(GooseBackupExportTests.ny), clock: { 1_796_083_200 },
                                   observesSuspensionNotifications: false)
        }

        func stagingContents() -> [String] { (try? FileManager.default.contentsOfDirectory(atPath: staging.path)) ?? [] }
    }

    // MARK: Fixtures

    static func dose(_ id: String, _ compound: String, _ amount: Double, _ unit: DoseUnit, at: Int64, fed: FedState = .auto,
                     source: DoseSourceKind = .manual, ref: String? = nil) throws -> DoseEvent {
        let spec = try #require(PkCompoundCatalog.findByIdOrAlias(compound))
        let q = DoseQuantity(amount, unit)
        return try DoseEvent(id, spec.id, spec.name, q.family == .mass ? q.toCanonical() : 0, at, spec.halfLifeHours ?? 0,
                             doseAmount: amount, doseUnit: unit, route: spec.defaultRoute, formulation: spec.defaultFormulation,
                             fedState: fed, sourceKind: source, externalRefId: ref)
    }

    static func meal(_ id: String, at: Int64, day: String, kcal: Double, created: Int) -> FoodLogEntry {
        FoodLogEntry(id: id, loggedAt: Int(at), day: day, foodId: nil, name: "Synthetic \(id)", grams: 180, per100g: nil,
                     totals: ["energy_kcal": kcal, "protein_g": 9, "carbs_g": 44, "fat_g": 11], origin: .quick,
                     createdAt: created, updatedAt: created)
    }

    static func withCore<T>(_ path: String, _ work: (WhoopStore) async throws -> T) async throws -> T {
        let store = try await WhoopStore(path: path)
        do {
            let result = try await work(store)
            try store.close()
            return result
        } catch {
            try? store.close()
            throw error
        }
    }

    static func stage(_ s: Scratch, journal: SqliteBiohackStore, corePath: String? = nil) async throws -> GooseBackupExport.Staged {
        try await withCore(s.corePath) { core in
            try await GooseBackupExport.stage(journal: journal, core: core, corePath: corePath ?? s.corePath, root: s.staging,
                                              now: Date(timeIntervalSince1970: 1_796_083_200), appVersion: "test", appBuild: "1")
        }
    }

    /// Every row of `sql`, each cell as SQLite's own text (independent of GRDB and both stores).
    static func rows(_ path: String, _ sql: String) throws -> [[String?]] {
        var db: OpaquePointer?
        guard sqlite3_open_v2(path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK else { throw GooseStoreError.unavailable }
        defer { sqlite3_close(db) }
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK else { throw GooseStoreError.rejected }
        defer { sqlite3_finalize(statement) }
        var out: [[String?]] = []
        while sqlite3_step(statement) == SQLITE_ROW {
            out.append((0..<sqlite3_column_count(statement)).map { i in
                sqlite3_column_text(statement, i).map { String(cString: $0) }
            })
        }
        return out
    }

    /// Unpacks `staged` the way a receiver does and returns the directory holding manifest, journal and prefs.
    static func unpack(_ staged: GooseBackupExport.Staged, into dir: URL) throws -> URL {
        #expect(try NoopBakArchive.validate(archiveAt: staged.url.path, into: dir.path, allowOversize: false,
                                            expectedDigest: staged.journalDigest))
        return dir
    }

    @Test func unreadableBloodworkAbortsExportAndRemovesStaging() async throws {
        let s = try Scratch()
        let journal = try s.journal()
        _ = try await journal.listAllDoses()
        let directory = s.root.appendingPathComponent("Bloodwork", isDirectory: true)
        let fm = FileManager.default
        try fm.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data("synthetic".utf8).write(to: directory.appendingPathComponent("test.pdf"))
        try fm.setAttributes([.posixPermissions: 0], ofItemAtPath: directory.path)
        defer { try? fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: directory.path) }
        do {
            _ = try await Self.withCore(s.corePath) { core in
                try await GooseBackupExport.stage(journal: journal, core: core, corePath: s.corePath, root: s.staging,
                                                  now: Date(timeIntervalSince1970: 1_796_083_200), appVersion: "test",
                                                  appBuild: "1", bloodworkDirectory: directory)
            }
            Issue.record("A backup silently omitted Bloodwork")
        } catch GooseBackupExport.Failure.bloodworkUnreadable(let reason) {
            #expect(!reason.isEmpty)
        }
        #expect(try fm.contentsOfDirectory(atPath: s.staging.path).isEmpty)
    }

    // MARK: Archive contents

    @Test func anEmptyJournalStillMakesAFullVerifiedArchive() async throws {
        let s = try Scratch()
        let journal = try s.journal()
        _ = try await journal.listAllDoses()  // the store exists and is empty, as on a fresh install
        let staged = try await Self.stage(s, journal: journal)
        #expect(staged.fileName == "noop-backup-20261201-000000.noopbak")
        #expect(s.stagingContents() == [staged.directory.lastPathComponent])
        #expect(try FileManager.default.contentsOfDirectory(atPath: staged.directory.path) == [staged.fileName])
        let out = try Self.unpack(staged, into: s.root.appendingPathComponent("rx"))
        let extras = out.appendingPathComponent("restored-extras")
        #expect(try Sha256.hex(fileAtPath: extras.appendingPathComponent("goose_biohack.sqlite").path) == staged.journalDigest)
        #expect(try Self.rows(extras.appendingPathComponent("goose_biohack.sqlite").path, "SELECT count(*) FROM dose_logs") == [["0"]])
        let prefs = try String(contentsOf: extras.appendingPathComponent("goose_prefs.json"), encoding: .utf8)
        #expect(GooseBackupPrefsCodec.digests(prefs).journal == staged.journalDigest)
        #expect(GooseBackupPrefsCodec.digests(prefs).foodCut == nil)  // no FOOD_LOG doses
        let manifest = try String(contentsOf: out.appendingPathComponent("manifest.json"), encoding: .utf8)
        #expect(manifest.contains("\"platform\":\"ios\"") && manifest.contains(staged.journalDigest))
        try await journal.close()
    }

    @Test func repeatedHourInstantsAndASmallHoursMealWithItsCaffeineSurviveExactly() async throws {
        let s = try Scratch()
        try await Self.withCore(s.corePath) { core in
            let saved = try await core.saveFoodLogEntries([Self.meal("meal-0330", at: Self.mealAt, day: "2026-11-03", kcal: 310, created: 1_793_700_000),
                                                         Self.meal("meal-1210", at: 1_793_725_800, day: "2026-11-03", kcal: 640, created: 1_793_726_000)])
            #expect(saved)
        }
        let journal = try s.journal()
        try await journal.logDose(try Self.dose("dose-hist", "l_theanine", 200, .mg, at: 1_792_498_500))
        try await journal.logDose(try Self.dose("dose-0130-edt", "melatonin", 500, .mcg, at: 1_793_511_000))  // 01:30 EDT
        try await journal.logDose(try Self.dose("dose-0130-est", "melatonin", 300, .mcg, at: 1_793_514_600))  // 01:30 EST
        // The meal's caffeine as iOS logs it (GooseAppModel.caffeineDose), and as Android derives it (a food-cut member).
        try await journal.logDose(try Self.dose("caf-0330", "caffeine", 95, .mg, at: Self.mealAt, fed: .fed))
        try await journal.logDose(try Self.dose("food:meal-0330:caffeine", "caffeine", 60, .mg, at: Self.mealAt,
                                                source: .foodLogEstimated, ref: "food:meal-0330:caffeine"))
        let doseSql = "SELECT id, takenAt, payload FROM dose_logs ORDER BY id"
        let before = try Self.rows(s.journalPath, doseSql)
        let mealSql = "SELECT id, loggedAt, day, totals, createdAt, updatedAt FROM foodLogEntry ORDER BY id"
        let mealsBefore = try Self.rows(s.corePath, mealSql)

        let staged = try await Self.stage(s, journal: journal)
        let out = try Self.unpack(staged, into: s.root.appendingPathComponent("rx"))
        let journalCopy = out.appendingPathComponent("restored-extras/goose_biohack.sqlite").path
        let after = try Self.rows(journalCopy, doseSql)
        #expect(after == before)
        #expect(before.count == 5)
        #expect(after.filter { $0[0]?.hasPrefix("dose-0130") == true }.map { $0[1] } == ["1793511000", "1793514600"])
        #expect(after.contains { $0[0] == "dose-0130-edt" && $0[2]?.contains("\"utcOffsetSeconds\":-14400") == true })
        #expect(after.contains { $0[0] == "dose-0130-est" && $0[2]?.contains("\"utcOffsetSeconds\":-18000") == true })
        // The food cut binds the archived journal to the archived meals.
        let prefs = try String(contentsOf: out.appendingPathComponent("restored-extras/goose_prefs.json"), encoding: .utf8)
        #expect(GooseBackupPrefsCodec.digests(prefs).foodCut != nil)

        // The core member, read straight out of the zip with plain SQLite: the meals, their civil day and created times.
        let core = s.root.appendingPathComponent("core-member.sqlite")
        try Self.extractCore(staged.url, to: core)
        #expect(try Self.rows(core.path, mealSql) == mealsBefore)
        #expect(try Self.rows(core.path, "SELECT day, printf('%.1f', sum(json_extract(totals,'$.energy_kcal'))) FROM foodLogEntry GROUP BY day")
                == [["2026-11-03", "950.0"]])
        try await journal.close()
    }

    /// `NoopBakArchive.validate` deletes the core it reads, so the core member is unpacked here on its own.
    static func extractCore(_ archive: URL, to dest: URL) throws {
        let zip = try ZIPFoundation.Archive(url: archive, accessMode: .read)
        let entry = try #require(zip.first { $0.path.split(separator: "/").last.map(String.init) == NoopBakArchive.coreEntry })
        _ = try zip.extract(entry, to: dest)
    }

    @Test func dosesWrittenDuringTheExportAreTakenWholeOrNotAtAll() async throws {
        let s = try Scratch()
        let journal = try s.journal()
        for i in 0..<50 { try await journal.logDose(try Self.dose("seed-\(i)", "caffeine", 10, .mg, at: 1_793_000_000 + Int64(i) * 60)) }
        async let writes: Void = {
            for i in 0..<200 { try await journal.logDose(try Self.dose("race-\(i)", "caffeine", 5, .mg, at: 1_793_600_000 + Int64(i) * 60)) }
        }()
        let staged = try await Self.stage(s, journal: journal)
        try await writes
        let out = try Self.unpack(staged, into: s.root.appendingPathComponent("rx"))
        let archived = try Self.rows(out.appendingPathComponent("restored-extras/goose_biohack.sqlite").path,
                                     "SELECT id, takenAt, payload FROM dose_logs ORDER BY id")
        let live = Dictionary(uniqueKeysWithValues: try Self.rows(s.journalPath, "SELECT id, takenAt, payload FROM dose_logs").map { ($0[0]!, $0) })
        #expect(archived.count >= 50)
        for row in archived { #expect(live[row[0]!] == row) }  // every archived dose is complete and identical to the live row
        try await journal.close()
    }

    // MARK: Failures leave nothing

    @Test func anUnfinishedMealChangeIsRefusedAndLeavesNothing() async throws {
        let s = try Scratch()
        let journal = try s.journal()
        try await journal.saveRecovery("food_sync_test", payload: #"{"kind":"foodSync","days":["2026-11-03"]}"#)
        await #expect(throws: GooseBackupExport.Failure.unfinishedFoodWrite) { try await Self.stage(s, journal: journal) }
        #expect(s.stagingContents().isEmpty)
        try await journal.close()
    }

    @Test func mealsThatChangedBetweenTheTwoSnapshotsAreNotASuccess() async throws {
        let s = try Scratch()
        try await Self.withCore(s.corePath) { core in
            let saved = try await core.saveFoodLogEntries([Self.meal("meal-0330", at: Self.mealAt, day: "2026-11-03", kcal: 310, created: 1)])
            #expect(saved)
        }
        // The food cut is taken against another save of the same meal (as if it was edited between the snapshots).
        let other = s.root.appendingPathComponent("other.sqlite").path
        try await Self.withCore(other) { core in
            let saved = try await core.saveFoodLogEntries([Self.meal("meal-0330", at: Self.mealAt, day: "2026-11-03", kcal: 999, created: 1)])
            #expect(saved)
        }
        let journal = try s.journal()
        try await journal.logDose(try Self.dose("food:meal-0330:caffeine", "caffeine", 60, .mg, at: Self.mealAt,
                                                source: .foodLogEstimated, ref: "food:meal-0330:caffeine"))
        await #expect(throws: GooseBackupExport.Failure.foodChanged) { try await Self.stage(s, journal: journal, corePath: other) }
        #expect(s.stagingContents().isEmpty)
        try await journal.close()
    }

    @Test func aJournalWithNoFileIsRefusedNotSavedCoreOnly() async throws {
        let s = try Scratch()
        let memory = try SqliteBiohackStore(path: nil, zone: .utc, clock: { 0 }, observesSuspensionNotifications: false)
        await #expect(throws: GooseBackupExport.Failure.journalMissing) { try await Self.stage(s, journal: memory) }
        #expect(s.stagingContents().isEmpty)
    }

    @Test func sweepRemovesOnlyStagingDirectories() throws {
        let s = try Scratch()
        let fm = FileManager.default
        let stale = s.staging.appendingPathComponent(GooseBackupExport.directoryPrefix + "stale")
        let kept = s.staging.appendingPathComponent(GooseBackupExport.directoryPrefix + "kept")
        let other = s.staging.appendingPathComponent("unrelated")
        for dir in [stale, kept, other] { try fm.createDirectory(at: dir, withIntermediateDirectories: true) }
        GooseBackupExport.sweep(root: s.staging, keeping: [kept])
        #expect(Set(s.stagingContents()) == ["unrelated", kept.lastPathComponent])
    }

    @Test @MainActor func delayedLaunchSweepPreservesAnAdmittedExport() async throws {
        let s = try Scratch()
        let coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle {
            try await WhoopStore(path: s.corePath)
        }, openBiohack: { try s.journal() })
        let (created, createdSignal) = AsyncStream<Void>.makeStream()
        let (resume, resumeSignal) = AsyncStream<Void>.makeStream()
        async let export = coordinator.stageBackup(now: Date(), appVersion: "test", appBuild: "1", root: s.staging) {
            createdSignal.yield(())
            createdSignal.finish()
            for await _ in resume { break }
        }
        for await _ in created { break }
        let pending = s.stagingContents()
        #expect(pending.count == 1)
        let sweep = Task { await coordinator.sweepBackupStaging(root: s.staging) }
        await Task.yield()
        resumeSignal.yield(())
        resumeSignal.finish()
        let staged = try await export
        await sweep.value
        await coordinator.sweepBackupStaging(root: s.staging)
        #expect(FileManager.default.fileExists(atPath: staged.url.path))
        _ = try Self.unpack(staged, into: s.root.appendingPathComponent("verified"))
        await coordinator.discardBackup(staged)
        #expect(s.stagingContents().isEmpty)
    }
}
